package com.ust.wallet.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Fraud rules (Milestone 5, Part A). They run INSIDE the transfer transaction, after the account rows are locked and
 * before anything is written. Thresholds come from the risk_rules table. The rules decide; no LLM is involved here.
 *
 * Rules only look at money leaving a wallet (PEER, WITHDRAWAL). The sender's row is locked FOR UPDATE, so the
 * count-based rules cannot be raced by two concurrent transfers from the same wallet.
 *
 * Index that keeps each rule fast (measurements in the README):
 *   VELOCITY, AMOUNT_SPIKE  transfers_from_time_idx  (from_account_id, created_at DESC, id DESC)
 *   NEW_RECIPIENT_LARGE     transfers_pair_idx       (from_account_id, to_account_id) WHERE status = 'COMPLETED'
 */
@Service
public class FraudService {

    public record Hit(String ruleCode, String action, Map<String, Object> detail) {}

    private record Rule(String code, String action, JsonNode params) {}

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;

    public FraudService(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public List<Hit> evaluate(String type, long fromId, long toId, long amount, long balance) {
        List<Rule> rules = jdbc.sql("SELECT code, action, params::text AS params FROM risk_rules WHERE enabled ORDER BY id")
                .query((rs, i) -> new Rule(rs.getString("code"), rs.getString("action"), parse(rs.getString("params"))))
                .list();
        List<Hit> hits = new ArrayList<>();
        for (Rule r : rules) {
            Map<String, Object> detail = switch (r.code()) {
                case "VELOCITY" -> velocity(r.params(), fromId);
                case "AMOUNT_SPIKE" -> amountSpike(r.params(), fromId, amount);
                case "NEW_RECIPIENT_LARGE" -> newRecipientLarge(r.params(), type, fromId, toId, amount);
                default -> null;
            };
            if (detail != null) hits.add(new Hit(r.code(), r.action(), detail));
        }
        return hits;
    }

    public void record(long transferId, List<Hit> hits) {
        for (Hit h : hits) {
            jdbc.sql("INSERT INTO risk_flags (transfer_id, rule_code, action, detail) VALUES (:t, :r, :a, CAST(:d AS jsonb))")
                    .param("t", transferId).param("r", h.ruleCode()).param("a", h.action()).param("d", json(h.detail()))
                    .update();
        }
    }

    private Map<String, Object> velocity(JsonNode p, long fromId) {
        long n = jdbc.sql("""
                SELECT count(*) FROM transfers
                WHERE from_account_id = :f AND type IN ('PEER', 'WITHDRAWAL')
                  AND created_at >= now() - make_interval(mins => :mins)""")
                .param("f", fromId).param("mins", p.get("window_minutes").asInt())
                .query(Long.class).single();
        if (n >= p.get("max_count").asLong()) {   // this transfer would be number n + 1
            return map("recent_count", n, "max_count", p.get("max_count").asLong(), "window_minutes", p.get("window_minutes").asInt());
        }
        return null;
    }

    /** Amount over multiplier x the wallet's average COMPLETED outgoing transfer in the last window_days. No history, no spike. */
    private Map<String, Object> amountSpike(JsonNode p, long fromId, long amount) {
        java.math.BigDecimal avg = jdbc.sql("""
                SELECT avg(amount) FROM transfers
                WHERE from_account_id = :f AND type IN ('PEER', 'WITHDRAWAL') AND status = 'COMPLETED'
                  AND created_at >= now() - make_interval(days => :d)""")
                .param("f", fromId).param("d", p.get("window_days").asInt())
                .query(java.math.BigDecimal.class).optional().orElse(null);
        if (avg == null) return null;
        java.math.BigDecimal limit = avg.multiply(java.math.BigDecimal.valueOf(p.get("multiplier").asLong()));
        if (java.math.BigDecimal.valueOf(amount).compareTo(limit) > 0) {
            return map("amount", amount, "average_30d", avg.setScale(0, java.math.RoundingMode.HALF_UP).longValue(), "multiplier", p.get("multiplier").asLong());
        }
        return null;
    }

    private Map<String, Object> newRecipientLarge(JsonNode p, String type, long fromId, long toId, long amount) {
        if (!"PEER".equals(type) || amount <= p.get("min_paise").asLong()) return null;   // "above" the limit
        boolean seen = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM transfers
                               WHERE from_account_id = :f AND to_account_id = :t AND status = 'COMPLETED' AND type = 'PEER')""")
                .param("f", fromId).param("t", toId).query(Boolean.class).single();
        return seen ? null : map("amount", amount, "min_paise", p.get("min_paise").asLong(), "first_transfer_to_recipient", true);
    }

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    private JsonNode parse(String s) {
        try {
            return mapper.readTree(s);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("bad risk_rules.params: " + s, e);
        }
    }

    private String json(Object o) {
        try {
            return mapper.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
