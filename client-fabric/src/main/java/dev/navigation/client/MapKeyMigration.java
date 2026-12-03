package dev.navigation.client;

import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;

final class MapKeyMigration {
    private MapKeyMigration() {}

    static void migrate(String savedKey, Runnable applyDefault) {
        var config = FabricLoader.getInstance().getConfigDir();
        var marker = config.resolve("navigation-map-key-v1");
        if (Files.exists(marker)) return;

        if (savedKey.equals("key.keyboard.n")) applyDefault.run();

        try {
            Files.createDirectories(config);
            Files.writeString(marker, "grave\n");
        } catch (IOException e) {
            LoggerFactory.getLogger("Navigation Client").warn("Could not record the map key migration", e);
        }
    }
}
