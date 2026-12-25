package com.dbmigration.tester.controller;

import com.dbmigration.tester.util.JsonUtil;
import com.google.gson.JsonParseException;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private static final String JSON_CONTENT_TYPE = "application/json;charset=utf-8";

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<byte[]> handleMethodNotSupported(
            HttpRequestMethodNotSupportedException e) {
        log.warn("Method not supported: {}", e.getMessage());
        String msg =
                (e.getMessage() == null || e.getMessage().isEmpty())
                        ? "Method Not Allowed"
                        : e.getMessage();
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.CONTENT_TYPE, JSON_CONTENT_TYPE);
        Set<HttpMethod> supported = e.getSupportedHttpMethods();
        if (supported != null && !supported.isEmpty()) {
            headers.setAllow(supported);
        }
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .headers(headers)
                .body(JsonUtil.utf(JsonUtil.G.toJson(JsonUtil.jo("error", msg))));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<byte[]> handleException(Exception e) {
        if (e instanceof IllegalArgumentException) {
            log.debug("Request validation error: {}", e.getMessage());
        } else if (e instanceof JsonParseException || e instanceof HttpMessageNotReadableException) {
            log.warn("Malformed request payload: {}", e.getMessage());
        } else {
            log.error("Unhandled request error: {}", e.getMessage(), e);
        }
        String msg =
                (e.getMessage() == null || e.getMessage().isEmpty())
                        ? e.toString()
                        : e.getMessage();
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .header(HttpHeaders.CONTENT_TYPE, JSON_CONTENT_TYPE)
                .body(JsonUtil.utf(JsonUtil.G.toJson(JsonUtil.jo("error", msg))));
    }
}
