package com.dbmigration.tester.controller;

import com.dbmigration.tester.security.AppSecurityFilter;
import com.dbmigration.tester.util.JsonUtil;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
public class IndexController {

    private final AppSecurityFilter securityFilter;

    public IndexController(AppSecurityFilter securityFilter) {
        this.securityFilter = securityFilter;
    }

    @GetMapping({"/", "/index.html"})
    public ResponseEntity<byte[]> index() throws IOException {
        Resource resource = new ClassPathResource("static/index.html");
        if (!resource.exists()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .header(HttpHeaders.CONTENT_TYPE, "text/plain;charset=utf-8")
                    .body(JsonUtil.utf("Frontend index.html not found. Please build frontend first."));
        }
        String template;
        try (InputStream in = resource.getInputStream()) {
            template = readUtf8(in);
        }
        // Inject session token automatically unless explicit --shared-token protection is enabled
        String injectedToken =
                securityFilter.isTokenRequired() ? "" : securityFilter.getEffectiveToken();
        String rendered = template.replace("__APP_TOKEN__", injectedToken);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, "text/html;charset=utf-8")
                .body(JsonUtil.utf(rendered));
    }

    private static String readUtf8(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int len;
        while ((len = in.read(buf)) != -1) {
            out.write(buf, 0, len);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
