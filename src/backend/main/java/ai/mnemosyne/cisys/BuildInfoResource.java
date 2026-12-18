/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.quarkus.security.Authenticated;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Properties;

/**
 * The version and commit this server was built from, read from the {@code git.properties} that the
 * git-commit-id Maven plugin writes during the build. Admins only, as it tells an attacker which
 * fixes the instance lacks.
 */
@Path("/api/build-info")
@Authenticated
@Produces(MediaType.APPLICATION_JSON)
@ApplicationScoped
public class BuildInfoResource {
  /** {@code version} and {@code commit} are null when the build left no information. */
  public record BuildInfo(String version, String commit, boolean dirty) {}

  @Inject SecurityIdentity identity;

  private final BuildInfo info = load("git.properties");

  /** The build information, for admins only. */
  @GET
  public BuildInfo get() {
    if (!identity.hasRole("admin")) {
      throw new ForbiddenException();
    }
    return info;
  }

  /** Reads the build information from the class path resource {@code name}. */
  static BuildInfo load(String name) {
    Properties properties = new Properties();
    try (InputStream in =
        Thread.currentThread().getContextClassLoader().getResourceAsStream(name)) {
      if (in != null) {
        properties.load(in);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return new BuildInfo(
        blankToNull(properties.getProperty("git.build.version")),
        blankToNull(properties.getProperty("git.commit.id.abbrev")),
        Boolean.parseBoolean(properties.getProperty("git.dirty")));
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }
}
