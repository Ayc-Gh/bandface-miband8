package io.bandface.installer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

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
    public void rejectsTruncatedPreviewAndUnsupportedAspectRatio() {
        assertThrows(IOException.class, () -> WatchfaceFile.parse(new byte[]{0x5a, (byte) 0xa5}, "broken.bin"));
        assertThrows(IOException.class, () -> WatchfaceFile.parse(fixture(240, 240), "square.bin"));
        byte[] broken = fixture(122, 310);
        ByteBuffer.wrap(broken).order(ByteOrder.LITTLE_ENDIAN).putInt(0xa8 + 8, Integer.MAX_VALUE);
        assertThrows(IOException.class, () -> WatchfaceFile.parse(broken, "broken.bin"));
    }

    @Test
    public void matchesTheSelectedBandAndAcceptsScaledPreviews() throws IOException {
        WatchfaceFile previous = WatchfaceFile.parse(fixture(122, 310), "band8.bin");
        WatchfaceFile newer = WatchfaceFile.parse(fixture(212, 520), "band10.bin");
        WatchfaceFile pro = WatchfaceFile.parse(fixture(230, 328), "band9pro.bin");
        WatchfaceFile active = WatchfaceFile.parse(fixture(172, 320), "active.bin");
        assertTrue(previous.matches(BandModel.BAND_8));
        assertFalse(previous.matches(BandModel.BAND_10));
        assertTrue(newer.matches(BandModel.BAND_11));
        assertFalse(newer.matches(BandModel.BAND_9));
        assertTrue(pro.matches(BandModel.BAND_9_PRO));
        assertTrue(pro.matches(BandModel.BAND_8_PRO));
        assertFalse(previous.matches(BandModel.BAND_8_PRO));
        assertFalse(pro.matches(BandModel.BAND_9_ACTIVE));
        assertTrue(active.matches(BandModel.BAND_8_ACTIVE));
        assertTrue(active.matches(BandModel.BAND_11_ACTIVE));
    }

    @Test
    public void recognizesV3WithoutAllowingItToBeSentAsV2() {
        byte[] v3 = {0, 0, 6, 7, 0, 2, 0, 1};
        IOException error = assertThrows(IOException.class, () -> WatchfaceFile.parse(v3, "face.bin"));
        assertTrue(error.getMessage().contains("v3"));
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
