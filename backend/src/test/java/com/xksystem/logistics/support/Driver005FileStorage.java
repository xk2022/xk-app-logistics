package com.xksystem.logistics.support;

import com.xksystem.logistics.tms.PolicyMode;
import com.xksystem.logistics.tms.driver.photo.DriverPhotoContent;
import com.xksystem.logistics.tms.driver.photo.DriverPhotoFailure;
import com.xksystem.logistics.tms.driver.photo.DriverPhotoStorage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import tools.jackson.databind.json.JsonMapper;

/**
 * Test-classpath-only independently durable private store. Objects and original
 * intent metadata are immutable. A DB rollback deliberately does not undo a
 * durable put. Quarantine records evidence; no deletion API exists here.
 */
public final class Driver005FileStorage implements DriverPhotoStorage {
    private static final ConcurrentHashMap<Path, Object> LOCKS = new ConcurrentHashMap<>();
    private static final String OWNER = "LG-PRD-005-SYNTHETIC-PRIVATE-OBJECTS";
    private record Stored(Intent intent, ObjectRef object, String contentType, int width, int height, Instant stagedAt) {}
    private record Quarantine(UUID objectId, String reason, Instant occurredAt) {}
    private final Path root;
    private final Clock clock;
    private final Object monitor;
    private final JsonMapper json = JsonMapper.builder().build();

    public static Driver005FileStorage create(DataSource source, Path root, Clock clock) {
        Driver005Database.requireIsolated(source);
        return new Driver005FileStorage(root, clock);
    }

    private Driver005FileStorage(Path requested, Clock clock) {
        try {
            this.clock = java.util.Objects.requireNonNull(clock);
            root = requested.toAbsolutePath().normalize();
            if (!root.startsWith(Path.of("/tmp/xk-lg-prd-005-owned")) || root.equals(Path.of("/tmp/xk-lg-prd-005-owned"))) {
                throw new IllegalArgumentException("Synthetic private objects require a dedicated005-owned directory");
            }
            rejectSymlinkParents(root);
            Files.createDirectories(root, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            rejectSymlinkParents(root);
            monitor = LOCKS.computeIfAbsent(root, ignored -> new Object());
            synchronized (monitor) {
                Path owner = root.resolve(".005-owner");
                if (Files.exists(owner, LinkOption.NOFOLLOW_LINKS)) {
                    if (!Files.isRegularFile(owner, LinkOption.NOFOLLOW_LINKS) || !Files.readString(owner).equals(OWNER)) {
                        throw new IllegalStateException("Private object root is not this synthetic provider's directory");
                    }
                } else {
                    try (var entries = Files.list(root)) {
                        if (entries.findAny().isPresent()) throw new IllegalStateException("Refuse an unowned nonempty object root");
                    }
                    writeNew(owner, OWNER.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    syncDirectory();
                }
            }
        } catch (IOException failure) {
            throw new IllegalStateException("Unable to prepare owned synthetic private object storage", failure);
        }
    }

    @Override public PolicyMode mode() { return PolicyMode.SYNTHETIC_TEST_ONLY; }

    @Override public ObjectRef putOnce(Intent intent, DriverPhotoContent content) {
        if (!intent.contentSha256().equals(content.sha256())) throw DriverPhotoFailure.intentConflict();
        synchronized (monitor) {
            try (FileChannel channel = FileChannel.open(root.resolve(".put.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    var ignored = channel.lock()) {
                Path index = root.resolve(intent.idempotencyDigest() + ".intent.json");
                if (Files.exists(index, LinkOption.NOFOLLOW_LINKS)) {
                    Stored prior = load(index);
                    if (!prior.intent().equals(intent) || !prior.contentType().equals(content.contentType())
                            || prior.width() != content.width() || prior.height() != content.height()
                            || !Arrays.equals(read(prior.object()), content.bytes())) {
                        throw DriverPhotoFailure.intentConflict();
                    }
                    return prior.object();
                }
                ObjectRef object = new ObjectRef(UUID.randomUUID(), content.sha256(), content.byteCount());
                Stored stored = new Stored(intent, object, content.contentType(), content.width(), content.height(), clock.instant());
                // The immutable descriptor precedes bytes so failed publication is inspectable.
                writeNew(stage(object.objectId()), json.writeValueAsBytes(stored));
                syncDirectory();
                Path temporary = root.resolve(object.objectId() + ".part");
                writeNew(temporary, content.bytes());
                Files.move(temporary, data(object.objectId()), StandardCopyOption.ATOMIC_MOVE);
                syncDirectory();
                writeNew(index, json.writeValueAsBytes(stored));
                syncDirectory();
                if (!Arrays.equals(read(object), content.bytes())) throw DriverPhotoFailure.integrity();
                return object;
            } catch (IOException failure) {
                throw DriverPhotoFailure.unavailable();
            }
        }
    }

    @Override public byte[] read(ObjectRef object) {
        synchronized (monitor) {
            try {
                Stored descriptor = load(stage(object.objectId()));
                if (!descriptor.object().equals(object)) throw DriverPhotoFailure.integrity();
                Path path = data(object.objectId());
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(path)
                        || Files.size(path) != object.bytes()) throw DriverPhotoFailure.integrity();
                byte[] bytes = new byte[Math.toIntExact(object.bytes())];
                try (var channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                    ByteBuffer buffer = ByteBuffer.wrap(bytes);
                    while (buffer.hasRemaining()) if (channel.read(buffer) < 0) throw DriverPhotoFailure.integrity();
                    if (channel.read(ByteBuffer.allocate(1)) != -1) throw DriverPhotoFailure.integrity();
                }
                if (!sha(bytes).equals(object.sha256())) throw DriverPhotoFailure.integrity();
                return bytes;
            } catch (IOException failure) {
                throw DriverPhotoFailure.integrity();
            }
        }
    }

    @Override public List<StagedObject> inspect() {
        synchronized (monitor) {
            try (var paths = Files.list(root)) {
                var result = new ArrayList<StagedObject>();
                for (Path path : paths.filter(p -> p.getFileName().toString().matches("[0-9a-f-]{36}\\.stage\\.json")).sorted().toList()) {
                    Stored stored = load(path);
                    result.add(new StagedObject(stored.intent(), stored.object(), stored.stagedAt(),
                            Files.exists(quarantinePath(stored.object().objectId()), LinkOption.NOFOLLOW_LINKS)));
                }
                return List.copyOf(result);
            } catch (IOException failure) {
                throw DriverPhotoFailure.unavailable();
            }
        }
    }

    @Override public void quarantine(ObjectRef object, String reason) {
        if (reason == null || !reason.matches("[A-Z][A-Z0-9_]{0,63}")) throw new IllegalArgumentException("Bounded synthetic quarantine reason required");
        synchronized (monitor) {
            try (FileChannel channel = FileChannel.open(root.resolve(".put.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    var ignored = channel.lock()) {
                if (!load(stage(object.objectId())).object().equals(object)) throw DriverPhotoFailure.integrity();
                Path marker = quarantinePath(object.objectId());
                if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
                    writeNew(marker, json.writeValueAsBytes(new Quarantine(object.objectId(), reason, clock.instant())));
                    syncDirectory();
                }
            } catch (IOException failure) {
                throw DriverPhotoFailure.unavailable();
            }
        }
    }

    /** Test-only tamper injection; affects exactly one owned fixture object. */
    public void corruptOwnedFixture(ObjectRef object, byte[] replacement) throws IOException {
        synchronized (monitor) {
            Path path = data(object.objectId());
            if (!load(stage(object.objectId())).object().equals(object) || Files.isSymbolicLink(path)) throw DriverPhotoFailure.integrity();
            try (var channel = FileChannel.open(path, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(replacement);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
        }
    }

    public Path ownedRoot() { return root; }

    private Stored load(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(path) || Files.size(path) > 16384) {
            throw DriverPhotoFailure.integrity();
        }
        try {
            return json.readValue(Files.readAllBytes(path), Stored.class);
        } catch (RuntimeException malformed) {
            throw DriverPhotoFailure.integrity();
        }
    }
    private Path data(UUID object) { return root.resolve(object + ".object"); }
    private Path stage(UUID object) { return root.resolve(object + ".stage.json"); }
    private Path quarantinePath(UUID object) { return root.resolve(object + ".quarantine.json"); }
    private void syncDirectory() throws IOException {
        try (var channel = FileChannel.open(root, StandardOpenOption.READ)) { channel.force(true); }
    }
    private static void writeNew(Path path, byte[] bytes) throws IOException {
        try (var channel = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) channel.write(buffer);
            channel.force(true);
        }
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
    }
    private static void rejectSymlinkParents(Path path) {
        for (Path part = path; part != null; part = part.getParent()) if (Files.isSymbolicLink(part)) {
            throw new IllegalArgumentException("Synthetic private object paths must not contain symbolic links");
        }
    }
    private static String sha(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
