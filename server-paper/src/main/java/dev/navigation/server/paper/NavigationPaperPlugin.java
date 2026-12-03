package dev.navigation.server.paper;

import dev.navigation.common.NavigationData.Destination;
import dev.navigation.common.Wire;
import dev.navigation.common.Wire.TerrainBox;
import dev.navigation.common.Wire.TerrainCell;
import dev.navigation.common.Wire.WorldQuery;
import dev.navigation.server.NavigationServer;
import dev.navigation.server.NavigationServer.Position;
import dev.navigation.server.ServerTerrain;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerUnregisterChannelEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.messaging.PluginMessageListener;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

public final class NavigationPaperPlugin extends JavaPlugin implements Listener, PluginMessageListener {
    private static final String EDIT = "navigation.edit";
    private static final String RELOAD = "navigation.reload";
    private static final Set<Material> HAZARDS = Set.of(Material.BUBBLE_COLUMN, Material.CACTUS, Material.CAMPFIRE,
            Material.COBWEB, Material.FIRE, Material.KELP, Material.KELP_PLANT, Material.MAGMA_BLOCK,
            Material.MOVING_PISTON, Material.POINTED_DRIPSTONE, Material.POWDER_SNOW, Material.SCAFFOLDING,
            Material.SEAGRASS, Material.SOUL_CAMPFIRE, Material.SOUL_FIRE, Material.SWEET_BERRY_BUSH,
            Material.TALL_SEAGRASS, Material.WITHER_ROSE, Material.NETHER_PORTAL, Material.END_PORTAL, Material.END_GATEWAY);
    private NavigationServer<Player> service;

    @Override
    public void onEnable() {
        service = new NavigationServer<>(getDataFolder().toPath(), new PaperPlatform(), getLogger()::warning);
        var messenger = getServer().getMessenger();
        messenger.registerIncomingPluginChannel(this, Wire.CHANNEL, this);
        messenger.registerOutgoingPluginChannel(this, Wire.CHANNEL);
        getServer().getPluginManager().registerEvents(this, this);
        getServer().getScheduler().runTaskTimer(this, service::tick, 1L, 1L);
    }

    @Override
    public void onDisable() {
        if (service != null) {
            service.close();
            service = null;
        }
    }

    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        if (service != null && Wire.CHANNEL.equals(channel)) {
            service.receive(player, message);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        if (service != null) {
            service.disconnect(event.getPlayer().getUniqueId());
        }
    }

    @EventHandler
    public void onUnregisterChannel(PlayerUnregisterChannelEvent event) {
        if (service != null && Wire.CHANNEL.equals(event.getChannel())) {
            service.disconnect(event.getPlayer().getUniqueId());
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission(RELOAD)) {
            sender.sendMessage("길안내 데이터를 다시 불러올 권한이 없습니다.");
            return true;
        }
        if (args.length != 1 || !args[0].equalsIgnoreCase("reload")) {
            sender.sendMessage("사용법 /" + label + " reload");
            return true;
        }
        if (service.reload(sender::sendMessage)) {
            sender.sendMessage("길안내 데이터를 다시 불러오는 중입니다.");
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String label, String[] args) {
        return sender.hasPermission(RELOAD) && args.length == 1 && "reload".startsWith(args[0].toLowerCase(Locale.ROOT))
                ? List.of("reload") : List.of();
    }

    private final class PaperPlatform implements NavigationServer.Platform<Player> {
        @Override
        public Player player(UUID id) {
            return Bukkit.getPlayer(id);
        }

        @Override
        public UUID id(Player player) {
            return player.getUniqueId();
        }

        @Override
        public boolean canSend(Player player) {
            return player.isOnline() && player.getListeningPluginChannels().contains(Wire.CHANNEL);
        }

        @Override
        public boolean canEdit(Player player) {
            return player.hasPermission(EDIT);
        }

        @Override
        public Position position(Player player) {
            var position = player.getLocation();
            return new Position(dimension(player.getWorld()), position.getBlockX(), position.getBlockY(), position.getBlockZ());
        }

        @Override
        public boolean valid(Destination destination) {
            for (var world : Bukkit.getWorlds()) {
                if (dimension(world).equals(destination.dimension())) {
                    return contains(world, destination.x(), destination.y(), destination.z());
                }
            }
            return false;
        }

        @Override
        public List<TerrainCell> loadedSection(Player player, WorldQuery query) {
            var world = player.getWorld();
            int minX = query.chunkX() * 16;
            int minY = query.sectionY() * 16;
            int minZ = query.chunkZ() * 16;
            if (!contains(world, minX, minY, minZ) || !contains(world, minX + 15, minY + 15, minZ + 15)
                    || !world.isChunkLoaded(query.chunkX(), query.chunkZ())) {
                return null;
            }
            // Bukkit collision queries can consult neighbors. Capture no boundary shape unless the neighboring chunk exists.
            boolean[][] loaded = new boolean[3][3];
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    loaded[dx + 1][dz + 1] = world.isChunkLoaded(query.chunkX() + dx, query.chunkZ() + dz);
                }
            }
            var result = new ArrayList<TerrainCell>(Wire.SECTION_SIZE);
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        int dx = x == 0 ? 0 : x == 15 ? 2 : 1;
                        int dz = z == 0 ? 0 : z == 15 ? 2 : 1;
                        boolean neighborsLoaded = loaded[dx][1] && loaded[1][dz] && loaded[dx][dz];
                        result.add(cell(world.getBlockAt(minX + x, minY + y, minZ + z), neighborsLoaded));
                    }
                }
            }
            return result;
        }

        @Override
        public void send(Player player, byte[] frame) {
            player.sendPluginMessage(NavigationPaperPlugin.this, Wire.CHANNEL, frame);
        }
    }

    private static TerrainCell cell(Block block, boolean neighborsLoaded) {
        var type = block.getType();
        if (type.isAir()) {
            return ServerTerrain.AIR;
        }
        if (HAZARDS.contains(type) || block.isLiquid()
                || block.getBlockData() instanceof Waterlogged waterlogged && waterlogged.isWaterlogged()) {
            return ServerTerrain.BLOCKED;
        }
        if (!neighborsLoaded) {
            return ServerTerrain.UNKNOWN;
        }
        var boxes = block.getCollisionShape().getBoundingBoxes().stream()
                .map(box -> new TerrainBox(box.getMinX(), box.getMinY(), box.getMinZ(),
                        box.getMaxX(), box.getMaxY(), box.getMaxZ())).toList();
        return ServerTerrain.cell(boxes);
    }

    private static boolean contains(World world, int x, int y, int z) {
        return y >= world.getMinHeight() && y < world.getMaxHeight()
                && world.getWorldBorder().isInside(new Location(world, x + 0.5, y, z + 0.5));
    }

    private static String dimension(World world) {
        return world.getKey().toString();
    }
}
