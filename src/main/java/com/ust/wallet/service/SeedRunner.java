package com.ust.wallet.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;

/**
 * `--spring.profiles.active=seed` (or `docker compose --profile seed run --rm seed`): runs seed/seed.sql once
 * (default 1,000 users, 2,000 wallets, 100,000 transfers, ~12 s) and exits. Refuses if the database already has users.
 */
@Component
@Profile("seed")
public class SeedRunner implements ApplicationRunner {
    private final DataSource dataSource;
    private final JdbcClient jdbc;
    private final int users;
    private final int transfers;

    public SeedRunner(DataSource dataSource, JdbcClient jdbc, @Value("${seed.users}") int users, @Value("${seed.transfers}") int transfers) {
        this.dataSource = dataSource;
        this.jdbc = jdbc;
        this.users = users;
        this.transfers = transfers;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        if (transfers < users * 2) throw new IllegalArgumentException("seed.transfers must be at least 2 x seed.users (every wallet gets one top-up first)");
        long existing = jdbc.sql("SELECT count(*) FROM users").query(Long.class).single();
        if (existing > 1) throw new IllegalStateException("database already has users; refusing to seed");
        String sql = new String(new ClassPathResource("seed/seed.sql").getInputStream().readAllBytes(), StandardCharsets.UTF_8)
                .replace(":n_users", String.valueOf(users)).replace(":n_transfers", String.valueOf(transfers));
        // One connection: the script's TEMP tables must live on the same connection.
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(true);
            SqlScripts.run(c, sql);
        }
        long u = jdbc.sql("SELECT count(*) FROM users").query(Long.class).single() - 1;
        long t = jdbc.sql("SELECT count(*) FROM transfers").query(Long.class).single();
        long e = jdbc.sql("SELECT count(*) FROM ledger_entries").query(Long.class).single();
        System.out.println("seeded: users=" + u + " (+1 admin) transfers=" + t + " entries=" + e);
    }
}
