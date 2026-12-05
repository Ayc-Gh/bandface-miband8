package io.bandface.installer;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

public class PairingLogZipTest {
    private static final String FIRST = "0123456789abcdef0123456789abcdef";
    private static final String SECOND = "fedcba9876543210fedcba9876543210";
    private static final String BAND = "12:34:56:AB:CD:EF";
    private static final String OTHER = "12:34:56:AB:CD:EE";

    @Test
    public void extractsOneKeyFromCurrentAndRotatedLogs() throws IOException {
        var result = read(Map.of(
                "XiaomiFit.device.log", "{\"encryptKey\":\"0x" + FIRST + "\"}",
                "export/XiaomiFit.device.log.bak.1", "auth_key=" + FIRST.toUpperCase(java.util.Locale.ROOT),
                "other.txt", "token=" + SECOND), null);

        assertEquals(PairingLogZip.Kind.FOUND, result.kind());
        assertEquals(FIRST, result.key());
        assertEquals("FOUND", result.toString());
    }

    @Test
    public void usesOnlyAnUnambiguousAddressMatchBetweenDifferentKeys() throws IOException {
        Map<String, String> log = Map.of("Transfer.device.log",
                "device " + OTHER + " encryptKey=" + SECOND + "\n"
                        + "device " + BAND + " authKey=" + FIRST);

        var result = read(log, BAND.toLowerCase(java.util.Locale.ROOT));
        assertEquals(PairingLogZip.Kind.FOUND, result.kind());
        assertEquals(FIRST, result.key());
        assertEquals(BAND, result.address());
        assertEquals(PairingLogZip.Kind.AMBIGUOUS, read(log, null).kind());
    }

    @Test
    public void doesNotFillKeysForAnotherAddressOrMultipleKeysForTheSameAddress() throws IOException {
        var otherDevice = read(Map.of("XiaomiFit.device.log", OTHER + " authKey=" + FIRST), BAND);
        assertEquals(PairingLogZip.Kind.OTHER_DEVICE, otherDevice.kind());
        assertNull(otherDevice.key());

        var twoKeys = read(Map.of("XiaomiFit.device.log", BAND + " authKey=" + FIRST + "\n"
                + BAND + " encryptKey=" + SECOND), BAND);
        assertEquals(PairingLogZip.Kind.AMBIGUOUS, twoKeys.kind());
        assertNull(twoKeys.key());
    }

    @Test
    public void usesCurrentDeviceRecordBeforeRotatedRecordForTheSameBand() throws IOException {
        Map<String, String> logs = Map.of(
                "XiaomiFit.main.log", deviceRecord(FIRST, BAND),
                "XiaomiFit.main.log.bak.1", deviceRecord(SECOND, BAND).replace("\n", "\r\n"));
        for (String target : new String[]{BAND, null}) {
            var result = read(logs, target);
            assertEquals(PairingLogZip.Kind.FOUND, result.kind());
            assertEquals(FIRST, result.key());
            assertEquals(BAND, result.address());
        }
    }

    @Test
    public void handlesRedactedAddressInXiaomiExport() throws IOException {
        Map<String, String> logs = Map.of(
                "XiaomiFit.main.log", deviceRecord(FIRST, "CD:EF"),
                "XiaomiFit.main.log.bak.1", deviceRecord(SECOND, BAND));

        assertEquals(FIRST, read(logs, BAND).key());
        assertEquals(FIRST, read(logs, null).key());
        assertEquals(PairingLogZip.Kind.AMBIGUOUS, read(logs, OTHER).kind());
        assertEquals(PairingLogZip.Kind.OTHER_DEVICE,
                read(Map.of("XiaomiFit.main.log", deviceRecord(FIRST, "CD:EF")), OTHER).kind());
    }

    @Test
    public void neverAssociatesKeysAcrossAdjacentJsonObjects() throws IOException {
        String log = "{\n    \"encryptKey\": \"" + SECOND + "\"\n},\n"
                + "{\n    \"mac\": \"" + BAND + "\"\n},\n" + deviceRecord(FIRST, OTHER);
        var result = read(Map.of("XiaomiFit.main.log", log), BAND);
        assertEquals(PairingLogZip.Kind.AMBIGUOUS, result.kind());
        assertNull(result.key());
    }

    @Test
    public void ignoresGenericTokensAndKeyPrefixesInLongerValues() throws IOException {
        var result = read(Map.of("XiaomiFit.device.log", "sessionToken=" + FIRST + "\n"
                + "encryptKey=" + FIRST + "9\n"
                + "other_authKey:" + FIRST), BAND);
        assertEquals(PairingLogZip.Kind.NO_KEY, result.kind());
        assertNull(result.key());
    }

    @Test
    public void skipsOversizeLinesAndContinuesWithFollowingRecords() throws IOException {
        var result = read(Map.of("XiaomiFit.device.log", "x".repeat(65537) + " authKey=" + SECOND
                + "\n{\\\"encryptKey\\\":\\\"" + FIRST + "\\\"}"), null);
        assertEquals(PairingLogZip.Kind.FOUND, result.kind());
        assertEquals(FIRST, result.key());
    }

    @Test
    public void rejectsNonZipInputAndLimitsEntryCountEvenForSkippedFiles() throws IOException {
        assertThrows(PairingLogZip.InvalidArchive.class,
                () -> PairingLogZip.read(new ByteArrayInputStream(new byte[]{1, 2, 3, 4}), null));

        Map<String, String> entries = new java.util.LinkedHashMap<>();
        for (int i = 0; i < 257; i++) entries.put(i + ".bin", "");
        assertThrows(PairingLogZip.InvalidArchive.class, () -> read(entries, null));
    }

    private static PairingLogZip.Result read(Map<String, String> entries, String address) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (var item : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(item.getKey()));
                zip.write(item.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return PairingLogZip.read(new ByteArrayInputStream(bytes.toByteArray()), address);
    }

    private static String deviceRecord(String key, String address) {
        return "{\n    \"randomMac\": \"11:22:33:44:55:66\",\n"
                + "    \"encryptKey\": \"" + key + "\",\n"
                + "    \"mac\": \"" + address + "\"\n}";
    }
}
