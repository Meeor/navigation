package dev.navigation.client;

import dev.navigation.common.NavigationData;
import dev.navigation.common.Wire;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.texture.NativeImageBackedTexture;
import net.minecraft.util.Identifier;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Consumer;

final class ClientAssets {
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final int PART_BYTES = 16_384;
    private static final long MAX_TEXTURE_PIXELS = 20_000_000;
    private final LinkedHashMap<String, Texture> textures = new LinkedHashMap<>(16, .75f, true);
    private final ArrayDeque<String> queue = new ArrayDeque<>();
    private final HashSet<String> failed = new HashSet<>();
    private String requested;
    private int requestedAt;
    private long pixels;
    private Transfer transfer;

    private record Texture(Identifier id, long pixels) {}

    private static final class Transfer {
        private final Wire.AssetPart first;
        private final ByteArrayOutputStream bytes;
        private int next;

        private Transfer(Wire.AssetPart first) {
            this.first = first;
            bytes = new ByteArrayOutputStream(first.totalBytes());
        }
    }

    Identifier get(String name) {
        Texture texture = textures.get(name);
        return texture == null ? null : texture.id();
    }

    void setCatalog(MinecraftClient client, List<String> catalog, List<NavigationData.Page> pages) {
        clear(client);
        pages.stream().map(NavigationData.Page::background).filter(NavigationData::validBackground)
                .filter(catalog::contains).distinct().forEach(queue::add);
    }

    void request(String name) {
        if (NavigationData.validBackground(name) && !textures.containsKey(name)
                && !failed.contains(name) && !name.equals(requested) && !queue.contains(name) && queue.size() < 32) queue.add(name);
    }

    void tick(int tick, Consumer<String> ask) {
        if (requested != null && tick - requestedAt > 700) {
            failed.add(requested);
            requested = null;
            transfer = null;
        }
        if (requested == null && !queue.isEmpty()) {
            requested = queue.remove();
            requestedAt = tick;
            ask.accept(requested);
        }
    }

    void accept(MinecraftClient client, Wire.AssetPart part, int tick) {
        if (!NavigationData.validBackground(part.name()) || !part.name().equals(requested)) return;
        try {
            int total = part.totalBytes();
            if (total < 24 || total > MAX_BYTES || part.count() != (total + PART_BYTES - 1) / PART_BYTES
                    || part.index() < 0 || part.index() >= part.count() || part.sha256() == null
                    || !part.sha256().matches("[0-9a-f]{64}") || part.base64() == null || part.base64().length() > 22_000) {
                throw new IllegalArgumentException();
            }
            if (transfer == null && part.index() == 0) transfer = new Transfer(part);
            if (transfer == null || transfer.next != part.index() || transfer.first.totalBytes() != total
                    || !transfer.first.sha256().equals(part.sha256())) throw new IllegalArgumentException();
            byte[] piece = Base64.getDecoder().decode(part.base64());
            if (piece.length != Math.min(PART_BYTES, total - part.index() * PART_BYTES)) throw new IllegalArgumentException();
            transfer.bytes.writeBytes(piece);
            requestedAt = tick;
            if (++transfer.next == part.count()) {
                byte[] bytes = transfer.bytes.toByteArray();
                if (part.sha256().equals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))) {
                    register(client, part.name(), bytes);
                }
                if (!textures.containsKey(part.name())) failed.add(part.name());
                requested = null;
                transfer = null;
            }
        } catch (Exception ignored) {
            failed.add(part.name());
            requested = null;
            transfer = null;
        }
    }

    void local(MinecraftClient client, Path directory, String name) {
        if (!NavigationData.validBackground(name) || textures.containsKey(name) || failed.contains(name)) return;
        Path path = directory.resolve(name);
        try {
            if (Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS) && Files.size(path) <= MAX_BYTES) {
                try (var input = Files.newInputStream(path)) {
                    register(client, name, input.readNBytes(MAX_BYTES + 1));
                }
            }
        } catch (Exception ignored) {
            // The screen retains its default background when a PNG cannot be used.
        }
        if (!textures.containsKey(name)) failed.add(name);
    }

    private void register(MinecraftClient client, String name, byte[] bytes) throws Exception {
        byte[] signature = {(byte) 137, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13, 73, 72, 68, 82};
        if (bytes.length < 24 || bytes.length > MAX_BYTES || !Arrays.equals(bytes, 0, 16, signature, 0, 16)) return;
        ByteBuffer header = ByteBuffer.wrap(bytes, 16, 8);
        int width = header.getInt();
        int height = header.getInt();
        if (width < 1 || width > 4096 || height < 1 || height > 4096) return;
        long size = (long) width * height;
        remove(client, textures.remove(name));
        while (!textures.isEmpty() && pixels + size > MAX_TEXTURE_PIXELS) {
            var oldest = textures.values().iterator();
            Texture removed = oldest.next();
            oldest.remove();
            remove(client, removed);
        }
        Identifier id = Identifier.tryParse("navigation:background/" + HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(name.getBytes(java.nio.charset.StandardCharsets.UTF_8))));
        var image = NativeImage.read(new ByteArrayInputStream(bytes));
        try {
            client.getTextureManager().registerTexture(id, new NativeImageBackedTexture(image));
        } catch (RuntimeException ex) {
            image.close();
            throw ex;
        }
        textures.put(name, new Texture(id, size));
        pixels += size;
    }

    private void remove(MinecraftClient client, Texture texture) {
        if (texture != null) {
            client.getTextureManager().destroyTexture(texture.id());
            pixels -= texture.pixels();
        }
    }

    void clear(MinecraftClient client) {
        textures.values().forEach(texture -> remove(client, texture));
        textures.clear();
        failed.clear();
        queue.clear();
        transfer = null;
        requested = null;
    }
}
