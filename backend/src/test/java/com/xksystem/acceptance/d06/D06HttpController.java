package com.xksystem.acceptance.d06;

import com.xksystem.logistics.tms.TmsFailure;
import com.xksystem.logistics.tms.TmsValidation;
import com.xksystem.logistics.tms.internal.D06ProductionBridge;
import com.xksystem.logistics.tms.internal.ExceptionApprovalService;
import com.xksystem.logistics.tms.internal.ProductionDispatchService;
import com.xksystem.logistics.tms.production.ProductionDispatches.Action;
import com.xksystem.logistics.upms.ApiEnvelope;
import com.xksystem.logistics.upms.UpmsException;
import com.xksystem.logistics.upms.security.SessionPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.Authentication;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/** Isolated synthetic protocol bridge, deliberately outside the normal component scan. */
@RestController
@RequestMapping("/api/v2/tms")
public final class D06HttpController {
    private final D06ProductionBridge bridge;
    public D06HttpController(D06ProductionBridge bridge) { this.bridge = bridge; }

    @GetMapping(value = "/tasks/{taskId}/recommendations", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> recommendations(Authentication auth, @PathVariable String taskId,
            @RequestParam MultiValueMap<String, String> query, HttpServletRequest request) {
        if (query.keySet().stream().anyMatch(name -> !name.equals("limit"))
                || query.getOrDefault("limit", java.util.List.of()).size() > 1) {
            throw TmsFailure.invalid("query", "此操作只接受單一 limit");
        }
        String value = query.getFirst("limit");
        int limit = 20;
        if (value != null) {
            try {
                if (!value.matches("[0-9]{1,3}")) throw new NumberFormatException();
                limit = Integer.parseInt(value);
            } catch (NumberFormatException invalid) { throw TmsFailure.invalid("limit", "請提供1至100的整數"); }
        }
        return reply(bridge.recommendations(principal(auth), request.getSession(false),
                TmsValidation.uuid(taskId, "taskId"), limit));
    }

    @PostMapping(value = "/tasks/{taskId}/dispatch-exceptions", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> issue(Authentication auth, @PathVariable String taskId, @RequestBody byte[] body,
            @RequestParam MultiValueMap<String, String> query, HttpServletRequest request) {
        noQuery(query);
        return reply(bridge.issue(principal(auth), request.getSession(false), TmsValidation.uuid(taskId, "taskId"),
                body, key(request)));
    }

    @PostMapping(value = "/tasks/{taskId}/dispatch-confirmations", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> assign(Authentication auth, @PathVariable String taskId, @RequestBody byte[] body,
            @RequestParam MultiValueMap<String, String> query, HttpServletRequest request) {
        return write(auth, taskId, body, query, request, Action.ASSIGN);
    }

    @PostMapping(value = "/dispatches/{id}/reassign", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> reassign(Authentication auth, @PathVariable String id, @RequestBody byte[] body,
            @RequestParam MultiValueMap<String, String> query, HttpServletRequest request) {
        return write(auth, id, body, query, request, Action.REASSIGN);
    }

    @PostMapping(value = "/dispatches/{id}/revoke", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> revoke(Authentication auth, @PathVariable String id, @RequestBody byte[] body,
            @RequestParam MultiValueMap<String, String> query, HttpServletRequest request) {
        return write(auth, id, body, query, request, Action.REVOKE);
    }

    private ResponseEntity<String> write(Authentication auth, String id, byte[] body,
            MultiValueMap<String, String> query, HttpServletRequest request, Action action) {
        noQuery(query);
        return reply(bridge.write(principal(auth), request.getSession(false), TmsValidation.uuid(id, "id"),
                body, key(request), action));
    }

    @RequestMapping({"/tasks/{taskId}/recommendations", "/tasks/{taskId}/dispatch-exceptions",
            "/tasks/{taskId}/dispatch-confirmations", "/dispatches/{id}/reassign", "/dispatches/{id}/revoke"})
    public void unsupported(HttpServletRequest request) {
        boolean read = request.getServletPath().endsWith("/recommendations");
        if (!request.getMethod().equals(read ? "GET" : "POST")) {
            throw new TmsFailure(405, "E0405", "不支援此操作方法", null);
        }
        if (!read) throw new TmsFailure(415, "E0415", "請使用 JSON 格式", null);
        throw TmsFailure.invalid("request", "請依契約使用 JSON 回應與請求格式");
    }

    @ExceptionHandler(TmsFailure.class)
    public ResponseEntity<ApiEnvelope<Object>> domain(TmsFailure failure) {
        return ResponseEntity.status(failure.status()).body(ApiEnvelope.error(failure.code(), failure.getMessage(), failure.data()));
    }
    @ExceptionHandler(UpmsException.class)
    public ResponseEntity<ApiEnvelope<Object>> account(UpmsException failure) {
        return ResponseEntity.status(failure.status()).body(ApiEnvelope.error(failure.code(), failure.getMessage(), failure.data()));
    }
    @ExceptionHandler(ExceptionApprovalService.Failure.class)
    public ResponseEntity<ApiEnvelope<Object>> approval(ExceptionApprovalService.Failure failure) {
        return harnessFailure(failure.code());
    }
    @ExceptionHandler(ProductionDispatchService.Failure.class)
    public ResponseEntity<ApiEnvelope<Object>> dispatch(ProductionDispatchService.Failure failure) {
        return harnessFailure(failure.code());
    }
    @ExceptionHandler({HttpMessageNotReadableException.class, MissingServletRequestParameterException.class,
            MethodArgumentTypeMismatchException.class, HttpMediaTypeNotAcceptableException.class})
    public ResponseEntity<ApiEnvelope<Object>> invalid(Exception ignored) {
        return domain(TmsFailure.invalid("request", "請依契約提供有效 JSON、路徑與欄位"));
    }
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ApiEnvelope<Object>> media(Exception ignored) {
        return domain(new TmsFailure(415, "E0415", "請使用 JSON 格式", null));
    }
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiEnvelope<Object>> method(Exception ignored) {
        return domain(new TmsFailure(405, "E0405", "不支援此操作方法", null));
    }
    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<ApiEnvelope<Object>> unavailable(RuntimeException failure) {
        // Do not serialize exception messages, SQL, parameters, snapshots or provider details.
        bridge.observeFailure(failure);
        return ResponseEntity.status(500).body(ApiEnvelope.error("HARNESS_INTERNAL",
                "操作未完成，請重新讀取後明確重試", Map.of("reason", "WRITE_FAILED")));
    }
    private static ResponseEntity<ApiEnvelope<Object>> harnessFailure(String reason) {
        boolean forbidden = reason.equals("NOT_DESIGNATED_ADMIN");
        return ResponseEntity.status(forbidden ? 403 : 409).body(ApiEnvelope.error(
                forbidden ? "HARNESS_FORBIDDEN" : "HARNESS_CONFLICT",
                forbidden ? "目前帳號不是指定核准人" : "條件已變更，請重新讀取後確認",
                Map.of("reason", reason)));
    }
    private static ResponseEntity<String> reply(D06ProductionBridge.Reply value) {
        return ResponseEntity.status(value.status()).contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Replayed", Boolean.toString(value.replayed())).body(value.body());
    }
    private static SessionPrincipal principal(Authentication auth) {
        if (auth == null || !(auth.getPrincipal() instanceof SessionPrincipal value)) throw UpmsException.unauthorized();
        return value;
    }
    private static String key(HttpServletRequest request) {
        var values = Collections.list(request.getHeaders("Idempotency-Key"));
        if (values.size() != 1) throw TmsFailure.invalid("Idempotency-Key", "請提供單一重送識別");
        return TmsValidation.key(values.getFirst());
    }
    private static void noQuery(MultiValueMap<String, String> query) {
        if (!query.isEmpty()) throw TmsFailure.invalid("query", "此操作不接受查詢參數");
    }
}
