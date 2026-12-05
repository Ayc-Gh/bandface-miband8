package io.bandface.installer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class BandModelTest {
    @Test
    public void mapsBluetoothNamesToAnExplicitModelAndTransport() {
        assertEquals(BandModel.BAND_8, BandModel.fromBluetoothName("Xiaomi Smart Band 8 AC37"));
        assertEquals(BandModel.BAND_8_ACTIVE, BandModel.fromBluetoothName("Xiaomi Band 8 Active 12AB"));
        assertEquals(BandModel.BAND_8_PRO, BandModel.fromBluetoothName("Xiaomi Smart Band 8 Pro AABB"));
        assertEquals(BandModel.BAND_9, BandModel.fromBluetoothName("小米手环9 NFC版"));
        assertEquals(BandModel.BAND_9_ACTIVE, BandModel.fromBluetoothName("Xiaomi Band 9 Active 12AB"));
        assertEquals(BandModel.BAND_9_PRO, BandModel.fromBluetoothName("Xiaomi Smart Band 9 Pro 12AB"));
        assertEquals(BandModel.BAND_10, BandModel.fromBluetoothName("Xiaomi Smart Band 10 30AB"));
        assertEquals(BandModel.BAND_10_PRO, BandModel.fromBluetoothName("Xiaomi Smart Band 10 Pro NFC 30AB"));
        assertEquals(BandModel.BAND_11, BandModel.fromBluetoothName("Xiaomi Smart Band 11 3C8D"));
        assertEquals(BandModel.BAND_11_ACTIVE, BandModel.fromBluetoothName("小米手环 11 Active"));
        assertEquals(BandModel.Transport.BLE, BandModel.BAND_11_ACTIVE.transport());
        assertEquals(BandModel.Transport.CLASSIC, BandModel.BAND_9_PRO.transport());
        assertEquals(BandModel.Transport.BLE, BandModel.BAND_8_ACTIVE.transport());
        assertEquals(BandModel.Transport.CLASSIC, BandModel.BAND_8_PRO.transport());
    }

    @Test
    public void rejectsUnknownVariantsAndOtherFamilies() {
        assertNull(BandModel.fromBluetoothName("Xiaomi Smart Band 10 Active AABB"));
        assertNull(BandModel.fromBluetoothName("Xiaomi Smart Band 11 Pro AABB"));
        assertNull(BandModel.fromBluetoothName("Xiaomi Watch 9"));
        assertNull(BandModel.fromBluetoothName("Xiaomi Smart Band 90"));
        assertNull(BandModel.fromBluetoothName(null));
    }

    @Test
    public void onlyBand9CanExplicitlySelectBleV2InsteadOfClassic() {
        assertEquals(BandModel.Transport.CLASSIC, BandModel.BAND_9.transport(false));
        assertEquals(BandModel.Transport.BLE_V2, BandModel.BAND_9.transport(true));
        assertEquals(BandModel.Transport.CLASSIC, BandModel.BAND_9_PRO.transport(true));
        assertEquals(BandModel.Transport.CLASSIC, BandModel.BAND_10.transport(true));
        assertEquals(BandModel.Transport.BLE, BandModel.BAND_9_ACTIVE.transport(true));
    }
}
