/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.arc.ClientProxy;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

@QuarkusTest
class BuildMetricsTest {
  private static final int MANAGEMENT_PORT = 9001;

  @Inject BuildMetrics metrics;
  @Inject MeterRegistry registry;

  @Test
  void submittedIsCountedOnlyAfterTheTransactionCommits() {
    double before = count("cisys.builds.submitted", "location", "local");

    assertThrows(
        IllegalStateException.class,
        () ->
            QuarkusTransaction.requiringNew()
                .run(() -> {
                  metrics.submittedAfterCommit(Build.Location.LOCAL);
                  throw new IllegalStateException("rollback");
                }));
    assertEquals(before, count("cisys.builds.submitted", "location", "local"));

    QuarkusTransaction.requiringNew().run(() -> metrics.submittedAfterCommit(Build.Location.LOCAL));
    assertEquals(before + 1, count("cisys.builds.submitted", "location", "local"));

    Set<String> keys =
        registry.get("cisys.builds.submitted").counter().getId().getTags().stream()
            .map(tag -> tag.getKey())
            .collect(Collectors.toSet());
    assertEquals(Set.of("location"), keys);
  }

  @Test
  void claimAndCompletionUseBoundedLabelsAndPersistedDurations() {
    double claimedBefore = count("cisys.builds.claimed", "location", "remote", "result", "claimed");
    double completedBefore =
        count(
            "cisys.builds.completed", "location", "local", "outcome", "passed", "trigger", "other");
    double queueBefore =
        timerCount("cisys.builds.queue.duration", "location", "remote", "trigger", "pull_request");
    double executionBefore =
        timerCount(
            "cisys.builds.execution.duration",
            "location",
            "local",
            "outcome",
            "passed",
            "trigger",
            "other");

    metrics.claimedAfterCommit(
        Build.Location.REMOTE,
        Build.Trigger.PULL_REQUEST,
        BuildMetrics.Claim.CLAIMED,
        Duration.ofSeconds(4));
    metrics.completedAfterCommit(
        Build.Location.LOCAL, null, Build.Status.PASSED, Duration.ofSeconds(12));

    assertEquals(
        claimedBefore + 1,
        count("cisys.builds.claimed", "location", "remote", "result", "claimed"));
    assertEquals(
        completedBefore + 1,
        count(
            "cisys.builds.completed",
            "location",
            "local",
            "outcome",
            "passed",
            "trigger",
            "other"));
    assertEquals(
        queueBefore + 1,
        timerCount("cisys.builds.queue.duration", "location", "remote", "trigger", "pull_request"));
    assertEquals(
        executionBefore + 1,
        timerCount(
            "cisys.builds.execution.duration",
            "location",
            "local",
            "outcome",
            "passed",
            "trigger",
            "other"));
    assertEquals(
        4_000_000_000L,
        timerTotal("cisys.builds.queue.duration", "location", "remote", "trigger", "pull_request"));
    assertEquals(
        12_000_000_000L,
        timerTotal(
            "cisys.builds.execution.duration",
            "location",
            "local",
            "outcome",
            "passed",
            "trigger",
            "other"));
    assertEquals(
        Set.of("location", "result"),
        tags("cisys.builds.claimed", "location", "remote", "result", "claimed"));
    assertEquals(
        Set.of("location", "outcome", "trigger"),
        tags(
            "cisys.builds.execution.duration",
            "location",
            "local",
            "outcome",
            "passed",
            "trigger",
            "other"));
  }

  @Test
  void scheduleTriggerMapsToOtherAndStartedlessCompletionSkipsExecutionTimer() {
    double before =
        count(
            "cisys.builds.completed",
            "location",
            "remote",
            "outcome",
            "failed",
            "trigger",
            "other");
    double executionsBefore =
        timerCount(
            "cisys.builds.execution.duration",
            "location",
            "remote",
            "outcome",
            "failed",
            "trigger",
            "other");

    metrics.completedAfterCommit(
        Build.Location.REMOTE, Build.Trigger.SCHEDULE, Build.Status.FAILED, null);

    assertEquals(
        before + 1,
        count(
            "cisys.builds.completed",
            "location",
            "remote",
            "outcome",
            "failed",
            "trigger",
            "other"));
    assertEquals(
        executionsBefore,
        timerCount(
            "cisys.builds.execution.duration",
            "location",
            "remote",
            "outcome",
            "failed",
            "trigger",
            "other"));
  }

  @Test
  void transferMetricsUseBoundedLabelsAndCountAcceptedBytes() {
    double acceptedBefore =
        count("cisys.builds.transfers", "kind", "log", "result", "accepted", "reason", "other");
    double bytesBefore = count("cisys.builds.transfer.bytes", "kind", "log");
    metrics.transferAccepted(BuildMetrics.TransferKind.LOG, 123);
    assertEquals(
        acceptedBefore + 1,
        count("cisys.builds.transfers", "kind", "log", "result", "accepted", "reason", "other"));
    assertEquals(bytesBefore + 123, count("cisys.builds.transfer.bytes", "kind", "log"));
    assertEquals(
        Set.of("kind", "result", "reason"),
        tags("cisys.builds.transfers", "kind", "log", "result", "accepted", "reason", "other"));
    assertEquals(Set.of("kind"), tags("cisys.builds.transfer.bytes", "kind", "log"));

    double rejectedBefore =
        count(
            "cisys.builds.transfers",
            "kind",
            "artifact",
            "result",
            "rejected",
            "reason",
            "too_large");
    metrics.transferRejected(
        BuildMetrics.TransferKind.ARTIFACT, BuildMetrics.TransferRejection.TOO_LARGE);
    assertEquals(
        rejectedBefore + 1,
        count(
            "cisys.builds.transfers",
            "kind",
            "artifact",
            "result",
            "rejected",
            "reason",
            "too_large"));

    double failedBefore =
        count("cisys.builds.transfers", "kind", "artifact", "result", "failed", "reason", "other");
    metrics.transferFailed(BuildMetrics.TransferKind.ARTIFACT);
    assertEquals(
        failedBefore + 1,
        count("cisys.builds.transfers", "kind", "artifact", "result", "failed", "reason", "other"));

    for (BuildMetrics.TransferRejection reason : BuildMetrics.TransferRejection.values()) {
      String label = reason.name().toLowerCase(java.util.Locale.ROOT);
      double before =
          count("cisys.builds.transfers", "kind", "log", "result", "rejected", "reason", label);
      metrics.transferRejected(BuildMetrics.TransferKind.LOG, reason);
      assertEquals(
          before + 1,
          count("cisys.builds.transfers", "kind", "log", "result", "rejected", "reason", label));
    }

    BuildMetrics target = ClientProxy.unwrap(metrics);
    MeterRegistry saved = target.registry;
    MeterRegistry failing = failingRegistry();
    target.registry = failing;
    try {
      assertDoesNotThrow(() -> {
        target.transferAccepted(BuildMetrics.TransferKind.LOG, 1);
        target.transferRejected(
            BuildMetrics.TransferKind.LOG, BuildMetrics.TransferRejection.OTHER);
        target.transferFailed(BuildMetrics.TransferKind.ARTIFACT);
      });
    } finally {
      target.registry = saved;
      failing.close();
    }
  }

  @Test
  void refreshFailureMetricFailureDoesNotEscape() {
    BuildMetrics target = ClientProxy.unwrap(metrics);
    MeterRegistry saved = target.registry;
    MeterRegistry failing = failingRegistry();
    target.registry = failing;
    try {
      assertDoesNotThrow(target::refreshFailed);
    } finally {
      target.registry = saved;
      failing.close();
    }
  }

  private static MeterRegistry failingRegistry() {
    return new SimpleMeterRegistry() {
      @Override
      protected Counter newCounter(io.micrometer.core.instrument.Meter.Id id) {
        throw new IllegalStateException("registry unavailable");
      }
    };
  }

  @Test
  void localPhaseDurationUsesBoundedLabelsAndPhaseSpecificHistogramBuckets() {
    double before =
        timerCount("cisys.builds.phase.duration", "phase", "image.build", "result", "success");
    long totalBefore =
        timerTotalOrZero(
            "cisys.builds.phase.duration", "phase", "image.build", "result", "success");
    double cleanupBefore =
        timerCount("cisys.builds.phase.duration", "phase", "cleanup", "result", "failure");
    metrics.record(BuildExecution.Phase.IMAGE_BUILD, true, Duration.ofSeconds(2));
    metrics.record(BuildExecution.Phase.CLEANUP, false, Duration.ofMillis(15));
    assertEquals(
        before + 1,
        timerCount("cisys.builds.phase.duration", "phase", "image.build", "result", "success"));
    assertEquals(
        cleanupBefore + 1,
        timerCount("cisys.builds.phase.duration", "phase", "cleanup", "result", "failure"));
    assertEquals(
        2_000_000_000L,
        timerTotal("cisys.builds.phase.duration", "phase", "image.build", "result", "success")
            - totalBefore);
    assertEquals(
        Set.of("phase", "result"),
        tags("cisys.builds.phase.duration", "phase", "image.build", "result", "success"));
    for (BuildExecution.Phase phase : BuildExecution.Phase.values()) {
      assertDoesNotThrow(() -> metrics.record(phase, true, Duration.ofMillis(1)));
    }

    String scrape =
        given()
            .port(MANAGEMENT_PORT)
            .accept("text/plain")
            .get("/metrics")
            .then()
            .statusCode(200)
            .extract()
            .asString();
    assertTrue(scrape.contains("cisys_builds_phase_duration_seconds_bucket"));
    assertTrue(scrape.contains("phase=\"image.build\""));
    assertTrue(scrape.contains("le=\"1800.0\""));
    assertTrue(scrape.contains("phase=\"cleanup\""));
    assertTrue(scrape.contains("le=\"0.01\""));

    BuildMetrics target = ClientProxy.unwrap(metrics);
    MeterRegistry saved = target.registry;
    MeterRegistry failing = failingRegistry();
    target.registry = failing;
    try {
      assertDoesNotThrow(
          () -> target.record(BuildExecution.Phase.WORKSPACE_PREPARE, true, Duration.ofMillis(1)));
    } finally {
      target.registry = saved;
      failing.close();
    }
  }

  @Test
  void explicitHistogramBucketsAreExposedInPrometheusExposition() {
    metrics.claimedAfterCommit(
        Build.Location.LOCAL,
        Build.Trigger.MANUAL,
        BuildMetrics.Claim.CLAIMED,
        Duration.ofSeconds(2));
    metrics.completedAfterCommit(
        Build.Location.LOCAL, Build.Trigger.MANUAL, Build.Status.FAILED, Duration.ofSeconds(30));
    metrics.sourceArchiveCreated(true, Duration.ofSeconds(2));

    String scrape =
        given()
            .port(MANAGEMENT_PORT)
            .accept("text/plain")
            .get("/metrics")
            .then()
            .statusCode(200)
            .extract()
            .asString();

    assertTrue(scrape.contains("cisys_builds_queue_duration_seconds_bucket"));
    assertTrue(scrape.contains("cisys_builds_execution_duration_seconds_bucket"));
    assertTrue(scrape.contains("cisys_source_archives_duration_seconds_bucket"));
    assertTrue(scrape.contains("le=\"3600.0\""));
  }

  private double count(String name, String... tags) {
    Counter counter = registry.find(name).tags(tags).counter();
    return counter == null ? 0 : counter.count();
  }

  private double timerCount(String name, String... tags) {
    Timer timer = registry.find(name).tags(tags).timer();
    return timer == null ? 0 : timer.count();
  }

  private long timerTotal(String name, String... tags) {
    Timer timer = registry.find(name).tags(tags).timer();
    assertNotNull(timer);
    return (long) timer.totalTime(java.util.concurrent.TimeUnit.NANOSECONDS);
  }

  private long timerTotalOrZero(String name, String... tags) {
    Timer timer = registry.find(name).tags(tags).timer();
    return timer == null ? 0 : (long) timer.totalTime(java.util.concurrent.TimeUnit.NANOSECONDS);
  }

  private Set<String> tags(String name, String... tags) {
    var meter = registry.find(name).tags(tags).meter();
    assertNotNull(meter);
    return meter.getId().getTags().stream().map(tag -> tag.getKey()).collect(Collectors.toSet());
  }
}
