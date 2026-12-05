package com.example.projectapi.wif;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code GET /api/wif/whoami}: validates the bearer token (see {@link WifValidator}) and answers with the checks and,
 * if it is valid, the identity in it. Only exists when {@code WIF_ISSUER} is set.
 */
@RestController
@ConditionalOnExpression("!'${WIF_ISSUER:}'.isBlank()")
class WifController {

    private final WifValidator validator;
    private final WifLog wifLog;

    WifController(WifValidator validator, WifLog wifLog) {
        this.validator = validator;
        this.wifLog = wifLog;
    }

    @GetMapping("/api/wif/whoami")
    ResponseEntity<Map<String, Object>> whoami(HttpServletRequest request) {
        Map<String, String> headers = new LinkedHashMap<>();
        for (String name : Collections.list(request.getHeaderNames())) {
            headers.put(name, String.join(", ", Collections.list(request.getHeaders(name))));
        }
        wifLog.ec2Received(request.getMethod(), request.getRequestURI(), request.getRemoteAddr(), headers);

        WifValidator.Verdict verdict = validator.validate(request.getHeader(HttpHeaders.AUTHORIZATION));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("valid", verdict.valid());
        if (verdict.valid()) {
            body.put("identity", verdict.identity());
        } else {
            body.put("reason", verdict.reason());
            body.put("detail", verdict.detail());
            body.put("failed", verdict.failedChecks());
        }
        body.put("checks", verdict.checks());

        ResponseEntity.BodyBuilder response = ResponseEntity.status(verdict.status());
        if (!verdict.valid() && verdict.status() == 401) {
            response.header(HttpHeaders.WWW_AUTHENTICATE, verdict.reason().equals("header.authorization")
                    ? "Bearer" : "Bearer error=\"invalid_token\"");
        }
        return response.body(body);
    }
}
