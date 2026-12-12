package com.ust.wallet.service;

import org.postgresql.util.PSQLException;

import java.sql.SQLException;

/** Reads PostgreSQL error details (SQLSTATE, constraint name) out of Spring's wrapped exceptions. */
public final class PgErrors {
    private PgErrors() {}

    public static String sqlState(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof SQLException s && s.getSQLState() != null) return s.getSQLState();
        }
        return null;
    }

    public static String constraint(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof PSQLException p && p.getServerErrorMessage() != null) return p.getServerErrorMessage().getConstraint();
        }
        return null;
    }

    /** 40001 serialization_failure, 40P01 deadlock_detected: safe to retry the whole transaction. */
    public static boolean isRetryable(Throwable t) {
        String s = sqlState(t);
        return "40001".equals(s) || "40P01".equals(s);
    }
}
