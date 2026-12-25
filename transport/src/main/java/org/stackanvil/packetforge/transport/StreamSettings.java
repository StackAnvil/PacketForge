package org.stackanvil.packetforge.transport;

import java.security.GeneralSecurityException;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.IvParameterSpec;

/** Mutations and cipher use are confined to one channel's event loop. */
final class StreamSettings {
    static final int MAX_FRAME = (1 << 21) - 1;
    static final int MAX_PACKET = 8 * 1024 * 1024;
    volatile int threshold = -1;
    volatile Ciphers ciphers;

    record Ciphers(Cipher decrypt, Cipher encrypt) {}

    Ciphers prepare(SecretKey key) {
        if (ciphers != null) throw new IllegalStateException("Encryption is already enabled");
        if (!"AES".equalsIgnoreCase(key.getAlgorithm()) || key.getEncoded() == null || key.getEncoded().length != 16)
            throw new IllegalArgumentException("Minecraft encryption requires a 16-byte AES key");
        var iv = new IvParameterSpec(key.getEncoded());
        return prepare(new Session.Encryption(key, iv, key, iv));
    }

    Ciphers prepare(Session.Encryption keys) {
        if (ciphers != null) throw new IllegalStateException("Encryption is already enabled");
        try {
            Cipher decrypt = Cipher.getInstance("AES/CFB8/NoPadding");
            Cipher encrypt = Cipher.getInstance("AES/CFB8/NoPadding");

            decrypt.init(Cipher.DECRYPT_MODE, keys.inbound(), keys.inboundIv());
            encrypt.init(Cipher.ENCRYPT_MODE, keys.outbound(), keys.outboundIv());
            return new Ciphers(decrypt, encrypt);
        } catch (GeneralSecurityException invalid) {
            throw new IllegalArgumentException("Cannot initialize Minecraft encryption", invalid);
        }
    }
}
