package com.connectone.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

/**
 * Starts the gateway exactly as it runs in Docker Compose: the real application.yml, the real
 * gateway auto-configuration and the real routes. Only the two backend URLs are changed, to a
 * closed local port, so nothing outside this JVM is called.
 *
 * Why this test exists: the other gateway test calls CorrelationIdFilter directly, without Spring.
 * A broken route definition, a wrong property name or a bean conflict would only show up when the
 * container starts. This test fails the build instead.
 *
 * It also checks the routes are really wired: a path under /api/ is forwarded (and fails with a
 * server error because the backend port is closed), while any other path is not routed (404).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "CORE_SERVICE_URL=http://localhost:9",
        "NOTIFICATION_SERVICE_URL=http://localhost:9",
        "management.server.port=0"
})
class GatewayStartupTests {

    @LocalServerPort
    private int port;

    @Autowired
    private CorrelationIdFilter correlationIdFilter;

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private HttpResponse<String> get(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(20))
                .GET()
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void contextStartsWithTheRealRoutesAndTheCorrelationIdFilter() {
        assertThat(correlationIdFilter).isNotNull();
    }

    @Test
    void apiPathIsForwardedToTheBackendAndFailsWhenTheBackendIsDown() throws Exception {
        HttpResponse<String> response = get("/api/v1/recharge-plans");

        // A server error (not 404) proves the core-service route matched and the gateway tried to call it.
        assertThat(response.statusCode()).isGreaterThanOrEqualTo(500);
        assertThat(response.headers().firstValue(CorrelationIdFilter.HEADER)).isPresent();
    }

    @Test
    void pathWithoutARouteIsNotForwarded() throws Exception {
        assertThat(get("/not-an-api-path").statusCode()).isEqualTo(404);
    }
}
