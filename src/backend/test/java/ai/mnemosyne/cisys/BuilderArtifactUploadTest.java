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
import java.util.concurrent.atomic.AtomicBoolean;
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

  Long builder;
  Long project;
  Long build;

  @BeforeEach
  void setup() {
    control = io.quarkus.arc.ClientProxy.unwrap(control);
    artifacts = io.quarkus.arc.ClientProxy.unwrap(artifacts);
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
