package com.xksystem.logistics.support;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.UUID;

/** Private test-input inventory; its contents must never enter reports or Git. */
public final class Driver005Credentials {
    public static final Path INVENTORY = Path.of("/tmp/xk-lg-prd-005-owned/generated-it-credentials.jsonl");
    private Driver005Credentials() {}
    public static synchronized String password() {
        String value = "Synthetic!" + UUID.randomUUID();
        try {
            if (!Files.isDirectory(INVENTORY.getParent(), LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(INVENTORY.getParent()) || Files.isSymbolicLink(INVENTORY)) {
                throw new IllegalStateException("Private005 input root is unavailable");
            }
            byte[] row = ("{\"password\":\"" + value + "\"}\n").getBytes(StandardCharsets.UTF_8);
            try (var channel = FileChannel.open(INVENTORY, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS); var ignored = channel.lock()) {
                ByteBuffer buffer = ByteBuffer.wrap(row); while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            Files.setPosixFilePermissions(INVENTORY, PosixFilePermissions.fromString("rw-------"));
            return value;
        } catch (IOException failure) { throw new IllegalStateException("Could not preserve private005 input inventory", failure); }
    }
}
