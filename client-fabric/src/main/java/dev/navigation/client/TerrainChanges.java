package dev.navigation.client;

import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;

import java.util.function.BiConsumer;

public interface TerrainChanges {
    void navigation$onBlockChanged(BiConsumer<BlockPos, BlockState> listener);
}
