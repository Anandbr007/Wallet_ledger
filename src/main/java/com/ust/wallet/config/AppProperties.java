package com.ust.wallet.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Settings from application.yml / environment variables (see .env.example). */
@ConfigurationProperties(prefix = "app")
public record AppProperties(String adminToken, long withdrawalFeePaise, Llm llm, Scheduler scheduler) {

    /** The platform admin user created by migration V2 (first row in users). */
    public static final long ADMIN_USER_ID = 1;

    public record Llm(String provider, String baseUrl, String apiKey, String model) {}

    public record Scheduler(boolean enabled, String cron, boolean runOnStart) {}
}
