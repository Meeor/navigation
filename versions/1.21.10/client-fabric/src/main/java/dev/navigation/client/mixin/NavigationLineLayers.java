package dev.navigation.client.mixin;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import net.minecraft.client.gl.RenderPipelines;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(RenderPipelines.class)
public interface NavigationLineLayers {
    @Accessor("RENDERTYPE_LINES_SNIPPET")
    static RenderPipeline.Snippet navigation$linePipeline() {
        throw new AssertionError();
    }
}