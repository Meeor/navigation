package dev.navigation.client;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.ShapeRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.world.phys.shapes.VoxelShape;

final class NavigationShapeOutline {
    private NavigationShapeOutline() {}

    static void submit(SubmitNodeCollector submits, PoseStack matrices, VoxelShape shape,
                       RenderType layer, int color, float width) {
        submits.submitCustomGeometry(matrices, layer, (entry, vertices) -> {
            var pose = new PoseStack();
            pose.last().set(entry);
            ShapeRenderer.renderShape(pose, vertices, shape, 0, 0, 0, color, width);
        });
    }
}
