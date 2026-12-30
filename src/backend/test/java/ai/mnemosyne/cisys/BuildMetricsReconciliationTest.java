/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Every terminal status write covered by Batch 1 must contribute exactly one completed outcome with
 * the persisted location, outcome, and trigger. Later batches extend the exercised paths.
 */
@QuarkusTest
class BuildMetricsReconciliationTest {
  @Inject BuildRunner runner;
  @Inject BuildOwnership ownership;
  @Inject BuilderControlPlane control;
  @Inject BuilderEnrollmentService enrollments;
  @Inject BuilderLifecycle lifecycle;
  @Inject RemoteEligibility remoteEligibility;
  @Inject MeterRegistry registry;

  Long project;
  String url;

  @BeforeEach
  void setup() {
    runner = io.quarkus.arc.ClientProxy.unwrap(runner);
    ownership = io.quarkus.arc.ClientProxy.unwrap(ownership);
    control = io.quarkus.arc.ClientProxy.unwrap(control);
    enrollments = io.quarkus.arc.ClientProxy.unwrap(enrollments);
    lifecycle = io.quarkus.arc.ClientProxy.unwrap(lifecycle);
    remoteEligibility = io.quarkus.arc.ClientProxy.unwrap(remoteEligibility);
    control.allowPrivateProjects = false;
    QuarkusTransaction.requiringNew()
        .run(() -> {
          WebhookDelivery.deleteAll();
          ProjectWebhook.deleteAll();
          Build.deleteAll();
          BuilderEnrollment.deleteAll();
          Builder.deleteAll();
          Project.deleteAll();
        });
    String suffix = UUID.randomUUID().toString();
    url = "https://github.com/example/" + suffix + ".git";
    project =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Project p = new Project();
              p.name = "metrics-reconcile-" + suffix;
              p.ownerSubject = "metrics-reconcile";
              p.repositoryUrl = url;
              p.persist();
              return p.id;
            });
    ownership.resetStartup(Instant.now().minus(Duration.ofHours(1)));
    runner.concurrency = 10;
    runner.queueLimit = 100;
  }

  @AfterEach
  void cleanup() {
    QuarkusTransaction.requiringNew()
        .run(() -> {
          WebhookDelivery.deleteAll();
          ProjectWebhook.deleteAll();
          Build.deleteAll();
          BuilderEnrollment.deleteAll();
          Builder.deleteAll();
          Project.deleteAll();
        });
  }

  @Test
  void completedOutcomeTotalsMatchEveryTerminalDatabaseRecordInThisBatch() {
    Map<String, Double> before = completedCounts();

    // BuildRunner.persistCompletion: normal local completion and cancellation override.
    Long localPassed = localRunning(Build.Trigger.MANUAL);
    QuarkusTransaction.requiringNew()
        .run(() ->
            runner.persistCompletion(
                new BuildRunner.Completion(
                    localPassed, Build.Status.PASSED, "rev", 0, "digest", false, Instant.now())));
    Long localCancelled = localRunning(Build.Trigger.POLL);
    setCancelRequested(localCancelled);
    QuarkusTransaction.requiringNew()
        .run(() ->
            runner.persistCompletion(
                new BuildRunner.Completion(
                    localCancelled,
                    Build.Status.PASSED,
                    "rev",
                    0,
                    "digest",
                    false,
                    Instant.now())));

    // BuildRunner.cancel: queued cancellation.
    Long singleCancelled = submit(Build.Trigger.MANUAL);
    runner.cancel(singleCancelled);

    // BuildRunner.cancelQueued: batch queued cancellation with two different triggers.
    submit(Build.Trigger.POLL);
    submit(Build.Trigger.SCHEDULE);
    runner.cancelQueued(project, ignored -> true);

    // BuildRunner.reconcilePullRequestBuilds: poller cancellation.
    BuildRunner.Submission pullRequest =
        runner.submitPullRequest(project, url, "main", "reconciled-revision", 42, "GITHUB");
    runner.reconcilePullRequestBuilds(project, Set.of());

    // BuildOwnership.complete: remote completion and cancellation override.
    Long remotePassed = remoteQueued(Build.Trigger.MANUAL);
    assertEquals(
        remotePassed,
        ownership.claimRemote(11L, "session-a", Duration.ofMinutes(1), Duration.ofMinutes(10)).id);
    ownership.complete(
        remotePassed, 11L, "session-a", Build.Status.PASSED, 0, "digest", false, null);
    Long remoteCancelled = remoteQueued(Build.Trigger.POLL);
    assertEquals(
        remoteCancelled,
        ownership.claimRemote(11L, "session-a", Duration.ofMinutes(1), Duration.ofMinutes(10)).id);
    setCancelRequested(remoteCancelled);
    ownership.complete(
        remoteCancelled, 11L, "session-a", Build.Status.PASSED, 0, null, false, null);

    // BuildOwnership.reap: lease failure and deadline cancellation.
    Long leaseFailed = remoteQueued(Build.Trigger.MANUAL);
    assertEquals(
        leaseFailed,
        ownership.claimRemote(11L, "session-a", Duration.ofMinutes(1), Duration.ofMinutes(10)).id);
    Long deadlineCancelled = remoteQueued(Build.Trigger.SCHEDULE);
    assertEquals(
        deadlineCancelled,
        ownership.claimRemote(11L, "session-a", Duration.ofMinutes(10), Duration.ofMinutes(1)).id);
    setCancelRequested(deadlineCancelled);
    expire(leaseFailed, "leaseexpiresat");
    expire(deadlineCancelled, "deadlineat");
    assertEquals(
        2,
        ownership.reap(Duration.ZERO, Duration.ofSeconds(30)),
        "both expired remote builds are reaped once");

    // BuildRunner.recover: interrupted local failure and interruption with cancellation requested.
    localRunning(Build.Trigger.MANUAL);
    Long recoveredCancelled = localRunning(Build.Trigger.POLL);
    setCancelRequested(recoveredCancelled);
    runner.recover(null);

    Map<String, Double> after = completedCounts();
    Map<String, Long> database = terminalDatabaseCounts();

    long totalDatabase = database.values().stream().mapToLong(Long::longValue).sum();
    double totalMetrics =
        after.entrySet().stream()
            .mapToDouble(entry -> entry.getValue() - before.getOrDefault(entry.getKey(), 0.0))
            .sum();
    assertEquals(totalDatabase, Math.round(totalMetrics), "total completed counter delta");

    for (String key : allOutcomeGroups()) {
      double delta = after.getOrDefault(key, 0.0) - before.getOrDefault(key, 0.0);
      long rows = database.getOrDefault(key, 0L);
      assertEquals(rows, Math.round(delta), "completed outcome group " + key);
    }
    assertEquals(pullRequest.created(), true);
  }

  @Test
  void remoteBuilderTerminalTransitionsMatchEveryTerminalDatabaseRecord() {
    boolean previousLifecycle = lifecycle.enabled();
    boolean previousEnabled = remoteEligibility.enabled();
    boolean previousPrivate = remoteEligibility.allowPrivateProjects();
    Long builder =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Builder b = new Builder();
              b.name = "reconcile-" + UUID.randomUUID();
              b.slots = 4;
              b.status = Builder.Status.ONLINE;
              b.createdAt = Instant.now();
              b.persistAndFlush();
              return b.id;
            });
    try {
      Map<String, Double> before = completedCounts();

      // BuilderControlPlane.complete: normal pass and cancellation override.
      Long completedPassed = remoteQueued(Build.Trigger.MANUAL);
      QuarkusTransaction.requiringNew()
          .run(() -> control.claim(builder, "session-a", 4, List.of(), true));
      QuarkusTransaction.requiringNew()
          .run(() ->
              control.complete(
                  completedPassed,
                  builder,
                  "session-a",
                  Build.Status.PASSED,
                  0,
                  null,
                  false,
                  null));
      Long completedCancelled = remoteQueued(Build.Trigger.POLL);
      QuarkusTransaction.requiringNew()
          .run(() -> control.claim(builder, "session-a", 4, List.of(), true));
      setCancelRequested(completedCancelled);
      QuarkusTransaction.requiringNew()
          .run(() ->
              control.complete(
                  completedCancelled,
                  builder,
                  "session-a",
                  Build.Status.PASSED,
                  0,
                  null,
                  false,
                  null));

      // BuilderControlPlane.takeover: acked failure and cancellation, then failAckedMissing.
      Long takeoverFailed = remoteQueued(Build.Trigger.MANUAL);
      Long takeoverCancelled = remoteQueued(Build.Trigger.POLL);
      QuarkusTransaction.requiringNew()
          .run(() -> control.claim(builder, "session-a", 4, List.of(), true));
      QuarkusTransaction.requiringNew()
          .run(() -> {
            control.started(takeoverFailed, builder, "session-a");
            control.started(takeoverCancelled, builder, "session-a");
          });
      setCancelRequested(takeoverCancelled);
      QuarkusTransaction.requiringNew()
          .run(() ->
              Build.getEntityManager()
                  .createNativeQuery(
                      "update builder set sessionheartbeatat = now() - interval '60 seconds'"
                          + " where id = ?1")
                  .setParameter(1, builder)
                  .executeUpdate());
      QuarkusTransaction.requiringNew()
          .run(() -> control.claim(builder, "session-b", 4, List.of(), true));
      Long missing = remoteQueued(Build.Trigger.SCHEDULE);
      QuarkusTransaction.requiringNew()
          .run(() -> control.claim(builder, "session-b", 4, List.of(), true));
      QuarkusTransaction.requiringNew()
          .run(() -> {
            control.started(missing, builder, "session-b");
            Build.getEntityManager()
                .createNativeQuery(
                    "update build set leaseexpiresat = now() - interval '1 second'"
                        + " where id = ?1")
                .setParameter(1, missing)
                .executeUpdate();
          });
      QuarkusTransaction.requiringNew()
          .run(() -> control.claim(builder, "session-b", 4, List.of(), true));

      // BuilderEnrollmentService.revoke terminates running builds.
      remoteQueued(Build.Trigger.MANUAL);
      Long revokedCancelled = remoteQueued(Build.Trigger.POLL);
      QuarkusTransaction.requiringNew()
          .run(() -> control.claim(builder, "session-b", 4, List.of(), true));
      setCancelRequested(revokedCancelled);
      assertTrue(enrollments.revoke(builder));

      // BuilderLifecycle.failIneligibleQueued: disabled and private-project sweeps.
      lifecycle.setEnabled(false);
      remoteQueued(Build.Trigger.MANUAL);
      lifecycle.reap();
      lifecycle.setEnabled(true);
      remoteEligibility.setEnabled(true);
      remoteEligibility.setAllowPrivateProjects(false);
      QuarkusTransaction.requiringNew()
          .run(() ->
              Build.getEntityManager()
                  .createNativeQuery("update project set privaterepository = true where id = ?1")
                  .setParameter(1, project)
                  .executeUpdate());
      remoteQueued(Build.Trigger.POLL);
      lifecycle.reap();

      Map<String, Double> after = completedCounts();
      Map<String, Long> database = terminalDatabaseCounts();
      long totalDatabase = database.values().stream().mapToLong(Long::longValue).sum();
      double totalMetrics =
          after.entrySet().stream()
              .mapToDouble(entry -> entry.getValue() - before.getOrDefault(entry.getKey(), 0.0))
              .sum();
      assertEquals(totalDatabase, Math.round(totalMetrics), "remote terminal counter delta");
      for (String key : allOutcomeGroups()) {
        double delta = after.getOrDefault(key, 0.0) - before.getOrDefault(key, 0.0);
        long rows = database.getOrDefault(key, 0L);
        assertEquals(rows, Math.round(delta), "remote completed outcome group " + key);
      }
    } finally {
      lifecycle.setEnabled(previousLifecycle);
      remoteEligibility.setEnabled(previousEnabled);
      remoteEligibility.setAllowPrivateProjects(previousPrivate);
    }
  }

  @Test
  void repeatedReapAndStaleCompletionDoNotDoubleCount() {
    Map<String, Double> before = completedCounts();
    Long id = remoteQueued(Build.Trigger.MANUAL);
    assertEquals(
        id,
        ownership.claimRemote(11L, "session-a", Duration.ofMinutes(1), Duration.ofMinutes(10)).id);
    expire(id, "leaseexpiresat");
    assertEquals(1, ownership.reap(Duration.ZERO, Duration.ofSeconds(30)));
    assertEquals(0, ownership.reap(Duration.ZERO, Duration.ofSeconds(30)));
    assertEquals(
        false, ownership.complete(id, 11L, "session-a", Build.Status.PASSED, 0, null, false, null));
    assertEquals(
        false, ownership.complete(id, 12L, "session-a", Build.Status.PASSED, 0, null, false, null));

    Map<String, Double> after = completedCounts();
    double delta =
        after.getOrDefault("remote|failed|manual", 0.0)
            - before.getOrDefault("remote|failed|manual", 0.0);
    assertEquals(1.0, delta);
    assertEquals(1L, terminalDatabaseCounts().get("remote|failed|manual"));
  }

  private Long submit(Build.Trigger trigger) {
    return runner.submit(project, "metrics", url, "main", null, null, trigger, null, null, null).id;
  }

  private Long localRunning(Build.Trigger trigger) {
    Instant requested = Instant.now().minusSeconds(20);
    Instant started = Instant.now().minusSeconds(10);
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Build b = new Build();
          b.projectId = project;
          b.number = Build.nextNumber(project);
          b.requestedBy = "metrics-reconcile";
          b.status = Build.Status.RUNNING;
          b.requestedAt = requested;
          b.startedAt = started;
          b.repositoryUrl = url;
          b.branch = "main";
          b.location = Build.Location.LOCAL;
          b.trigger = trigger;
          b.persist();
          return b.id;
        });
  }

  private Long remoteQueued(Build.Trigger trigger) {
    Instant requested = Instant.now().minusSeconds(20);
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Build b = new Build();
          b.projectId = project;
          b.number = Build.nextNumber(project);
          b.requestedBy = "metrics-reconcile";
          b.status = Build.Status.QUEUED;
          b.requestedAt = requested;
          b.repositoryUrl = url;
          b.branch = "main";
          b.location = Build.Location.REMOTE;
          b.trigger = trigger;
          b.persist();
          return b.id;
        });
  }

  private static void setCancelRequested(Long id) {
    QuarkusTransaction.requiringNew()
        .run(() -> Build.update("cancelRequested = true where id = ?1", id));
  }

  private static void expire(Long id, String column) {
    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.getEntityManager()
                .createNativeQuery(
                    "update build set " + column + " = now() - interval '1 hour' where id = ?1")
                .setParameter(1, id)
                .executeUpdate());
  }

  private Map<String, Double> completedCounts() {
    Map<String, Double> counts = new LinkedHashMap<>();
    for (String key : allOutcomeGroups()) {
      String[] parts = key.split("\\|");
      Counter counter =
          registry
              .find("cisys.builds.completed")
              .tags("location", parts[0], "outcome", parts[1], "trigger", parts[2])
              .counter();
      if (counter != null) {
        counts.put(key, counter.count());
      }
    }
    return counts;
  }

  private static List<String> allOutcomeGroups() {
    List<String> groups = new java.util.ArrayList<>();
    for (String location : new String[] {"local", "remote"}) {
      for (String outcome : new String[] {"passed", "failed", "cancelled"}) {
        for (String trigger : new String[] {"manual", "poll", "pull_request", "other"}) {
          groups.add(location + "|" + outcome + "|" + trigger);
        }
      }
    }
    return groups;
  }

  @SuppressWarnings("unchecked")
  private Map<String, Long> terminalDatabaseCounts() {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          List<Object[]> rows =
              Build.getEntityManager()
                  .createNativeQuery(
                      "select location, status, trigger, count(*) from build"
                          + " where status in ('PASSED', 'FAILED', 'CANCELLED')"
                          + " group by location, status, trigger")
                  .getResultList();
          Map<String, Long> counts = new LinkedHashMap<>();
          for (Object[] row : rows) {
            String key =
                BuildMetrics.location(Build.Location.valueOf(String.valueOf(row[0])))
                    + "|"
                    + BuildMetrics.outcome(Build.Status.valueOf(String.valueOf(row[1])))
                    + "|"
                    + BuildMetrics.trigger(Build.Trigger.valueOf(String.valueOf(row[2])));
            counts.put(key, ((Number) row[3]).longValue());
          }
          return counts;
        });
  }
}
