package com.ust.wallet.config;

import com.ust.wallet.service.NightlyJob;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** Active only in the worker container (app.scheduler.enabled=true). Several workers are safe:
 *  reconciliation is guarded by the job_locks row, and the other steps are idempotent. */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "app.scheduler.enabled", havingValue = "true")
public class SchedulingConfig {

    private final NightlyJob nightly;

    public SchedulingConfig(NightlyJob nightly) {
        this.nightly = nightly;
    }

    @Scheduled(cron = "${app.scheduler.cron}", zone = "UTC")
    public void nightly() {
        nightly.run("schedule");
    }

    @Bean
    public ApplicationRunner runOnStart(AppProperties props) {
        return (ApplicationArguments args) -> {
            if (props.scheduler().runOnStart()) {
                nightly.run("startup");
            }
        };
    }
}
