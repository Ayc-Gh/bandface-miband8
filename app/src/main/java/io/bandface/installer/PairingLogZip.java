package io.bandface.installer;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

final class PairingLogZip {
    private static final int MAX_ENTRIES = 256;
    private static final int MAX_TOTAL_BYTES = 128 * 1024 * 1024;
    private static final int MAX_LINE_BYTES = 64 * 1024;
    private static final int MAX_KEYS = 64;
    private static final Pattern LOG_FILE =
            Pattern.compile("(?i)\\.(?:log(?:\\.[a-z0-9]+)*|txt)$");
    private static final Pattern DEVICE_KEY = Pattern.compile(
            "(?i)(?<![a-z0-9_])(?:encrypt_?key|auth_?key|huamiauth_?key)[\"']?"
                    + "\\s*[:=]\\s*[\"']?(?:0x)?([a-f0-9]{32})(?![a-z0-9_])");
    private static final Pattern ADDRESS = Pattern.compile(
            "(?i)(?<![a-f0-9:])(?:[a-f0-9]{2}:){5}[a-f0-9]{2}(?![a-f0-9:])");
    private static final Pattern JSON_PROPERTY =
            Pattern.compile("^( *)\"[a-zA-Z0-9_]+\"\\s*:\\s*[^\\s\\[{].*$");
    private static final Pattern DEVICE_ADDRESS = Pattern.compile(
            "(?i)\"(?:mac|deviceMac|bleMac|bluetoothAddress)\"\\s*:\\s*\""
                    + "((?:[a-f0-9]{2}:){1,5}[a-f0-9]{2})\"");

    enum Kind { FOUND, NO_KEY, AMBIGUOUS, OTHER_DEVICE }

    record Result(Kind kind, String key, String address) {
        @Override
        public String toString() {
            return kind.name();
        }
    }

    static final class InvalidArchive extends IOException {
        InvalidArchive(String message) {
            super(message);
        }
    }

    static Result read(InputStream source, String selectedAddress) throws IOException {
        BufferedInputStream buffered = new BufferedInputStream(source);
        buffered.mark(4);
        if (buffered.read() != 'P' || buffered.read() != 'K') throw wrongFormat();
        int third = buffered.read();
        int fourth = buffered.read();
        if (!(third == 3 && fourth == 4) && !(third == 5 && fourth == 6)) throw wrongFormat();
        buffered.reset();

        Map<String, Evidence> candidates = new HashMap<>();
        String target = selectedAddress == null ? null : selectedAddress.toUpperCase(Locale.ROOT);
        byte[] block = new byte[8192];
        int remaining = MAX_TOTAL_BYTES;
        try (ZipInputStream zip = new ZipInputStream(buffered)) {
            ZipEntry entry;
            int entries = 0;
            while ((entry = zip.getNextEntry()) != null) {
                if (++entries > MAX_ENTRIES || entry.getSize() > remaining) throw tooLarge();
                String name = entry.getName();
                LogLines lines = !entry.isDirectory() && LOG_FILE.matcher(name).find()
                        ? new LogLines(candidates, target, name.toLowerCase(Locale.ROOT).endsWith(".log")) : null;
                int count;
                // Drain skipped entries through the same byte budget before advancing the ZIP.
                while ((count = zip.read(block)) != -1) {
                    remaining -= count;
                    if (remaining < 0) throw tooLarge();
                    if (Thread.currentThread().isInterrupted()) throw new IOException("导入已中断。");
                    if (lines != null) lines.accept(block, count);
                }
                if (lines != null) lines.finishEntry();
            }
        }
        return choose(candidates, target);
    }

    private static Result choose(Map<String, Evidence> candidates, String target) {
        if (candidates.isEmpty()) return new Result(Kind.NO_KEY, null, null);
        String address = target;
        if (address == null && candidates.size() > 1) {
            // Without a selection, use rotation order only when all candidates belong to one device.
            for (Evidence evidence : candidates.values()) {
                if (evidence.address == null || evidence.multipleAddresses
                        || (address != null && !matchesAddress(address, evidence.address)
                        && !matchesAddress(evidence.address, address))) {
                    return new Result(Kind.AMBIGUOUS, null, null);
                }
                if (address == null || evidence.address.length() > address.length()) {
                    address = evidence.address;
                }
            }
        }
        if (address != null) {
            String currentKey = null;
            String matchingKey = null;
            boolean multipleMatches = false;
            for (var candidate : candidates.entrySet()) {
                Evidence evidence = candidate.getValue();
                boolean matches = target != null ? evidence.matchesTarget
                        : matchesAddress(address, evidence.address);
                if (!matches) continue;
                boolean current = target != null ? evidence.matchesTargetInCurrent : evidence.inCurrentLog;
                if (current) {
                    if (currentKey != null) return new Result(Kind.AMBIGUOUS, null, null);
                    currentKey = candidate.getKey();
                }
                if (matchingKey != null) multipleMatches = true;
                matchingKey = candidate.getKey();
            }
            if (currentKey != null) return new Result(Kind.FOUND, currentKey, address);
            if (multipleMatches) return new Result(Kind.AMBIGUOUS, null, null);
            if (matchingKey != null) return new Result(Kind.FOUND, matchingKey, address);
        }
        if (candidates.size() > 1) return new Result(Kind.AMBIGUOUS, null, null);

        var only = candidates.entrySet().iterator().next();
        Evidence evidence = only.getValue();
        if (target != null && evidence.address != null) return new Result(Kind.OTHER_DEVICE, null, null);
        address = evidence.multipleAddresses ? null : evidence.address;
        return new Result(Kind.FOUND, only.getKey(), address == null ? target : address);
    }

    // Xiaomi exports can redact the leading octets in the device's MAC field.
    static boolean matchesAddress(String address, String loggedAddress) {
        if (address == null || loggedAddress == null) return false;
        if (address.equalsIgnoreCase(loggedAddress)) return true;
        int start = address.length() - loggedAddress.length();
        return start > 0 && address.charAt(start - 1) == ':'
                && address.regionMatches(true, start, loggedAddress, 0, loggedAddress.length());
    }

    private static InvalidArchive wrongFormat() {
        return new InvalidArchive("请选择小米运动健康导出的日志 ZIP。");
    }

    private static InvalidArchive tooLarge() {
        return new InvalidArchive("日志 ZIP 内容过多，请选择较小的日志包。");
    }

    private static final class Evidence {
        private String address;
        private boolean multipleAddresses;
        private boolean matchesTarget;
        private boolean inCurrentLog;
        private boolean matchesTargetInCurrent;

        void observe(String observed, String target, boolean currentLog) {
            if (address == null || matchesAddress(observed, address)) address = observed;
            else if (!matchesAddress(address, observed)) multipleAddresses = true;
            if (currentLog) inCurrentLog = true;
            if (matchesAddress(target, observed)) {
                matchesTarget = true;
                if (currentLog) matchesTargetInCurrent = true;
            }
        }
    }

    private static final class LogLines {
        private final Map<String, Evidence> candidates;
        private final String target;
        private final boolean currentLog;
        private final ByteArrayOutputStream line = new ByteArrayOutputStream();
        private boolean skipping;
        private int propertyIndent = -1;
        private String recordKey;
        private String recordAddress;
        private boolean recordAmbiguous;

        LogLines(Map<String, Evidence> candidates, String target, boolean currentLog) {
            this.candidates = candidates;
            this.target = target;
            this.currentLog = currentLog;
        }

        void accept(byte[] block, int count) throws IOException {
            int start = 0;
            for (int i = 0; i < count; i++) {
                if (block[i] != '\n') continue;
                append(block, start, i - start);
                finishLine();
                start = i + 1;
            }
            append(block, start, count - start);
        }

        private void append(byte[] block, int start, int length) {
            if (skipping) return;
            if (length > MAX_LINE_BYTES - line.size()) {
                line.reset();
                skipping = true;
                return;
            }
            line.write(block, start, length);
        }

        void finishLine() throws IOException {
            if (!skipping && line.size() > 0) {
                byte[] bytes = line.toByteArray();
                int length = bytes[bytes.length - 1] == '\r' ? bytes.length - 1 : bytes.length;
                String text = new String(bytes, 0, length, StandardCharsets.UTF_8).replace("\\\"", "\"");
                inspect(text);
            } else {
                finishRecord();
            }
            line.reset();
            skipping = false;
        }

        void finishEntry() throws IOException {
            finishLine();
            finishRecord();
        }

        private void inspect(String text) throws IOException {
            var property = JSON_PROPERTY.matcher(text);
            boolean isProperty = property.matches();
            int indent = isProperty ? property.end(1) : -1;
            if (indent != propertyIndent || !isProperty) finishRecord();
            propertyIndent = indent;

            var keys = DEVICE_KEY.matcher(text);
            String lineKey = null;
            boolean multipleKeys = false;
            while (keys.find()) {
                String key = keys.group(1).toLowerCase(Locale.ROOT);
                candidates.computeIfAbsent(key, ignored -> new Evidence());
                if (candidates.size() > MAX_KEYS) throw tooLarge();
                if (lineKey == null) lineKey = key;
                else if (!lineKey.equals(key)) multipleKeys = true;
            }
            var explicitAddress = DEVICE_ADDRESS.matcher(text);
            String address = explicitAddress.find() ? explicitAddress.group(1).toUpperCase(Locale.ROOT) : null;
            if (explicitAddress.find()) {
                finishRecord();
                return;
            }
            if (isProperty) {
                if (multipleKeys || (recordKey != null && lineKey != null && !recordKey.equals(lineKey))
                        || (recordAddress != null && address != null && !recordAddress.equals(address))) {
                    recordAmbiguous = true;
                }
                if (lineKey != null) recordKey = lineKey;
                if (address != null) recordAddress = address;
            } else if (lineKey != null && !multipleKeys) {
                if (address == null) {
                    var addresses = ADDRESS.matcher(text);
                    if (addresses.find()) {
                        address = addresses.group().toUpperCase(Locale.ROOT);
                        while (addresses.find()) {
                            if (!addresses.group().equalsIgnoreCase(address)) return;
                        }
                    }
                }
                if (address != null) candidates.get(lineKey).observe(address, target, currentLog);
            }
        }

        private void finishRecord() {
            if (!recordAmbiguous && recordKey != null && recordAddress != null) {
                candidates.get(recordKey).observe(recordAddress, target, currentLog);
            }
            recordKey = null;
            recordAddress = null;
            recordAmbiguous = false;
            propertyIndent = -1;
        }
    }
}
