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
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
class BuildMetricsGaugesTest {
  private static final int MANAGEMENT_PORT = 9001;

  @Inject BuildMetricsGauges gauges;
  @Inject MeterRegistry registry;

  @BeforeEach
  void clean() {
    gauges = io.quarkus.arc.ClientProxy.unwrap(gauges);
    gauges.refreshHook = null;
    QuarkusTransaction.requiringNew()
        .run(() -> {
          Build.deleteAll();
          Builder.deleteAll();
          Project.deleteAll();
        });
    gauges.refresh();
  }

  @AfterEach
  void cleanup() {
    gauges.refreshHook = null;
    gauges.refresh();
  }

  @Test
  void fixedLabelSeriesStartAtZero() {
    for (String location : new String[] {"local", "remote"}) {
      assertEquals(0.0, gauge("cisys.builds.queued", "location", location));
      assertEquals(0.0, gauge("cisys.builds.running", "location", location));
    }
    for (String status : new String[] {"pending", "online", "offline", "draining", "revoked"}) {
      assertEquals(0.0, gauge("cisys.builders.status", "status", status));
    }
    for (String state : new String[] {"capacity", "available", "claimed"}) {
      assertEquals(0.0, gauge("cisys.builders.slots", "state", state));
    }
    assertEquals(0.0, gauge("cisys.builders.heartbeat.overdue"));
  }

  @Test
  void refreshGroupsActiveBuildsBuildersSlotsAndHeartbeatHealth() {
    Long project = project();
    long b1 = builder("online-a", "ONLINE", 4, Instant.now());
    builder("online-b", "ONLINE", 2, Instant.now().minusSeconds(120));
    long b3 = builder("draining", "DRAINING", 3, Instant.now().minusSeconds(120));
    builder("offline", "OFFLINE", 5, null);
    builder("pending", "PENDING", 7, null);
    builder("revoked", "REVOKED", 9, null);

    build(project, "QUEUED", "LOCAL", "MANUAL", null);
    build(project, "QUEUED", "REMOTE", "POLL", null);
    build(project, "RUNNING", "LOCAL", "PULL_REQUEST", null);
    build(project, "RUNNING", "REMOTE", "MANUAL", b1);
    build(project, "RUNNING", "REMOTE", "SCHEDULE", b3);

    gauges.refresh();

    assertEquals(1.0, gauge("cisys.builds.queued", "location", "local"));
    assertEquals(1.0, gauge("cisys.builds.queued", "location", "remote"));
    assertEquals(1.0, gauge("cisys.builds.running", "location", "local"));
    assertEquals(2.0, gauge("cisys.builds.running", "location", "remote"));

    assertEquals(1.0, gauge("cisys.builders.status", "status", "pending"));
    assertEquals(2.0, gauge("cisys.builders.status", "status", "online"));
    assertEquals(1.0, gauge("cisys.builders.status", "status", "offline"));
    assertEquals(1.0, gauge("cisys.builders.status", "status", "draining"));
    assertEquals(1.0, gauge("cisys.builders.status", "status", "revoked"));

    assertEquals(14.0, gauge("cisys.builders.slots", "state", "capacity"));
    assertEquals(5.0, gauge("cisys.builders.slots", "state", "available"));
    assertEquals(2.0, gauge("cisys.builders.slots", "state", "claimed"));
    assertEquals(1.0, gauge("cisys.builders.heartbeat.overdue"));
  }

  @Test
  void failedRefreshKeepsPreviousSnapshotCountsFailureAndAgesTheSnapshot() throws Exception {
    Long project = project();
    build(project, "QUEUED", "LOCAL", "MANUAL", null);
    gauges.refresh();
    assertEquals(1.0, gauge("cisys.builds.queued", "location", "local"));
    double beforeFailures = refreshFailures();
    double beforeAge = gauge("cisys.metrics.snapshot.age");

    Thread.sleep(5);
    gauges.refreshHook =
        () -> {
          throw new IllegalStateException("database unavailable");
        };
    assertDoesNotThrow(gauges::refresh);

    assertEquals(beforeFailures + 1, refreshFailures());
    assertEquals(1.0, gauge("cisys.builds.queued", "location", "local"));
    assertTrue(gauge("cisys.metrics.snapshot.age") >= beforeAge);
    Gauge age = registry.find("cisys.metrics.snapshot.age").gauge();
    assertNotNull(age);
    assertEquals("seconds", age.getId().getBaseUnit());
  }

  @Test
  void scrapeReadsTheSnapshotWithoutRefreshingFromTheDatabase() {
    AtomicInteger loads = new AtomicInteger();
    gauges.refreshHook = loads::incrementAndGet;
    gauges.refresh();
    assertEquals(1, loads.get());

    String scrape =
        given()
            .port(MANAGEMENT_PORT)
            .accept("text/plain")
            .get("/metrics")
            .then()
            .statusCode(200)
            .extract()
            .asString();

    assertEquals(1, loads.get(), "a scrape must not refresh gauges from the database");
    assertTrue(scrape.contains("cisys_builds_queued"));
    assertTrue(scrape.contains("cisys_metrics_snapshot_age_seconds"));
    assertTrue(scrape.contains("cisys_metrics_refresh_failures_total"));
  }

  private double refreshFailures() {
    var counter = registry.find("cisys.metrics.refresh.failures").counter();
    return counter == null ? 0 : counter.count();
  }

  private double gauge(String name, String... tags) {
    Gauge gauge = registry.find(name).tags(tags).gauge();
    assertNotNull(gauge, "missing gauge " + name);
    return gauge.value();
  }

  private Long project() {
    return QuarkusTransaction.requiringNew()
        .call(() -> {
          Project p = new Project();
          p.name = "metrics-" + UUID.randomUUID();
          p.ownerSubject = "metrics-owner";
          p.repositoryUrl = "https://github.com/example/" + UUID.randomUUID() + ".git";
          p.persist();
          return p.id;
        });
  }

  private long builder(String name, String status, int slots, Instant heartbeat) {
    return QuarkusTransaction.requiringNew()
        .call(() ->
            ((Number)
                    Build.getEntityManager()
                        .createNativeQuery(
                            "insert into builder"
                                + " (name, status, slots, createdat, sessionheartbeatat)"
                                + " values (?1, ?2, ?3, now(), ?4) returning id")
                        .setParameter(1, "metrics-" + name + "-" + UUID.randomUUID())
                        .setParameter(2, status)
                        .setParameter(3, slots)
                        .setParameter(4, heartbeat)
                        .getSingleResult())
                .longValue());
  }

  private void build(Long project, String status, String location, String trigger, Long ownerId) {
    QuarkusTransaction.requiringNew()
        .run(() ->
            Build.getEntityManager()
                .createNativeQuery(
                    "insert into build"
                        + " (projectid, requestedby, status, number, trigger, location,"
                        + " requestedat, startedat, ownerid)"
                        + " values (?1, 'metrics-test', ?2, ?3, ?4, ?5, now(),"
                        + " case when ?2 = 'RUNNING' then now() else null end, ?6)")
                .setParameter(1, project)
                .setParameter(2, status)
                .setParameter(3, (int) (Math.random() * 1_000_000_000))
                .setParameter(4, trigger)
                .setParameter(5, location)
                .setParameter(6, ownerId)
                .executeUpdate());
  }
}
