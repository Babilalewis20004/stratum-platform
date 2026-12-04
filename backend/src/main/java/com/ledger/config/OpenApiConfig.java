package com.ledger.config;

import com.ledger.common.ApiNullable;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.servers.Server;
import java.lang.annotation.Annotation;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springdoc.core.customizers.PropertyCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class OpenApiConfig {

    /** Marker added to {@link ApiNullable} properties, consumed and removed by {@link #exactResponseTypes()}. */
    private static final String NULLABLE_MARKER = "x-ledger-nullable";

    /** Request bodies keep springdoc's default: only bean-validation-required fields are required. */
    private static final Set<String> INPUT_SCHEMAS = Set.of("SettlementNotification", "ProblemDetail");

    @Bean
    OpenAPI ledgerOpenApi() {
        return new OpenAPI()
                .info(new Info()
                        .title("Ledger API")
                        .version("v1")
                        .description("Double-entry ledger with immutable journal and reconciliation."))
                // Fixed relative server so the generated spec is deterministic (committed + diffed in CI).
                .servers(List.of(new Server().url("/")))
                .components(new Components()
                        .addSecuritySchemes("basicAuth", new SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("basic"))
                        .addSecuritySchemes("bearerAuth", new SecurityScheme().type(SecurityScheme.Type.HTTP)
                                .scheme("bearer").bearerFormat("JWT")))
                .addSecurityItem(new SecurityRequirement().addList("basicAuth"))
                .addSecurityItem(new SecurityRequirement().addList("bearerAuth"));
    }

    @Bean
    PropertyCustomizer markApiNullable() {
        return (property, type) -> {
            Annotation[] annotations = type.getCtxAnnotations();
            if (annotations != null) {
                for (Annotation a : annotations) {
                    if (a instanceof ApiNullable) {
                        property.addExtension(NULLABLE_MARKER, true);
                    }
                }
            }
            return property;
        };
    }

    /**
     * Makes response schemas exact for client generators: every property is required (the API
     * always sends it), and only {@link ApiNullable} ones admit {@code null}.
     */
    @Bean
    @SuppressWarnings({"rawtypes", "unchecked"})
    OpenApiCustomizer exactResponseTypes() {
        return openApi -> {
            if (openApi.getComponents() == null || openApi.getComponents().getSchemas() == null) {
                return;
            }
            openApi.getComponents().getSchemas().forEach((name, schema) -> {
                Map<String, Schema> props = schema.getProperties();
                if (props == null) {
                    return;
                }
                boolean input = name.endsWith("Request") || INPUT_SCHEMAS.contains(name);
                if (!input) {
                    schema.setRequired(new ArrayList<>(props.keySet()));
                }
                props.replaceAll((propName, prop) -> {
                    Map<String, Object> ext = prop.getExtensions();
                    if (ext == null || ext.remove(NULLABLE_MARKER) == null) {
                        return prop;
                    }
                    if (ext.isEmpty()) {
                        prop.setExtensions(null);
                    }
                    if (prop.get$ref() != null) {
                        return new Schema().anyOf(List.of(prop, new Schema().addType("null")));
                    }
                    prop.addType("null");
                    return prop;
                });
            });
        };
    }
}
