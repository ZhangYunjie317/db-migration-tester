package com.dbmigration.tester.controller;

import com.dbmigration.tester.util.JsonUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private static final String JSON_CONTENT_TYPE = "application/json;charset=utf-8";

    @ExceptionHandler(Exception.class)
    public ResponseEntity<byte[]> handleException(Exception e) {
        if (!(e instanceof IllegalArgumentException)) {
            log.debug("Request error: {}", e.getMessage(), e);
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
