/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
class BuildMetricsRemoteBuilderTest {
  private static final Set<String> BUILDER_EVENTS =
      Set.of("enrolled", "drained", "revoked", "deleted", "released", "takeover");
  private static final Set<String> BUILDER_STATUSES =
      Set.of("pending", "online", "offline", "draining", "revoked");
  private static final Set<String> TERMINATION_REASONS =
      Set.of(
          "lease_expired",
          "deadline_exceeded",
          "builder_restarted",
          "builder_revoked",
          "ineligible_disabled",
          "ineligible_private",
          "source_archive");

  @Inject BuilderControlPlane control;
  @Inject BuilderEnrollmentService enrollments;
  @Inject BuilderLifecycle lifecycle;
  @Inject RemoteEligibility remoteEligibility;
  @Inject BuildOwnership ownership;
  @Inject BuildRunner runner;
  @Inject MeterRegistry registry;

  private boolean lifecycleEnabled;
  private boolean eligibilityEnabled;
  private boolean allowPrivate;

  @BeforeEach
  void setup() {
    control = io.quarkus.arc.ClientProxy.unwrap(control);
    enrollments = io.quarkus.arc.ClientProxy.unwrap(enrollments);
    lifecycle = io.quarkus.arc.ClientProxy.unwrap(lifecycle);
    remoteEligibility = io.quarkus.arc.ClientProxy.unwrap(remoteEligibility);
    ownership = io.quarkus.arc.ClientProxy.unwrap(ownership);
    runner = io.quarkus.arc.ClientProxy.unwrap(runner);
    ownership.resetStartup(Instant.now().minus(Duration.ofHours(1)));
    control.claimUpdateHook = null;
    control.heartbeatHook = null;
    control.afterClaimHook = null;
    control.allowPrivateProjects = false;
    lifecycleEnabled = lifecycle.enabled();
    eligibilityEnabled = remoteEligibility.enabled();
    allowPrivate = remoteEligibility.allowPrivateProjects();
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

  @AfterEach
  void cleanup() {
    control.claimUpdateHook = null;
    control.heartbeatHook = null;
    control.afterClaimHook = null;
    lifecycle.setEnabled(lifecycleEnabled);
    remoteEligibility.setEnabled(eligibilityEnabled);
    remoteEligibility.setAllowPrivateProjects(allowPrivate);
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
  void builderLifecycleEventsStatusTransitionsAndHeartbeatsAreCountedOnce() {
    double enrolledBefore = count("cisys.builders.events", "event", "enrolled");
    double pendingToOnlineBefore = transition("pending", "online");
    double heartbeatsBefore = count("cisys.builders.heartbeats");

    BuilderEnrollmentService.Enrollment enrollment = enrollNewBuilder("metrics-enrolled-", 2);
    assertNotNull(enrollment);
    Long builder = enrollment.builderId();
    assertEquals(1.0, count("cisys.builders.events", "event", "enrolled") - enrolledBefore);
    assertEquals(1.0, transition("pending", "online") - pendingToOnlineBefore);
    assertEquals(Set.of("event"), tagKeys("cisys.builders.events", "event", "enrolled"));
    assertEquals(
        Set.of("from", "to"),
        tagKeys("cisys.builders.status.transitions", "from", "pending", "to", "online"));

    QuarkusTransaction.requiringNew()
        .run(() -> control.heartbeat(builder, "session-1", "1.0", 2, List.of()));
    assertEquals(1.0, count("cisys.builders.heartbeats") - heartbeatsBefore);

    lifecycle.setEnabled(true);
    ageHeartbeat(builder, "session-1", 60);
    double onlineToOfflineBefore = transition("online", "offline");
    lifecycle.presence();
    assertEquals(1.0, transition("online", "offline") - onlineToOfflineBefore);

    double offlineToOnlineBefore = transition("offline", "online");
    double takeoverBefore = count("cisys.builders.events", "event", "takeover");
    claim(builder, "session-2", 2, List.of());
    assertEquals(1.0, transition("offline", "online") - offlineToOnlineBefore);
    assertEquals(1.0, count("cisys.builders.events", "event", "takeover") - takeoverBefore);

    double releasedBefore = count("cisys.builders.events", "event", "released");
    assertTrue(QuarkusTransaction.requiringNew().call(() -> control.release(builder, "session-2")));
    assertEquals(1.0, count("cisys.builders.events", "event", "released") - releasedBefore);

    double drainedBefore = count("cisys.builders.events", "event", "drained");
    double onlineToDrainingBefore = transition("online", "draining");
    assertTrue(enrollments.drain(builder));
    assertEquals(1.0, count("cisys.builders.events", "event", "drained") - drainedBefore);
    assertEquals(1.0, transition("online", "draining") - onlineToDrainingBefore);

    double revokedBefore = count("cisys.builders.events", "event", "revoked");
    double drainingToRevokedBefore = transition("draining", "revoked");
    assertTrue(enrollments.revoke(builder));
    assertEquals(1.0, count("cisys.builders.events", "event", "revoked") - revokedBefore);
    assertEquals(1.0, transition("draining", "revoked") - drainingToRevokedBefore);
    assertFalse(enrollments.revoke(builder), "a duplicate revoke must not count again");
    assertEquals(1.0, count("cisys.builders.events", "event", "revoked") - revokedBefore);
    assertEquals(1.0, transition("draining", "revoked") - drainingToRevokedBefore);

    double deletedBefore = count("cisys.builders.events", "event", "deleted");
    assertTrue(enrollments.delete(builder));
    assertEquals(1.0, count("cisys.builders.events", "event", "deleted") - deletedBefore);
  }

  @Test
  void remoteClaimsReplaysHeartbeatsAndRollbacks() {
    Long builder = newBuilder(Builder.Status.ONLINE, 2);
    Long project = newProject(false);
    Long id = queued(project, Build.Trigger.MANUAL, Instant.now().minusSeconds(10), false);

    double claimedBefore = count("cisys.builds.claimed", "location", "remote", "result", "claimed");
    double replayedBefore =
        count("cisys.builds.claimed", "location", "remote", "result", "replayed");
    double queueBefore =
        timerCount("cisys.builds.queue.duration", "location", "remote", "trigger", "manual");
    long queueTotalBefore =
        timerTotal("cisys.builds.queue.duration", "location", "remote", "trigger", "manual");
    double heartbeatsBefore = count("cisys.builders.heartbeats");

    BuilderControlPlane.ClaimResult first = claim(builder, "session-a", 1, List.of());
    assertEquals(1, first.jobs().size());
    assertFalse(first.jobs().get(0).replayed());
    assertEquals(
        1.0,
        count("cisys.builds.claimed", "location", "remote", "result", "claimed") - claimedBefore);
    assertEquals(
        1.0,
        timerCount("cisys.builds.queue.duration", "location", "remote", "trigger", "manual")
            - queueBefore);
    long firstQueueTotal =
        timerTotal("cisys.builds.queue.duration", "location", "remote", "trigger", "manual");
    assertTrue(firstQueueTotal - queueTotalBefore >= Duration.ofSeconds(9).toNanos());
    assertEquals(
        Set.of("location", "result"),
        tagKeys("cisys.builds.claimed", "location", "remote", "result", "claimed"));

    BuilderControlPlane.ClaimResult replay = claim(builder, "session-a", 1, List.of());
    assertEquals(1, replay.jobs().size());
    assertTrue(replay.jobs().get(0).replayed());
    assertEquals(
        1.0,
        count("cisys.builds.claimed", "location", "remote", "result", "replayed") - replayedBefore);
    assertEquals(
        0.0,
        count("cisys.builds.claimed", "location", "remote", "result", "claimed")
            - claimedBefore
            - 1.0);
    assertEquals(
        0.0,
        timerCount("cisys.builds.queue.duration", "location", "remote", "trigger", "manual")
            - queueBefore
            - 1.0);
    assertEquals(
        firstQueueTotal,
        timerTotal("cisys.builds.queue.duration", "location", "remote", "trigger", "manual"),
        "replays must not record the queue duration again");

    QuarkusTransaction.requiringNew()
        .run(() -> control.heartbeat(builder, "session-a", "1", 1, List.of(id)));
    assertEquals(1.0, count("cisys.builders.heartbeats") - heartbeatsBefore);
    assertEquals(
        0.0,
        count("cisys.builds.claimed", "location", "remote", "result", "replayed")
            - replayedBefore
            - 1.0);
    assertEquals(
        0.0,
        count("cisys.builds.claimed", "location", "remote", "result", "claimed")
            - claimedBefore
            - 1.0);

    assertTrue(claim(builder, "session-a", 1, List.of(id)).jobs().isEmpty());
    assertEquals(
        0.0,
        count("cisys.builds.claimed", "location", "remote", "result", "replayed")
            - replayedBefore
            - 1.0);

    Long second = queued(project, Build.Trigger.MANUAL, Instant.now(), false);
    assertThrows(
        IllegalStateException.class,
        () ->
            QuarkusTransaction.requiringNew()
                .run(() -> {
                  control.claim(builder, "session-a", 1, List.of(id), true);
                  throw new IllegalStateException("rollback claim");
                }));
    assertEquals(
        0.0,
        count("cisys.builds.claimed", "location", "remote", "result", "claimed")
            - claimedBefore
            - 1.0);
    assertEquals(Build.Status.QUEUED, read(second).status);

    assertThrows(
        IllegalStateException.class,
        () ->
            QuarkusTransaction.requiringNew()
                .run(() -> {
                  control.claim(builder, "session-a", 1, List.of(), true);
                  throw new IllegalStateException("rollback replay");
                }));
    assertEquals(
        0.0,
        count("cisys.builds.claimed", "location", "remote", "result", "replayed")
            - replayedBefore
            - 1.0);
    assertEquals(Build.Status.QUEUED, read(second).status);
  }

  @Test
  void remoteCompletionRecordsTerminalOutcomeOnceAndRollsBack() {
    Long builder = newBuilder(Builder.Status.ONLINE, 2);
    Long project = newProject(false);
    queued(project, Build.Trigger.MANUAL, Instant.now(), false);
    claim(builder, "session-a", 2, List.of());
    Long passed = readRunning(project).id;

    double completedBefore =
        count(
            "cisys.builds.completed",
            "location",
            "remote",
            "outcome",
            "passed",
            "trigger",
            "manual");
    double executionsBefore =
        timerCount(
            "cisys.builds.execution.duration",
            "location",
            "remote",
            "outcome",
            "passed",
            "trigger",
            "manual");

    assertEquals(
        BuilderControlPlane.WriteResult.OK,
        complete(passed, builder, "session-a", Build.Status.PASSED));
    assertEquals(
        1.0,
        count(
                "cisys.builds.completed",
                "location",
                "remote",
                "outcome",
                "passed",
                "trigger",
                "manual")
            - completedBefore);
    assertEquals(
        1.0,
        timerCount(
                "cisys.builds.execution.duration",
                "location",
                "remote",
                "outcome",
                "passed",
                "trigger",
                "manual")
            - executionsBefore);
    assertEquals(
        BuilderControlPlane.WriteResult.NOT_FOUND,
        complete(passed, builder, "session-a", Build.Status.PASSED));
    assertEquals(
        1.0,
        count(
                "cisys.builds.completed",
                "location",
                "remote",
                "outcome",
                "passed",
                "trigger",
                "manual")
            - completedBefore);

    queued(project, Build.Trigger.MANUAL, Instant.now(), false);
    claim(builder, "session-a", 2, List.of());
    Long failed = readRunning(project).id;
    double failedBefore =
        count(
            "cisys.builds.completed",
            "location",
            "remote",
            "outcome",
            "failed",
            "trigger",
            "manual");
    assertThrows(
        IllegalStateException.class,
        () ->
            QuarkusTransaction.requiringNew()
                .run(() -> {
                  control.complete(
                      failed, builder, "session-a", Build.Status.FAILED, 1, null, false, null);
                  throw new IllegalStateException("rollback completion");
                }));
    assertEquals(
        0.0,
        count(
                "cisys.builds.completed",
                "location",
                "remote",
                "outcome",
                "failed",
                "trigger",
                "manual")
            - failedBefore);
    assertEquals(Build.Status.RUNNING, read(failed).status);
    assertEquals(
        BuilderControlPlane.WriteResult.OK,
        complete(failed, builder, "session-a", Build.Status.FAILED));
    assertEquals(
        1.0,
        count(
                "cisys.builds.completed",
                "location",
                "remote",
                "outcome",
                "failed",
                "trigger",
                "manual")
            - failedBefore);

    queued(project, Build.Trigger.POLL, Instant.now(), false);
    claim(builder, "session-a", 2, List.of());
    Long cancelled = readRunning(project).id;
    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.getEntityManager()
                .createNativeQuery("update build set cancelrequested = true where id = ?1")
                .setParameter(1, cancelled)
                .executeUpdate());
    double cancelledBefore =
        count(
            "cisys.builds.completed",
            "location",
            "remote",
            "outcome",
            "cancelled",
            "trigger",
            "poll");
    assertEquals(
        BuilderControlPlane.WriteResult.OK,
        complete(cancelled, builder, "session-a", Build.Status.PASSED));
    assertEquals(
        1.0,
        count(
                "cisys.builds.completed",
                "location",
                "remote",
                "outcome",
                "cancelled",
                "trigger",
                "poll")
            - cancelledBefore);
  }

  @Test
  void takeoverAndMissingAckRecordRestartsOnce() {
    Long builder = newBuilder(Builder.Status.ONLINE, 2);
    Long project = newProject(false);
    queued(project, Build.Trigger.MANUAL, Instant.now(), false);
    claim(builder, "session-a", 2, List.of());
    Long acked = readRunning(project).id;
    assertEquals(BuilderControlPlane.WriteResult.OK, started(acked, builder, "session-a"));
    ageHeartbeat(builder, "session-a", 60);

    double failedBefore =
        count(
            "cisys.builds.completed",
            "location",
            "remote",
            "outcome",
            "failed",
            "trigger",
            "manual");
    double restartedBefore = count("cisys.builds.terminations", "reason", "builder_restarted");
    double takeoverBefore = count("cisys.builders.events", "event", "takeover");
    claim(builder, "session-b", 2, List.of());
    assertEquals(
        1.0,
        count(
                "cisys.builds.completed",
                "location",
                "remote",
                "outcome",
                "failed",
                "trigger",
                "manual")
            - failedBefore);
    assertEquals(
        1.0, count("cisys.builds.terminations", "reason", "builder_restarted") - restartedBefore);
    assertEquals(1.0, count("cisys.builders.events", "event", "takeover") - takeoverBefore);
    assertEquals(
        Set.of("reason"), tagKeys("cisys.builds.terminations", "reason", "builder_restarted"));

    queued(project, Build.Trigger.MANUAL, Instant.now(), false);
    claim(builder, "session-b", 2, List.of());
    Long missing = readRunning(project).id;
    assertEquals(BuilderControlPlane.WriteResult.OK, started(missing, builder, "session-b"));
    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.getEntityManager()
                .createNativeQuery(
                    "update build set leaseexpiresat = now() - interval '1 second' where id = ?1")
                .setParameter(1, missing)
                .executeUpdate());

    claim(builder, "session-b", 2, List.of());
    assertEquals(
        2.0,
        count(
                "cisys.builds.completed",
                "location",
                "remote",
                "outcome",
                "failed",
                "trigger",
                "manual")
            - failedBefore);
    assertEquals(
        2.0, count("cisys.builds.terminations", "reason", "builder_restarted") - restartedBefore);

    claim(builder, "session-b", 2, List.of());
    assertEquals(
        2.0,
        count(
                "cisys.builds.completed",
                "location",
                "remote",
                "outcome",
                "failed",
                "trigger",
                "manual")
            - failedBefore);
    assertEquals(
        2.0, count("cisys.builds.terminations", "reason", "builder_restarted") - restartedBefore);
  }

  @Test
  void revocationRecordsTerminalsAndCompensatedClaimOnce() throws Exception {
    Long builder = newBuilder(Builder.Status.ONLINE, 2);
    Long project = newProject(false);
    queued(project, Build.Trigger.MANUAL, Instant.now(), false);
    queued(project, Build.Trigger.POLL, Instant.now(), false);
    claim(builder, "session-a", 2, List.of());
    Long cancelled = read(project, Build.Trigger.POLL).id;

    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.getEntityManager()
                .createNativeQuery("update build set cancelrequested = true where id = ?1")
                .setParameter(1, cancelled)
                .executeUpdate());
    double failedBefore =
        count(
            "cisys.builds.completed",
            "location",
            "remote",
            "outcome",
            "failed",
            "trigger",
            "manual");
    double cancelledBefore =
        count(
            "cisys.builds.completed",
            "location",
            "remote",
            "outcome",
            "cancelled",
            "trigger",
            "poll");
    double revokedBefore = count("cisys.builds.terminations", "reason", "builder_revoked");

    assertTrue(enrollments.revoke(builder));
    assertEquals(
        1.0,
        count(
                "cisys.builds.completed",
                "location",
                "remote",
                "outcome",
                "failed",
                "trigger",
                "manual")
            - failedBefore);
    assertEquals(
        1.0,
        count(
                "cisys.builds.completed",
                "location",
                "remote",
                "outcome",
                "cancelled",
                "trigger",
                "poll")
            - cancelledBefore);
    assertEquals(
        2.0, count("cisys.builds.terminations", "reason", "builder_revoked") - revokedBefore);
    assertFalse(enrollments.revoke(builder));
    assertEquals(
        2.0, count("cisys.builds.terminations", "reason", "builder_revoked") - revokedBefore);

    Long racer = newBuilder(Builder.Status.ONLINE, 1);
    Long queued = queued(project, Build.Trigger.MANUAL, Instant.now(), false);
    double racerFailedBefore =
        count(
            "cisys.builds.completed",
            "location",
            "remote",
            "outcome",
            "failed",
            "trigger",
            "manual");
    double racerRevokedBefore = count("cisys.builds.terminations", "reason", "builder_revoked");
    CyclicBarrier afterClaim = new CyclicBarrier(2);
    CountDownLatch revokeCommitted = new CountDownLatch(1);
    control.afterClaimHook =
        () -> {
          try {
            afterClaim.await(10, TimeUnit.SECONDS);
            revokeCommitted.await(10, TimeUnit.SECONDS);
          } catch (Exception e) {
            throw new IllegalStateException(e);
          }
        };
    try (var pool = Executors.newFixedThreadPool(2)) {
      Future<BuilderControlPlane.ClaimResult> claimed =
          pool.submit(() ->
              QuarkusTransaction.requiringNew()
                  .call(() -> control.claim(racer, "session-a", 1, List.of(), true)));
      afterClaim.await(10, TimeUnit.SECONDS);
      QuarkusTransaction.requiringNew().run(() -> enrollments.revoke(racer));
      revokeCommitted.countDown();
      BuilderControlPlane.ClaimResult result = claimed.get(30, TimeUnit.SECONDS);
      assertTrue(result.jobs().isEmpty(), "the revoked builder must not receive the claimed build");
    } finally {
      control.afterClaimHook = null;
    }
    assertEquals(Build.Status.FAILED, read(queued).status);
    assertEquals(
        1.0,
        count(
                "cisys.builds.completed",
                "location",
                "remote",
                "outcome",
                "failed",
                "trigger",
                "manual")
            - racerFailedBefore);
    assertEquals(
        1.0, count("cisys.builds.terminations", "reason", "builder_revoked") - racerRevokedBefore);
  }

  @Test
  void ineligibleQueuedBuildsRecordTerminationOnce() {
    lifecycle.setEnabled(false);
    Long publicProject = newProject(false);
    Long remote = queued(publicProject, Build.Trigger.MANUAL, Instant.now(), false);
    Long local = queued(publicProject, Build.Trigger.MANUAL, Instant.now(), true);

    double failedBefore =
        count(
            "cisys.builds.completed",
            "location",
            "remote",
            "outcome",
            "failed",
            "trigger",
            "manual");
    double disabledBefore = count("cisys.builds.terminations", "reason", "ineligible_disabled");
    lifecycle.reap();
    assertEquals(
        1.0,
        count(
                "cisys.builds.completed",
                "location",
                "remote",
                "outcome",
                "failed",
                "trigger",
                "manual")
            - failedBefore);
    assertEquals(
        1.0, count("cisys.builds.terminations", "reason", "ineligible_disabled") - disabledBefore);
    assertEquals(Build.Status.FAILED, read(remote).status);
    assertEquals(Build.Status.QUEUED, read(local).status);
    lifecycle.reap();
    assertEquals(
        1.0, count("cisys.builds.terminations", "reason", "ineligible_disabled") - disabledBefore);

    lifecycle.setEnabled(true);
    remoteEligibility.setAllowPrivateProjects(false);
    Long privateProject = newProject(true);
    Long privateBuild = queued(privateProject, Build.Trigger.POLL, Instant.now(), false);
    double privateFailedBefore =
        count(
            "cisys.builds.completed", "location", "remote", "outcome", "failed", "trigger", "poll");
    double privateBefore = count("cisys.builds.terminations", "reason", "ineligible_private");
    lifecycle.reap();
    assertEquals(
        1.0,
        count(
                "cisys.builds.completed",
                "location",
                "remote",
                "outcome",
                "failed",
                "trigger",
                "poll")
            - privateFailedBefore);
    assertEquals(
        1.0, count("cisys.builds.terminations", "reason", "ineligible_private") - privateBefore);
    assertEquals(Build.Status.FAILED, read(privateBuild).status);
    lifecycle.reap();
    assertEquals(
        1.0, count("cisys.builds.terminations", "reason", "ineligible_private") - privateBefore);
  }

  @Test
  void leaseAndDeadlineExpiryRecordTheirReasonsOnce() {
    Long builder = newBuilder(Builder.Status.ONLINE, 2);
    Long project = newProject(false);
    queued(project, Build.Trigger.MANUAL, Instant.now(), false);
    Build leased =
        ownership.claimRemote(builder, "session-a", Duration.ofMinutes(1), Duration.ofMinutes(10));
    queued(project, Build.Trigger.POLL, Instant.now(), false);
    Build deadlined =
        ownership.claimRemote(builder, "session-a", Duration.ofMinutes(10), Duration.ofMinutes(1));
    expired(leased.id, "leaseexpiresat");
    expired(deadlined.id, "deadlineat");

    double leaseBefore = count("cisys.builds.terminations", "reason", "lease_expired");
    double deadlineBefore = count("cisys.builds.terminations", "reason", "deadline_exceeded");
    assertEquals(2, ownership.reap(Duration.ZERO, Duration.ofSeconds(30)));
    assertEquals(1.0, count("cisys.builds.terminations", "reason", "lease_expired") - leaseBefore);
    assertEquals(
        1.0, count("cisys.builds.terminations", "reason", "deadline_exceeded") - deadlineBefore);
    assertEquals(0, ownership.reap(Duration.ZERO, Duration.ofSeconds(30)));
    assertEquals(1.0, count("cisys.builds.terminations", "reason", "lease_expired") - leaseBefore);
    assertEquals(
        1.0, count("cisys.builds.terminations", "reason", "deadline_exceeded") - deadlineBefore);
  }

  @Test
  void builderLifecycleMetricsRollBackWithTheTransaction() {
    Long builder = newBuilder(Builder.Status.ONLINE, 1);
    Long project = newProject(false);
    double drainedBefore = count("cisys.builders.events", "event", "drained");
    double onlineToDrainingBefore = transition("online", "draining");
    assertThrows(
        IllegalStateException.class,
        () ->
            QuarkusTransaction.requiringNew()
                .run(() -> {
                  enrollments.drainInTransaction(builder);
                  throw new IllegalStateException("rollback drain");
                }));
    assertEquals(0.0, count("cisys.builders.events", "event", "drained") - drainedBefore);
    assertEquals(0.0, transition("online", "draining") - onlineToDrainingBefore);
    assertEquals(Builder.Status.ONLINE, readBuilder(builder).status);

    queued(project, Build.Trigger.MANUAL, Instant.now(), false);
    claim(builder, "session-a", 1, List.of());
    double revokedBefore = count("cisys.builders.events", "event", "revoked");
    double onlineToRevokedBefore = transition("online", "revoked");
    double completedBefore =
        count(
            "cisys.builds.completed",
            "location",
            "remote",
            "outcome",
            "failed",
            "trigger",
            "manual");
    double terminationsBefore = count("cisys.builds.terminations", "reason", "builder_revoked");
    assertThrows(
        IllegalStateException.class,
        () ->
            QuarkusTransaction.requiringNew()
                .run(() -> {
                  enrollments.revokeInTransaction(builder);
                  throw new IllegalStateException("rollback revoke");
                }));
    assertEquals(0.0, count("cisys.builders.events", "event", "revoked") - revokedBefore);
    assertEquals(0.0, transition("online", "revoked") - onlineToRevokedBefore);
    assertEquals(
        0.0,
        count(
                "cisys.builds.completed",
                "location",
                "remote",
                "outcome",
                "failed",
                "trigger",
                "manual")
            - completedBefore);
    assertEquals(
        0.0, count("cisys.builds.terminations", "reason", "builder_revoked") - terminationsBefore);
    assertEquals(Builder.Status.ONLINE, readBuilder(builder).status);
    assertEquals(
        Build.Status.RUNNING,
        read(project, Build.Trigger.MANUAL).status,
        "the rolled-back revoke must leave the build running");
  }

  @Test
  void allRemoteBuilderMetricsUseOnlyBoundedLabels() {
    for (Meter meter : registry.get("cisys.builders.events").meters()) {
      assertEquals(Set.of("event"), tagKeys(meter));
      assertTrue(BUILDER_EVENTS.contains(meter.getId().getTag("event")));
    }
    for (Meter meter : registry.get("cisys.builders.status.transitions").meters()) {
      assertEquals(Set.of("from", "to"), tagKeys(meter));
      assertTrue(BUILDER_STATUSES.contains(meter.getId().getTag("from")));
      assertTrue(BUILDER_STATUSES.contains(meter.getId().getTag("to")));
    }
    for (Meter meter : registry.get("cisys.builds.terminations").meters()) {
      assertEquals(Set.of("reason"), tagKeys(meter));
      assertTrue(TERMINATION_REASONS.contains(meter.getId().getTag("reason")));
    }
    for (Meter meter : registry.get("cisys.builders.heartbeats").meters()) {
      assertTrue(tagKeys(meter).isEmpty());
    }
  }

  // --- helpers -------------------------------------------------------------------------------

  private BuilderEnrollmentService.Enrollment enrollNewBuilder(String prefix, int slots) {
    BuilderEnrollmentService.Issued issued =
        QuarkusTransaction.requiringNew()
            .call(() -> {
              Builder b = new Builder();
              b.name = prefix + UUID.randomUUID();
              b.slots = slots;
              b.status = Builder.Status.PENDING;
              b.createdAt = Instant.now();
              b.persistAndFlush();
              return enrollments.issueToken(b);
            });
    return enrollments.enroll(issued.token(), "1.0", slots);
  }

  private Long newBuilder(Builder.Status status, int slots) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Builder b = new Builder();
          b.name = "metrics-builder-" + UUID.randomUUID();
          b.slots = slots;
          b.status = status;
          b.createdAt = Instant.now();
          b.persistAndFlush();
          return b.id;
        });
  }

  private Long newProject(boolean privateRepository) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Project p = new Project();
          p.name = "metrics-project-" + UUID.randomUUID();
          p.ownerSubject = "metrics";
          p.repositoryUrl = "https://github.com/example/" + UUID.randomUUID() + ".git";
          p.privateRepository = privateRepository;
          p.persistAndFlush();
          return p.id;
        });
  }

  private Long queued(Long project, Build.Trigger trigger, Instant requestedAt, boolean local) {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Build b = new Build();
          b.projectId = project;
          b.number = Build.nextNumber(project);
          b.requestedBy = "metrics";
          b.status = Build.Status.QUEUED;
          b.location = local ? Build.Location.LOCAL : Build.Location.REMOTE;
          b.trigger = trigger;
          b.requestedAt = requestedAt;
          b.repositoryUrl = "https://github.com/example/repo.git";
          b.branch = "main";
          b.revision = "rev-" + System.nanoTime();
          b.persistAndFlush();
          return b.id;
        });
  }

  private BuilderControlPlane.ClaimResult claim(
      Long builder, String session, int slots, List<Long> running) {
    return QuarkusTransaction.requiringNew()
        .call(() -> control.claim(builder, session, slots, running, true));
  }

  private BuilderControlPlane.WriteResult started(Long id, Long builder, String session) {
    return QuarkusTransaction.requiringNew().call(() -> control.started(id, builder, session));
  }

  private BuilderControlPlane.WriteResult complete(
      Long id, Long builder, String session, Build.Status status) {
    return QuarkusTransaction.requiringNew()
        .call(() -> control.complete(id, builder, session, status, 0, null, false, null));
  }

  private void ageHeartbeat(Long builder, String session, long seconds) {
    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.getEntityManager()
                .createNativeQuery(
                    "update builder set sessionheartbeatat = now() - (?1 * interval '1 second')"
                        + " where id = ?2 and activesession = ?3")
                .setParameter(1, seconds)
                .setParameter(2, builder)
                .setParameter(3, session)
                .executeUpdate());
  }

  private void expired(Long id, String column) {
    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.getEntityManager()
                .createNativeQuery(
                    "update build set " + column + " = now() - interval '1 hour' where id = ?1")
                .setParameter(1, id)
                .executeUpdate());
  }

  private Builder readBuilder(Long id) {
    return QuarkusTransaction.requiringNew().call(() -> Builder.findById(id));
  }

  private Build read(Long id) {
    return QuarkusTransaction.requiringNew().call(() -> Build.findById(id));
  }

  private Build read(Long project, Build.Trigger trigger) {
    return QuarkusTransaction.requiringNew()
        .call(() ->
            Build.find("projectId = ?1 and trigger = ?2 order by id desc", project, trigger)
                .firstResult());
  }

  private Build readRunning(Long project) {
    return QuarkusTransaction.requiringNew()
        .call(() ->
            Build.find("projectId = ?1 and status = ?2", project, Build.Status.RUNNING)
                .firstResult());
  }

  private double count(String name, String... tags) {
    Counter counter = registry.find(name).tags(tags).counter();
    return counter == null ? 0 : counter.count();
  }

  private double transition(String from, String to) {
    return count("cisys.builders.status.transitions", "from", from, "to", to);
  }

  private double timerCount(String name, String... tags) {
    Timer timer = registry.find(name).tags(tags).timer();
    return timer == null ? 0 : timer.count();
  }

  private long timerTotal(String name, String... tags) {
    Timer timer = registry.find(name).tags(tags).timer();
    assertNotNull(timer);
    return (long) timer.totalTime(TimeUnit.NANOSECONDS);
  }

  private Set<String> tagKeys(String name, String... tags) {
    Meter meter = registry.find(name).tags(tags).meter();
    assertNotNull(meter, "missing metric " + name);
    return tagKeys(meter);
  }

  private static Set<String> tagKeys(Meter meter) {
    return meter.getId().getTags().stream().map(tag -> tag.getKey()).collect(Collectors.toSet());
  }
}
