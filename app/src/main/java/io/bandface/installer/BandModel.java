package io.bandface.installer;

import java.util.Locale;
import java.util.regex.Pattern;

/** Xiaomi bands whose names and connection types are documented by Gadgetbridge. */
enum BandModel {
    BAND_8(8, "", 192, 490, Transport.BLE),
    BAND_8_ACTIVE(8, "Active", 172, 320, Transport.BLE),
    BAND_8_PRO(8, "Pro", 336, 480, Transport.CLASSIC),
    BAND_9(9, "", 192, 490, Transport.CLASSIC),
    BAND_9_ACTIVE(9, "Active", 172, 320, Transport.BLE),
    BAND_9_PRO(9, "Pro", 336, 480, Transport.CLASSIC),
    BAND_10(10, "", 212, 520, Transport.CLASSIC),
    BAND_10_PRO(10, "Pro", 336, 480, Transport.CLASSIC),
    BAND_11(11, "", 212, 520, Transport.CLASSIC),
    BAND_11_ACTIVE(11, "Active", 172, 320, Transport.BLE);

    enum Transport { BLE, BLE_V2, CLASSIC }

    private static final Pattern DEVICE_NAME = Pattern.compile(
            "^(?:Xiaomi (?:Smart )?Band |小米手环\\s*)(8|9|10|11)"
                    + "(?:\\s*(Active|Pro))?(?:\\s*NFC(?:版)?)?(?:[ _-][0-9A-Z]{4})?$",
            Pattern.CASE_INSENSITIVE);

    private final int generation;
    private final String variant;
    private final int width;
    private final int height;
    private final Transport transport;

    BandModel(int generation, String variant, int width, int height, Transport transport) {
        this.generation = generation;
        this.variant = variant;
        this.width = width;
        this.height = height;
        this.transport = transport;
    }

    static BandModel fromBluetoothName(String name) {
        if (name == null) return null;
        var match = DEVICE_NAME.matcher(name.trim());
        if (!match.matches()) return null;
        int generation = Integer.parseInt(match.group(1));
        String variant = match.group(2);
        for (BandModel model : values()) {
            if (model.generation == generation && model.variant.equalsIgnoreCase(variant == null ? "" : variant)) {
                return model;
            }
        }
        return null;
    }

    boolean acceptsPreview(int previewWidth, int previewHeight) {
        return previewWidth > 0 && previewHeight > 0 && previewWidth <= width && previewHeight <= height
                && Math.abs((previewWidth * (double) height) / (previewHeight * (double) width) - 1) <= 0.02;
    }

    static boolean matchesSupportedPreview(int width, int height) {
        for (BandModel model : values()) {
            if (model.acceptsPreview(width, height)) return true;
        }
        return false;
    }

    String label() {
        return variant.isEmpty() ? "小米手环 " + generation : "小米手环 " + generation + " " + variant;
    }

    String screenSize() {
        return String.format(Locale.ROOT, "%d × %d", width, height);
    }

    Transport transport() {
        return transport;
    }

    boolean offersBleV2() {
        return this == BAND_9;
    }

    Transport transport(boolean useBleV2) {
        return useBleV2 && offersBleV2() ? Transport.BLE_V2 : transport;
    }
}
