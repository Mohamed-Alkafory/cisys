/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

import { defineConfig, loadEnv } from "vite";
import tailwindcss from "@tailwindcss/vite";
import react from "@vitejs/plugin-react";
import { fileURLToPath, URL } from "node:url";
import { httpsForOtherMachines } from "./vite-https.js";

const allowedHosts = (
  loadEnv("development", fileURLToPath(new URL(".", import.meta.url)), "CISYS_")
    .CISYS_ALLOWED_HOSTS ?? ""
)
  .split(",")
  .map((host) => host.trim())
  .filter(Boolean);

export default defineConfig({
  plugins: [react(), tailwindcss(), httpsForOtherMachines(6443, allowedHosts)],
  resolve: { alias: { "@": fileURLToPath(new URL("./src", import.meta.url)) } },
  // The manual is bundled from docs/manual/<locale> at the repository root.
  server: {
    // billetsys uses 5173; cisys offsets its ports by 1000.
    port: 6173,
    strictPort: true,
    allowedHosts,
    fs: { allow: [fileURLToPath(new URL("../..", import.meta.url))] },
  },
});
