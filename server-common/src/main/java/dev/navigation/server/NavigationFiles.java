package dev.navigation.server;

import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import dev.navigation.common.NavigationData;
import dev.navigation.common.NavigationData.Snapshot;
import dev.navigation.common.Wire;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.function.Consumer;

final class NavigationFiles {
    private static final int MAX_DOCUMENT_BYTES = 128 * 1024;
    private final Path directory;
    private final Consumer<String> warnings;

    record Loaded(Snapshot snapshot, RemotePolicy remote, Backgrounds backgrounds) {}

    NavigationFiles(Path directory, Consumer<String> warnings) {
        this.directory = directory;
        this.warnings = warnings;
    }

    Loaded load() throws IOException {
        Files.createDirectories(directory);
        var backgroundDirectory = directory.resolve("backgrounds");
        Files.createDirectories(backgroundDirectory);
        if (!Files.isDirectory(backgroundDirectory, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("backgrounds 폴더를 읽을 수 없습니다.");
        }

        var configPath = directory.resolve("config.json");
        if (Files.notExists(configPath, LinkOption.NOFOLLOW_LINKS)) {
            atomicWrite(configPath, RemotePolicy.defaults().toJson());
        }
        try {
            var dataPath = directory.resolve("data.json");
            Snapshot snapshot = Files.notExists(dataPath, LinkOption.NOFOLLOW_LINKS)
                    ? NavigationData.empty() : readSnapshot(readJson(dataPath));
            NavigationData.validate(snapshot);
            var policy = RemotePolicy.read(readJson(configPath));
            return new Loaded(snapshot, policy, Backgrounds.load(backgroundDirectory, warnings));
        } catch (RuntimeException error) {
            throw new IOException("길안내 데이터 또는 설정이 올바르지 않습니다.", error);
        }
    }

    void save(Snapshot snapshot) throws IOException {
        var document = Wire.GSON.toJsonTree(snapshot).getAsJsonObject();
        document.addProperty("schemaVersion", 1);
        atomicWrite(directory.resolve("data.json"), document);
    }

    private static Snapshot readSnapshot(JsonObject document) {
        if (RemotePolicy.integer(document, "schemaVersion") != 1) {
            throw new JsonParseException("지원하지 않는 data.json 버전입니다.");
        }
        requireNumber(document, "revision");
        document.get("revision").getAsBigDecimal().longValueExact();
        for (var element : document.getAsJsonArray("destinations")) {
            var destination = element.getAsJsonObject();
            if (!destination.has("arrivalSize")) {
                destination.addProperty("arrivalSize", 3);
            }
            if (destination.has("target")) {
                var coordinates = destination.getAsJsonObject("target");
                for (String axis : new String[]{"x", "y", "z"}) {
                    destination.add(axis, coordinates.get(axis));
                }
            }
            if (destination.has("ui")) {
                var position = destination.getAsJsonObject("ui");
                destination.add("uiX", position.get("x"));
                destination.add("uiY", position.get("y"));
            }
            if (destination.has("icon")) {
                var icon = destination.getAsJsonObject("icon");
                if (!"item".equals(icon.get("type").getAsString())) {
                    throw new JsonParseException("지원하지 않는 목적지 아이콘입니다.");
                }
                destination.add("item", icon.get("id"));
            }
            for (String name : new String[]{"x", "y", "z", "arrivalSize"}) {
                RemotePolicy.integer(destination, name);
            }
            requireNumber(destination, "uiX");
            requireNumber(destination, "uiY");
        }
        for (var element : document.getAsJsonArray("pages")) {
            var page = element.getAsJsonObject();
            for (String name : new String[]{"canvasWidth", "canvasHeight", "order"}) {
                RemotePolicy.integer(page, name);
            }
        }
        return Wire.GSON.fromJson(document, Snapshot.class);
    }

    static void requireNumber(JsonObject object, String name) {
        var value = object.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new JsonParseException(name + "에 숫자가 필요합니다.");
        }
    }

    private static JsonObject readJson(Path path) throws IOException {
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(MAX_DOCUMENT_BYTES + 1);
            if (bytes.length > MAX_DOCUMENT_BYTES) {
                throw new IOException(path.getFileName() + " 크기 한도를 초과했습니다.");
            }
            return Objects.requireNonNull(Wire.GSON.fromJson(new String(bytes, StandardCharsets.UTF_8), JsonObject.class));
        }
    }

    private static void atomicWrite(Path path, JsonObject document) throws IOException {
        var bytes = (Wire.GSON.newBuilder().setPrettyPrinting().create().toJson(document) + "\n")
                .getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_DOCUMENT_BYTES) {
            throw new IOException("저장 파일 크기 한도를 초과했습니다.");
        }
        var temp = Files.createTempFile(path.getParent(), path.getFileName().toString(), ".tmp");
        try {
            try (var output = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                var buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    output.write(buffer);
                }
                output.force(true);
            }
            Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
