package dev.navigation.fabric;

import dev.navigation.common.Wire;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

public record NavigationPayload(byte[] bytes) implements CustomPacketPayload {
    public static final Type<NavigationPayload> ID = new Type<>(Identifier.parse(Wire.CHANNEL));
    public static final StreamCodec<RegistryFriendlyByteBuf, NavigationPayload> CODEC = new StreamCodec<>() {
        @Override
        public NavigationPayload decode(RegistryFriendlyByteBuf buffer) {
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
        public void encode(RegistryFriendlyByteBuf buffer, NavigationPayload payload) {
            buffer.writeBytes(payload.bytes());
        }
    };
    private static boolean registered;

    public static synchronized void register() {
        if (registered) return;
        PayloadTypeRegistry.serverboundPlay().register(ID, CODEC);
        PayloadTypeRegistry.clientboundPlay().register(ID, CODEC);
        registered = true;
    }

    @Override
    public Type<NavigationPayload> type() {
        return ID;
    }
}

