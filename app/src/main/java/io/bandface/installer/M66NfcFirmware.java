package io.bandface.installer;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

/** An exact, previously verified full OTA image for Xiaomi Smart Band 8 NFC (M2240B1). */
final class M66NfcFirmware implements AutoCloseable {
    static final String MODEL = "M2240B1";
    static final String DEVICE_CODE = "miwear.watch.m66nfc";
    private static final String VERSION = "1.8.124";
    private static final int SIZE = 40_163_769;
    private static final String SHA256 = "987e8f5ffc5983b99c27eaee83e88776738266c2d4f689454b6ce0e172158535";
    private static final int HEADER_SIZE = 0x98;
    private static final int SIGNATURE_TRAILER_SIZE = 524;
    private static final byte[] VERSION_FIELD = Arrays.copyOf(VERSION.getBytes(StandardCharsets.US_ASCII), 64);

    private final File cacheFile;
    private final byte[] md5;
    private boolean closed;

    private M66NfcFirmware(File cacheFile, byte[] md5) {
        this.cacheFile = cacheFile;
        this.md5 = md5;
    }

    /** Reads the caller-owned input once and keeps the verified bytes in private app cache. */
    static M66NfcFirmware importFile(InputStream input, File cacheDirectory) throws IOException {
        byte[] header = new byte[HEADER_SIZE];
        try {
            new DataInputStream(input).readFully(header);
        } catch (EOFException e) {
            throw new IOException("固件文件不完整。", e);
        }
        checkHeader(header);

        MessageDigest sha256 = digest("SHA-256");
        MessageDigest md5 = digest("MD5");
        File cache = File.createTempFile("bandface-m66nfc-", ".ota", cacheDirectory);
        try {
            try (FileOutputStream output = new FileOutputStream(cache)) {
                output.write(header);
                sha256.update(header);
                md5.update(header);
                byte[] buffer = new byte[64 * 1024];
                int remaining = SIZE - header.length;
                while (remaining > 0) {
                    int count = input.read(buffer, 0, Math.min(remaining, buffer.length));
                    if (count <= 0) throw new IOException("固件文件不完整。");
                    output.write(buffer, 0, count);
                    sha256.update(buffer, 0, count);
                    md5.update(buffer, 0, count);
                    remaining -= count;
                }
                if (input.read() != -1) throw new IOException("固件文件大小与已核对的全量包不符。");
            }
            if (!SHA256.equals(hex(sha256.digest()))) {
                throw new IOException("固件 SHA-256 与已核对的小米手环 8 NFC 全量包不符。");
            }
            return new M66NfcFirmware(cache, md5.digest());
        } catch (IOException | RuntimeException | Error failure) {
            try {
                Files.deleteIfExists(cache.toPath());
            } catch (IOException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    private static void checkHeader(byte[] header) throws IOException {
        ByteBuffer fields = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        if (fields.getInt(0) != 0x12345678 || fields.getInt(4) != 6 || fields.getInt(8) != 2
                || !Arrays.equals(Arrays.copyOfRange(header, 0x0c, 0x4c), VERSION_FIELD)
                || !Arrays.equals(Arrays.copyOfRange(header, 0x4c, 0x8c), VERSION_FIELD)
                || fields.getInt(0x8c) != 0x1000 || fields.getInt(0x90) != SIZE - SIGNATURE_TRAILER_SIZE
                || fields.getInt(0x94) != 20) {
            throw new IOException("请选择已核对的小米手环 8 NFC 1.8.124 全量固件。");
        }
    }

    private static MessageDigest digest(String algorithm) {
        try {
            return MessageDigest.getInstance(algorithm);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Required digest provider is unavailable", e);
        }
    }

    private static String hex(byte[] digest) {
        StringBuilder value = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            value.append(Character.forDigit((b & 0xff) >>> 4, 16));
            value.append(Character.forDigit(b & 0x0f, 16));
        }
        return value.toString();
    }

    String version() {
        return VERSION;
    }

    int size() {
        return SIZE;
    }

    String sha256() {
        return SHA256;
    }

    byte[] md5() {
        return md5.clone();
    }

    synchronized InputStream open() throws IOException {
        if (closed) throw new IOException("固件缓存已关闭，请重新导入。");
        return new FileInputStream(cacheFile);
    }

    @Override
    public synchronized void close() throws IOException {
        if (closed) return;
        Files.deleteIfExists(cacheFile.toPath());
        closed = true;
    }
}
