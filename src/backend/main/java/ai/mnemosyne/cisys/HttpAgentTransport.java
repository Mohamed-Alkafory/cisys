/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import tools.jackson.databind.json.JsonMapper;

/** The HTTP implementation of the agent protocol. TLS is required unless explicitly disabled. */
final class HttpAgentTransport implements AgentTransport {
  private static final Duration TIMEOUT = Duration.ofSeconds(60);

  /**
   * Preparing a source archive or storing an artifact upload can take much longer than a control
   * request; the server allows the artifact transaction 30 minutes.
   */
  private static final Duration TRANSFER_TIMEOUT = Duration.ofMinutes(30);

  private final URI base;
  private final String credential;
  private final String version;
  private final HttpClient client;
  private final JsonMapper json = new JsonMapper();

  HttpAgentTransport(URI base, String credential, boolean insecure) {
    this(base, credential, insecure, null);
  }

  HttpAgentTransport(URI base, String credential, boolean insecure, String version) {
    if (!"https".equalsIgnoreCase(base.getScheme()) && !insecure) {
      throw new IllegalArgumentException("The builder server URL must use https");
    }
    if (!"http".equalsIgnoreCase(base.getScheme()) && !"https".equalsIgnoreCase(base.getScheme())) {
      throw new IllegalArgumentException("The builder server URL must be http or https");
    }
    this.base = base;
    this.credential = credential;
    this.version = version;
    this.client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
  }

  @Override
  public ClaimResult claim(String session, int slots, List<Long> running) throws Exception {
    Map<String, Object> body = new HashMap<>();
    body.put("sessionId", session);
    body.put("slots", slots);
    body.put("running", running);
    Map<String, Object> root = json("POST", "/api/builder/claim", body);
    List<Job> jobs = new ArrayList<>();
    for (Object item : list(root.get("jobs"))) {
      jobs.add(job(map(item)));
    }
    List<Long> kill = new ArrayList<>();
    for (Object item : list(root.get("kill"))) {
      kill.add(((Number) item).longValue());
    }
    return new ClaimResult(jobs, kill);
  }

  @Override
  public Heartbeat heartbeat(String session, int slots, List<Long> running) throws Exception {
    Map<String, Object> body = new HashMap<>();
    body.put("sessionId", session);
    body.put("slots", slots);
    body.put("running", running);
    if (version != null && !version.isBlank()) {
      body.put("version", version);
    }
    Map<String, Object> root = json("POST", "/api/builder/heartbeat", body);
    long builderId = longNumber(root.get("builderId"));
    String status = String.valueOf(root.get("status"));
    Instant serverTime =
        root.get("serverTime") == null
            ? null
            : Instant.parse(String.valueOf(root.get("serverTime")));
    long leaseSeconds = longNumber(root.get("leaseSeconds"));
    return new Heartbeat(builderId, status, serverTime, leaseSeconds);
  }

  private static long longNumber(Object value) {
    return value == null ? 0 : ((Number) value).longValue();
  }

  static final int SOURCE_MAX_ATTEMPTS = 5;
  static final long SOURCE_DEFAULT_RETRY_SECONDS = 1;
  static final long SOURCE_MAX_RETRY_SECONDS = 30;

  @Override
  public Source downloadSource(long buildId, String session, Path target) throws Exception {
    return downloadSource(buildId, session, target, () -> false);
  }

  @Override
  public Source downloadSource(long buildId, String session, Path target, BooleanSupplier cancelled)
      throws Exception {
    for (int attempt = 1; ; attempt++) {
      if (isCancelled(cancelled)) {
        throw new IOException("The source download was cancelled");
      }
      Files.deleteIfExists(target);
      HttpRequest request =
          request("/api/builder/builds/" + buildId + "/source", TRANSFER_TIMEOUT)
              .header("X-Cisys-Session", session)
              .GET()
              .build();
      HttpResponse<Path> response =
          send(
              request,
              HttpResponse.BodyHandlers.ofFile(
                  target,
                  StandardOpenOption.CREATE,
                  StandardOpenOption.TRUNCATE_EXISTING,
                  StandardOpenOption.WRITE),
              cancelled);
      if (response.statusCode() == 503) {
        long waitSeconds =
            retryAfterSeconds(
                response.headers().firstValue("Retry-After").orElse(null),
                SOURCE_DEFAULT_RETRY_SECONDS);
        Files.deleteIfExists(target);
        if (attempt >= SOURCE_MAX_ATTEMPTS) {
          throw new IOException("Source download failed with 503 after " + attempt + " attempts");
        }
        waitBeforeRetry(waitSeconds, cancelled);
        continue;
      }
      if (response.statusCode() != 200) {
        int status = response.statusCode();
        Files.deleteIfExists(target);
        if (AgentFailurePolicy.fatal(status)) {
          throw new Fatal(status, "The builder server returned " + status);
        }
        throw new IOException("Source download failed with " + status);
      }
      try {
        long expected =
            Long.parseLong(response.headers().firstValue("X-Cisys-Source-Size").orElseThrow());
        String sha = response.headers().firstValue("X-Cisys-Source-Sha256").orElseThrow();
        String revision = response.headers().firstValue("X-Cisys-Revision").orElse(null);
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        long total = 0;
        try (InputStream in = Files.newInputStream(target)) {
          byte[] buffer = new byte[64 * 1024];
          int read;
          while ((read = in.read(buffer)) > 0) {
            digest.update(buffer, 0, read);
            total += read;
          }
        }
        String actual = HexFormat.of().formatHex(digest.digest());
        if (total != expected || !actual.equalsIgnoreCase(sha)) {
          throw new IOException("The downloaded source archive does not match its manifest");
        }
        return new Source(total, actual, 0, revision);
      } catch (Exception e) {
        Files.deleteIfExists(target);
        throw e;
      }
    }
  }

  /**
   * Runs a transfer asynchronously and aborts it on cancellation, so a server that accepts the
   * connection and never answers cannot hold the job slot until the 30 minute transfer timeout.
   */
  private <T> HttpResponse<T> send(
      HttpRequest request, HttpResponse.BodyHandler<T> bodyHandler, BooleanSupplier cancelled)
      throws Exception {
    if (isCancelled(cancelled)) {
      throw new IOException("The transfer was cancelled");
    }
    CompletableFuture<HttpResponse<T>> future = client.sendAsync(request, bodyHandler);
    while (true) {
      if (isCancelled(cancelled)) {
        future.cancel(true);
        throw new IOException("The transfer was cancelled");
      }
      try {
        return future.get(25, TimeUnit.MILLISECONDS);
      } catch (TimeoutException e) {
        // Poll cancellation and wait again.
      } catch (InterruptedException e) {
        future.cancel(true);
        Thread.currentThread().interrupt();
        throw e;
      } catch (CancellationException e) {
        throw new IOException("The transfer was cancelled", e);
      } catch (ExecutionException e) {
        Throwable cause = e.getCause();
        if (cause instanceof Exception exception) {
          throw exception;
        }
        if (cause instanceof Error error) {
          throw error;
        }
        throw new RuntimeException(cause);
      }
    }
  }

  private static boolean isCancelled(BooleanSupplier cancelled) {
    return cancelled != null && cancelled.getAsBoolean();
  }

  private static void waitBeforeRetry(long seconds, BooleanSupplier cancelled) throws Exception {
    long remainingMillis = Math.max(0L, seconds) * 1000L;
    while (remainingMillis > 0) {
      if (isCancelled(cancelled)) {
        throw new IOException("The source download was cancelled");
      }
      long wait = Math.min(remainingMillis, 100L);
      try {
        Thread.sleep(wait);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw e;
      }
      remainingMillis -= wait;
    }
    if (isCancelled(cancelled)) {
      throw new IOException("The source download was cancelled");
    }
  }

  /** Parses Retry-After seconds safely, falling back for invalid values and capping the wait. */
  static long retryAfterSeconds(String value, long fallback) {
    if (value == null) {
      return fallback;
    }
    try {
      long seconds = Long.parseLong(value.strip());
      return seconds < 0 ? fallback : Math.min(seconds, SOURCE_MAX_RETRY_SECONDS);
    } catch (NumberFormatException e) {
      return fallback;
    }
  }

  @Override
  public void started(long buildId, String session) throws Exception {
    json("POST", "/api/builder/builds/" + buildId + "/started", sessionBody(session));
  }

  @Override
  public void release(String session) throws Exception {
    json("POST", "/api/builder/release", sessionBody(session));
  }

  @Override
  public Lease lease(long buildId, String session) throws Exception {
    Map<String, Object> root =
        json("POST", "/api/builder/builds/" + buildId + "/lease", sessionBody(session));
    return new Lease(
        Boolean.TRUE.equals(root.get("cancelRequested")),
        Instant.parse(String.valueOf(root.get("deadline"))));
  }

  @Override
  public void complete(
      long buildId,
      String session,
      String status,
      Integer exitCode,
      String imageDigest,
      boolean logTruncated,
      String failureReason,
      long logBytes,
      String revision,
      String workflow,
      String image,
      String dockerfile)
      throws Exception {
    Map<String, Object> body = new HashMap<>();
    body.put("sessionId", session);
    body.put("status", status);
    body.put("exitCode", exitCode);
    body.put("imageDigest", imageDigest);
    body.put("logTruncated", logTruncated);
    body.put("failureReason", failureReason);
    body.put("logBytes", logBytes);
    body.put("revision", revision);
    body.put("workflow", workflow);
    body.put("image", image);
    body.put("dockerfile", dockerfile);
    json("POST", "/api/builder/builds/" + buildId + "/complete", body);
  }

  @Override
  public Artifacts uploadArtifacts(
      long buildId, String session, Path archive, List<Workflow.Artifact> artifacts)
      throws Exception {
    return uploadArtifacts(buildId, session, archive, artifacts, () -> false);
  }

  @Override
  public Artifacts uploadArtifacts(
      long buildId,
      String session,
      Path archive,
      List<Workflow.Artifact> artifacts,
      BooleanSupplier cancelled)
      throws Exception {
    String map =
        Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(json.writeValueAsString(artifacts).getBytes(StandardCharsets.UTF_8));
    HttpRequest request =
        request("/api/builder/builds/" + buildId + "/artifacts", TRANSFER_TIMEOUT)
            .header("X-Cisys-Session", session)
            .header("X-Cisys-Artifact-Map", map)
            .header("Content-Type", "application/octet-stream")
            .POST(HttpRequest.BodyPublishers.ofFile(archive))
            .build();
    HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString(), cancelled);
    if (response.statusCode() / 100 != 2) {
      int status = response.statusCode();
      if (AgentFailurePolicy.fatal(status)) {
        throw new Fatal(status, "The artifact upload was rejected with " + status);
      }
      throw new IOException("The artifact upload was rejected with " + status);
    }
    Map<String, Object> root = json(response.body());
    List<String> notes = new ArrayList<>();
    for (Object note : list(root.get("notes"))) {
      notes.add(String.valueOf(note));
    }
    return new Artifacts(
        ((Number) root.get("files")).intValue(),
        ((Number) root.get("bytes")).longValue(),
        Boolean.TRUE.equals(root.get("truncated")),
        notes);
  }

  @Override
  public long uploadLog(long buildId, String session, long offset, String sha256, byte[] data)
      throws Exception {
    return uploadLog(buildId, session, offset, sha256, data, () -> false);
  }

  @Override
  public long uploadLog(
      long buildId,
      String session,
      long offset,
      String sha256,
      byte[] data,
      BooleanSupplier cancelled)
      throws Exception {
    HttpRequest request =
        request("/api/builder/builds/" + buildId + "/log")
            .header("X-Cisys-Session", session)
            .header("X-Cisys-Log-Offset", Long.toString(offset))
            .header("X-Cisys-Log-Sha256", sha256)
            .header("Content-Type", "application/octet-stream")
            .POST(HttpRequest.BodyPublishers.ofByteArray(data))
            .build();
    HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString(), cancelled);
    int code = response.statusCode();
    if (code == 200) {
      Map<String, Object> root = json(response.body());
      return ((Number) root.get("offset")).longValue();
    }
    if (code == 409) {
      Map<String, Object> root = null;
      try {
        root = json(response.body());
      } catch (Exception ignored) {
        // A 409 without a gap body is a fatal session/build conflict, not a log offset gap.
      }
      Object expected = root == null ? null : root.get("expectedOffset");
      if (expected instanceof Number number) {
        throw new Gap(number.longValue());
      }
      throw new Fatal(code, "The builder server returned " + code);
    }
    if (code == 429) {
      long retry = retryAfterSeconds(response.headers().firstValue("Retry-After").orElse(null), 1);
      throw new Retry(retry);
    }
    if (code == 413) {
      throw new TooLarge();
    }
    if (AgentFailurePolicy.fatal(code)) {
      throw new Fatal(code, "The builder server returned " + code);
    }
    throw new IOException("The log chunk was rejected with " + code);
  }

  private Map<String, Object> json(String method, String path, Object body) throws Exception {
    String payload = json.writeValueAsString(body);
    HttpRequest request =
        request(path)
            .header("Content-Type", "application/json")
            .method(method, HttpRequest.BodyPublishers.ofString(payload))
            .build();
    HttpResponse<String> response;
    try {
      response = client.send(request, HttpResponse.BodyHandlers.ofString());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw e;
    } catch (IOException e) {
      throw new Retryable("The builder server is unreachable", e);
    }
    if (AgentFailurePolicy.fatal(response.statusCode())) {
      throw new Fatal(
          response.statusCode(), "The builder server returned " + response.statusCode());
    }
    if (response.statusCode() / 100 != 2) {
      throw new Retryable("The builder server returned " + response.statusCode(), null);
    }
    return json(response.body());
  }

  private HttpRequest.Builder request(String path) {
    return request(path, TIMEOUT);
  }

  private HttpRequest.Builder request(String path, Duration timeout) {
    return HttpRequest.newBuilder(uri(path))
        .timeout(timeout)
        .header("Authorization", "Bearer " + credential);
  }

  /** Keeps a sub-path prefix on the configured server URL intact. */
  private URI uri(String path) {
    String prefix = base.getPath() == null ? "" : base.getPath();
    while (prefix.endsWith("/")) {
      prefix = prefix.substring(0, prefix.length() - 1);
    }
    String suffix = path.startsWith("/") ? path : "/" + path;
    try {
      return new URI(
          base.getScheme(),
          base.getUserInfo(),
          base.getHost(),
          base.getPort(),
          prefix + suffix,
          null,
          null);
    } catch (URISyntaxException e) {
      throw new IllegalArgumentException("Invalid builder server URL", e);
    }
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> json(String body) throws Exception {
    return json.readValue(body == null || body.isBlank() ? "{}" : body, Map.class);
  }

  private static Map<String, Object> sessionBody(String session) {
    return Map.of("sessionId", session);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> map(Object value) {
    return (Map<String, Object>) value;
  }

  @SuppressWarnings("unchecked")
  private static List<Object> list(Object value) {
    return value == null ? List.of() : (List<Object>) value;
  }

  private static Job job(Map<String, Object> job) {
    Map<String, Object> limits = map(job.get("limits"));
    return new Job(
        ((Number) job.get("buildId")).longValue(),
        string(job.get("branch")),
        string(job.get("revision")),
        number(limits.get("checkoutMib")),
        number(limits.get("checkoutFiles")),
        number(limits.get("memoryMib")),
        number(limits.get("cpus")),
        number(limits.get("pids")),
        ((Number) job.get("timeoutSeconds")).longValue(),
        ((Number) job.get("logMaxBytes")).longValue(),
        ((Number) job.get("logOffset")).longValue(),
        integers(job.get("networkPorts")),
        strings(job.get("allowlist")),
        strings(job.get("allowedImages")),
        Instant.parse(String.valueOf(job.get("deadline"))));
  }

  private static int number(Object value) {
    return ((Number) value).intValue();
  }

  private static List<Integer> integers(Object value) {
    if (value == null) {
      return null;
    }
    List<Integer> out = new ArrayList<>();
    for (Object item : list(value)) {
      out.add(((Number) item).intValue());
    }
    return out;
  }

  private static String string(Object value) {
    return value == null ? null : String.valueOf(value);
  }

  private static List<String> strings(Object value) {
    List<String> out = new ArrayList<>();
    for (Object item : list(value)) {
      out.add(String.valueOf(item));
    }
    return out;
  }
}
