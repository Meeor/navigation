package dev.navigation.fabric;

import dev.navigation.common.Wire;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.minecraft.network.RegistryByteBuf;
import net.minecraft.network.codec.PacketCodec;
import net.minecraft.network.packet.CustomPayload;
import net.minecraft.util.Identifier;

public record NavigationPayload(byte[] bytes) implements CustomPayload {
    public static final Id<NavigationPayload> ID = new Id<>(Identifier.tryParse(Wire.CHANNEL));
    public static final PacketCodec<RegistryByteBuf, NavigationPayload> CODEC = new PacketCodec<>() {
        @Override
        public NavigationPayload decode(RegistryByteBuf buffer) {
            int size = buffer.readableBytes();
            if (size > Wire.MAX_FRAME) {
                buffer.skipBytes(size);
                return new NavigationPayload(new byte[0]);
            }
            byte[] bytes = new byte[size];
            buffer.readBytes(bytes);
            return new NavigationPayload(bytes);
        }

        @Override
        public void encode(RegistryByteBuf buffer, NavigationPayload payload) {
            buffer.writeBytes(payload.bytes());
        }
    };
    private static boolean registered;

    public static synchronized void register() {
        if (registered) return;
        PayloadTypeRegistry.playC2S().register(ID, CODEC);
        PayloadTypeRegistry.playS2C().register(ID, CODEC);
        registered = true;
    }

    @Override
    public Id<NavigationPayload> getId() {
        return ID;
    }
}
