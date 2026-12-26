package com.tomato.live.dispatch;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The dispatch queue: a Postgres table consumed with FOR UPDATE SKIP LOCKED.
 * Producer = the READY transition (same transaction as the status change, so a job
 * exists iff the order became READY). Consumer = {@link DispatchWorker}.
 */
@Repository
public class DispatchJobRepository {

    public record Job(long id, UUID orderId, int attempts) {
    }

    private final JdbcTemplate jdbc;

    public DispatchJobRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Enqueue; the partial unique index makes a second open job for the same order a no-op. */
    public void enqueue(UUID orderId) {
        jdbc.update("""
                INSERT INTO dispatch_jobs (order_id) VALUES (?)
                ON CONFLICT (order_id) WHERE status IN ('PENDING', 'RUNNING') DO NOTHING""", orderId);
    }

    /**
     * Claims up to {@code limit} due jobs. SKIP LOCKED lets N worker instances poll the
     * same table without blocking or double-claiming. A RUNNING job whose lease ran out
     * (worker crashed) is claimable again; offer uniqueness in the DB keeps that safe.
     */
    public List<Job> claimDue(int limit, int leaseSeconds) {
        return jdbc.query("""
                UPDATE dispatch_jobs j
                SET status = 'RUNNING', locked_until = now() + make_interval(secs => ?), attempts = attempts + 1,
                    updated_at = now()
                WHERE j.id IN (
                    SELECT id FROM dispatch_jobs
                    WHERE (status = 'PENDING' AND run_at <= now())
                       OR (status = 'RUNNING' AND locked_until < now())
                    ORDER BY run_at
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED)
                RETURNING j.id, j.order_id, j.attempts""",
                (rs, i) -> new Job(rs.getLong("id"), rs.getObject("order_id", UUID.class), rs.getInt("attempts")),
                leaseSeconds, limit);
    }

    public void reschedule(long jobId, OffsetDateTime runAt, String note) {
        jdbc.update("""
                UPDATE dispatch_jobs SET status = 'PENDING', run_at = ?, locked_until = NULL, last_error = ?,
                    updated_at = now()
                WHERE id = ? AND status = 'RUNNING'""", runAt, note, jobId);
    }

    public void rescheduleInSeconds(long jobId, double seconds, String note) {
        jdbc.update("""
                UPDATE dispatch_jobs SET status = 'PENDING', run_at = now() + make_interval(secs => ?),
                    locked_until = NULL, last_error = ?, updated_at = now()
                WHERE id = ? AND status = 'RUNNING'""", seconds, note, jobId);
    }

    /** False once the job was closed (order cancelled or assigned) after a worker claimed it. */
    public boolean isOpen(long jobId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM dispatch_jobs WHERE id = ? AND status IN ('PENDING', 'RUNNING'))",
                Boolean.class, jobId));
    }

    /** A rider came online: jobs backing off for lack of riders run on the next poll. */
    /** Prefix of last_error when a job failed with an exception (for example Redis unreachable). */
    public static final String ERROR_PREFIX = "error: ";

    /**
     * Runs backed-off jobs now: those that found no rider, and those that failed with an error.
     * A rider coming online after a Redis outage is the sign that Redis answers again.
     */
    public int wakeJobsWaitingForRiders() {
        return jdbc.update("""
                UPDATE dispatch_jobs SET run_at = now(), updated_at = now()
                WHERE status = 'PENDING' AND run_at > now()
                  AND (last_error = 'no rider available' OR last_error LIKE 'error: %')""");
    }

    public void complete(long jobId) {
        jdbc.update("UPDATE dispatch_jobs SET status = 'DONE', locked_until = NULL, updated_at = now() "
                + "WHERE id = ? AND status IN ('PENDING', 'RUNNING')", jobId);
    }

    /** Closes the open job for an order (assigned or cancelled). */
    public void closeForOrder(UUID orderId, String status) {
        jdbc.update("""
                UPDATE dispatch_jobs SET status = ?, locked_until = NULL, updated_at = now()
                WHERE order_id = ? AND status IN ('PENDING', 'RUNNING')""", status, orderId);
    }

    /** Wake the order's job now (offer rejected or rider at capacity). */
    public void wakeNow(UUID orderId) {
        jdbc.update("""
                UPDATE dispatch_jobs SET run_at = now(), updated_at = now()
                WHERE order_id = ? AND status = 'PENDING'""", orderId);
    }
}
