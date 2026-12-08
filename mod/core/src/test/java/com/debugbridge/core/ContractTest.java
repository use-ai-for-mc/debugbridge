package com.debugbridge.core;

import static org.junit.jupiter.api.Assertions.*;

import com.debugbridge.core.block.NearbyBlocksProvider;
import com.debugbridge.core.chat.ChatHistoryProvider;
import com.debugbridge.core.entity.LookedAtEntityProvider;
import com.debugbridge.core.entity.NearbyEntitiesProvider;
import com.debugbridge.core.mapping.MappingResolver;
import com.debugbridge.core.mapping.PassthroughResolver;
import com.debugbridge.core.protocol.dto.BlockDetailsDto;
import com.debugbridge.core.protocol.dto.BlockItemDto;
import com.debugbridge.core.protocol.dto.BlockSummaryDto;
import com.debugbridge.core.protocol.dto.ChatMessageDto;
import com.debugbridge.core.protocol.dto.EntityDetailsDto;
import com.debugbridge.core.protocol.dto.EntityPrimaryEquipmentDto;
import com.debugbridge.core.protocol.dto.EntitySummaryDto;
import com.debugbridge.core.protocol.dto.ItemStackDto;
import com.debugbridge.core.protocol.dto.ScreenInspectDto;
import com.debugbridge.core.protocol.dto.ScreenWidgetDto;
import com.debugbridge.core.protocol.dto.SlotDto;
import com.debugbridge.core.protocol.dto.SnapshotDto;
import com.debugbridge.core.protocol.dto.SnapshotPlayerDto;
import com.debugbridge.core.protocol.dto.SnapshotTargetDto;
import com.debugbridge.core.protocol.dto.SnapshotVehicleDto;
import com.debugbridge.core.protocol.dto.SnapshotWorldDto;
import com.debugbridge.core.protocol.dto.Vec3Dto;
import com.debugbridge.core.screen.ScreenInspectProvider;
import com.debugbridge.core.script.DirectDispatcher;
import com.debugbridge.core.server.BridgeServer;
import com.debugbridge.core.session.SessionControlProvider;
import com.debugbridge.core.snapshot.GameStateProvider;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;
import org.junit.jupiter.api.*;

/**
 * Wire-contract tests that pin the JSON shape produced by each endpoint.
 *
 * <p>This is the foundation of {@code MULTIVERSION_PLAN.md} Phase 1: every
 * version-specific provider must serialize to the same DTO, so a single test
 * here is enough to catch cross-version drift. Phase 1 starts with two
 * endpoints — {@code status} (no provider, exercises the omit-nulls path) and
 * {@code lookedAtEntity} (provider-driven, exercises the keep-nulls path).
 * Subsequent phases extend this file as more endpoints migrate to DTOs.
 *
 * <p>Tests use a stub {@link LookedAtEntityProvider} and the {@link
 * PassthroughResolver}, so no live Minecraft client is required.
 */
class ContractTest {
    private static BridgeServer server;
    private static final int PORT = 19885;
    /** Temp game-dir for the {@code status} positive test; null when not in use. */
    private static volatile Path tempGameDir;
    /** Looked-at entity id served by the stub; volatile because tests mutate it. */
    private static volatile Integer stubLookedAtId = null;
    /** Chat messages the stub will return; tests mutate per case. */
    private static volatile List<ChatMessageDto> stubChatMessages = List.of();
    /** ScreenInspect DTO the stub will return; tests mutate per case. */
    private static volatile ScreenInspectDto stubScreenInspect = closedScreenDto();
    /** NearbyBlocks list the stub will return; tests mutate per case. */
    private static volatile List<BlockSummaryDto> stubNearbyBlocks = List.of();
    /** BlockDetails DTO the stub will return; null = "gone". */
    private static volatile BlockDetailsDto stubBlockDetails = null;
    /** NearbyEntities list the stub will return; tests mutate per case. */
    private static volatile List<EntitySummaryDto> stubNearbyEntities = List.of();
    /** EntityDetails DTO the stub will return; null = "gone". */
    private static volatile EntityDetailsDto stubEntityDetails = null;
    /** Snapshot DTO the stub will return; tests mutate per case. */
    private static volatile SnapshotDto stubSnapshot = baseSnapshot();
    /** Session-control calls the stub records, e.g. "joinServer:host:25565:true". */
    private static final List<String> sessionControlCalls = new java.util.concurrent.CopyOnWriteArrayList<>();

    private TestClient client;

    @BeforeAll
    static void startServer() throws Exception {
        // Test resolver:
        //   - maps `net.minecraft.class_1277` → `net.minecraft.world.SimpleContainer`
        //     so the screenInspect/snapshot/etc. tests can verify the kernel's
        //     `unresolveClass` is applied to the right fields;
        //   - exposes a fixed mini "world" of three classes with members,
        //     so the search-endpoint tests can iterate over real data without
        //     needing a live Minecraft mappings dump.
        MappingResolver resolver = new PassthroughResolver("test") {
            @Override
            public String unresolveClass(String name) {
                if ("net.minecraft.class_1277".equals(name)) {
                    return "net.minecraft.world.SimpleContainer";
                }
                return name;
            }

            @Override
            public java.util.Collection<String> getAllClassNames() {
                return List.of(
                        "net.minecraft.world.entity.Entity",
                        "net.minecraft.world.entity.LivingEntity",
                        "net.minecraft.world.item.ItemStack");
            }

            @Override
            public java.util.Collection<String> getMethodSignatures(String mojang) {
                return switch (mojang) {
                    case "net.minecraft.world.entity.Entity" -> List.of("getId", "tick", "getX");
                    case "net.minecraft.world.entity.LivingEntity" -> List.of("getHealth", "getMaxHealth");
                    case "net.minecraft.world.item.ItemStack" -> List.of("getCount", "getItem");
                    default -> List.of();
                };
            }

            @Override
            public java.util.Collection<String> getFieldNames(String mojang) {
                return switch (mojang) {
                    case "net.minecraft.world.entity.Entity" -> List.of("id", "level");
                    case "net.minecraft.world.entity.LivingEntity" -> List.of("health");
                    case "net.minecraft.world.item.ItemStack" -> List.of("count");
                    default -> List.of();
                };
            }
        };
        server = new BridgeServer(PORT, resolver, new DirectDispatcher(), (GameStateProvider) () -> stubSnapshot);
        // Stub providers — return whatever the test fixtured.
        server.setLookedAtEntityProvider((LookedAtEntityProvider) range -> stubLookedAtId);
        server.setChatHistoryProvider((ChatHistoryProvider) (limit, r, includeJson) -> stubChatMessages);
        server.setScreenInspectProvider((ScreenInspectProvider) () -> stubScreenInspect);
        server.setBlocksProvider(new NearbyBlocksProvider() {
            @Override
            public List<BlockSummaryDto> getNearbyBlocks(double range, int limit) {
                return stubNearbyBlocks;
            }

            @Override
            public BlockDetailsDto getBlockDetails(int x, int y, int z) {
                return stubBlockDetails;
            }
        });
        server.setEntitiesProvider(new NearbyEntitiesProvider() {
            @Override
            public List<EntitySummaryDto> getNearbyEntities(double range, int limit) {
                return stubNearbyEntities;
            }

            @Override
            public EntityDetailsDto getEntityDetails(int entityId) {
                return stubEntityDetails;
            }
        });
        server.setSessionControlProvider(new SessionControlProvider() {
            @Override
            public void disconnect() {
                sessionControlCalls.add("disconnect");
            }

            @Override
            public void joinServer(String address, boolean acceptResourcePacks) {
                sessionControlCalls.add("joinServer:" + address + ":" + acceptResourcePacks);
            }

            @Override
            public void quit() {
                sessionControlCalls.add("quit");
            }
        });
        server.start();
        Thread.sleep(500);
    }

    private static ScreenInspectDto closedScreenDto() {
        ScreenInspectDto d = new ScreenInspectDto();
        d.open = false;
        return d;
    }

    @AfterAll
    static void stopServer() throws Exception {
        if (server != null) server.stop();
    }

    @BeforeEach
    void connect() throws Exception {
        client = new TestClient(new URI("ws://127.0.0.1:" + PORT));
        assertTrue(client.connectBlocking(3, TimeUnit.SECONDS));
        // Reset per-test state.
        server.setGameDir(null);
        tempGameDir = null;
        stubLookedAtId = null;
        stubChatMessages = List.of();
        stubScreenInspect = closedScreenDto();
        stubNearbyBlocks = List.of();
        stubBlockDetails = null;
        stubNearbyEntities = List.of();
        stubEntityDetails = null;
        stubSnapshot = baseSnapshot();
        server.setSessionControlEnabled(false);
        sessionControlCalls.clear();
    }

    private static SnapshotDto baseSnapshot() {
        SnapshotDto s = new SnapshotDto();
        s.fps = 60;
        s.version = "test";
        return s;
    }

    @AfterEach
    void disconnect() throws Exception {
        if (client != null) client.closeBlocking();
        if (tempGameDir != null) {
            // Best-effort cleanup of the temp dir tree.
            Files.walk(tempGameDir).sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignore) {
                }
            });
        }
    }

    // ==================== status ====================

    @Test
    void testStatusOmitsLogPathsWhenNoGameDir() throws Exception {
        JsonObject result = call("status").getAsJsonObject("result");

        // Always-present fields.
        assertEquals(
                Set.of("version", "mappingStatus", "obfuscated", "refs", "sessionControlEnabled"),
                result.keySet(),
                "status without a gameDir should emit exactly the always-present fields, " + "not null log paths. Got: "
                        + result);
        assertEquals("test", result.get("version").getAsString());
        assertEquals("passthrough", result.get("mappingStatus").getAsString());
        assertFalse(result.get("obfuscated").getAsBoolean());
        assertTrue(result.get("refs").isJsonPrimitive()
                && result.get("refs").getAsJsonPrimitive().isNumber());
    }

    @Test
    void testStatusEmitsLogPathsWhenGameDirSet() throws Exception {
        Path dir = Files.createTempDirectory("debugbridge-contract-test");
        Files.createDirectories(dir.resolve("logs"));
        Files.writeString(dir.resolve("logs/latest.log"), "");
        tempGameDir = dir;
        server.setGameDir(dir);

        JsonObject result = call("status").getAsJsonObject("result");
        Set<String> expected = Set.of(
                "version",
                "mappingStatus",
                "obfuscated",
                "refs",
                "sessionControlEnabled",
                "gameDir",
                "logsDir",
                "latestLog",
                "latestLogExists",
                "debugLog",
                "debugLogExists");
        assertEquals(expected, result.keySet(), "status with gameDir set should emit all 11 fields. Got: " + result);
        assertTrue(result.get("latestLogExists").getAsBoolean(), "latest.log was created");
        assertFalse(result.get("debugLogExists").getAsBoolean(), "debug.log was not created");
        assertTrue(
                result.get("gameDir").getAsString().endsWith(dir.getFileName().toString()));
    }

    // ==================== lookedAtEntity ====================

    @Test
    void testLookedAtEntityEmitsExplicitNullWhenNoTarget() throws Exception {
        stubLookedAtId = null;
        JsonObject result = call("lookedAtEntity").getAsJsonObject("result");

        // The key MUST be present and the value MUST be JsonNull. Clients
        // distinguish "no target in range" from "malformed response" by this
        // exact shape.
        assertTrue(result.has("entityId"), "entityId key must be present even when null. Got: " + result);
        assertTrue(
                result.get("entityId").isJsonNull(), "entityId must be JsonNull, not omitted, not 0. Got: " + result);
        assertEquals(1, result.size(), "result should contain only entityId. Got: " + result);
    }

    @Test
    void testLookedAtEntityEmitsIntWhenTargeting() throws Exception {
        stubLookedAtId = 12345;
        JsonObject result = call("lookedAtEntity").getAsJsonObject("result");
        assertEquals(12345, result.get("entityId").getAsInt());
        assertEquals(1, result.size());
    }

    // ==================== chatHistory ====================

    @Test
    void testChatHistoryEmitsEmptyShapeWhenNoMessages() throws Exception {
        stubChatMessages = List.of();
        JsonObject result = call("chatHistory").getAsJsonObject("result");
        assertEquals(Set.of("messages", "count"), result.keySet());
        assertEquals(0, result.get("count").getAsInt());
        assertEquals(0, result.getAsJsonArray("messages").size());
    }

    @Test
    void testChatHistoryEmitsPlainAndAddedTimeOmittingNulls() throws Exception {
        ChatMessageDto m1 = new ChatMessageDto();
        m1.plain = "hello";
        m1.addedTime = 1000;
        ChatMessageDto m2 = new ChatMessageDto();
        m2.plain = "world"; // no addedTime — must be omitted on the wire
        stubChatMessages = List.of(m1, m2);

        JsonObject result = call("chatHistory").getAsJsonObject("result");
        JsonArray messages = result.getAsJsonArray("messages");
        assertEquals(2, result.get("count").getAsInt());
        assertEquals(2, messages.size());

        JsonObject first = messages.get(0).getAsJsonObject();
        assertEquals(
                Set.of("plain", "addedTime"),
                first.keySet(),
                "First message: plain + addedTime, no json. Got: " + first);
        assertEquals("hello", first.get("plain").getAsString());
        assertEquals(1000, first.get("addedTime").getAsInt());

        JsonObject second = messages.get(1).getAsJsonObject();
        assertEquals(
                Set.of("plain"),
                second.keySet(),
                "Second message: addedTime is null, must be omitted (not emitted as null). Got: " + second);
    }

    @Test
    void testChatHistoryIncludesJsonFieldWhenStubProvidesIt() throws Exception {
        ChatMessageDto m = new ChatMessageDto();
        m.plain = "styled";
        m.addedTime = 500;
        // Arbitrary JSON shape — stand-in for ComponentSerialization output.
        JsonObject styled = new JsonObject();
        styled.addProperty("text", "styled");
        styled.addProperty("color", "red");
        m.json = styled;
        stubChatMessages = List.of(m);

        JsonObject result = call("chatHistory").getAsJsonObject("result");
        JsonObject only = result.getAsJsonArray("messages").get(0).getAsJsonObject();
        assertEquals(Set.of("plain", "addedTime", "json"), only.keySet());
        // The pass-through JSON round-trips byte-for-byte.
        assertEquals(styled, only.getAsJsonObject("json"));
    }

    // ==================== screenInspect ====================

    @Test
    void testScreenInspectClosedEmitsOnlyOpenFalse() throws Exception {
        // Default stub is a closed-screen DTO; reset by @BeforeEach.
        JsonObject result = call("screenInspect").getAsJsonObject("result");
        assertEquals(Set.of("open"), result.keySet(), "Closed screen must emit only `open: false`. Got: " + result);
        assertFalse(result.get("open").getAsBoolean());
    }

    @Test
    void testScreenInspectOpenContainerEmitsTypeMenuAndSlots() throws Exception {
        ScreenInspectDto dto = new ScreenInspectDto();
        dto.open = true;
        dto.type = "net.minecraft.client.gui.screens.inventory.ContainerScreen";
        dto.title = "Test Chest";
        dto.menuClass = "net.minecraft.world.inventory.ChestMenu";

        SlotDto empty = new SlotDto();
        empty.idx = 0;
        // Use the intermediary that the test resolver knows how to map. The
        // assertion below pins that the handler applies the resolver — the
        // wire must NOT contain `class_1277`.
        empty.container = "net.minecraft.class_1277";

        SlotDto withItem = new SlotDto();
        withItem.idx = 1;
        withItem.container = "net.minecraft.class_1277";
        withItem.item = new ItemStackDto();
        withItem.item.itemId = "minecraft:diamond";
        withItem.item.count = 3;

        dto.slots = List.of(empty, withItem);
        stubScreenInspect = dto;

        JsonObject result = call("screenInspect").getAsJsonObject("result");
        assertTrue(result.get("open").getAsBoolean());
        assertEquals("Test Chest", result.get("title").getAsString());
        assertEquals(2, result.getAsJsonArray("slots").size());

        JsonObject slot0 = result.getAsJsonArray("slots").get(0).getAsJsonObject();
        assertEquals(
                Set.of("idx", "container"),
                slot0.keySet(),
                "Empty slot has only idx + container, no item. Got: " + slot0);

        JsonObject slot1 = result.getAsJsonArray("slots").get(1).getAsJsonObject();
        assertEquals(Set.of("idx", "container", "item"), slot1.keySet());
        assertEquals(3, slot1.getAsJsonObject("item").get("count").getAsInt());
    }

    @Test
    void testScreenInspectAppliesResolverToSlotContainerThemeOneFix() throws Exception {
        // Pins the Theme 1 fix from the dream review queue: provider emits
        // raw runtime class name in slots[].container; handler must apply
        // unresolveClass before the value reaches the wire.
        ScreenInspectDto dto = new ScreenInspectDto();
        dto.open = true;
        dto.type = "net.minecraft.class_1277"; // resolver maps this
        dto.menuClass = "net.minecraft.class_1277"; // resolver maps this
        SlotDto slot = new SlotDto();
        slot.idx = 0;
        slot.container = "net.minecraft.class_1277"; // <-- the bug location
        dto.slots = List.of(slot);
        stubScreenInspect = dto;

        JsonObject result = call("screenInspect").getAsJsonObject("result");
        // All three runtime class-name fields must be remapped to the Mojang name.
        assertEquals("net.minecraft.world.SimpleContainer", result.get("type").getAsString());
        assertEquals(
                "net.minecraft.world.SimpleContainer", result.get("menuClass").getAsString());
        assertEquals(
                "net.minecraft.world.SimpleContainer",
                result.getAsJsonArray("slots")
                        .get(0)
                        .getAsJsonObject()
                        .get("container")
                        .getAsString(),
                "Theme 1 regression: slots[].container must be Mojang-mapped on the wire");
    }

    @Test
    void testScreenInspectV2GeometryWidgetsAndMappingResolution() throws Exception {
        ScreenInspectDto dto = new ScreenInspectDto();
        dto.open = true;
        dto.type = "net.minecraft.client.gui.screens.inventory.ContainerScreen";
        dto.title = "Chest";
        dto.width = 480;
        dto.height = 270;
        dto.guiScale = 2;
        dto.mouseX = 200;
        dto.mouseY = 120;
        dto.menuClass = "net.minecraft.world.inventory.ChestMenu";
        dto.leftPos = 152;
        dto.topPos = 52;
        dto.imageWidth = 176;
        dto.imageHeight = 166;
        dto.hoveredSlot = 0;

        SlotDto slot = new SlotDto();
        slot.idx = 0;
        slot.containerSlot = 0;
        slot.x = 160;
        slot.y = 70;
        slot.active = true;
        slot.container = "net.minecraft.class_1277";
        dto.slots = List.of(slot);

        ScreenWidgetDto widget = new ScreenWidgetDto();
        widget.type = "net.minecraft.class_1277";
        widget.x = 10;
        widget.y = 20;
        widget.width = 100;
        widget.height = 20;
        widget.message = "Done";
        widget.active = true;
        widget.visible = true;
        widget.focused = false;
        dto.widgets = List.of(widget);
        stubScreenInspect = dto;

        JsonObject result = call("screenInspect").getAsJsonObject("result");
        assertEquals(480, result.get("width").getAsInt());
        assertEquals(270, result.get("height").getAsInt());
        assertEquals(2, result.get("guiScale").getAsInt());
        assertEquals(200, result.get("mouseX").getAsInt());
        assertEquals(120, result.get("mouseY").getAsInt());
        assertEquals(152, result.get("leftPos").getAsInt());
        assertEquals(52, result.get("topPos").getAsInt());
        assertEquals(176, result.get("imageWidth").getAsInt());
        assertEquals(166, result.get("imageHeight").getAsInt());
        assertEquals(0, result.get("hoveredSlot").getAsInt());

        JsonObject wireSlot = result.getAsJsonArray("slots").get(0).getAsJsonObject();
        assertEquals(0, wireSlot.get("containerSlot").getAsInt());
        assertEquals(160, wireSlot.get("x").getAsInt());
        assertEquals(70, wireSlot.get("y").getAsInt());
        assertTrue(wireSlot.get("active").getAsBoolean());
        assertEquals(
                "net.minecraft.world.SimpleContainer", wireSlot.get("container").getAsString());

        JsonObject wireWidget = result.getAsJsonArray("widgets").get(0).getAsJsonObject();
        assertEquals(
                "net.minecraft.world.SimpleContainer", wireWidget.get("type").getAsString());
        assertEquals(10, wireWidget.get("x").getAsInt());
        assertEquals(20, wireWidget.get("y").getAsInt());
        assertEquals(100, wireWidget.get("width").getAsInt());
        assertEquals(20, wireWidget.get("height").getAsInt());
        assertEquals("Done", wireWidget.get("message").getAsString());
        assertTrue(wireWidget.get("active").getAsBoolean());
        assertTrue(wireWidget.get("visible").getAsBoolean());
        assertFalse(wireWidget.get("focused").getAsBoolean());
    }

    @Test
    void testScreenInspectOmitsItemFieldsWhenAbsent() throws Exception {
        // ItemStack with no damage and no custom name should produce a wire
        // shape with only itemId + count — damage/maxDamage/name omitted.
        ScreenInspectDto dto = new ScreenInspectDto();
        dto.open = true;
        dto.type = "x";
        SlotDto slot = new SlotDto();
        slot.idx = 0;
        slot.container = "y";
        slot.item = new ItemStackDto();
        slot.item.itemId = "minecraft:stone";
        slot.item.count = 64;
        dto.slots = List.of(slot);
        stubScreenInspect = dto;

        JsonObject result = call("screenInspect").getAsJsonObject("result");
        JsonObject item =
                result.getAsJsonArray("slots").get(0).getAsJsonObject().getAsJsonObject("item");
        assertEquals(
                Set.of("itemId", "count"),
                item.keySet(),
                "Optional damage/name fields must be omitted when null. Got: " + item);
    }

    // ==================== nearbyBlocks ====================

    @Test
    void testNearbyBlocksEmitsEmptyShape() throws Exception {
        stubNearbyBlocks = List.of();
        JsonObject result = call("nearbyBlocks").getAsJsonObject("result");
        assertEquals(Set.of("blocks", "count"), result.keySet());
        assertEquals(0, result.get("count").getAsInt());
        assertEquals(0, result.getAsJsonArray("blocks").size());
    }

    @Test
    void testNearbyBlocksAppliesResolverToType() throws Exception {
        BlockSummaryDto b = new BlockSummaryDto();
        b.x = 10;
        b.y = 64;
        b.z = -5;
        b.distance = 4.2;
        b.type = "net.minecraft.class_1277"; // resolver maps this
        b.blockId = "minecraft:chest";
        // preview omitted → must be absent on the wire
        stubNearbyBlocks = List.of(b);

        JsonObject result = call("nearbyBlocks").getAsJsonObject("result");
        JsonObject only = result.getAsJsonArray("blocks").get(0).getAsJsonObject();
        assertEquals(
                Set.of("x", "y", "z", "distance", "type", "blockId"),
                only.keySet(),
                "preview must drop when null. Got: " + only);
        assertEquals(
                "net.minecraft.world.SimpleContainer",
                only.get("type").getAsString(),
                "Resolver must map block-entity type names");
        assertEquals(4.2, only.get("distance").getAsDouble(), 0.0001);
        assertEquals(1, result.get("count").getAsInt());
    }

    // ==================== blockDetails ====================

    @Test
    void testBlockDetailsGoneWhenNoBlock() throws Exception {
        stubBlockDetails = null;
        JsonObject result = sendBlockDetails(0, 0, 0).getAsJsonObject("result");
        assertEquals(
                Set.of("gone"),
                result.keySet(),
                "When provider returns null, wire emits exactly {gone: true}. Got: " + result);
        assertTrue(result.get("gone").getAsBoolean());
    }

    @Test
    void testBlockDetailsSignShape() throws Exception {
        BlockDetailsDto d = new BlockDetailsDto();
        d.x = 1;
        d.y = 2;
        d.z = 3;
        d.type = "net.minecraft.class_1277";
        d.blockId = "minecraft:oak_sign";
        d.signLines = List.of("hello", "world", "", "");
        // signLinesBack/isWaxed null → must drop
        stubBlockDetails = d;

        JsonObject result = sendBlockDetails(1, 2, 3).getAsJsonObject("result");
        assertEquals(
                Set.of("x", "y", "z", "type", "blockId", "signLines"),
                result.keySet(),
                "Optional fields must drop when null. Got: " + result);
        assertEquals("net.minecraft.world.SimpleContainer", result.get("type").getAsString());
        assertEquals(4, result.getAsJsonArray("signLines").size());
        assertEquals("hello", result.getAsJsonArray("signLines").get(0).getAsString());
    }

    @Test
    void testBlockDetailsContainerShape() throws Exception {
        BlockDetailsDto d = new BlockDetailsDto();
        d.x = 1;
        d.y = 2;
        d.z = 3;
        d.type = "x";
        d.blockId = "minecraft:chest";
        d.containerSize = 27;
        BlockItemDto item = new BlockItemDto();
        item.slot = 5;
        item.itemId = "minecraft:diamond";
        item.count = 12;
        // damage/maxDamage/name null → must drop
        d.items = List.of(item);
        stubBlockDetails = d;

        JsonObject result = sendBlockDetails(1, 2, 3).getAsJsonObject("result");
        assertEquals(27, result.get("containerSize").getAsInt());
        JsonObject only = result.getAsJsonArray("items").get(0).getAsJsonObject();
        assertEquals(
                Set.of("slot", "itemId", "count"),
                only.keySet(),
                "Optional damage/name fields must drop. Got: " + only);
        assertEquals("minecraft:diamond", only.get("itemId").getAsString());
        assertEquals(12, only.get("count").getAsInt());
    }

    // ==================== nearbyEntities ====================

    @Test
    void testNearbyEntitiesEmptyShape() throws Exception {
        stubNearbyEntities = List.of();
        JsonObject result = call("nearbyEntities").getAsJsonObject("result");
        assertEquals(
                Set.of("entities", "count"),
                result.keySet(),
                "Empty list emits exactly entities + count, no icons. Got: " + result);
        assertEquals(0, result.get("count").getAsInt());
    }

    @Test
    void testNearbyEntitiesAppliesResolverToTypeAndOmitsNulls() throws Exception {
        EntitySummaryDto e = new EntitySummaryDto();
        e.id = 42;
        e.type = "net.minecraft.class_1277"; // resolver maps this
        e.distance = 3.5;
        e.x = 10.0;
        e.y = 64.0;
        e.z = -7.5;
        // customName, typeId, primaryEquipment all null → must drop on the wire.
        stubNearbyEntities = List.of(e);

        JsonObject result = call("nearbyEntities").getAsJsonObject("result");
        JsonObject only = result.getAsJsonArray("entities").get(0).getAsJsonObject();
        assertEquals(
                Set.of("id", "type", "distance", "x", "y", "z"),
                only.keySet(),
                "Optional fields must drop when null. Got: " + only);
        assertEquals(
                "net.minecraft.world.SimpleContainer",
                only.get("type").getAsString(),
                "Resolver must map runtime entity class names");
    }

    @Test
    void testNearbyEntitiesPrimaryEquipmentShape() throws Exception {
        EntitySummaryDto e = new EntitySummaryDto();
        e.id = 1;
        e.type = "x";
        e.distance = 0;
        e.x = 0;
        e.y = 0;
        e.z = 0;
        EntityPrimaryEquipmentDto eq = new EntityPrimaryEquipmentDto();
        eq.slot = "HEAD";
        eq.itemId = "minecraft:diamond_helmet";
        e.primaryEquipment = eq;
        stubNearbyEntities = List.of(e);

        JsonObject result = call("nearbyEntities").getAsJsonObject("result");
        JsonObject prim =
                result.getAsJsonArray("entities").get(0).getAsJsonObject().getAsJsonObject("primaryEquipment");
        assertEquals(Set.of("slot", "itemId"), prim.keySet());
        assertEquals("HEAD", prim.get("slot").getAsString());
    }

    // ==================== entityDetails ====================

    @Test
    void testEntityDetailsGoneWhenNull() throws Exception {
        stubEntityDetails = null;
        JsonObject p = new JsonObject();
        p.addProperty("entityId", 999);
        JsonObject result = call("entityDetails", p).getAsJsonObject("result");
        assertEquals(Set.of("gone"), result.keySet());
        assertTrue(result.get("gone").getAsBoolean());
    }

    @Test
    void testEntityDetailsAppliesResolverToTypeVehiclePassengers() throws Exception {
        // Pins the multi-field mapping behavior: type, vehicle, AND each
        // passenger entry should all go through unresolveClass.
        EntityDetailsDto d = new EntityDetailsDto();
        d.entityId = 7;
        d.type = "net.minecraft.class_1277";
        d.x = 1.0;
        d.y = 2.0;
        d.z = 3.0;
        d.distance = 0.0;
        d.isOnFire = false;
        d.isSprinting = false;
        d.vehicle = "net.minecraft.class_1277";
        d.passengers = List.of("net.minecraft.class_1277", "net.minecraft.class_1277");
        stubEntityDetails = d;

        JsonObject p = new JsonObject();
        p.addProperty("entityId", 7);
        JsonObject result = call("entityDetails", p).getAsJsonObject("result");

        assertEquals("net.minecraft.world.SimpleContainer", result.get("type").getAsString());
        assertEquals(
                "net.minecraft.world.SimpleContainer", result.get("vehicle").getAsString());
        var passengers = result.getAsJsonArray("passengers");
        assertEquals(2, passengers.size());
        assertEquals("net.minecraft.world.SimpleContainer", passengers.get(0).getAsString());
        assertEquals("net.minecraft.world.SimpleContainer", passengers.get(1).getAsString());
    }

    @Test
    void testEntityDetailsOmitsLivingFieldsForNonLiving() throws Exception {
        // Minimal "present" entity — no vehicle/passengers/equipment/etc.
        // Only required fields should appear on the wire.
        EntityDetailsDto d = new EntityDetailsDto();
        d.entityId = 1;
        d.type = "x";
        d.x = 0.0;
        d.y = 0.0;
        d.z = 0.0;
        d.distance = 0.0;
        d.isOnFire = false;
        d.isSprinting = false;
        stubEntityDetails = d;

        JsonObject p = new JsonObject();
        p.addProperty("entityId", 1);
        JsonObject result = call("entityDetails", p).getAsJsonObject("result");

        assertEquals(
                Set.of("entityId", "type", "x", "y", "z", "distance", "isOnFire", "isSprinting"),
                result.keySet(),
                "Only the always-emitted fields should appear when no living/vehicle/tags/etc. set. Got: " + result);
    }

    // ==================== snapshot ====================

    @Test
    void testSnapshotMinimalShape() throws Exception {
        // Default stub: just fps + version. No player, no target, no world.
        // The Phase 1 schema-lock removed the "player": "not in world" string;
        // omit-nulls means player is simply absent.
        JsonObject result = call("snapshot").getAsJsonObject("result");
        assertEquals(
                Set.of("fps", "version"),
                result.keySet(),
                "Snapshot with no player/target/world should emit only fps + version. Got: " + result);
        assertEquals(60, result.get("fps").getAsInt());
        assertEquals("test", result.get("version").getAsString());
    }

    @Test
    void testSnapshotFpsAlwaysInteger() throws Exception {
        // Pins the Phase 0 cross-version drift: fps must be a JSON number on
        // every version. The 1.19 provider parses an int from
        // `Minecraft.fpsString`; this test pins the contract that wherever
        // the value comes from, it lands on the wire as an integer.
        SnapshotDto s = baseSnapshot();
        s.fps = 83;
        stubSnapshot = s;
        JsonObject result = call("snapshot").getAsJsonObject("result");
        assertTrue(result.get("fps").isJsonPrimitive(), "fps must be a primitive");
        assertTrue(
                result.get("fps").getAsJsonPrimitive().isNumber(),
                "fps must be a number, not a string. Got: " + result.get("fps"));
        assertEquals(83, result.get("fps").getAsInt());
    }

    @Test
    void testSnapshotPlayerWithVehicleAppliesResolver() throws Exception {
        // Vehicle.type is the only nested class-name on the player branch.
        SnapshotDto s = baseSnapshot();
        SnapshotPlayerDto p = new SnapshotPlayerDto();
        p.name = "tester";
        p.x = 100;
        p.y = 64;
        p.z = 200;
        p.dimension = "minecraft:overworld";
        p.biome = "";
        p.velocity = new Vec3Dto(0, 0, 0);
        p.look = new Vec3Dto(1, 0, 0);
        SnapshotVehicleDto v = new SnapshotVehicleDto();
        v.entityId = 7;
        v.type = "net.minecraft.class_1277"; // resolver maps this
        p.vehicle = v;
        s.player = p;
        stubSnapshot = s;

        JsonObject result = call("snapshot").getAsJsonObject("result");
        JsonObject vehicle = result.getAsJsonObject("player").getAsJsonObject("vehicle");
        assertEquals(
                "net.minecraft.world.SimpleContainer",
                vehicle.get("type").getAsString(),
                "vehicle.type must be resolver-mapped");
    }

    @Test
    void testSnapshotTargetEntityAppliesResolver() throws Exception {
        SnapshotDto s = baseSnapshot();
        SnapshotTargetDto t = new SnapshotTargetDto();
        t.type = "entity";
        t.entityId = 99;
        t.entityType = "net.minecraft.class_1277"; // resolver maps this
        s.target = t;
        stubSnapshot = s;

        JsonObject result = call("snapshot").getAsJsonObject("result");
        JsonObject target = result.getAsJsonObject("target");
        assertEquals(
                "net.minecraft.world.SimpleContainer", target.get("entityType").getAsString());
        assertEquals("entity", target.get("type").getAsString());
        // Block-branch fields (x/y/z/face) must be absent on entity branch.
        assertEquals(
                Set.of("type", "entityId", "entityType"),
                target.keySet(),
                "Block-target fields must drop on entity branch. Got: " + target);
    }

    @Test
    void testSnapshotTargetBlockShape() throws Exception {
        SnapshotDto s = baseSnapshot();
        SnapshotTargetDto t = new SnapshotTargetDto();
        t.type = "block";
        t.x = 10;
        t.y = 64;
        t.z = -5;
        t.face = "north";
        s.target = t;
        stubSnapshot = s;

        JsonObject result = call("snapshot").getAsJsonObject("result");
        JsonObject target = result.getAsJsonObject("target");
        assertEquals(Set.of("type", "x", "y", "z", "face"), target.keySet());
        assertEquals("block", target.get("type").getAsString());
        assertEquals("north", target.get("face").getAsString());
    }

    @Test
    void testSnapshotWorldShape() throws Exception {
        SnapshotDto s = baseSnapshot();
        SnapshotWorldDto w = new SnapshotWorldDto();
        w.dayTime = 12345;
        w.isRaining = true;
        w.isThundering = false;
        s.world = w;
        stubSnapshot = s;

        JsonObject result = call("snapshot").getAsJsonObject("result");
        JsonObject world = result.getAsJsonObject("world");
        assertEquals(Set.of("dayTime", "isRaining", "isThundering"), world.keySet());
        assertEquals(12345, world.get("dayTime").getAsLong());
        assertTrue(world.get("isRaining").getAsBoolean());
        assertFalse(world.get("isThundering").getAsBoolean());
    }

    // ==================== search ====================

    @Test
    void testSearchEmptyOnNoMatch() throws Exception {
        JsonArray result = callSearch("zzz_no_match_xxx", null).getAsJsonArray("result");
        assertEquals(0, result.size(), "No-match pattern should yield an empty array, not null. Got: " + result);
    }

    @Test
    void testSearchClassHitOmitsOwner() throws Exception {
        // Class hits have no `owner` field on the wire — pin the omit-nulls
        // behavior end-to-end (DTO has the field; serializer drops it).
        JsonArray result = callSearch("ItemStack", "class").getAsJsonArray("result");
        assertEquals(1, result.size());
        JsonObject hit = result.get(0).getAsJsonObject();
        assertEquals(Set.of("type", "name"), hit.keySet(), "Class hits must not emit owner. Got: " + hit);
        assertEquals("class", hit.get("type").getAsString());
        assertEquals("net.minecraft.world.item.ItemStack", hit.get("name").getAsString());
    }

    @Test
    void testSearchMethodHitIncludesOwner() throws Exception {
        JsonArray result = callSearch("getHealth", "method").getAsJsonArray("result");
        assertEquals(1, result.size());
        JsonObject hit = result.get(0).getAsJsonObject();
        assertEquals(Set.of("type", "name", "owner"), hit.keySet());
        assertEquals("method", hit.get("type").getAsString());
        assertEquals("getHealth", hit.get("name").getAsString());
        assertEquals("net.minecraft.world.entity.LivingEntity", hit.get("owner").getAsString());
    }

    @Test
    void testSearchFieldHitIncludesOwner() throws Exception {
        JsonArray result = callSearch("count", "field").getAsJsonArray("result");
        assertEquals(1, result.size());
        JsonObject hit = result.get(0).getAsJsonObject();
        assertEquals(Set.of("type", "name", "owner"), hit.keySet());
        assertEquals("field", hit.get("type").getAsString());
    }

    @Test
    void testSearchAllScopeIsDefault() throws Exception {
        // No scope key in payload → defaults to "all".
        JsonArray result = callSearch("get", null).getAsJsonArray("result");
        // All "get*" methods + maybe field/class hits. Exact set depends on
        // resolver fixture; just ensure we got method results across multiple
        // owners to prove the all-scope iterates everything.
        assertTrue(result.size() >= 3, "Expected ≥3 hits across types. Got: " + result);
        java.util.Set<String> types = new java.util.HashSet<>();
        for (var el : result) types.add(el.getAsJsonObject().get("type").getAsString());
        assertTrue(types.contains("method"), "Default-scope search must include method hits. Got types: " + types);
    }

    // ==================== Helpers ====================

    private JsonObject callSearch(String pattern, String scope) throws Exception {
        JsonObject payload = new JsonObject();
        payload.addProperty("pattern", pattern);
        if (scope != null) payload.addProperty("scope", scope);
        return call("search", payload);
    }

    // ==================== session control ====================

    @Test
    void testSessionControlDisabledByDefault() throws Exception {
        JsonObject join = new JsonObject();
        join.addProperty("address", "localhost:25565");

        assertTrue(callExpectError("disconnect", new JsonObject()).contains("disabled"));
        assertTrue(callExpectError("joinServer", join).contains("disabled"));
        assertTrue(callExpectError("quit", new JsonObject()).contains("disabled"));
        assertTrue(sessionControlCalls.isEmpty(), "provider must not be reached while disabled");
    }

    @Test
    void testSessionControlDispatchesWhenEnabled() throws Exception {
        server.setSessionControlEnabled(true);

        JsonObject result = call("disconnect").getAsJsonObject("result");
        assertEquals("disconnecting", result.get("status").getAsString());

        JsonObject join = new JsonObject();
        join.addProperty("address", "  localhost:25565  ");
        result = call("joinServer", join).getAsJsonObject("result");
        assertEquals("connecting", result.get("status").getAsString());
        assertEquals("localhost:25565", result.get("address").getAsString(), "address should be trimmed");

        join = new JsonObject();
        join.addProperty("address", "example.com");
        join.addProperty("acceptResourcePacks", false);
        call("joinServer", join);

        result = call("quit").getAsJsonObject("result");
        assertEquals("quitting", result.get("status").getAsString());

        assertEquals(
                List.of("disconnect", "joinServer:localhost:25565:true", "joinServer:example.com:false", "quit"),
                sessionControlCalls);
    }

    @Test
    void testJoinServerRejectsBadAddress() throws Exception {
        server.setSessionControlEnabled(true);

        assertTrue(callExpectError("joinServer", new JsonObject()).contains("'address'"));

        JsonObject blank = new JsonObject();
        blank.addProperty("address", "   ");
        assertTrue(callExpectError("joinServer", blank).contains("'address'"));

        assertTrue(sessionControlCalls.isEmpty(), "provider must not see invalid requests");
    }

    @Test
    void testStatusReportsSessionControlCapability() throws Exception {
        assertFalse(call("status")
                .getAsJsonObject("result")
                .get("sessionControlEnabled")
                .getAsBoolean());

        server.setSessionControlEnabled(true);
        assertTrue(call("status")
                .getAsJsonObject("result")
                .get("sessionControlEnabled")
                .getAsBoolean());
    }

    private JsonObject call(String type) throws Exception {
        return call(type, new JsonObject());
    }

    private JsonObject call(String type, JsonObject payload) throws Exception {
        JsonObject resp = callRaw(type, payload);
        assertTrue(resp.get("success").getAsBoolean(), "Request failed: " + resp);
        return resp;
    }

    /** As {@link #call} but expecting failure; returns the error message. */
    private String callExpectError(String type, JsonObject payload) throws Exception {
        JsonObject resp = callRaw(type, payload);
        assertFalse(resp.get("success").getAsBoolean(), "Expected failure, got: " + resp);
        return resp.get("error").getAsString();
    }

    private JsonObject callRaw(String type, JsonObject payload) throws Exception {
        JsonObject req = new JsonObject();
        req.addProperty("id", "ct_" + System.nanoTime());
        req.addProperty("type", type);
        req.add("payload", payload);
        client.send(new Gson().toJson(req));
        String response = client.responses.poll(5, TimeUnit.SECONDS);
        assertNotNull(response, "No response within 5s");
        JsonElement el = JsonParser.parseString(response);
        return el.getAsJsonObject();
    }

    private JsonObject sendBlockDetails(int x, int y, int z) throws Exception {
        JsonObject p = new JsonObject();
        p.addProperty("x", x);
        p.addProperty("y", y);
        p.addProperty("z", z);
        return call("blockDetails", p);
    }

    private static class TestClient extends WebSocketClient {
        final LinkedBlockingQueue<String> responses = new LinkedBlockingQueue<>();

        TestClient(URI uri) {
            super(uri);
        }

        @Override
        public void onOpen(ServerHandshake h) {}

        @Override
        public void onMessage(String msg) {
            responses.offer(msg);
        }

        @Override
        public void onClose(int c, String r, boolean rem) {}

        @Override
        public void onError(Exception e) {
            e.printStackTrace();
        }
    }
}
