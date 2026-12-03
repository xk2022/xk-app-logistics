package com.xksystem.logistics.tms.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.xksystem.logistics.support.TlsTestSupport;
import com.xksystem.logistics.support.UpmsTestData;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Actual isolated DB name alone never registers the D06 bridge or opens normal v2. */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ProductionDispatchNormalBoundaryIT {
    @Container static final PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse(
            "postgres:17.12-bookworm@sha256:1eff563f6c868b9b433566e9f3cf6e5c79fbd3b95bf70ec7277d376cdbfc50d7")
            .asCompatibleSubstituteFor("postgres")).withStartupAttempts(3).withDatabaseName("xk_logistics_e2e");
    @DynamicPropertySource static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        TlsTestSupport.register(registry);
    }
    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource source;
    @Autowired PasswordEncoder encoder;
    @Autowired ApplicationContext context;
    private final JsonMapper json = JsonMapper.builder().build();
    private final List<HttpClient> clients = new ArrayList<>();

    @AfterEach void closeOnlyOwnedClients() throws Exception {
        for (HttpClient client : clients) client.shutdownNow();
        for (HttpClient client : clients) assertThat(client.awaitTermination(Duration.ofSeconds(5))).isTrue();
    }

    @Test void D06_NORMAL01_allFiveFutureRoutesStayDeniedForAnonymousAndEveryNormalRole() throws Exception {
        assertThat(context.getBeansOfType(D06ProductionBridge.class)).isEmpty();
        assertThat(context.containsBean("d06AcceptanceClock")).isFalse();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_namespace WHERE nspname='d06_harness'", Long.class)).isZero();
        String id = UUID.randomUUID().toString();
        List<String> routes = List.of("/tasks/" + id + "/recommendations", "/tasks/" + id + "/dispatch-exceptions",
                "/tasks/" + id + "/dispatch-confirmations", "/dispatches/" + id + "/reassign", "/dispatches/" + id + "/revoke");
        HttpClient anonymous = client(); String anonymousToken = csrf(anonymous);
        for (String route : routes) denied(anonymous, route, anonymousToken, 401, "E0401");
        for (String role : List.of("ADMIN", "DISPATCHER", "DRIVER")) {
            String username = "d06-designated-normal-" + UUID.randomUUID().toString().substring(0, 8);
            String password = UpmsTestData.password();
            try (var connection = source.getConnection()) { UpmsTestData.insert(connection, encoder, username, role, password, false, Instant.now()); }
            HttpClient actor = client(); String beforeLogin = csrf(actor);
            var login = request(actor, "POST", "/api/v1/auth/login", json.writeValueAsString(Map.of("username", username, "password", password)), beforeLogin);
            assertThat(login.statusCode()).isEqualTo(200);
            assertThat(login.headers().allValues("Set-Cookie").stream().anyMatch(cookie -> cookie.contains("Secure") && cookie.contains("HttpOnly") && cookie.contains("SameSite=Lax"))).isTrue();
            String token = csrf(actor);
            for (String route : routes) denied(actor, route, token, 403, "E0403");
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM logistics.tms_production_dispatch_command", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM logistics.tms_exception_approval", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_namespace WHERE nspname='d06_harness'", Long.class)).isZero();
    }
    private void denied(HttpClient client, String route, String token, int expected, String code) throws Exception {
        var response = request(client, route.endsWith("recommendations") ? "GET" : "POST", "/api/v2/tms" + route,
                route.endsWith("recommendations") ? null : "{}", token);
        assertThat(response.statusCode()).isEqualTo(expected);
        JsonNode body = json.readTree(response.body()); assertThat(body.get("code").asString()).isEqualTo(code);
        assertThat(body.get("data").isNull()).isTrue();
    }
    private HttpClient client() {
        HttpClient client = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .sslContext(TlsTestSupport.trustedContext()).connectTimeout(Duration.ofSeconds(10)).build();
        clients.add(client); return client;
    }
    private String csrf(HttpClient client) throws Exception {
        var response = request(client, "GET", "/api/v1/auth/csrf", null, null);
        assertThat(response.statusCode()).isEqualTo(200); return json.readTree(response.body()).get("data").get("token").asString();
    }
    private HttpResponse<String> request(HttpClient client, String method, String path, String body, String token) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("https://localhost:" + port + path)).timeout(Duration.ofSeconds(30)).header("Accept", "application/json");
        if (body != null) request.header("Content-Type", "application/json");
        if (token != null) request.header("X-CSRF-TOKEN", token);
        if (method.equals("POST") && path.startsWith("/api/v2/")) request.header("Idempotency-Key", UUID.randomUUID().toString());
        return client.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }
}
