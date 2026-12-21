package com.nourose.musicweb.web;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.io.IOException;
import java.util.Map;

@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("error", message(e.getMessage(), "Bad request")));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, String>> conflict(IllegalStateException e) {
        LOG.warn("Request conflict: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(Map.of("error", "Request could not be completed."));
    }

    /** Keeps 401/403/404 responses JSON so the browser can show a clean message. */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> status(ResponseStatusException e) {
        String fallback = e.getStatusCode().value() == 403 ? "Master control required."
                : e.getStatusCode().value() == 401 ? "Admin token required."
                : e.getStatusCode().toString();
        return ResponseEntity.status(e.getStatusCode())
                .body(Map.of("error", message(e.getReason(), fallback)));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Void> missingStatic(NoResourceFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
    }

    /** SSE clients disconnect routinely (mobile lock/proxy timeout); this is not an app error. */
    @ExceptionHandler(AsyncRequestNotUsableException.class)
    public ResponseEntity<Void> disconnected(AsyncRequestNotUsableException e, HttpServletRequest request) {
        LOG.debug("Client disconnected during async response: {} {}", request.getMethod(), request.getRequestURI());
        return ResponseEntity.status(HttpStatus.NO_CONTENT).build();
    }

    @ExceptionHandler(IOException.class)
    public ResponseEntity<?> io(IOException e, HttpServletRequest request) {
        if (isClientDisconnect(e)) {
            LOG.debug("Client disconnected during I/O: {} {}", request.getMethod(), request.getRequestURI());
            return ResponseEntity.status(HttpStatus.NO_CONTENT).build();
        }
        LOG.error("I/O error on {} {}", request.getMethod(), request.getRequestURI(), e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", "Unexpected server error."));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, String>> unexpected(Exception e, HttpServletRequest request) {
        if (isClientDisconnect(e)) {
            LOG.debug("Client disconnected: {} {}", request.getMethod(), request.getRequestURI());
            return ResponseEntity.status(HttpStatus.NO_CONTENT).build();
        }
        LOG.error("Unhandled API error on {} {}", request.getMethod(), request.getRequestURI(), e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Map.of("error", "Unexpected server error."));
    }

    private static boolean isClientDisconnect(Throwable e) {
        for (Throwable cur = e; cur != null; cur = cur.getCause()) {
            if (cur instanceof AsyncRequestNotUsableException) return true;
            String msg = cur.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase();
                if (lower.contains("broken pipe") || lower.contains("connection reset")
                        || lower.contains("aborted") || lower.contains("disconnected client")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String message(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
