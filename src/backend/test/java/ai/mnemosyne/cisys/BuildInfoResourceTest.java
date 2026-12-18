/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.jwt.Claim;
import io.quarkus.test.security.jwt.JwtSecurity;
import org.junit.jupiter.api.Test;

@QuarkusTest
class BuildInfoResourceTest {
  private static final String PATH = "/api/build-info";

  @Test
  void anonymousIs401() {
    given().get(PATH).then().statusCode(401);
  }

  @Test
  @TestSecurity(user = "lead", roles = "lead")
  @JwtSecurity(claims = @Claim(key = "sub", value = "lead-id"))
  void nonAdminIs403() {
    given().get(PATH).then().statusCode(403);
  }

  @Test
  @TestSecurity(user = "admin", roles = "admin")
  @JwtSecurity(claims = @Claim(key = "sub", value = "admin-id"))
  void adminGetsTheBuiltVersionAndCommit() {
    BuildInfoResource.BuildInfo built = BuildInfoResource.load("git.properties");
    given()
        .get(PATH)
        .then()
        .statusCode(200)
        .body("version", equalTo(built.version()))
        .body("commit", equalTo(built.commit()));
  }

  @Test
  void missingFileGivesNoInformation() {
    BuildInfoResource.BuildInfo none = BuildInfoResource.load("no-such-file.properties");
    assertNull(none.version());
    assertNull(none.commit());
    assertFalse(none.dirty());
  }

  @Test
  void aBuildFromGitRecordsAShortCommit() {
    String commit = BuildInfoResource.load("git.properties").commit();
    assertTrue(commit == null || commit.matches("[0-9a-f]{7,}"), commit);
  }
}
