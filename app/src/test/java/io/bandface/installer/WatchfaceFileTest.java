package io.bandface.installer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

public class WatchfaceFileTest {
    @Test
    public void readsNumericIdAndPreviewDimensionsWithoutTreatingExtensionAsFormat() throws IOException {
        WatchfaceFile result = WatchfaceFile.parse(fixture(122, 310), "example.face");
        assertEquals("81234", result.id());
        assertEquals("Fixture", result.title());
        assertEquals(122, result.width());
        assertEquals(310, result.height());
    }

    @Test
    public void rejectsTruncatedPreviewAndProSizedPreview() {
        assertThrows(IOException.class, () -> WatchfaceFile.parse(new byte[]{0x5a, (byte) 0xa5}, "broken.bin"));
        assertThrows(IOException.class, () -> WatchfaceFile.parse(fixture(336, 480), "pro.bin"));
        byte[] broken = fixture(122, 310);
        ByteBuffer.wrap(broken).order(ByteOrder.LITTLE_ENDIAN).putInt(0xa8 + 8, Integer.MAX_VALUE);
        assertThrows(IOException.class, () -> WatchfaceFile.parse(broken, "broken.bin"));
    }

    private static byte[] fixture(int width, int height) {
        ByteBuffer bytes = ByteBuffer.allocate(0xa8 + 13).order(ByteOrder.LITTLE_ENDIAN);
        bytes.put((byte) 0x5a).put((byte) 0xa5).putInt(0x20, 0xa8);
        bytes.position(0x28);
        bytes.put("81234".getBytes(StandardCharsets.US_ASCII));
        bytes.position(0x68);
        bytes.put("Fixture".getBytes(StandardCharsets.UTF_8));
        bytes.position(0xa8);
        bytes.put((byte) 99).put((byte) 0).putShort((short) 0)
                .putShort((short) width).putShort((short) height).putInt(1);
        return bytes.array();
    }
}
