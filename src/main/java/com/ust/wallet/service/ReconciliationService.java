package com.ust.wallet.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Nightly reconciliation (Milestone 4). Reports problems, never fixes them.
 *
 * - ONE transaction, REPEATABLE READ: every check sees the same snapshot, so a transfer that commits while the job runs
 *   cannot make check 3 disagree with check 1.
 * - Only one run at a time: SELECT ... FOR UPDATE NOWAIT on the job_locks row. If somebody else holds it we exit
 *   immediately (empty result). The lock is released by COMMIT/ROLLBACK, so a crashed run can never leave the job stuck.
 * - Root causes vs knock-on effects: one corrupted entry typically breaks three things (its transfer, the global totals,
 *   the stored balance of its accounts). Every mismatching row is saved, but rows explained by an already-reported
 *   unbalanced transfer are marked is_root = false, so problems_found counts independent problems only.
 */
@Service
public class ReconciliationService {
    private static final Logger log = LoggerFactory.getLogger(ReconciliationService.class);
    private static final String JOB = "reconciliation";

    record CheckRow(Long entityId, long expected, long actual) {}

    private record Check(String name, String entityType, String sql) {}

    private static final List<Check> CHECKS = List.of(
            new Check("TOTALS", "GLOBAL", ReconSql.TOTALS),
            new Check("TRANSFER_BALANCE", "TRANSFER", ReconSql.TRANSFER_BALANCE),
            new Check("STORED_BALANCE", "ACCOUNT", ReconSql.STORED_BALANCE),
            new Check("OVERDRAFT", "ACCOUNT", ReconSql.OVERDRAFT),
            new Check("ORPHAN_TRANSFER", "TRANSFER", ReconSql.ORPHAN_TRANSFERS),
            new Check("ORPHAN_ENTRY", "ENTRY", ReconSql.ORPHAN_ENTRIES));

    private final JdbcClient jdbc;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate tx;

    public ReconciliationService(JdbcClient jdbc, JdbcTemplate jdbcTemplate, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.jdbcTemplate = jdbcTemplate;
        this.tx = new TransactionTemplate(txManager);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);   // scoped to this one transaction
        // REQUIRES_NEW: the manual endpoint calls us from inside the idempotency transaction. Joining that one would silently
        // ignore REPEATABLE READ (isolation can't change mid-transaction) and make setRollbackOnly poison the outer commit.
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** Returns the run summary, or empty if another run is already in progress. */
    public Optional<Map<String, Object>> run(String triggeredBy) {
        OffsetDateTime started = OffsetDateTime.now();
        try {
            return Optional.ofNullable(tx.execute(status -> {
                try {
                    jdbc.sql("SELECT job_name FROM job_locks WHERE job_name = :j FOR UPDATE NOWAIT").param("j", JOB).query(String.class).single();
                } catch (DataAccessException e) {
                    if ("55P03".equals(PgErrors.sqlState(e))) {   // lock_not_available
                        status.setRollbackOnly();
                        log.info("reconciliation already running, exiting");
                        return null;
                    }
                    throw e;
                }
                jdbc.sql("UPDATE job_locks SET last_started_at = now() WHERE job_name = :j").param("j", JOB).update();
                return doChecks(started, triggeredBy);
            }));
        } catch (RuntimeException e) {
            log.error("reconciliation failed", e);
            recordFailure(started, triggeredBy, e);
            throw e;
        }
    }

    private Map<String, Object> doChecks(OffsetDateTime started, String triggeredBy) {
        Map<String, List<CheckRow>> results = new LinkedHashMap<>();
        for (Check c : CHECKS) {
            results.put(c.name(), jdbc.sql(c.sql())
                    .query((rs, i) -> new CheckRow(rs.getObject("entity_id", Long.class), rs.getLong("expected"), rs.getLong("actual"))).list());
        }

        List<CheckRow> unbalanced = results.get("TRANSFER_BALANCE");
        Set<Long> touched = Set.of();
        if (!unbalanced.isEmpty()) {
            List<Long> ids = unbalanced.stream().map(CheckRow::entityId).toList();
            touched = Set.copyOf(jdbc.sql(ReconSql.ACCOUNTS_TOUCHED_BY).param("ids", ids).query(Long.class).list());
        }
        long explainedDelta = unbalanced.stream().mapToLong(r -> r.expected() - r.actual()).sum();

        List<Object[]> issues = new ArrayList<>();   // check, entity_type, entity_id, expected, actual, is_root
        int roots = 0;
        for (Check c : CHECKS) {
            for (CheckRow r : results.get(c.name())) {
                boolean isRoot = switch (c.name()) {
                    case "TOTALS" -> (r.expected() - r.actual()) != explainedDelta;   // root only if per-transfer gaps don't explain it
                    case "STORED_BALANCE", "OVERDRAFT" -> !touched.contains(r.entityId());
                    default -> true;
                };
                if (isRoot) roots++;
                issues.add(new Object[]{c.name(), c.entityType(), r.entityId(), r.expected(), r.actual(), isRoot});
            }
        }

        String status = issues.isEmpty() ? "OK" : "ISSUES_FOUND";
        var run = jdbc.sql("""
                INSERT INTO reconciliation_runs (started_at, finished_at, status, triggered_by, checks_run, problems_found, issues_total)
                VALUES (:s, now(), :st, :by, :c, :p, :t) RETURNING id, finished_at""")
                .param("s", started).param("st", status).param("by", triggeredBy).param("c", CHECKS.size()).param("p", roots).param("t", issues.size())
                .query((rs, i) -> new Object[]{rs.getLong("id"), rs.getObject("finished_at", OffsetDateTime.class)}).single();
        long runId = (Long) run[0];

        jdbcTemplate.batchUpdate("""
                INSERT INTO reconciliation_issues (run_id, check_name, entity_type, entity_id, expected, actual, is_root)
                VALUES (?, ?, ?, ?, ?, ?, ?)""",
                issues.stream().map(i -> new Object[]{runId, i[0], i[1], i[2], i[3], i[4], i[5]}).collect(Collectors.toList()));

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("run_id", runId);
        summary.put("status", status);
        summary.put("checks_run", CHECKS.size());
        summary.put("problems_found", roots);
        summary.put("issues_total", issues.size());
        summary.put("started_at", started.toString());
        summary.put("finished_at", run[1].toString());
        return summary;
    }

    private void recordFailure(OffsetDateTime started, String triggeredBy, Exception e) {
        try {
            String msg = String.valueOf(e.getMessage());
            jdbc.sql("""
                    INSERT INTO reconciliation_runs (started_at, finished_at, status, triggered_by, error)
                    VALUES (:s, now(), 'FAILED', :by, :err)""")
                    .param("s", started).param("by", triggeredBy).param("err", msg.substring(0, Math.min(1000, msg.length()))).update();
        } catch (RuntimeException ex) {
            log.error("could not record failed run", ex);
        }
    }

    public Optional<Map<String, Object>> getRun(long runId) {
        var run = jdbc.sql("SELECT id, started_at, finished_at, status, triggered_by, checks_run, problems_found, issues_total, error FROM reconciliation_runs WHERE id = :id")
                .param("id", runId)
                .query((rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getLong("id"));
                    m.put("started_at", rs.getObject("started_at", OffsetDateTime.class).toString());
                    m.put("finished_at", rs.getObject("finished_at", OffsetDateTime.class).toString());
                    m.put("status", rs.getString("status"));
                    m.put("triggered_by", rs.getString("triggered_by"));
                    m.put("checks_run", rs.getInt("checks_run"));
                    m.put("problems_found", rs.getInt("problems_found"));
                    m.put("issues_total", rs.getInt("issues_total"));
                    m.put("error", rs.getString("error"));
                    return m;
                }).optional();
        run.ifPresent(m -> m.put("issues", jdbc.sql("""
                SELECT check_name, entity_type, entity_id, expected, actual, is_root
                FROM reconciliation_issues WHERE run_id = :id ORDER BY id""").param("id", runId)
                .query((rs, i) -> {
                    Map<String, Object> x = new LinkedHashMap<>();
                    x.put("check_name", rs.getString("check_name"));
                    x.put("entity_type", rs.getString("entity_type"));
                    x.put("entity_id", rs.getObject("entity_id", Long.class));
                    x.put("expected", rs.getLong("expected"));
                    x.put("actual", rs.getLong("actual"));
                    x.put("is_root", rs.getBoolean("is_root"));
                    return x;
                }).list()));
        return run;
    }
}
