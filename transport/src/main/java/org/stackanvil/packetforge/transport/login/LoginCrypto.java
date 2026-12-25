package org.stackanvil.packetforge.transport.login;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.NamedParameterSpec;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import javax.crypto.KDF;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.HKDFParameterSpec;
import javax.crypto.spec.IvParameterSpec;
import org.apache.commons.codec.binary.Base32;
import org.stackanvil.packetforge.protocol.GeneratedProtocol;
import org.stackanvil.packetforge.protocol.type.external.com.mojang.authlib.GameProfile;
import org.stackanvil.packetforge.transport.Session;

/** The vanilla login key exchange. These operations never load Minecraft classes. */
public final class LoginCrypto {
    private LoginCrypto() {}

    public static GameProfile offlineProfile(String username) {
        validateUsername(username);
        return new GameProfile(
                UUID.nameUUIDFromBytes(("OfflinePlayer:" + username).getBytes(StandardCharsets.UTF_8)),
                username,
                List.of());
    }

    static void validateUsername(String username) {
        if (username == null || username.length() > 16 || username.chars().anyMatch(c -> c <= 32 || c >= 127))
            throw new IllegalArgumentException("Invalid Minecraft username");
    }

    public static KeyPair generateKeyPair() throws GeneralSecurityException {
        return KeyPairGenerator.getInstance("X25519").generateKeyPair();
    }

    static boolean x25519(Key key) {
        return key instanceof java.security.interfaces.XECKey xec
                && xec.getParams() instanceof NamedParameterSpec spec
                && spec.getName().equalsIgnoreCase("X25519");
    }

    record Exchange(Session.Encryption encryption, String authenticationDigest, byte[] signature) {}

    static Exchange exchange(
            KeyPair local,
            PublicKey remote,
            boolean server,
            long salt,
            boolean authenticate,
            String serverName,
            String username)
            throws GeneralSecurityException {
        if (!x25519(remote)) throw new GeneralSecurityException("Expected X25519 public key");
        KeyAgreement agreement = KeyAgreement.getInstance("X25519");
        agreement.init(local.getPrivate());
        agreement.doPhase(remote, true);
        int protocol = GeneratedProtocol.PROTOCOL_VERSION;
        byte[] protocolSalt = ByteBuffer.allocate(32)
                .putLong(salt)
                .putLong(3195254534265565831L)
                .putLong(8302438179253405948L)
                .putLong(6794457759077931664L)
                .array();
        var extract =
                HKDFParameterSpec.ofExtract().addIKM(agreement.generateSecret()).addSalt(protocolSalt);
        KDF kdf = KDF.getInstance("HKDF-SHA256");
        String names = "a=" + serverName + ";b=" + username;
        String params = names + ";protocol=" + protocol;
        SecretKey toClient =
                kdf.deriveKey("AES", extract.thenExpand(("a_to_b;" + params).getBytes(StandardCharsets.UTF_8), 16));
        SecretKey toServer =
                kdf.deriveKey("AES", extract.thenExpand(("b_to_a;" + params).getBytes(StandardCharsets.UTF_8), 16));
        byte[] serverKey = (server ? local.getPublic() : remote).getEncoded();
        byte[] clientKey = (server ? remote : local.getPublic()).getEncoded();
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(kdf.deriveKey(
                "HmacSHA256", extract.thenExpand(("authenticate;" + names).getBytes(StandardCharsets.UTF_8), 32)));
        mac.update(serverKey);
        mac.update((byte) '+');
        String digest = Base32.builder()
                .setHexEncodeTable(true)
                .get()
                .encodeToString(Arrays.copyOf(mac.doFinal(clientKey), 25));
        mac.init(kdf.deriveKey(
                "HmacSHA256", extract.thenExpand(("verify;" + names).getBytes(StandardCharsets.UTF_8), 32)));
        mac.update(ByteBuffer.allocate(15)
                .putInt(protocol)
                .put((byte) '+')
                .putLong(salt)
                .put((byte) '+')
                .put((byte) (authenticate ? 1 : 2))
                .array());
        for (byte[] part : List.of(
                serverName.getBytes(StandardCharsets.UTF_8),
                serverKey,
                username.getBytes(StandardCharsets.UTF_8),
                clientKey)) {
            mac.update((byte) '+');
            mac.update(part);
        }
        byte[] signature = mac.doFinal();
        // Vanilla derives the two IVs in server-to-client order from the verified transcript.
        var random = new java.util.Random(Arrays.hashCode(signature));
        byte[] clientIv = new byte[16], serverIv = new byte[16];
        random.nextBytes(clientIv);
        random.nextBytes(serverIv);
        var encryption = server
                ? new Session.Encryption(
                        toServer, new IvParameterSpec(serverIv), toClient, new IvParameterSpec(clientIv))
                : new Session.Encryption(
                        toClient, new IvParameterSpec(clientIv), toServer, new IvParameterSpec(serverIv));
        return new Exchange(encryption, digest, signature);
    }
}
