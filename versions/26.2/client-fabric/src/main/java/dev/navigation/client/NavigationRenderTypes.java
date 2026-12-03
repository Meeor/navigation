package dev.navigation.client;

import com.mojang.blaze3d.platform.CompareOp;
import com.mojang.blaze3d.pipeline.DepthStencilState;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.resources.Identifier;

final class NavigationRenderTypes {
    static final RenderType OCCLUDED_BREAK_LINES = RenderType.create("navigation_occluded_break_lines",
            RenderSetup.builder(RenderPipeline.builder(RenderPipelines.LINES_SNIPPET)
                    .withLocation(Identifier.fromNamespaceAndPath("navigation", "pipeline/occluded_break_lines"))
                    .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN, false))
                    .build()).createRenderSetup());

    private NavigationRenderTypes() {}
}
