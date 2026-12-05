package io.bandface.installer;

import android.os.Build;

import org.bouncycastle.crypto.InvalidCipherTextException;
import org.bouncycastle.crypto.engines.AESEngine;
import org.bouncycastle.crypto.modes.CCMBlockCipher;
import org.bouncycastle.crypto.params.AEADParameters;
import org.bouncycastle.crypto.params.KeyParameter;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Locale;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Xiaomi mutual authentication and session ciphers, adapted from Gadgetbridge's XiaomiAuthService. */
final class XiaomiAuth implements AutoCloseable {
    private static final byte[] LABEL = "miwear-auth".getBytes(StandardCharsets.US_ASCII);
    private final byte[] phoneNonce = new byte[16];
    private byte[] incomingKey;
    private byte[] outgoingKey;
    private byte[] incomingPrefix;
    private byte[] outgoingPrefix;

    XiaomiAuth() {
        new SecureRandom().nextBytes(phoneNonce);
    }

    void authenticate(XiaomiWatchfaces.Link link, byte[] pairingKey, String deviceId) throws Exception {
        link.sendCommand(hello(deviceId));
        var challenge = link.receive(1, 26).fields().message(3).message(31);
        String language = Locale.getDefault().getLanguage().toUpperCase(Locale.ROOT);
        language = language.length() >= 2 ? language.substring(0, 2) : "EN";
        String model = Build.MODEL == null ? "Android" : Build.MODEL;
        link.sendCommand(confirm(pairingKey, challenge, Build.VERSION.SDK_INT, model, language));
        if (link.receive(1, 27).fields().number(100, 0) != 0) {
            throw new IOException("手环拒绝认证，请核对配对状态和认证密钥。");
        }
    }

    byte[] hello(String deviceId) {
        var appVerify = new XiaomiWire.Writer().bytes(1, phoneNonce);
        String identity = deviceId == null ? "" : deviceId.trim();
        if (!identity.isEmpty()) appVerify.text(2, identity);
        return accountCommand(26, 30, appVerify.finish());
    }

    byte[] confirm(byte[] pairingKey, XiaomiWire.Fields deviceVerify,
                   int api, String model, String language) throws GeneralSecurityException, IOException {
        byte[] bandNonce = deviceVerify.bytes(1);
        byte[] bandMac = deviceVerify.bytes(2);
        if (bandNonce.length != 16 || bandMac.length != 32) {
            throw new IOException("手环未返回认证挑战。请确认设备版本和当前配对状态。");
        }
        byte[] extracted = hmac(join(phoneNonce, bandNonce), pairingKey);
        byte[] first = null;
        byte[] second = null;
        try {
            first = hmac(extracted, join(LABEL, new byte[]{1}));
            second = hmac(extracted, join(join(first, LABEL), new byte[]{2}));
            incomingKey = Arrays.copyOfRange(first, 0, 16);
            outgoingKey = Arrays.copyOfRange(first, 16, 32);
            incomingPrefix = Arrays.copyOfRange(second, 0, 4);
            outgoingPrefix = Arrays.copyOfRange(second, 4, 8);
        } finally {
            wipe(extracted);
            wipe(first);
            wipe(second);
        }
        if (!MessageDigest.isEqual(hmac(incomingKey, join(bandNonce, phoneNonce)), bandMac)) {
            throw new IOException("设备认证失败。请核对这只手环的 32 位十六进制认证密钥。");
        }
        byte[] deviceInfo = new XiaomiWire.Writer().number(1, 0).decimal(2, api)
                .text(3, model).number(4, 224).text(5, language).finish();
        byte[] confirmation = new XiaomiWire.Writer()
                .bytes(1, hmac(outgoingKey, join(phoneNonce, bandNonce)))
                .bytes(2, encrypt(deviceInfo, 0)).finish();
        return accountCommand(27, 32, confirmation);
    }

    byte[] encrypt(byte[] plaintext, int index) throws GeneralSecurityException {
        return ccm(true, outgoingKey, nonce(outgoingPrefix, index), plaintext);
    }

    byte[] decrypt(byte[] ciphertext) throws GeneralSecurityException {
        return ccm(false, incomingKey, nonce(incomingPrefix, 0), ciphertext);
    }

    byte[] encryptV2(byte[] plaintext) throws GeneralSecurityException {
        return ctr(Cipher.ENCRYPT_MODE, outgoingKey, plaintext);
    }

    byte[] decryptV2(byte[] ciphertext) throws GeneralSecurityException {
        return ctr(Cipher.DECRYPT_MODE, incomingKey, ciphertext);
    }

    private static byte[] ctr(int mode, byte[] key, byte[] data) throws GeneralSecurityException {
        if (key == null) throw new GeneralSecurityException("认证会话无效。");
        // Xiaomi v2 uses the directional session key as the initial counter block.
        Cipher cipher = Cipher.getInstance("AES/CTR/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new IvParameterSpec(key));
        return cipher.doFinal(data);
    }

    private static byte[] ccm(boolean encrypt, byte[] key, byte[] nonce, byte[] data)
            throws GeneralSecurityException {
        if (key == null || (!encrypt && data.length < 4)) {
            throw new GeneralSecurityException("认证会话无效。");
        }
        var cipher = CCMBlockCipher.newInstance(AESEngine.newInstance());
        cipher.init(encrypt, new AEADParameters(new KeyParameter(key), 32, nonce));
        byte[] result = new byte[cipher.getOutputSize(data.length)];
        int written = cipher.processBytes(data, 0, data.length, result, 0);
        try {
            cipher.doFinal(result, written);
        } catch (InvalidCipherTextException e) {
            throw new GeneralSecurityException("蓝牙消息完整性校验失败。", e);
        }
        return result;
    }

    private static byte[] nonce(byte[] prefix, int index) throws GeneralSecurityException {
        if (prefix == null) throw new GeneralSecurityException("尚未收到手环认证挑战。");
        return ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                .put(prefix).putInt(0).putInt(index).array();
    }

    private static byte[] hmac(byte[] key, byte[] bytes) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(bytes);
    }

    private static byte[] accountCommand(int subtype, int field, byte[] body) {
        return XiaomiWire.command(1, subtype, 3, new XiaomiWire.Writer().bytes(field, body).finish());
    }

    private static byte[] join(byte[] first, byte[] second) {
        byte[] result = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, result, first.length, second.length);
        return result;
    }

    @Override
    public void close() {
        wipe(phoneNonce);
        wipe(incomingKey);
        wipe(outgoingKey);
        wipe(incomingPrefix);
        wipe(outgoingPrefix);
    }

    private static void wipe(byte[] bytes) {
        if (bytes != null) Arrays.fill(bytes, (byte) 0);
    }
}
