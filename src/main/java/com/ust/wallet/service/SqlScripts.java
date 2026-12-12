package com.ust.wallet.service;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Runs a plain SQL script (statements ended by ';', "--" comments) on ONE connection, statement by statement.
 * Used for the seed script, whose TEMP tables must live on the same connection. Deliberately tiny: it does not
 * understand dollar-quoted bodies or ';' inside string literals (the seed and test-reset scripts use neither).
 */
public final class SqlScripts {
    private SqlScripts() {}

    public static List<String> split(String script) {
        String noComments = script.replaceAll("--[^\\n]*", "");
        List<String> out = new ArrayList<>();
        for (String s : noComments.split(";")) {
            if (!s.isBlank()) out.add(s.strip());
        }
        return out;
    }

    public static void run(Connection c, String script) throws SQLException {
        try (Statement st = c.createStatement()) {
            for (String sql : split(script)) st.execute(sql);
        }
    }
}
