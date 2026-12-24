package com.tomato.live.common;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.core.StandardHost;
import org.apache.catalina.valves.ErrorReportValve;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Tomcat answers some broken requests itself, before Spring sees them (a malformed URL such as
 * {@code /api/orders/%zz}), with an HTML error page. This valve replaces that page with the
 * one JSON error shape (QA BUG-11). It only writes when nothing else has written a body.
 */
public class JsonErrorReportValve extends ErrorReportValve {

    @Override
    protected void report(Request request, Response response, Throwable throwable) {
        int status = response.getStatus();
        if (status < 400 || response.getContentWritten() > 0 || !response.setErrorReported()) {
            return;
        }
        String code = status == 400 ? "MALFORMED_REQUEST" : status == 404 ? "NOT_FOUND" : "ERROR";
        String message = status == 400 ? "Malformed request" : status == 404 ? "No such endpoint" : "Request failed";
        String body = "{\"error\":{\"code\":\"" + code + "\",\"message\":\"" + message
                + "\",\"details\":{},\"request_id\":null}}";
        try {
            response.setContentType("application/json");
            response.setCharacterEncoding("UTF-8");
            response.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
            response.finishResponse();
        } catch (IOException | IllegalStateException ignored) {
            // the client is gone
        }
    }

    @Configuration
    static class Install {
        @Bean
        WebServerFactoryCustomizer<TomcatServletWebServerFactory> jsonErrorReportValve() {
            return factory -> factory.addContextCustomizers(ctx -> {
                if (ctx.getParent() instanceof StandardHost host) {
                    host.setErrorReportValveClass(JsonErrorReportValve.class.getName());
                }
            });
        }
    }
}
