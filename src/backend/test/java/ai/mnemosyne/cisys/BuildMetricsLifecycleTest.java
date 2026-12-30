/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
class BuildMetricsLifecycleTest {
  @Inject BuildRunner runner;
  @Inject BuildOwnership ownership;
  @Inject MeterRegistry registry;

  Long project;
  String url;

  @BeforeEach
  void setup() {
    runner = io.quarkus.arc.ClientProxy.unwrap(runner);
    ownership = io.quarkus.arc.ClientProxy.unwrap(ownership);
    QuarkusTransaction.requiringNew()
        .run(() -> {
          WebhookDelivery.deleteAll();
          ProjectWebhook.deleteAll();
          Build.deleteAll();
          Project.deleteAll();
        });
    String suffix = UUID.randomUUID().toString();
    url = "https://github.com/example/" + suffix + ".git";
    project =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Project p = new Project();
              p.name = "metrics-life-" + suffix;
              p.ownerSubject = "metrics-life";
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
          Project.deleteAll();
        });
  }

  @Test
  void submittedCountsNewAndRevivedPullRequestBuildsButNotDeduplicatedPolls() {
    double before = submittedLocal();

    BuildRunner.Submission created =
        runner.submitPullRequest(project, url, "main", "revived-revision", 7, "GITHUB");
    assertEquals(true, created.created());
    assertEquals(before + 1, submittedLocal(), "new pull request build is submitted once");

    assertEquals(1, runner.reconcilePullRequestBuilds(project, Set.of()));
    BuildRunner.Submission replaced =
        runner.submitPullRequest(project, url, "main", "revived-revision", 8, "GITHUB");
    assertEquals(true, replaced.created());
    assertEquals(created.build().id, replaced.build().id, "the cancelled row is revived");
    assertEquals(before + 2, submittedLocal(), "the revived pull request build is submitted again");

    BuildRunner.Submission duplicate =
        runner.submitPullRequest(project, url, "main", "revived-revision", 9, "GITHUB");
    assertEquals(false, duplicate.created());
    assertEquals(before + 2, submittedLocal(), "an existing build is not submitted again");
  }

  @Test
  void localAndRemoteClaimsUseLocationTriggerAndQueueDuration() {
    double localClaimsBefore = claimed("local");
    double remoteClaimsBefore = claimed("remote");
    double localQueueBefore = queueCount("local", "poll");
    double remoteQueueBefore = queueCount("remote", "other");
    long localQueueTotalBefore = queueTotal("local", "poll");
    long remoteQueueTotalBefore = queueTotal("remote", "other");

    Build local =
        runner.submit(
            project, "metrics", url, "main", null, null, Build.Trigger.POLL, null, null, null);
    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.update(
                "requestedAt = ?1 where id = ?2", Instant.now().minusSeconds(10), local.id));
    assertNotNull(runner.claim());

    QuarkusTransaction.requiringNew()
        .run(() -> {
          Build remote = new Build();
          remote.projectId = project;
          remote.number = Build.nextNumber(project);
          remote.requestedBy = "metrics-life";
          remote.status = Build.Status.QUEUED;
          remote.requestedAt = Instant.now().minusSeconds(6);
          remote.repositoryUrl = url;
          remote.branch = "main";
          remote.location = Build.Location.REMOTE;
          remote.trigger = Build.Trigger.SCHEDULE;
          remote.persist();
        });
    assertNotNull(
        ownership.claimRemote(
            11L, "metrics-session", Duration.ofMinutes(1), Duration.ofMinutes(10)));

    assertEquals(localClaimsBefore + 1, claimed("local"));
    assertEquals(remoteClaimsBefore + 1, claimed("remote"));
    assertEquals(localQueueBefore + 1, queueCount("local", "poll"));
    assertEquals(remoteQueueBefore + 1, queueCount("remote", "other"));
    assertTrue(
        queueTotal("local", "poll") - localQueueTotalBefore >= Duration.ofSeconds(9).toNanos());
    assertTrue(
        queueTotal("remote", "other") - remoteQueueTotalBefore >= Duration.ofSeconds(5).toNanos());
  }

  private double submittedLocal() {
    Counter counter = registry.find("cisys.builds.submitted").tag("location", "local").counter();
    return counter == null ? 0 : counter.count();
  }

  private double claimed(String location) {
    Counter counter =
        registry
            .find("cisys.builds.claimed")
            .tags("location", location, "result", "claimed")
            .counter();
    return counter == null ? 0 : counter.count();
  }

  private double queueCount(String location, String trigger) {
    Timer timer =
        registry
            .find("cisys.builds.queue.duration")
            .tags("location", location, "trigger", trigger)
            .timer();
    return timer == null ? 0 : timer.count();
  }

  private long queueTotal(String location, String trigger) {
    Timer timer =
        registry
            .find("cisys.builds.queue.duration")
            .tags("location", location, "trigger", trigger)
            .timer();
    return timer == null ? 0 : (long) timer.totalTime(TimeUnit.NANOSECONDS);
  }
}
