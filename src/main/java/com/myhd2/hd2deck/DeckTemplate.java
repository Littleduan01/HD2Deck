package com.myhd2.hd2deck;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

/** IO worker only. A slot is handed to Bukkit only after both files are closed. */
final class DeckTemplate {
    private static final String REGION = "r.0.0.mca";
    private static final String MARKER = ".hd2deck-r31";
    private static final int SECTOR = 4096;
    private static final byte[] UUID_TAG = {11, 0, 4, 'U', 'U', 'I', 'D', 0, 0, 0, 4};
    private final byte[] blocks = read("region");
    private final byte[] displays = read("entities");

    DeckTemplate() throws IOException {}

    private static byte[] read(String type) throws IOException {
        String path = "/Eclipse-R3.1/" + type + "/" + REGION;
        try (InputStream input = DeckTemplate.class.getResourceAsStream(path)) {
            if (input == null) throw new IOException("Missing " + path);
            return input.readAllBytes();
        }
    }

    void prepare(Path root, String name) throws IOException {
        if (!name.matches("hd2deck_r31_[0-9]+")) throw new IOException("Invalid deck slot");
        Path dir = root.resolve(name);
        Path marker = dir.resolve(MARKER);
        if (Files.notExists(dir, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(dir);
            Files.writeString(marker, name, StandardOpenOption.CREATE_NEW);
        }
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)
                || !Files.readString(marker).equals(name)) {
            throw new IOException("Refusing unmanaged world " + name);
        }
        publish(dir.resolve("region"), blocks);
        publish(dir.resolve("entities"), uniqueDisplays());
    }

    private static void publish(Path dir, byte[] region) throws IOException {
        if (Files.notExists(dir, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(dir);
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid directory " + dir);
        Path tmp = Files.createTempFile(dir, ".deck-", ".tmp");
        try {
            Files.write(tmp, region);
            Files.move(tmp, dir.resolve(REGION), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    // Only for the SHA-pinned R3.1 display-only region. Give every copy new
    // entity identities, including on reuse. Preserve all transforms and tags.
    private byte[] uniqueDisplays() throws IOException {
        ByteBuffer source = ByteBuffer.wrap(displays);
        ByteBuffer header = ByteBuffer.allocate(2 * SECTOR);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        DataOutputStream output = new DataOutputStream(body);
        int count = 0;
        for (int i = 0; i < SECTOR; i += 4) {
            int start = (source.getInt(i) >>> 8) * SECTOR;
            if (start == 0) continue;
            if (displays[start + 4] != 2) throw new IOException("Expected zlib display region");
            byte[] nbt;
            try (var in = new InflaterInputStream(new ByteArrayInputStream(
                    displays, start + 5, source.getInt(start) - 1))) {
                nbt = in.readAllBytes();
            }
            ByteBuffer data = ByteBuffer.wrap(nbt);
            for (int j = 0; j <= nbt.length - UUID_TAG.length - 16; j++) {
                if (!java.util.Arrays.equals(nbt, j, j + UUID_TAG.length, UUID_TAG, 0, UUID_TAG.length)) continue;
                UUID id = UUID.randomUUID();
                data.position(j + UUID_TAG.length).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
                j = data.position() - 1;
                count++;
            }
            var chunk = new ByteArrayOutputStream();
            try (var deflater = new DeflaterOutputStream(chunk)) { deflater.write(nbt); }
            int sectors = (chunk.size() + 5 + SECTOR - 1) / SECTOR;
            header.putInt(i, ((body.size() / SECTOR + 2) << 8) | sectors);
            header.putInt(SECTOR + i, source.getInt(SECTOR + i));
            output.writeInt(chunk.size() + 1);
            output.writeByte(2);
            chunk.writeTo(output);
            output.write(new byte[sectors * SECTOR - chunk.size() - 5]);
        }
        if (count != 558) throw new IOException("Expected 505 item displays and 53 terminals, found " + count);
        return ByteBuffer.allocate(header.capacity() + body.size()).put(header.array()).put(body.toByteArray()).array();
    }
}
