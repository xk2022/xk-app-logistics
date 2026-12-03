package com.xksystem.acceptance.driver005;

import com.xksystem.logistics.tms.TmsFailure;
import com.xksystem.logistics.tms.TmsValidation;
import com.xksystem.logistics.tms.driver.DriverExecutionDtos.Action;
import com.xksystem.logistics.tms.driver.DriverExecutionFailure;
import com.xksystem.logistics.tms.driver.photo.DriverPhotoFailure;
import com.xksystem.logistics.tms.execution.ExecutionFailure;
import com.xksystem.logistics.tms.internal.Driver005Bridge;
import com.xksystem.logistics.upms.UpmsException;
import com.xksystem.logistics.upms.security.SessionPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.Authentication;
import org.springframework.util.MultiValueMap;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import tools.jackson.databind.json.JsonMapper;

/** Explicit engineering protocol outside normal scan/artifact; no production route is registered. */
@RestController
@RequestMapping(Driver005ErrorRenderer.BASE)
public final class Driver005HttpController {
    private static final Map<String, Action> ACTIONS = Map.of("accept", Action.ACK, "depart", Action.DEPART,
            "progress", Action.PROGRESS, "arrive", Action.ARRIVE, "completion-submissions", Action.SUBMIT,
            "exceptions", Action.REPORT_EXCEPTION, "exception-supplements", Action.SUPPLEMENT);
    private final Driver005Bridge bridge;
    private final JsonMapper json;
    public Driver005HttpController(Driver005Bridge bridge, JsonMapper json) { this.bridge = bridge; this.json = json; }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> tasks(Authentication auth, @RequestParam MultiValueMap<String, String> query,
            HttpServletRequest request) {
        noQuery(query); return reply(bridge.tasks(principal(auth), request.getSession(false)));
    }

    @GetMapping(value = "/{assignmentId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> detail(Authentication auth, @PathVariable String assignmentId,
            @RequestParam MultiValueMap<String, String> query, HttpServletRequest request) {
        noQuery(query); return reply(bridge.detail(principal(auth), id(assignmentId, "assignmentId"), request.getSession(false)));
    }

    @PostMapping(value = "/{assignmentId}/{operation:accept|depart|progress|arrive|completion-submissions|exceptions|exception-supplements}",
            consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> command(Authentication auth, @PathVariable String assignmentId,
            @PathVariable String operation, @RequestBody byte[] body,
            @RequestParam MultiValueMap<String, String> query, HttpServletRequest request) {
        noQuery(query);
        return reply(bridge.write(principal(auth), id(assignmentId, "assignmentId"), body, key(request),
                ACTIONS.get(operation), request.getSession(false)));
    }

    @PostMapping(value = "/{assignmentId}/photos", consumes = {"image/jpeg", "image/png"},
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> upload(Authentication auth, @PathVariable String assignmentId,
            @RequestParam MultiValueMap<String, String> query, HttpServletRequest request) throws IOException {
        Set<String> allowed = Set.of("expectedGeneration", "expectedExecutionVersion", "purpose",
                "exceptionId", "requestId", "expectedCaseVersion");
        if (!allowed.containsAll(query.keySet()) || query.values().stream().anyMatch(values -> values.size() != 1)) {
            throw DriverExecutionFailure.invalid("照片操作只接受完整且唯一的版本、用途及補件欄位");
        }
        long generation = number(required(query, "expectedGeneration"));
        long version = number(required(query, "expectedExecutionVersion"));
        String purpose = required(query, "purpose");
        UUID exception = optionalId(query, "exceptionId"), supplement = optionalId(query, "requestId");
        Long caseVersion = query.containsKey("expectedCaseVersion") ? number(required(query, "expectedCaseVersion")) : null;
        if ((exception == null || supplement == null || caseVersion == null)
                && !(exception == null && supplement == null && caseVersion == null)) {
            throw DriverExecutionFailure.invalid("補件照片必須完整指定異常、請求及版本");
        }
        return reply(bridge.upload(principal(auth), id(assignmentId, "assignmentId"), generation, version,
                purpose, exception, supplement, caseVersion, request.getContentType(), request.getInputStream(),
                key(request), request.getSession(false)));
    }

    @GetMapping("/{assignmentId}/photos/{photoId}/content")
    public ResponseEntity<byte[]> content(Authentication auth, @PathVariable String assignmentId,
            @PathVariable String photoId, @RequestParam MultiValueMap<String, String> query, HttpServletRequest request) {
        noQuery(query);
        if (request.getHeader("Range") != null) throw DriverExecutionFailure.invalid("此私有照片操作不接受部分讀取");
        var value = bridge.content(principal(auth), id(assignmentId, "assignmentId"), id(photoId, "photoId"), request.getSession(false));
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(value.metadata().contentType()))
                .header("Cache-Control", "private, no-store, max-age=0").header("Pragma", "no-cache")
                .header("X-Content-Type-Options", "nosniff")
                .header("X-Engineering-Protocol", Driver005Bridge.PROTOCOL)
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=private-evidence")
                .body(value.bytes());
    }

    @RequestMapping({"", "/{assignmentId}",
            "/{assignmentId}/{operation:accept|depart|progress|arrive|completion-submissions|exceptions|exception-supplements}",
            "/{assignmentId}/photos",
            "/{assignmentId}/photos/{photoId}/content"})
    public void unsupported(HttpServletRequest request) {
        String path = request.getServletPath();
        boolean read = path.equals(Driver005ErrorRenderer.BASE)
                || path.matches(java.util.regex.Pattern.quote(Driver005ErrorRenderer.BASE) + "/[^/]+")
                || path.endsWith("/content");
        if (!request.getMethod().equals(read ? "GET" : "POST")) {
            throw new DriverExecutionFailure(405, "METHOD_NOT_ALLOWED", "不支援此操作方法", null);
        }
        throw new DriverExecutionFailure(415, "UNSUPPORTED_MEDIA_TYPE", "請依操作提供JSON或JPEG／PNG", null);
    }

    @ExceptionHandler(DriverExecutionFailure.class)
    public ResponseEntity<String> driver(DriverExecutionFailure failure) {
        return error(failure.status(), failure.code(), failure.getMessage(), failure.currentVersion());
    }
    @ExceptionHandler(DriverPhotoFailure.class)
    public ResponseEntity<String> photo(DriverPhotoFailure failure) {
        return error(failure.status(), failure.code(), failure.getMessage(), null);
    }
    @ExceptionHandler(UpmsException.class)
    public ResponseEntity<String> account(UpmsException failure) {
        return error(failure.status(), failure.status() == 401 ? "UNAUTHENTICATED" : failure.status() == 403 ? "FORBIDDEN" : "INVALID_REQUEST",
                failure.getMessage(), null);
    }
    @ExceptionHandler(TmsFailure.class)
    public ResponseEntity<String> dispatch(TmsFailure failure) {
        return error(failure.status(), reason(failure.status(), failure.data()), failure.getMessage(), version(failure.data()));
    }
    @ExceptionHandler(ExecutionFailure.class)
    public ResponseEntity<String> execution(ExecutionFailure failure) {
        return error(failure.status(), reason(failure.status(), failure.data()), failure.getMessage(), version(failure.data()));
    }
    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
            HttpMediaTypeNotAcceptableException.class})
    public ResponseEntity<String> invalid(Exception ignored) {
        return error(400, "INVALID_REQUEST", "請依契約提供有效路徑、版本及內容", null);
    }
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<String> media(Exception ignored) { return error(415, "UNSUPPORTED_MEDIA_TYPE", "照片僅接受JPEG／PNG，命令需為JSON", null); }
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<String> method(Exception ignored) { return error(405, "METHOD_NOT_ALLOWED", "不支援此操作方法", null); }
    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<String> failed(RuntimeException failure) {
        bridge.observeFailure(failure);
        return error(500, "WRITE_FAILED", "操作未完成，請重新讀取後明確重試", null);
    }

    private ResponseEntity<String> error(int status, String reason, String message, Long version) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                .header("X-Engineering-Protocol", Driver005Bridge.PROTOCOL)
                .header("Cache-Control", "private, no-store, max-age=0").header("X-Content-Type-Options", "nosniff")
                .body(Driver005ErrorRenderer.body(json, reason, message, version));
    }
    private static ResponseEntity<String> reply(Driver005Bridge.Reply value) {
        return ResponseEntity.status(value.status()).contentType(MediaType.APPLICATION_JSON)
                .header("X-Engineering-Protocol", Driver005Bridge.PROTOCOL)
                .header("Idempotency-Replayed", Boolean.toString(value.replayed()))
                .header("Cache-Control", "private, no-store, max-age=0").header("X-Content-Type-Options", "nosniff")
                .body(value.body());
    }
    private static SessionPrincipal principal(Authentication auth) {
        if (auth == null || !(auth.getPrincipal() instanceof SessionPrincipal principal)) throw UpmsException.unauthorized();
        return principal;
    }
    private static String key(HttpServletRequest request) {
        List<String> values = Collections.list(request.getHeaders("Idempotency-Key"));
        if (values.size() != 1) throw DriverExecutionFailure.invalid("請提供單一重送識別");
        return TmsValidation.key(values.getFirst());
    }
    private static UUID id(String value, String field) { return TmsValidation.uuid(value, field); }
    private static UUID optionalId(MultiValueMap<String, String> query, String field) {
        return query.containsKey(field) ? id(required(query, field), field) : null;
    }
    private static String required(MultiValueMap<String, String> query, String name) {
        String value = query.getFirst(name);
        if (value == null || value.isEmpty()) throw DriverExecutionFailure.invalid("缺少必要的照片版本或用途欄位");
        return value;
    }
    private static long number(String value) {
        try {
            if (!value.matches("[0-9]{1,16}")) throw new NumberFormatException();
            long number = Long.parseLong(value);
            if (number > TmsValidation.MAX) throw new NumberFormatException();
            return number;
        } catch (NumberFormatException invalid) { throw DriverExecutionFailure.invalid("版本必須為安全範圍非負整數"); }
    }
    private static void noQuery(MultiValueMap<String, String> query) {
        if (!query.isEmpty()) throw DriverExecutionFailure.invalid("此操作不接受查詢參數");
    }
    private static String reason(int status, Object data) {
        if (data instanceof Map<?, ?> map && map.get("reason") instanceof String value) return value;
        return status == 404 ? "NOT_FOUND" : status == 403 ? "FORBIDDEN" : status == 401 ? "UNAUTHENTICATED" : "INVALID_REQUEST";
    }
    private static Long version(Object data) {
        if (data instanceof Map<?, ?> map && map.get("actualVersion") instanceof Number value) return value.longValue();
        return null;
    }
}
