package dev.navigation.journeymap;

import dev.navigation.client.JourneyMapRouteReader;
import dev.navigation.path.Pathfinder.Vec;
import journeymap.api.v2.client.IClientAPI;
import journeymap.api.v2.client.IClientPlugin;
import journeymap.api.v2.client.display.Context;
import journeymap.api.v2.client.display.DisplayType;
import journeymap.api.v2.client.display.PolygonOverlay;
import journeymap.api.v2.client.model.MapPolygon;
import journeymap.api.v2.client.model.ShapeProperties;
import journeymap.api.v2.common.JourneyMapPlugin;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.BlockPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@JourneyMapPlugin(apiVersion = "2.0.0")
public final class NavigationJourneyMapPlugin implements IClientPlugin {
    private static final String MOD_ID = "navigation-journeymap";
    private static final int ROUTE_BLUE = 0x2997ef;
    private static final Logger LOGGER = LoggerFactory.getLogger("Navigation JourneyMap");

    private final Map<List<BlockPos>, PolygonOverlay> overlays = new LinkedHashMap<>();
    private ClientWorld world;
    private List<Vec> displayedPath = List.of();

    @Override
    public String getModId() { return MOD_ID; }

    @Override
    public void initialize(IClientAPI api) {
        final JourneyMapRouteReader reader;
        try {
            reader = JourneyMapRouteReader.connect();
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOGGER.error("Could not connect to the installed Navigation client", e);
            return;
        }
        ClientTickEvents.END_CLIENT_TICK.register(client -> update(api, reader, client.world));
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            clear(api);
            world = null;
        });
    }

    private void update(IClientAPI api, JourneyMapRouteReader reader, ClientWorld currentWorld) {
        if (world != currentWorld) {
            clear(api);
            world = currentWorld;
        }
        if (world == null || !api.playerAccepts(MOD_ID, DisplayType.Polygon)) {
            clear(api);
            return;
        }
        List<Vec> remaining = reader.remainingPath(world);
        if (remaining.equals(displayedPath)) return;

        var required = RoutePolygons.project(remaining);
        var iterator = overlays.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            if (required.contains(entry.getKey())) continue;
            api.remove(entry.getValue());
            iterator.remove();
        }
        try {
            for (List<BlockPos> vertices : required) {
                if (overlays.containsKey(vertices)) continue;
                var color = new ShapeProperties().setFillColor(ROUTE_BLUE).setFillOpacity(1).setStrokeOpacity(0);
                var overlay = new PolygonOverlay(MOD_ID, world.getRegistryKey(), color, new MapPolygon(vertices));
                overlay.setOverlayGroupName("Navigation").setActiveUIs(Context.UI.Minimap);
                api.show(overlay);
                overlays.put(vertices, overlay);
            }
        } catch (Exception e) {
            clear(api);
            LOGGER.warn("Could not draw the Navigation route on JourneyMap", e);
        }
        displayedPath = List.copyOf(remaining);
    }

    private void clear(IClientAPI api) {
        overlays.values().forEach(api::remove);
        overlays.clear();
        displayedPath = List.of();
    }
}
