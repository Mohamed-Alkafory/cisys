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
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.jwt.Claim;
import io.quarkus.test.security.jwt.JwtSecurity;
import io.restassured.path.json.JsonPath;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
class HomeResourceTest {
  private static final String PATH = "/api/home";
  private static final String MEMBER = "member-a";
  private static final String OTHER = "other-id";
  private static final Instant BASE = Instant.parse("2026-12-01T10:00:00Z");

  @BeforeEach
  @AfterEach
  void reset() {
    QuarkusTransaction.requiringNew()
        .run(() -> {
          Build.deleteAll();
          ProjectMember.deleteAll();
          Project.deleteAll();
          TeamMember.deleteAll();
          Team.deleteAll();
        });
  }

  /** A project owned by somebody else, optionally with {@code member} on it. */
  private static Long project(String name, boolean privateRepository, String member) {
    return project(name, privateRepository, OTHER, member);
  }

  /** A project owned by {@code owner}, optionally with {@code member} on it. */
  private static Long project(String name, boolean privateRepository, String owner, String member) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Project p = new Project();
          p.name = name;
          p.repositoryUrl = "https://github.com/octocat/" + name + ".git";
          p.ownerSubject = owner;
          p.privateRepository = privateRepository;
          p.persist();
          if (member != null) {
            ProjectMember row = new ProjectMember();
            row.projectId = p.id;
            row.subject = member;
            row.role = ProjectMember.TeamRole.MEMBER;
            row.createdAt = BASE;
            row.persist();
          }
          return p.id;
        });
  }

  /** A private project owned by somebody else, assigned to a team {@code member} is on. */
  private static Long teamProject(String name, String member) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Team team = new Team();
          team.name = "team-" + name;
          team.ownerSubject = OTHER;
          team.persist();
          TeamMember row = new TeamMember();
          row.teamId = team.id;
          row.subject = member;
          row.role = ProjectMember.TeamRole.MEMBER;
          row.createdAt = BASE;
          row.persist();
          Project p = new Project();
          p.name = name;
          p.repositoryUrl = "https://github.com/octocat/" + name + ".git";
          p.ownerSubject = OTHER;
          p.privateRepository = true;
          p.teamId = team.id;
          p.persist();
          return p.id;
        });
  }

  /** A build of {@code projectId}, requested at {@code at} so the order is deterministic. */
  private static Long build(Long projectId, Build.Status status, Instant at) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Build b = new Build();
          b.projectId = projectId;
          b.number = Build.nextNumber(projectId);
          b.requestedBy = MEMBER;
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
    return given().get(PATH + path).then().statusCode(200).extract().jsonPath();
  }

  @Test
  void anonymousIs401() {
    for (String path : List.of("/stats", "/projects", "/builds")) {
      given().get(PATH + path).then().statusCode(401);
    }
  }

  @Test
  @TestSecurity(user = "outsider", roles = "other")
  @JwtSecurity(claims = @Claim(key = "sub", value = "outsider-id"))
  void userWithoutCisysRoleIs403() {
    for (String path : List.of("/stats", "/projects", "/builds")) {
      given().get(PATH + path).then().statusCode(403);
    }
  }

  @Test
  @TestSecurity(user = "member", roles = "member")
  @JwtSecurity(claims = @Claim(key = "sub", value = MEMBER))
  void memberSeesOwnedAssignedAndTeamProjectsOnly() {
    project("home-public", false, null);
    project("home-private-other", true, null);
    project("home-private-mine", true, MEMBER);
    project("home-owned-public", false, MEMBER, null);
    teamProject("home-team", MEMBER);
    // Owned but no longer a member: the builds endpoint answers 404, so the page must not list it.
    Long left = project("home-owned-private", true, MEMBER, null);
    build(left, Build.Status.FAILED, BASE);

    JsonPath body = get("/projects");
    assertEquals(
        List.of("home-owned-public", "home-private-mine", "home-team"), body.getList("name"));
    assertEquals(List.of(false, true, true), body.getList("privateRepository"));
    assertEquals(3, get("/stats").getInt("projects"));
  }

  @Test
  @TestSecurity(user = "member", roles = "member")
  @JwtSecurity(claims = @Claim(key = "sub", value = MEMBER))
  void aPrivateProjectLeftBehindIsNotListedAndItsBuildsAreNotCounted() {
    Long left = project("home-left", true, MEMBER, null);
    build(left, Build.Status.FAILED, BASE);
    Long mine = project("home-still-mine", true, MEMBER);
    build(mine, Build.Status.PASSED, BASE.plusSeconds(60));

    assertEquals(List.of("home-still-mine"), get("/projects").getList("name"));
    JsonPath stats = get("/stats");
    assertEquals(1, stats.getInt("projects"));
    assertEquals(1, stats.getInt("builds"));
    assertEquals(0, stats.getInt("failed"));
    JsonPath builds = get("/builds");
    assertEquals(1, builds.getInt("total"));
    assertEquals("home-still-mine", builds.getString("builds[0].projectName"));
  }

  @Test
  @TestSecurity(user = "admin", roles = "admin")
  @JwtSecurity(claims = @Claim(key = "sub", value = "admin-id"))
  void adminSeesEveryProject() {
    project("home-public", false, null);
    project("home-private-other", true, null);

    assertEquals(2, get("/projects").getList("name").size());
  }

  @Test
  @TestSecurity(user = "member", roles = "member")
  @JwtSecurity(claims = @Claim(key = "sub", value = MEMBER))
  void statisticsNewestBuildAndBuildsNewestFirst() {
    Long id = project("home-counts", true, MEMBER);
    build(id, Build.Status.PASSED, BASE);
    build(id, Build.Status.RUNNING, BASE.plusSeconds(60));
    build(id, Build.Status.QUEUED, BASE.plusSeconds(120));
    build(id, Build.Status.FAILED, BASE.plusSeconds(180));

    JsonPath stats = get("/stats");
    assertEquals(1, stats.getInt("projects"));
    assertEquals(4, stats.getInt("builds"));
    assertEquals(1, stats.getInt("passed"));
    assertEquals(1, stats.getInt("failed"));
    assertEquals(1, stats.getInt("running"));
    assertEquals(0.5, stats.getDouble("successRate"));

    JsonPath projects = get("/projects");
    assertEquals("FAILED", projects.getString("[0].lastBuild.status"));
    assertEquals(4, projects.getInt("[0].lastBuild.number"));

    JsonPath builds = get("/builds");
    assertEquals(List.of(4, 3, 2, 1), builds.getList("builds.number"));
    assertEquals("home-counts", builds.getString("builds[0].projectName"));
    assertFalse(builds.prettify().contains("requestedBy"));
  }

  @Test
  @TestSecurity(user = "member", roles = "member")
  @JwtSecurity(claims = @Claim(key = "sub", value = MEMBER))
  void buildsComeTenToAPage() {
    Long id = project("home-paged", false, MEMBER);
    for (int i = 0; i < 12; i++) {
      build(id, Build.Status.PASSED, BASE.plusSeconds(i * 60L));
    }

    JsonPath first = get("/builds");
    assertEquals(12, first.getInt("total"));
    assertEquals(10, first.getInt("pageSize"));
    assertEquals(12, first.getInt("builds[0].number"));
    assertEquals(10, first.getList("builds").size());
    assertEquals(List.of(2, 1), get("/builds?page=2").getList("builds.number"));
  }

  @Test
  @TestSecurity(user = "member", roles = "member")
  @JwtSecurity(claims = @Claim(key = "sub", value = MEMBER))
  void projectWithoutBuildsHasNoLastBuild() {
    project("home-empty-project", false, MEMBER);

    assertNull(get("/projects").get("[0].lastBuild"));
    assertEquals(0, get("/builds").getInt("total"));
    assertNull(get("/stats").get("lastBuildAt"));
  }

  @Test
  @TestSecurity(user = "member", roles = "member")
  @JwtSecurity(claims = @Claim(key = "sub", value = "nobody-id"))
  void userWithoutProjectsGetsEmptyHome() {
    project("home-private-other", true, MEMBER);

    assertEquals(0, get("/stats").getInt("projects"));
    assertEquals(0, get("/projects").getList("name").size());
    assertEquals(0, get("/builds").getInt("total"));
  }

  @Test
  @TestSecurity(user = "member", roles = "member")
  @JwtSecurity(claims = @Claim(key = "sub", value = MEMBER))
  void adminSummaryIsForAdminsOnly() {
    given().get(PATH + "/admin").then().statusCode(403);
  }

  @Test
  void adminSummaryNeedsSignIn() {
    given().get(PATH + "/admin").then().statusCode(401);
  }

  @Test
  @TestSecurity(user = "admin", roles = "admin")
  @JwtSecurity(claims = @Claim(key = "sub", value = "admin-id"))
  void adminSummaryCountsEveryArea() {
    Long open = project("admin-open", false, null);
    project("admin-closed", true, null);
    teamProject("admin-team", MEMBER);
    build(open, Build.Status.PASSED, BASE);
    build(open, Build.Status.RUNNING, BASE.plusSeconds(60));
    build(open, Build.Status.QUEUED, BASE.plusSeconds(120));
    TestUserDirectory.reset();
    TestUserDirectory.add("u1", "one", "member");
    TestUserDirectory.add("u2", "two", "admin");

    JsonPath body = given().get(PATH + "/admin").then().statusCode(200).extract().jsonPath();
    assertEquals(3, body.getInt("projects"));
    assertEquals(1, body.getInt("teams"));
    assertEquals(2, body.getInt("users"));
    assertEquals(3, body.getInt("builds"));
    assertEquals(1, body.getInt("running"));
    assertEquals(1, body.getInt("queued"));
    assertFalse(body.getString("instanceName").isBlank());
    TestUserDirectory.reset();
  }

  @Test
  @TestSecurity(user = "admin", roles = "admin")
  @JwtSecurity(claims = @Claim(key = "sub", value = "admin-id"))
  void adminSummaryCountsTheLocalBuilder() {
    long remote = QuarkusTransaction.requiringNew().call(() -> Builder.count());
    assertEquals(remote + 1, get("/admin").getLong("builders"));

    Long id =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Builder b = new Builder();
              b.name = "home-summary-builder";
              b.createdAt = BASE;
              b.persist();
              return b.id;
            });
    try {
      assertEquals(remote + 2, get("/admin").getLong("builders"));
    } finally {
      QuarkusTransaction.requiringNew().run(() -> Builder.deleteById(id));
    }
  }

  @Test
  @TestSecurity(user = "admin", roles = "admin")
  @JwtSecurity(claims = @Claim(key = "sub", value = "admin-id"))
  void adminSummaryLoadsWithoutTheUserDirectory() {
    TestUserDirectory.unavailable = true;
    try {
      JsonPath body = given().get(PATH + "/admin").then().statusCode(200).extract().jsonPath();
      assertNull(body.get("users"));
    } finally {
      TestUserDirectory.reset();
    }
  }
}
