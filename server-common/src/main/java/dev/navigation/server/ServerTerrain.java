package dev.navigation.server;

import dev.navigation.common.Wire.TerrainBox;
import dev.navigation.common.Wire.TerrainCell;

import java.util.List;

public final class ServerTerrain {
    public static final TerrainCell AIR = new TerrainCell(true, false, List.of());
    public static final TerrainCell BLOCKED = new TerrainCell(true, true, List.of());
    public static final TerrainCell UNKNOWN = new TerrainCell(false, false, List.of());

    private ServerTerrain() {}

    public static TerrainCell cell(List<TerrainBox> boxes) {
        if (boxes.isEmpty()) {
            return AIR;
        }
        if (boxes.size() > 32 || boxes.stream().anyMatch(box -> !(box.minX() >= 0 && box.minY() >= 0 && box.minZ() >= 0
                && box.maxX() <= 1 && box.maxY() <= 1.5 && box.maxZ() <= 1
                && box.minX() < box.maxX() && box.minY() < box.maxY() && box.minZ() < box.maxZ()))) {
            return BLOCKED;
        }
        return new TerrainCell(true, false, List.copyOf(boxes));
    }
}
