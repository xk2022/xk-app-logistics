package com.xksystem.logistics.support;

import static com.xksystem.logistics.support.Driver005HttpClient.fields;
import static com.xksystem.logistics.support.Driver005FixtureCohort.command;
import static com.xksystem.logistics.support.Driver005FixtureCohort.key;
import static com.xksystem.logistics.support.Driver005FixtureCohort.selected;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import tools.jackson.databind.json.JsonMapper;

/** Creates private browser credentials and actual D05/005 cohorts, never a management endpoint. */
public final class Driver005BrowserFixture {
    private Driver005BrowserFixture() {}
    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("Expected loopback HTTPS origin and owned private output path");
        URI origin = URI.create(args[0]);
        Path owned = Path.of("/tmp/xk-lg-prd-005-owned").toRealPath(LinkOption.NOFOLLOW_LINKS);
        Path output = Path.of(args[1]).toAbsolutePath().normalize();
        if (!output.getParent().equals(owned) || Files.exists(output, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(output.getParent())) throw new IllegalArgumentException("Private fixture output must be new and directly owned");
        String certificate = System.getenv("LG_005_TRUST_CERT");
        if (certificate == null || certificate.isBlank()) throw new IllegalStateException("Explicit005 localhost certificate required");
        SSLContext tls = trust(Path.of(certificate));
        var projects = new LinkedHashMap<String, Object>();
        for (String project : List.of("chromium", "mobile-chromium")) {
            var cohorts = new LinkedHashMap<String, Object>();
            for (String kind : List.of("normal", "conflict", "exception")) {
                try (var cohort = new Driver005FixtureCohort(origin, tls)) {
                    var record = new LinkedHashMap<String, Object>();
                    record.put("admin", account(cohort.adminAccount)); record.put("dispatcher", account(cohort.dispatcherAccount));
                    record.put("driver", account(cohort.driverAccount)); record.put("otherDriver", account(cohort.otherDriverAccount));
                    record.put("assignmentId", cohort.assignmentId.toString()); record.put("taskId", cohort.taskId.toString()); record.put("generation", 1);
                    if (kind.equals("conflict")) {
                        cohort.accept(); var photo = cohort.upload("DEPARTURE", 0, Driver005FixtureCohort.png(0xff35a577), "image/png", key());
                        UUID id = UUID.fromString(photo.get("photo").get("id").asString());
                        cohort.driver(cohort.driver.write("POST", cohort.path() + "/depart", selected(1, 0, id), key()), 200);
                    } else if (kind.equals("exception")) {
                        cohort.arrive(); var result = cohort.driver(cohort.driver.write("POST", cohort.path() + "/exceptions",
                                fields("expectedGeneration", 1, "expectedExecutionVersion", 3, "photoIds", List.of(), "reason", "005 browser synthetic unresolved report"), key()), 200);
                        UUID exception = UUID.fromString(result.get("exception").get("id").asString());
                        record.put("exceptionId", exception.toString()); record.put("requestId", cohort.requestSupplement(exception).toString()); record.put("caseVersion", 1);
                    }
                    cohorts.put(kind, record);
                }
            }
            projects.put(project, cohorts);
        }
        String content = JsonMapper.builder().build().writeValueAsString(fields("protocol", "NON_FORMAL_005", "baseUrl", origin.toString(), "projects", projects));
        Files.createFile(output, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try (var channel = java.nio.channels.FileChannel.open(output, StandardOpenOption.WRITE)) {
            var bytes = java.nio.ByteBuffer.wrap(content.getBytes(java.nio.charset.StandardCharsets.UTF_8)); while (bytes.hasRemaining()) channel.write(bytes); channel.force(true);
        }
        System.out.println("Created six isolated synthetic browser cohorts; private handoff file persisted with mode600.");
    }
    private static Map<String, Object> account(Driver005FixtureCohort.Account account) {
        return fields("id", account.id().toString(), "username", account.username(), "password", account.password());
    }
    private static SSLContext trust(Path certificate) throws Exception {
        if (!Files.isRegularFile(certificate, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("005 certificate must be a regular local file");
        var store = KeyStore.getInstance(KeyStore.getDefaultType()); store.load(null, null);
        try (var input = Files.newInputStream(certificate)) {
            var certificates = CertificateFactory.getInstance("X.509").generateCertificates(input);
            if (certificates.size() != 1) throw new IllegalArgumentException("Exactly one explicit local005 trust certificate required");
            store.setCertificateEntry("owned005", certificates.iterator().next());
        }
        var managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); managers.init(store);
        var result = SSLContext.getInstance("TLS"); result.init(null, managers.getTrustManagers(), null); return result;
    }
}
