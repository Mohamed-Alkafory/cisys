/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A build accepts one artifact archive; repeated uploads must not grow its storage. */
@QuarkusTest
class BuilderArtifactUploadTest {
  private static final String CREDENTIAL = "builder-artifact-credential";
  private static final String SESSION = "artifact-session";

  @Inject BuilderControlPlane control;
  @Inject BuildArtifacts artifacts;
  @Inject MeterRegistry registry;
  @Inject BuildMetrics buildMetrics;

  Long builder;
  Long project;
  Long build;

  @BeforeEach
  void setup() {
    control = io.quarkus.arc.ClientProxy.unwrap(control);
    artifacts = io.quarkus.arc.ClientProxy.unwrap(artifacts);
    buildMetrics = io.quarkus.arc.ClientProxy.unwrap(buildMetrics);
    QuarkusTransaction.requiringNew()
        .run(() -> {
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
    QuarkusTransaction.requiringNew()
        .run(() -> {
          Build.deleteAll();
          BuilderEnrollment.deleteAll();
          Builder.deleteAll();
          Project.deleteAll();
        });
  }

  @Test
  void artifactUploadMetricsCountAcceptedBytesAndBoundedRejections() {
    double acceptedBefore = transferCount("artifact", "accepted", "other");
    double bytesBefore = transferBytes("artifact");
    double otherBefore = transferCount("artifact", "rejected", "other");
    double ownerBefore = transferCount("artifact", "rejected", "not_owner");

    assertEquals(200, upload("a.txt").statusCode());
    assertEquals(acceptedBefore + 1, transferCount("artifact", "accepted", "other"));
    assertEquals(bytesBefore + 5, transferBytes("artifact"), "only stored file bytes are counted");
    assertEquals(
        Set.of("kind", "result", "reason"),
        tagKeys(
            "cisys.builds.transfers", "kind", "artifact", "result", "accepted", "reason", "other"));
    assertEquals(Set.of("kind"), tagKeys("cisys.builds.transfer.bytes", "kind", "artifact"));

    assertEquals(409, upload("b.txt").statusCode());
    assertEquals(otherBefore + 1, transferCount("artifact", "rejected", "other"));
    assertEquals(bytesBefore + 5, transferBytes("artifact"));

    byte[] archive = new ArtifactArchiveTest.Tar().file("./out/a.txt", "hello").bytes();
    assertEquals(
        409,
        given()
            .header("Authorization", "Bearer " + CREDENTIAL)
            .header("X-Cisys-Session", "wrong-session")
            .header("X-Cisys-Artifact-Map", "[{\"name\":\"Out\",\"path\":\"out\"}]")
            .contentType("application/octet-stream")
            .body(archive)
            .post("/api/builder/builds/" + build + "/artifacts")
            .statusCode());
    assertEquals(ownerBefore + 1, transferCount("artifact", "rejected", "not_owner"));

    assertEquals(
        400,
        given()
            .header("Authorization", "Bearer " + CREDENTIAL)
            .header("X-Cisys-Session", SESSION)
            .header("X-Cisys-Artifact-Map", "not-base64-json")
            .contentType("application/octet-stream")
            .body(archive)
            .post("/api/builder/builds/" + build + "/artifacts")
            .statusCode());
    assertEquals(otherBefore + 2, transferCount("artifact", "rejected", "other"));

    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.getEntityManager()
                .createNativeQuery("update build set ownerid = ownerid + 1 where id = ?1")
                .setParameter(1, build)
                .executeUpdate());
    assertEquals(404, upload("c.txt").statusCode());
    assertEquals(ownerBefore + 2, transferCount("artifact", "rejected", "not_owner"));
  }

  @Test
  void unexpectedArtifactFailureAndMetricsFailureDoNotBreakUploadHandling() {
    double failedBefore = transferCount("artifact", "failed", "other");
    javax.sql.DataSource saved = artifacts.dataSource;
    artifacts.dataSource = null;
    try {
      assertEquals(400, upload("a.txt").statusCode());
    } finally {
      artifacts.dataSource = saved;
    }
    assertEquals(failedBefore + 1, transferCount("artifact", "failed", "other"));

    MeterRegistry savedRegistry = buildMetrics.registry;
    buildMetrics.registry = null;
    try {
      assertEquals(200, upload("safe.txt").statusCode());
      assertEquals(1, artifacts.list(build).size());
      assertEquals(409, upload("again.txt").statusCode(), "conflict handling still works");
    } finally {
      buildMetrics.registry = savedRegistry;
    }
  }

  @Test
  void authFailureToArtifactUploadIsNotATransfer() {
    double acceptedBefore = transferCount("artifact", "accepted", "other");
    double rejectedBefore = transferCount("artifact", "rejected", "not_owner");
    byte[] archive = new ArtifactArchiveTest.Tar().file("./out/a.txt", "a").bytes();
    given()
        .header("Authorization", "Bearer wrong")
        .header("X-Cisys-Session", SESSION)
        .header("X-Cisys-Artifact-Map", "[{\"name\":\"Out\",\"path\":\"out\"}]")
        .contentType("application/octet-stream")
        .body(archive)
        .post("/api/builder/builds/" + build + "/artifacts")
        .then()
        .statusCode(401);
    assertEquals(acceptedBefore, transferCount("artifact", "accepted", "other"));
    assertEquals(rejectedBefore, transferCount("artifact", "rejected", "not_owner"));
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

  private Response upload(String file) {
    byte[] archive = new ArtifactArchiveTest.Tar().file("./out/" + file, file).bytes();
    return given()
        .header("Authorization", "Bearer " + CREDENTIAL)
        .header("X-Cisys-Session", SESSION)
        .header("X-Cisys-Artifact-Map", "[{\"name\":\"Out\",\"path\":\"out\"}]")
        .contentType("application/octet-stream")
        .body(archive)
        .post("/api/builder/builds/" + build + "/artifacts");
  }

  @Test
  void aWrongSessionIsAConflictAndAnotherBuildersBuildIsNotFound() {
    byte[] archive = new ArtifactArchiveTest.Tar().file("./out/a.txt", "a").bytes();
    Response wrongSession =
        given()
            .header("Authorization", "Bearer " + CREDENTIAL)
            .header("X-Cisys-Session", "other-session")
            .header("X-Cisys-Artifact-Map", "[{\"name\":\"Out\",\"path\":\"out\"}]")
            .contentType("application/octet-stream")
            .body(archive)
            .post("/api/builder/builds/" + build + "/artifacts");
    assertEquals(409, wrongSession.statusCode());
    assertEquals("SESSION_MISMATCH", wrongSession.path("code"));
    assertEquals(0, artifacts.list(build).size());

    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.getEntityManager()
                .createNativeQuery("update build set ownerid = ownerid + 1 where id = ?1")
                .setParameter(1, build)
                .executeUpdate());
    assertEquals(404, upload("a.txt").statusCode());
    assertEquals(0, artifacts.list(build).size());
  }

  @Test
  void aSecondArtifactUploadIsRejectedAndKeepsOnlyTheFirst() {
    assertEquals(200, upload("first.txt").statusCode());
    assertEquals(1, artifacts.list(build).size());

    assertEquals(409, upload("second.txt").statusCode());
    assertEquals(1, artifacts.list(build).size());
    assertEquals("out/first.txt", artifacts.list(build).get(0).path());
  }

  @Test
  void anArtifactBodyLargerThanTheDefaultApiCapReachesTheEndpoint() {
    byte[] archive =
        new ArtifactArchiveTest.Tar().file("./out/big.bin", "x".repeat(3 * 1024 * 1024)).bytes();
    assertEquals(
        200,
        given()
            .header("Authorization", "Bearer " + CREDENTIAL)
            .header("X-Cisys-Session", SESSION)
            .header("X-Cisys-Artifact-Map", "[{\"name\":\"Out\",\"path\":\"out\"}]")
            .contentType("application/octet-stream")
            .body(archive)
            .post("/api/builder/builds/" + build + "/artifacts")
            .statusCode());
    assertEquals(1, artifacts.list(build).size());
  }

  @Test
  void anEncodedArtifactMapKeepsNonAsciiNames() {
    byte[] archive = new ArtifactArchiveTest.Tar().file("./out/a.txt", "a").bytes();
    String map =
        Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(
                "[{\"name\":\"报告\",\"path\":\"out\"}]".getBytes(StandardCharsets.UTF_8));
    assertEquals(
        200,
        given()
            .header("Authorization", "Bearer " + CREDENTIAL)
            .header("X-Cisys-Session", SESSION)
            .header("X-Cisys-Artifact-Map", map)
            .contentType("application/octet-stream")
            .body(archive)
            .post("/api/builder/builds/" + build + "/artifacts")
            .statusCode());
    assertEquals("报告", artifacts.list(build).get(0).name());
  }

  @Test
  void anUploadThatLosesOwnershipBeforeTheEndIsRolledBack() {
    byte[] archive = new ArtifactArchiveTest.Tar().file("./out/a.txt", "a").bytes();
    AtomicBoolean changed = new AtomicBoolean();
    InputStream stream =
        new ByteArrayInputStream(archive) {
          @Override
          public synchronized int read(byte[] b, int off, int len) {
            int n = super.read(b, off, len);
            if (n >= 0 && changed.compareAndSet(false, true)) {
              QuarkusTransaction.requiringNew()
                  .run(() ->
                      Build.getEntityManager()
                          .createNativeQuery("update build set status = 'CANCELLED' where id = ?1")
                          .setParameter(1, build)
                          .executeUpdate());
            }
            return n;
          }
        };
    assertThrows(
        BuildArtifacts.NotFound.class,
        () ->
            artifacts.storeOwned(
                build,
                builder,
                SESSION,
                List.of(new Workflow.Artifact("Out", "out")),
                stream,
                1 << 20,
                10,
                note -> {}));
    assertEquals(0, artifacts.list(build).size());
  }
}
