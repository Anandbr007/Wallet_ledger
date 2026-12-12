package com.ust.wallet.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

@Component
public class RequestIdFilter extends OncePerRequestFilter {
    public static final String ATTR = "requestId";

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        String id = req.getHeader("X-Request-Id");
        if (id == null || id.isBlank() || id.length() > 100) id = UUID.randomUUID().toString();
        req.setAttribute(ATTR, id);
        res.setHeader("X-Request-Id", id);
        chain.doFilter(req, res);
    }

    public static String of(HttpServletRequest req) {
        Object v = req.getAttribute(ATTR);
        return v == null ? "unknown" : v.toString();
    }
}
