package io.bandface.installer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

import java.io.IOException;

public class XiaomiAuthTest {
    @Test
    public void sendsOptionalDeviceIdInAppVerifyWhilePreservingTheNonce() throws IOException {
        try (var auth = new XiaomiAuth()) {
            var legacy = XiaomiWire.decode(auth.hello(null));
            assertEquals(1, legacy.type());
            assertEquals(26, legacy.subtype());

            var appVerify = legacy.fields().message(3).message(30);
            assertEquals(16, appVerify.bytes(1).length);
            assertArrayEquals(new byte[0], appVerify.bytes(2));
            assertArrayEquals(auth.hello(null), auth.hello(" \t "));

            var identified = XiaomiWire.decode(auth.hello("  local-Device_ID:示例  "));
            assertEquals(legacy.type(), identified.type());
            assertEquals(legacy.subtype(), identified.subtype());
            var identifiedApp = identified.fields().message(3).message(30);
            assertArrayEquals(appVerify.bytes(1), identifiedApp.bytes(1));
            assertEquals("local-Device_ID:示例", identifiedApp.text(2));
        }
    }

    @Test
    public void deviceIdDoesNotReplaceVerificationOfTheBandHmac() throws IOException {
        try (var auth = new XiaomiAuth()) {
            auth.hello("local-device-id");
            var challenge = XiaomiWire.Fields.read(new XiaomiWire.Writer()
                    .bytes(1, new byte[16]).bytes(2, new byte[32]).finish());
            assertThrows(IOException.class,
                    () -> auth.confirm(new byte[16], challenge, 36, "Android", "EN"));
        }
    }
}
