package com.menufood.gateway.config;

import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;

@Configuration
@EnableConfigurationProperties(RouteValidator.PublicRoutes.class)
public class RouteValidator {
    @ConfigurationProperties("gateway.security")
    public record PublicRoutes(Map<String, List<String>> publicPaths) {}

    private final PublicRoutes routes;

    public RouteValidator(PublicRoutes routes) {
        this.routes = routes;
    }

    public boolean isPublic(HttpMethod method, String path) {
        return routes.publicPaths() != null
                && routes.publicPaths().getOrDefault(method.name(), List.of()).contains(path);
    }
}
