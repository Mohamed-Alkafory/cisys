/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Chunked build-log upload: ordering, checksums, rate limit and completion comparison. */
@QuarkusTest
class BuilderLogUploadTest {
  private static final String CREDENTIAL = "builder-log-credential";
  private static final String SESSION = "session-a";

  @Inject BuilderControlPlane control;
  @Inject BuilderLogUploads uploads;
  @Inject BuildLogs logs;
  @Inject DataSource dataSource;
  @Inject MeterRegistry registry;
  @Inject BuildMetrics buildMetrics;

  Long builder;
  Long project;
  Long build;

  @BeforeEach
  void setup() {
    control = io.quarkus.arc.ClientProxy.unwrap(control);
    uploads = io.quarkus.arc.ClientProxy.unwrap(uploads);
    logs = io.quarkus.arc.ClientProxy.unwrap(logs);
    buildMetrics = io.quarkus.arc.ClientProxy.unwrap(buildMetrics);
    uploads.minIntervalMillis = 0;
    uploads.reset();
    QuarkusTransaction.requiringNew()
        .run(() -> {
          AuditEvent.deleteAll();
          Build.deleteAll();
          BuilderEnrollment.deleteAll();
          Builder.deleteAll();
          Project.deleteAll();
        });
    builder =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Builder b = new Builder();
              b.name = "builder-" + java.util.UUID.randomUUID().toString().substring(0, 8);
              b.slots = 1;
              b.status = Builder.Status.ONLINE;
              b.credentialHash = BuilderTokens.hash(CREDENTIAL);
              b.createdAt = Instant.now();
              b.persistAndFlush();
              return b.id;
            });
    project =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Project p = new Project();
              p.name = "project-" + java.util.UUID.randomUUID();
              p.ownerSubject = "owner";
              p.repositoryUrl = "https://github.com/example/" + java.util.UUID.randomUUID();
              p.privateRepository = false;
              p.persistAndFlush();
              return p.id;
            });
    build =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Build b = new Build();
              b.projectId = project;
              b.number = System.nanoTime();
              b.status = Build.Status.QUEUED;
              b.location = Build.Location.REMOTE;
              b.trigger = Build.Trigger.MANUAL;
              b.requestedAt = Instant.now();
              b.repositoryUrl = "https://github.com/example/repo.git";
              b.branch = "main";
              b.revision = "abc" + System.nanoTime();
              b.persistAndFlush();
              return b.id;
            });
    QuarkusTransaction.requiringNew()
        .call(() -> control.claim(builder, SESSION, 1, List.of(), true));
  }

  @AfterEach
  void cleanup() {
    uploads.minIntervalMillis = 0;
    uploads.maxChunkBytes = 1_048_576;
    uploads.maxBytesPerSecond = 0;
    uploads.logMaxBytes = 1_073_741_824;
    uploads.reset();
    QuarkusTransaction.requiringNew()
        .run(() -> {
          AuditEvent.deleteAll();
          Build.deleteAll();
          BuilderEnrollment.deleteAll();
          Builder.deleteAll();
          Project.deleteAll();
        });
  }

  @Test
  void uploadMetricsCountAcceptedBytesRejectionsAndBoundedLabels() {
    double acceptedBefore = transferCount("log", "accepted", "other");
    double bytesBefore = transferBytes("log");

    byte[] data = utf8("hello\n");
    assertEquals(200, upload(0, BuilderLogUploads.hex(data), data, SESSION).statusCode());
    assertEquals(acceptedBefore + 1, transferCount("log", "accepted", "other"));
    assertEquals(bytesBefore + data.length, transferBytes("log"));
    assertEquals(
        Set.of("kind", "result", "reason"),
        tagKeys("cisys.builds.transfers", "kind", "log", "result", "accepted", "reason", "other"));
    assertEquals(Set.of("kind"), tagKeys("cisys.builds.transfer.bytes", "kind", "log"));
    assertEquals(bytesBefore + data.length, transferBytes("log"), "accepted bytes counted once");

    double gapBefore = transferCount("log", "rejected", "gap");
    byte[] wrongOffset = utf8("x");
    assertEquals(
        409, upload(5, BuilderLogUploads.hex(wrongOffset), wrongOffset, SESSION).statusCode());
    assertEquals(gapBefore + 1, transferCount("log", "rejected", "gap"));

    double checksumBefore = transferCount("log", "rejected", "checksum");
    assertEquals(400, upload(6, "0".repeat(64), data, SESSION).statusCode());
    assertEquals(checksumBefore + 1, transferCount("log", "rejected", "checksum"));

    uploads.minIntervalMillis = 60_000;
    byte[] fast = utf8("a");
    double rateBefore = transferCount("log", "rejected", "rate_limited");
    long bytesBeforeFast = (long) transferBytes("log");
    assertEquals(200, upload(6, BuilderLogUploads.hex(fast), fast, SESSION).statusCode());
    byte[] fastSecond = utf8("b");
    assertEquals(
        429, upload(7, BuilderLogUploads.hex(fastSecond), fastSecond, SESSION).statusCode());
    assertEquals(rateBefore + 1, transferCount("log", "rejected", "rate_limited"));
    assertEquals(bytesBeforeFast + 1, (long) transferBytes("log"));

    uploads.minIntervalMillis = 0;
    uploads.maxChunkBytes = 2;
    double tooLargeBefore = transferCount("log", "rejected", "too_large");
    byte[] big = utf8("abc");
    assertEquals(413, upload(7, BuilderLogUploads.hex(big), big, SESSION).statusCode());
    assertEquals(tooLargeBefore + 1, transferCount("log", "rejected", "too_large"));

    uploads.maxChunkBytes = 1_048_576;
    double notOwnerBefore = transferCount("log", "rejected", "not_owner");
    byte[] one = utf8("c");
    assertEquals(409, upload(7, BuilderLogUploads.hex(one), one, "other-session").statusCode());
    assertEquals(notOwnerBefore + 1, transferCount("log", "rejected", "not_owner"));
    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.getEntityManager()
                .createNativeQuery("update build set ownerid = ownerid + 1 where id = ?1")
                .setParameter(1, build)
                .executeUpdate());
    assertEquals(404, upload(7, BuilderLogUploads.hex(one), one, SESSION).statusCode());
    assertEquals(notOwnerBefore + 2, transferCount("log", "rejected", "not_owner"));

    double otherBefore = transferCount("log", "rejected", "other");
    given()
        .header("Authorization", "Bearer " + CREDENTIAL)
        .header("X-Cisys-Session", SESSION)
        .header("X-Cisys-Log-Sha256", BuilderLogUploads.hex(one))
        .contentType("application/octet-stream")
        .body(one)
        .post("/api/builder/builds/" + build + "/log")
        .then()
        .statusCode(400);
    assertEquals(otherBefore + 1, transferCount("log", "rejected", "other"));
  }

  @Test
  void unexpectedLogUploadFailureIsRecordedOnceAndMetricsFailuresDoNotBreakUploads() {
    double failedBefore = transferCount("log", "failed", "other");
    assertThrows(
        NullPointerException.class,
        () -> uploads.upload(builder, build, SESSION, 0, BuilderLogUploads.hex(new byte[0]), null));
    assertEquals(failedBefore + 1, transferCount("log", "failed", "other"));

    MeterRegistry saved = buildMetrics.registry;
    buildMetrics.registry = null;
    try {
      byte[] data = utf8("safe\n");
      assertEquals(200, upload(0, BuilderLogUploads.hex(data), data, SESSION).statusCode());
      assertEquals("safe\n", logs.readAll(build));
      assertEquals(
          400, upload(6, "0".repeat(64), data, SESSION).statusCode(), "validation still works");
    } finally {
      buildMetrics.registry = saved;
    }
  }

  @Test
  void authFailuresAndUnrelatedBuilderProtocolRequestsAreNotTransfers() {
    String[] categories =
        new String[] {
          "accepted:other", "rejected:too_large", "rejected:checksum", "rejected:gap",
          "rejected:rate_limited", "rejected:not_owner", "rejected:other", "failed:other"
        };
    double[] before = new double[categories.length];
    for (int i = 0; i < categories.length; i++) {
      String[] parts = categories[i].split(":");
      before[i] = transferCount("log", parts[0], parts[1]);
    }
    byte[] data = utf8("x");
    given()
        .header("Authorization", "Bearer wrong")
        .header("X-Cisys-Session", SESSION)
        .header("X-Cisys-Log-Offset", "0")
        .header("X-Cisys-Log-Sha256", BuilderLogUploads.hex(data))
        .contentType("application/octet-stream")
        .body(data)
        .post("/api/builder/builds/" + build + "/log")
        .then()
        .statusCode(401);
    given()
        .header("Authorization", "Bearer " + CREDENTIAL)
        .contentType("application/json")
        .body(
            java.util.Map.of(
                "sessionId", SESSION, "version", "1.0", "slots", 1, "running", List.of()))
        .post("/api/builder/heartbeat")
        .then()
        .statusCode(200);
    for (int i = 0; i < categories.length; i++) {
      String[] parts = categories[i].split(":");
      assertEquals(
          before[i], transferCount("log", parts[0], parts[1]), "must not count " + categories[i]);
    }
  }

  private double transferCount(String kind, String result, String reason) {
    Counter counter =
        registry
            .find("cisys.builds.transfers")
            .tags("kind", kind, "result", result, "reason", reason)
            .counter();
    return counter == null ? 0 : counter.count();
  }

  private double transferBytes(String kind) {
    Counter counter = registry.find("cisys.builds.transfer.bytes").tag("kind", kind).counter();
    return counter == null ? 0 : counter.count();
  }

  private Set<String> tagKeys(String name, String... tags) {
    Meter meter = registry.find(name).tags(tags).meter();
    assertTrue(meter != null, "missing meter " + name);
    return meter.getId().getTags().stream().map(tag -> tag.getKey()).collect(Collectors.toSet());
  }

  private byte[] utf8(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }

  private Response upload(long offset, String sha, byte[] body, String session) {
    return given()
        .header("Authorization", "Bearer " + CREDENTIAL)
        .header("X-Cisys-Session", session)
        .header("X-Cisys-Log-Offset", Long.toString(offset))
        .header("X-Cisys-Log-Sha256", sha)
        .contentType("application/octet-stream")
        .body(body)
        .post("/api/builder/builds/" + build + "/log");
  }

  @Test
  void appendsAnOrderedChunkAndAdvertisesTheInterval() {
    byte[] data = utf8("hello\n");
    Response response = upload(0, BuilderLogUploads.hex(data), data, SESSION);
    assertEquals(200, response.statusCode());
    assertEquals(6L, ((Number) response.path("offset")).longValue());
    assertTrue(response.header("X-Cisys-Log-Min-Interval-Ms") != null);
    assertEquals("hello\n", logs.readAll(build));

    byte[] more = utf8("world\n");
    Response second = upload(6, BuilderLogUploads.hex(more), more, SESSION);
    assertEquals(200, second.statusCode());
    assertEquals("hello\nworld\n", logs.readAll(build));
  }

  @Test
  void anOutOfOrderChunkReturnsTheExpectedOffset() {
    Response response = upload(5, BuilderLogUploads.hex(utf8("x")), utf8("x"), SESSION);
    assertEquals(409, response.statusCode());
    assertEquals(0L, ((Number) response.path("expectedOffset")).longValue());
    assertEquals("", logs.readAll(build));
  }

  @Test
  void aChecksumMismatchWritesNothing() {
    byte[] data = utf8("hello\n");
    Response response = upload(0, "0".repeat(64), data, SESSION);
    assertEquals(400, response.statusCode());
    assertEquals("", logs.readAll(build));
  }

  @Test
  void uploadingFasterThanTheIntervalIsRejected() {
    uploads.minIntervalMillis = 60_000;
    byte[] first = utf8("a");
    assertEquals(200, upload(0, BuilderLogUploads.hex(first), first, SESSION).statusCode());
    byte[] second = utf8("b");
    Response fast = upload(1, BuilderLogUploads.hex(second), second, SESSION);
    assertEquals(429, fast.statusCode());
    assertTrue(Long.parseLong(fast.header("Retry-After")) >= 1);
  }

  @Test
  void theWrongSessionGetsAConflictAndAnotherBuildersBuildIsNotFound() {
    byte[] data = utf8("x");
    Response wrongSession = upload(0, BuilderLogUploads.hex(data), data, "other-session");
    assertEquals(409, wrongSession.statusCode());
    assertEquals("SESSION_MISMATCH", wrongSession.path("code"));

    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.getEntityManager()
                .createNativeQuery("update build set ownerid = ownerid + 1 where id = ?1")
                .setParameter(1, build)
                .executeUpdate());
    assertEquals(404, upload(0, BuilderLogUploads.hex(data), data, SESSION).statusCode());
  }

  @Test
  void completionFlagsAnIncompleteLogButKeepsTheResult() {
    byte[] data = utf8("hello\n");
    upload(0, BuilderLogUploads.hex(data), data, SESSION);
    given()
        .header("Authorization", "Bearer " + CREDENTIAL)
        .contentType("application/json")
        .body(
            java.util.Map.of(
                "sessionId", SESSION, "status", "PASSED", "exitCode", 0, "logBytes", 6))
        .post("/api/builder/builds/" + build + "/complete")
        .then()
        .statusCode(200);
    Build stored = QuarkusTransaction.requiringNew().call(() -> Build.findById(build));
    assertEquals(Build.Status.PASSED, stored.status);
    assertFalse(stored.logIncomplete);
    assertFalse(
        logs.readAll(build).contains("uploaded log is incomplete"),
        "a matching byte count must not warn");
    assertEquals(
        0L,
        ((Number)
                Build.getEntityManager()
                    .createNativeQuery(
                        "select count(*) from auditevent where action = 'builder.log.incomplete'")
                    .getSingleResult())
            .longValue(),
        "a matching byte count must not write an integrity audit event");
  }

  @Test
  void aByteCountMismatchKeepsTheStatusAndFlagsTheLog() {
    byte[] data = utf8("hello\n");
    upload(0, BuilderLogUploads.hex(data), data, SESSION);
    given()
        .header("Authorization", "Bearer " + CREDENTIAL)
        .contentType("application/json")
        .body(
            java.util.Map.of(
                "sessionId", SESSION, "status", "FAILED", "exitCode", 1, "logBytes", 99))
        .post("/api/builder/builds/" + build + "/complete")
        .then()
        .statusCode(200);
    Build stored = QuarkusTransaction.requiringNew().call(() -> Build.findById(build));
    assertEquals(Build.Status.FAILED, stored.status);
    assertTrue(stored.logIncomplete);
    assertTrue(logs.readAll(build).contains("uploaded log is incomplete"));
    assertEquals(
        1L,
        ((Number)
                Build.getEntityManager()
                    .createNativeQuery(
                        "select count(*) from auditevent where action = 'builder.log.incomplete'")
                    .getSingleResult())
            .longValue());
  }

  @Test
  void aLogOverTheConfiguredTotalIsRejectedWith413() {
    uploads.maxChunkBytes = 1_048_576;
    uploads.logMaxBytes = 4;
    byte[] data = utf8("hello\n");
    Response response = upload(0, BuilderLogUploads.hex(data), data, SESSION);
    assertEquals(413, response.statusCode());
    assertEquals("", logs.readAll(build));
  }

  @Test
  void aChunkLargerThanTheLimitIsRejectedWith413() {
    uploads.maxChunkBytes = 4;
    byte[] data = utf8("hello");
    Response response = upload(0, BuilderLogUploads.hex(data), data, SESSION);
    assertEquals(413, response.statusCode());
    assertEquals("", logs.readAll(build));
  }

  @Test
  void thePerSecondByteCapReturns429() {
    uploads.maxBytesPerSecond = 4;
    byte[] tooMuch = utf8("abcde");
    Response fast = upload(0, BuilderLogUploads.hex(tooMuch), tooMuch, SESSION);
    assertEquals(429, fast.statusCode());
    assertTrue(Long.parseLong(fast.header("Retry-After")) >= 1);
    assertEquals("", logs.readAll(build));
  }

  @Test
  void anotherReplicaSharesTheMinimumInterval() {
    uploads.minIntervalMillis = 60_000;
    BuilderLogUploads replica = replica();
    byte[] first = utf8("a");
    assertEquals(
        1L,
        uploads.upload(builder, build, SESSION, 0, BuilderLogUploads.hex(first), first).offset());
    byte[] second = utf8("b");
    assertThrows(
        BuilderLogUploads.TooFast.class,
        () -> replica.upload(builder, build, SESSION, 1, BuilderLogUploads.hex(second), second));
    assertEquals("a", logs.readAll(build));
  }

  @Test
  void anotherReplicaSharesThePerSecondByteWindow() {
    uploads.minIntervalMillis = 0;
    uploads.maxBytesPerSecond = 4;
    BuilderLogUploads replica = replica();
    byte[] four = utf8("abcd");
    assertEquals(
        4L, uploads.upload(builder, build, SESSION, 0, BuilderLogUploads.hex(four), four).offset());
    byte[] one = utf8("e");
    assertThrows(
        BuilderLogUploads.TooFast.class,
        () -> replica.upload(builder, build, SESSION, 4, BuilderLogUploads.hex(one), one));
    assertEquals("abcd", logs.readAll(build));
  }

  @Test
  void concurrentReplicasCannotBothAppendOneOffset() throws Exception {
    uploads.minIntervalMillis = 0;
    uploads.maxBytesPerSecond = 0;
    BuilderLogUploads first = replica();
    BuilderLogUploads second = replica();
    byte[] a = utf8("first\n");
    byte[] b = utf8("second\n");
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<BuilderLogUploads.Uploaded> one =
          pool.submit(() -> {
            start.await();
            return first.upload(builder, build, SESSION, 0, BuilderLogUploads.hex(a), a);
          });
      Future<BuilderLogUploads.Uploaded> two =
          pool.submit(() -> {
            start.await();
            return second.upload(builder, build, SESSION, 0, BuilderLogUploads.hex(b), b);
          });
      start.countDown();
      int appended = 0;
      int gaps = 0;
      for (Future<BuilderLogUploads.Uploaded> result : List.of(one, two)) {
        try {
          result.get();
          appended++;
        } catch (ExecutionException e) {
          if (e.getCause() instanceof BuilderLogUploads.Gap) {
            gaps++;
          } else {
            throw e;
          }
        }
      }
      assertEquals(1, appended, "only one replica may append a chunk for an offset");
      assertEquals(1, gaps, "the losing replica must be told the new offset");
      String log = logs.readAll(build);
      assertTrue(log.equals("first\n") || log.equals("second\n"), "log was corrupted: " + log);
    } finally {
      pool.shutdownNow();
    }
  }

  private BuilderLogUploads replica() {
    BuilderLogUploads other = new BuilderLogUploads();
    other.logs = logs;
    other.dataSource = dataSource;
    other.minIntervalMillis = uploads.minIntervalMillis;
    other.maxChunkBytes = uploads.maxChunkBytes;
    other.maxBytesPerSecond = uploads.maxBytesPerSecond;
    other.logMaxBytes = uploads.logMaxBytes;
    return other;
  }

  @Test
  void theIncompleteLogWarningNeverEchoesBuilderText() {
    byte[] data = utf8("hello\n");
    upload(0, BuilderLogUploads.hex(data), data, SESSION);
    String marker = "<script>builder-supplied</script>";
    given()
        .header("Authorization", "Bearer " + CREDENTIAL)
        .contentType("application/json")
        .body(
            java.util.Map.of(
                "sessionId",
                SESSION,
                "status",
                "FAILED",
                "exitCode",
                1,
                "logBytes",
                99,
                "failureReason",
                marker))
        .post("/api/builder/builds/" + build + "/complete")
        .then()
        .statusCode(200);
    assertTrue(logs.readAll(build).contains("uploaded log is incomplete"));
    assertFalse(logs.readAll(build).contains(marker), logs.readAll(build));
  }

  @Test
  void aReplayedClaimCarriesTheStoredLogOffset() {
    byte[] data = utf8("hello\n");
    upload(0, BuilderLogUploads.hex(data), data, SESSION);
    BuilderControlPlane.ClaimResult replay =
        QuarkusTransaction.requiringNew()
            .call(() -> control.claim(builder, SESSION, 1, List.of(), true));
    assertFalse(replay.jobs().isEmpty());
    assertEquals(6L, replay.jobs().get(0).logOffset());
  }
}
