# PacketForge

PacketForge generates a standalone Minecraft protocol library from the official server jar. It uses Vineflower and JavaParser to recover packet registrations and serialization operations.

This is an experimental generator, inspired by [MCProtocolLib](https://github.com/GeyserMC/MCProtocolLib). It is not a drop-in replacement. PacketForge targets Minecraft 26.4 only (protocol 778). The current generator emits codecs for **all 264 packet registrations**, with no unresolved registry payloads. This includes all 63 command argument types, 5 suggestion types, 123 data-component types, and 44 entity-metadata serializers.

## Build

Install JDK 25, then run:

```sh
./gradlew build
```

All committed Java uses Palantir Java Format. Run `./gradlew spotlessApply` to format handwritten Java sources, or `./gradlew spotlessCheck` to check them. Normal builds enforce formatting. The generator also formats its Java output with Palantir Java Format. Cached Minecraft sources are excluded from formatter targets.

The first build downloads the official server bundle and verifies its SHA-1 checksum against Mojang's version metadata. It extracts the server jar and bundled libraries, verifies their SHA-256 checksums, and decompiles the server jar and bundled Brigadier library with Vineflower 1.12.0. Brigadier supplies the string-argument mode enum. The report records its SHA-256 checksum. No Minecraft class runs during generation.

Minecraft files stay under `build/minecraft/26.4/`. Generated Java files stay under `protocol/build/generated/java/`. The complete coverage report is `protocol/build/generated/resources/packetforge/protocol.json`. Cached inputs and generated files are excluded from Git.

## Modules

| Module | Responsibility |
| --- | --- |
| `generator` | Download inputs, decompile, analyze Java syntax trees, lower wire operations, and emit Java records and codecs. |
| `commons` | Provide Netty buffer codecs, packet interfaces, packed block positions, and an immutable packet registry. |
| `protocol` | Generate and compile the 26.4 library. Publish it separately from the generator. |
| `transport` | Provide TCP clients and servers, ordered sessions, directional states, framing, compression, and encryption. |

The generated protocol depends on `commons`, Netty, Gson, and Adventure. Minecraft, Vineflower, and JavaParser are absent from its runtime dependencies. Packet records expose a `CODEC` and implement `Packet.serialize(ByteBuf)`.

```java
import org.stackanvil.packetforge.protocol.GeneratedProtocol;
import org.stackanvil.packetforge.protocol.packet.common.ClientboundKeepAlivePacket;

var packet = new ClientboundKeepAlivePacket(123L);
packet.serialize(output); // Packet body, without its numeric ID.

var registry = GeneratedProtocol.registry();
var received = registry.decode(state, flow, completePacketBodyWithId);
```

Text fields use Adventure `Component` and `Style` throughout the generated API. Lists, optional values, item names, and login disconnect messages use these types. Generated codecs retain the source NBT or JSON layout, including trusted NBT limits and JSON character limits.

```java
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.stackanvil.packetforge.protocol.packet.game.ClientboundSystemChatPacket;

var text = Component.text("Hello").color(NamedTextColor.GOLD);
var packet = new ClientboundSystemChatPacket(text, false);
```

Identifiers use Adventure `Key` throughout generated packet fields, registry-key references, custom-payload channels, and holder tags. Collections and optional identifiers also use `Key`. The decoder defaults an omitted or empty namespace to `minecraft` and rejects invalid identifier characters. Both directions retain the source string limit.

```java
import net.kyori.adventure.key.Key;
import org.stackanvil.packetforge.protocol.packet.game.ClientboundCooldownPacket;

var packet = new ClientboundCooldownPacket(Key.key("minecraft:ender_pearl"), 20);
```

Server-list responses expose `commons.status.ServerStatus`, including an Adventure description, typed players and version information, an optional favicon, and optional contact information. The codec retains vanilla's lenient defaults for malformed optional JSON fields and the outer JSON size limit.

```java
import org.stackanvil.packetforge.commons.status.ServerStatus;
import org.stackanvil.packetforge.protocol.packet.status.ClientboundStatusResponsePacket;

var response = new ClientboundStatusResponsePacket(new ServerStatus(Component.text("Hello")));
```

`NbtDataComponentValue` holds opaque NBT in item hover events. `NbtDialog` supplies a registry reference or inline NBT for Adventure's `DialogLike`. `JsonDialog` supplies inline JSON for JSON text. These types live in `org.stackanvil.packetforge.commons.text`. The codecs retain custom click payloads as Adventure `BinaryTagHolder` values. Text serialization uses an adapted MCProtocolLib serializer, with attribution in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

`DataComponentTypes` contains a typed constant for each of the 123 recovered data-component types. Each constant records its wire ID, Adventure `Key`, and payload codec. The generator derives the names and value types from the registry. For example, `DAMAGE` accepts an `Integer`, and `LORE` accepts the generated `ItemLore` type.

```java
import org.stackanvil.packetforge.commons.ComponentPatch;
import org.stackanvil.packetforge.commons.Unit;
import org.stackanvil.packetforge.protocol.DataComponentTypes;

var patch = ComponentPatch.builder()
        .set(DataComponentTypes.DAMAGE, 12)
        .set(DataComponentTypes.UNBREAKABLE, Unit.INSTANCE)
        .remove(DataComponentTypes.CUSTOM_NAME)
        .build();
int damage = patch.get(DataComponentTypes.DAMAGE).orElse(0);
```

`ComponentPatch` exposes typed values and keys instead of numeric maps. `get` returns an `Optional` of the key's value type. `remove` requests removal from the target item. `reset` clears a change from the builder. Builders create immutable snapshots, and `toBuilder()` starts from an existing patch. `DataComponentTypes.byId` and `byKey` resolve runtime identities. The wire codec rejects keys from a conflicting registry.

Dispatch payloads use sealed interfaces in `org.stackanvil.packetforge.protocol.payload`. Each named case fixes its discriminator and exposes its declared value type. Cases with no wire fields use empty records. Minecraft 26.4 produces 22 sealed hierarchies with 475 known cases. Standalone data-component values use `DataComponent<?>` with the existing typed keys.

```java
import org.stackanvil.packetforge.protocol.payload.SlotDisplayPayload;

SlotDisplayPayload display = SlotDisplayPayload.item(1);
int item = switch (display) {
    case SlotDisplayPayload.Item value -> value.value().item();
    default -> 0;
};
```

Generated packet fields and their collections use these interfaces directly. Each interface exposes its `CODEC`, which includes the discriminator. Each case also exposes a `CODEC` for its payload body. Unknown custom channels use a separate `Unknown(Key type, byte[] data)` case. Its constructor rejects known channels, and its codec retains the source size limit. The report's `payloadTypes` table maps recovered discriminators to their generated case names.

Payload interfaces provide named factories, such as `SlotDisplayPayload.item(1)` and `ParticleTypesPayload.dust(color, scale)`. Case constructors also accept the fields of their wrapped records, such as `new SlotDisplayPayload.Item(1)`. Both forms delegate to the canonical record constructor and retain its validation. Records with optional fields also have constructors that leave those fields empty.

Generated names use camel case for nested source types. Generic layouts have descriptive names when they differ, such as `FilterableComponent`, `FilterableString32`, and `FilterableString1024`. The string limits remain part of their codecs. A plain `new FilterableComponent(text)` creates an unfiltered Adventure value. The report's `modelNames` table records the names produced by the public API pass.

Component references also use `DataComponentType<?>`. Hashed patch maps use typed keys for additions and removals. Their checksum values remain fixed-width integers. Hidden tooltip components and slot-display filters use the same keys. Reference codecs reject unknown IDs and conflicting registry keys. Source dependency checks require the complete component table before these fields can be emitted.

Named packet codecs produce separate generated records when their layouts differ. Their names describe the codec variant, such as `ClientboundShowDialogContextFreePacket`. The report retains the original source field, such as `CONTEXT_FREE_STREAM_CODEC`.

Play-state modifiers use an explicit context:

```java
var context = GeneratedProtocol.Context.of(false, true); // Command blocks, infinite materials.
var registry = GeneratedProtocol.registry(context);
```

`Context` is an interface. Stateful implementations can change their flags while the same registry stays in use. The registry checks each flag for every encode or decode. The parameterless `registry()` uses `Context.UNRESTRICTED`. `SkippedPacketException` identifies source rejections that allow the caller to skip the packet. The chat-only command codec retains its asymmetric limits: 256 characters when decoding and 32,500 when encoding.

`state` and `flow` use `PacketRegistry.State` and `PacketRegistry.Flow`. Supply one complete packet body to `registry.decode`. The registry reads the numeric ID and rejects trailing bytes. The optional `transport` module handles the TCP stream around these bodies.

## TCP sessions

`TcpTransport` owns its event loops, listening sockets, and connections. Its default constructor uses `GeneratedProtocol.registry()`. Pass a registry to use a different codec context. `connect(address, configure)` creates a client session; `bind(address, configure)` creates a server and configures each accepted session before it becomes active. Close the transport when finished. Closing a `TcpServer` also closes its accepted connections.

Sessions start in `HANDSHAKING` for both directions. Set inbound and outbound states separately because acknowledgements can use the old outbound state after the inbound state changes. `send(packet)` selects the numeric ID for the current outbound state and endpoint direction. An ambiguous custom registry requires `send(key, packet)`.

This example sends a status request. Imports are omitted.

```java
try (var transport = new TcpTransport()) {
    var response = new CompletableFuture<ServerStatus>();
    var session = transport.connect(new InetSocketAddress("localhost", 25565), connection -> {
        connection.addListener(new SessionListener() {
            @Override
            public void connected(Session session) {
                session.setInboundState(State.STATUS);
                session.sendAndTransition(
                        new ClientIntentionPacket(
                                GeneratedProtocol.PROTOCOL_VERSION, "localhost", 25565, ClientIntent.STATUS),
                        State.STATUS);
                session.send(new ServerboundStatusRequestPacket());
            }

            @Override
            public void packetReceived(Session session, Packet packet) {
                if (packet instanceof ClientboundStatusResponsePacket status) {
                    response.complete(status.status());
                }
            }

            @Override
            public void disconnected(Session session, Throwable cause) {
                response.completeExceptionally(cause == null ? new ClosedChannelException() : cause);
            }
        });
    }).join();
    ServerStatus status = response.orTimeout(10, TimeUnit.SECONDS).join();
    session.closeAsync().join();
}
```

Callbacks run in connection order on the event loop. Keep them short and do not block on session futures inside callbacks. Operations requested by a callback run after that callback returns, before the next frame is decoded. Send futures complete after a successful local write and `packetSent` callbacks; they do not confirm peer receipt. Keep packet values unchanged until their send future completes. `addListener` and `onPacket` return subscriptions that can be closed to remove callbacks.

`sendAndTransition`, `sendAndSetCompression`, and `sendAndEnableEncryption` write their packet using the current settings, then change settings for subsequent packets. `setCompressionThreshold` and `enableEncryption` apply negotiated inbound changes. Compression uses zlib with the vanilla 8 MiB decompressed limit. Framing uses a 21-bit length. Minecraft 26.4 uses separate AES/CFB8 keys and initialization vectors for each direction. The client sends each acknowledgement with the previous settings. Both peers then apply the options selected by the server. The login handlers manage these transitions.

Malformed remote packets and listener failures close the connection. Source `SkippedPacketException` rejections notify `packetSkipped` and allow the next frame. A local registry or packet-codec error fails its send future before any bytes are written. `disconnect(cause)` reports a local failure to disconnect listeners. An ordinary `close` reports a null cause. `Session.close()` starts a close without waiting; `closeAsync()` and `closeFuture()` complete after disconnect callbacks. Transport and server `close()` wait outside their own network callbacks and start shutdown without blocking inside those callbacks.

The default connect timeout is 10 seconds and the idle-read timeout is 30 seconds. The transport constructor accepts a thread count and timeout durations; a zero read timeout disables idle-read detection. `Session.execute` dispatches application work in connection order without exposing Netty's channel.

`transport.login.ClientLogin` automates the login handshake, X25519 key exchange, compression negotiation, and configuration acknowledgements. Install it in the transport's configure callback. `authenticated()` completes after login is acknowledged and configuration starts. `ready()` completes after the first transition to PLAY. This example uses an existing account profile and access token; acquiring account credentials belongs to the application.

```java
try (var authentication = new MojangSessionService();
        var transport = new TcpTransport()) {
    var attached = new CompletableFuture<ClientLogin>();
    transport.connect(address, session -> attached.complete(
            ClientLogin.builder(profile, "localhost", 25565)
                    .authenticator(authentication.authenticator(accessToken))
                    .attach(session))).join();
    ClientLogin login = attached.join();
    Session session = login.ready().join();
    // Use the PLAY session here.
}
```

Use `ClientLogin.offline(username, host, port)` for an offline account. It rejects servers that require authentication. Client handlers answer keep-alives, pings, cookies, and known-pack selection in configuration and PLAY. The default pack selection is empty, which requests full registry data. `knownPacks` can select a unique subset already available to the application. `queries` answers login plugin queries asynchronously and adds the nullable presence byte. `cookies` accepts a shared store; the default store copies bytes and belongs to that client builder. `beforePlay` waits for asynchronous configuration work before acknowledging each transition to PLAY, including reconfiguration.

`ServerLogin.offline()`, `encrypted(keys)`, and `online(keys, authenticator)` create server handler builders. Create X25519 keys with `LoginCrypto.generateKeyPair()` before accepting connections and share them across handlers. Attach a fresh handler to each accepted session. Await `authenticated()`, send the application's configuration packets, then call `finishConfiguration()`. That future completes after the peer acknowledges PLAY. `beginConfiguration()` switches PLAY back to configuration and completes after its acknowledgement. Builders also select compression, the server session UUID, transfer policy, and whether session-service verification includes the remote address. `reject(Component)` sends the disconnect packet for the current phase and closes the session.

`MojangSessionService` implements asynchronous server verification and binds client access tokens through `authenticator(token)`. It discovers the current `session/join` and `session/verify` endpoints, caches discovery for 24 hours, retries failed discovery on the next request, and bounds HTTP responses and request times. Authentication callbacks can also use an application's own service implementation; they must return without blocking the event loop. Login rejections retain Adventure reasons in `LoginException`.

Login handlers leave all packets visible to application listeners. Applications supply registry storage, client settings, resource-pack and code-of-conduct policy, transfer reconnects, and gameplay behavior. A server login handler expects LOGIN or TRANSFER intentions; route status requests to a status handler when hosting both services. Bundle assembly remains an application concern. The library does not implement a Minecraft world server or client simulation.

## Extraction

Run `./gradlew :protocol:generateProtocol` to trace a packet from Minecraft source to Java output. The generator reads source without loading game classes.

To see which rules match the current version, run `./gradlew :generator:run --args='--rule-counts --strict'`. The generator prints counts for codec factories, model layouts, and specialized handlers. Counts include nested calls, so one packet can use a rule several times. A zero count only applies to this run. Check the fixtures before removing a rule.

Run `./generator/audit.sh` to measure the handwritten generator and count rule matches for the version in `gradle.properties` when its sources are cached. Pass a revision, such as `./generator/audit.sh HEAD~1`, to include the generator diff since that revision. The audit writes generated files under `build/audit`.

The audit counts physical lines and ranks methods by length and estimated cyclomatic complexity. Each method starts at one. Branches, loops, catch clauses, nondefault switch arms and short-circuit operators add one each. The audit also lists class-based AST searches, selected Minecraft string literals and explicit unsupported cases by file. These counts help locate code for review. A diagnostic can cover many packets.

To check how well javac resolves calls in the cached network sources, run `java generator/src/tools/java/CompilerProbe.java build/minecraft/26.4`. The probe disables annotation processing and stops before code generation. Check the compiler errors alongside the resolution count. A resolved call can occur in code that fails to compile.

Start in `source` for Java syntax and name resolution. The `analysis` package selects codecs and builds models. `minecraft` contains the status and text rules. The `flow` package checks serialization without JavaParser or game classes. The `schema` package defines wire shapes and dependencies. Finally, `emit` builds the public Java API and resolves imports.

| Stage | Where to look | What to check |
| --- | --- | --- |
| Find packets | `ProtocolRegistrations`, `SourceIndex` | Follow the builder calls in order. Each packet and bundle delimiter takes the next ID for its state and direction. |
| Select a layout | `Analyzer`, `ModelExtractor` | Resolve the registered codec field. A specialized rule that rejects a layout stops extraction for that packet. |
| Check the bytes | `CodecRules`, `CodecMethods`, `BufferOperations` | Compare the fields, limits and byte order in both directions. Each `Wire` records a Java type, a codec expression and a wire shape. |
| Resolve dependencies | `SchemaGraph`, `PayloadApi`, `ComponentReferences`, `ModelNames` | Follow references from registrations to models and dispatch tables. Bind public types and rename Java symbols in the same pass. |
| Write Java | `CodecAst`, `ModelJavaEmitter`, `PayloadJavaEmitter`, `Emitter` | Build JavaParser nodes and format each file with Palantir Java Format. Inspect the report in `protocol/build/generated/resources/packetforge/protocol.json`. |

Use `JavaAst.member` for declarations, `JavaAst.statement` for statements and `JavaAst.expression` for expressions. Each numbered slot, such as `$0`, accepts a type or an expression according to its position. The generator clones each argument and leaves string literals unchanged.

### Trace two 26.4 packets

Start in `build/minecraft/26.4/sources/net/minecraft/network/protocol/game/GameProtocols.java`. Compare each packet with its generated record in `protocol/build/generated/java/org/stackanvil/packetforge/protocol/packet/game/`.

**Health update.** `ClientboundSetHealthPacket` uses a buffer constructor and a writer. The constructor reads a float, a variable-length integer and another float. `BufferOperations` pairs those reads with the writes. The generated record has three fields in that order. The middle field, `food`, uses `WireCodecs.VAR_INT`. Replacing the writer with `writeInt` changes the bytes even though the Java field still has type `int`.

**Command suggestions.** Follow `ServerboundCommandSuggestionPacket.STREAM_CODEC` into `createStreamCodec(32500)`. The factory passes `maxLength` to `ByteBufCodecs.stringUtf8`. `ExpressionEvaluator` follows the argument into the factory. `CodecRules` builds the expression `WireCodecs.string(32500)` for the second field, `command`. Check the registered field before copying this limit. The chat-only reader calls the same factory with 256.

**Command trees.** Use `CommandTreeCodecs.node(arguments, suggestions)` with the two registry codecs. This replaces the old `node(Map)` overload. The generator reads both registries from the 26.4 sources.

### Choose an extraction rule

Declare buffer operations in `BufferOperations`. For bounded operations, specify the default limit, codec field, factory name and whether the writer accepts a limit. `CodecRules` uses these declarations to match factory calls.

Use `AstPattern.requireMethod` to match a method body by parameter position. Use `CodecMethods.verify` when the writer must use values that the reader captures.

Use `AstPattern` for a recurring source layout. A matching factory with an invalid operand fails immediately. For a required statement pattern, the diagnostic shows the expected operation and the source that failed to match. For example, a query writer that calls `writeUtf` instead of `writeIdentifier` fails at the channel write. Check the source line and the reader before changing the pattern.

`ModelExtractor` tries specialized rules before general rules. If a recognized layout fails validation, extraction stops. When a program uses unsupported Java operations, `LinearWireProjection` can recover independent reads and writes from the same methods. A proven mismatch blocks this fallback. `ModelResolver` tracks model identity and recursion. `CodecResolver`, `CompositeAnalyzer`, `ConstructorAnalyzer` and `ConstantEvaluator` handle codec expressions, composite fields, constructors and numeric limits.

Use `$$body: {}` in a statement pattern to capture a complete branch or loop body. Check each captured statement before accepting the layout.

Use `AstPattern.first` for alternatives and `suffix` for a trailing statement sequence. Use `refine` to match a captured expression with the same bindings. For example, `QueryPayloadFallback` checks that the lower bound, upper bound and skip call use the same length variable.

`BufferOperations` registers buffer methods by their full names. For example, `readList` pairs with `writeCollection`. Bounded operations share their defaults and limits with `CodecRules`. The same `WireShape.container` call builds the Java type, codec and report identity from the ordered operands. A size limit changes the codec only.

`ProgramLowerer` uses `MinecraftJavaAdapter` to resolve game types and identify buffer operations. `FlowAnalyzer` follows the supported Java expressions in evaluation order. Each path in `CodecFlow` records the conditions for that path and pairs each read with its write. A helper call has its own local variables. Only decoded packet fields pass from the reader to the writer.

`SymbolicExecution` gives each read a unique position. It follows decoded fields into the writer and checks the order, count, wire shape and origin of each write. It branches on boolean values, bit tests and integer or enum tags. When a writer rebuilds a packed word, the executor checks the tested flags and any shifted payload. Unused flag bits can change.

`SequenceFlow` checks both sides of fixed byte arrays, counted packed arrays and lists with a continuation bit. It matches the complete loops, including the count, field projections, masks and element codecs. The executor then treats the sequence as one transfer, independent of its runtime length.

`JavaFlowEmitter` assigns each transfer a unique site number. JavaParser preserves the number when it copies a call. The emitter uses the paired sites to render both directions. It rejects any transfer that no verified path covers. Loop patterns use a separate copy to compare the element codecs before verification.

The original Java blocks supply control flow, helpers, casts and allocation guards. The verifier checks the origin of narrowed and clamped values. It cannot prove that every value survives a round trip unchanged.

The executor allows up to 256 paths and 65,536 evaluation steps per codec, including replay. A mismatch or exhausted budget stops extraction with a diagnostic. An unsupported operation cannot produce an imperative codec. Independent linear projections can still recover physical fields when the source has matching, unconditional read and write sequences.

Supported patterns include direct buffer constructors and writers, record constructor delegation, `Packet.codec`, `StreamCodec.unit`, and `StreamCodec.composite`, wrapper mappings, and constructor/writer pairs for nested data. Supported validation guards remain in generated constructors, including compact record constructors. Shared wire codecs cover primitives, variable integers, bounded UTF-8, UUIDs, identifiers, byte arrays, packed block positions, nullable values, optional values, maps, sets, fixed-size lists, and ordinary lists. UTF-8 decoding uses vanilla's replacement behavior for malformed byte sequences. Movement vectors use standalone value types and shared codecs for their full and compact representations. Relative entity movement uses `MovementDelta.Linear` or timed `MovementDelta.Stepped` values. The outer packet supplies the step count. Stepped movement also carries the `startImmediately` flag. Equipment updates use ordered `Pair<EquipmentSlot, ItemStack>` entries and retain their continuation-bit encoding. Packed section changes expose position and block-state ID arrays, with decoded allocation sizes bounded by the available input bytes. The analyzer also follows supported codec aliases and nested value codecs.

For linear layouts, the analyzer checks field order and matching read/write operations. It recovers ordinal enums, continuous and sparse enum ID maps, named enum values and their fallback rules, matching enum switch expressions, and enum-held constructor decoders with virtual payload writers. The latter recovers all six boss-event operations, including the payload-free remove operation. Registry values use numeric wire IDs or `RegistryValue<T>` for references with an inline alternative. `HolderSet` represents registry tags and explicit ID lists. `ComponentPatch` holds typed component values and explicit removals. `ItemStack` holds its count, item ID, and component patch. Shared codecs support both ordinary and length-delimited component payloads. Entity metadata uses indexed `MetadataEntry<EntityDataSerializersPayload>` values and a terminating byte. The analyzer recovers all 44 serializer IDs from the explicit registration sequence. Text fields use Adventure types. Other NBT-backed fields use `NbtTag`, and other JSON-backed fields use Gson `JsonElement`. Applications interpret the registry IDs and NBT schemas. Generated records describe wire values, and the report records their original types and factories. Domain-only `StreamCodec.map` transformations retain the underlying wire type and record the source mapping as projection metadata.

Unknown packet layouts remain in `GeneratedProtocol.DESCRIPTORS` and the JSON report. They have no registered codec. Their original IDs remain reserved. Unknown registration operations fail generation because they can shift every later ID.

Enum and registry dispatch tables produce sealed payload hierarchies with lazy case codecs. `PayloadApi` lowers the recovered schemas after dependency validation. `ComponentReferences` binds component reference fields to typed keys. `StatusWire` validates the source JSON schema before selecting the typed status codec. After validation, `ModelNames` uses `PayloadApi` to bind public types in fields, nested collections and imperative local variables. `PayloadJavaEmitter` emits typed case records and discriminator codecs as Java syntax nodes. Name collisions and unbound payload shapes fail generation. Static factory evaluation follows constructor captures, inherited accessor methods, component builders, and registration helpers. Generic codec factories get separate generated wire types for distinct schemas. Recursive codecs use lazy references. `SchemaGraph` follows model and dispatch references in wire shapes, even when a wire has no Java expression. It also reads Java syntax nodes for references in model types, guards and helpers. Analysis passes the reachable models and dispatch tables to the emitter. Only packets with complete dependencies contribute to this selection. String values and diagnostic metadata do not create dependencies. A packet that reaches an unfinished table is rejected. Complete tables cover filter masks, position paths, statistics, number formats, debug subscriptions, particles, recipe displays, slot displays, consume effects, and all 123 data-component types. Component predicates also use a recovered discriminator spanning two registries. The report lists every unresolved registry payload by numeric ID and name. Incomplete tables do not produce runtime codecs. Custom-payload tables contain the declared channel codecs and a bounded remaining-byte fallback. Unknown channel data stays available as `byte[]`; vanilla deliberately discards it. Known channel codecs retain their own limits. Their payloads do not inherit the fallback limit.

Map-update payloads use a recovered optional-record pattern where the leading unsigned byte also marks absence. Reader and writer field order must match. Tracked waypoints use a shared identifier and icon header followed by one of four recovered subclass payloads. The analyzer checks superclass forwarding and the discriminator of each subclass before separating its contents into a generated record. Advancement updates include display flags and optional background textures. Merchant offers retain their serialized fields, including the exhaustion flag separately from the use count; callers should supply canonical values when comparing with vanilla, which normalizes exhausted offers. For new source patterns, add a lowering rule to the generator, add a wire primitive to `commons` when needed, and add behavior tests.

Login queries expose their transaction ID, channel where present, and custom `data` bytes. Vanilla discards unknown query data; the generated library retains it. For `ServerboundCustomQueryAnswerPacket`, `data` includes the nullable presence byte: `{0}` represents no answer, and `{1, ...}` represents an answer followed by its custom bytes. The source reader consumes this whole remainder without interpreting that byte, so the generated decoder also retains empty or noncanonical remainders. Both query readers limit the remainder to 1,048,576 bytes. Their writers retain the source's unbounded output behavior. The report marks this projection explicitly.

Player-info updates expose a set of generated `Action` enum values and a list of `ActionEntry<Action, ClientboundPlayerInfoUpdateActionPayload>` values. Each entry holds its UUID and typed action payloads. Entries reject map keys that disagree with their payload cases. The generator extracts all eight reader/writer lambda pairs from the source enum. A fixed mask selects which payloads appear for every entry. Shared codecs write them in enum order, require each selected payload, and ignore values for unselected actions. Tests compare all 256 masks with two player entries and three payload variants against vanilla.

Command trees expose `CommandNode<SerializableArgumentTypesPayload, SerializableSuggestionTypesPayload>` values. Each node carries flags, child IDs, an optional redirect, and an optional literal or argument stub. Argument and suggestion types use separate registries. The decoder rejects unknown IDs. Numeric arguments store optional minimum and maximum values in `NumericBounds`. The packet constructor checks child and redirect cycles separately. As in vanilla, these checks ignore references outside the node set.

### Matching a codec

Use `AstPattern` to describe the Java code that reads or writes a value. For example, `return $$codec.decode($input);` matches one return statement. Bind `$input` to the method parameter. The matcher captures the receiver as `$$codec`, which can be a field or a call such as `select(context)`. Resolve that expression before accepting the match. Repeated names and captures must agree.

Use `CodecMethods.of` to find the reader and writer of an anonymous codec in either declaration order. Use `matchLambda` to bind lambda parameters by position. Check both directions and add a negative test that changes the wire layout, such as an extra read or a swapped argument.

### Measure an upgrade

Compare the last commit before the upgrade with the first commit that supports the new version. Include all upgrade commits in that range. Keep unrelated refactors outside it. Run these commands from the repository root.

```sh
before=12813d5^
after=12813d5
git diff --stat "$before" "$after" -- generator/src/main/java
git diff --stat "$before" "$after" -- generator/src/test/java
```

The 26.3 to 26.4 upgrade changed 10 production generator files, added 240 lines and removed 15. It also changed one generator test file. For the next upgrade, replace both revisions. Record the file count, additions and deletions separately for production and tests. Run `./gradlew build` and check registration coverage before comparing the totals. A smaller diff can still miss a packet or change its bytes.

## Generator CLI

Set `minecraftVersion` in `gradle.properties` to change the default for the build, tests, and packaged generator. Use `-PminecraftVersion=<id>` for one Gradle build or `--version <id>` for one generator run.

The generator can reuse existing decompiled sources. Relative paths resolve from the repository root with the Gradle `run` task. External source mode records an unknown protocol version because it lacks verified jar metadata. The supplied source tree must include the required Brigadier declarations as well as Minecraft sources.

```sh
./gradlew :generator:run --args='--version 26.4 --sources /path/to/sources --output /path/to/generated'
./gradlew :generator:run --args='--version 26.4 --cache build/minecraft --output build/generated --strict'
```

`--strict` returns a failure when any registration lacks a codec. Normal protocol builds enable this check. The report is written before a coverage failure, so new versions can be investigated with the CLI without `--strict`. The generator only replaces empty output directories or directories that contain its ownership marker.

## Validation

`./gradlew test` tests malformed wire inputs, field mismatches, generated Java compilation, and packet ID preservation. It round-trips three sample cases for each generated registration. Imperative codecs also receive mutations of valid seed bodies. Focused tests exercise conditional fields and bit flags. The compatibility test loads the verified server jar in an isolated class loader and initializes vanilla registries. This runs in tests only.

The current suite covers 792 generated round trips and 8,837 vanilla comparisons. These cover 3,723 packet bodies, 1,788 dispatch payloads, 1,476 component patches, 32 nested-value and sparse-enum cases, 1,377 named-codec, context, command-flag, graph, and payload boundary cases, 111 rich-text, style, and event cases, 274 identifier cases, and 56 status cases for 26.4. It also compares all 264 packet IDs, directions, states, and names with vanilla protocol details, verifies every recovered registry discriminator, and rejects source-invalid payload cases. Command tests cover all 256 node-flag bytes and all 256 bound-flag bytes for each numeric argument type. It compares encoded bytes, then compares complete decoded wire values when unordered NBT entries change order. Sample cases do not prove every value or branch. Live client/server interoperability and other Minecraft versions are not validated. The coverage report includes exact input hashes and tool versions for reproducing the extraction.

Transport tests separately compare frame, compression, cipher, authentication digest, X25519 exchange, directional keys and IVs, username validation, and offline UUID behavior with isolated vanilla code. Loopback tests cover status, online and offline login, HTTP discovery and authentication with local mocks, concurrent sends, compressed and encrypted packets, configuration and reconfiguration, cookies, plugin queries, rejection paths, timeouts, callback failures, and connection shutdown. They do not use live account credentials or connect to a live Minecraft client or server.

## Git hooks

Install [Lefthook](https://lefthook.dev/install/) 1.13.6 or newer, then run `lefthook install` once per checkout.
Commits check staged whitespace. Before pushing source or build-script changes, the hook runs `./gradlew spotlessCheck`.
The pre-push hook compares `HEAD` with the branch's upstream. Keep the upstream set to the branch that you push.
