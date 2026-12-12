package com.ust.wallet.web;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import java.util.Map;

/** One JSON error shape everywhere: {"code": "INSUFFICIENT_FUNDS", "message": "...", "request_id": "..."}. */
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Map<String, Object>> api(ApiException e, HttpServletRequest req) {
        return ResponseEntity.status(e.status()).contentType(MediaType.APPLICATION_JSON).body(e.body(RequestIdFilter.of(req)));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> unexpected(Exception e, HttpServletRequest req) {
        log.error("unhandled error", e);
        return ResponseEntity.status(500).contentType(MediaType.APPLICATION_JSON)
                .body(ApiException.errorBody("INTERNAL", "unexpected error", RequestIdFilter.of(req)));
    }

    /** Bean-validation failures on a request body -> 422 VALIDATION_ERROR naming the first bad field. */
    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        var fe = ex.getBindingResult().getFieldErrors().stream().findFirst();
        String msg = fe.map(f -> f.getField() + ": " + f.getDefaultMessage()).orElse("invalid request");
        return build(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_ERROR", msg, request);
    }

    /** Everything Spring MVC itself raises (malformed JSON, unknown field, wrong method, 404, ...). */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        String code = switch (status.value()) {
            case 400 -> "VALIDATION_ERROR";
            case 404 -> "NOT_FOUND";
            case 405 -> "METHOD_NOT_ALLOWED";
            case 415 -> "UNSUPPORTED_MEDIA_TYPE";
            default -> "HTTP_ERROR";
        };
        String msg = status.value() == 400 ? "request body is missing, malformed or has unexpected/mistyped fields" : code.toLowerCase().replace('_', ' ');
        return build(status, code, msg, request);
    }

    private ResponseEntity<Object> build(HttpStatusCode status, String code, String message, WebRequest request) {
        String rid = RequestIdFilter.of(((ServletWebRequest) request).getRequest());
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(ApiException.errorBody(code, message, rid));
    }
}
