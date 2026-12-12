package com.ust.wallet.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** Steps: reconciliation, then explain today's risk flags, then delete idempotency keys older than 24 hours. */
@Service
public class NightlyJob {
    private static final Logger log = LoggerFactory.getLogger(NightlyJob.class);

    private final ReconciliationService reconciliation;
    private final RiskExplainService riskExplain;
    private final IdempotencyService idempotency;

    public NightlyJob(ReconciliationService reconciliation, RiskExplainService riskExplain, IdempotencyService idempotency) {
        this.reconciliation = reconciliation;
        this.riskExplain = riskExplain;
        this.idempotency = idempotency;
    }

    public void run(String triggeredBy) {
        try {
            log.info("reconciliation: {}", reconciliation.run(triggeredBy).map(Object::toString).orElse("skipped (another run in progress)"));
        } catch (RuntimeException e) {
            log.error("reconciliation step failed", e);
        }
        try {
            log.info("flags explained: {}", riskExplain.explainNewFlags());
        } catch (RuntimeException e) {
            log.error("risk explanation step failed", e);
        }
        try {
            log.info("old idempotency keys deleted: {}", idempotency.cleanupOldKeys());
        } catch (RuntimeException e) {
            log.error("cleanup step failed", e);
        }
    }
}
