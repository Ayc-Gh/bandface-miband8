package io.bandface.installer;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class M66NfcFirmwareTest {
    private static final int SIZE = 40_163_769;

    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void rejectsWrongVersionAndIncrementalPackageBeforeCaching() throws Exception {
        File cache = temporary.newFolder();
        byte[] otherVersion = header();
        otherVersion[0x0c] = '2';
        byte[] incremental = header();
        incremental[8] = 1;
        assertThrows(IOException.class, () -> importBytes(otherVersion, cache));
        assertThrows(IOException.class, () -> importBytes(incremental, cache));
        assertArrayEquals(new String[0], cache.list());
    }

    @Test
    public void removesCacheWhenPayloadIsTruncated() throws Exception {
        File cache = temporary.newFolder();
        IOException error = assertThrows(IOException.class, () -> importBytes(header(), cache));
        assertTrue(error.getMessage().contains("不完整"));
        assertArrayEquals(new String[0], cache.list());
    }

    @Test
    public void printableMetadataCannotAuthorizeAChangedImage() throws Exception {
        File cache = temporary.newFolder();
        byte[] header = header();
        try (InputStream input = new SequenceInputStream(new ByteArrayInputStream(header),
                zeroBytes(SIZE - header.length))) {
            IOException error = assertThrows(IOException.class, () -> M66NfcFirmware.importFile(input, cache));
            assertTrue(error.getMessage().contains("SHA-256"));
        }
        assertArrayEquals(new String[0], cache.list());
    }

    @Test
    public void abortsCopyAtExpectedLengthAndRemovesOversizedFile() throws Exception {
        File cache = temporary.newFolder();
        byte[] header = header();
        try (InputStream input = new SequenceInputStream(new ByteArrayInputStream(header),
                zeroBytes(SIZE - header.length + 1))) {
            IOException error = assertThrows(IOException.class, () -> M66NfcFirmware.importFile(input, cache));
            assertTrue(error.getMessage().contains("大小"));
        }
        assertArrayEquals(new String[0], cache.list());
    }

    private static void importBytes(byte[] bytes, File cache) throws IOException {
        try (InputStream input = new ByteArrayInputStream(bytes)) {
            M66NfcFirmware.importFile(input, cache).close();
        }
    }

    private static byte[] header() {
        ByteBuffer header = ByteBuffer.allocate(0x98).order(ByteOrder.LITTLE_ENDIAN);
        byte[] version = "1.8.124".getBytes(StandardCharsets.US_ASCII);
        header.putInt(0x12345678).putInt(6).putInt(2).put(version);
        header.position(0x4c);
        header.put(version);
        header.position(0x8c);
        header.putInt(0x1000).putInt(SIZE - 524).putInt(20);
        return header.array();
    }

    private static InputStream zeroBytes(int size) {
        return new InputStream() {
            private int remaining = size;

            @Override
            public int read() {
                if (remaining == 0) return -1;
                remaining--;
                return 0;
            }

            @Override
            public int read(byte[] buffer, int offset, int length) {
                if (length == 0) return 0;
                if (remaining == 0) return -1;
                int count = Math.min(remaining, length);
                Arrays.fill(buffer, offset, offset + count, (byte) 0);
                remaining -= count;
                return count;
            }
        };
    }
}
