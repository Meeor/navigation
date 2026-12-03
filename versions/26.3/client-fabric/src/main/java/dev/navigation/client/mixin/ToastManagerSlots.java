package dev.navigation.client.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.BitSet;
import net.minecraft.client.gui.components.toasts.ToastManager;

@Mixin(ToastManager.class)
public interface ToastManagerSlots {
    @Accessor("occupiedSlots")
    BitSet navigation$occupiedSpaces();
}
