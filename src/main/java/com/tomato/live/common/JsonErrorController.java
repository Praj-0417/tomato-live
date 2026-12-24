package com.tomato.live.common;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.boot.webmvc.error.ErrorController;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Errors that never reach a controller (a request the security firewall rejects, such as
 * {@code //api/orders}, or a servlet-level failure) are forwarded by the container to
 * {@code /error}. Spring's default answer there is its own JSON shape; this one keeps the
 * single error shape everywhere (QA BUG-11).
 */
@RestController
public class JsonErrorController implements ErrorController {

    @RequestMapping("/error")
    public ResponseEntity<ErrorResponse> error(HttpServletRequest req) {
        Object code = req.getAttribute(RequestDispatcher.ERROR_STATUS_CODE);
        int status = code instanceof Integer i && i >= 400 ? i : 500;
        HttpStatus s = HttpStatus.resolve(status);
        String name = s == null ? "ERROR" : s.name();
        String message = switch (status) {
            case 400 -> "Malformed request";
            case 401 -> "Missing or invalid bearer token";
            case 403 -> "Forbidden";
            case 404 -> "No such endpoint";
            default -> s == null ? "Error" : s.getReasonPhrase();
        };
        return GlobalExceptionHandler.json(status).body(ErrorResponse.of(name, message, Map.of()));
    }
}
