package com.xksystem.acceptance.driver005;

import com.xksystem.logistics.platform.RequestErrorRenderer;
import com.xksystem.logistics.tms.internal.Driver005Bridge;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.MediaType;
import tools.jackson.databind.json.JsonMapper;

/** Explicit synthetic error registry, never used by another module or normal JAR. */
public final class Driver005ErrorRenderer implements RequestErrorRenderer {
    public static final String BASE = "/api/v2/tms/driver/tasks";
    private final JsonMapper json;
    public Driver005ErrorRenderer(JsonMapper json) { this.json = json; }
    @Override public boolean supports(HttpServletRequest request) {
        String path = request.getServletPath(); return path.equals(BASE) || path.startsWith(BASE + "/");
    }
    @Override public void render(HttpServletRequest request, HttpServletResponse response,
            int status, String reason, String message) throws IOException {
        response.setStatus(status); response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8"); response.setHeader("X-Engineering-Protocol", Driver005Bridge.PROTOCOL);
        response.setHeader("Cache-Control", "private, no-store, max-age=0");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.getWriter().write(body(json, reason, message, null));
    }
    public static String body(JsonMapper json, String reason, String message, Long currentVersion) {
        if (reason == null || !reason.matches("[A-Z][A-Z0-9_]{0,63}")) reason = "WRITE_FAILED";
        var data = new LinkedHashMap<String, Object>(); data.put("reason", reason);
        if (currentVersion != null) data.put("currentVersion", currentVersion);
        var envelope = new LinkedHashMap<String, Object>();
        envelope.put("protocol", Driver005Bridge.PROTOCOL); envelope.put("code", "HARNESS_005_" + reason);
        envelope.put("message", message); envelope.put("timestamp", Instant.now().toString()); envelope.put("data", data);
        return json.writeValueAsString(envelope);
    }
}
