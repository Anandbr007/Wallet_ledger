package com.ust.wallet.service;

import java.util.Map;

/** What a request handler produces: an HTTP status and a JSON-able body. */
public record Result(int status, Map<String, Object> body) {}
