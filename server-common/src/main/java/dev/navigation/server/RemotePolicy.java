package dev.navigation.server;

import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import dev.navigation.common.Wire;
import dev.navigation.common.Wire.WorldQuery;

import java.util.List;
import java.util.regex.Pattern;

record RemotePolicy(boolean enabled, int maxHorizontalChunks, int maxVerticalSections, List<Area> areas) {
    private static final Pattern DIMENSION = Pattern.compile("[a-z0-9_.-]+:[a-z0-9/._-]+");
    private static final int MAX_AREAS = 32;
    private static final int WORLD_LIMIT = 30_000_000;

    record Area(String dimension, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        Area {
            if (!DIMENSION.matcher(dimension).matches()
                    || minX > maxX || minY > maxY || minZ > maxZ
                    || minX < -WORLD_LIMIT || minZ < -WORLD_LIMIT || maxX >= WORLD_LIMIT || maxZ >= WORLD_LIMIT
                    || minY < -2048 || maxY > 2047) {
                throw new IllegalArgumentException("원격 지형 허용 구역이 올바르지 않습니다.");
            }
        }

        boolean contains(WorldQuery query) {
            long x = (long) query.chunkX() * 16;
            long y = (long) query.sectionY() * 16;
            long z = (long) query.chunkZ() * 16;
            return dimension.equals(query.dimension())
                    && x >= minX && y >= minY && z >= minZ && x + 15 <= maxX && y + 15 <= maxY && z + 15 <= maxZ;
        }
    }

    static RemotePolicy defaults() {
        return new RemotePolicy(false, 16, 8, List.of());
    }

    static RemotePolicy read(JsonObject config) {
        var remote = config.getAsJsonObject("remote");
        if (remote == null) {
            return defaults();
        }
        var enabledValue = remote.get("enabled");
        if (enabledValue != null && (!enabledValue.isJsonPrimitive() || !enabledValue.getAsJsonPrimitive().isBoolean())) {
            throw new JsonParseException("remote.enabled에 true 또는 false가 필요합니다.");
        }
        boolean enabled = enabledValue != null && enabledValue.getAsBoolean();
        int horizontal = remote.has("maxHorizontalChunks") ? integer(remote, "maxHorizontalChunks") : 16;
        int vertical = remote.has("maxVerticalSections") ? integer(remote, "maxVerticalSections") : 8;
        if (horizontal < 1 || horizontal > 32 || vertical < 1 || vertical > 32) {
            throw new IllegalArgumentException("원격 지형 거리는 1~32 범위여야 합니다.");
        }
        var array = remote.getAsJsonArray("areas");
        if (array == null) {
            return new RemotePolicy(enabled, horizontal, vertical, List.of());
        }
        if (array.size() > MAX_AREAS) {
            throw new IllegalArgumentException("원격 지형 허용 구역은 최대 " + MAX_AREAS + "개입니다.");
        }
        var areas = array.asList().stream().map(element -> {
            var area = element.getAsJsonObject();
            return new Area(area.get("dimension").getAsString(),
                    integer(area, "minX"), integer(area, "minY"), integer(area, "minZ"),
                    integer(area, "maxX"), integer(area, "maxY"), integer(area, "maxZ"));
        }).toList();
        return new RemotePolicy(enabled, horizontal, vertical, areas);
    }

    JsonObject toJson() {
        var config = new JsonObject();
        config.add("remote", Wire.GSON.toJsonTree(this));
        return config;
    }

    boolean available(String dimension) {
        return enabled && areas.stream().anyMatch(area -> area.dimension().equals(dimension));
    }

    boolean permits(String dimension, int x, int y, int z, WorldQuery query) {
        return enabled && dimension.equals(query.dimension())
                && Math.abs((long) Math.floorDiv(x, 16) - query.chunkX()) <= maxHorizontalChunks
                && Math.abs((long) Math.floorDiv(y, 16) - query.sectionY()) <= maxVerticalSections
                && Math.abs((long) Math.floorDiv(z, 16) - query.chunkZ()) <= maxHorizontalChunks
                && areas.stream().anyMatch(area -> area.contains(query));
    }

    static int integer(JsonObject object, String name) {
        NavigationFiles.requireNumber(object, name);
        return object.get(name).getAsBigDecimal().intValueExact();
    }
}
