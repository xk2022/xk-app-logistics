package com.xksystem.logistics.support;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Map;
import java.util.Properties;
import javax.sql.DataSource;
import org.springframework.test.context.DynamicPropertyRegistry;

/**
 * Explicit native PostgreSQL test input. Never falls back to the ordinary DEV
 * URL, creates a database, disables constraints, or skips an unavailable test.
 */
public final class Driver005Database {
    public static final String DATABASE = "xk_logistics_e2e";
    private Driver005Database() {}

    public static void register(DynamicPropertyRegistry registry) {
        Map<String, String> input = input();
        try (Connection connection = open()) {
            verify(connection, input);
        } catch (Exception failure) {
            throw new IllegalStateException("005 requires the explicitly owned native PostgreSQL17.12 test cluster", failure);
        }
        registry.add("spring.datasource.url", () -> input.get("LG_005_DB_URL"));
        registry.add("spring.datasource.username", () -> input.get("LG_005_DB_USER"));
        registry.add("spring.datasource.password", () -> input.get("LG_005_DB_PASSWORD"));
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> 8);
        registry.add("spring.datasource.hikari.minimum-idle", () -> 1);
    }

    /** Explicit launcher input; callers install this before application configuration is evaluated. */
    public static Map<String, Object> applicationProperties() {
        Map<String, String> input = input();
        try (Connection connection = open()) { verify(connection, input); }
        catch (Exception failure) { throw new IllegalStateException("005 native launcher isolation check failed", failure); }
        return Map.of("spring.datasource.url", input.get("LG_005_DB_URL"),
                "spring.datasource.username", input.get("LG_005_DB_USER"),
                "spring.datasource.password", input.get("LG_005_DB_PASSWORD"),
                "spring.datasource.hikari.maximum-pool-size", 8,
                "spring.datasource.hikari.minimum-idle", 1);
    }

    public static Connection open() throws SQLException {
        Map<String, String> input = input();
        Properties properties = new Properties();
        properties.setProperty("user", input.get("LG_005_DB_USER"));
        properties.setProperty("password", input.get("LG_005_DB_PASSWORD"));
        return DriverManager.getConnection(input.get("LG_005_DB_URL"), properties);
    }

    public static void requireIsolated(DataSource source) {
        try (Connection connection = source.getConnection()) {
            verify(connection, input());
        } catch (Exception failure) {
            throw new IllegalStateException("005 synthetic configuration refuses another database or runtime", failure);
        }
    }

    private static Map<String, String> input() {
        var result = new java.util.HashMap<String, String>();
        for (String name : java.util.List.of("LG_005_DB_URL", "LG_005_DB_USER", "LG_005_DB_PASSWORD", "LG_005_OWNED_PGDATA")) {
            String value = System.getenv(name);
            if (value == null || value.isBlank()) throw new IllegalStateException("Missing explicit005 native test input: " + name);
            result.put(name, value);
        }
        if (!result.get("LG_005_DB_URL").matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]{4,5}/" + DATABASE)) {
            throw new IllegalStateException("005 test URL must name the isolated loopback database only");
        }
        return Map.copyOf(result);
    }

    private static void verify(Connection connection, Map<String, String> input) throws Exception {
        Path declared = Path.of(input.get("LG_005_OWNED_PGDATA")).toAbsolutePath().normalize();
        if (!(declared.startsWith(Path.of("/workspace/xk-lg-prd-005-runtime-tools"))
                || declared.startsWith(Path.of("/tmp/xk-lg-prd-005-owned")))) {
            throw new IllegalStateException("005 data directory is outside this work package's owned roots");
        }
        for (Path component = declared; component != null; component = component.getParent()) {
            if (Files.isSymbolicLink(component)) throw new IllegalStateException("005 native data path must not be a symbolic link");
        }
        Path actual = declared.toRealPath(LinkOption.NOFOLLOW_LINKS);
        var permissions = Files.getPosixFilePermissions(actual);
        if (permissions.contains(PosixFilePermission.GROUP_READ) || permissions.contains(PosixFilePermission.GROUP_WRITE)
                || permissions.contains(PosixFilePermission.GROUP_EXECUTE) || permissions.contains(PosixFilePermission.OTHERS_READ)
                || permissions.contains(PosixFilePermission.OTHERS_WRITE) || permissions.contains(PosixFilePermission.OTHERS_EXECUTE)) {
            throw new IllegalStateException("005 native data directory must remain private");
        }
        try (var statement = connection.createStatement(); var row = statement.executeQuery(
                "SELECT current_database(),current_user,current_setting('server_version_num'),current_setting('data_directory')")) {
            if (!row.next() || !DATABASE.equals(row.getString(1)) || !input.get("LG_005_DB_USER").equals(row.getString(2))
                    || !"170012".equals(row.getString(3))
                    || !actual.equals(Path.of(row.getString(4)).toRealPath(LinkOption.NOFOLLOW_LINKS))) {
                throw new IllegalStateException("005 native PostgreSQL identity differs from the explicit isolated input");
            }
        }
    }
}
