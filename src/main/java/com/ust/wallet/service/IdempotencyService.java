package com.ust.wallet.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.ust.wallet.web.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

/**
 * Idempotency keys (Milestone 3).
 *
 * The key row is inserted INSIDE the same transaction as the money movement:
 *  - Two identical requests racing: the second INSERT blocks on the unique index until the first transaction
 *    ends. If the first committed, ON CONFLICT DO NOTHING returns no row and we replay the saved response.
 *    If it rolled back (deadlock retry), the second proceeds. The database, not application code, picks the winner.
 *  - Key and transfer commit atomically, so there is never a key without its transfer, or the reverse.
 *    IN_PROGRESS is therefore never visible to other sessions; we still answer 409 if we ever see it.
 *  - Business errors (e.g. INSUFFICIENT_FUNDS) are saved too, so a replay returns the same error. The handler runs
 *    behind a SAVEPOINT, so its partial writes are undone while the key row survives.
 */
@Service
public class IdempotencyService {
    private static final Logger log = LoggerFactory.getLogger(IdempotencyService.class);
    private static final int MAX_ATTEMPTS = 4;

    @FunctionalInterface
    public interface Handler {
        Result handle();
    }

    private record Outcome(int status, String body, boolean replayed) {}

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final ObjectMapper canonical;
    private final TransactionTemplate tx;

    public IdempotencyService(JdbcClient jdbc, ObjectMapper mapper, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        // Same body -> same bytes: convert to a Map, then write with keys sorted (also in nested maps).
        this.canonical = mapper.copy().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
        this.tx = new TransactionTemplate(txManager);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);   // explicit, see LedgerService
    }

    /** Runs {@code handler} at most once per (user, key). Returns the first response, or replays it. */
    public ResponseEntity<String> run(long userId, String keyHeader, String method, String path, Object body, String requestId, Handler handler) {
        UUID key = parseKey(keyHeader);
        String hash = requestHash(method, path, body);
        DataAccessException last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                Outcome o = tx.execute(status -> attemptOnce(userId, key, hash, requestId, handler));   // BEGIN ... COMMIT
                var response = ResponseEntity.status(o.status()).contentType(MediaType.APPLICATION_JSON);
                if (o.replayed()) response.header("Idempotent-Replayed", "true");
                return response.body(o.body());
            } catch (DataAccessException e) {
                if (!PgErrors.isRetryable(e)) throw e;
                last = e;
                log.warn("retrying after {} (attempt {})", PgErrors.sqlState(e), attempt);
            }
        }
        throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE.value(), "TRY_AGAIN", "too much contention, please retry: " + last.getMessage());
    }

    private Outcome attemptOnce(long userId, UUID key, String hash, String requestId, Handler handler) {
        Long keyId;
        try {
            keyId = jdbc.sql("""
                    INSERT INTO idempotency_keys (user_id, key, request_hash, status)
                    VALUES (:u, :k, :h, 'IN_PROGRESS')
                    ON CONFLICT (user_id, key) DO NOTHING
                    RETURNING id""")
                    .param("u", userId).param("k", key).param("h", hash)
                    .query(Long.class).optional().orElse(null);
        } catch (DataIntegrityViolationException e) {
            if ("23503".equals(PgErrors.sqlState(e))) throw ApiException.unauthenticated("unknown user");   // FK: no such user
            throw e;
        }

        if (keyId == null) {   // seen this key before: never run the handler again
            var old = jdbc.sql("""
                    SELECT request_hash, status, response_code, response_body::text AS body
                    FROM idempotency_keys WHERE user_id = :u AND key = :k""")
                    .param("u", userId).param("k", key)
                    .query((rs, i) -> new Object[]{rs.getString("request_hash"), rs.getString("status"), rs.getInt("response_code"), rs.getString("body")})
                    .single();
            if (!hash.equals(old[0])) {
                throw new ApiException(422, "IDEMPOTENCY_KEY_REUSED", "this Idempotency-Key was already used with a different request body");
            }
            if (!"COMPLETED".equals(old[1])) {
                throw new ApiException(409, "REQUEST_IN_PROGRESS", "a request with this Idempotency-Key is still being processed");
            }
            return new Outcome((Integer) old[2], (String) old[3], true);
        }

        Result result;
        jdbc.sql("SAVEPOINT handler").update();
        try {
            result = handler.handle();
            jdbc.sql("RELEASE SAVEPOINT handler").update();
        } catch (ApiException e) {
            jdbc.sql("ROLLBACK TO SAVEPOINT handler").update();   // undo the handler's writes, keep the key row
            result = new Result(e.status(), e.body(requestId));
        }

        String saved = jdbc.sql("""
                UPDATE idempotency_keys
                SET status = 'COMPLETED', response_code = :c, response_body = CAST(:b AS jsonb)
                WHERE id = :id
                RETURNING response_body::text""")
                .param("c", result.status()).param("b", toJson(result.body())).param("id", keyId)
                .query(String.class).single();
        // We return the text exactly as stored, so the first response and every replay are byte-identical.
        return new Outcome(result.status(), saved, false);   // leaving tx.execute commits key + transfer together
    }

    /** Optional nightly housekeeping: drop keys older than 24 hours. */
    public int cleanupOldKeys() {
        return jdbc.sql("DELETE FROM idempotency_keys WHERE created_at < now() - interval '24 hours'").update();
    }

    private UUID parseKey(String header) {
        if (header == null || header.isBlank()) {
            throw new ApiException(400, "MISSING_IDEMPOTENCY_KEY", "every POST needs an Idempotency-Key header (a UUID)");
        }
        try {
            return UUID.fromString(header.trim());
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, "INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must be a UUID");
        }
    }

    String requestHash(String method, String path, Object body) {
        try {
            String canonicalBody = body == null ? "null" : canonical.writeValueAsString(canonical.convertValue(body, Object.class));
            byte[] digest = MessageDigest.getInstance("SHA-256").digest((method + "|" + path + "|" + canonicalBody).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private String toJson(Object o) {
        try {
            return mapper.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
