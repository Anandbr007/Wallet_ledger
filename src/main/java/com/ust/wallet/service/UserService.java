package com.ust.wallet.service;

import com.ust.wallet.web.ApiException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class UserService {
    private final JdbcClient jdbc;

    public UserService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Result createUser(String name, String email, String phone, String kycStatus) {
        try {
            return jdbc.sql("""
                    INSERT INTO users (name, email, phone, kyc_status) VALUES (:n, :e, :p, :k)
                    RETURNING id, name, email, phone, kyc_status, created_at""")
                    .param("n", name).param("e", email).param("p", phone).param("k", kycStatus == null ? "PENDING" : kycStatus)
                    .query((rs, i) -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("id", rs.getLong("id"));
                        m.put("name", rs.getString("name"));
                        m.put("email", rs.getString("email"));
                        m.put("phone", rs.getString("phone"));
                        m.put("kyc_status", rs.getString("kyc_status"));
                        m.put("created_at", rs.getObject("created_at", OffsetDateTime.class).toString());
                        return new Result(201, m);
                    }).single();
        } catch (DuplicateKeyException e) {
            throw new ApiException(409, "USER_EXISTS", "email or phone is already registered");
        }
    }

    public Result createWallet(long userId, String label) {
        try {
            return jdbc.sql("""
                    INSERT INTO accounts (kind, user_id, label) VALUES ('USER_WALLET', :u, :l)
                    RETURNING id, label, currency, balance""")
                    .param("u", userId).param("l", label)
                    .query((rs, i) -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("wallet_id", rs.getLong("id"));
                        m.put("label", rs.getString("label"));
                        m.put("currency", rs.getString("currency"));
                        m.put("balance", rs.getLong("balance"));
                        return new Result(201, m);
                    }).single();
        } catch (DuplicateKeyException e) {
            throw new ApiException(409, "WALLET_EXISTS", "you already have a wallet with this label");
        }
    }

    public List<Map<String, Object>> listWallets(long userId) {
        return jdbc.sql("SELECT id, label, currency, balance FROM accounts WHERE user_id = :u ORDER BY id").param("u", userId)
                .query((rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("wallet_id", rs.getLong("id"));
                    m.put("label", rs.getString("label"));
                    m.put("currency", rs.getString("currency"));
                    m.put("balance", rs.getLong("balance"));
                    return m;
                }).list();
    }
}
