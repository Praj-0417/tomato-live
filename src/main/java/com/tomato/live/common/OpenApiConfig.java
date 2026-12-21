package com.tomato.live.common;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class OpenApiConfig {

    @Bean
    OpenAPI tomatoOpenApi() {
        return new OpenAPI()
                .info(new Info().title("Tomato Live API").version("1.0")
                        .description("Order dispatch and live tracking backend. Errors always look like "
                                + "{\"error\":{\"code\",\"message\",\"details\",\"request_id\"}}. "
                                + "Get a token from /api/auth/login or /api/eval/actors and click Authorize."))
                .components(new Components().addSecuritySchemes("bearer",
                        new SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("bearer").bearerFormat("JWT")));
    }
}
