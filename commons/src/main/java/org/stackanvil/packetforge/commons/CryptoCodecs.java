package org.stackanvil.packetforge.commons;

import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;

public final class CryptoCodecs {
    private CryptoCodecs() {}

    public static final PacketCodec<PublicKey> PUBLIC_KEY = publicKey("RSA", 512);
    public static final PacketCodec<PublicKey> XDH_PUBLIC_KEY = publicKey("XDH", 384);

    private static PacketCodec<PublicKey> publicKey(String algorithm, int maxLength) {
        return WireCodecs.mapped(
                WireCodecs.byteArray(maxLength),
                bytes -> {
                    try {
                        return KeyFactory.getInstance(algorithm).generatePublic(new X509EncodedKeySpec(bytes));
                    } catch (java.security.GeneralSecurityException e) {
                        throw new IllegalArgumentException("Invalid " + algorithm + " public key", e);
                    }
                },
                PublicKey::getEncoded);
    }
}
