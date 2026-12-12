package com.ust.wallet.web;

import com.ust.wallet.service.IdempotencyService;
import com.ust.wallet.service.LedgerService;
import com.ust.wallet.service.QaService;
import com.ust.wallet.service.Result;
import com.ust.wallet.service.StatementService;
import com.ust.wallet.service.UserService;
import com.ust.wallet.web.Requests.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** Every POST needs an Idempotency-Key header (UUID). Amounts are integer paise. Users identify themselves with X-User-Id. */
@RestController
public class PublicController {
    private final Auth auth;
    private final IdempotencyService idem;
    private final LedgerService ledger;
    private final UserService users;
    private final StatementService statements;
    private final QaService qa;

    public PublicController(Auth auth, IdempotencyService idem, LedgerService ledger, UserService users, StatementService statements, QaService qa) {
        this.auth = auth;
        this.idem = idem;
        this.ledger = ledger;
        this.users = users;
        this.statements = statements;
        this.qa = qa;
    }

    @GetMapping("/health")
    public Map<String, String> health() {
        return Map.of("status", "ok");
    }

    @PostMapping("/users/{userId}/wallets")
    public ResponseEntity<String> createWallet(@PathVariable long userId,
                                               @RequestHeader(value = "X-User-Id", required = false) String xUser,
                                               @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                               @Valid @RequestBody WalletRequest body, HttpServletRequest req) {
        long me = auth.caller(xUser);
        if (me != userId) throw ApiException.forbidden("you can only manage your own wallets");
        return idem.run(me, key, "POST", req.getRequestURI(), body, RequestIdFilter.of(req), () -> users.createWallet(me, body.label()));
    }

    @GetMapping("/wallets/{walletId}/balance")
    public Map<String, Object> balance(@PathVariable long walletId, @RequestHeader(value = "X-User-Id", required = false) String xUser) {
        return statements.balance(walletId, auth.caller(xUser));
    }

    @GetMapping("/wallets/{walletId}/statement")
    public Map<String, Object> statement(@PathVariable long walletId,
                                         @RequestParam(defaultValue = "20") int limit,
                                         @RequestParam(defaultValue = "0") int offset,
                                         @RequestParam(required = false) String cursor,
                                         @RequestHeader(value = "X-User-Id", required = false) String xUser) {
        return statements.statement(walletId, auth.caller(xUser), limit, offset, cursor);
    }

    /** The transfer, its ledger entries and its status history. Visible to the owners of the wallets involved, and to admins. */
    @GetMapping("/transfers/{id}")
    public Map<String, Object> transfer(@PathVariable long id,
                                        @RequestHeader(value = "X-User-Id", required = false) String xUser,
                                        @RequestHeader(value = "X-Admin-Token", required = false) String adminToken) {
        boolean isAdmin = adminToken != null && auth.isAdmin(adminToken);
        return statements.transferDetail(id, isAdmin ? null : auth.caller(xUser));
    }

    @PostMapping("/transfers/topup")
    public ResponseEntity<String> topup(@RequestHeader(value = "X-User-Id", required = false) String xUser,
                                        @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                        @Valid @RequestBody WalletAmountRequest body, HttpServletRequest req) {
        long me = auth.caller(xUser);
        return idem.run(me, key, "POST", req.getRequestURI(), body, RequestIdFilter.of(req), () -> ledger.topup(me, body.walletId(), body.amount(), body.note()));
    }

    @PostMapping("/transfers")
    public ResponseEntity<String> transfer(@RequestHeader(value = "X-User-Id", required = false) String xUser,
                                           @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                           @Valid @RequestBody TransferRequest body, HttpServletRequest req) {
        long me = auth.caller(xUser);
        return idem.run(me, key, "POST", req.getRequestURI(), body, RequestIdFilter.of(req),
                () -> ledger.peerTransfer(me, body.fromWalletId(), body.toWalletId(), body.amount(), body.note()));
    }

    @PostMapping("/transfers/withdraw")
    public ResponseEntity<String> withdraw(@RequestHeader(value = "X-User-Id", required = false) String xUser,
                                           @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                           @Valid @RequestBody WalletAmountRequest body, HttpServletRequest req) {
        long me = auth.caller(xUser);
        return idem.run(me, key, "POST", req.getRequestURI(), body, RequestIdFilter.of(req), () -> ledger.withdraw(me, body.walletId(), body.amount(), body.note()));
    }

    /** The LLM call happens inside the handler so a replay of the same key never calls the model twice. */
    @PostMapping("/users/{userId}/statement/ask")
    public ResponseEntity<String> ask(@PathVariable long userId,
                                      @RequestHeader(value = "X-User-Id", required = false) String xUser,
                                      @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                      @Valid @RequestBody AskRequest body, HttpServletRequest req) {
        long me = auth.caller(xUser);
        if (me != userId) throw ApiException.forbidden("you can only ask about your own statement");
        return idem.run(me, key, "POST", req.getRequestURI(), body, RequestIdFilter.of(req), () -> new Result(200, qa.ask(me, body.question())));
    }
}
