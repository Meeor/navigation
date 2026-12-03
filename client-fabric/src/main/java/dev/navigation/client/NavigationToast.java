package dev.navigation.client;

import dev.navigation.client.mixin.ToastManagerSlots;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gl.RenderPipelines;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.ScreenRect;
import net.minecraft.text.OrderedText;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

final class NavigationToast {
    private static final Identifier BACKGROUND = Identifier.of("navigation", "textures/gui/navigation_toast_plate.png");
    private static final int MAX_VISIBLE = 4;
    private static final int GAP = 4;
    private static final int MARGIN = 8;
    private static final long SLIDE_MILLIS = 160;
    private final List<Entry> entries = new ArrayList<>();

    private record Entry(String title, String detail, boolean progress, long since, long until) {}
    private record Card(Entry entry, List<OrderedText> title, List<OrderedText> detail, int height) {}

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

    ScreenRect render(DrawContext context, MinecraftClient client) {
        long now = now();
        prune(now);
        if (entries.isEmpty()) return ScreenRect.empty();
        int screenWidth = context.getScaledWindowWidth();
        int screenHeight = context.getScaledWindowHeight();
        int width = Math.min(208, Math.min(screenWidth - 2 * MARGIN, Math.max(112, screenWidth * 46 / 100)));
        if (width < 64) return ScreenRect.empty();
        int padding = width / 5;
        int textWidth = width - padding - 14;
        if (textWidth < 1) return ScreenRect.empty();
        TextRenderer font = client.textRenderer;
        int minimumHeight = Math.max(44, width / 4);
        List<Card> cards = entries.stream().map(entry -> layout(font, entry, textWidth, minimumHeight)).toList();
        int bottomLimit = screenHeight - 24;
        int occupied = ((ToastManagerSlots) client.getToastManager()).navigation$occupiedSpaces().length();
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
        return left < right ? new ScreenRect(left, top, right - left, y - top - GAP) : ScreenRect.empty();
    }

    private static Card layout(TextRenderer font, Entry entry, int width, int minimumHeight) {
        List<OrderedText> title = font.wrapLines(Text.literal(entry.title()), width);
        List<OrderedText> detail = entry.detail().isBlank() ? List.of() : font.wrapLines(Text.literal(entry.detail()), width);
        return new Card(entry, title, detail, Math.max(minimumHeight, 20 + (title.size() + detail.size()) * (font.fontHeight + 1)));
    }

    private static void draw(DrawContext context, TextRenderer font, Card card, int x, int y, int width, int padding, long elapsed) {
        context.drawTexture(RenderPipelines.GUI_TEXTURED, BACKGROUND, x, y, 0, 44, width, card.height(), 2172, 616, 2172, 724);
        int textHeight = (card.title().size() + card.detail().size()) * (font.fontHeight + 1);
        int lineY = y + (card.height() - textHeight) / 2 - (card.entry().progress() ? 2 : 0);
        for (OrderedText line : card.title()) {
            context.drawTextWithShadow(font, line, x + padding, lineY, 0xffffd496);
            lineY += font.fontHeight + 1;
        }
        for (OrderedText line : card.detail()) {
            context.drawTextWithShadow(font, line, x + padding, lineY, 0xffe0e7ec);
            lineY += font.fontHeight + 1;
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
