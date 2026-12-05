package com.menufood.gateway.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpMethod;
import java.io.IOException;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class RouteValidatorTest {
    @Test
    void recoveryEndpointsArePublicOnlyForPost() throws IOException {
        var environment = new StandardEnvironment();
        var yaml = new YamlPropertySourceLoader().load("gateway", new ClassPathResource("application.yml"));
        yaml.forEach(source -> environment.getPropertySources().addFirst(source));
        var routes = new RouteValidator(Binder.get(environment)
                .bind("gateway.security", RouteValidator.PublicRoutes.class).get());
        for (String path : List.of("/api/auth/forgot-password", "/api/auth/reset-password/verify", "/api/auth/reset-password")) {
            assertTrue(routes.isPublic(HttpMethod.POST, path));
            assertFalse(routes.isPublic(HttpMethod.GET, path));
        }
        assertTrue(routes.isPublic(HttpMethod.GET, "/api/auth/csrf"));
        assertFalse(routes.isPublic(HttpMethod.POST, "/api/auth/logout"));
    }
}
