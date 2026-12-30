/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Status;
import jakarta.transaction.Synchronization;
import jakarta.transaction.TransactionSynchronizationRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import org.jboss.logging.Logger;

/**
 * Records application-level build metrics with bounded labels. Database transitions call the {@code
 * *AfterCommit} methods so rolled-back transactions never affect metrics and retries record only
 * the transaction that commits.
 *
 * <p>A revived pull-request build is counted as submitted when it is returned to the queue. Remote
 * build execution duration starts at claim time, so it includes source archive transfer time.
 */
@ApplicationScoped
public class BuildMetrics implements BuildExecution.PhaseObserver {
  static final String SUBMITTED = "cisys.builds.submitted";
  static final String CLAIMED = "cisys.builds.claimed";
  static final String COMPLETED = "cisys.builds.completed";
  static final String QUEUE_DURATION = "cisys.builds.queue.duration";
  static final String EXECUTION_DURATION = "cisys.builds.execution.duration";
  static final String TERMINATIONS = "cisys.builds.terminations";
  static final String HEARTBEATS = "cisys.builders.heartbeats";
  static final String BUILDER_EVENTS = "cisys.builders.events";
  static final String BUILDER_STATUS_TRANSITIONS = "cisys.builders.status.transitions";
  static final String SOURCE_ARCHIVES_CREATED = "cisys.source_archives.created";
  static final String SOURCE_ARCHIVES_DURATION = "cisys.source_archives.duration";
  static final String SOURCE_ARCHIVES_CLEANUP = "cisys.source_archives.cleanup";
  static final String TRANSFERS = "cisys.builds.transfers";
  static final String TRANSFER_BYTES = "cisys.builds.transfer.bytes";
  static final String PHASE_DURATION = "cisys.builds.phase.duration";
  static final String SNAPSHOT_AGE = "cisys.metrics.snapshot.age";
  static final String REFRESH_FAILURES = "cisys.metrics.refresh.failures";

  private static final Logger LOG = Logger.getLogger(BuildMetrics.class);

  private static final Duration[] QUEUE_BUCKETS = {
    Duration.ofSeconds(1),
    Duration.ofSeconds(5),
    Duration.ofSeconds(10),
    Duration.ofSeconds(30),
    Duration.ofMinutes(1),
    Duration.ofMinutes(2),
    Duration.ofMinutes(5),
    Duration.ofMinutes(10),
    Duration.ofMinutes(30),
    Duration.ofHours(1)
  };

  private static final Duration[] EXECUTION_BUCKETS = {
    Duration.ofSeconds(10),
    Duration.ofSeconds(30),
    Duration.ofMinutes(1),
    Duration.ofMinutes(2),
    Duration.ofMinutes(5),
    Duration.ofMinutes(10),
    Duration.ofMinutes(30),
    Duration.ofHours(1),
    Duration.ofHours(2),
    Duration.ofHours(6)
  };

  private static final Duration[] SOURCE_ARCHIVE_BUCKETS = {
    Duration.ofMillis(100),
    Duration.ofMillis(500),
    Duration.ofSeconds(1),
    Duration.ofSeconds(5),
    Duration.ofSeconds(10),
    Duration.ofSeconds(30),
    Duration.ofMinutes(1),
    Duration.ofMinutes(2),
    Duration.ofMinutes(5),
    Duration.ofMinutes(10)
  };

  private static final Duration[] WORKSPACE_PREPARE_BUCKETS = {
    Duration.ofMillis(100),
    Duration.ofMillis(500),
    Duration.ofSeconds(1),
    Duration.ofSeconds(5),
    Duration.ofSeconds(10),
    Duration.ofSeconds(30),
    Duration.ofMinutes(1),
    Duration.ofMinutes(2),
    Duration.ofMinutes(5),
    Duration.ofMinutes(10)
  };

  private static final Duration[] CACHE_RESTORE_BUCKETS = {
    Duration.ofMillis(100),
    Duration.ofMillis(500),
    Duration.ofSeconds(1),
    Duration.ofSeconds(5),
    Duration.ofSeconds(10),
    Duration.ofSeconds(30),
    Duration.ofMinutes(1),
    Duration.ofMinutes(2)
  };

  private static final Duration[] IMAGE_BUILD_BUCKETS = {
    Duration.ofSeconds(1),
    Duration.ofSeconds(5),
    Duration.ofSeconds(10),
    Duration.ofSeconds(30),
    Duration.ofMinutes(1),
    Duration.ofMinutes(2),
    Duration.ofMinutes(5),
    Duration.ofMinutes(10),
    Duration.ofMinutes(30)
  };

  private static final Duration[] ARTIFACTS_COLLECT_BUCKETS = {
    Duration.ofMillis(100),
    Duration.ofMillis(500),
    Duration.ofSeconds(1),
    Duration.ofSeconds(5),
    Duration.ofSeconds(10),
    Duration.ofSeconds(30),
    Duration.ofMinutes(1),
    Duration.ofMinutes(2)
  };

  private static final Duration[] REPORTS_RUN_BUCKETS = {
    Duration.ofMillis(100),
    Duration.ofMillis(500),
    Duration.ofSeconds(1),
    Duration.ofSeconds(5),
    Duration.ofSeconds(10),
    Duration.ofSeconds(30),
    Duration.ofMinutes(1),
    Duration.ofMinutes(5)
  };

  private static final Duration[] CACHE_SAVE_BUCKETS = {
    Duration.ofMillis(100),
    Duration.ofMillis(500),
    Duration.ofSeconds(1),
    Duration.ofSeconds(5),
    Duration.ofSeconds(10),
    Duration.ofSeconds(30),
    Duration.ofMinutes(1),
    Duration.ofMinutes(5)
  };

  private static final Duration[] CLEANUP_BUCKETS = {
    Duration.ofMillis(10),
    Duration.ofMillis(50),
    Duration.ofMillis(100),
    Duration.ofMillis(500),
    Duration.ofSeconds(1),
    Duration.ofSeconds(5),
    Duration.ofSeconds(10),
    Duration.ofSeconds(30),
    Duration.ofMinutes(1),
    Duration.ofMinutes(2)
  };

  /** Outcome of an attempt to claim a queued build for execution. */
  public enum Claim {
    CLAIMED,
    REPLAYED
  }

  /** Builder lifecycle actions recorded after the transaction commits. */
  public enum BuilderEvent {
    ENROLLED,
    DRAINED,
    REVOKED,
    DELETED,
    RELEASED,
    TAKEOVER
  }

  /** Server-side lifecycle reasons a remote build reached a terminal status. */
  public enum Termination {
    LEASE_EXPIRED,
    DEADLINE_EXCEEDED,
    BUILDER_RESTARTED,
    BUILDER_REVOKED,
    INELIGIBLE_DISABLED,
    INELIGIBLE_PRIVATE,
    SOURCE_ARCHIVE
  }

  /** Lifecycle paths that remove source archive directories. */
  public enum SourceArchiveTrigger {
    TERMINAL,
    EXPIRED,
    STARTUP,
    PERIODIC
  }

  /** Which kind of upload a remote builder transferred. */
  public enum TransferKind {
    LOG,
    ARTIFACT
  }

  /** Outcome of a remote builder's log or artifact upload. */
  public enum TransferResult {
    ACCEPTED,
    REJECTED,
    FAILED
  }

  /** Bounded reasons a log or artifact upload was rejected. */
  public enum TransferRejection {
    TOO_LARGE,
    CHECKSUM,
    GAP,
    RATE_LIMITED,
    NOT_OWNER,
    OTHER
  }

  @Inject MeterRegistry registry;
  @Inject TransactionSynchronizationRegistry transactions;

  @PostConstruct
  void registerRefreshFailures() {
    refreshFailures();
  }

  void submittedAfterCommit(Build.Location location) {
    afterCommit(() -> submitted(location));
  }

  void claimedAfterCommit(
      Build.Location location, Build.Trigger trigger, Claim result, Duration queueDuration) {
    afterCommit(() -> claimed(location, trigger, result, queueDuration));
  }

  void completedAfterCommit(
      Build.Location location,
      Build.Trigger trigger,
      Build.Status outcome,
      Duration executionDuration) {
    afterCommit(() -> completed(location, trigger, outcome, executionDuration));
  }

  void submitted(Build.Location location) {
    Counter.builder(SUBMITTED)
        .description("Builds admitted to the queue, including revived pull-request builds")
        .tag("location", location(location))
        .register(registry)
        .increment();
  }

  void claimed(
      Build.Location location, Build.Trigger trigger, Claim result, Duration queueDuration) {
    String where = location(location);
    Counter.builder(CLAIMED)
        .description("Builds claimed for execution, including replayed remote deliveries")
        .tags("location", where, "result", result(result))
        .register(registry)
        .increment();
    if (queueDuration != null) {
      Timer.builder(QUEUE_DURATION)
          .description("Time a build waited in the queue before it was claimed")
          .tags("location", where, "trigger", trigger(trigger))
          .serviceLevelObjectives(QUEUE_BUCKETS)
          .register(registry)
          .record(positive(queueDuration));
    }
  }

  void completed(
      Build.Location location,
      Build.Trigger trigger,
      Build.Status outcome,
      Duration executionDuration) {
    String where = location(location);
    String kind = trigger(trigger);
    String result = outcome(outcome);
    Counter.builder(COMPLETED)
        .description("Builds that reached a terminal status")
        .tags("location", where, "outcome", result, "trigger", kind)
        .register(registry)
        .increment();
    if (executionDuration != null) {
      Timer.builder(EXECUTION_DURATION)
          .description("Time from build start to terminal status")
          .tags("location", where, "outcome", result, "trigger", kind)
          .serviceLevelObjectives(EXECUTION_BUCKETS)
          .register(registry)
          .record(positive(executionDuration));
    }
  }

  void heartbeatAfterCommit() {
    afterCommit(this::heartbeat);
  }

  void heartbeat() {
    Counter.builder(HEARTBEATS)
        .description("Accepted remote builder heartbeats")
        .register(registry)
        .increment();
  }

  void builderEventAfterCommit(BuilderEvent event) {
    afterCommit(() -> builderEvent(event));
  }

  void builderEvent(BuilderEvent event) {
    Counter.builder(BUILDER_EVENTS)
        .description("Committed remote builder lifecycle actions")
        .tag("event", builderEventName(event))
        .register(registry)
        .increment();
  }

  void builderStatusTransitionAfterCommit(Builder.Status from, Builder.Status to) {
    builderStatusTransitionAfterCommit(from, to, 1);
  }

  void builderStatusTransitionAfterCommit(Builder.Status from, Builder.Status to, long count) {
    afterCommit(() -> builderStatusTransition(from, to, count));
  }

  void builderStatusTransition(Builder.Status from, Builder.Status to, long count) {
    if (from == null || to == null || from == to || count <= 0) {
      return;
    }
    Counter.builder(BUILDER_STATUS_TRANSITIONS)
        .description("Committed remote builder status transitions")
        .tags("from", builderStatus(from), "to", builderStatus(to))
        .register(registry)
        .increment(count);
  }

  void terminationAfterCommit(Termination reason) {
    terminationsAfterCommit(reason, 1);
  }

  void terminationsAfterCommit(Termination reason, long count) {
    afterCommit(() -> terminations(reason, count));
  }

  void terminations(Termination reason, long count) {
    if (reason == null || count <= 0) {
      return;
    }
    Counter.builder(TERMINATIONS)
        .description("Remote builds ended by a server-side lifecycle event")
        .tag("reason", termination(reason))
        .register(registry)
        .increment(count);
  }

  void sourceArchiveCreated(boolean success, Duration duration) {
    String result = success ? "success" : "failure";
    try {
      Counter.builder(SOURCE_ARCHIVES_CREATED)
          .description("Source archive creation attempts by result")
          .tag("result", result)
          .register(registry)
          .increment();
      Timer.builder(SOURCE_ARCHIVES_DURATION)
          .description("Time to create a source archive, including creation slot acquisition")
          .tag("result", result)
          .serviceLevelObjectives(SOURCE_ARCHIVE_BUCKETS)
          .register(registry)
          .record(positive(duration));
    } catch (RuntimeException e) {
      LOG.warn("Could not record source archive creation metric; continuing without it", e);
    }
  }

  void sourceArchiveCleanup(SourceArchiveTrigger trigger, boolean success) {
    String triggerName = trigger == null ? "other" : trigger.name().toLowerCase(Locale.ROOT);
    try {
      Counter.builder(SOURCE_ARCHIVES_CLEANUP)
          .description("Source archive directory cleanup attempts by trigger and result")
          .tags("trigger", triggerName, "result", success ? "success" : "failure")
          .register(registry)
          .increment();
    } catch (RuntimeException e) {
      LOG.warn("Could not record source archive cleanup metric; continuing without it", e);
    }
  }

  void transferAccepted(TransferKind kind, long bytes) {
    try {
      Counter.builder(TRANSFERS)
          .description("Log and artifact transfers from remote builders")
          .tags(
              "kind",
              transferKind(kind),
              "result",
              transferResult(TransferResult.ACCEPTED),
              "reason",
              transferRejection(TransferRejection.OTHER))
          .register(registry)
          .increment();
      Counter.builder(TRANSFER_BYTES)
          .description("Accepted log and artifact transfer bytes from remote builders")
          .tag("kind", transferKind(kind))
          .register(registry)
          .increment(Math.max(0L, bytes));
    } catch (RuntimeException e) {
      LOG.warn("Could not record transfer metric; continuing without it", e);
    }
  }

  void transferRejected(TransferKind kind, TransferRejection reason) {
    try {
      Counter.builder(TRANSFERS)
          .description("Log and artifact transfers from remote builders")
          .tags(
              "kind",
              transferKind(kind),
              "result",
              transferResult(TransferResult.REJECTED),
              "reason",
              transferRejection(reason))
          .register(registry)
          .increment();
    } catch (RuntimeException e) {
      LOG.warn("Could not record transfer metric; continuing without it", e);
    }
  }

  void transferFailed(TransferKind kind) {
    try {
      Counter.builder(TRANSFERS)
          .description("Log and artifact transfers from remote builders")
          .tags(
              "kind",
              transferKind(kind),
              "result",
              transferResult(TransferResult.FAILED),
              "reason",
              transferRejection(TransferRejection.OTHER))
          .register(registry)
          .increment();
    } catch (RuntimeException e) {
      LOG.warn("Could not record transfer metric; continuing without it", e);
    }
  }

  @Override
  public void record(BuildExecution.Phase phase, boolean success, Duration duration) {
    try {
      Timer.builder(PHASE_DURATION)
          .description("Duration of observable backend-local build execution phases")
          .tags("phase", phaseLabel(phase), "result", success ? "success" : "failure")
          .serviceLevelObjectives(phaseBuckets(phase))
          .register(registry)
          .record(positive(duration));
    } catch (RuntimeException e) {
      LOG.warn("Could not record local build phase metric; continuing without it", e);
    }
  }

  void refreshFailed() {
    try {
      refreshFailures().increment();
    } catch (RuntimeException e) {
      LOG.warn("Could not record metric refresh failure; continuing without it", e);
    }
  }

  private Counter refreshFailures() {
    return Counter.builder(REFRESH_FAILURES)
        .description("Metric gauge refreshes that failed and kept the previous snapshot")
        .register(registry);
  }

  private void afterCommit(Runnable action) {
    try {
      int status = transactions.getTransactionStatus();
      if (status == Status.STATUS_NO_TRANSACTION) {
        runSafely(action);
        return;
      }
      transactions.registerInterposedSynchronization(
          new Synchronization() {
            @Override
            public void beforeCompletion() {}

            @Override
            public void afterCompletion(int completionStatus) {
              if (completionStatus == Status.STATUS_COMMITTED) {
                runSafely(action);
              }
            }
          });
    } catch (IllegalStateException noTransaction) {
      runSafely(action);
    }
  }

  private static void runSafely(Runnable action) {
    try {
      action.run();
    } catch (RuntimeException e) {
      LOG.warn("Could not record build metric; continuing without it", e);
    }
  }

  static Duration durationBetween(Instant start, Instant end) {
    return start == null || end == null ? null : positive(Duration.between(start, end));
  }

  static Instant toInstant(Object value) {
    if (value == null) {
      return null;
    }
    if (value instanceof Instant instant) {
      return instant;
    }
    if (value instanceof java.time.OffsetDateTime offset) {
      return offset.toInstant();
    }
    return ((java.sql.Timestamp) value).toInstant();
  }

  /**
   * Records a completion decoded from {@code returning status, location, trigger, startedat,
   * finishedat}. {@code offset} is the index of the status column; later columns follow in order.
   */
  static void completedAfterCommit(BuildMetrics metrics, Object[] row, int offset) {
    if (metrics == null) {
      return;
    }
    metrics.completedAfterCommit(
        Build.Location.valueOf(String.valueOf(row[offset + 1])),
        Build.Trigger.valueOf(String.valueOf(row[offset + 2])),
        Build.Status.valueOf(String.valueOf(row[offset])),
        durationBetween(toInstant(row[offset + 3]), toInstant(row[offset + 4])));
  }

  static String location(Build.Location location) {
    return location == null ? "other" : location.name().toLowerCase(Locale.ROOT);
  }

  static String trigger(Build.Trigger trigger) {
    if (trigger == null) {
      return "other";
    }
    return switch (trigger) {
      case MANUAL -> "manual";
      case POLL -> "poll";
      case PULL_REQUEST -> "pull_request";
      case SCHEDULE -> "other";
    };
  }

  static String outcome(Build.Status status) {
    return status == null ? "other" : status.name().toLowerCase(Locale.ROOT);
  }

  private static String result(Claim result) {
    return result == null ? "other" : result.name().toLowerCase(Locale.ROOT);
  }

  private static String builderEventName(BuilderEvent event) {
    return event == null ? "other" : event.name().toLowerCase(Locale.ROOT);
  }

  private static String builderStatus(Builder.Status status) {
    return status == null ? "other" : status.name().toLowerCase(Locale.ROOT);
  }

  private static String termination(Termination reason) {
    return reason == null ? "other" : reason.name().toLowerCase(Locale.ROOT);
  }

  private static String transferKind(TransferKind kind) {
    return kind == null ? "other" : kind.name().toLowerCase(Locale.ROOT);
  }

  private static String transferResult(TransferResult result) {
    return result == null ? "other" : result.name().toLowerCase(Locale.ROOT);
  }

  private static String transferRejection(TransferRejection reason) {
    return reason == null ? "other" : reason.name().toLowerCase(Locale.ROOT);
  }

  private static String phaseLabel(BuildExecution.Phase phase) {
    return phase == null ? "other" : phase.label();
  }

  private static Duration[] phaseBuckets(BuildExecution.Phase phase) {
    if (phase == null) {
      return CLEANUP_BUCKETS;
    }
    return switch (phase) {
      case WORKSPACE_PREPARE -> WORKSPACE_PREPARE_BUCKETS;
      case CACHE_RESTORE -> CACHE_RESTORE_BUCKETS;
      case IMAGE_BUILD, CONTAINER_RUN -> IMAGE_BUILD_BUCKETS;
      case ARTIFACTS_COLLECT -> ARTIFACTS_COLLECT_BUCKETS;
      case REPORTS_RUN -> REPORTS_RUN_BUCKETS;
      case CACHE_SAVE -> CACHE_SAVE_BUCKETS;
      case CLEANUP -> CLEANUP_BUCKETS;
    };
  }

  private static Duration positive(Duration duration) {
    return duration == null || duration.isNegative() ? Duration.ZERO : duration;
  }
}
