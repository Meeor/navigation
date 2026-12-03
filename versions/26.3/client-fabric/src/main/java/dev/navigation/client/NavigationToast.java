package dev.navigation.client;

import dev.navigation.client.mixin.ToastManagerSlots;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.util.FormattedCharSequence;

final class NavigationToast {
    private static final Identifier BACKGROUND = Identifier.fromNamespaceAndPath("navigation", "textures/gui/navigation_toast_plate.png");
    private static final int MAX_VISIBLE = 4;
    private static final int GAP = 4;
    private static final int MARGIN = 8;
    private static final long SLIDE_MILLIS = 160;
    private final List<Entry> entries = new ArrayList<>();

    private record Entry(String title, String detail, boolean progress, long since, long until) {}
    private record Card(Entry entry, List<FormattedCharSequence> title, List<FormattedCharSequence> detail, int height) {}

    void show(String title, String detail, boolean progress, double lifetimeMultiplier) {
        long now = now();
        prune(now);
        if (progress) {
            for (int i = 0; i < entries.size(); i++) {
                Entry previous = entries.get(i);
                if (previous.progress()) {
                    entries.set(i, new Entry(title, detail, true, previous.since(), Long.MAX_VALUE));
                    return;
                }
            }
        }
        if (entries.size() == MAX_VISIBLE) entries.removeFirst();
        long lifetime = Math.max(1000, Math.round(3000 * lifetimeMultiplier));
        entries.add(new Entry(title, detail, progress, now, progress ? Long.MAX_VALUE : now + lifetime));
    }

    void finishProgress() {
        entries.removeIf(Entry::progress);
    }

    void clear() {
        entries.clear();
    }

    ScreenRectangle render(GuiGraphicsExtractor context, Minecraft client) {
        long now = now();
        prune(now);
        if (entries.isEmpty()) return ScreenRectangle.empty();
        int screenWidth = context.guiWidth();
        int screenHeight = context.guiHeight();
        int width = Math.min(208, Math.min(screenWidth - 2 * MARGIN, Math.max(112, screenWidth * 46 / 100)));
        if (width < 64) return ScreenRectangle.empty();
        int padding = width / 5;
        int textWidth = width - padding - 14;
        if (textWidth < 1) return ScreenRectangle.empty();
        Font font = client.font;
        int minimumHeight = Math.max(44, width / 4);
        List<Card> cards = entries.stream().map(entry -> layout(font, entry, textWidth, minimumHeight)).toList();
        int bottomLimit = screenHeight - 24;
        int occupied = ((ToastManagerSlots) NavigationGameClient.toastManager(client)).navigation$occupiedSpaces().length();
        int right = screenWidth - MARGIN;
        int y = MARGIN + occupied * 32;
        int fullHeight = cards.stream().mapToInt(card -> card.height() + GAP).sum();
        if (occupied > 0 && y + cards.getLast().height() > bottomLimit && screenWidth >= width + 172) {
            right = screenWidth - 164;
            y = MARGIN;
        }
        int first = 0;
        while (first < cards.size() && y + fullHeight > bottomLimit) {
            fullHeight -= cards.get(first++).height() + GAP;
        }
        int top = y;
        int left = right;
        for (int i = first; i < cards.size(); i++) {
            Card card = cards.get(i);
            long elapsed = Math.max(0, now - card.entry().since());
            float slide = 1 - Math.clamp((float) elapsed / SLIDE_MILLIS, 0, 1);
            int offset = Math.round(width * slide * slide);
            int x = right - width + offset;
            left = Math.min(left, x);
            context.enableScissor(0, y, right, y + card.height());
            draw(context, font, card, x, y, width, padding, elapsed);
            context.disableScissor();
            y += card.height() + GAP;
        }
        return left < right ? new ScreenRectangle(left, top, right - left, y - top - GAP) : ScreenRectangle.empty();
    }

    private static Card layout(Font font, Entry entry, int width, int minimumHeight) {
        List<FormattedCharSequence> title = font.split(Component.literal(entry.title()), width);
        List<FormattedCharSequence> detail = entry.detail().isBlank() ? List.of() : font.split(Component.literal(entry.detail()), width);
        return new Card(entry, title, detail, Math.max(minimumHeight, 20 + (title.size() + detail.size()) * (font.lineHeight + 1)));
    }

    private static void draw(GuiGraphicsExtractor context, Font font, Card card, int x, int y, int width, int padding, long elapsed) {
        context.blit(RenderPipelines.GUI_TEXTURED, BACKGROUND, x, y, 0, 44, width, card.height(), 2172, 616, 2172, 724);
        int textHeight = (card.title().size() + card.detail().size()) * (font.lineHeight + 1);
        int lineY = y + (card.height() - textHeight) / 2 - (card.entry().progress() ? 2 : 0);
        for (FormattedCharSequence line : card.title()) {
            context.text(font, line, x + padding, lineY, 0xffffd496);
            lineY += font.lineHeight + 1;
        }
        for (FormattedCharSequence line : card.detail()) {
            context.text(font, line, x + padding, lineY, 0xffe0e7ec);
            lineY += font.lineHeight + 1;
        }
        if (card.entry().progress()) {
            int track = width - padding - 18;
            int dash = Math.min(19, track);
            int cursor = (int) ((elapsed / 10) % (track + dash)) - dash;
            int left = x + padding + Math.max(0, cursor);
            int right = x + padding + Math.min(track, cursor + dash);
            if (left < right) context.fill(left, y + card.height() - 6, right, y + card.height() - 4, 0xff6ce6cf);
        }
    }

    private void prune(long now) {
        entries.removeIf(entry -> now >= entry.until());
    }

    private static long now() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
    }
}
