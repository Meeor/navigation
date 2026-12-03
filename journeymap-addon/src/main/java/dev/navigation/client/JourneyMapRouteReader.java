package dev.navigation.client;

import dev.navigation.path.Pathfinder.Vec;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.world.ClientWorld;

import java.util.List;

public final class JourneyMapRouteReader {
    private final NavigationController route;

    private JourneyMapRouteReader(NavigationController route) {
        this.route = route;
    }

    public static JourneyMapRouteReader connect() throws ReflectiveOperationException {
        var client = FabricLoader.getInstance().getEntrypointContainers("client", ClientModInitializer.class)
                .stream()
                .filter(entry -> entry.getProvider().getMetadata().getId().equals("navigation-client"))
                .map(entry -> entry.getEntrypoint())
                .filter(NavigationClient.class::isInstance)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Navigation client entrypoint is unavailable"));

        // Navigation 0.1.0 keeps its route controller private. Resolve it once from the live mod instance.
        var field = NavigationClient.class.getDeclaredField("route");
        if (!field.trySetAccessible()) throw new IllegalAccessException("Navigation route controller is inaccessible");
        return new JourneyMapRouteReader((NavigationController) field.get(client));
    }

    public List<Vec> remainingPath(ClientWorld world) {
        return route.activeWorld() == world && route.destination() != null ? route.remainingPath() : List.of();
    }
}
