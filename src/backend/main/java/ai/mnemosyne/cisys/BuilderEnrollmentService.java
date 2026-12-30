/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * The builder registry: issue single-use enrollment tokens, exchange them for credentials, and
 * apply the admin drain/revoke/delete actions. Every state change is a conditional update so a
 * revoked or deleted builder cannot come back through a stale request.
 */
@ApplicationScoped
public class BuilderEnrollmentService {
  /** How long an issued enrollment token stays valid. */
  static final Duration TOKEN_TTL = Duration.ofHours(24);

  @Inject SourceArchiveService sourceArchives;
  @Inject NotificationService notifications;
  @Inject BuildMetrics metrics;

  /** The raw token and the builder it belongs to; only the caller may show the token. */
  record Issued(Builder builder, String token) {}

  /** The credential returned once from {@link #enroll}. */
  record Enrollment(Long builderId, String builderName, String credential) {}

  /** Whether the caller revoked the builder, and the running builds it terminated. */
  record Revocation(boolean revoked, List<Long> terminatedBuilds) {}

  /** Creates the single-use token in the caller's transaction. */
  Issued issueToken(Builder builder) {
    String token = BuilderTokens.newToken();
    BuilderEnrollment enrollment = new BuilderEnrollment();
    enrollment.builderId = builder.id;
    enrollment.tokenHash = BuilderTokens.hash(token);
    enrollment.createdAt = Instant.now();
    enrollment.expiresAt = enrollment.createdAt.plus(TOKEN_TTL);
    enrollment.persist();
    return new Issued(builder, token);
  }

  /**
   * Exchanges an enrollment token for a credential. The token is consumed by a conditional update,
   * so two concurrent exchanges cannot both succeed. Returns {@code null} for an unknown, expired,
   * used, revoked, or draining builder.
   */
  Enrollment enroll(String token, String version, Integer slots) {
    if (token == null || token.isBlank()) {
      return null;
    }
    String hash = BuilderTokens.hash(token);
    return QuarkusTransaction.requiringNew().call(() -> enrollInTransaction(hash, version, slots));
  }

  Enrollment enrollInTransaction(String hash, String version, Integer slots) {
    EntityManager em = Build.getEntityManager();
    var ids =
        em.createNativeQuery(
                "select builderid from builderenrollment"
                    + " where tokenhash = ?1 and usedat is null and expiresat > now()")
            .setParameter(1, hash)
            .getResultList();
    if (ids.isEmpty()) {
      return null;
    }
    long builderId = ((Number) ids.get(0)).longValue();
    int changed =
        em.createNativeQuery(
                "update builderenrollment set usedat = now()"
                    + " where tokenhash = ?1 and usedat is null and expiresat > now()")
            .setParameter(1, hash)
            .executeUpdate();
    if (changed != 1) {
      return null;
    }
    Builder builder = em.find(Builder.class, builderId);
    if (builder == null
        || builder.status == Builder.Status.REVOKED
        || builder.status == Builder.Status.DRAINING) {
      return null;
    }
    String credential = BuilderTokens.newToken();
    int boundedSlots = slots == null ? builder.slots : slots;
    @SuppressWarnings("unchecked")
    List<Object> previousStatuses =
        em.createNativeQuery(
                "with old as (select status from builder where id = ?4"
                    + " and status in ('PENDING', 'OFFLINE', 'ONLINE'))"
                    + " update builder b set credentialhash = ?1, status = 'ONLINE',"
                    + " version = ?2, slots = ?3, lastseenat = now()"
                    + " from old where b.id = ?4"
                    + " and b.status in ('PENDING', 'OFFLINE', 'ONLINE')"
                    + " returning old.status")
            .setParameter(1, BuilderTokens.hash(credential))
            .setParameter(2, version)
            .setParameter(3, boundedSlots)
            .setParameter(4, builderId)
            .getResultList();
    if (previousStatuses.size() != 1) {
      return null;
    }
    if (metrics != null) {
      metrics.builderStatusTransitionAfterCommit(
          Builder.Status.valueOf(String.valueOf(previousStatuses.get(0))), Builder.Status.ONLINE);
      metrics.builderEventAfterCommit(BuildMetrics.BuilderEvent.ENROLLED);
    }
    return new Enrollment(builderId, builder.name, credential);
  }

  /** Resolves an Authorization bearer credential. Returns {@code null} when it is not valid. */
  Builder authenticated(String credential) {
    if (credential == null || credential.isBlank()) {
      return null;
    }
    return Builder.find(
            "credentialHash = ?1 and status in ('ONLINE', 'OFFLINE', 'DRAINING')",
            BuilderTokens.hash(credential))
        .firstResult();
  }

  /** Stops new claims but lets running builds finish. */
  boolean drain(long id) {
    return QuarkusTransaction.requiringNew().call(() -> drainInTransaction(id));
  }

  boolean drainInTransaction(long id) {
    @SuppressWarnings("unchecked")
    List<Object> previousStatuses =
        Build.getEntityManager()
            .createNativeQuery(
                "with old as (select status from builder where id = ?1"
                    + " and status in ('PENDING', 'ONLINE', 'OFFLINE'))"
                    + " update builder b set status = 'DRAINING'"
                    + " from old where b.id = ?1"
                    + " and b.status in ('PENDING', 'ONLINE', 'OFFLINE')"
                    + " returning old.status")
            .setParameter(1, id)
            .getResultList();
    if (previousStatuses.size() != 1) {
      return false;
    }
    if (metrics != null) {
      metrics.builderStatusTransitionAfterCommit(
          Builder.Status.valueOf(String.valueOf(previousStatuses.get(0))), Builder.Status.DRAINING);
      metrics.builderEventAfterCommit(BuildMetrics.BuilderEvent.DRAINED);
    }
    return true;
  }

  /**
   * Clears the credential and ends the builder's running builds. A build that was already
   * cancellation-requested is recorded as CANCELLED, exactly like the reaper.
   */
  boolean revoke(long id) {
    return QuarkusTransaction.requiringNew().call(() -> revokeInTransaction(id)).revoked();
  }

  Revocation revokeInTransaction(long id) {
    EntityManager em = Build.getEntityManager();
    @SuppressWarnings("unchecked")
    List<Object> previousStatuses =
        em.createNativeQuery(
                "with old as (select status from builder where id = ?1"
                    + " and status <> 'REVOKED')"
                    + " update builder b set status = 'REVOKED', credentialhash = null,"
                    + " revokedat = now(), activesession = null, sessionheartbeatat = null"
                    + " from old where b.id = ?1 and b.status <> 'REVOKED'"
                    + " returning old.status")
            .setParameter(1, id)
            .getResultList();
    if (previousStatuses.size() != 1) {
      return new Revocation(false, List.of());
    }
    if (metrics != null) {
      metrics.builderStatusTransitionAfterCommit(
          Builder.Status.valueOf(String.valueOf(previousStatuses.get(0))), Builder.Status.REVOKED);
      metrics.builderEventAfterCommit(BuildMetrics.BuilderEvent.REVOKED);
    }
    List<Long> terminated = terminateRunningBuilds(em, id);
    return new Revocation(true, terminated);
  }

  /**
   * Ends each running build owned by the builder with its own conditional update, so exactly one
   * process flips it, queues its webhook and schedules its source-archive cleanup.
   */
  @SuppressWarnings("unchecked")
  private List<Long> terminateRunningBuilds(EntityManager em, long builderId) {
    List<Number> ids =
        em.createNativeQuery(
                "select id from build where ownerid = ?1 and location = 'REMOTE'"
                    + " and status = 'RUNNING'")
            .setParameter(1, builderId)
            .getResultList();
    List<Long> terminated = new ArrayList<>();
    for (Number number : ids) {
      long buildId = number.longValue();
      @SuppressWarnings("unchecked")
      List<Object[]> changedRows =
          em.createNativeQuery(
                  "update build set"
                      + " status = case when cancelrequested then 'CANCELLED' else 'FAILED' end,"
                      + " failurereason = case when cancelrequested"
                      + " then 'Builder revoked after cancellation' else 'Builder revoked' end,"
                      + " finishedat = now()"
                      + " where id = ?1 and ownerid = ?2 and location = 'REMOTE'"
                      + " and status = 'RUNNING'"
                      + " returning id, status, location, trigger, startedat, finishedat")
              .setParameter(1, buildId)
              .setParameter(2, builderId)
              .getResultList();
      if (!changedRows.isEmpty()) {
        Object[] row = changedRows.get(0);
        terminated.add(buildId);
        WebhookService.enqueue(buildId);
        notifications.enqueueBuildFinished(buildId);
        sourceArchives.deleteAfterCommit(buildId);
        if (metrics != null) {
          BuildMetrics.completedAfterCommit(metrics, row, 1);
          metrics.terminationAfterCommit(BuildMetrics.Termination.BUILDER_REVOKED);
        }
      }
    }
    return terminated;
  }

  /** Deletes a builder only when none of its builds is still running. */
  boolean delete(long id) {
    return QuarkusTransaction.requiringNew().call(() -> deleteInTransaction(id));
  }

  boolean deleteInTransaction(long id) {
    EntityManager em = Build.getEntityManager();
    em.createNativeQuery("select pg_advisory_xact_lock(hashtext(?1)::bigint)")
        .setParameter(1, "cisys-builder-" + id)
        .getSingleResult();
    Builder builder = em.find(Builder.class, id);
    if (builder == null) {
      return false;
    }
    long running =
        ((Number)
                em.createNativeQuery(
                        "select count(*) from build"
                            + " where ownerid = ?1 and location = 'REMOTE' and status = 'RUNNING'")
                    .setParameter(1, id)
                    .getSingleResult())
            .longValue();
    if (running > 0) {
      throw new IllegalStateException("The builder still has running builds");
    }
    em.createNativeQuery("delete from builderenrollment where builderid = ?1")
        .setParameter(1, id)
        .executeUpdate();
    em.remove(builder);
    if (metrics != null) {
      metrics.builderEventAfterCommit(BuildMetrics.BuilderEvent.DELETED);
    }
    return true;
  }
}
