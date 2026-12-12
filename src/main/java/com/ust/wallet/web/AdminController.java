package com.ust.wallet.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ust.wallet.service.IdempotencyService;
import com.ust.wallet.service.LedgerService;
import com.ust.wallet.service.ReconciliationService;
import com.ust.wallet.service.Result;
import com.ust.wallet.service.UserService;
import com.ust.wallet.web.Requests.DecisionRequest;
import com.ust.wallet.web.Requests.ReverseRequest;
import com.ust.wallet.web.Requests.UserRequest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Admin API. Requires X-Admin-Token. Every POST also needs an Idempotency-Key (scoped to the platform admin user). */
@RestController
public class AdminController {
    private final Auth auth;
    private final IdempotencyService idem;
    private final LedgerService ledger;
    private final UserService users;
    private final ReconciliationService reconciliation;
    private final JdbcClient jdbc;
    private final ObjectMapper mapper;

    public AdminController(Auth auth, IdempotencyService idem, LedgerService ledger, UserService users,
                           ReconciliationService reconciliation, JdbcClient jdbc, ObjectMapper mapper) {
        this.auth = auth;
        this.idem = idem;
        this.ledger = ledger;
        this.users = users;
        this.reconciliation = reconciliation;
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    @PostMapping("/users")
    public ResponseEntity<String> createUser(@RequestHeader(value = "X-Admin-Token", required = false) String token,
                                             @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                             @Valid @RequestBody UserRequest body, HttpServletRequest req) {
        long admin = auth.admin(token);
        return idem.run(admin, key, "POST", req.getRequestURI(), body, RequestIdFilter.of(req),
                () -> users.createUser(body.name(), body.email(), body.phone(), body.kycStatus()));
    }

    /** Held and flagged transfers, newest first. Every HELD transfer has at least one flag; allowed-with-flag transfers appear too. */
    @GetMapping("/admin/risk/queue")
    public Map<String, Object> queue(@RequestHeader(value = "X-Admin-Token", required = false) String token,
                                     @RequestParam(defaultValue = "50") int limit) {
        auth.admin(token);
        int lim = Math.max(1, Math.min(limit, 200));
        List<Map<String, Object>> rows = jdbc.sql("""
                SELECT t.id AS transfer_id, t.type, t.status, t.amount, t.from_account_id, t.to_account_id, t.note, t.created_at,
                       COALESCE(json_agg(json_build_object('rule', f.rule_code, 'action', f.action, 'label', f.llm_label, 'explanation', f.llm_explanation))
                                FILTER (WHERE f.id IS NOT NULL), '[]')::text AS flags
                FROM transfers t LEFT JOIN risk_flags f ON f.transfer_id = t.id
                WHERE t.status = 'HELD' OR EXISTS (SELECT 1 FROM risk_flags x WHERE x.transfer_id = t.id)
                GROUP BY t.id ORDER BY t.id DESC LIMIT :l""")
                .param("l", lim)
                .query((rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("transfer_id", rs.getLong("transfer_id"));
                    m.put("type", rs.getString("type"));
                    m.put("status", rs.getString("status"));
                    m.put("amount", rs.getLong("amount"));
                    m.put("from_account_id", rs.getLong("from_account_id"));
                    m.put("to_account_id", rs.getLong("to_account_id"));
                    m.put("note", rs.getString("note"));
                    m.put("created_at", rs.getObject("created_at", OffsetDateTime.class).toString());
                    try {
                        m.put("flags", mapper.readTree(rs.getString("flags")));
                    } catch (JsonProcessingException e) {
                        throw new IllegalStateException(e);
                    }
                    return m;
                }).list();
        return Map.of("queue", rows);
    }

    /** Admin decision on a HELD transfer. "release" moves the money now (balance re-checked); "reverse" cancels it: nothing had moved yet. */
    @PostMapping("/admin/risk/{transferId}/decision")
    public ResponseEntity<String> decision(@RequestHeader(value = "X-Admin-Token", required = false) String token,
                                           @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                           @PathVariable long transferId, @Valid @RequestBody DecisionRequest body, HttpServletRequest req) {
        long admin = auth.admin(token);
        return idem.run(admin, key, "POST", req.getRequestURI(), body, RequestIdFilter.of(req),
                () -> body.decision().equals("release") ? ledger.releaseHeld(admin, transferId) : ledger.rejectHeld(admin, transferId));
    }

    /** A reversal is a NEW transfer that points to the original and mirrors its entries; nothing is edited. */
    @PostMapping("/transfers/{id}/reverse")
    public ResponseEntity<String> reverse(@RequestHeader(value = "X-Admin-Token", required = false) String token,
                                          @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                          @PathVariable long id, @Valid @RequestBody(required = false) ReverseRequest body, HttpServletRequest req) {
        long admin = auth.admin(token);
        String note = body == null ? null : body.note();
        return idem.run(admin, key, "POST", req.getRequestURI(), body, RequestIdFilter.of(req), () -> ledger.reverse(admin, id, note));
    }

    @PostMapping("/admin/reconciliation/run")
    public ResponseEntity<String> runReconciliation(@RequestHeader(value = "X-Admin-Token", required = false) String token,
                                                    @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                                    HttpServletRequest req) {
        long admin = auth.admin(token);
        return idem.run(admin, key, "POST", req.getRequestURI(), null, RequestIdFilter.of(req), () -> {
            var summary = reconciliation.run("manual");   // runs in its own REPEATABLE READ transaction
            if (summary.isEmpty()) throw new ApiException(409, "RECONCILIATION_RUNNING", "a reconciliation run is already in progress");
            return new Result(202, summary.get());
        });
    }

    @GetMapping("/admin/reconciliation/runs/{runId}")
    public Map<String, Object> getRun(@RequestHeader(value = "X-Admin-Token", required = false) String token, @PathVariable long runId) {
        auth.admin(token);
        return reconciliation.getRun(runId).orElseThrow(() -> ApiException.notFound("reconciliation run"));
    }
}
