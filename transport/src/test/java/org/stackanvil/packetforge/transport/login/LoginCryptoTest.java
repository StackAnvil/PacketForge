package org.stackanvil.packetforge.transport.login;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;

class LoginCryptoTest {
    @Test
    void keyExchangeAgreesWithVanilla() throws Exception {
        var server = LoginCrypto.generateKeyPair();
        var client = LoginCrypto.generateKeyPair();
        int version = org.stackanvil.packetforge.protocol.GeneratedProtocol.PROTOCOL_VERSION;
        try (var vanilla = vanilla()) {
            String pkg = "net.minecraft.util.crypto.";
            var common = vanilla.loadClass(pkg + "SessionCommonInfo");
            var peer = vanilla.loadClass(pkg + "PublicPeerInfo");
            var side = vanilla.loadClass(pkg + "SessionKeyExchange$Side");
            var exchange = vanilla.loadClass(pkg + "SessionKeyExchange");
            for (boolean auth : new boolean[] {false, true}) {
                long salt = auth ? Long.MIN_VALUE : 1234L;
                var ours = LoginCrypto.exchange(client, server.getPublic(), false, salt, auth, "server", "Player");
                var other = LoginCrypto.exchange(server, client.getPublic(), true, salt, auth, "server", "Player");
                var info = common.getConstructor(int.class, long.class, boolean.class)
                        .newInstance(version, salt, auth);
                var nativeExchange = exchange.getConstructor(common, side, String.class, java.security.KeyPair.class)
                        .newInstance(info, side.getField("A").get(null), "server", server);
                var nativeClient =
                        peer.getConstructor(PublicKey.class, String.class).newInstance(client.getPublic(), "Player");
                var keys = exchange.getMethod("createSessionKeys", peer).invoke(nativeExchange, nativeClient);
                assertEquals(
                        keys.getClass()
                                .getMethod("computeKeysAuthenticationDigest")
                                .invoke(keys),
                        ours.authenticationDigest());
                assertArrayEquals(
                        (byte[]) keys.getClass()
                                .getMethod("computeIntegrityDigest")
                                .invoke(keys),
                        ours.signature());
                assertArrayEquals(ours.signature(), other.signature());
                assertEquals(
                        keys.getClass().getMethod("streamAToB").invoke(keys),
                        ours.encryption().inbound());
                assertEquals(
                        keys.getClass().getMethod("streamBToA").invoke(keys),
                        ours.encryption().outbound());
                var generator = vanilla.loadClass(pkg + "StreamCryptoUtils$IVGenerator");
                var ivs = generator.getConstructor(byte[].class).newInstance((Object) ours.signature());
                var generate = generator.getMethod("generate");
                assertArrayEquals(
                        ((javax.crypto.spec.IvParameterSpec) generate.invoke(ivs)).getIV(),
                        ours.encryption().inboundIv().getIV());
                assertArrayEquals(
                        ((javax.crypto.spec.IvParameterSpec) generate.invoke(ivs)).getIV(),
                        ours.encryption().outboundIv().getIV());
            }
        }
    }

    @Test
    void rejectsWrongCurve() throws Exception {
        var other = java.security.KeyPairGenerator.getInstance("X448").generateKeyPair();
        assertThrows(
                GeneralSecurityException.class,
                () -> LoginCrypto.exchange(
                        LoginCrypto.generateKeyPair(), other.getPublic(), false, 0, true, "server", "Player"));
        assertThrows(IllegalArgumentException.class, () -> ServerLogin.encrypted(other));
    }

    @Test
    void offlineNamesAndIdsMatchTheSourceRules() throws Exception {
        try (var vanilla = vanilla()) {
            var uuid =
                    vanilla.loadClass("net.minecraft.core.UUIDUtil").getMethod("createOfflinePlayerUUID", String.class);
            var valid = vanilla.loadClass("net.minecraft.util.StringUtil").getMethod("isValidPlayerName", String.class);
            for (String name : new String[] {
                "",
                "Player",
                "PacketForge",
                "a".repeat(16),
                "a".repeat(17),
                "a b",
                "café",
                "a\n",
                "a\u007f",
                "!@#$%^&*()"
            }) {
                boolean accepted = (boolean) valid.invoke(null, name);
                if (accepted)
                    assertEquals(
                            uuid.invoke(null, name),
                            LoginCrypto.offlineProfile(name).id());
                else assertThrows(IllegalArgumentException.class, () -> LoginCrypto.offlineProfile(name));
            }
        }
    }

    private static URLClassLoader vanilla() throws Exception {
        Path cache = Path.of(System.getProperty("packetforge.cache"), System.getProperty("packetforge.version"));
        var urls = new ArrayList<URL>();
        urls.add(cache.resolve("minecraft.jar").toUri().toURL());
        try (var paths = Files.walk(cache.resolve("libraries"))) {
            for (Path jar : paths.filter(path -> path.toString().endsWith(".jar"))
                    .sorted()
                    .toList()) urls.add(jar.toUri().toURL());
        }
        return new URLClassLoader(urls.toArray(URL[]::new), ClassLoader.getPlatformClassLoader());
    }
}
