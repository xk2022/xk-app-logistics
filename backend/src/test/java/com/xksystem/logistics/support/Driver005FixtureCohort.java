package com.xksystem.logistics.support;

import static com.xksystem.logistics.support.Driver005HttpClient.fields;

import com.xksystem.logistics.upms.UpmsConfiguration;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.imageio.ImageIO;
import javax.net.ssl.SSLContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Fresh synthetic cohort built through real M2/D05 APIs, never by forged dispatch rows. */
public final class Driver005FixtureCohort implements AutoCloseable {
    public static final String BASE = "/api/v2/tms/driver/tasks";
    public record Account(UUID id, String username, String password) {
        @Override public String toString() { return "005 synthetic account " + id; }
    }
    public final Account adminAccount, dispatcherAccount, driverAccount, otherDriverAccount;
    public final Driver005HttpClient admin, dispatcher, driver, otherDriver;
    public final UUID driverId, otherDriverId, mainId, alternativeMainId, trailerId, taskId, orderId, assignmentId;
    public final long generation = 1;
    private final List<Driver005HttpClient> clients = new ArrayList<>();
    private final JsonMapper json = JsonMapper.builder().build();
    private final JdbcTemplate jdbc;

    public Driver005FixtureCohort(URI origin, SSLContext tls) throws Exception {
        var properties = Driver005Database.applicationProperties();
        var source = new DriverManagerDataSource((String) properties.get("spring.datasource.url"),
                (String) properties.get("spring.datasource.username"), (String) properties.get("spring.datasource.password"));
        Driver005Database.requireIsolated(source); jdbc = new JdbcTemplate(source);
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        adminAccount = account("admin", suffix); dispatcherAccount = account("dispatcher", suffix);
        driverAccount = account("driver", suffix); otherDriverAccount = account("driver", suffix + "b");
        admin = login(origin, tls, adminAccount); dispatcher = login(origin, tls, dispatcherAccount);
        driver = login(origin, tls, driverAccount); otherDriver = login(origin, tls, otherDriverAccount);
        UUID mainType = dictionary("VEHICLE_TYPE", "D06_005_MAIN_" + suffix);
        UUID trailerType = dictionary("VEHICLE_TYPE", "D06_005_TRAILER_" + suffix);
        UUID licenseType = dictionary("DRIVER_LICENSE_TYPE", "D06_005_LICENSE_" + suffix);
        driverId = uuid(company(admin.write("POST", "/fms/drivers", fields("driverCode", "D06-005-D" + suffix,
                "name", "005合成司機", "dutyStatus", "ON_DUTY", "licenseType", licenseType.toString(),
                "licenseDueDate", "2099-12-31", "accountId", driverAccount.id().toString()), null), 201));
        otherDriverId = uuid(company(admin.write("POST", "/fms/drivers", fields("driverCode", "D06-005-O" + suffix,
                "name", "005其他合成司機", "dutyStatus", "ON_DUTY", "licenseType", licenseType.toString(),
                "licenseDueDate", "2099-12-31", "accountId", otherDriverAccount.id().toString()), null), 201));
        mainId = vehicle("D06-005-M" + suffix, mainType);
        alternativeMainId = vehicle("D06-005-A" + suffix, mainType);
        trailerId = vehicle("D06-005-T" + suffix, trailerType);
        JsonNode customer = company(admin.write("POST", "/crm/customers", fields("customerCode", "D06-005-" + suffix.toUpperCase(java.util.Locale.ROOT),
                "name", "005合成客戶"), null), 201);
        ObjectNode draft = (ObjectNode) TomContract.example("graphCases", "DEMO-LOCAL-CONTRACT").get("draft").deepCopy();
        draft.put("customerId", customer.get("id").asString());
        for (JsonNode raw : draft.get("tasks")) ((ObjectNode) raw)
                .put("taskKind", "SYNTHETIC_TMS_IT_" + raw.get("clientRef").asString()).put("pickupName", "D06-005 synthetic pickup");
        JsonNode created = tom(admin.write("POST", "/orders", draft, key()), 201); orderId = uuid(created);
        JsonNode accepted = tom(admin.write("POST", "/orders/" + orderId + "/accept", fields("expectedVersion", 0), key()), 200);
        UUID first = null;
        for (JsonNode raw : accepted.get("tasks")) if (raw.get("predecessorRefs").isEmpty()) { first = uuid(raw); break; }
        if (first == null) throw new AssertionError("Synthetic005 order needs an independent first task");
        taskId = first;
        JsonNode dispatched = company(dispatcher.write("POST", "/api/v2/tms/tasks/" + taskId + "/dispatch-confirmations",
                fields("expectedGeneration", 0, "driverId", driverId.toString(), "mainVehicleId", mainId.toString(),
                        "trailerId", trailerId.toString(), "policyVersion", "SYNTHETIC_D06_V1", "approvalId", null), key()), 200);
        assignmentId = UUID.fromString(dispatched.get("assignmentId").asString());
        registerQualified(assignmentId);
    }

    public JdbcTemplate jdbc() { return jdbc; }
    public String path() { return BASE + "/" + assignmentId; }
    public static String key() { return UUID.randomUUID().toString(); }
    public static Map<String, Object> command(long generation, long version) {
        return fields("expectedGeneration", generation, "expectedExecutionVersion", version);
    }
    public static Map<String, Object> selected(long generation, long version, UUID... photos) {
        return fields("expectedGeneration", generation, "expectedExecutionVersion", version,
                "photoIds", java.util.Arrays.stream(photos).map(UUID::toString).toList());
    }
    public JsonNode accept() throws Exception { return driver(driver.write("POST", path() + "/accept", command(generation, 0), key()), 200); }
    public JsonNode upload(String purpose, long version, byte[] bytes, String media, String key) throws Exception {
        return driver(driver.upload(uploadPath(purpose, version), bytes, media, key), 200);
    }
    public String uploadPath(String purpose, long version) {
        return path() + "/photos?expectedGeneration=" + generation + "&expectedExecutionVersion=" + version + "&purpose=" + purpose;
    }
    public void arrive() throws Exception {
        accept(); UUID departure = UUID.fromString(upload("DEPARTURE", 0, png(0xff2255aa), "image/png", key()).get("photo").get("id").asString());
        driver(driver.write("POST", path() + "/depart", selected(generation, 0, departure), key()), 200);
        driver(driver.write("POST", path() + "/progress", command(generation, 1), key()), 200);
        UUID arrival = UUID.fromString(upload("ARRIVAL", 2, jpeg(0xffaa5522), "image/jpeg", key()).get("photo").get("id").asString());
        driver(driver.write("POST", path() + "/arrive", selected(generation, 2, arrival), key()), 200);
    }
    public UUID requestSupplement(UUID exception) {
        UUID request = UUID.randomUUID();
        var transaction = new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.support.JdbcTransactionManager(jdbc.getDataSource()));
        transaction.executeWithoutResult(status -> {
            var row = jdbc.queryForMap("SELECT * FROM logistics.tms_driver_exception WHERE id=? AND assignment_id=? FOR UPDATE", exception, assignmentId);
            long version = ((Number) row.get("version")).longValue() + 1;
            jdbc.update("INSERT INTO logistics.tms_driver_exception_request(id,exception_id,assignment_id,generation,case_version,requested_by,requested_at,reason) VALUES (?,?,?,?,?,?,greatest(clock_timestamp(),?::timestamptz+interval '1 microsecond'),'005 synthetic pre-existing supplement request')",
                    request, exception, assignmentId, generation, version, adminAccount.id(), row.get("reported_at"));
            jdbc.update("UPDATE logistics.tms_driver_exception SET status='NEEDS_SUPPLEMENT',version=?,active_request_id=? WHERE id=?", version, request, exception);
        });
        return request;
    }
    public void registerQualified(UUID assignment) {
        jdbc.update("""
                INSERT INTO driver005_harness.qualified_context
                (assignment_id,task_id,driver_id,main_vehicle_id,trailer_id,generation,source_order_version,
                 driver_version,main_version,trailer_version,license_type,legal_status,safety_status,qualification_status)
                SELECT a.id,a.task_id,a.driver_id,a.main_vehicle_id,a.trailer_id,a.assigned_generation,t.source_order_version,
                 d.version,m.version,v.version,d.license_type_id,'VERIFIED','VERIFIED','VERIFIED'
                FROM logistics.tms_assignment a JOIN logistics.tms_task_dispatch t ON t.task_id=a.task_id
                 JOIN logistics.fms_driver d ON d.id=a.driver_id JOIN logistics.fms_vehicle m ON m.id=a.main_vehicle_id
                 LEFT JOIN logistics.fms_vehicle v ON v.id=a.trailer_id
                WHERE a.id=? AND d.driver_code LIKE 'D06-005-%' AND m.plate_no LIKE 'D06-005-%'
                ON CONFLICT(assignment_id) DO UPDATE SET generation=excluded.generation,source_order_version=excluded.source_order_version,
                 driver_version=excluded.driver_version,main_version=excluded.main_version,trailer_version=excluded.trailer_version,
                 license_type=excluded.license_type,legal_status='VERIFIED',safety_status='VERIFIED',qualification_status='VERIFIED'
                """, assignment);
    }

    private Account account(String role, String suffix) throws Exception {
        String username = "d06-005-" + role + "-" + suffix, password = Driver005Credentials.password();
        try (Connection connection = Driver005Database.open()) {
            UUID id = UpmsTestData.insert(connection, new UpmsConfiguration().passwordEncoder(), username,
                    role.toUpperCase(java.util.Locale.ROOT), password, false, Instant.now());
            return new Account(id, username, password);
        }
    }
    private Driver005HttpClient login(URI origin, SSLContext tls, Account account) throws Exception {
        var result = new Driver005HttpClient(origin, tls); clients.add(result);
        company(result.write("POST", "/auth/login", fields("username", account.username(), "password", account.password()), null), 200);
        return result;
    }
    private UUID dictionary(String categoryCode, String code) throws Exception {
        UUID category = null;
        for (JsonNode item : company(admin.get("/adm/categories?size=100"), 200).get("content")) {
            if (item.get("code").asString().equals(categoryCode)) category = uuid(item);
        }
        if (category == null) throw new AssertionError("Required005 dictionary category missing");
        return uuid(company(admin.write("POST", "/adm/categories/" + category + "/items", fields("code", code.toUpperCase(java.util.Locale.ROOT),
                "label", "005合成分類", "enabled", true, "sortOrder", 1), null), 201));
    }
    private UUID vehicle(String plate, UUID type) throws Exception {
        return uuid(company(admin.write("POST", "/fms/vehicles", fields("plateNo", plate,
                "vehicleType", type.toString(), "capacityTon", "12.3400"), null), 201));
    }
    public JsonNode company(java.net.http.HttpResponse<String> response, int status) {
        JsonNode body = json.readTree(response.body());
        if (response.statusCode() != status || !"0000".equals(body.path("code").asString())) {
            throw new AssertionError("Synthetic fixture HTTP status/code differs: " + response.statusCode() + "/" + body.path("code").asString());
        }
        return body.get("data");
    }
    public JsonNode driver(java.net.http.HttpResponse<String> response, int status) {
        JsonNode body = json.readTree(response.body());
        if (response.statusCode() != status || !"NON_FORMAL_005".equals(body.path("protocol").asString())
                || !response.headers().firstValue("X-Engineering-Protocol").orElse("").equals("NON_FORMAL_005")) {
            throw new AssertionError("Synthetic005 protocol/status differs: " + response.statusCode() + "/" + body.path("code").asString());
        }
        return body.get("data");
    }
    private JsonNode tom(java.net.http.HttpResponse<String> response, int status) {
        if (response.statusCode() != status) throw new AssertionError("Synthetic005 TOM setup failed with status " + response.statusCode());
        JsonNode body = json.readTree(response.body()); TomContract.assertSchema("OrderEnvelope", body); return body.get("data");
    }
    private static UUID uuid(JsonNode node) { return UUID.fromString(node.get("id").asString()); }
    public static byte[] png(int color) throws Exception {
        var image = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB); image.setRGB(0, 0, color);
        try (var output = new ByteArrayOutputStream()) {
            if (!ImageIO.write(image, "png", output)) throw new IllegalStateException("PNG writer unavailable");
            return output.toByteArray();
        }
    }
    public static byte[] jpeg(int color) throws Exception {
        var image = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB); image.setRGB(0, 0, color);
        try (var output = new ByteArrayOutputStream()) {
            if (!ImageIO.write(image, "jpeg", output)) throw new IllegalStateException("JPEG writer unavailable");
            return output.toByteArray();
        }
    }
    @Override public void close() throws Exception { for (var client : clients) client.close(); }
}
