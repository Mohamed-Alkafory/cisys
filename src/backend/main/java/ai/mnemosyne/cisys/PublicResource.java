/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import jakarta.annotation.security.PermitAll;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import java.util.List;

/**
 * The public front page: the public projects and the newest builds in them. Anonymous, so nothing
 * about private projects is returned; see {@link FrontPageData}.
 */
@Path("/api/public")
@Produces(MediaType.APPLICATION_JSON)
@PermitAll
@PublicRateLimited
public class PublicResource {
  /** Every public project, by name. */
  @GET
  @Path("/projects")
  public List<FrontPageData.ProjectRow> projects() {
    return FrontPageData.projects(publicProjects());
  }

  /** The builds of the public projects, newest first, a page at a time. */
  @GET
  @Path("/builds")
  public FrontPageData.BuildPage builds(@QueryParam("page") Integer page) {
    return FrontPageData.builds(publicProjects().stream().map(p -> p.id).toList(), page);
  }

  private static List<Project> publicProjects() {
    return Project.list("privateRepository = false order by lower(name)");
  }
}
