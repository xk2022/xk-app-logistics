package com.xksystem.logistics.support;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.LinkOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.HexFormat;
import java.util.UUID;
import javax.net.ssl.SSLContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Actual HTTPS/Session/CSRF test client; never logs headers, payloads or credentials. */
public final class Driver005HttpClient implements AutoCloseable {
    private static final Object INVENTORY_LOCK = new Object();
    private static final Path INVENTORY = Path.of("/tmp/xk-lg-prd-005-owned/java-http-secret-inventory.jsonl");
    private static final JsonMapper INVENTORY_JSON = JsonMapper.builder().build();
    private final URI origin;
    private final HttpClient client;
    private final boolean captureNonFormalResponses;
    private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
    private final JsonMapper json = JsonMapper.builder().build();
    public Driver005HttpClient(URI origin, SSLContext tls) {
        this(origin, tls, true);
    }
    /** Normal-boundary tests retain their separate existing four-field response proofs. */
    public Driver005HttpClient(URI origin, SSLContext tls, boolean captureNonFormalResponses) {
        if (!"https".equals(origin.getScheme()) || !("localhost".equals(origin.getHost()) || "127.0.0.1".equals(origin.getHost()))
                || origin.getUserInfo() != null || origin.getQuery() != null || origin.getFragment() != null
                || origin.getRawPath() != null && !(origin.getRawPath().isEmpty() || origin.getRawPath().equals("/"))) {
            throw new IllegalArgumentException("005 fixture HTTPS origin must be the owned loopback service");
        }
        this.origin = origin;
        this.captureNonFormalResponses = captureNonFormalResponses;
        client = HttpClient.newBuilder().cookieHandler(cookies)
                .sslContext(tls).connectTimeout(Duration.ofSeconds(10)).build();
    }
    public HttpResponse<String> get(String path) throws Exception {
        var response = client.send(request("GET", path, null, null, null, null).build(), HttpResponse.BodyHandlers.ofString());
        observeResponse(response.headers());
        capture("GET", path, response); return response;
    }
    public String csrf() throws Exception {
        HttpResponse<String> response = get("/auth/csrf");
        JsonNode body = json.readTree(response.body());
        if (response.statusCode() != 200 || !"0000".equals(body.path("code").asString())
                || !body.path("data").path("token").isString() || body.path("data").path("token").asString().isBlank()) {
            throw new AssertionError("Unable to acquire a legitimate005 test CSRF token");
        }
        String token = body.get("data").get("token").asString(); privateValue(token); return token;
    }
    public HttpResponse<String> write(String method, String path, Object payload, String key) throws Exception {
        return send(method, path, json.writeValueAsBytes(payload), "application/json", key, csrf());
    }
    public HttpResponse<String> send(String method, String path, byte[] body, String media, String key, String token) throws Exception {
        var response = client.send(request(method, path, body, media, key, token).build(), HttpResponse.BodyHandlers.ofString());
        observeResponse(response.headers());
        capture(method, path, response); return response;
    }
    public HttpResponse<String> upload(String path, byte[] bytes, String media, String key) throws Exception {
        return send("POST", path, bytes, media, key, csrf());
    }
    public HttpResponse<byte[]> binary(String path) throws Exception {
        var response = client.send(request("GET", path, null, null, null, null).build(), HttpResponse.BodyHandlers.ofByteArray());
        observeResponse(response.headers());
        if (response.statusCode() >= 400) {
            captureValue("GET", path, response.statusCode(), response.headers(), new String(response.body(), StandardCharsets.UTF_8));
        } else if (captureNonFormalResponses && path.startsWith("/api/v2/tms/driver/tasks/")) {
            Path root = captureRoot().resolve("binary"); Files.createDirectories(root);
            var value = fields("status", response.statusCode(), "path", path.split("\\?", 2)[0],
                    "contentType", response.headers().firstValue("Content-Type").orElse(""), "byteSize", response.body().length,
                    "sha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(response.body())),
                    "cacheControl", response.headers().firstValue("Cache-Control").orElse(""),
                    "nosniff", response.headers().firstValue("X-Content-Type-Options").orElse(""));
            Files.writeString(root.resolve(UUID.randomUUID() + ".json"), json.writeValueAsString(java.util.List.of(value)));
        }
        return response;
    }
    public HttpResponse<String> chunked(String path, java.io.InputStream bytes, String media, String key) throws Exception {
        HttpRequest.Builder request = request("POST", path, null, media, key, csrf());
        var response = client.send(request.POST(HttpRequest.BodyPublishers.ofInputStream(() -> bytes)).build(), HttpResponse.BodyHandlers.ofString());
        observeResponse(response.headers());
        capture("POST", path, response); return response;
    }
    public HttpRequest.Builder request(String method, String path, byte[] body, String media, String key, String token) {
        String route = path.startsWith("/api/") ? path : "/api/v1" + path;
        if (!route.startsWith("/api/") || route.contains("#")) throw new IllegalArgumentException("005 fixture request must use an API path");
        privateValue(key); suppliedCsrf(token); observeCookies(origin.resolve(route));
        var result = HttpRequest.newBuilder(origin.resolve(route)).timeout(Duration.ofSeconds(30)).header("Accept", "application/json");
        if (media != null) result.header("Content-Type", media);
        if (key != null) result.header("Idempotency-Key", key);
        if (token != null) result.header("X-CSRF-TOKEN", token);
        return result.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
    }
    public static Map<String, Object> fields(Object... pairs) {
        var result = new LinkedHashMap<String, Object>();
        for (int i = 0; i < pairs.length; i += 2) result.put((String) pairs[i], pairs[i + 1]);
        return result;
    }
    private void capture(String method, String path, HttpResponse<String> response) throws Exception {
        captureValue(method, path, response.statusCode(), response.headers(), response.body());
    }
    private void captureValue(String method, String path, int status, java.net.http.HttpHeaders headers, String body) throws Exception {
        if (!captureNonFormalResponses) return;
        String route = path.split("\\?", 2)[0];
        String base = "/api/v2/tms/driver/tasks";
        if (!(route.equals(base) || route.startsWith(base + "/"))) return;
        String schema = status >= 400 ? "Driver005ErrorEnvelope" : method.equals("POST") ? "Driver005ResultEnvelope"
                : route.equals(base) ? "Driver005TaskListEnvelope" : "Driver005DetailEnvelope";
        String name = UUID.randomUUID().toString(); Path root = captureRoot();
        Files.createDirectories(root.resolve("records")); Files.createDirectories(root.resolve("raw"));
        Files.writeString(root.resolve("raw/" + name + ".body.json"), body);
        var safeHeaders = fields("engineeringProtocol", headers.firstValue("X-Engineering-Protocol").orElse(null),
                "replayed", headers.firstValue("Idempotency-Replayed").orElse(null),
                "cacheControl", headers.firstValue("Cache-Control").orElse(null),
                "nosniff", headers.firstValue("X-Content-Type-Options").orElse(null));
        var record = fields("schema", schema, "status", status, "method", method, "path", route,
                "value", json.readTree(body), "headers", safeHeaders);
        Files.writeString(root.resolve("records/" + name + ".json"), json.writeValueAsString(java.util.List.of(record)));
    }
    private static Path captureRoot() {
        String declared = System.getenv("LG_005_HTTP_CAPTURE_ROOT");
        return declared == null || declared.isBlank() ? Path.of("target/driver005-http-captures") : Path.of(declared);
    }
    private void observeResponse(java.net.http.HttpHeaders headers) {
        for (String raw : headers.allValues("Set-Cookie")) {
            boolean actual = false;
            for (HttpCookie cookie : HttpCookie.parse(raw)) {
                if (cookie.getValue() != null && !cookie.getValue().isEmpty()) {
                    privateValue(cookie.getValue()); actual = true;
                }
            }
            if (actual) privateValue(raw);
        }
        observeCookies(origin);
    }
    private void observeCookies(URI request) {
        for (HttpCookie cookie : cookies.getCookieStore().getCookies()) {
            if (cookie.getValue() != null && !cookie.getValue().isEmpty()) {
                privateValue(cookie.getValue()); privateValue(cookie.getName() + "=" + cookie.getValue());
            }
        }
        try {
            for (var entry : cookies.get(request, Map.of()).entrySet()) {
                if (entry.getKey().equalsIgnoreCase("Cookie") || entry.getKey().equalsIgnoreCase("Cookie2")) {
                    for (String value : entry.getValue()) privateValue(value);
                }
            }
        } catch (java.io.IOException failure) { throw new IllegalStateException("Unable to inventory owned005 cookie transport", failure); }
    }
    private static void suppliedCsrf(String value) {
        if ("wrong-synthetic-csrf".equals(value)) {
            appendInventory(fields("kind", "PUBLIC_INVALID_SENTINEL", "publicValue", value,
                    "source", "backend/src/test/java/com/xksystem/logistics/tms/internal/Driver005HttpIT.java"));
        } else privateValue(value);
    }
    private static void privateValue(String value) {
        if (value != null && !value.isEmpty()) appendInventory(fields("kind", "temporary005-java-http-value", "password", value));
    }
    private static void appendInventory(Map<String, Object> value) {
        synchronized (INVENTORY_LOCK) {
            try {
                Path parent = INVENTORY.getParent();
                if (Files.isSymbolicLink(parent) || !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IllegalStateException("Owned005 private inventory parent required");
                }
                try { Files.createFile(INVENTORY, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))); }
                catch (java.nio.file.FileAlreadyExistsException existing) { /* Append only to the explicitly owned inventory. */ }
                if (!Files.isRegularFile(INVENTORY, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(INVENTORY)
                        || !Files.getPosixFilePermissions(INVENTORY).equals(PosixFilePermissions.fromString("rw-------"))) {
                    throw new IllegalStateException("Owned005 transport inventory must be private mode600");
                }
                byte[] bytes = (INVENTORY_JSON.writeValueAsString(value) + "\n").getBytes(StandardCharsets.UTF_8);
                try (var channel = java.nio.channels.FileChannel.open(INVENTORY, StandardOpenOption.WRITE,
                        StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS); var lock = channel.lock()) {
                    var buffer = java.nio.ByteBuffer.wrap(bytes); while (buffer.hasRemaining()) channel.write(buffer); channel.force(true);
                }
            } catch (java.io.IOException failure) { throw new IllegalStateException("Unable to persist private005 transport inventory", failure); }
        }
    }
    @Override public void close() throws Exception {
        client.shutdownNow();
        if (!client.awaitTermination(Duration.ofSeconds(5))) throw new IllegalStateException("Owned005 HTTP client did not stop");
    }
}
