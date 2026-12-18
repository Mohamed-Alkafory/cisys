/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
class PublicResourceTest {
  private static final Instant BASE = Instant.parse("2026-12-01T10:00:00Z");

  @BeforeEach
  @AfterEach
  void reset() {
    QuarkusTransaction.requiringNew()
        .run(() -> {
          Build.deleteAll();
          ProjectMember.deleteAll();
          Project.deleteAll();
        });
  }

  private static Long project(String name, boolean privateRepository) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Project p = new Project();
          p.name = name;
          p.repositoryUrl = "https://github.com/octocat/" + name + ".git";
          p.ownerSubject = "owner-id";
          p.privateRepository = privateRepository;
          p.persist();
          return p.id;
        });
  }

  private static Long build(Long projectId, Build.Status status, Instant at) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Build b = new Build();
          b.projectId = projectId;
          b.number = Build.nextNumber(projectId);
          b.requestedBy = "secret-requester";
          b.status = status;
          b.trigger = Build.Trigger.MANUAL;
          b.branch = "main";
          b.revision = "0123456789abcdef";
          b.requestedAt = at;
          b.startedAt = at;
          if (status != Build.Status.RUNNING && status != Build.Status.QUEUED) {
            b.finishedAt = at.plusSeconds(30);
          }
          b.persist();
          return b.id;
        });
  }

  private static JsonPath get(String path) {
    return given().get(path).then().statusCode(200).extract().jsonPath();
  }

  @Test
  void projectsListsOnlyPublicProjectsByName() {
    Long beta = project("Beta", false);
    project("alpha", false);
    project("hidden", true);
    build(beta, Build.Status.FAILED, BASE);
    Long newest = build(beta, Build.Status.PASSED, BASE.plusSeconds(60));

    JsonPath json = get("/api/public/projects");
    assertEquals(List.of("alpha", "Beta"), json.getList("name"));
    assertNull(json.get("[0].lastBuild"));
    assertEquals(newest.intValue(), json.getInt("[1].lastBuild.id"));
    assertEquals("PASSED", json.getString("[1].lastBuild.status"));
  }

  @Test
  void buildsArePagedNewestFirstAndSkipPrivateProjects() {
    Long open = project("open", false);
    Long closed = project("closed", true);
    for (int i = 0; i < 12; i++) {
      build(open, Build.Status.PASSED, BASE.plusSeconds(i * 60L));
    }
    build(closed, Build.Status.PASSED, BASE.plusSeconds(3600));

    JsonPath first = get("/api/public/builds");
    assertEquals(12, first.getInt("total"));
    assertEquals(1, first.getInt("page"));
    assertEquals(10, first.getInt("pageSize"));
    assertEquals(List.of(12, 11, 10, 9, 8, 7, 6, 5, 4, 3), first.getList("builds.number"));
    assertEquals("open", first.getString("builds[0].projectName"));
    assertFalse(first.prettify().contains("secret-requester"));

    JsonPath second = get("/api/public/builds?page=2");
    assertEquals(List.of(2, 1), second.getList("builds.number"));

    assertEquals(1, get("/api/public/builds?page=0").getInt("page"));
    assertEquals(List.of(), get("/api/public/builds?page=9").getList("builds"));
  }
}
