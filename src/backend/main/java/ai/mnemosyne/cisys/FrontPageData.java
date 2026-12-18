/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * What the front page shows for a set of projects: the statistics bar, the projects with their
 * newest builds and the newest builds, a page at a time. The public front page passes the public
 * projects; a signed-in user's home page passes the projects they can see. Nothing here says who
 * requested a build.
 */
final class FrontPageData {
  /** How many builds one page holds. */
  static final int PAGE_SIZE = 10;

  private FrontPageData() {}

  /** The newest build of a project. */
  public record LastBuild(
      Long id, Long number, Build.Status status, String branch, Instant finishedAt) {}

  /** A project, with its newest build when it has one. */
  public record ProjectRow(Long id, String name, boolean privateRepository, LastBuild lastBuild) {}

  /** One build; {@code projectName} is there so the page can link to it. */
  public record BuildRow(
      Long id,
      Long number,
      String projectName,
      Build.Status status,
      String branch,
      Build.Trigger trigger,
      String revision,
      Instant startedAt,
      Instant finishedAt) {}

  /** One page of builds; {@code page} counts from 1. */
  public record BuildPage(List<BuildRow> builds, int page, int pageSize, long total) {}

  /** The statistics bar over the builds of {@code ids}. */
  static StatsResource.PublicStats stats(List<Long> ids) {
    if (ids.isEmpty()) {
      return new StatsResource.PublicStats(0, 0, 0, 0, 0, 0, null, null);
    }
    Object[] row =
        Build.getEntityManager()
            .createQuery(
                """
                select count(b),
                       sum(case when b.status = 'PASSED' then 1 else 0 end),
                       sum(case when b.status = 'FAILED' then 1 else 0 end),
                       sum(case when b.status = 'RUNNING' then 1 else 0 end),
                       sum(case when b.startedAt >= :since then 1 else 0 end),
                       max(b.startedAt)
                from Build b
                where b.projectId in :ids
                """,
                Object[].class)
            .setParameter("since", Instant.now().minus(7, ChronoUnit.DAYS))
            .setParameter("ids", ids)
            .getSingleResult();
    long passed = number(row[1]);
    long failed = number(row[2]);
    Double successRate = passed + failed == 0 ? null : (double) passed / (passed + failed);
    return new StatsResource.PublicStats(
        ids.size(),
        number(row[0]),
        passed,
        failed,
        number(row[3]),
        number(row[4]),
        successRate,
        (Instant) row[5]);
  }

  /** {@code projects}, in the order given, each with its newest build. */
  static List<ProjectRow> projects(List<Project> projects) {
    if (projects.isEmpty()) {
      return List.of();
    }
    Map<Long, Build> newest = new HashMap<>();
    for (Build b :
        Build.<Build>list(
            "select b from Build b where b.projectId in ?1 and b.number ="
                + " (select max(b2.number) from Build b2 where b2.projectId = b.projectId)",
            projects.stream().map(p -> p.id).toList())) {
      newest.put(b.projectId, b);
    }
    List<ProjectRow> rows = new ArrayList<>(projects.size());
    for (Project p : projects) {
      Build b = newest.get(p.id);
      rows.add(
          new ProjectRow(
              p.id,
              p.name,
              p.privateRepository,
              b == null ? null : new LastBuild(b.id, b.number, b.status, b.branch, b.finishedAt)));
    }
    return rows;
  }

  /**
   * The builds of {@code ids}, newest first, {@value #PAGE_SIZE} to a page. A page past the end is
   * empty; {@code total} tells the client how many pages there are.
   */
  static BuildPage builds(List<Long> ids, Integer page) {
    int current = page == null || page < 1 ? 1 : page;
    if (ids.isEmpty()) {
      return new BuildPage(List.of(), current, PAGE_SIZE, 0);
    }
    long total = Build.count("projectId in ?1", ids);
    List<Build> rows =
        Build.<Build>find("projectId in ?1 order by requestedAt desc nulls last, id desc", ids)
            .page(current - 1, PAGE_SIZE)
            .list();
    Map<Long, String> names = new HashMap<>();
    if (!rows.isEmpty()) {
      for (Project p :
          Project.<Project>list("id in ?1", rows.stream().map(b -> b.projectId).toList())) {
        names.put(p.id, p.name);
      }
    }
    List<BuildRow> builds =
        rows.stream()
            .map(b ->
                new BuildRow(
                    b.id,
                    b.number,
                    names.get(b.projectId),
                    b.status,
                    b.branch,
                    b.trigger == null ? Build.Trigger.MANUAL : b.trigger,
                    b.revision,
                    b.startedAt,
                    b.finishedAt))
            .toList();
    return new BuildPage(builds, current, PAGE_SIZE, total);
  }

  /** sum() is null when no rows match. */
  private static long number(Object value) {
    return value == null ? 0 : ((Number) value).longValue();
  }
}
