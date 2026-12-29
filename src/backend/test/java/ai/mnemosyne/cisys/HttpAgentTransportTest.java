/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HttpAgentTransportTest {
  @TempDir Path temp;

  private static String sha(byte[] data) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
  }

  private static HttpServer server(Handler handler) throws Exception {
    return server("/api/builder/builds/1/source", handler);
  }

  private static HttpServer server(String path, Handler handler) throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        path,
        exchange -> {
          try {
            handler.handle(exchange);
          } catch (Exception e) {
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
          }
        });
    server.start();
    return server;
  }

  private static HttpAgentTransport transport(HttpServer server) throws Exception {
    return new HttpAgentTransport(
        URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "cred", true);
  }

  private interface Handler {
    void handle(com.sun.net.httpserver.HttpExchange exchange) throws Exception;
  }

  @Test
  void retries503WithRetryAfterThenDownloadsTheSource() throws Exception {
    byte[] body = "source-archive".getBytes(StandardCharsets.UTF_8);
    String digest = sha(body);
    AtomicInteger requests = new AtomicInteger();
    HttpServer server =
        server(exchange -> {
          if (requests.incrementAndGet() <= 2) {
            exchange.getResponseHeaders().add("Retry-After", "0");
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
            return;
          }
          exchange.getResponseHeaders().add("X-Cisys-Source-Size", Integer.toString(body.length));
          exchange.getResponseHeaders().add("X-Cisys-Source-Sha256", digest);
          exchange.getResponseHeaders().add("X-Cisys-Revision", "rev-from-server");
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    try {
      HttpAgentTransport transport =
          new HttpAgentTransport(
              URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "cred", true);
      Path target = temp.resolve("source.tar");
      AgentTransport.Source source = transport.downloadSource(1, "session", target);
      assertEquals(3, requests.get());
      assertEquals(body.length, source.size());
      assertEquals(digest, source.sha256());
      assertEquals("rev-from-server", source.revision());
      assertArrayEquals(body, Files.readAllBytes(target));
    } finally {
      server.stop(0);
    }
  }

  @Test
  void persistent503StopsAfterBoundedAttempts() throws Exception {
    AtomicInteger requests = new AtomicInteger();
    HttpServer server =
        server(exchange -> {
          requests.incrementAndGet();
          exchange.getResponseHeaders().add("Retry-After", "0");
          exchange.sendResponseHeaders(503, -1);
          exchange.close();
        });
    try {
      HttpAgentTransport transport =
          new HttpAgentTransport(
              URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "cred", true);
      IOException failure =
          assertThrows(
              IOException.class,
              () -> transport.downloadSource(1, "session", temp.resolve("source.tar")));
      assertEquals(HttpAgentTransport.SOURCE_MAX_ATTEMPTS, requests.get());
      assertTrue(failure.getMessage().contains("503"), failure.getMessage());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void non503DownloadFailureIsNotRetried() throws Exception {
    AtomicInteger requests = new AtomicInteger();
    HttpServer server =
        server(exchange -> {
          requests.incrementAndGet();
          exchange.sendResponseHeaders(410, -1);
          exchange.close();
        });
    try {
      HttpAgentTransport transport =
          new HttpAgentTransport(
              URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "cred", true);
      IOException failure =
          assertThrows(
              IOException.class,
              () -> transport.downloadSource(1, "session", temp.resolve("source.tar")));
      assertEquals(1, requests.get());
      assertTrue(failure.getMessage().contains("410"), failure.getMessage());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void fatalSourceStatusesAreTerminalAndNotRetried() throws Exception {
    for (int status : new int[] {401, 403, 404, 409}) {
      AtomicInteger requests = new AtomicInteger();
      HttpServer server =
          server(exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
          });
      try {
        AgentTransport.Fatal fatal =
            assertThrows(
                AgentTransport.Fatal.class,
                () ->
                    transport(server)
                        .downloadSource(1, "session", temp.resolve("source-" + status + ".tar")));
        assertEquals(status, fatal.status);
        assertEquals(1, requests.get(), "a fatal source status must not be retried");
      } finally {
        server.stop(0);
      }
    }
  }

  @Test
  void cancellationInterruptsAHangingSourceDownload() throws Exception {
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    HttpServer server =
        server(exchange -> {
          entered.countDown();
          release.await(10, TimeUnit.SECONDS);
          exchange.close();
        });
    try {
      HttpAgentTransport transport = transport(server);
      Path target = temp.resolve("source.tar");
      long cancelAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(150);
      BooleanSupplier cancelled = () -> entered.getCount() == 0 && System.nanoTime() >= cancelAt;
      assertTimeoutPreemptively(
          Duration.ofSeconds(4),
          () -> {
            IOException failure =
                assertThrows(
                    IOException.class,
                    () -> transport.downloadSource(1, "session", target, cancelled));
            assertTrue(failure.getMessage().contains("cancelled"), failure.getMessage());
          });
    } finally {
      release.countDown();
      server.stop(0);
    }
  }

  @Test
  void cancellationInterruptsAHangingArtifactUpload() throws Exception {
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    HttpServer server =
        server(
            "/api/builder/builds/1/artifacts",
            exchange -> {
              entered.countDown();
              release.await(10, TimeUnit.SECONDS);
              exchange.close();
            });
    try {
      HttpAgentTransport transport = transport(server);
      Path archive = temp.resolve("artifacts.tar");
      Files.writeString(archive, "tar");
      long cancelAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(150);
      BooleanSupplier cancelled = () -> entered.getCount() == 0 && System.nanoTime() >= cancelAt;
      assertTimeoutPreemptively(
          Duration.ofSeconds(4),
          () -> {
            IOException failure =
                assertThrows(
                    IOException.class,
                    () -> transport.uploadArtifacts(1, "session", archive, List.of(), cancelled));
            assertTrue(failure.getMessage().contains("cancelled"), failure.getMessage());
          });
    } finally {
      release.countDown();
      server.stop(0);
    }
  }

  @Test
  void cancellationInterruptsAHangingLogUpload() throws Exception {
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    HttpServer server =
        server(
            "/api/builder/builds/1/log",
            exchange -> {
              entered.countDown();
              release.await(10, TimeUnit.SECONDS);
              exchange.close();
            });
    try {
      HttpAgentTransport transport = transport(server);
      byte[] data = new byte[] {1};
      long cancelAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(150);
      BooleanSupplier cancelled = () -> entered.getCount() == 0 && System.nanoTime() >= cancelAt;
      assertTimeoutPreemptively(
          Duration.ofSeconds(4),
          () -> {
            IOException failure =
                assertThrows(
                    IOException.class,
                    () -> transport.uploadLog(1, "session", 0, sha(data), data, cancelled));
            assertTrue(failure.getMessage().contains("cancelled"), failure.getMessage());
          });
    } finally {
      release.countDown();
      server.stop(0);
    }
  }

  @Test
  void interruptionCancelsAHangingLogUploadAndIsPreserved() throws Exception {
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    HttpServer server =
        server(
            "/api/builder/builds/1/log",
            exchange -> {
              entered.countDown();
              release.await(10, TimeUnit.SECONDS);
              exchange.close();
            });
    try {
      HttpAgentTransport transport = transport(server);
      byte[] data = new byte[] {1};
      AtomicReference<Throwable> failure = new AtomicReference<>();
      AtomicBoolean interrupted = new AtomicBoolean();
      Thread worker =
          new Thread(() -> {
            try {
              transport.uploadLog(1, "session", 0, sha(data), data);
            } catch (Throwable t) {
              failure.set(t);
            } finally {
              interrupted.set(Thread.currentThread().isInterrupted());
            }
          });
      worker.start();
      assertTrue(entered.await(2, TimeUnit.SECONDS));
      worker.interrupt();
      worker.join(2000);
      assertFalse(worker.isAlive(), "an interrupted log upload must return promptly");
      assertInstanceOf(InterruptedException.class, failure.get());
      assertTrue(interrupted.get(), "the interrupt flag must be restored");
    } finally {
      release.countDown();
      server.stop(0);
    }
  }

  @Test
  void releasePostsTheSessionAndAcceptsNoContent() throws Exception {
    java.util.concurrent.atomic.AtomicReference<String> seen =
        new java.util.concurrent.atomic.AtomicReference<>();
    HttpServer server =
        server(
            "/api/builder/release",
            exchange -> {
              assertEquals("POST", exchange.getRequestMethod());
              assertEquals("Bearer cred", exchange.getRequestHeaders().getFirst("Authorization"));
              seen.set(
                  new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
              exchange.sendResponseHeaders(204, -1);
              exchange.close();
            });
    try {
      transport(server).release("session-a");
      assertTrue(seen.get().contains("\"sessionId\":\"session-a\""), seen.get());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void heartbeatReportsTheConfiguredVersion() throws Exception {
    java.util.concurrent.atomic.AtomicReference<String> seen =
        new java.util.concurrent.atomic.AtomicReference<>();
    HttpServer server =
        server(
            "/api/builder/heartbeat",
            exchange -> {
              seen.set(
                  new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
              byte[] body =
                  "{\"builderId\":42,\"status\":\"ONLINE\",\"serverTime\":\"2026-01-01T00:00:00Z\",\"leaseSeconds\":30}"
                      .getBytes(StandardCharsets.UTF_8);
              exchange.sendResponseHeaders(200, body.length);
              exchange.getResponseBody().write(body);
              exchange.close();
            });
    try {
      HttpAgentTransport transport =
          new HttpAgentTransport(
              URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
              "cred",
              true,
              "1.2.3");
      AgentTransport.Heartbeat heartbeat = transport.heartbeat("session-a", 1, List.of());
      assertEquals(42, heartbeat.builderId());
      assertTrue(seen.get().contains("\"version\":\"1.2.3\""), seen.get());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void fatalLogStatusesCancelThroughFatalAndPreserveGap409() throws Exception {
    for (int status : new int[] {401, 403, 404}) {
      HttpServer server =
          server(
              "/api/builder/builds/1/log",
              exchange -> {
                exchange.sendResponseHeaders(status, -1);
                exchange.close();
              });
      try {
        AgentTransport.Fatal fatal =
            assertThrows(
                AgentTransport.Fatal.class,
                () ->
                    transport(server)
                        .uploadLog(1, "session", 0, sha(new byte[] {1}), new byte[] {1}));
        assertEquals(status, fatal.status);
      } finally {
        server.stop(0);
      }
    }

    HttpServer conflict =
        server(
            "/api/builder/builds/1/log",
            exchange -> {
              byte[] body = "{\"code\":\"SESSION_MISMATCH\"}".getBytes(StandardCharsets.UTF_8);
              exchange.sendResponseHeaders(409, body.length);
              exchange.getResponseBody().write(body);
              exchange.close();
            });
    try {
      AgentTransport.Fatal fatal =
          assertThrows(
              AgentTransport.Fatal.class,
              () ->
                  transport(conflict)
                      .uploadLog(1, "session", 0, sha(new byte[] {1}), new byte[] {1}));
      assertEquals(409, fatal.status);
    } finally {
      conflict.stop(0);
    }

    HttpServer gap =
        server(
            "/api/builder/builds/1/log",
            exchange -> {
              byte[] body = "{\"expectedOffset\":12}".getBytes(StandardCharsets.UTF_8);
              exchange.sendResponseHeaders(409, body.length);
              exchange.getResponseBody().write(body);
              exchange.close();
            });
    try {
      AgentTransport.Gap expected =
          assertThrows(
              AgentTransport.Gap.class,
              () -> transport(gap).uploadLog(1, "session", 0, sha(new byte[] {1}), new byte[] {1}));
      assertEquals(12, expected.expectedOffset);
    } finally {
      gap.stop(0);
    }
  }

  @Test
  void fatalArtifactStatusesBecomeFatal() throws Exception {
    Path archive = temp.resolve("artifacts.tar");
    Files.writeString(archive, "tar");
    for (int status : new int[] {401, 403, 404, 409}) {
      HttpServer server =
          server(
              "/api/builder/builds/1/artifacts",
              exchange -> {
                exchange.sendResponseHeaders(status, -1);
                exchange.close();
              });
      try {
        AgentTransport.Fatal fatal =
            assertThrows(
                AgentTransport.Fatal.class,
                () -> transport(server).uploadArtifacts(1, "session", archive, List.of()));
        assertEquals(status, fatal.status);
      } finally {
        server.stop(0);
      }
    }
  }

  @Test
  void retryAfterIsParsedSafelyAndCapped() {
    assertEquals(1, HttpAgentTransport.retryAfterSeconds(null, 1));
    assertEquals(0, HttpAgentTransport.retryAfterSeconds("0", 1));
    assertEquals(2, HttpAgentTransport.retryAfterSeconds(" 2 ", 1));
    assertEquals(1, HttpAgentTransport.retryAfterSeconds("-5", 1));
    assertEquals(1, HttpAgentTransport.retryAfterSeconds("not-a-number", 1));
    assertEquals(1, HttpAgentTransport.retryAfterSeconds("2.5", 1));
    assertEquals(
        HttpAgentTransport.SOURCE_MAX_RETRY_SECONDS,
        HttpAgentTransport.retryAfterSeconds("999999", 1));
  }

  @Test
  void artifactMapIsEncodedSoNonAsciiNamesReachTheServer() throws Exception {
    java.util.concurrent.atomic.AtomicReference<String> seen =
        new java.util.concurrent.atomic.AtomicReference<>();
    HttpServer server =
        server(
            "/api/builder/builds/1/artifacts",
            exchange -> {
              String header = exchange.getRequestHeaders().getFirst("X-Cisys-Artifact-Map");
              seen.set(header);
              byte[] requestBody = exchange.getRequestBody().readAllBytes();
              assertEquals(3, requestBody.length);
              byte[] body =
                  "{\"files\":1,\"bytes\":3,\"truncated\":false,\"notes\":[]}"
                      .getBytes(StandardCharsets.UTF_8);
              exchange.sendResponseHeaders(200, body.length);
              exchange.getResponseBody().write(body);
              exchange.close();
            });
    try {
      Path archive = temp.resolve("artifacts.tar");
      Files.writeString(archive, "tar");
      AgentTransport.Artifacts result =
          transport(server)
              .uploadArtifacts(1, "session", archive, List.of(new Workflow.Artifact("报告", "out")));
      assertEquals(1, result.files());
      String header = seen.get();
      assertTrue(header != null && header.chars().allMatch(c -> c < 128), header);
      String decoded = new String(Base64.getUrlDecoder().decode(header), StandardCharsets.UTF_8);
      assertTrue(decoded.contains("报告"), decoded);
    } finally {
      server.stop(0);
    }
  }
}
