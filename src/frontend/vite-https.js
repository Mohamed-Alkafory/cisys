/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

import { execFileSync } from "node:child_process";
import fs from "node:fs";
import http from "node:http";
import https from "node:https";
import os from "node:os";
import { fileURLToPath, URL } from "node:url";

const backend = "http://localhost:9080";
const keycloak = process.env.KEYCLOAK_URL || "http://localhost:9180";
const certificateDir = fileURLToPath(
  new URL("./node_modules/.https/", import.meta.url),
);

// Creates a self-signed certificate for this machine once and keeps it.
function certificate(hosts) {
  const key = certificateDir + "key.pem";
  const cert = certificateDir + "cert.pem";
  if (!fs.existsSync(key) || !fs.existsSync(cert)) {
    const addresses = Object.values(os.networkInterfaces())
      .flat()
      .filter((address) => address.family === "IPv4")
      .map((address) => `IP:${address.address}`);
    const names = [...new Set(["localhost", os.hostname(), ...hosts])].map(
      (name) => `DNS:${name}`,
    );
    fs.mkdirSync(certificateDir, { recursive: true, mode: 0o700 });
    execFileSync(
      "openssl",
      [
        ...["req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "825"],
        ...["-subj", "/CN=cisys development"],
        ...["-addext", `subjectAltName=${[...names, ...addresses].join(",")}`],
        ...["-keyout", key, "-out", cert],
      ],
      { stdio: "pipe" },
    );
  }
  return { key: fs.readFileSync(key), cert: fs.readFileSync(cert) };
}

function forward(req, res, target) {
  const upstream = http.request(
    new URL(req.url, target),
    { method: req.method, headers: req.headers },
    (response) => {
      res.writeHead(response.statusCode, response.headers);
      response.pipe(res);
    },
  );
  upstream.on("error", () => {
    if (!res.headersSent) {
      res.writeHead(502, { "Content-Type": "text/plain" });
    }
    res.end(`${target} is not reachable.`);
  });
  res.on("close", () => upstream.destroy());
  req.pipe(upstream);
}

/**
 * Serves the dev server over HTTPS on a second port, with the backend API and
 * Keycloak's pages on the same address. Browsers only allow the Keycloak
 * sign-in over HTTPS or on localhost, so other machines have to use this port.
 */
export function httpsForOtherMachines(port, hosts) {
  return {
    name: "cisys-https",
    apply: "serve",
    configureServer(server) {
      const plain = server.httpServer;
      if (!plain) {
        return;
      }
      let credentials;
      try {
        credentials = certificate(hosts);
      } catch (error) {
        server.config.logger.warn(`No HTTPS on ${port}: ${error.message}`);
        return;
      }
      const secure = https.createServer(credentials, (req, res) => {
        const { pathname } = new URL(req.url, "http://localhost");
        const origin = `https://${req.headers.host}`;
        req.headers["x-forwarded-proto"] = "https";
        req.headers["x-forwarded-host"] = req.headers.host;
        req.headers["x-forwarded-port"] = String(port);
        if (/^\/(realms\/cisys|resources)\//.test(pathname)) {
          forward(req, res, keycloak);
        } else if (pathname.startsWith("/api/")) {
          // Not a cross-origin request here, so the backend's CORS list does not apply.
          if (req.headers.origin === origin) {
            delete req.headers.origin;
          }
          // Bound to localhost only, it refuses requests for other host names.
          req.headers.host = new URL(backend).host;
          forward(req, res, backend);
        } else if (pathname === "/config.js") {
          res.writeHead(200, {
            "Content-Type": "text/javascript",
            "Cache-Control": "no-store",
          });
          res.end(
            'window.cisysConfig = { apiUrl: location.origin + "/api", keycloakUrl: location.origin };\n',
          );
        } else {
          server.middlewares(req, res);
        }
      });
      // Sign-in fails over http from other machines, so send their page loads on.
      server.middlewares.use((req, res, next) => {
        const host = URL.parse(`http://${req.headers.host}`);
        if (
          req.method === "GET" &&
          req.headers.accept?.includes("text/html") &&
          req.headers["x-forwarded-proto"] !== "https" &&
          host &&
          !["localhost", "127.0.0.1", "[::1]"].includes(host.hostname)
        ) {
          res.writeHead(302, {
            Location: `https://${host.hostname}:${port}${req.url}`,
          });
          res.end();
          return;
        }
        next();
      });
      // Live reload uses a WebSocket, which Vite accepts on its own server.
      secure.on("upgrade", (...args) => plain.emit("upgrade", ...args));
      secure.on("error", (error) =>
        server.config.logger.error(`HTTPS on ${port}: ${error.message}`),
      );
      plain.once("listening", () => secure.listen(port, "0.0.0.0"));
      plain.once("close", () => {
        secure.close();
        secure.closeAllConnections();
      });
    },
  };
}
