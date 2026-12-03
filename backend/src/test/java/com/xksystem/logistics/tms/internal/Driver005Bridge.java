package com.xksystem.logistics.tms.internal;

import com.xksystem.logistics.fms.DriverQueries;
import com.xksystem.logistics.fms.VehicleQueries;
import com.xksystem.logistics.support.Driver005FileStorage;
import com.xksystem.logistics.tms.driver.DriverExecutionDtos;
import com.xksystem.logistics.tms.driver.DriverExecutionDtos.Action;
import com.xksystem.logistics.tom.TaskQueries;
import com.xksystem.logistics.upms.UpmsAuthorization;
import com.xksystem.logistics.upms.security.SessionPrincipal;
import jakarta.servlet.http.HttpSession;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** Explicit test-only adapter. No bean, controller or normal activation switch imports it. */
public final class Driver005Bridge {
    public static final String PROTOCOL = "NON_FORMAL_005";
    public record Reply(int status, String body, boolean replayed) {}
    private final DriverExecutionService engine;
    private final Driver005SyntheticRules rules;
    private final Driver005FileStorage storage;
    private final JsonMapper json;
    private final Clock clock;
    private final AtomicReference<Consumer<Throwable>> failureObserver = new AtomicReference<>();

    public static Driver005Bridge create(ApplicationContext context) {
        Clock clock = context.containsBean("driver005AcceptanceClock")
                ? context.getBean("driver005AcceptanceClock", Clock.class) : Clock.systemUTC();
        return create(context, clock);
    }
    public static Driver005Bridge create(ApplicationContext context, Clock clock) {
        String value = System.getenv("LG_005_OBJECT_ROOT");
        if (value == null || value.isBlank()) throw new IllegalStateException("Explicit005 private object root required");
        JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
        var manager = context.getBean(PlatformTransactionManager.class);
        var rules = new Driver005SyntheticRules(jdbc, context.getBean(TmsStore.class),
                context.getBean(DriverQueries.class), context.getBean(VehicleQueries.class),
                context.getBean(TaskQueries.class), new TransactionTemplate(manager), clock);
        var storage = Driver005FileStorage.create(Objects.requireNonNull(jdbc.getDataSource()), Path.of(value), clock);
        var json = context.getBean(JsonMapper.class);
        var engine = new DriverExecutionService(jdbc, manager, context.getBean(ExecutionService.class),
                context.getBean(UpmsAuthorization.class), context.getBean(DriverQueries.class),
                context.getBean(VehicleQueries.class), context.getBean(TaskQueries.class), context.getBean(TmsStore.class),
                rules, storage, clock, json);
        return new Driver005Bridge(engine, rules, storage, json, clock);
    }
    private Driver005Bridge(DriverExecutionService engine, Driver005SyntheticRules rules,
            Driver005FileStorage storage, JsonMapper json, Clock clock) {
        this.engine = engine; this.rules = rules; this.storage = storage; this.json = json; this.clock = clock;
    }
    public DriverExecutionService engine() { return engine; }
    public Driver005SyntheticRules rules() { return rules; }
    public Driver005FileStorage storage() { return storage; }
    public void setFailureObserver(Consumer<Throwable> observer) { failureObserver.set(observer); }
    public void observeFailure(Throwable failure) {
        var observer = failureObserver.getAndSet(null); if (observer != null) observer.accept(failure);
    }
    public Reply tasks(SessionPrincipal principal, HttpSession session) {
        return new Reply(200, envelope(json.writeValueAsString(engine.tasks(principal, session)), clock.instant()), false);
    }
    public Reply detail(SessionPrincipal principal, UUID assignment, HttpSession session) {
        return new Reply(200, envelope(json.writeValueAsString(engine.detail(principal, assignment, session)), clock.instant()), false);
    }
    public Reply write(SessionPrincipal principal, UUID assignment, byte[] raw, String key, Action action, HttpSession session) {
        return result(engine.write(principal, assignment, raw, key, action, session));
    }
    public Reply upload(SessionPrincipal principal, UUID assignment, long generation, long executionVersion,
            String purpose, UUID exceptionId, UUID requestId, Long caseVersion, String media,
            InputStream bytes, String key, HttpSession session) {
        return result(engine.upload(principal, assignment, generation, executionVersion, purpose,
                exceptionId, requestId, caseVersion, media, bytes, key, session));
    }
    public DriverExecutionDtos.ReadPhoto content(SessionPrincipal principal, UUID assignment, UUID photo, HttpSession session) {
        return engine.content(principal, assignment, photo, session);
    }
    private Reply result(DriverExecutionService.Written written) {
        var value = written.data();
        Instant occurred = value.event() != null ? value.event().occurredAt()
                : value.photo() != null ? value.photo().verifiedAt()
                : value.exception() != null ? value.exception().reportedAt()
                : value.submission() != null ? value.submission().submittedAt() : null;
        if (occurred == null) throw new IllegalStateException("Successful005 write must carry original server time");
        return new Reply(200, envelope(Objects.requireNonNull(written.originalJson()), occurred), written.replayed());
    }
    private String envelope(String rawData, Instant timestamp) {
        return "{\"protocol\":\"" + PROTOCOL + "\",\"code\":\"0000\",\"message\":\"合成驗收操作成功\",\"timestamp\":"
                + json.writeValueAsString(timestamp.toString()) + ",\"data\":" + rawData + "}";
    }
}
