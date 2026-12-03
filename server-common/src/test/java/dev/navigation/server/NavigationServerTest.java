package dev.navigation.server;

import com.google.gson.JsonObject;
import dev.navigation.common.NavigationData;
import dev.navigation.common.NavigationData.Destination;
import dev.navigation.common.NavigationData.Snapshot;
import dev.navigation.common.Wire;
import dev.navigation.common.Wire.Commit;
import dev.navigation.common.Wire.Message;
import dev.navigation.common.Wire.Reply;
import dev.navigation.common.Wire.State;
import dev.navigation.common.Wire.TerrainCell;
import dev.navigation.common.Wire.WorldQuery;
import dev.navigation.common.Wire.WorldSection;
import dev.navigation.server.NavigationServer.Position;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NavigationServerTest {
    private static final String OVERWORLD = "minecraft:overworld";
    @TempDir
    Path directory;

    @Test
    @Timeout(5)
    void staleEditCannotOverwriteTheRevisionOnDisk() throws Exception {
        var platform = new TestPlatform();
        var first = platform.addEditor();
        var second = platform.addEditor();
        try (var service = start(platform)) {
            var base = subscribe(service, platform, first).snapshot();
            assertEquals(base, subscribe(service, platform, second).snapshot());
            var changed = new Snapshot(base.revision(), base.pages(), List.of(destination()));
            service.receive(first, Wire.encode("COMMIT", new Commit(11, base.revision(), changed)));
            while (!platform.hasFrames(first)) {
                service.tick();
                Thread.sleep(1);
            }
            var saved = Wire.read(platform.next(first), Reply.class);
            assertTrue(saved.success());
            assertEquals(11, saved.requestId());
            var live = Wire.read(platform.next(second), State.class).snapshot();
            service.receive(second, Wire.encode("COMMIT", new Commit(12, base.revision(), base)));
            var denial = Wire.read(platform.next(second), Reply.class);
            assertFalse(denial.success());
            assertEquals(12, denial.requestId());
            assertEquals(live, denial.state().snapshot());
            assertEquals(live, new NavigationFiles(directory, ignored -> {}).load().snapshot());
        }
    }

    @Test
    void revokedPermissionIsCheckedAtCommitTime() {
        var platform = new TestPlatform();
        var editor = platform.addEditor();
        try (var service = start(platform)) {
            var state = subscribe(service, platform, editor);
            assertTrue(state.editing());
            platform.editors.remove(editor);
            service.receive(editor, Wire.encode("COMMIT", new Commit(13, state.snapshot().revision(), state.snapshot())));
            var denial = Wire.read(platform.next(editor), Reply.class);
            assertFalse(denial.success());
            assertFalse(denial.state().editing());
            assertFalse(Files.exists(directory.resolve("data.json")));
        }
    }

    @Test
    void malformedCommitIsIgnoredWithoutBreakingTheSession() {
        var platform = new TestPlatform();
        var editor = platform.addEditor();
        try (var service = start(platform)) {
            subscribe(service, platform, editor);
            var incompleteSnapshot = new JsonObject();
            incompleteSnapshot.addProperty("revision", 0);
            var incompleteCommit = new JsonObject();
            incompleteCommit.addProperty("requestId", 14);
            incompleteCommit.addProperty("revision", 0);
            incompleteCommit.add("snapshot", incompleteSnapshot);
            assertDoesNotThrow(() -> service.receive(editor, Wire.encode("COMMIT", incompleteCommit)));
            assertFalse(Files.exists(directory.resolve("data.json")));
        }
    }

    @Test
    void worldQueriesNeverReachProviderOutsideTheConfiguredArea() throws Exception {
        var files = new NavigationFiles(directory, ignored -> {});
        var base = files.load().snapshot();
        files.save(new Snapshot(base.revision(), base.pages(), List.of(destination())));
        var policy = new RemotePolicy(true, 16, 8, List.of(new RemotePolicy.Area(OVERWORLD, 0, 64, 0, 31, 79, 31)));
        Files.writeString(directory.resolve("config.json"), Wire.GSON.toJson(policy.toJson()));
        var platform = new TestPlatform();
        var player = platform.addEditor();
        try (var service = start(platform)) {
            assertTrue(subscribe(service, platform, player).remote());
            var forbidden = new WorldQuery(1, "town", OVERWORLD, -1, 4, 0);
            service.receive(player, Wire.encode("WORLD_QUERY", forbidden));
            service.tick();
            assertEquals("WORLD_DENIED", platform.next(player).type());
            assertEquals(0, platform.reads);
            var permitted = new WorldQuery(2, "town", OVERWORLD, 1, 4, 0);
            service.receive(player, Wire.encode("WORLD_QUERY", permitted));
            service.tick();
            var message = platform.next(player);
            assertEquals("WORLD_SECTION", message.type());
            assertEquals(Wire.SECTION_SIZE, Wire.unpackSection(Wire.read(message, WorldSection.class).packedBase64()).size());
            assertEquals(1, platform.reads);
        }
    }

    private NavigationServer<UUID> start(TestPlatform platform) {
        return new NavigationServer<>(directory, platform, ignored -> {});
    }

    private static State subscribe(NavigationServer<UUID> service, TestPlatform platform, UUID player) {
        service.receive(player, Wire.encode("HELLO", null));
        var message = platform.next(player);
        assertEquals("STATE", message.type());
        return Wire.read(message, State.class);
    }

    private static Destination destination() {
        return new Destination("town", NavigationData.empty().pages().getFirst().id(), "마을", "",
                OVERWORLD, 8, 64, 8, 3, 10, 10, "minecraft:compass");
    }

    private static final class TestPlatform implements NavigationServer.Platform<UUID> {
        private final Map<UUID, ArrayDeque<Message>> responses = new HashMap<>();
        private final Set<UUID> editors = new HashSet<>();
        private int reads;

        UUID addEditor() {
            var id = UUID.randomUUID();
            responses.put(id, new ArrayDeque<>());
            editors.add(id);
            return id;
        }

        boolean hasFrames(UUID id) {
            return !responses.get(id).isEmpty();
        }

        Message next(UUID id) {
            return responses.get(id).removeFirst();
        }

        @Override
        public UUID player(UUID id) {
            return id;
        }

        @Override
        public UUID id(UUID player) {
            return player;
        }

        @Override
        public boolean canSend(UUID player) {
            return responses.containsKey(player);
        }

        @Override
        public boolean canEdit(UUID player) {
            return editors.contains(player);
        }

        @Override
        public Position position(UUID player) {
            return new Position(OVERWORLD, 8, 64, 8);
        }

        @Override
        public boolean valid(Destination destination) {
            return true;
        }

        @Override
        public List<TerrainCell> loadedSection(UUID player, WorldQuery query) {
            reads++;
            return java.util.Collections.nCopies(Wire.SECTION_SIZE, ServerTerrain.AIR);
        }

        @Override
        public void send(UUID player, byte[] frame) {
            responses.get(player).addLast(Wire.decode(frame));
        }
    }
}
