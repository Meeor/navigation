package dev.navigation.client;

import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.ToastManager;
import net.minecraft.client.gui.screens.Screen;

final class NavigationGameClient {
    private NavigationGameClient() {}

    static Screen screen(Minecraft client) {
        return client.screen;
    }

    static void setScreen(Minecraft client, Screen screen) {
        client.setScreen(screen);
    }

    static ToastManager toastManager(Minecraft client) {
        return client.getToastManager();
    }

    static Camera camera(Minecraft client) {
        return client.gameRenderer.getMainCamera();
    }
}
