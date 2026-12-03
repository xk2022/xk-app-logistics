package com.xksystem.logistics.tms.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static com.xksystem.logistics.support.Driver005HttpClient.fields;
import static com.xksystem.logistics.support.Driver005FixtureCohort.command;
import static com.xksystem.logistics.support.Driver005FixtureCohort.key;
import static com.xksystem.logistics.support.Driver005FixtureCohort.selected;
import static com.xksystem.logistics.support.Driver005FixtureCohort.png;
import static com.xksystem.logistics.support.Driver005FixtureCohort.jpeg;

import com.xksystem.acceptance.d06.D06HttpConfiguration;
import com.xksystem.acceptance.driver005.Driver005HttpConfiguration;
import com.xksystem.logistics.support.Driver005Database;
import com.xksystem.logistics.support.Driver005FixtureCohort;
import com.xksystem.logistics.support.Driver005HttpClient;
import com.xksystem.logistics.support.MutableTestClock;
import com.xksystem.logistics.support.TlsTestSupport;
import com.xksystem.logistics.tms.driver.DriverExecutionRules;
import com.xksystem.logistics.tms.driver.photo.DriverPhotoStorage;
import com.xksystem.logistics.upms.UpmsAuthorization;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Actual TLS/Session/CSRF/Driver005 engine/native PostgreSQL; no Docker skip or mock success. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({D06HttpConfiguration.class, Driver005HttpConfiguration.class,
        Driver005HttpIT.Configuration.class})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class Driver005HttpIT {
    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        Driver005Database.register(registry); TlsTestSupport.register(registry);
    }
    @TestConfiguration(proxyBeanMethods = false)
    static class Configuration {
        @Bean("driver005AcceptanceClock") MutableTestClock driver005Clock() { return new MutableTestClock(); }
        @Bean @org.springframework.context.annotation.Primary
        com.xksystem.logistics.tms.DispatchEligibilityPolicy driver005LegacyCompatibilityPolicy(DataSource source) {
            Driver005Database.requireIsolated(source);
            var sql = new JdbcTemplate(source);
            return new com.xksystem.logistics.tms.DispatchEligibilityPolicy() {
                public com.xksystem.logistics.tms.PolicyMode mode() { return com.xksystem.logistics.tms.PolicyMode.SYNTHETIC_TEST_ONLY; }
                public boolean driverApproved(com.xksystem.logistics.fms.DriverQueries.Snapshot driver) {
                    return driver != null && driver.driverCode().startsWith("D06-005-") && Boolean.TRUE.equals(sql.queryForObject(
                            "SELECT EXISTS(SELECT 1 FROM driver005_harness.qualified_context WHERE driver_id=? AND driver_version=? AND legal_status='VERIFIED' AND safety_status='VERIFIED' AND qualification_status='VERIFIED')", Boolean.class, driver.id(), driver.version()));
                }
                public boolean vehicleApproved(com.xksystem.logistics.fms.VehicleQueries.Snapshot vehicle, com.xksystem.logistics.tms.ResourcePosition position) {
                    if (vehicle == null || position == null || !vehicle.plateNo().startsWith("D06-005-") || !vehicle.vehicleTypeEnabled()) return false;
                    String kind = position == com.xksystem.logistics.tms.ResourcePosition.MAIN ? "main" : position == com.xksystem.logistics.tms.ResourcePosition.TRAILER ? "trailer" : null;
                    return kind != null && Boolean.TRUE.equals(sql.queryForObject("SELECT EXISTS(SELECT 1 FROM driver005_harness.qualified_context WHERE " + kind + "_" + (kind.equals("main") ? "vehicle_id" : "id") + "=? AND " + kind + "_version=?)", Boolean.class, vehicle.id(), vehicle.version()));
                }
                public boolean combinationApproved(com.xksystem.logistics.tom.TaskQueries.Source task, com.xksystem.logistics.fms.DriverQueries.Snapshot driver,
                        com.xksystem.logistics.fms.VehicleQueries.Snapshot main, com.xksystem.logistics.fms.VehicleQueries.Snapshot trailer) {
                    return task != null && task.pickupName() != null && task.pickupName().startsWith("D06-005 ") && driverApproved(driver)
                            && vehicleApproved(main, com.xksystem.logistics.tms.ResourcePosition.MAIN) && trailer != null
                            && vehicleApproved(trailer, com.xksystem.logistics.tms.ResourcePosition.TRAILER)
                            && Boolean.TRUE.equals(sql.queryForObject("SELECT EXISTS(SELECT 1 FROM driver005_harness.qualified_context WHERE task_id=? AND source_order_version=? AND driver_id=? AND main_vehicle_id=? AND trailer_id=?)", Boolean.class,
                            task.taskId(), task.orderVersion(), driver.id(), main.id(), trailer.id()));
                }
            };
        }
    }
    @LocalServerPort int port;
    @Autowired Driver005Bridge bridge;
    @Autowired DataSource source;
    @Autowired JdbcTemplate jdbc;
    @Autowired ApplicationContext context;
    @Autowired @Qualifier("driver005AcceptanceClock") MutableTestClock clock;
    private Driver005FixtureCohort cohort;
    private final JsonMapper json = JsonMapper.builder().build();

    @BeforeEach void independentRealCohortAndCurrentServerClock() throws Exception {
        bridge.rules().setConfirmed(true); bridge.rules().setPhotoReadAllowed(true);
        bridge.rules().setVersion(Driver005SyntheticRules.VERSION); bridge.setFailureObserver(null);
        cohort = new Driver005FixtureCohort(URI.create("https://localhost:" + port), TlsTestSupport.trustedContext());
        // Real D05 assignment precedes this controlled driver clock, never a backdated acceptance.
        clock.reset(); clock.advance(Duration.between(clock.instant(), Instant.now().plusMillis(10)));
    }
    @AfterEach void closeOnlyOwnClientsAndCallbacks() throws Exception {
        bridge.setFailureObserver(null);
        if (cohort != null) cohort.close();
    }

    @Test void IT01_readDoesNotInventAcceptanceOrAnyBusinessDml() throws Exception {
        var before = state();
        JsonNode tasks = ok(cohort.driver.get(Driver005FixtureCohort.BASE));
        assertThat(tasks).hasSize(1);
        assertThat(tasks.get(0).get("assignmentId").asString()).isEqualTo(cohort.assignmentId.toString());
        JsonNode detail = ok(cohort.driver.get(cohort.path()));
        assertThat(detail.get("task").get("execution").get("phase").asString()).isEqualTo("WAITING");
        assertThat(detail.get("task").get("execution").get("acceptedAt").isNull()).isTrue();
        assertThat(detail.get("history")).isEmpty();
        assertThat(state()).isEqualTo(before);
    }

    @Test void IT02_jpegAndPngActualLifecycleSubmitsPendingWithoutReleasingAnyResource() throws Exception {
        cohort.arrive();
        var reservationBefore = reservationDigest();
        var dispatchBefore = dispatchDigest();
        JsonNode result = ok(cohort.driver.write("POST", cohort.path() + "/completion-submissions", command(1, 3), key()));
        assertThat(result.get("execution").get("phase").asString()).isEqualTo("AWAITING_COMPLETION");
        assertThat(result.get("execution").get("version").asLong()).isEqualTo(3);
        assertThat(result.get("submission").get("status").asString()).isEqualTo("PENDING_ADMIN_CONFIRMATION");
        assertThat(result.get("execution").get("submittedAt")).isEqualTo(result.get("submission").get("submittedAt"));
        assertThat(effectiveReservations()).isEqualTo(3);
        assertThat(reservationDigest()).isEqualTo(reservationBefore);
        assertThat(dispatchDigest()).isEqualTo(dispatchBefore);
        assertThat(count("tms_execution")).isZero();
        assertThat(count("tms_completion")).isZero();
        assertThat(count("tms_completion_confirmation")).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM logistics.tom_order_closure WHERE order_id=?", Long.class, cohort.orderId)).isZero();
        assertThat(count("tms_driver_submission")).isEqualTo(1);
        jdbc.query("SELECT logistics.validate_driver_submission(id) FROM logistics.tms_driver_submission WHERE assignment_id=?", rs -> {}, cohort.assignmentId);
    }

    @Test void IT03_acceptanceReceiptReplaysByteExactlyWithoutAdvancingTimeOrVersion() throws Exception {
        String key = key(); var first = cohort.driver.write("POST", cohort.path() + "/accept", command(1, 0), key);
        ok(first); var before = state(); clock.advance(Duration.ofMinutes(1));
        var replay = cohort.driver.send("POST", cohort.path() + "/accept",
                " {\"expectedExecutionVersion\":0,\"expectedGeneration\":1} ".getBytes(StandardCharsets.UTF_8), "application/json", key, cohort.driver.csrf());
        ok(replay);
        assertThat(replay.headers().firstValue("Idempotency-Replayed")).contains("true");
        assertThat(replay.body()).isEqualTo(first.body()); assertThat(state()).isEqualTo(before);
    }

    @Test void IT04_changedBodyCannotReuseAcceptanceKey() throws Exception {
        String requestKey = key(); ok(cohort.driver.write("POST", cohort.path() + "/accept", command(1, 0), requestKey));
        var before = state(); error(cohort.driver.write("POST", cohort.path() + "/accept", command(2, 0), requestKey), 409, "IDEMPOTENCY_KEY_REUSED");
        assertThat(state()).isEqualTo(before);
    }

    @Test void IT05_distinctKeyCannotCreateSecondAcceptance() throws Exception {
        cohort.accept(); var before = state();
        error(cohort.driver.write("POST", cohort.path() + "/accept", command(1, 0), key()), 409, "ALREADY_ACCEPTED");
        assertThat(state()).isEqualTo(before);
    }

    @ParameterizedTest @ValueSource(strings = {"admin", "dispatcher", "otherDriver"})
    void IT06_roleAndPhysicalDriverBindingIsolation(String actor) throws Exception {
        var client = switch (actor) { case "admin" -> cohort.admin; case "dispatcher" -> cohort.dispatcher; default -> cohort.otherDriver; };
        int status = actor.equals("otherDriver") ? 404 : 403;
        var before = state();
        error(client.get(cohort.path()), status, actor.equals("otherDriver") ? "NOT_FOUND" : "FORBIDDEN");
        error(client.write("POST", cohort.path() + "/accept", command(1, 0), key()), status, actor.equals("otherDriver") ? "NOT_FOUND" : "FORBIDDEN");
        assertThat(state()).isEqualTo(before);
    }

    @Test void IT07_anonymousAndRealCsrfFailuresDoNotWrite() throws Exception {
        var before = state();
        try (var anonymous = new Driver005HttpClient(URI.create("https://localhost:" + port), TlsTestSupport.trustedContext())) {
            error(anonymous.get(cohort.path()), 401, "UNAUTHENTICATED");
        }
        error(cohort.driver.send("POST", cohort.path() + "/accept", json.writeValueAsBytes(command(1, 0)),
                "application/json", key(), "wrong-synthetic-csrf"), 403, "CSRF_INVALID");
        assertThat(state()).isEqualTo(before);
    }

    @Test void IT08_revokedActualSessionCannotReadOrReplay() throws Exception {
        String requestKey = key(); ok(cohort.driver.write("POST", cohort.path() + "/accept", command(1, 0), requestKey));
        String csrf = cohort.driver.csrf(); var before = state();
        cohort.company(cohort.admin.write("PATCH", "/upms/accounts/" + cohort.driverAccount.id(),
                fields("version", 0, "displayName", "005合成測試帳號", "role", "DRIVER", "enabled", false), null), 200);
        error(cohort.driver.get(cohort.path()), 401, "UNAUTHENTICATED");
        var response = cohort.driver.send("POST", cohort.path() + "/accept", json.writeValueAsBytes(command(1, 0)), "application/json", requestKey, csrf);
        assertThat(response.statusCode()).isIn(401, 403); assertThat(state()).isEqualTo(before);
    }

    @Test void IT09_expiredSessionAfterLockWaitFailsBeforeAcceptance() throws Exception {
        var before = state();
        try (Connection lock = source.getConnection(); var pool = Executors.newSingleThreadExecutor()) {
            lock.setAutoCommit(false); lock.createStatement().execute("SELECT id FROM logistics.upms_lock WHERE id=1 FOR UPDATE");
            String csrf = cohort.driver.csrf();
            var pending = pool.submit(() -> cohort.driver.send("POST", cohort.path() + "/accept", json.writeValueAsBytes(command(1, 0)), "application/json", key(), csrf));
            awaitLock("upms_lock"); clock.advance(Duration.ofHours(9)); lock.commit();
            assertThat(pending.get(20, TimeUnit.SECONDS).statusCode()).isIn(401, 403);
        }
        assertThat(state()).isEqualTo(before);
    }

    @ParameterizedTest @ValueSource(strings = {"depart", "progress", "arrive", "completion-submissions"})
    void IT10_movementOrSubmissionRequiresAnAcknowledgedRun(String operation) throws Exception {
        Object body = operation.equals("depart") || operation.equals("arrive") ? selected(1, 0) : command(1, 0);
        var before = state(); error(cohort.driver.write("POST", cohort.path() + "/" + operation, body, key()), 409, "ACK_REQUIRED");
        assertThat(state()).isEqualTo(before);
    }

    @Test void IT11_missingDepartureAndArrivalPhotosBlockTransitions() throws Exception {
        cohort.accept(); var before = state();
        error(cohort.driver.write("POST", cohort.path() + "/depart", selected(1, 0), key()), 409, "EVIDENCE_REQUIRED");
        assertThat(state()).isEqualTo(before);
        UUID departure = photo(cohort.upload("DEPARTURE", 0, png(0xff112233), "image/png", key()));
        ok(cohort.driver.write("POST", cohort.path() + "/depart", selected(1, 0, departure), key()));
        ok(cohort.driver.write("POST", cohort.path() + "/progress", command(1, 1), key()));
        before = state(); error(cohort.driver.write("POST", cohort.path() + "/arrive", selected(1, 2), key()), 409, "EVIDENCE_REQUIRED");
        assertThat(state()).isEqualTo(before);
    }

    @Test void IT12_invalidStateAndExecutionVersionDoNotModifyRun() throws Exception {
        cohort.accept(); var before = state();
        error(cohort.driver.write("POST", cohort.path() + "/arrive", selected(1, 0), key()), 409, "INVALID_STATE");
        error(cohort.driver.write("POST", cohort.path() + "/progress", command(1, 0), key()), 409, "INVALID_STATE");
        error(cohort.driver.write("POST", cohort.path() + "/depart", selected(1, 1), key()), 409, "VERSION_CONFLICT");
        assertThat(state()).isEqualTo(before);
    }

    @Test void IT13_generationMismatchCannotClaimProtocol() throws Exception {
        var before = state(); error(cohort.driver.write("POST", cohort.path() + "/accept", command(0, 0), key()), 409, "GENERATION_CONFLICT");
        assertThat(state()).isEqualTo(before);
    }

    @Test void IT14_waitingAcceptanceDoesNotPreventLegitimateD05RevocationButOldDriverBecomesInaccessible() throws Exception {
        cohort.accept(); cohort.upload("DEPARTURE", 0, png(0xff345678), "image/png", key());
        var beforePhotos = count("tms_driver_photo");
        cohort.company(cohort.dispatcher.write("POST", "/api/v2/tms/dispatches/" + cohort.assignmentId + "/revoke",
                fields("expectedGeneration", 1, "reason", "005 synthetic waiting cancellation"), key()), 200);
        assertThat(effectiveReservations()).isZero();
        error(cohort.driver.get(cohort.path()), 404, "NOT_FOUND");
        assertThat(count("tms_driver_photo")).isEqualTo(beforePhotos);
        assertThat(bridge.engine().inspectOrphans()).noneMatch(value -> value.disposition().equals("QUARANTINED_PRESERVED")
                && jdbc.queryForObject("SELECT count(*) FROM logistics.tms_driver_photo WHERE object_id=?", Long.class, value.objectId()) > 0);
    }

    @Test void IT15_started005RunCannotBeRevokedOrReleasedByLegacyCompletion() throws Exception {
        departed(); var before = state(); var reservations = reservationDigest();
        var response = cohort.dispatcher.write("POST", "/api/v2/tms/dispatches/" + cohort.assignmentId + "/revoke",
                fields("expectedGeneration", 1, "reason", "005 synthetic illegal started cancellation"), key());
        assertThat(response.statusCode()).isEqualTo(409);
        error(cohort.driver.write("POST", "/tms/my-tasks/" + cohort.assignmentId + "/complete",
                fields("expectedVersion", 1, "evidenceIds", List.of(), "confirmSafeRelease", true), key()), 404, null);
        assertThat(state()).isEqualTo(before); assertThat(reservationDigest()).isEqualTo(reservations);
        assertThat(effectiveReservations()).isEqualTo(3);
    }

    @Test void IT16_privateReadVerifiesExactHashMimeAndDeniesAnotherDriver() throws Exception {
        cohort.accept(); byte[] bytes = jpeg(0xff778899); JsonNode uploaded = cohort.upload("DEPARTURE", 0, bytes, "image/jpeg", key());
        UUID photo = photo(uploaded); String path = cohort.path() + "/photos/" + photo + "/content";
        var response = cohort.driver.binary(path); assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).containsExactly(bytes);
        assertThat(response.headers().firstValue("Content-Type")).contains("image/jpeg");
        assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("private", "no-store");
        assertThat(response.headers().firstValue("X-Content-Type-Options")).contains("nosniff");
        assertThat(cohort.otherDriver.binary(path).statusCode()).isEqualTo(404);
        assertThat(uploaded.get("photo").get("sha256").asString()).isEqualTo(sha(bytes));
    }

    @Test void IT17_readPermissionUnconfirmedDoesNotBecomeAnImplicitPhotoGrant() throws Exception {
        cohort.accept(); UUID photo = photo(cohort.upload("DEPARTURE", 0, png(0xffabcdef), "image/png", key()));
        bridge.rules().setPhotoReadAllowed(false); var before = state();
        error(cohort.driver.get(cohort.path() + "/photos/" + photo + "/content"), 409, "POLICY_NOT_CONFIRMED");
        assertThat(ok(cohort.driver.get(cohort.path())).get("photos")).isEmpty(); assertThat(state()).isEqualTo(before);
    }

    @Test void IT18_privateObjectTamperingIsDetectedWithoutChangingOriginalMetadata() throws Exception {
        cohort.accept(); JsonNode result = cohort.upload("DEPARTURE", 0, png(0xff123456), "image/png", key()); UUID photo = photo(result);
        var row = jdbc.queryForMap("SELECT object_id,sha256,byte_size FROM logistics.tms_driver_photo WHERE id=?", photo);
        var object = new DriverPhotoStorage.ObjectRef((UUID) row.get("object_id"), row.get("sha256").toString(), ((Number) row.get("byte_size")).longValue());
        var before = state(); bridge.storage().corruptOwnedFixture(object, new byte[] {1, 2, 3});
        error(cohort.driver.get(cohort.path() + "/photos/" + photo + "/content"), 409, "PHOTO_INTEGRITY_FAILURE");
        assertThat(state()).isEqualTo(before);
    }

    @Test void IT19_fivePhotoLimitIsAtomicButSuccessfulUploadReplayStillWorksAtLimit() throws Exception {
        cohort.accept(); String firstKey = key(); byte[] firstBytes = png(0xff010203);
        var first = cohort.driver.upload(cohort.uploadPath("DEPARTURE", 0), firstBytes, "image/png", firstKey); ok(first);
        for (int i = 1; i < 5; i++) cohort.upload("DEPARTURE", 0, png(0xff010203 + i), "image/png", key());
        var before = state();
        error(cohort.driver.upload(cohort.uploadPath("DEPARTURE", 0), png(0xff445566), "image/png", key()), 409, "PHOTO_LIMIT");
        var replay = cohort.driver.upload(cohort.uploadPath("DEPARTURE", 0), firstBytes, "image/png", firstKey);
        ok(replay); assertThat(replay.body()).isEqualTo(first.body()); assertThat(state()).isEqualTo(before);
    }

    @ParameterizedTest @ValueSource(strings = {"mislabeled", "trailing", "truncated", "oversize", "wrong-side", "wrong-purpose"})
    void IT20_badActualPhotoContentCannotReachDurableMetadata(String fault) throws Exception {
        cohort.accept(); byte[] bytes = png(0xff112244); String media = "image/png", path = cohort.uploadPath("DEPARTURE", 0);
        switch (fault) {
            case "mislabeled" -> media = "image/jpeg";
            case "trailing" -> bytes = java.util.Arrays.copyOf(bytes, bytes.length + 1);
            case "truncated" -> bytes = java.util.Arrays.copyOf(bytes, bytes.length - 2);
            case "oversize" -> bytes = new byte[5 * 1024 * 1024 + 1];
            case "wrong-side" -> { var image = new java.awt.image.BufferedImage(4097, 1, java.awt.image.BufferedImage.TYPE_INT_RGB); var out = new java.io.ByteArrayOutputStream(); javax.imageio.ImageIO.write(image, "png", out); bytes = out.toByteArray(); }
            case "wrong-purpose" -> path = cohort.uploadPath("ARRIVAL", 0);
            default -> throw new AssertionError();
        }
        var before = state(); var response = cohort.driver.upload(path, bytes, media, key());
        assertThat(response.statusCode()).isIn(409, 422); assertThat(state()).isEqualTo(before);
    }

    @Test void IT21_chunkedOversizedBodyIsBoundedWithoutTrustingContentLength() throws Exception {
        cohort.accept(); var before = state();
        var response = cohort.driver.chunked(cohort.uploadPath("DEPARTURE", 0), new ByteArrayInputStream(new byte[5 * 1024 * 1024 + 1]), "image/png", key());
        assertThat(response.statusCode()).isEqualTo(422); assertThat(state()).isEqualTo(before);
    }

    @Test void IT22_departureEvidenceCannotBeReusedForArrivalOrAnotherAssignment() throws Exception {
        cohort.accept(); UUID departure = photo(cohort.upload("DEPARTURE", 0, png(0xff314159), "image/png", key()));
        try (var other = new Driver005FixtureCohort(URI.create("https://localhost:" + port), TlsTestSupport.trustedContext())) {
            advanceClockTo(Instant.now().plusMillis(10));
            String oldAcceptKey = key();
            ok(other.driver.write("POST", other.path() + "/accept", command(1, 0), oldAcceptKey));
            UUID foreign = photo(other.upload("DEPARTURE", 0, png(0xff271828), "image/png", key()));
            var beforeForeign = state();
            error(cohort.driver.write("POST", cohort.path() + "/depart", selected(1, 0, foreign), key()), 409, "EVIDENCE_INVALID");
            assertThat(state()).isEqualTo(beforeForeign);
            var reassigned = other.company(other.dispatcher.write("POST", "/api/v2/tms/dispatches/" + other.assignmentId + "/reassign",
                    fields("expectedGeneration", 1, "driverId", other.driverId.toString(), "mainVehicleId", other.alternativeMainId.toString(),
                            "trailerId", other.trailerId.toString(), "policyVersion", "SYNTHETIC_D06_V1", "approvalId", null,
                            "reason", "005 synthetic new generation evidence isolation"), key()), 200);
            UUID replacement = UUID.fromString(reassigned.get("assignmentId").asString()); other.registerQualified(replacement);
            advanceClockTo(Instant.now().plusMillis(10));
            error(other.driver.get(other.path()), 404, "NOT_FOUND");
            error(other.driver.write("POST", other.path() + "/accept", command(1, 0), oldAcceptKey), 404, "NOT_FOUND");
            String replacementPath = Driver005FixtureCohort.BASE + "/" + replacement;
            var accepted = ok(other.driver.write("POST", replacementPath + "/accept", command(2, 0), key()));
            assertThat(accepted.get("generation").asLong()).isEqualTo(2);
            var beforeStaleEvidence = state(replacement);
            error(other.driver.write("POST", replacementPath + "/depart", selected(2, 0, foreign), key()), 409, "EVIDENCE_INVALID");
            assertThat(state(replacement)).isEqualTo(beforeStaleEvidence);
        }
        ok(cohort.driver.write("POST", cohort.path() + "/depart", selected(1, 0, departure), key()));
        ok(cohort.driver.write("POST", cohort.path() + "/progress", command(1, 1), key()));
        var before = state(); error(cohort.driver.write("POST", cohort.path() + "/arrive", selected(1, 2, departure), key()), 409, "EVIDENCE_INVALID");
        assertThat(state()).isEqualTo(before);
    }

    @Test void IT23_unconfirmedQualificationAndChangedPolicyVersionFailClosed() throws Exception {
        bridge.rules().setConfirmed(false); var before = state();
        error(cohort.driver.write("POST", cohort.path() + "/accept", command(1, 0), key()), 409, "POLICY_NOT_CONFIRMED");
        assertThat(state()).isEqualTo(before); bridge.rules().setConfirmed(true); cohort.accept(); before = state();
        jdbc.update("UPDATE driver005_harness.qualified_context SET qualification_status='UNKNOWN' WHERE assignment_id=?", cohort.assignmentId);
        error(cohort.driver.write("POST", cohort.path() + "/progress", command(1, 0), key()), 409, "QUALIFICATION_NOT_CONFIRMED");
        assertThat(state()).isEqualTo(before); cohort.registerQualified(cohort.assignmentId);
        bridge.rules().setVersion("SYNTHETIC_005_CHANGED");
        error(cohort.driver.write("POST", cohort.path() + "/progress", command(1, 0), key()), 409, "POLICY_VERSION_CONFLICT");
        assertThat(state()).isEqualTo(before);
    }

    @Test void IT24_exceptionReportPreservesRawReasonAndBlocksCompletionUntilSeparateFutureResolution() throws Exception {
        cohort.arrive(); String reason = "  005 原始異常 e\u0301\n保留空白  ";
        JsonNode report = ok(cohort.driver.write("POST", cohort.path() + "/exceptions",
                fields("expectedGeneration", 1, "expectedExecutionVersion", 3, "photoIds", List.of(), "reason", reason), key()));
        assertThat(report.get("exception").get("reason").asString()).isEqualTo(reason);
        assertThat(report.get("exception").get("status").asString()).isEqualTo("OPEN");
        var before = state(); error(cohort.driver.write("POST", cohort.path() + "/completion-submissions", command(1, 3), key()), 409, "UNRESOLVED_EXCEPTIONS");
        assertThat(state()).isEqualTo(before); assertThat(count("tms_driver_submission")).isZero(); assertThat(effectiveReservations()).isEqualTo(3);
    }

    @Test void IT25_supplementHasIndependentVersionAndDoesNotEraseOrResolveOriginalException() throws Exception {
        cohort.arrive(); String originalReason = "005 原始異常不可覆寫";
        JsonNode report = ok(cohort.driver.write("POST", cohort.path() + "/exceptions",
                fields("expectedGeneration", 1, "expectedExecutionVersion", 3, "photoIds", List.of(), "reason", originalReason), key()));
        UUID exception = UUID.fromString(report.get("exception").get("id").asString()); UUID request = cohort.requestSupplement(exception);
        String uploadPath = cohort.uploadPath("EXCEPTION", 3) + "&exceptionId=" + exception + "&requestId=" + request + "&expectedCaseVersion=1";
        Instant requestAt = jdbc.queryForObject("SELECT requested_at FROM logistics.tms_driver_exception_request WHERE id=?",
                java.time.OffsetDateTime.class, request).toInstant();
        assertThat(clock.instant()).isBefore(requestAt);
        var beforeRequestClock = state(); var stagedBefore = bridge.storage().inspect().size();
        error(cohort.driver.upload(uploadPath, png(0xff778899), "image/png", key()), 409, "CLOCK_ORDER");
        error(cohort.driver.write("POST", cohort.path() + "/exception-supplements",
                fields("expectedGeneration", 1, "expectedExecutionVersion", 3, "photoIds", List.of(), "reason", "005 synthetic clock boundary",
                        "exceptionId", exception.toString(), "requestId", request.toString(), "expectedCaseVersion", 1), key()), 409, "CLOCK_ORDER");
        assertThat(state()).isEqualTo(beforeRequestClock); assertThat(bridge.storage().inspect()).hasSize(stagedBefore);
        clock.advance(Duration.between(clock.instant(), requestAt));
        var beforeWrongToken = state();
        error(cohort.driver.upload(uploadPath.replace(request.toString(), UUID.randomUUID().toString()), png(0xff778899), "image/png", key()), 409, "INVALID_REQUEST_STATE");
        error(cohort.driver.upload(uploadPath.replace("expectedCaseVersion=1", "expectedCaseVersion=0"), png(0xff778899), "image/png", key()), 409, "CASE_VERSION_CONFLICT");
        error(cohort.driver.write("POST", cohort.path() + "/exception-supplements",
                fields("expectedGeneration", 1, "expectedExecutionVersion", 3, "photoIds", List.of(), "reason", "005 wrong request token",
                        "exceptionId", exception.toString(), "requestId", UUID.randomUUID().toString(), "expectedCaseVersion", 1), key()), 409, "INVALID_REQUEST_STATE");
        error(cohort.driver.write("POST", cohort.path() + "/exception-supplements",
                fields("expectedGeneration", 1, "expectedExecutionVersion", 3, "photoIds", List.of(), "reason", "005 stale case token",
                        "exceptionId", exception.toString(), "requestId", request.toString(), "expectedCaseVersion", 0), key()), 409, "CASE_VERSION_CONFLICT");
        assertThat(state()).isEqualTo(beforeWrongToken); assertThat(bridge.storage().inspect()).hasSize(stagedBefore);
        UUID photo = photo(ok(cohort.driver.upload(uploadPath, png(0xff778899), "image/png", key())));
        String reason = "  005 補件原文  "; String requestKey = key();
        var body = fields("expectedGeneration", 1, "expectedExecutionVersion", 3, "photoIds", List.of(photo.toString()),
                "reason", reason, "exceptionId", exception.toString(), "requestId", request.toString(), "expectedCaseVersion", 1);
        var first = cohort.driver.write("POST", cohort.path() + "/exception-supplements", body, requestKey); JsonNode result = ok(first);
        assertThat(result.get("exception").get("version").asLong()).isEqualTo(2);
        assertThat(result.get("exception").get("status").asString()).isEqualTo("OPEN");
        assertThat(result.get("exception").get("reason").asString()).isEqualTo(originalReason);
        assertThat(result.get("exception").get("history").toString()).contains("SUPPLEMENT_REQUESTED", "SUPPLEMENT");
        var historyReasons = new ArrayList<String>();
        for (var item : result.get("exception").get("history")) historyReasons.add(item.get("reason").asString());
        assertThat(historyReasons).contains(reason);
        var before = state(); var replay = cohort.driver.write("POST", cohort.path() + "/exception-supplements", body, requestKey);
        ok(replay); assertThat(replay.body()).isEqualTo(first.body()); assertThat(state()).isEqualTo(before);
        error(cohort.driver.write("POST", cohort.path() + "/completion-submissions", command(1, 3), key()), 409, "UNRESOLVED_EXCEPTIONS");
        assertThat(effectiveReservations()).isEqualTo(3);
    }

    @Test void IT26_successfulCompletionSubmissionReplaysExactlyAndCannotBeSubmittedTwice() throws Exception {
        cohort.arrive(); String requestKey = key(); var first = cohort.driver.write("POST", cohort.path() + "/completion-submissions", command(1, 3), requestKey); ok(first);
        var before = state(); clock.advance(Duration.ofMinutes(1));
        var replay = cohort.driver.write("POST", cohort.path() + "/completion-submissions", command(1, 3), requestKey); ok(replay);
        assertThat(replay.body()).isEqualTo(first.body());
        error(cohort.driver.write("POST", cohort.path() + "/completion-submissions", command(1, 3), key()), 409, "ALREADY_SUBMITTED");
        assertThat(state()).isEqualTo(before); assertThat(effectiveReservations()).isEqualTo(3);
    }

    @Test void IT27_laterExceptionDoesNotRewriteEarlierPendingWitnessOrReleaseResources() throws Exception {
        cohort.arrive(); JsonNode submitted = ok(cohort.driver.write("POST", cohort.path() + "/completion-submissions", command(1, 3), key()));
        String witnessBefore = digest("SELECT row_to_json(x)::text FROM logistics.tms_driver_submission x WHERE assignment_id=?");
        ok(cohort.driver.write("POST", cohort.path() + "/exceptions", fields("expectedGeneration", 1,
                "expectedExecutionVersion", 3, "photoIds", List.of(), "reason", "005 new exception after pending submission"), key()));
        UUID witness = UUID.fromString(submitted.get("submission").get("id").asString());
        jdbc.execute("SELECT logistics.validate_driver_submission('" + witness + "'::uuid)");
        assertThat(digest("SELECT row_to_json(x)::text FROM logistics.tms_driver_submission x WHERE assignment_id=?")).isEqualTo(witnessBefore);
        assertThat(effectiveReservations()).isEqualTo(3); assertThat(count("tms_completion")).isZero();
    }

    @Test void IT28_actualSameKeyConcurrentRequestIsBoundedAndCreatesOneAcknowledgement() throws Exception {
        try (Connection blocker = source.getConnection(); var pool = Executors.newSingleThreadExecutor()) {
            blocker.setAutoCommit(false); blocker.createStatement().execute("SELECT id FROM logistics.upms_lock WHERE id=1 FOR UPDATE");
            String requestKey = key(), csrf = cohort.driver.csrf(); byte[] body = json.writeValueAsBytes(command(1, 0));
            var first = pool.submit(() -> cohort.driver.send("POST", cohort.path() + "/accept", body, "application/json", requestKey, csrf));
            awaitLock("upms_lock");
            error(cohort.driver.send("POST", cohort.path() + "/accept", body, "application/json", requestKey, csrf), 409, "IDEMPOTENCY_IN_PROGRESS");
            blocker.commit(); ok(first.get(20, TimeUnit.SECONDS));
        }
        assertThat(count("tms_driver_run")).isEqualTo(1); assertThat(count("tms_driver_command")).isEqualTo(1);
    }

    @Test void IT29_distinctConcurrentAcceptanceKeysCannotCreateDuplicateFacts() throws Exception {
        List<HttpResponse<String>> responses = race(() -> cohort.driver.write("POST", cohort.path() + "/accept", command(1, 0), key()),
                () -> cohort.driver.write("POST", cohort.path() + "/accept", command(1, 0), key()));
        assertThat(responses.stream().filter(r -> r.statusCode() == 200)).hasSize(1);
        assertThat(responses.stream().filter(r -> r.statusCode() == 409)).hasSize(1);
        assertThat(count("tms_driver_run")).isEqualTo(1); assertThat(count("tms_driver_event")).isEqualTo(1);
    }

    @Test void IT30_caseCreationWinsActualSharedRunLockAndBlocksConcurrentSubmission() throws Exception {
        cohort.arrive();
        try (Connection blocker = source.getConnection(); var pool = Executors.newFixedThreadPool(2)) {
            blocker.setAutoCommit(false);
            try (var statement = blocker.prepareStatement("SELECT assignment_id FROM logistics.tms_driver_run WHERE assignment_id=? FOR UPDATE")) {
                statement.setObject(1, cohort.assignmentId); statement.executeQuery().close();
            }
            var report = pool.submit(() -> cohort.driver.write("POST", cohort.path() + "/exceptions",
                    fields("expectedGeneration", 1, "expectedExecutionVersion", 3, "photoIds", List.of(), "reason", "005 concurrent report"), key()));
            awaitLock("tms_driver_run");
            var submit = pool.submit(() -> cohort.driver.write("POST", cohort.path() + "/completion-submissions", command(1, 3), key()));
            awaitLock("upms_lock"); blocker.commit(); ok(report.get(20, TimeUnit.SECONDS));
            error(submit.get(20, TimeUnit.SECONDS), 409, "UNRESOLVED_EXCEPTIONS");
        }
        assertThat(count("tms_driver_submission")).isZero(); assertThat(effectiveReservations()).isEqualTo(3);
    }

    @Test void IT31_lateSqlFailureRollsBackAllDatabaseFactsButRetainsAndQuarantinesExternalObject() throws Exception {
        cohort.accept(); var before = state(); var objectsBefore = bridge.storage().inspect().stream().map(value -> value.object().objectId()).toList();
        var observed = new AtomicReference<Throwable>(); bridge.setFailureObserver(observed::set);
        lateFailure("tms_driver_command");
        String requestKey = key(); byte[] bytes = png(0xff0099cc);
        try { error(cohort.driver.upload(cohort.uploadPath("DEPARTURE", 0), bytes, "image/png", requestKey), 500, "WRITE_FAILED"); }
        finally { dropLateFailure("tms_driver_command"); }
        assertSqlState(observed.get(), "23514"); assertThat(state()).isEqualTo(before);
        var newObjects = bridge.storage().inspect().stream().filter(value -> !objectsBefore.contains(value.object().objectId())).toList();
        assertThat(newObjects).hasSize(1); UUID object = newObjects.getFirst().object().objectId();
        assertThat(bridge.engine().inspectOrphans().stream().filter(value -> value.objectId().equals(object)).toList())
                .singleElement().satisfies(value -> assertThat(value.disposition()).isEqualTo("QUARANTINED_PRESERVED"));
        assertThat(bridge.storage().inspect().stream().filter(value -> value.object().objectId().equals(object)).findFirst().orElseThrow().quarantined()).isTrue();
        JsonNode retried = ok(cohort.driver.upload(cohort.uploadPath("DEPARTURE", 0), bytes, "image/png", requestKey));
        UUID photo = photo(retried);
        assertThat(jdbc.queryForObject("SELECT object_id FROM logistics.tms_driver_photo WHERE id=?", UUID.class, photo)).isEqualTo(object);
        assertThat(cohort.driver.binary(cohort.path() + "/photos/" + photo + "/content").body()).containsExactly(bytes);
        assertThat(bridge.storage().inspect().stream().filter(value -> !objectsBefore.contains(value.object().objectId()))).hasSize(1);
    }

    @Test void IT32_outerRollbackRemovesAcknowledgementAndEveryReceipt() throws Exception {
        var before = state();
        var tx = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        // Direct invocation uses a real stored account and an explicitly registered isolated servlet session.
        var principal = new com.xksystem.logistics.upms.security.SessionPrincipal(cohort.driverAccount.id(), 0, clock.instant(), clock.instant());
        var session = new org.springframework.mock.web.MockHttpSession();
        session.setAttribute(com.xksystem.logistics.upms.security.UpmsSessions.AUTH, principal);
        context.getBean(com.xksystem.logistics.upms.security.UpmsSessions.class).register(principal.id(), session);
        tx.executeWithoutResult(status -> {
            bridge.engine().write(principal, cohort.assignmentId, json.writeValueAsBytes(command(1, 0)), key(),
                    com.xksystem.logistics.tms.driver.DriverExecutionDtos.Action.ACK, session);
            status.setRollbackOnly();
        });
        assertThat(state()).isEqualTo(before);
    }

    @ParameterizedTest @ValueSource(strings = {"tms_driver_command", "tms_driver_event", "tms_driver_photo", "tms_driver_submission"})
    void IT33_originalEvidenceAndReceiptsCannotBeUpdatedOrDeleted(String table) throws Exception {
        cohort.arrive(); ok(cohort.driver.write("POST", cohort.path() + "/completion-submissions", command(1, 3), key()));
        var before = state();
        assertThatThrownBy(() -> jdbc.update("DELETE FROM logistics." + table + " WHERE assignment_id=?", cohort.assignmentId)).satisfies(failure -> assertSqlState(failure, "23503"));
        assertThatThrownBy(() -> jdbc.update("UPDATE logistics." + table + " SET assignment_id=assignment_id WHERE assignment_id=?", cohort.assignmentId)).satisfies(failure -> assertSqlState(failure, "23503"));
        assertThat(state()).isEqualTo(before);
    }

    @Test void IT34_new005OwnerCannotBeStartedThroughLegacyV1EvenWithPositiveLegacyPolicy() throws Exception {
        cohort.accept(); var before = state();
        var response = cohort.driver.write("POST", "/tms/my-tasks/" + cohort.assignmentId + "/depart", fields("expectedVersion", 0), key());
        assertThat(response.statusCode()).isEqualTo(404); assertThat(state()).isEqualTo(before); assertThat(count("tms_execution")).isZero();
        assertThatThrownBy(() -> jdbc.update("INSERT INTO logistics.tms_execution(assignment_id,phase,version,departed_at,updated_at) VALUES (?,'DEPARTED',1,clock_timestamp(),clock_timestamp())", cohort.assignmentId))
                .satisfies(failure -> assertSqlState(failure, "23503"));
    }

    @Test void IT35_existingLegacyDepartureAndOriginalReceiptReplayArePreservedAndCannotBeClaimedBy005() throws Exception {
        String requestKey = key(); var first = cohort.driver.write("POST", "/tms/my-tasks/" + cohort.assignmentId + "/depart", fields("expectedVersion", 0), requestKey);
        assertThat(first.statusCode()).isEqualTo(200);
        var replay = cohort.driver.write("POST", "/tms/my-tasks/" + cohort.assignmentId + "/depart", fields("expectedVersion", 0), requestKey);
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(json.readTree(replay.body()).get("data")).isEqualTo(json.readTree(first.body()).get("data"));
        assertThat(jdbc.queryForObject("SELECT protocol FROM logistics.tms_execution_protocol WHERE assignment_id=?", String.class, cohort.assignmentId)).isEqualTo("LEGACY_V1");
        error(cohort.driver.write("POST", cohort.path() + "/accept", command(1, 0), key()), 404, "NOT_FOUND");
        assertThat(count("tms_driver_run")).isZero();
    }

    @Test void IT36_staleRepeatableReadRevocationCannotMissConcurrent005Departure() throws Exception {
        try (Connection stale = source.getConnection()) {
            stale.setAutoCommit(false); stale.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            try (var select = stale.prepareStatement("SELECT count(*) FROM logistics.tms_driver_run WHERE assignment_id=?")) {
                select.setObject(1, cohort.assignmentId); var result = select.executeQuery(); result.next(); assertThat(result.getLong(1)).isZero(); result.close();
            }
            departed();
            assertThatThrownBy(() -> {
                try (var update = stale.prepareStatement("UPDATE logistics.tms_assignment SET status='REVOKED',version=1,ended_generation=2,ended_by=?,ended_at=clock_timestamp(),end_reason='005 stale RR test' WHERE id=?")) {
                    update.setObject(1, cohort.dispatcherAccount.id()); update.setObject(2, cohort.assignmentId); update.executeUpdate(); stale.commit();
                }
            }).satisfies(failure -> assertSqlState(failure, "40001"));
            stale.rollback();
        }
        assertThat(effectiveReservations()).isEqualTo(3); assertThat(count("tms_completion")).isZero();
    }

    @Test void IT37_sessionLogoutBlocksLaterPrivateReadWithoutRevokingAnotherSession() throws Exception {
        cohort.accept();
        try (var second = new Driver005HttpClient(URI.create("https://localhost:" + port), TlsTestSupport.trustedContext())) {
            cohort.company(second.write("POST", "/auth/login", fields("username", cohort.driverAccount.username(), "password", cohort.driverAccount.password()), null), 200);
            cohort.company(cohort.driver.write("POST", "/auth/logout", fields(), null), 200);
            error(cohort.driver.get(cohort.path()), 401, "UNAUTHENTICATED"); ok(second.get(cohort.path()));
        }
    }

    @Test void IT38_orphanInspectionCannotQuarantineAnExternalObjectWhoseUploadTransactionIsStillInFlight() throws Exception {
        cohort.accept(); var objectsBefore = bridge.storage().inspect().stream().map(value -> value.object().objectId()).toList();
        jdbc.execute("CREATE FUNCTION logistics.driver005_it_inflight() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN PERFORM pg_advisory_xact_lock(500500038); RETURN NEW; END $$");
        jdbc.execute("CREATE TRIGGER driver005_it_inflight BEFORE INSERT ON logistics.tms_driver_photo FOR EACH ROW EXECUTE FUNCTION logistics.driver005_it_inflight()");
        try (Connection blocker = source.getConnection(); var pool = Executors.newSingleThreadExecutor()) {
            blocker.setAutoCommit(false); blocker.createStatement().execute("SELECT pg_advisory_xact_lock(500500038)");
            var pending = pool.submit(() -> cohort.driver.upload(cohort.uploadPath("DEPARTURE", 0), png(0xff5577bb), "image/png", key()));
            awaitLock("tms_driver_photo");
            var objects = bridge.storage().inspect().stream().filter(value -> !objectsBefore.contains(value.object().objectId())).toList();
            assertThat(objects).hasSize(1); UUID id = objects.getFirst().object().objectId();
            assertThat(bridge.engine().inspectOrphans().stream().filter(value -> value.objectId().equals(id)).toList()).singleElement()
                    .satisfies(value -> assertThat(value.disposition()).isEqualTo("IN_FLIGHT_NOT_QUARANTINED"));
            assertThat(bridge.storage().inspect().stream().filter(value -> value.object().objectId().equals(id)).findFirst().orElseThrow().quarantined()).isFalse();
            blocker.commit(); UUID photo = photo(ok(pending.get(20, TimeUnit.SECONDS)));
            assertThat(bridge.engine().inspectOrphans()).noneMatch(value -> value.objectId().equals(id));
            assertThat(cohort.driver.binary(cohort.path() + "/photos/" + photo + "/content").statusCode()).isEqualTo(200);
        } finally {
            jdbc.execute("DROP TRIGGER driver005_it_inflight ON logistics.tms_driver_photo"); jdbc.execute("DROP FUNCTION logistics.driver005_it_inflight()");
        }
    }

    @Test void IT39_simultaneousLegacyAnd005FirstWritesHaveOneProtocolOwnerAndNeverMixRows() throws Exception {
        var responses = race(() -> cohort.driver.write("POST", cohort.path() + "/accept", command(1, 0), key()),
                () -> cohort.driver.write("POST", "/tms/my-tasks/" + cohort.assignmentId + "/depart", fields("expectedVersion", 0), key()));
        assertThat(responses.stream().filter(value -> value.statusCode() == 200)).hasSize(1);
        assertThat(responses.stream().filter(value -> value.statusCode() == 404)).hasSize(1);
        String owner = jdbc.queryForObject("SELECT protocol FROM logistics.tms_execution_protocol WHERE assignment_id=?", String.class, cohort.assignmentId);
        assertThat(count("tms_execution")).isEqualTo(owner.equals("LEGACY_V1") ? 1 : 0);
        assertThat(count("tms_driver_run")).isEqualTo(owner.equals("DRIVER_005") ? 1 : 0);
        assertThat(effectiveReservations()).isEqualTo(3);
    }

    @Test void IT40_serverClockBeforeRealAssignmentCannotCreateAcknowledgeOrProtocolFacts() throws Exception {
        var before = state(); clock.reset();
        error(cohort.driver.write("POST", cohort.path() + "/accept", command(1, 0), key()), 409, "CLOCK_ORDER");
        assertThat(state()).isEqualTo(before);
    }

    @Test void IT41_lateSqlFailureRollsBackPendingSubmissionWitnessReceiptEventAndEveryJunction() throws Exception {
        cohort.arrive(); var before = state(); var failure = new AtomicReference<Throwable>(); bridge.setFailureObserver(failure::set);
        lateFailure("tms_driver_command"); String requestKey = key();
        try { error(cohort.driver.write("POST", cohort.path() + "/completion-submissions", command(1, 3), requestKey), 500, "WRITE_FAILED"); }
        finally { dropLateFailure("tms_driver_command"); }
        assertSqlState(failure.get(), "23514"); assertThat(state()).isEqualTo(before);
        assertThat(count("tms_driver_submission")).isZero(); assertThat(effectiveReservations()).isEqualTo(3);
        ok(cohort.driver.write("POST", cohort.path() + "/completion-submissions", command(1, 3), requestKey));
        assertThat(count("tms_driver_submission")).isEqualTo(1); assertThat(effectiveReservations()).isEqualTo(3);
    }

    @Test void IT42_lateSqlFailureRollsBackSupplementCaseVersionHistorySelectionAndReceipt() throws Exception {
        cohort.arrive(); var report = ok(cohort.driver.write("POST", cohort.path() + "/exceptions",
                fields("expectedGeneration", 1, "expectedExecutionVersion", 3, "photoIds", List.of(), "reason", "005 rollback supplement original"), key()));
        UUID exception = UUID.fromString(report.get("exception").get("id").asString()); UUID request = cohort.requestSupplement(exception);
        advanceClockTo(jdbc.queryForObject("SELECT requested_at FROM logistics.tms_driver_exception_request WHERE id=?", java.time.OffsetDateTime.class, request).toInstant());
        UUID photo = photo(ok(cohort.driver.upload(cohort.uploadPath("EXCEPTION", 3) + "&exceptionId=" + exception + "&requestId=" + request + "&expectedCaseVersion=1",
                png(0xffab9821), "image/png", key())));
        var body = fields("expectedGeneration", 1, "expectedExecutionVersion", 3, "photoIds", List.of(photo.toString()),
                "reason", "005 transactional supplement", "exceptionId", exception.toString(), "requestId", request.toString(), "expectedCaseVersion", 1);
        var before = state(); var failure = new AtomicReference<Throwable>(); bridge.setFailureObserver(failure::set); String requestKey = key();
        lateFailure("tms_driver_command");
        try { error(cohort.driver.write("POST", cohort.path() + "/exception-supplements", body, requestKey), 500, "WRITE_FAILED"); }
        finally { dropLateFailure("tms_driver_command"); }
        assertSqlState(failure.get(), "23514"); assertThat(state()).isEqualTo(before);
        assertThat(jdbc.queryForMap("SELECT status,version,active_request_id FROM logistics.tms_driver_exception WHERE id=?", exception))
                .containsEntry("status", "NEEDS_SUPPLEMENT").containsEntry("version", 1L).containsEntry("active_request_id", request);
        var retried = ok(cohort.driver.write("POST", cohort.path() + "/exception-supplements", body, requestKey));
        assertThat(retried.get("exception").get("version").asLong()).isEqualTo(2);
        assertThat(retried.get("exception").get("status").asString()).isEqualTo("OPEN");
        error(cohort.driver.write("POST", cohort.path() + "/completion-submissions", command(1, 3), key()), 409, "UNRESOLVED_EXCEPTIONS");
        assertThat(effectiveReservations()).isEqualTo(3);
    }

    @Test void IT43_distinctConcurrentCompletionSubmissionsCreateOnlyOnePendingWitnessAndNoResourceRelease() throws Exception {
        cohort.arrive(); var reservations = reservationDigest();
        var responses = race(() -> cohort.driver.write("POST", cohort.path() + "/completion-submissions", command(1, 3), key()),
                () -> cohort.driver.write("POST", cohort.path() + "/completion-submissions", command(1, 3), key()));
        assertThat(responses.stream().filter(value -> value.statusCode() == 200)).hasSize(1);
        assertThat(responses.stream().filter(value -> value.statusCode() == 409)).hasSize(1);
        assertThat(count("tms_driver_submission")).isEqualTo(1); assertThat(effectiveReservations()).isEqualTo(3);
        assertThat(reservationDigest()).isEqualTo(reservations); assertThat(count("tms_completion")).isZero();
    }

    private void departed() throws Exception {
        cohort.accept(); UUID photo = photo(cohort.upload("DEPARTURE", 0, png(0xffaabbcc), "image/png", key()));
        ok(cohort.driver.write("POST", cohort.path() + "/depart", selected(1, 0, photo), key()));
    }
    private JsonNode ok(HttpResponse<String> response) {
        JsonNode data = cohort.driver(response, 200);
        assertThat(json.readTree(response.body()).get("code").asString()).isEqualTo("0000"); return data;
    }
    private void error(HttpResponse<String> response, int expectedStatus, String reason) {
        assertThat(response.statusCode()).as("005 HTTP error status").isEqualTo(expectedStatus);
        if (response.body().contains("\"protocol\":\"NON_FORMAL_005\"")) {
            var data = cohort.driver(response, expectedStatus);
            if (reason != null) assertThat(data.get("reason").asString()).isEqualTo(reason);
        } else if (reason != null && expectedStatus != 401 && expectedStatus != 403 && expectedStatus != 404) {
            throw new AssertionError("Unexpected non005 error protocol");
        }
    }
    private static UUID photo(JsonNode result) { return UUID.fromString(result.get("photo").get("id").asString()); }
    private long count(String table) { return jdbc.queryForObject("SELECT count(*) FROM logistics." + table + " WHERE assignment_id=?", Long.class, cohort.assignmentId); }
    private long effectiveReservations() { return jdbc.queryForObject("SELECT count(*) FROM logistics.tms_resource_reservation WHERE assignment_id=? AND released_at IS NULL AND completion_id IS NULL", Long.class, cohort.assignmentId); }
    private String reservationDigest() { return digest("SELECT row_to_json(x)::text FROM logistics.tms_resource_reservation x WHERE assignment_id=? ORDER BY id"); }
    private String dispatchDigest() { return digest("SELECT row_to_json(x)::text FROM logistics.tms_assignment x WHERE id=?"); }
    private String digest(String sql) { return digest(sql, cohort.assignmentId); }
    private String digest(String sql, UUID assignment) { return sha(String.join("\n", jdbc.queryForList(sql, String.class, assignment)).getBytes(StandardCharsets.UTF_8)); }
    private Map<String, String> state() { return state(cohort.assignmentId); }
    private Map<String, String> state(UUID assignment) {
        var result = new LinkedHashMap<String, String>();
        for (String table : List.of("tms_execution_protocol", "tms_driver_run", "tms_driver_command", "tms_driver_event", "tms_driver_photo", "tms_driver_exception", "tms_driver_exception_request", "tms_driver_submission")) {
            result.put(table, digest("SELECT row_to_json(x)::text FROM logistics." + table + " x WHERE assignment_id=? ORDER BY row_to_json(x)::text", assignment));
        }
        result.put("event_photo", digest("SELECT row_to_json(x)::text FROM logistics.tms_driver_event_photo x JOIN logistics.tms_driver_event e ON e.id=x.event_id WHERE e.assignment_id=? ORDER BY row_to_json(x)::text", assignment));
        result.put("exception_event", digest("SELECT row_to_json(x)::text FROM logistics.tms_driver_exception_event x JOIN logistics.tms_driver_exception e ON e.id=x.exception_id WHERE e.assignment_id=? ORDER BY row_to_json(x)::text", assignment));
        result.put("reservation", digest("SELECT row_to_json(x)::text FROM logistics.tms_resource_reservation x WHERE assignment_id=? ORDER BY id", assignment));
        result.put("assignment", digest("SELECT row_to_json(x)::text FROM logistics.tms_assignment x WHERE id=?", assignment)); return result;
    }
    private void advanceClockTo(Instant target) { if (clock.instant().isBefore(target)) clock.advance(Duration.between(clock.instant(), target)); }
    private void lateFailure(String table) {
        jdbc.execute("CREATE FUNCTION logistics.driver005_it_late_failure() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.assignment_id='" + cohort.assignmentId + "'::uuid THEN RAISE EXCEPTION 'DRIVER005_ACTUAL_LATE_SQL_FAILURE' USING ERRCODE='23514'; END IF; RETURN NEW; END $$");
        jdbc.execute("CREATE CONSTRAINT TRIGGER driver005_it_late_failure AFTER INSERT ON logistics." + table
                + " DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION logistics.driver005_it_late_failure()");
    }
    private void dropLateFailure(String table) {
        jdbc.execute("DROP TRIGGER driver005_it_late_failure ON logistics." + table); jdbc.execute("DROP FUNCTION logistics.driver005_it_late_failure()");
    }
    private void awaitLock(String fragment) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        try (Connection observer = source.getConnection(); var query = observer.prepareStatement("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock' AND query ILIKE ?")) {
            query.setString(1, "%" + fragment + "%"); query.setQueryTimeout(2);
            while (System.nanoTime() < deadline) {
                try (var result = query.executeQuery()) { result.next(); if (result.getLong(1) > 0) return; }
                Thread.sleep(20);
            }
        }
        throw new AssertionError("Expected actual005 PostgreSQL lock wait for " + fragment);
    }
    private static void assertSqlState(Throwable failure, String expected) {
        Throwable cursor = failure; while (cursor != null && !(cursor instanceof SQLException)) cursor = cursor.getCause();
        assertThat(cursor).isInstanceOf(SQLException.class); assertThat(((SQLException) cursor).getSQLState()).isEqualTo(expected);
    }
    private List<HttpResponse<String>> race(Call a, Call b) throws Exception {
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> { if (!start.await(10, TimeUnit.SECONDS)) throw new AssertionError(); return a.run(); });
            var second = pool.submit(() -> { if (!start.await(10, TimeUnit.SECONDS)) throw new AssertionError(); return b.run(); });
            start.countDown(); return List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));
        }
    }
    @FunctionalInterface interface Call { HttpResponse<String> run() throws Exception; }
    private static String sha(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
