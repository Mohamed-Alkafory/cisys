/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.ToLongFunction;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Database-backed gauges for active build, remote builder, slot, and heartbeat state. A scheduled
 * refresh updates in-memory values; Prometheus scrapes only read those values.
 *
 * <p>The gauges describe cluster state and are therefore identical on every server instance.
 * Aggregate them across instances without summing. Event counters and timers are per-process.
 */
@ApplicationScoped
public class BuildMetricsGauges {
  private static final Logger LOG = Logger.getLogger(BuildMetricsGauges.class);

  @Inject MeterRegistry registry;
  @Inject BuildMetrics metrics;

  @ConfigProperty(name = "cisys.builders.online-window-seconds", defaultValue = "45")
  long onlineWindowSeconds = 45;

  /** Test seam invoked at the start of a refresh. */
  volatile Runnable refreshHook;

  private final AtomicReference<Snapshot> snapshot =
      new AtomicReference<>(Snapshot.empty(System.nanoTime()));

  private record Snapshot(
      long queuedLocal,
      long queuedRemote,
      long runningLocal,
      long runningRemote,
      long pending,
      long online,
      long offline,
      long draining,
      long revoked,
      long capacity,
      long available,
      long claimed,
      long overdue,
      long refreshedAtNanos) {
    static Snapshot empty(long refreshedAtNanos) {
      return new Snapshot(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, refreshedAtNanos);
    }

    Snapshot withRefreshTime(long nanos) {
      return new Snapshot(
          queuedLocal,
          queuedRemote,
          runningLocal,
          runningRemote,
          pending,
          online,
          offline,
          draining,
          revoked,
          capacity,
          available,
          claimed,
          overdue,
          nanos);
    }
  }

  @PostConstruct
  void register() {
    gauge(
        "cisys.builds.queued",
        "Current queued builds by execution location",
        Snapshot::queuedLocal,
        "location",
        "local");
    gauge(
        "cisys.builds.queued",
        "Current queued builds by execution location",
        Snapshot::queuedRemote,
        "location",
        "remote");
    gauge(
        "cisys.builds.running",
        "Current running builds by execution location",
        Snapshot::runningLocal,
        "location",
        "local");
    gauge(
        "cisys.builds.running",
        "Current running builds by execution location",
        Snapshot::runningRemote,
        "location",
        "remote");

    builderStatus("pending", Snapshot::pending);
    builderStatus("online", Snapshot::online);
    builderStatus("offline", Snapshot::offline);
    builderStatus("draining", Snapshot::draining);
    builderStatus("revoked", Snapshot::revoked);

    slots("capacity", Snapshot::capacity);
    slots("available", Snapshot::available);
    slots("claimed", Snapshot::claimed);

    Gauge.builder("cisys.builders.heartbeat.overdue", snapshot, ref -> ref.get().overdue())
        .description("Online remote builders whose session heartbeat is overdue")
        .register(registry);

    Gauge.builder(
            "cisys.metrics.snapshot.age", snapshot, ref -> snapshotAge(ref.get()) / 1_000_000_000.0)
        .description("Seconds since the last successful metric gauge refresh")
        .baseUnit("seconds")
        .register(registry);
  }

  void startup(@Observes StartupEvent event) {
    refresh();
  }

  @Scheduled(
      every = "{cisys.metrics.refresh-every:15s}",
      concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void refresh() {
    try {
      Runnable hook = refreshHook;
      if (hook != null) {
        hook.run();
      }
      Snapshot updated = QuarkusTransaction.requiringNew().call(this::load);
      snapshot.set(updated.withRefreshTime(System.nanoTime()));
    } catch (RuntimeException e) {
      metrics.refreshFailed();
      LOG.warn("Could not refresh application metric gauges; keeping the previous snapshot", e);
    }
  }

  @SuppressWarnings("unchecked")
  private Snapshot load() {
    var em = Build.getEntityManager();
    long qLocal = 0, qRemote = 0, rLocal = 0, rRemote = 0;
    List<Object[]> active =
        em.createNativeQuery(
                "select location, status, count(*) from build"
                    + " where status in ('QUEUED', 'RUNNING') group by location, status")
            .getResultList();
    for (Object[] row : active) {
      long count = ((Number) row[2]).longValue();
      boolean local = "LOCAL".equals(String.valueOf(row[0]));
      boolean queued = "QUEUED".equals(String.valueOf(row[1]));
      if (local && queued) {
        qLocal += count;
      } else if (local) {
        rLocal += count;
      } else if (queued) {
        qRemote += count;
      } else {
        rRemote += count;
      }
    }

    long pending = 0, online = 0, offline = 0, draining = 0, revoked = 0;
    List<Object[]> builders =
        em.createNativeQuery("select status, count(*) from builder group by status")
            .getResultList();
    for (Object[] row : builders) {
      long count = ((Number) row[1]).longValue();
      switch (String.valueOf(row[0])) {
        case "PENDING" -> pending = count;
        case "ONLINE" -> online = count;
        case "OFFLINE" -> offline = count;
        case "DRAINING" -> draining = count;
        case "REVOKED" -> revoked = count;
        default -> {
          // Unknown statuses are not expected and are ignored rather than creating a new label.
        }
      }
    }

    Object[] slots =
        (Object[])
            em.createNativeQuery(
                    "select"
                        + " coalesce(sum(case when b.status in ('ONLINE', 'OFFLINE', 'DRAINING')"
                        + " then b.slots else 0 end), 0),"
                        + " coalesce(sum(case when b.status = 'ONLINE'"
                        + " then greatest(b.slots - coalesce(r.running, 0), 0) else 0 end), 0),"
                        + " count(*) filter (where b.status = 'ONLINE'"
                        + " and (b.sessionheartbeatat is null or b.sessionheartbeatat <"
                        + " now() - make_interval(secs => ?1)))"
                        + " from builder b left join"
                        + " (select ownerid, count(*) running from build"
                        + " where location = 'REMOTE' and status = 'RUNNING'"
                        + " group by ownerid) r on r.ownerid = b.id")
                .setParameter(1, onlineWindowSeconds)
                .getSingleResult();
    long capacity = ((Number) slots[0]).longValue();
    long available = ((Number) slots[1]).longValue();
    long overdue = ((Number) slots[2]).longValue();

    return new Snapshot(
        qLocal, qRemote, rLocal, rRemote, pending, online, offline, draining, revoked, capacity,
        available, rRemote, overdue, 0L);
  }

  private static long snapshotAge(Snapshot current) {
    return Math.max(0L, System.nanoTime() - current.refreshedAtNanos());
  }

  private void builderStatus(String status, ToLongFunction<Snapshot> value) {
    Gauge.builder("cisys.builders.status", snapshot, ref -> value.applyAsLong(ref.get()))
        .description("Current remote builders by status")
        .tag("status", status)
        .register(registry);
  }

  private void slots(String state, ToLongFunction<Snapshot> value) {
    Gauge.builder("cisys.builders.slots", snapshot, ref -> value.applyAsLong(ref.get()))
        .description("Remote builder slots by state")
        .tag("state", state)
        .register(registry);
  }

  private void gauge(
      String name,
      String description,
      ToLongFunction<Snapshot> value,
      String tagKey,
      String tagValue) {
    Gauge.builder(name, snapshot, ref -> value.applyAsLong(ref.get()))
        .description(description)
        .tag(tagKey, tagValue)
        .register(registry);
  }
}
