package com.xksystem.logistics.tms.internal;

import static org.assertj.core.api.Assertions.assertThat;
import com.xksystem.logistics.support.Driver005Credentials;
import com.xksystem.logistics.support.Driver005Database;
import com.xksystem.logistics.support.Driver005HttpClient;
import com.xksystem.logistics.support.TlsTestSupport;
import com.xksystem.logistics.support.UpmsTestData;
import com.xksystem.logistics.tms.PolicyMode;
import com.xksystem.logistics.tms.driver.DriverExecutionRules;
import com.xksystem.logistics.tms.driver.photo.DriverPhotoStorage;
import com.xksystem.logistics.upms.UpmsConfiguration;
import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.json.JsonMapper;

/** Normal application only: test bridge/classes present on classpath cannot activate any v2 entry. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class Driver005NormalBoundaryIT {
    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        Driver005Database.register(registry); TlsTestSupport.register(registry);
    }
    @LocalServerPort int port;
    @Autowired ApplicationContext context;
    @Autowired JdbcTemplate jdbc;
    private final JsonMapper json = JsonMapper.builder().build();

    @Test void normalApplicationHasNoDriver005ControllerEngineProviderOrSyntheticRoute() {
        assertThat(context.getBeansOfType(Driver005Bridge.class)).isEmpty();
        assertThat(context.getBeansOfType(Driver005SyntheticRules.class)).isEmpty();
        assertThat(context.getBeansOfType(DriverExecutionService.class)).isEmpty();
        for (var mapping : context.getBeansOfType(RequestMappingHandlerMapping.class).values()) {
            for (var info : mapping.getHandlerMethods().keySet()) {
                assertThat(info.getPatternValues()).noneMatch(path -> path.startsWith("/api/v2/tms/driver/tasks") || path.startsWith("/__005__"));
            }
        }
        assertThat(DriverExecutionRules.unconfirmed().snapshot().mode()).isEqualTo(PolicyMode.UNCONFIRMED);
        assertThat(DriverExecutionRules.unconfirmed().snapshot().executionAllowed()).isFalse();
        assertThat(DriverExecutionRules.unconfirmed().snapshot().photoReadAllowed()).isFalse();
        assertThat(DriverPhotoStorage.unavailable().mode()).isEqualTo(PolicyMode.UNCONFIRMED);
    }

    @Test void realNormalSessionsCannotReachAny005WriteAndProduceNoDriverFacts() throws Exception {
        List<Long> before = facts();
        for (String role : List.of("ADMIN", "DISPATCHER", "DRIVER")) {
            String username = "d06-005-normal-" + UUID.randomUUID().toString().substring(0, 8);
            String password = Driver005Credentials.password();
            try (var connection = Driver005Database.open()) {
                UpmsTestData.insert(connection, new UpmsConfiguration().passwordEncoder(), username, role, password, false, Instant.now());
            }
            try (var client = new Driver005HttpClient(URI.create("https://localhost:" + port), TlsTestSupport.trustedContext(), false)) {
                String token = csrf(client);
                var login = send(client, "POST", "/api/v1/auth/login", json.writeValueAsString(java.util.Map.of("username", username, "password", password)), token);
                assertThat(login.statusCode()).isEqualTo(200); token = csrf(client);
                String assignment = UUID.randomUUID().toString();
                for (String route : List.of("/api/v2/tms/driver/tasks", "/api/v2/tms/driver/tasks/" + assignment)) {
                    var response = send(client, "GET", route, null, null); assertThat(response.statusCode()).isEqualTo(403);
                    preserve(role, "GET", route, response);
                }
                for (String suffix : List.of("accept", "depart", "progress", "arrive", "completion-submissions", "exceptions", "exception-supplements", "photos")) {
                    String route = "/api/v2/tms/driver/tasks/" + assignment + "/" + suffix;
                    var response = send(client, "POST", route, "{\"expectedGeneration\":1,\"expectedExecutionVersion\":0}", token);
                    assertThat(response.statusCode()).isEqualTo(403); preserve(role, "POST", route, response);
                }
            }
        }
        assertThat(facts()).isEqualTo(before);
    }
    private List<Long> facts() {
        return List.of("tms_driver_run", "tms_driver_command", "tms_driver_event", "tms_driver_photo", "tms_driver_exception", "tms_driver_submission")
                .stream().map(table -> jdbc.queryForObject("SELECT count(*) FROM logistics." + table, Long.class)).toList();
    }
    private String csrf(Driver005HttpClient client) throws Exception {
        return client.csrf();
    }
    private HttpResponse<String> send(Driver005HttpClient client, String method, String route, String body, String token) throws Exception {
        return client.send(method, route, body == null ? null : body.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                body == null ? null : "application/json", body == null ? null : UUID.randomUUID().toString(), token);
    }
    private void preserve(String role, String method, String route, HttpResponse<String> response) throws Exception {
        Path directory = Path.of("target/driver005-normal-boundary"); Files.createDirectories(directory);
        Files.writeString(directory.resolve(UUID.randomUUID() + ".json"), json.writeValueAsString(java.util.Map.of(
                "role", role, "method", method, "path", route, "status", response.statusCode(), "body", json.readTree(response.body()))));
    }
}
