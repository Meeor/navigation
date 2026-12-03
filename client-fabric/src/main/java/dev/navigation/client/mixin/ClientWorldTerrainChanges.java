package dev.navigation.client.mixin;

import dev.navigation.client.TerrainChanges;
import net.minecraft.block.BlockState;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.BlockPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.BiConsumer;

@Mixin(ClientWorld.class)
abstract class ClientWorldTerrainChanges implements TerrainChanges {
    @Unique
    private BiConsumer<BlockPos, BlockState> navigation$terrainListener;

    @Override
    public void navigation$onBlockChanged(BiConsumer<BlockPos, BlockState> listener) {
        navigation$terrainListener = listener;
    }

    @Inject(method = "scheduleBlockRerenderIfNeeded", at = @At("HEAD"))
    private void navigation$terrainChanged(BlockPos pos, BlockState before, BlockState after, CallbackInfo ci) {
        if (navigation$terrainListener != null) navigation$terrainListener.accept(pos, after);
    }
}
