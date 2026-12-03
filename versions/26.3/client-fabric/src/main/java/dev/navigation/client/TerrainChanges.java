package dev.navigation.client;

import java.util.function.BiConsumer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

public interface TerrainChanges {
    void navigation$onBlockChanged(BiConsumer<BlockPos, BlockState> listener);
}
