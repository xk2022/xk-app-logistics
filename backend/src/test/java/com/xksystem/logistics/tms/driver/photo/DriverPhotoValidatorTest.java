package com.xksystem.logistics.tms.driver.photo;

import static org.assertj.core.api.Assertions.*;

import com.xksystem.logistics.tms.PolicyMode;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.zip.CRC32;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class DriverPhotoValidatorTest {
    @ParameterizedTest(name = "genuine {0} keeps original bytes and actual SHA-256")
    @ValueSource(strings = {"png", "jpeg"})
    void actualBytesAndDigestAreReturnedWithoutTranscoding(String format) throws Exception {
        byte[] original = image(format, 7, 5, false);
        var content = DriverPhotoValidator.validate(new ByteArrayInputStream(original), "image/" + format);
        assertThat(content.bytes()).containsExactly(original);
        assertThat(content.sha256()).isEqualTo(DriverPhotoValidator.digest(original));
        assertThat(content.byteCount()).isEqualTo(original.length);
        assertThat(content.width()).isEqualTo(7); assertThat(content.height()).isEqualTo(5);
    }

    @ParameterizedTest(name = "{0} exactly 5MiB accepted and next byte refused")
    @ValueSource(strings = {"png", "jpeg"})
    void exactFiveMiBBoundaryIsActualContentNotClientLength(String format) throws Exception {
        byte[] original = image(format, 1, 1, false);
        byte[] exact = padded(format, original, DriverPhotoValidator.MAX_BYTES);
        assertThat(DriverPhotoValidator.validate(new ByteArrayInputStream(exact), "image/" + format).bytes()).containsExactly(exact);
        byte[] over = padded(format, original, DriverPhotoValidator.MAX_BYTES + 1);
        assertThatThrownBy(() -> DriverPhotoValidator.validate(new ByteArrayInputStream(over), "image/" + format))
                .isInstanceOfSatisfying(DriverPhotoFailure.class, failure -> assertThat(failure.code()).isEqualTo("PHOTO_TOO_LARGE"));
    }

    @ParameterizedTest(name = "per-side accepted {0} by {1}")
    @CsvSource({"4096,1", "1,4096", "4096,4096", "65,65"})
    void pngUsesIndependentSidesNotLegacyTotalPixelLimit(int width, int height) throws Exception {
        var content = DriverPhotoValidator.validate(new ByteArrayInputStream(image("png", width, height, false)), "image/png");
        assertThat(content.width()).isEqualTo(width); assertThat(content.height()).isEqualTo(height);
    }

    @ParameterizedTest(name = "JPEG per-side accepted {0} by {1}")
    @CsvSource({"4096,1", "1,4096", "65,65"})
    void jpegSideBoundariesAreInclusive(int width, int height) throws Exception {
        var content = DriverPhotoValidator.validate(new ByteArrayInputStream(image("jpeg", width, height, false)), "image/jpeg");
        assertThat(content.width()).isEqualTo(width); assertThat(content.height()).isEqualTo(height);
    }

    @ParameterizedTest(name = "{0} refuses {1} by {2}")
    @CsvSource({"png,4097,1", "png,1,4097", "jpeg,4097,1", "jpeg,1,4097"})
    void onePixelOverEitherSideIsRefused(String format, int width, int height) throws Exception {
        assertInvalid(image(format, width, height, false), "image/" + format);
    }

    @Test void progressiveJpegScansAreGenuineSupportedImages() throws Exception {
        byte[] bytes = image("jpeg", 17, 13, true);
        assertThat(DriverPhotoValidator.validate(new ByteArrayInputStream(bytes), "image/jpeg").bytes()).containsExactly(bytes);
    }

    @Test void pngAdam7PassesAreValidatedUsingTheirActualScanlineLengths() throws Exception {
        byte[] bytes = image("png", 17, 13, true);
        assertThat(Byte.toUnsignedInt(bytes[28])).isEqualTo(1);
        assertThat(DriverPhotoValidator.validate(new ByteArrayInputStream(bytes), "image/png").bytes()).containsExactly(bytes);
    }

    @ParameterizedTest(name = "noncanonical/unsupported media type [{0}]")
    @NullAndEmptySource
    @ValueSource(strings = {"image/gif", "image/jpg", "application/octet-stream", "image/png;charset=UTF-8", "image/png, image/jpeg"})
    void mediaTypeAllowlistNeverTrustsArbitraryClaim(String mediaType) throws Exception {
        assertInvalid(image("png", 1, 1, false), mediaType);
    }

    @Test void jpegAndPngCannotMasqueradeAsEachOther() throws Exception {
        assertInvalid(image("png", 1, 1, false), "image/jpeg");
        assertInvalid(image("jpeg", 1, 1, false), "image/png");
    }

    @Test void pngRejectsBadCrcTruncationTrailingAndAdditionalImage() throws Exception {
        byte[] good = image("png", 3, 2, false), badCrc = good.clone(); badCrc[29] ^= 1;
        byte[] concatenated = concatenate(good, good);
        for (byte[] bad : List.of(new byte[0], badCrc, Arrays.copyOf(good, good.length - 1),
                Arrays.copyOf(good, good.length + 1), concatenated)) assertInvalid(bad, "image/png");
    }

    @Test void pngDimensionBombIsDeniedBeforeInflating() throws Exception {
        byte[] bad = image("png", 1, 1, false);
        ByteBuffer.wrap(bad, 16, 4).putInt(Integer.MAX_VALUE);
        CRC32 crc = new CRC32(); crc.update(bad, 12, 17); ByteBuffer.wrap(bad, 29, 4).putInt((int) crc.getValue());
        assertInvalid(bad, "image/png");
    }

    @Test void pngCannotHideBytesAfterZlibOrExtraDecodedRowsInsideValidCrcIdat() throws Exception {
        byte[] good = image("png", 1, 1, false);
        int at = pngChunk(good, "IDAT"), size = ByteBuffer.wrap(good, at, 4).getInt();
        byte[] compressed = Arrays.copyOfRange(good, at + 8, at + 8 + size);
        assertInvalid(replacePngChunk(good, at, concatenate(compressed, new byte[] {1, 2, 3, 4})), "image/png");
        byte[] decoded;
        try (var input = new InflaterInputStream(new ByteArrayInputStream(compressed))) { decoded = input.readAllBytes(); }
        var extra = new ByteArrayOutputStream();
        try (var deflate = new DeflaterOutputStream(extra)) { deflate.write(decoded); deflate.write(0); }
        assertInvalid(replacePngChunk(good, at, extra.toByteArray()), "image/png");
    }

    @Test void jpegRequiresCompleteSingleFrameStructureAndEoi() throws Exception {
        byte[] good = image("jpeg", 3, 2, false);
        byte[] wrongLength = good.clone(); wrongLength[4] = 0; wrongLength[5] = 1;
        byte[] noScan = {(byte) 255, (byte) 216, (byte) 255, (byte) 217};
        for (byte[] bad : List.of(noScan, wrongLength, Arrays.copyOf(good, good.length - 2),
                Arrays.copyOf(good, good.length + 1), concatenate(good, good))) assertInvalid(bad, "image/jpeg");
    }

    @Test void jpegImpossibleFrameDimensionsAreDeniedBeforeDecoding() throws Exception {
        byte[] good = image("jpeg", 1, 1, false), bad = good.clone();
        int frame = marker(bad, 192); assertThat(frame).isPositive();
        bad[frame + 7] = 0x10; bad[frame + 8] = 1; // width4097, before any allocation
        assertInvalid(bad, "image/jpeg");
        bad = good.clone(); frame = marker(bad, 192); bad[frame + 5] = 0; bad[frame + 6] = 0;
        assertInvalid(bad, "image/jpeg");
    }

    @Test void streamCapConsumesNoMoreThanLimitPlusOneEvenWithoutKnownLength() {
        class Endless extends InputStream { int read; @Override public int read() { read++; return 0; } }
        var source = new Endless();
        assertThatThrownBy(() -> DriverPhotoValidator.validate(source, "image/png"))
                .isInstanceOfSatisfying(DriverPhotoFailure.class, failure -> assertThat(failure.code()).isEqualTo("PHOTO_TOO_LARGE"));
        assertThat(source.read).isEqualTo(DriverPhotoValidator.MAX_BYTES + 1);
    }

    @Test void zeroLengthReadsMakeProgressAndIoFailureCannotCreateEvidence() throws Exception {
        byte[] good = image("png", 2, 2, false);
        var source = new ByteArrayInputStream(good) {
            int attempts;
            @Override public synchronized int read(byte[] b, int off, int len) {
                if (attempts++ == 0) return 0;
                return super.read(b, off, len);
            }
        };
        assertThat(DriverPhotoValidator.validate(source, "image/png").bytes()).containsExactly(good);
        var broken = new InputStream() { @Override public int read() throws IOException { throw new IOException("synthetic interruption"); } };
        assertThatThrownBy(() -> DriverPhotoValidator.validate(broken, "image/png")).isInstanceOf(DriverPhotoFailure.class);
        assertThatThrownBy(() -> DriverPhotoValidator.validate(null, "image/png")).isInstanceOf(DriverPhotoFailure.class);
    }

    @Test void originalAndReturnedArraysCannotMutateTheContentDescriptor() throws Exception {
        byte[] original = image("png", 1, 1, false), expected = original.clone();
        String sha = DriverPhotoValidator.digest(original);
        var content = new DriverPhotoContent(original, "image/png", 1, 1, sha);
        original[0] ^= 1; byte[] leaked = content.bytes(); leaked[0] ^= 1;
        assertThat(content.bytes()).containsExactly(expected); assertThat(content.sha256()).isEqualTo(sha);
        assertThatThrownBy(() -> new DriverPhotoContent(expected, "image/png", 1, 1, "0".repeat(64)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void privateReadChecksActualByteLengthDigestFormatAndDimensions() throws Exception {
        byte[] good = image("png", 2, 3, false);
        var ref = new DriverPhotoStorage.ObjectRef(UUID.randomUUID(), DriverPhotoValidator.digest(good), good.length);
        var storage = readable(good);
        assertThat(DriverPhotoValidator.readVerified(storage, ref, "image/png", 2, 3).bytes()).containsExactly(good);
        assertThat(storage.stat(ref)).isEqualTo(ref);
        byte[] tampered = good.clone(); tampered[tampered.length - 1] ^= 1;
        assertIntegrity(() -> DriverPhotoValidator.readVerified(readable(tampered), ref, "image/png", 2, 3));
        assertIntegrity(() -> readable(tampered).stat(ref));
        assertIntegrity(() -> DriverPhotoValidator.readVerified(readable(Arrays.copyOf(good, good.length - 1)), ref, "image/png", 2, 3));
        assertIntegrity(() -> DriverPhotoValidator.readVerified(storage, ref, "image/png", 3, 2));
        assertIntegrity(() -> DriverPhotoValidator.readVerified(storage, ref, "image/jpeg", 2, 3));
    }

    @Test void unconfiguredStorageCannotWriteReadInspectOrQuarantine() throws Exception {
        var content = DriverPhotoValidator.validate(new ByteArrayInputStream(image("png", 1, 1, false)), "image/png");
        var ref = new DriverPhotoStorage.ObjectRef(UUID.randomUUID(), content.sha256(), content.byteCount());
        var intent = new DriverPhotoStorage.Intent(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1, 0,
                "DEPARTURE", "1".repeat(64), content.sha256());
        var storage = DriverPhotoStorage.unavailable();
        assertThat(storage.mode()).isEqualTo(PolicyMode.UNCONFIRMED);
        for (org.assertj.core.api.ThrowableAssert.ThrowingCallable action : List.<org.assertj.core.api.ThrowableAssert.ThrowingCallable>of(
                () -> storage.putOnce(intent, content), () -> storage.read(ref), () -> storage.stat(ref),
                storage::inspect, () -> storage.quarantine(ref, "synthetic orphan"))) {
            assertThatThrownBy(action).isInstanceOfSatisfying(DriverPhotoFailure.class,
                    failure -> assertThat(failure.code()).isEqualTo("PHOTO_STORAGE_UNAVAILABLE"));
        }
    }

    static byte[] image(String format, int width, int height, boolean progressive) throws Exception {
        var image = new BufferedImage(width, height, format.equals("png") ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        var out = new ByteArrayOutputStream();
        if (!progressive) {
            assertThat(ImageIO.write(image, format, out)).isTrue();
        } else {
            var writer = ImageIO.getImageWritersByFormatName(format).next();
            try (var output = new MemoryCacheImageOutputStream(out)) {
                writer.setOutput(output); var params = writer.getDefaultWriteParam();
                params.setProgressiveMode(ImageWriteParam.MODE_DEFAULT);
                writer.write(null, new javax.imageio.IIOImage(image, null, null), params);
            } finally { writer.dispose(); }
        }
        return out.toByteArray();
    }

    private static byte[] padded(String format, byte[] original, int target) throws IOException {
        if (format.equals("png")) {
            int payload = target - original.length - 12;
            var out = new ByteArrayOutputStream(target); out.write(original, 0, original.length - 12);
            byte[] type = "teSt".getBytes(StandardCharsets.US_ASCII), body = new byte[payload];
            out.write(ByteBuffer.allocate(4).putInt(payload).array()); out.write(type); out.write(body);
            CRC32 crc = new CRC32(); crc.update(type); crc.update(body); out.write(ByteBuffer.allocate(4).putInt((int) crc.getValue()).array());
            out.write(original, original.length - 12, 12); return out.toByteArray();
        }
        var out = new ByteArrayOutputStream(target); out.write(original, 0, original.length - 2);
        int left = target - original.length;
        while (left > 0) {
            int total = Math.min(65537, left);
            if (left - total > 0 && left - total < 4) total -= 4;
            if (total < 4) throw new IllegalArgumentException("Padding not representable");
            out.write(255); out.write(254); out.write((total - 2) >>> 8); out.write((total - 2) & 255);
            out.write(new byte[total - 4]); left -= total;
        }
        out.write(255); out.write(217); return out.toByteArray();
    }

    private static byte[] concatenate(byte[] one, byte[] two) {
        byte[] both = Arrays.copyOf(one, one.length + two.length); System.arraycopy(two, 0, both, one.length, two.length); return both;
    }
    private static int marker(byte[] bytes, int marker) {
        for (int i = 0; i < bytes.length - 1; i++) if (Byte.toUnsignedInt(bytes[i]) == 255 && Byte.toUnsignedInt(bytes[i + 1]) == marker) return i;
        return -1;
    }
    private static int pngChunk(byte[] bytes, String type) {
        for (int at = 8; at < bytes.length;) {
            int size = ByteBuffer.wrap(bytes, at, 4).getInt();
            if (new String(bytes, at + 4, 4, StandardCharsets.US_ASCII).equals(type)) return at;
            at += size + 12;
        }
        throw new IllegalArgumentException("Missing PNG chunk");
    }
    private static byte[] replacePngChunk(byte[] original, int at, byte[] body) throws IOException {
        int oldSize = ByteBuffer.wrap(original, at, 4).getInt();
        byte[] type = Arrays.copyOfRange(original, at + 4, at + 8);
        var out = new ByteArrayOutputStream(); out.write(original, 0, at);
        out.write(ByteBuffer.allocate(4).putInt(body.length).array()); out.write(type); out.write(body);
        CRC32 crc = new CRC32(); crc.update(type); crc.update(body); out.write(ByteBuffer.allocate(4).putInt((int) crc.getValue()).array());
        out.write(original, at + oldSize + 12, original.length - at - oldSize - 12);
        return out.toByteArray();
    }
    private static void assertInvalid(byte[] bytes, String type) {
        assertThatThrownBy(() -> DriverPhotoValidator.validate(new ByteArrayInputStream(bytes), type)).isInstanceOf(DriverPhotoFailure.class);
    }
    private static void assertIntegrity(org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(DriverPhotoFailure.class,
                failure -> assertThat(failure.code()).isEqualTo("PHOTO_INTEGRITY_FAILURE"));
    }
    private static DriverPhotoStorage readable(byte[] bytes) {
        return new DriverPhotoStorage() {
            @Override public PolicyMode mode() { return PolicyMode.SYNTHETIC_TEST_ONLY; }
            @Override public ObjectRef putOnce(Intent intent, DriverPhotoContent content) { throw new UnsupportedOperationException(); }
            @Override public byte[] read(ObjectRef object) { return bytes.clone(); }
            @Override public List<StagedObject> inspect() { return List.of(); }
            @Override public void quarantine(ObjectRef object, String reason) { throw new UnsupportedOperationException(); }
        };
    }
}
