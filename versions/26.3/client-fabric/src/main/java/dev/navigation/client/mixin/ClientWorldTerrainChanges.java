package dev.navigation.client.mixin;

import dev.navigation.client.TerrainChanges;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.BiConsumer;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

@Mixin(ClientLevel.class)
abstract class ClientWorldTerrainChanges implements TerrainChanges {
    @Unique
    private BiConsumer<BlockPos, BlockState> navigation$terrainListener;

    @Override
    public void navigation$onBlockChanged(BiConsumer<BlockPos, BlockState> listener) {
        navigation$terrainListener = listener;
    }

    @Inject(method = "setBlocksDirty", at = @At("HEAD"))
    private void navigation$terrainChanged(BlockPos pos, BlockState before, BlockState after, CallbackInfo ci) {
        if (navigation$terrainListener != null) navigation$terrainListener.accept(pos, after);
    }
}
