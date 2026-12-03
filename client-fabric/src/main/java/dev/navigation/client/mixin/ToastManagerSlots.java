package dev.navigation.client.mixin;

import net.minecraft.client.toast.ToastManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.BitSet;

@Mixin(ToastManager.class)
public interface ToastManagerSlots {
    @Accessor("occupiedSpaces")
    BitSet navigation$occupiedSpaces();
}
