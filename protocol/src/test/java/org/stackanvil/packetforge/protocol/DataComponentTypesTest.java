package org.stackanvil.packetforge.protocol;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonParser;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.util.ReferenceCounted;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import net.kyori.adventure.key.Key;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.stackanvil.packetforge.commons.ComponentCodecs;
import org.stackanvil.packetforge.commons.ComponentPatch;
import org.stackanvil.packetforge.commons.Unit;

class DataComponentTypesTest {
    @TempDir
    Path classes;

    @Test
    void exposesEveryExtractedComponentWithItsOriginalIdentity() throws Exception {
        try (var reader = new InputStreamReader(
                getClass().getResourceAsStream("/packetforge/protocol.json"), StandardCharsets.UTF_8)) {
            var report = JsonParser.parseReader(reader).getAsJsonObject();
            var table = java.util.stream.StreamSupport.stream(
                            report.getAsJsonArray("dispatches").spliterator(), false)
                    .map(value -> value.getAsJsonObject())
                    .filter(value -> value.get("registry").getAsString().equals("DATA_COMPONENT_TYPE"))
                    .findFirst()
                    .orElseThrow();
            assertFalse(DataComponentTypes.values().isEmpty());
            assertEquals(
                    table.getAsJsonArray("cases").size(),
                    DataComponentTypes.values().size());
            for (var entry : table.getAsJsonArray("cases")) {
                var definition = entry.getAsJsonObject();
                int id = definition.get("key").getAsInt();
                Key key = Key.key(definition.get("name").getAsString());
                var type = DataComponentTypes.byId(id);
                assertEquals(id, type.id());
                assertEquals(key, type.key());
                assertSame(type, DataComponentTypes.byKey(key));
            }
            assertThrows(IllegalArgumentException.class, () -> DataComponentTypes.byId(-1));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> DataComponentTypes.byId(DataComponentTypes.values().size()));
            assertThrows(IllegalArgumentException.class, () -> DataComponentTypes.byKey(Key.key("test:missing")));
            assertThrows(
                    UnsupportedOperationException.class,
                    () -> DataComponentTypes.values().clear());
        }
    }

    @Test
    void constructedPatchesKeepTypedValuesAndRemovalSemanticsAcrossTheWire() {
        var patch = ComponentPatch.builder()
                .set(DataComponentTypes.DAMAGE, 12)
                .set(DataComponentTypes.UNBREAKABLE, Unit.INSTANCE)
                .remove(DataComponentTypes.CUSTOM_NAME)
                .build();
        for (boolean delimited : new boolean[] {false, true}) {
            var codec = ComponentCodecs.patch(DataComponentTypes.values(), delimited);
            var buffer = Unpooled.buffer();
            try {
                codec.encode(buffer, patch);
                var decoded = codec.decode(buffer);
                assertEquals(12, decoded.get(DataComponentTypes.DAMAGE).orElseThrow());
                assertEquals(
                        Unit.INSTANCE,
                        decoded.get(DataComponentTypes.UNBREAKABLE).orElseThrow());
                assertTrue(decoded.get(DataComponentTypes.CUSTOM_NAME).isEmpty());
                assertTrue(decoded.isRemoved(DataComponentTypes.CUSTOM_NAME));
                assertFalse(buffer.isReadable());
                assertEquals(patch, decoded);
            } finally {
                buffer.release();
            }
        }
    }

    @Test
    void publicApiRejectsIncompatibleValuesDuringJavaCompilation() throws Exception {
        String source = """
                import org.stackanvil.packetforge.protocol.DataComponentTypes;
                import org.stackanvil.packetforge.commons.ComponentPatch;
                import net.kyori.adventure.text.Component;
                import net.kyori.adventure.key.Key;
                import org.stackanvil.packetforge.protocol.packet.game.ClientboundCooldownPacket;
                import org.stackanvil.packetforge.protocol.payload.*;
                import org.stackanvil.packetforge.commons.CommandNode;
                import org.stackanvil.packetforge.commons.status.ServerStatus;
                import org.stackanvil.packetforge.protocol.packet.status.ClientboundStatusResponsePacket;
                import org.stackanvil.packetforge.protocol.type.network.HashedPatchMap;
                import java.util.Map;
                import java.util.Set;
                class Client {
                    ComponentPatch patch = ComponentPatch.builder().set(DataComponentTypes.DAMAGE, 12).build();
                    int damage = patch.get(DataComponentTypes.DAMAGE).orElseThrow();
                    ComponentPatch named = ComponentPatch.builder().set(DataComponentTypes.CUSTOM_NAME, Component.text("name")).build();
                    ClientboundCooldownPacket cooldown = new ClientboundCooldownPacket(Key.key("test:cooldown"), 20);
                    CommandNode.Argument<SerializableArgumentTypesPayload,SerializableSuggestionTypesPayload> argument = new CommandNode.Argument<>("argument", new SerializableArgumentTypesPayload.Bool(), null);
                    EntityDataSerializersPayload metadata = new EntityDataSerializersPayload.Byte((byte) 1);
                    ClientboundStatusResponsePacket status = new ClientboundStatusResponsePacket(new ServerStatus(Component.text("server")));
                    HashedPatchMap hashes = new HashedPatchMap(Map.of(DataComponentTypes.DAMAGE, 123), Set.of());
                    String describe(SlotDisplayPayload display) {
                        return switch (display) {
                            case SlotDisplayPayload.Empty empty -> "empty";
                            default -> "value";
                        };
                    }
                }
                """;
        assertTrue(compile(source));
        assertFalse(compile(source.replace("DAMAGE, 12", "DAMAGE, \"wrong\"")));
        assertFalse(compile(source.replace(
                "Component.text(\"name\")", "new org.stackanvil.packetforge.commons.NbtTag.StringValue(\"name\")")));
        assertFalse(compile(source.replace("Key.key(\"test:cooldown\")", "\"test:cooldown\"")));
        assertFalse(compile(
                source.replace("new SerializableArgumentTypesPayload.Bool()", "new ParticleTypesPayload.Flame()")));
        assertFalse(compile(source.replace(
                "new EntityDataSerializersPayload.Byte((byte) 1)",
                "new EntityDataSerializersPayload.Byte(\"wrong\")")));
        assertFalse(compile(
                source.replace("new ServerStatus(Component.text(\"server\"))", "new com.google.gson.JsonObject()")));
        assertFalse(compile(source.replace("Map.of(DataComponentTypes.DAMAGE, 123)", "Map.of(0, 123)")));
    }

    private boolean compile(String source) throws Exception {
        var compiler = ToolProvider.getSystemJavaCompiler();
        String classpath = String.join(
                java.io.File.pathSeparator,
                List.of(
                                DataComponentTypes.class,
                                ComponentPatch.class,
                                net.kyori.adventure.text.Component.class,
                                Key.class,
                                com.google.gson.JsonObject.class,
                                ByteBuf.class,
                                ReferenceCounted.class)
                        .stream()
                        .map(type -> Path.of(URI.create(type.getProtectionDomain()
                                        .getCodeSource()
                                        .getLocation()
                                        .toString()))
                                .toString())
                        .toList());
        var input = new SimpleJavaFileObject(URI.create("string:///Client.java"), JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return source;
            }
        };
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var manager = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            return compiler.getTask(
                            null,
                            manager,
                            diagnostics,
                            List.of("-classpath", classpath, "-d", classes.toString()),
                            null,
                            List.of(input))
                    .call();
        }
    }
}
