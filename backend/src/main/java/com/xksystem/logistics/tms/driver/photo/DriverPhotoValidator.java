package com.xksystem.logistics.tms.driver.photo;

import com.xksystem.logistics.tms.evidence.EvidenceFailure;
import com.xksystem.logistics.tms.evidence.ExecutionEvidencePolicy;
import com.xksystem.logistics.tms.evidence.PngEvidenceValidator;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.MemoryCacheImageInputStream;

/**
 * Bounded original-byte engineering validation, not operational, legal or malware
 * approval. Reuses the unchanged legacy strict PNG primitive after checking the
 * new independent per-side bound; no v1 photo limits or data model are changed.
 */
public final class DriverPhotoValidator {
    public static final int MAX_BYTES = 5 * 1024 * 1024;
    public static final int MAX_SIDE = 4096;
    public static final int MAX_PHOTOS_PER_MILESTONE = 5;
    private static final byte[] PNG = {(byte) 137, 80, 78, 71, 13, 10, 26, 10};

    private DriverPhotoValidator() {}

    /** Never trusts Content-Length and consumes at most the cap plus one byte. */
    public static DriverPhotoContent validate(InputStream source, String claimedContentType) {
        if (source == null || !("image/png".equals(claimedContentType) || "image/jpeg".equals(claimedContentType))) {
            throw DriverPhotoFailure.invalid();
        }
        byte[] bytes = bounded(source);
        int[] dimensions;
        if ("image/png".equals(claimedContentType)) {
            dimensions = png(bytes);
        } else {
            dimensions = jpeg(bytes);
        }
        return new DriverPhotoContent(bytes, claimedContentType, dimensions[0], dimensions[1], digest(bytes));
    }

    /** Validate the returned actual bytes, not merely provider metadata or MIME. */
    public static DriverPhotoContent readVerified(DriverPhotoStorage storage, DriverPhotoStorage.ObjectRef object,
            String expectedContentType, int expectedWidth, int expectedHeight) {
        byte[] bytes = storage.read(object);
        if (bytes == null || bytes.length != object.bytes()) throw DriverPhotoFailure.integrity();
        bytes = bytes.clone();
        if (!digest(bytes).equals(object.sha256())) {
            throw DriverPhotoFailure.integrity();
        }
        try {
            var content = validate(new ByteArrayInputStream(bytes), expectedContentType);
            if (content.width() != expectedWidth || content.height() != expectedHeight) throw DriverPhotoFailure.integrity();
            return content;
        } catch (DriverPhotoFailure invalid) {
            throw DriverPhotoFailure.integrity();
        }
    }

    public static String digest(byte[] content) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 unavailable", impossible); }
    }

    private static byte[] bounded(InputStream source) {
        var output = new ByteArrayOutputStream(8192);
        var buffer = new byte[8192];
        int total = 0;
        try {
            while (true) {
                int read = source.read(buffer, 0, Math.min(buffer.length, MAX_BYTES + 1 - total));
                if (read < 0) break;
                if (read == 0) {
                    int one = source.read();
                    if (one < 0) break;
                    output.write(one); total++;
                } else {
                    output.write(buffer, 0, read); total += read;
                }
                if (total > MAX_BYTES) throw DriverPhotoFailure.tooLarge();
            }
        } catch (IOException failure) {
            throw DriverPhotoFailure.invalid();
        }
        if (total == 0) throw DriverPhotoFailure.invalid();
        return output.toByteArray();
    }

    private static int[] png(byte[] bytes) {
        if (bytes.length < 33 || !Arrays.equals(Arrays.copyOf(bytes, PNG.length), PNG)) throw DriverPhotoFailure.invalid();
        int width = ByteBuffer.wrap(bytes, 16, 4).getInt(), height = ByteBuffer.wrap(bytes, 20, 4).getInt();
        dimensions(width, height);
        try {
            PngEvidenceValidator.validate(bytes, new ExecutionEvidencePolicy.Requirements(0, List.of("image/png"),
                    MAX_BYTES, (long) MAX_SIDE * MAX_SIDE));
        } catch (EvidenceFailure | IllegalArgumentException | IndexOutOfBoundsException failure) { throw DriverPhotoFailure.invalid(); }
        pngDatastream(bytes, width, height);
        return new int[] {width, height};
    }

    /** Image readers may tolerate bytes after a zlib stream; evidence must not. */
    private static void pngDatastream(byte[] bytes, int width, int height) {
        int depth = u(bytes[24]), color = u(bytes[25]), interlace = u(bytes[28]);
        int channels = switch (color) { case 0, 3 -> 1; case 2 -> 3; case 4 -> 2; case 6 -> 4; default -> 0; };
        boolean validDepth = switch (color) {
            case 0 -> depth == 1 || depth == 2 || depth == 4 || depth == 8 || depth == 16;
            case 3 -> depth == 1 || depth == 2 || depth == 4 || depth == 8;
            case 2, 4, 6 -> depth == 8 || depth == 16;
            default -> false;
        };
        if (!validDepth || channels == 0 || interlace > 1) throw DriverPhotoFailure.invalid();
        long expected = 0;
        if (interlace == 0) {
            expected = scanlineBytes(width, height, channels, depth);
        } else {
            int[] x = {0, 4, 0, 2, 0, 1, 0}, y = {0, 0, 4, 0, 2, 0, 1};
            int[] dx = {8, 8, 4, 4, 2, 2, 1}, dy = {8, 8, 8, 4, 4, 2, 2};
            for (int i = 0; i < x.length; i++) {
                int passWidth = width <= x[i] ? 0 : (width - x[i] + dx[i] - 1) / dx[i];
                int passHeight = height <= y[i] ? 0 : (height - y[i] + dy[i] - 1) / dy[i];
                if (passWidth > 0 && passHeight > 0) expected += scanlineBytes(passWidth, passHeight, channels, depth);
            }
        }
        var compressed = new ByteArrayOutputStream();
        for (int at = 8; at < bytes.length;) {
            int size = ByteBuffer.wrap(bytes, at, 4).getInt();
            if (size < 0 || size > bytes.length - at - 12) throw DriverPhotoFailure.invalid();
            if (bytes[at + 4] == 'I' && bytes[at + 5] == 'D' && bytes[at + 6] == 'A' && bytes[at + 7] == 'T') {
                compressed.write(bytes, at + 8, size);
            }
            at += size + 12;
        }
        var inflater = new Inflater();
        try {
            inflater.setInput(compressed.toByteArray());
            byte[] output = new byte[8192]; long actual = 0;
            while (!inflater.finished()) {
                int read = inflater.inflate(output);
                actual += read;
                if (actual > expected || read == 0 && !inflater.finished()) throw DriverPhotoFailure.invalid();
            }
            if (actual != expected || inflater.getRemaining() != 0) throw DriverPhotoFailure.invalid();
        } catch (DataFormatException failure) { throw DriverPhotoFailure.invalid(); }
        finally { inflater.end(); }
    }

    private static long scanlineBytes(int width, int height, int channels, int depth) {
        return (((long) width * channels * depth + 7) / 8 + 1) * height;
    }

    private static int[] jpeg(byte[] bytes) {
        if (bytes.length < 4 || u(bytes[0]) != 255 || u(bytes[1]) != 216) throw DriverPhotoFailure.invalid();
        int position = 2, width = 0, height = 0, components = 0;
        boolean frame = false, scan = false, ended = false;
        while (position < bytes.length) {
            if (u(bytes[position++]) != 255) throw DriverPhotoFailure.invalid();
            while (position < bytes.length && u(bytes[position]) == 255) position++;
            if (position >= bytes.length) throw DriverPhotoFailure.invalid();
            int marker = u(bytes[position++]);
            if (marker == 217) {
                if (!frame || !scan || position != bytes.length) throw DriverPhotoFailure.invalid();
                ended = true; break;
            }
            if (!(marker == 192 || marker == 193 || marker == 194 || marker == 196 || marker == 219
                    || marker == 221 || marker == 218 || marker == 254 || marker >= 224 && marker <= 239)) {
                throw DriverPhotoFailure.invalid();
            }
            if (bytes.length - position < 2) throw DriverPhotoFailure.invalid();
            int length = word(bytes, position);
            if (length < 2 || length > bytes.length - position) throw DriverPhotoFailure.invalid();
            int end = position + length;
            if (marker == 192 || marker == 193 || marker == 194) {
                if (frame || length < 11) throw DriverPhotoFailure.invalid();
                components = u(bytes[position + 7]);
                if (components < 1 || components > 4 || length != 8 + 3 * components) throw DriverPhotoFailure.invalid();
                height = word(bytes, position + 3); width = word(bytes, position + 5);
                dimensions(width, height); frame = true;
            } else if (marker == 218) {
                if (!frame || length < 6) throw DriverPhotoFailure.invalid();
                int count = u(bytes[position + 2]);
                if (count < 1 || count > components || length != 6 + 2 * count) throw DriverPhotoFailure.invalid();
                scan = true;
            } else if (marker == 221 && length != 4) {
                throw DriverPhotoFailure.invalid();
            }
            position = end;
            if (marker == 218) {
                boolean nextMarker = false;
                while (position < bytes.length) {
                    if (u(bytes[position++]) != 255) continue;
                    int start = position - 1;
                    while (position < bytes.length && u(bytes[position]) == 255) position++;
                    if (position >= bytes.length) throw DriverPhotoFailure.invalid();
                    int code = u(bytes[position++]);
                    if (code == 0 || code >= 208 && code <= 215) continue;
                    position = start; nextMarker = true; break;
                }
                if (!nextMarker) throw DriverPhotoFailure.invalid();
            }
        }
        if (!ended) throw DriverPhotoFailure.invalid();
        decodeJpeg(bytes, width, height);
        return new int[] {width, height};
    }

    private static void decodeJpeg(byte[] bytes, int width, int height) {
        var readers = ImageIO.getImageReadersByFormatName("JPEG");
        if (!readers.hasNext()) throw new IllegalStateException("JPEG decoder unavailable");
        ImageReader reader = readers.next();
        boolean[] warning = {false};
        reader.addIIOReadWarningListener((source, message) -> warning[0] = true);
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            reader.setInput(input, false, true);
            if (reader.getWidth(0) != width || reader.getHeight(0) != height || reader.getNumImages(true) != 1) {
                throw DriverPhotoFailure.invalid();
            }
            BufferedImage image = reader.read(0);
            if (warning[0] || image == null || image.getWidth() != width || image.getHeight() != height) {
                throw DriverPhotoFailure.invalid();
            }
        } catch (IOException | RuntimeException failure) {
            throw DriverPhotoFailure.invalid();
        } finally { reader.dispose(); }
    }

    private static void dimensions(int width, int height) {
        if (width < 1 || height < 1 || width > MAX_SIDE || height > MAX_SIDE) throw DriverPhotoFailure.invalid();
    }

    private static int word(byte[] bytes, int at) { return u(bytes[at]) * 256 + u(bytes[at + 1]); }
    private static int u(byte value) { return Byte.toUnsignedInt(value); }
}
