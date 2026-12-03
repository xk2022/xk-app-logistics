package com.xksystem.logistics.tms.driver.photo;

import java.util.Objects;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Exact original image bytes. Construction/access never exposes the owned array. */
public record DriverPhotoContent(byte[] bytes, String contentType, int width, int height, String sha256) {
    public DriverPhotoContent {
        Objects.requireNonNull(bytes);
        Objects.requireNonNull(contentType);
        Objects.requireNonNull(sha256);
        bytes = bytes.clone();
        if (bytes.length == 0 || bytes.length > DriverPhotoValidator.MAX_BYTES
                || width < 1 || width > DriverPhotoValidator.MAX_SIDE
                || height < 1 || height > DriverPhotoValidator.MAX_SIDE
                || !(contentType.equals("image/jpeg") || contentType.equals("image/png"))
                || !sha256.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Invalid verified photo descriptor");
        }
        try {
            if (!sha256.equals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))) {
                throw new IllegalArgumentException("Photo digest differs from original bytes");
            }
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    @Override public byte[] bytes() { return bytes.clone(); }
    public long byteCount() { return bytes.length; }
}
