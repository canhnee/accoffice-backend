package com.accoffice.common.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class OpenApiConfig {

    @Bean
    public OpenAPI accOfficeOpenApi() {
        return new OpenAPI()
                .info(new Info()
                        .title("AccOffice Core Accounting API")
                        .version("0.1.0")
                        .description("Modular Monolith REST API for AccOffice"));
    }
}
