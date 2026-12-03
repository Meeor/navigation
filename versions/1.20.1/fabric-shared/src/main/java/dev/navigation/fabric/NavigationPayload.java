package dev.navigation.fabric;

import dev.navigation.common.Wire;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.util.Identifier;

/** Translates the unchanged Navigation wire frame to the legacy Fabric plugin channel. */
public final class NavigationPayload {
    public static final Identifier ID = new Identifier(Wire.CHANNEL);

    private NavigationPayload() {}

    public static byte[] copy(PacketByteBuf buffer) {
        int size = buffer.readableBytes();
        if (size > Wire.MAX_FRAME) return new byte[0];
        byte[] frame = new byte[size];
        buffer.readBytes(frame);
        return frame;
    }

    public static PacketByteBuf encode(byte[] frame) {
        PacketByteBuf result = PacketByteBufs.create();
        result.writeBytes(frame);
        return result;
    }
}
