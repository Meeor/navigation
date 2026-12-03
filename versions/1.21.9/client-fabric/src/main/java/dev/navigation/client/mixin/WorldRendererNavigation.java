package dev.navigation.client.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import dev.navigation.client.NavigationClient;
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.client.util.math.MatrixStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(WorldRenderer.class)
public class WorldRendererNavigation {
    // Fabric 1.21.9 has HUD callbacks but no world-render event.
    @Inject(method = "method_62214", at = @At(value = "INVOKE_STRING",
            target = "Lnet/minecraft/util/profiler/Profiler;push(Ljava/lang/String;)V", args = "ldc=translucent"))
    private void navigation$beforeTranslucent(CallbackInfo ci, @Local MatrixStack matrices) {
        NavigationClient.renderWorld(matrices);
    }
}