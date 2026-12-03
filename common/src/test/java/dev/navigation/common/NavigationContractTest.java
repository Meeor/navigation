package dev.navigation.common;

import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class NavigationContractTest {
    @Test
    void wirePreservesStateAndRejectsTruncatedPayloads() {
        var destination = new NavigationData.Destination("hall", "main", "복도", "", "minecraft:overworld",
                -4, 65, 10, 3, 300, 150, "minecraft:compass", true, false, true, false);
        var snapshot = new NavigationData.Snapshot(2, NavigationData.empty().pages(), List.of(destination));
        var state = new Wire.State(snapshot, true, List.of(), false);
        byte[] frame = Wire.encode("STATE", state);
        assertEquals(state, Wire.read(Wire.decode(frame), Wire.State.class));
        assertThrows(IllegalArgumentException.class, () -> Wire.decode(java.util.Arrays.copyOf(frame, frame.length - 1)));
    }

    @Test
    void rejectsEvenArrivalSizeAndUnknownPages() {
        var invalid = new NavigationData.Destination("hall", "main", "목적지", "", "minecraft:overworld",
                0, 65, 0, 4, 40, 50, "minecraft:compass");
        assertThrows(IllegalArgumentException.class,
                () -> NavigationData.validate(new NavigationData.Snapshot(0, NavigationData.empty().pages(), List.of(invalid))));
        assertThrows(IllegalArgumentException.class,
                () -> NavigationData.validate(new NavigationData.Snapshot(0, List.of(), List.of(invalid))));
    }

    @Test
    void terrainRoundTripPreservesCollisionShapesAndUnknown() {
        var slab = new Wire.TerrainCell(true, false, List.of(new Wire.TerrainBox(0, 0, 0, 1, .5, 1)));
        var cells = new java.util.ArrayList<>(Collections.nCopies(4096, new Wire.TerrainCell(false, false, List.of())));
        cells.set(137, slab);
        assertEquals(cells, Wire.unpackSection(Wire.packSection(cells)));
    }

    @Test
    void missingArrivalSizeUsesDefaultButFractionalCoordinateIsRejected() {
        var target = new NavigationData.Destination("hall", "main", "Hall", "", "minecraft:overworld",
                -3, 64, 2, 3, 100, 100, "minecraft:compass");
        var document = Wire.GSON.toJsonTree(target).getAsJsonObject();
        document.remove("arrivalSize");
        assertEquals(target, Wire.GSON.fromJson(document, NavigationData.Destination.class));
        document.addProperty("x", -3.9);
        assertThrows(JsonParseException.class, () -> Wire.GSON.fromJson(document, NavigationData.Destination.class));
    }

    @Test
    void destinationActionsRoundTripWithoutIncreasingLegacyPayloadSize() {
        var document = Wire.GSON.fromJson("""
                {"id":"hall","pageId":"main","name":"Hall","description":"","dimension":"minecraft:overworld",
                 "x":0,"y":64,"z":0,"arrivalSize":3,"uiX":30,"uiY":30,"item":"minecraft:compass"}
                """, JsonObject.class);
        var legacy = Wire.GSON.fromJson(document, NavigationData.Destination.class);
        assertFalse(legacy.allowBreak());
        assertFalse(legacy.allowPlace());
        assertFalse(legacy.allowWaterLanding());
        assertFalse(legacy.ignoreFallDamage());
        assertFalse(legacy.allowFlight());
        assertEquals(document, Wire.GSON.toJsonTree(legacy));

        document.addProperty("allowBreak", true);
        document.addProperty("allowPlace", true);
        document.addProperty("allowWaterLanding", true);
        document.addProperty("ignoreFallDamage", true);
        document.addProperty("allowFlight", true);
        var enabled = Wire.GSON.fromJson(document, NavigationData.Destination.class);
        assertTrue(enabled.allowFlight());
        assertNotEquals(legacy, enabled);
        assertEquals(document, Wire.GSON.toJsonTree(enabled));

        document.addProperty("allowBreak", false);
        var mixed = Wire.GSON.fromJson(document, NavigationData.Destination.class);
        assertNotEquals(enabled, mixed);
        document.remove("allowBreak");
        assertEquals(document, Wire.GSON.toJsonTree(mixed));
    }

    @Test
    void rejectsDestinationOptionsThatAreNotJsonBooleans() {
        var target = new NavigationData.Destination("hall", "main", "Hall", "", "minecraft:overworld",
                -3, 64, 2, 3, 100, 100, "minecraft:compass");
        var document = Wire.GSON.toJsonTree(target).getAsJsonObject();
        document.addProperty("allowBreak", "true");
        assertThrows(JsonParseException.class, () -> Wire.GSON.fromJson(document, NavigationData.Destination.class));
        document.remove("allowBreak");
        document.addProperty("allowFlight", "true");
        assertThrows(JsonParseException.class, () -> Wire.GSON.fromJson(document, NavigationData.Destination.class));
    }
}
