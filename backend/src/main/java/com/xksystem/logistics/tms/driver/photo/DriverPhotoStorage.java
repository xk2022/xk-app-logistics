package com.xksystem.logistics.tms.driver.photo;

import com.xksystem.logistics.tms.PolicyMode;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Independently durable immutable private objects, NOT part of database ACID.
 * putOnce must durably bind the intent digest to every context field and exact
 * bytes, reject changed intent content, and return only after durable readback.
 * Database rollback may leave a staged object; inspect/quarantine never delete
 * it. No provider, customer read grant, public URL or deletion API is supplied.
 */
public interface DriverPhotoStorage {
    record Intent(UUID assignmentId, UUID taskId, UUID driverId, long generation,
                  long executionVersion, String purpose, String idempotencyDigest, String contentSha256) {
        public Intent {
            Objects.requireNonNull(assignmentId); Objects.requireNonNull(taskId); Objects.requireNonNull(driverId);
            Objects.requireNonNull(purpose); Objects.requireNonNull(idempotencyDigest); Objects.requireNonNull(contentSha256);
            if (generation < 0 || executionVersion < 0 || !purpose.matches("[A-Z][A-Z_]{0,63}")
                    || !idempotencyDigest.matches("[0-9a-f]{64}") || !contentSha256.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("Invalid private upload intent");
            }
        }
    }

    record ObjectRef(UUID objectId, String sha256, long bytes) {
        public ObjectRef {
            Objects.requireNonNull(objectId); Objects.requireNonNull(sha256);
            if (!sha256.matches("[0-9a-f]{64}") || bytes < 1 || bytes > DriverPhotoValidator.MAX_BYTES) {
                throw new IllegalArgumentException("Invalid immutable object reference");
            }
        }
    }

    record StagedObject(Intent intent, ObjectRef object, Instant stagedAt, boolean quarantined) {
        public StagedObject {
            Objects.requireNonNull(intent); Objects.requireNonNull(object); Objects.requireNonNull(stagedAt);
            if (!intent.contentSha256().equals(object.sha256())) throw new IllegalArgumentException("Object digest differs");
        }
    }

    PolicyMode mode();
    ObjectRef putOnce(Intent intent, DriverPhotoContent content);
    byte[] read(ObjectRef object);
    default ObjectRef stat(ObjectRef object) {
        byte[] content = read(object);
        if (content == null || content.length != object.bytes()) throw DriverPhotoFailure.integrity();
        content = content.clone();
        try {
            if (!HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content)).equals(object.sha256())) {
                throw DriverPhotoFailure.integrity();
            }
            return object;
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }
    List<StagedObject> inspect();
    void quarantine(ObjectRef object, String reason);

    static DriverPhotoStorage unavailable() { return new UnavailableDriverPhotoStorage(); }
}
