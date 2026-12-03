package dev.navigation.common;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonDeserializer;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonSerializer;
import com.google.gson.Strictness;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

public final class Wire {
    public static final String CHANNEL = "navigation:main";
    public static final int MAX_FRAME = 30_000;
    public static final int SECTION_SIZE = 4096;
    private static final int VERSION = 1;
    private static final List<String> DESTINATION_OPTIONS = List.of(
            "allowBreak", "allowPlace", "allowWaterLanding", "ignoreFallDamage", "allowFlight");
    private static final Gson STRICT = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    public static final Gson GSON = new GsonBuilder().setStrictness(Strictness.STRICT)
            .registerTypeAdapter(NavigationData.Destination.class, (JsonDeserializer<NavigationData.Destination>) (json, type, context) -> {
                JsonObject destination = json.getAsJsonObject().deepCopy();
                if (!destination.has("arrivalSize")) destination.addProperty("arrivalSize", 3);
                for (String key : List.of("x", "y", "z", "arrivalSize")) {
                    var element = destination.get(key);
                    if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
                        throw new JsonParseException("정수로 입력해야 합니다. " + key);
                    }
                    try {
                        element.getAsBigDecimal().intValueExact();
                    } catch (ArithmeticException ex) {
                        throw new JsonParseException("정수로 입력해야 합니다. " + key, ex);
                    }
                }
                for (String key : DESTINATION_OPTIONS) {
                    var element = destination.get(key);
                    if (element != null && (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isBoolean())) {
                        throw new JsonParseException("true 또는 false로 입력해야 합니다. " + key);
                    }
                }
                return STRICT.fromJson(destination, NavigationData.Destination.class);
            })
            .registerTypeAdapter(NavigationData.Destination.class, (JsonSerializer<NavigationData.Destination>) (value, type, context) -> {
                JsonObject destination = STRICT.toJsonTree(value).getAsJsonObject();
                for (String key : DESTINATION_OPTIONS) {
                    if (!destination.get(key).getAsBoolean()) {
                        destination.remove(key);
                    }
                }
                return destination;
            }).create();

    private Wire() {}

    public record Message(String type, JsonObject body) {}
    public record State(NavigationData.Snapshot snapshot, boolean editing, List<String> backgrounds, boolean remote) {}
    public record Commit(long requestId, long revision, NavigationData.Snapshot snapshot) {}
    public record Reply(long requestId, boolean success, String message, State state) {}
    public record AssetRequest(String name) {}
    public record AssetPart(String name, String sha256, int totalBytes, int index, int count, String base64) {}
    public record WorldQuery(int requestId, String destinationId, String dimension, int chunkX, int sectionY, int chunkZ) {}
    public record WorldSection(int requestId, String dimension, int chunkX, int sectionY, int chunkZ, String packedBase64) {}
    public record WorldDenied(int requestId) {}
    public record TerrainBox(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {}
    public record TerrainCell(boolean known, boolean hazardous, List<TerrainBox> boxes) {}

    private record Envelope(int version, String type, JsonObject body) {}

    public static byte[] encode(String type, Object body) {
        byte[] result = GSON.toJson(new Envelope(VERSION, type, body == null ? new JsonObject() :
                GSON.toJsonTree(body).getAsJsonObject())).getBytes(StandardCharsets.UTF_8);
        if (result.length > MAX_FRAME) throw new IllegalArgumentException("메시지가 너무 큽니다.");
        return result;
    }

    public static Message decode(byte[] bytes) {
        if (bytes.length == 0 || bytes.length > MAX_FRAME) throw new IllegalArgumentException("잘못된 메시지 크기입니다.");
        try {
            String json = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            Envelope frame = GSON.fromJson(json, Envelope.class);
            if (frame == null || frame.version() != VERSION || frame.type() == null || frame.body() == null) {
                throw new IllegalArgumentException("지원하지 않는 길안내 메시지입니다.");
            }
            return new Message(frame.type(), frame.body());
        } catch (IOException | com.google.gson.JsonParseException ex) {
            throw new IllegalArgumentException("길안내 메시지를 읽을 수 없습니다.", ex);
        }
    }

    public static <T> T read(Message message, Class<T> type) {
        return GSON.fromJson(message.body(), type);
    }

    public static String packSection(List<TerrainCell> cells) {
        if (cells.size() != SECTION_SIZE) throw new IllegalArgumentException("섹션 셀 개수가 올바르지 않습니다.");
        var result = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(new GZIPOutputStream(result))) {
            for (TerrainCell cell : cells) {
                int count = cell.boxes().size();
                if (count > 32) throw new IllegalArgumentException("충돌 형상이 너무 복잡합니다.");
                output.writeByte((cell.known() ? 1 : 0) | (cell.hazardous() ? 2 : 0) | (count << 2));
                for (TerrainBox box : cell.boxes()) {
                    output.writeDouble(box.minX());
                    output.writeDouble(box.minY());
                    output.writeDouble(box.minZ());
                    output.writeDouble(box.maxX());
                    output.writeDouble(box.maxY());
                    output.writeDouble(box.maxZ());
                }
            }
        } catch (IOException ex) {
            throw new IllegalArgumentException("섹션을 압축할 수 없습니다.", ex);
        }
        return Base64.getEncoder().encodeToString(result.toByteArray());
    }

    public static List<TerrainCell> unpackSection(String packed) {
        if (packed == null || packed.length() > MAX_FRAME) throw new IllegalArgumentException("잘못된 섹션 크기입니다.");
        var result = new ArrayList<TerrainCell>(SECTION_SIZE);
        try (var input = new DataInputStream(new GZIPInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(packed))))) {
            for (int index = 0; index < SECTION_SIZE; index++) {
                int header = input.readUnsignedByte();
                int count = header >>> 2;
                if (count > 32) throw new IllegalArgumentException("충돌 형상이 너무 복잡합니다.");
                List<TerrainBox> boxes = count == 0 ? List.of() : new ArrayList<>(count);
                for (int box = 0; box < count; box++) {
                    var shape = new TerrainBox(input.readDouble(), input.readDouble(), input.readDouble(),
                            input.readDouble(), input.readDouble(), input.readDouble());
                    if (!(shape.minX() >= 0 && shape.minY() >= 0 && shape.minZ() >= 0 && shape.maxX() <= 1
                            && shape.maxY() <= 1.5 && shape.maxZ() <= 1 && shape.maxX() > shape.minX()
                            && shape.maxY() > shape.minY() && shape.maxZ() > shape.minZ())) {
                        throw new IllegalArgumentException("잘못된 충돌 형상입니다.");
                    }
                    boxes.add(shape);
                }
                result.add(new TerrainCell((header & 1) != 0, (header & 2) != 0, List.copyOf(boxes)));
            }
            if (input.read() != -1) throw new IllegalArgumentException("섹션의 끝에 추가 데이터가 있습니다.");
        } catch (IOException ex) {
            throw new IllegalArgumentException("섹션을 읽을 수 없습니다.", ex);
        }
        return List.copyOf(result);
    }
}
