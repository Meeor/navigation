package dev.navigation.server;

import dev.navigation.common.NavigationData;
import dev.navigation.common.Wire.AssetPart;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.zip.CRC32;

record Backgrounds(Map<String, Backgrounds.Image> images) {
    private static final int MAX_IMAGE_BYTES = 8 * 1024 * 1024;
    private static final int MAX_TOTAL_BYTES = 32 * 1024 * 1024;
    private static final int MAX_IMAGES = 32;
    private static final int MAX_SIZE = 4096;
    private static final int PART_BYTES = 16 * 1024;
    private static final long PNG_SIGNATURE = 0x89504e470d0a1a0aL;
    private static final int IEND = 0x49454e44;

    record Image(String name, String sha256, byte[] bytes) {
        int parts() {
            return (bytes.length + PART_BYTES - 1) / PART_BYTES;
        }

        AssetPart part(int index) {
            int begin = index * PART_BYTES;
            var piece = Arrays.copyOfRange(bytes, begin, Math.min(begin + PART_BYTES, bytes.length));
            return new AssetPart(name, sha256, bytes.length, index, parts(), Base64.getEncoder().encodeToString(piece));
        }
    }

    static Backgrounds empty() {
        return new Backgrounds(Map.of());
    }

    static Backgrounds load(Path directory, Consumer<String> warnings) throws IOException {
        List<Path> candidates;
        try (var entries = Files.list(directory)) {
            candidates = entries.filter(path -> NavigationData.validBackground(path.getFileName().toString()))
                    .filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .limit(256).sorted().toList();
        }
        var images = new LinkedHashMap<String, Image>();
        var hash = sha256();
        int totalBytes = 0;
        for (var path : candidates) {
            if (images.size() >= MAX_IMAGES || totalBytes >= MAX_TOTAL_BYTES) {
                break;
            }
            try {
                byte[] bytes;
                try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                    int limit = Math.min(MAX_IMAGE_BYTES, MAX_TOTAL_BYTES - totalBytes);
                    bytes = input.readNBytes(limit + 1);
                    if (bytes.length > limit) {
                        throw new IOException("이미지 크기 또는 전체 용량 한도를 초과했습니다.");
                    }
                }
                validatePng(bytes);
                var name = path.getFileName().toString();
                images.put(name, new Image(name, HexFormat.of().formatHex(hash.digest(bytes)), bytes));
                totalBytes += bytes.length;
            } catch (IOException | RuntimeException error) {
                warnings.accept("배경 이미지를 건너뜁니다. " + path.getFileName() + " (" + error.getMessage() + ")");
            }
        }
        return new Backgrounds(Map.copyOf(images));
    }

    List<String> names() {
        return images.keySet().stream().sorted().toList();
    }

    private static void validatePng(byte[] bytes) throws IOException {
        var data = ByteBuffer.wrap(bytes);
        if (data.remaining() < 8 || data.getLong() != PNG_SIGNATURE) {
            throw new IOException("PNG 시그니처가 올바르지 않습니다.");
        }
        var crc = new CRC32();
        boolean ended = false;
        while (data.remaining() >= 12) {
            int length = data.getInt();
            if (length < 0 || length > data.remaining() - 8) {
                throw new IOException("PNG 청크를 읽을 수 없습니다.");
            }
            int start = data.position();
            int type = data.getInt();
            data.position(data.position() + length);
            crc.reset();
            crc.update(bytes, start, length + 4);
            if (Integer.toUnsignedLong(data.getInt()) != crc.getValue()) {
                throw new IOException("PNG 청크 체크섬이 올바르지 않습니다.");
            }
            if (type == IEND && length == 0 && !data.hasRemaining()) {
                ended = true;
            }
        }
        if (!ended) {
            throw new IOException("PNG가 올바르게 끝나지 않았습니다.");
        }

        var reader = ImageIO.getImageReadersByFormatName("PNG").next();
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            reader.setInput(input, true, true);
            var width = reader.getWidth(0);
            var height = reader.getHeight(0);
            if (width < 1 || width > MAX_SIZE || height < 1 || height > MAX_SIZE) {
                throw new IOException("이미지 해상도는 최대 4096×4096입니다.");
            }
            reader.read(0).flush();
        } finally {
            reader.dispose();
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }
}
