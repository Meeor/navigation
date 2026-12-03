package dev.navigation.client;

import dev.navigation.common.NavigationData;
import dev.navigation.common.NavigationData.Destination;
import dev.navigation.common.NavigationData.Page;
import dev.navigation.common.NavigationData.Snapshot;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.ConfirmScreen;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.tooltip.Tooltip;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.CheckboxWidget;
import net.minecraft.client.gui.widget.ClickableWidget;
import net.minecraft.client.gui.widget.EditBoxWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.text.OrderedText;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static dev.navigation.common.NavigationData.MAX_ARRIVAL_SIZE;

public final class NavigationScreen extends Screen {
    private static final int PAPER = 0xffeee8d6;
    private static final int MUTED = 0xffaca595;
    private static final int GOLD = 0xffe5bf72;
    private static final int ERROR = 0xffffad91;
    private static final int PIN_RADIUS = 12;
    private static final int DRAG_THRESHOLD = 3;
    private static final int DEFAULT_WIDTH = 1920;
    private static final int DEFAULT_HEIGHT = 1080;
    private static final int ITEM_SUGGESTION_ROW = 16;
    private static final int MAX_VISIBLE_ITEM_SUGGESTIONS = 5;
    private static final Identifier STONE = Identifier.ofVanilla("textures/gui/advancements/backgrounds/stone.png");
    private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9_-]{0,47}");

    private final boolean editing;
    private final StartGuidance start;
    private final Runnable stop;
    private final BiConsumer<Long, Snapshot> save;
    private final Function<String, Identifier> image;
    private List<String> backgrounds;
    private final Map<String, Page> pages = new LinkedHashMap<>();
    private final Map<String, Destination> destinations = new LinkedHashMap<>();
    private final Map<String, ItemStack> icons = new HashMap<>();
    private final Map<Field, String> values = new EnumMap<>(Field.class);
    private final EnumSet<RouteOption> routeOptions = EnumSet.noneOf(RouteOption.class);
    private final Map<Field, ClickableWidget> inputs = new EnumMap<>(Field.class);
    private final List<PanelWidget> panelWidgets = new ArrayList<>();
    private final List<PanelLabel> panelLabels = new ArrayList<>();
    private List<ItemSuggestion> itemCatalog;
    private List<ItemSuggestion> itemSuggestions = List.of();
    private int selectedSuggestion;
    private int firstSuggestion;

    private Snapshot base;
    private Snapshot conflictingSnapshot;
    private String pageId;
    private String selectedId;
    private String activeId;
    private String tripSelectionId;
    private boolean allowRiskyFall;
    private boolean allowFlight;
    private boolean flightOptionVisible;
    private String selectedBackground = "";
    private String status = "";
    private boolean error;
    private boolean preview;
    private boolean pageSettings;
    private boolean saving;
    private boolean rebuildRequested;
    private Field invalidField;
    private Rectangle canvas;
    private Rectangle panel;
    private int left;
    private int top;
    private int right;
    private int bottom;
    private int scroll;
    private int panelHeight;
    private double viewX;
    private double viewY;
    private double zoom = 1.0;
    private double estimatedRouteDistance = Double.NaN;
    private Gesture gesture;

    @FunctionalInterface
    public interface StartGuidance {
        void start(Destination destination, boolean allowRiskyFall, boolean allowFlight);
    }

    public NavigationScreen(Snapshot snapshot, boolean editing, StartGuidance start,
                            Runnable stop, BiConsumer<Long, Snapshot> save,
                            Function<String, Identifier> image, List<String> backgrounds) {
        super(Text.literal(editing ? "길안내 지도 편집" : "길안내 지도"));
        this.editing = editing;
        this.start = start;
        this.stop = stop;
        this.save = save;
        this.image = image;
        this.backgrounds = backgrounds.stream().distinct().sorted().toList();
        resetDraft(snapshot);
    }

    public void setActiveDestination(String id) {
        if (!Objects.equals(activeId, id)) {
            activeId = id;
            estimatedRouteDistance = Double.NaN;
            if (!isEditor()) {
                rebuildRequested = true;
            }
        }
    }

    public void setEstimatedRouteDistance(double distance) {
        estimatedRouteDistance = distance;
    }

    boolean editing() {
        return editing;
    }

    public void onServerSnapshot(Snapshot current, List<String> availableBackgrounds) {
        List<String> catalog = availableBackgrounds.stream().distinct().sorted().toList();
        if (!catalog.equals(backgrounds)) {
            backgrounds = catalog;
            rebuildRequested = true;
        }
        if (saving || current.revision() == base.revision()) {
            return;
        }
        if (!editing || (conflictingSnapshot == null && !hasDraftChanges())) {
            resetDraft(current);
        } else {
            conflictingSnapshot = current;
            showStatus("서버 지도가 변경되었습니다. 서버 내용을 불러오면 편집 초안이 지워집니다.", true);
        }
        rebuildRequested = true;
    }

    public void onSaveResult(boolean success, String message, Snapshot current) {
        if (!editing || !saving) {
            return;
        }
        saving = false;
        if (current != null) {
            if (success) {
                resetDraft(current);
            } else if (current.revision() != base.revision()) {
                conflictingSnapshot = current;
            }
        }
        String fallback = success ? "지도를 저장했습니다." : "지도를 저장하지 못했습니다.";
        showStatus(message == null || message.isBlank() ? fallback : message, !success);
        if (success && current == null) {
            if (client.player != null) {
                client.player.sendMessage(Text.literal(status), true);
            }
            close();
        }
        rebuildRequested = true;
    }

    private void resetDraft(Snapshot snapshot) {
        base = snapshot;
        conflictingSnapshot = null;
        gesture = null;
        pages.clear();
        snapshot.pages().forEach(page -> pages.put(page.id(), page));
        destinations.clear();
        snapshot.destinations().forEach(destination -> destinations.put(destination.id(), destination));
        if (pageId == null || !pages.containsKey(pageId)) {
            pageId = sortedPages().stream().map(Page::id).findFirst().orElse(null);
            fitMap();
        } else {
            limitView();
        }
        if (!belongsToPage(selectedDestination())) {
            selectedId = null;
        }
        resetTripOptions();
        loadForm();
    }

    private boolean hasDraftChanges() {
        if (base.pages().size() != pages.size()
                || base.pages().stream().anyMatch(page -> !page.equals(pages.get(page.id())))
                || base.destinations().size() != destinations.size()
                || base.destinations().stream().anyMatch(destination -> !destination.equals(destinations.get(destination.id())))) {
            return true;
        }
        Page page = currentPage();
        return (pageSettings && page != null && !selectedBackground.equals(page.background()))
                || !values.equals(formValues()) || !routeOptions.equals(selectedRouteOptions());
    }

    @Override
    protected void init() {
        rebuildLayout();
    }

    @Override
    public void resize(MinecraftClient client, int width, int height) {
        gesture = null;
        super.resize(client, width, height);
    }

    @Override
    public boolean shouldPause() {
        return false;
    }

    private boolean isEditor() {
        return editing && !preview;
    }

    private boolean canOfferFlight() {
        return !editing && selectedId != null && NavigationController.canUseFlight(client);
    }

    private void rebuildLayout() {
        rebuildRequested = false;
        flightOptionVisible = canOfferFlight();
        if (!flightOptionVisible) allowFlight = false;
        setFocused(null);
        setDragging(false);
        clearChildren();
        inputs.clear();
        panelWidgets.clear();
        panelLabels.clear();
        left = Math.max(Math.min(8, width / 12), (width - 820) / 2);
        top = Math.max(8, (height - 540) / 2);
        right = width - left;
        bottom = height - top;
        int header = top + 6;
        int frameWidth = right - left;
        int divide = right - Math.min(frameWidth * 3 / 5, Math.clamp(frameWidth * 2 / 5, 126, 236));
        int canvasBottom = isEditor() && conflictingSnapshot != null ? bottom - 56 : bottom - 30;
        canvas = new Rectangle(left + 6, top + 58, divide - 5, canvasBottom);
        panel = new Rectangle(divide, canvas.top(), right - 6, bottom - 56);

        button("닫기", right - 46, header, 40, this::close);
        if (editing) {
            button(preview ? "편집으로" : "미리보기", right - 112, header, 62, this::togglePreview)
                    .active = !saving;
        }
        buildTabs();
        button("지도 맞춤", canvas.left(), bottom - 26, 65, this::fitMap).active = currentPage() != null;
        if (isEditor()) {
            buildEditor();
        } else {
            buildDetails();
        }
        positionPanelWidgets();
    }

    private void buildTabs() {
        List<Page> ordered = sortedPages();
        if (ordered.isEmpty()) {
            return;
        }
        int y = top + 32;
        int startX = left + 6;
        int endX = right - 6;
        int current = ordered.indexOf(currentPage());
        int tabCount = Math.min(ordered.size(), Math.max(1, (endX - startX - 46) / 74));
        if (ordered.size() > tabCount) {
            button("‹", startX, y, 19, () -> selectPage(ordered.get(current - 1).id())).active = current > 0 && !saving;
            button("›", endX - 19, y, 19, () -> selectPage(ordered.get(current + 1).id()))
                    .active = current + 1 < ordered.size() && !saving;
            startX += 22;
            endX -= 22;
        }
        int first = Math.clamp(current - tabCount / 2, 0, ordered.size() - tabCount);
        int tabWidth = (endX - startX) / tabCount;
        for (int index = 0; index < tabCount; index++) {
            Page page = ordered.get(first + index);
            String label = page.id().equals(pageId) ? "● " + page.title() : page.title();
            ButtonWidget tab = button(fitText(label, tabWidth - 9), startX + index * tabWidth, y, tabWidth - 2,
                    () -> selectPage(page.id()));
            tab.active = !saving && !page.id().equals(pageId);
            tab.setTooltip(Tooltip.of(Text.literal(page.title())));
        }
    }

    private void buildEditor() {
        int half = (panel.width() - 5) / 2;
        int y = bottom - 53;
        button("저장", panel.left(), y, half, this::submit).active = !saving && conflictingSnapshot == null;
        button("취소", panel.left() + half + 3, y, half, this::close).active = !saving;
        if (conflictingSnapshot != null) {
            button("서버 내용 불러오기", canvas.left(), bottom - 51, canvas.width(), this::confirmReload);
        }

        boolean hasPage = currentPage() != null;
        panelButton(pageSettings ? "목적지 편집" : "페이지 설정", 0, this::togglePageSettings).active = !saving && hasPage;
        if (pageSettings || !hasPage) {
            panelButton("페이지 추가", 24, this::addPage).active = !saving;
            if (!hasPage) {
                panelHeight = 44;
                return;
            }
            panelLabel(49, () -> "페이지 ID  " + pageId);
            input(Field.TITLE, 65);
            panelLabel(100, () -> "배경 이미지");
            panelButton("‹", 113, panel.left(), 19, () -> cycleBackground(-1)).active = !saving;
            panelButton("›", 113, panel.right() - 25, 19, () -> cycleBackground(1)).active = !saving;
            panelLabel(119, panel.left() + 23, panel.width() - 54,
                    () -> selectedBackground.isEmpty() ? "기본 배경" : selectedBackground, PAPER);
            input(Field.WIDTH, 156);
            input(Field.HEIGHT, 190);
            input(Field.ORDER, 224);
            ButtonWidget delete = panelButton("페이지 삭제", 262, this::deletePage);
            delete.active = !saving && pages.size() > 1;
            if (pages.size() == 1) {
                delete.setTooltip(Tooltip.of(Text.literal("페이지는 최소 1개가 필요합니다.")));
            }
            panelHeight = 285;
            return;
        }

        panelButton("목적지 추가", 24, this::addDestination).active = !saving;
        Destination destination = selectedDestination();
        if (destination == null) {
            panelLabel(53, () -> "지도에서 아이콘을 선택하세요.");
            buildSelectionButtons(70);
            panelHeight = 92;
            return;
        }
        buildSelectionButtons(49);
        int optionsHeight = buildRouteOptions(73);
        input(Field.ID, 73 + optionsHeight);
        input(Field.NAME, 107 + optionsHeight);
        multilineDescription(141 + optionsHeight);
        input(Field.DIMENSION, 208 + optionsHeight);
        int coordinatesWidth = (panel.width() - 10) / 3;
        input(Field.X, 242 + optionsHeight, panel.left(), coordinatesWidth);
        input(Field.Y, 242 + optionsHeight, panel.left() + coordinatesWidth + 2, coordinatesWidth);
        input(Field.Z, 242 + optionsHeight, panel.left() + 2 * (coordinatesWidth + 2), coordinatesWidth);
        panelButton("현재 위치", 275 + optionsHeight, this::fillCurrentPosition).active = !saving && client.player != null;
        input(Field.SIZE, 300 + optionsHeight);
        input(Field.ICON, 334 + optionsHeight);
        panelLabel(369 + optionsHeight, () -> {
            Destination selected = selectedDestination();
            return selected == null ? "" : "아이콘  " + Math.round(selected.uiX()) + ", " + Math.round(selected.uiY());
        });
        panelLabel(385 + optionsHeight, () -> "다른 페이지로 이동");
        panelButton("‹ 이전", 397 + optionsHeight, panel.left(), half, () -> moveDestination(-1))
                .active = !saving && sortedPages().indexOf(currentPage()) > 0;
        panelButton("다음 ›", 397 + optionsHeight, panel.left() + half + 3, half, () -> moveDestination(1))
                .active = !saving && sortedPages().indexOf(currentPage()) + 1 < pages.size();
        panelButton("목적지 삭제", 425 + optionsHeight, this::deleteDestination).active = !saving;
        panelHeight = 447 + optionsHeight;
    }

    private int buildRouteOptions(int offset) {
        panelLabel(offset, () -> "경로 옵션");
        int row = offset + 12;
        for (RouteOption option : RouteOption.values()) {
            CheckboxWidget checkbox = CheckboxWidget.builder(Text.literal(option.label), textRenderer)
                    .pos(panel.left(), panel.top() + row)
                    .maxWidth(panel.width() - 6)
                    .checked(routeOptions.contains(option))
                    .tooltip(Tooltip.of(Text.literal(option.help)))
                    .callback((widget, checked) -> {
                        if (checked) {
                            routeOptions.add(option);
                        } else {
                            routeOptions.remove(option);
                        }
                        if (conflictingSnapshot == null) {
                            showStatus("", false);
                        }
                    }).build();
            checkbox.active = !saving;
            addPanelWidget(checkbox, row);
            row += checkbox.getHeight() + 3;
        }
        return row + 4 - offset;
    }

    private void buildDetails() {
        int half = (panel.width() - 5) / 2;
        int y = bottom - 53;
        button("안내 시작", panel.left(), y, half, () -> {
            Destination destination = selectedDestination();
            if (destination != null) {
                start.start(destination, allowRiskyFall, allowFlight && canOfferFlight());
                close();
            }
        }).active = !preview && selectedDestination() != null;
        button("안내 중지", panel.left() + half + 3, y, half, () -> {
            stop.run();
            setActiveDestination(null);
        }).active = !preview && activeId != null;

        buildSelectionButtons(0);
        Destination destination = selectedDestination();
        if (destination == null) {
            panelLabel(30, () -> "지도에서 목적지를 선택하세요.");
            panelHeight = navigationHint(50);
            return;
        }
        panelLabel(31, panel.left() + 24, panel.width() - 30, destination::name, GOLD);
        panelLabel(53, () -> destinationLocation(destination));
        int offset = 67;
        if (destination.id().equals(activeId)) {
            panelLabel(68, () -> "● 안내 중");
            offset = 83;
        }
        if (!preview) {
            CheckboxWidget risk = CheckboxWidget.builder(Text.literal("낙하 피해가 있어도 안내"), textRenderer)
                    .pos(panel.left(), panel.top() + offset)
                    .maxWidth(panel.width() - 6)
                    .checked(allowRiskyFall)
                    .tooltip(Tooltip.of(Text.literal("이번 안내에만 적용합니다.")))
                    .callback((widget, checked) -> allowRiskyFall = checked).build();
            addPanelWidget(risk, offset);
            offset += risk.getHeight() + 4;
        }
        if (flightOptionVisible) {
            CheckboxWidget flight = CheckboxWidget.builder(Text.literal("비행으로 이동"), textRenderer)
                    .pos(panel.left(), panel.top() + offset)
                    .maxWidth(panel.width() - 6)
                    .checked(allowFlight)
                    .tooltip(Tooltip.of(Text.literal("이번 안내에만 적용합니다. 크리에이티브에서는 장애물을 피하고, 관전 모드에서는 직선으로 안내합니다.")))
                    .callback((widget, checked) -> allowFlight = checked).build();
            addPanelWidget(flight, offset);
            offset += flight.getHeight() + 8;
        }
        if (!destination.description().isBlank()) {
            for (OrderedText line : textRenderer.wrapLines(Text.literal(destination.description()), panel.width() - 8)) {
                panelLabels.add(new PanelLabel(offset, panel.left(), PAPER, () -> line));
                offset += 12;
            }
        }
        if (destination.allowBreak() || destination.allowPlace()) {
            String edits = destination.allowBreak() && destination.allowPlace() ? "블록 파괴와 설치"
                    : destination.allowBreak() ? "블록 파괴" : "블록 설치";
            for (OrderedText line : textRenderer.wrapLines(
                    Text.literal(edits + "가 필요한 경로도 찾아 안내합니다."), panel.width() - 8)) {
                panelLabels.add(new PanelLabel(offset, panel.left(), MUTED, () -> line));
                offset += 12;
            }
        }
        panelHeight = navigationHint(offset + 7);
    }

    private int navigationHint(int offset) {
        for (OrderedText line : textRenderer.wrapLines(Text.literal("주변 12청크의 로딩된 지형을 먼저 분석합니다. "
                + "먼 목적지는 이동하면서 다음 구간을 찾아 이어 갑니다. 새 지형이나 장애물에 따라 경로가 바뀔 수 있습니다."),
                panel.width() - 8)) {
            panelLabels.add(new PanelLabel(offset, panel.left(), MUTED, () -> line));
            offset += 12;
        }
        return offset + 2;
    }

    private void buildSelectionButtons(int y) {
        int half = (panel.width() - 5) / 2;
        boolean canSelect = !saving && destinations.values().stream().anyMatch(this::belongsToPage);
        panelButton("‹ 이전 목적지", y, panel.left(), half, () -> cycleDestination(-1)).active = canSelect;
        panelButton("다음 목적지 ›", y, panel.left() + half + 3, half, () -> cycleDestination(1)).active = canSelect;
    }

    private String destinationLocation(Destination destination) {
        if (client.player == null || !client.player.getWorld().getRegistryKey().getValue().toString().equals(destination.dimension())) {
            return "차원  " + destination.dimension();
        }
        if (destination.id().equals(activeId) && Double.isFinite(estimatedRouteDistance) && estimatedRouteDistance >= 0) {
            return "추정 경로 거리  " + Math.round(estimatedRouteDistance) + " 블록";
        }
        double dx = client.player.getX() - (destination.x() + 0.5);
        double dy = client.player.getY() - destination.y();
        double dz = client.player.getZ() - (destination.z() + 0.5);
        return "직선거리  " + Math.round(Math.sqrt(dx * dx + dy * dy + dz * dz)) + " 블록";
    }

    private ButtonWidget button(String text, int x, int y, int buttonWidth, Runnable action) {
        return addDrawableChild(newButton(text, x, y, buttonWidth, action));
    }

    private ButtonWidget panelButton(String text, int offset, Runnable action) {
        return panelButton(text, offset, panel.left(), panel.width() - 6, action);
    }

    private ButtonWidget panelButton(String text, int offset, int x, int buttonWidth, Runnable action) {
        ButtonWidget widget = newButton(text, x, panel.top() + offset, buttonWidth, action);
        addPanelWidget(widget, offset);
        return widget;
    }

    private ButtonWidget newButton(String text, int x, int y, int buttonWidth, Runnable action) {
        ButtonWidget widget = ButtonWidget.builder(Text.literal(fitText(text, buttonWidth - 6)), button -> action.run())
                .dimensions(x, y, buttonWidth, 20).build();
        if (textRenderer.getWidth(text) > buttonWidth - 6) {
            widget.setTooltip(Tooltip.of(Text.literal(text)));
        }
        return widget;
    }

    private void input(Field field, int offset) {
        input(field, offset, panel.left(), panel.width() - 6);
    }

    private void input(Field field, int offset, int x, int fieldWidth) {
        panelLabel(offset, x, fieldWidth, () -> field.label, MUTED);
        TextFieldWidget widget = new TextFieldWidget(textRenderer, x, panel.top() + offset + 12, fieldWidth, 19,
                Text.literal(field.label));
        widget.setMaxLength(field.length);
        widget.setText(values.getOrDefault(field, ""));
        widget.setChangedListener(value -> fieldChanged(field, value));
        if (field == Field.SIZE) {
            widget.setTooltip(Tooltip.of(Text.literal("기본 3 · 각 축의 전체 폭 · 1~31 사이 홀수")));
        } else if (field == Field.ICON) {
            widget.setTooltip(Tooltip.of(Text.literal("아이템 이름이나 ID 검색 · 방향키 또는 휠로 이동 · Tab으로 선택")));
        }
        widget.active = !saving;
        addPanelWidget(widget, offset + 12);
        inputs.put(field, widget);
    }

    private void multilineDescription(int offset) {
        Field field = Field.DESCRIPTION;
        panelLabel(offset, () -> field.label);
        DescriptionField widget = new DescriptionField(textRenderer, panel.left(), panel.top() + offset + 12,
                panel.width() - 6, 49, Text.literal(field.label));
        widget.setMaxLength(field.length);
        widget.setText(values.getOrDefault(field, ""));
        widget.setChangeListener(value -> fieldChanged(field, value));
        widget.active = !saving;
        addPanelWidget(widget, offset + 12);
        inputs.put(field, widget);
    }

    private void fieldChanged(Field field, String value) {
        values.put(field, value);
        if (field == Field.ICON) suggestItems(value);
        if (conflictingSnapshot == null) {
            showStatus("", false);
        }
    }

    private void fillCurrentPosition() {
        if (client.player == null) return;
        var feet = client.player.getBlockPos();
        setFieldText(Field.X, Integer.toString(feet.getX()));
        setFieldText(Field.Y, Integer.toString(feet.getY()));
        setFieldText(Field.Z, Integer.toString(feet.getZ()));
        setFieldText(Field.DIMENSION, client.player.getWorld().getRegistryKey().getValue().toString());
        showStatus("현재 차원과 발 위치를 입력했습니다.", false);
    }

    private void setFieldText(Field field, String text) {
        if (inputs.get(field) instanceof TextFieldWidget widget) widget.setText(text);
        values.put(field, text);
    }

    private void suggestItems(String value) {
        String query = value.strip().toLowerCase(Locale.ROOT);
        selectedSuggestion = 0;
        firstSuggestion = 0;
        if (query.isEmpty() || findItem(query) != null) {
            itemSuggestions = List.of();
            return;
        }
        if (itemCatalog == null) {
            itemCatalog = Registries.ITEM.getIds().stream()
                    .filter(id -> !id.equals(Identifier.ofVanilla("air")))
                    .map(id -> new ItemSuggestion(id, Registries.ITEM.get(id).getName().getString()))
                    .toList();
        }
        itemSuggestions = itemCatalog.stream()
                .map(option -> new RankedItem(option, option.rank(query)))
                .filter(candidate -> candidate.rank() < Integer.MAX_VALUE)
                .sorted(Comparator.comparingInt(RankedItem::rank).thenComparing(candidate -> candidate.item().id()))
                .map(RankedItem::item)
                .toList();
    }

    private Rectangle suggestionBounds() {
        if (!isEditor() || saving || itemSuggestions.isEmpty()
                || !(inputs.get(Field.ICON) instanceof TextFieldWidget field)
                || getFocused() != field || !field.visible) return null;
        int below = panel.bottom() - field.getBottom() - 1;
        int above = field.getY() - panel.top() - 1;
        int capacity = Math.min(itemSuggestions.size(), MAX_VISIBLE_ITEM_SUGGESTIONS);
        boolean belowField = below >= Math.min(ITEM_SUGGESTION_ROW * capacity, above);
        int rows = Math.min(capacity, (belowField ? below : above) / ITEM_SUGGESTION_ROW);
        if (rows <= 0) return null;
        int height = rows * ITEM_SUGGESTION_ROW;
        int y = belowField ? field.getBottom() + 1 : field.getY() - height - 1;
        return new Rectangle(field.getX(), y, field.getRight(), y + height);
    }

    private int visibleSuggestionStart(int rows) {
        int min = Math.max(0, selectedSuggestion - rows + 1);
        int max = Math.min(selectedSuggestion, itemSuggestions.size() - rows);
        return Math.clamp(firstSuggestion, min, max);
    }

    private void selectItemSuggestion(int index) {
        setFieldText(Field.ICON, itemSuggestions.get(index).id().toString());
        if (inputs.get(Field.ICON) instanceof TextFieldWidget field) field.setCursorToEnd(false);
    }

    private void panelLabel(int offset, Supplier<String> value) {
        panelLabel(offset, panel.left(), panel.width() - 8, value, MUTED);
    }

    private void panelLabel(int offset, int x, int labelWidth, Supplier<String> value, int color) {
        panelLabels.add(new PanelLabel(offset, x, color,
                () -> Text.literal(fitText(value.get(), labelWidth)).asOrderedText()));
    }

    private void addPanelWidget(ClickableWidget widget, int offset) {
        panelWidgets.add(new PanelWidget(widget, offset));
        addSelectableChild(widget);
    }

    private void positionPanelWidgets() {
        scroll = Math.clamp(scroll, 0, maxScroll());
        for (PanelWidget entry : panelWidgets) {
            ClickableWidget widget = entry.widget();
            widget.setY(panel.top() + entry.offset() - scroll);
            widget.visible = widget.getY() >= panel.top() && widget.getBottom() <= panel.bottom();
            if (!widget.visible && widget == getFocused()) {
                setFocused(null);
                setDragging(false);
            }
        }
    }

    private int maxScroll() {
        return Math.max(0, panelHeight - panel.height());
    }

    @Override
    public void renderBackground(DrawContext context, int mouseX, int mouseY, float delta) {
        context.fill(0, 0, width, height, 0xb8080d10);
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        if (rebuildRequested || flightOptionVisible != canOfferFlight()) {
            rebuildLayout();
        }
        focusInvalidField();
        context.fill(left + 2, top + 3, right + 3, bottom + 3, 0xff101314);
        context.fill(left, top, right, bottom, 0xff292721);
        context.drawBorder(left, top, right - left, bottom - top, 0xff776a53);
        context.fill(left + 1, top + 1, right - 1, top + 28, 0xff3c3427);
        context.drawTextWithShadow(textRenderer, fitText(title.getString(), right - left - (editing ? 125 : 58)),
                left + 9, top + 12, GOLD);
        Page page = currentPage();
        String background = page == null ? "" : isEditor() && pageSettings ? selectedBackground : page.background();
        Identifier texture = background.isBlank() ? null : image.apply(background);
        renderCanvas(context, page, texture, mouseX, mouseY);
        renderPanel(context, mouseX, mouseY, delta, !background.isBlank() && texture == null);
        super.render(context, mouseX, mouseY, delta);
        renderStatus(context, mouseX, mouseY);
        renderItemSuggestions(context, mouseX, mouseY);
    }

    private void renderItemSuggestions(DrawContext context, int mouseX, int mouseY) {
        Rectangle bounds = suggestionBounds();
        if (bounds == null) return;
        context.fill(bounds.left(), bounds.top(), bounds.right(), bounds.bottom(), 0xff24221e);
        context.drawBorder(bounds.left(), bounds.top(), bounds.width(), bounds.height(), 0xff776a53);
        int rows = bounds.height() / ITEM_SUGGESTION_ROW;
        int first = visibleSuggestionStart(rows);
        boolean scrollable = rows < itemSuggestions.size();
        for (int row = 0; row < rows; row++) {
            int index = first + row;
            int y = bounds.top() + row * ITEM_SUGGESTION_ROW;
            if (index == selectedSuggestion || bounds.contains(mouseX, mouseY)
                    && mouseY >= y && mouseY < y + ITEM_SUGGESTION_ROW) {
                context.fill(bounds.left() + 1, y + 1, bounds.right() - 1, y + ITEM_SUGGESTION_ROW - 1, 0xff534735);
            }
            ItemSuggestion suggestion = itemSuggestions.get(index);
            context.drawTextWithShadow(textRenderer,
                    fitText(suggestion.name() + " · " + suggestion.id(), bounds.width() - (scrollable ? 15 : 10)),
                    bounds.left() + 5, y + 4, PAPER);
        }
        if (scrollable) {
            int trackHeight = bounds.height() - 2;
            int thumbHeight = Math.max(6, trackHeight * rows / itemSuggestions.size());
            int thumbTop = bounds.top() + 1 + (trackHeight - thumbHeight) * first / (itemSuggestions.size() - rows);
            context.fill(bounds.right() - 5, bounds.top() + 1, bounds.right() - 1, bounds.bottom() - 1, 0xff36332b);
            context.fill(bounds.right() - 4, thumbTop, bounds.right() - 2, thumbTop + thumbHeight, 0xffc2a86e);
        }
    }

    private void renderCanvas(DrawContext context, Page page, Identifier texture, int mouseX, int mouseY) {
        context.drawBorder(canvas.left() - 1, canvas.top() - 1, canvas.width() + 2, canvas.height() + 2,
                0xff88785b);
        context.fill(canvas.left(), canvas.top(), canvas.right(), canvas.bottom(), 0xff171b1c);
        if (page == null) {
            context.drawCenteredTextWithShadow(textRenderer, "지도 페이지 없음", (int) canvas.centerX(),
                    (int) canvas.centerY(), MUTED);
            return;
        }
        context.enableScissor(canvas.left(), canvas.top(), canvas.right(), canvas.bottom());
        renderBackgroundImage(context, page, texture);

        Destination selected = selectedDestination();
        for (Destination destination : destinations.values()) {
            if (belongsToPage(destination) && destination != selected) {
                renderPin(context, destination, false);
            }
        }
        if (belongsToPage(selected)) {
            renderPin(context, selected, true);
        }
        context.disableScissor();
        if (gesture == null && canvas.contains(mouseX, mouseY)) {
            Destination hovered = pinAt(mouseX, mouseY);
            if (hovered != null) {
                List<OrderedText> lines = textRenderer.wrapLines(Text.literal(hovered.name()), Math.min(210, width - 20));
                context.drawOrderedTooltip(textRenderer, lines, mouseX, mouseY);
            }
        }
    }

    private void renderBackgroundImage(DrawContext context, Page page, Identifier texture) {
        int mapLeft = screenX(0);
        int mapTop = screenY(0);
        int mapRight = Math.max(mapLeft + 1, screenX(page.canvasWidth()));
        int mapBottom = Math.max(mapTop + 1, screenY(page.canvasHeight()));
        if (texture != null) {
            context.drawTexture(RenderLayer::getGuiTextured, texture, mapLeft, mapTop, 0, 0,
                    mapRight - mapLeft, mapBottom - mapTop, 1, 1, 1, 1);
            return;
        }
        int visibleLeft = Math.max(mapLeft, canvas.left());
        int visibleTop = Math.max(mapTop, canvas.top());
        int visibleRight = Math.min(mapRight, canvas.right());
        int visibleBottom = Math.min(mapBottom, canvas.bottom());
        if (visibleRight <= visibleLeft || visibleBottom <= visibleTop) {
            return;
        }
        context.enableScissor(visibleLeft, visibleTop, visibleRight, visibleBottom);
        int firstX = visibleLeft - Math.floorMod(visibleLeft - mapLeft, 32);
        int firstY = visibleTop - Math.floorMod(visibleTop - mapTop, 32);
        for (int y = firstY; y < visibleBottom; y += 32) {
            for (int x = firstX; x < visibleRight; x += 32) {
                context.drawTexture(RenderLayer::getGuiTextured, STONE, x, y, 0, 0, 32, 32, 16, 16, 16, 16, 0xff93938d);
            }
        }
        context.disableScissor();
    }

    private void renderPin(DrawContext context, Destination destination, boolean selected) {
        int x = screenX(destination.uiX());
        int y = screenY(destination.uiY());
        if (x + PIN_RADIUS < canvas.left() || x - PIN_RADIUS >= canvas.right()
                || y + PIN_RADIUS < canvas.top() || y - PIN_RADIUS >= canvas.bottom()) {
            return;
        }
        context.fill(x - 13, y - 12, x + 14, y + 15, 0xbb151613);
        context.fill(x - 12, y - 12, x + 12, y + 12, selected ? GOLD : 0xff939183);
        context.fill(x - 10, y - 10, x + 10, y + 10, 0xff322e27);
        context.drawItem(icon(destination.item()), x - 8, y - 8);
        if (selected) {
            context.fill(x - 2, y + 12, x + 3, y + 15, GOLD);
        }
        if (destination.id().equals(activeId)) {
            context.drawTextWithShadow(textRenderer, "›", x + 7, y - 13, 0xffd3f5d3);
        }
    }

    private ItemStack icon(String id) {
        return icons.computeIfAbsent(id, key -> {
            Item item = findItem(key);
            return new ItemStack(item == null ? Items.RECOVERY_COMPASS : item);
        });
    }

    private Item findItem(String key) {
        Identifier itemId = parseResourceId(key);
        if (itemId == null) {
            return null;
        }
        Item item = Registries.ITEM.getOptionalValue(itemId).orElse(null);
        return item == Items.AIR ? null : item;
    }

    private void renderPanel(DrawContext context, int mouseX, int mouseY, float delta, boolean missingBackground) {
        context.fill(panel.left() - 2, panel.top() - 2, panel.right() + 1, panel.bottom() + 1, 0xff201e1a);
        context.enableScissor(panel.left(), panel.top(), panel.right(), panel.bottom());
        for (PanelLabel label : panelLabels) {
            int y = panel.top() + label.offset() - scroll;
            if (y + textRenderer.fontHeight >= panel.top() && y < panel.bottom()) {
                context.drawTextWithShadow(textRenderer, label.value().get(), label.x(), y, label.color());
            }
        }
        Destination selected = selectedDestination();
        if (!isEditor() && selected != null) {
            context.drawItem(icon(selected.item()), panel.left() + 1, panel.top() + 28 - scroll);
        }
        for (PanelWidget entry : panelWidgets) {
            entry.widget().render(context, mouseX, mouseY, delta);
        }
        boolean backgroundHover = false;
        if (isEditor() && pageSettings && currentPage() != null) {
            if (missingBackground) {
                String message = fitText("이미지 미수신 · 기본 배경 표시 중", panel.width() - 8);
                context.drawTextWithShadow(textRenderer, message, panel.left(), panel.top() + 138 - scroll, ERROR);
            }
            int nameY = panel.top() + 119 - scroll;
            backgroundHover = !selectedBackground.isEmpty() && panel.contains(mouseX, mouseY)
                    && mouseX >= panel.left() + 22 && mouseX < panel.right() - 25
                    && mouseY >= nameY && mouseY < nameY + 10;
        }
        context.disableScissor();
        if (backgroundHover) {
            context.drawOrderedTooltip(textRenderer, textRenderer.wrapLines(Text.literal(selectedBackground),
                    Math.min(210, width - 20)), mouseX, mouseY);
        }
        if (maxScroll() > 0) {
            int trackX = panel.right() - 3;
            int thumb = Math.max(12, panel.height() * panel.height() / panelHeight);
            int y = panel.top() + scroll * (panel.height() - thumb) / maxScroll();
            context.fill(trackX, panel.top(), trackX + 3, panel.bottom(), 0xff434039);
            context.fill(trackX, y, trackX + 3, y + thumb, 0xffad9470);
        }
    }

    private void renderStatus(DrawContext context, int mouseX, int mouseY) {
        String line = status;
        if (saving) {
            line = "서버에 저장하는 중…";
        } else if (line.isBlank() && isEditor()) {
            line = "스크롤로 속성 보기 · 아이콘 드래그로 배치";
        } else if (line.isBlank() && activeId != null) {
            Destination active = destinations.get(activeId);
            line = "안내 중  " + (active == null ? activeId : active.name());
        } else if (line.isBlank()) {
            line = "드래그로 지도 이동 · 휠로 확대/축소";
        }
        int x = canvas.left() + 71;
        int y = bottom - 20;
        int room = right - x - 6;
        context.drawTextWithShadow(textRenderer, fitText(line, room), x, y, error && !saving ? ERROR : MUTED);
        if (textRenderer.getWidth(line) > room && mouseX >= x && mouseX < right && mouseY >= y && mouseY < y + 12) {
            List<OrderedText> wrapped = textRenderer.wrapLines(Text.literal(line), Math.min(240, width - 20));
            context.drawOrderedTooltip(textRenderer, wrapped, mouseX, mouseY);
        }
    }

    private String fitText(String value, int maxWidth) {
        if (textRenderer.getWidth(value) <= maxWidth) {
            return value;
        }
        return textRenderer.trimToWidth(value, Math.max(0, maxWidth - textRenderer.getWidth("…"))) + "…";
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        Rectangle suggestions = suggestionBounds();
        if (suggestions != null && button == GLFW.GLFW_MOUSE_BUTTON_LEFT && suggestions.contains(mouseX, mouseY)) {
            int first = visibleSuggestionStart(suggestions.height() / ITEM_SUGGESTION_ROW);
            selectItemSuggestion(first + (int) (mouseY - suggestions.top()) / ITEM_SUGGESTION_ROW);
            return true;
        }
        if (super.mouseClicked(mouseX, mouseY, button)) {
            return true;
        }
        if (button != GLFW.GLFW_MOUSE_BUTTON_LEFT) {
            return false;
        }
        if (panel.contains(mouseX, mouseY) && mouseX >= panel.right() - 5 && maxScroll() > 0) {
            scroll = (int) ((mouseY - panel.top()) / panel.height() * maxScroll());
            positionPanelWidgets();
            return true;
        }
        if (!canvas.contains(mouseX, mouseY) || currentPage() == null) {
            return false;
        }
        setFocused(null);
        Destination pin = pinAt(mouseX, mouseY);
        if (pin != null && isEditor() && !saving) {
            if (!selectDestination(pin)) {
                return true;
            }
            pin = selectedDestination();
        }
        gesture = new Gesture(mouseX, mouseY, viewX, viewY, pin);
        return true;
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double deltaX, double deltaY) {
        if (gesture == null || button != GLFW.GLFW_MOUSE_BUTTON_LEFT) {
            return super.mouseDragged(mouseX, mouseY, button, deltaX, deltaY);
        }
        double dx = mouseX - gesture.x;
        double dy = mouseY - gesture.y;
        if (!gesture.moved && dx * dx + dy * dy < DRAG_THRESHOLD * DRAG_THRESHOLD) {
            return true;
        }
        gesture.moved = true;
        Page page = currentPage();
        if (page == null) {
            return true;
        }
        double scale = mapScale();
        if (gesture.pin == null) {
            viewX = gesture.viewX - dx / scale;
            viewY = gesture.viewY - dy / scale;
            limitView();
        } else if (isEditor() && !saving) {
            Destination pin = gesture.pin;
            double x = Math.clamp(pin.uiX() + dx / scale, 0, page.canvasWidth());
            double y = Math.clamp(pin.uiY() + dy / scale, 0, page.canvasHeight());
            destinations.put(pin.id(), reposition(pin, page.id(), x, y));
        }
        return true;
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        if (gesture == null || button != GLFW.GLFW_MOUSE_BUTTON_LEFT) {
            return super.mouseReleased(mouseX, mouseY, button);
        }
        if (gesture.pin != null && !gesture.moved && !isEditor()) {
            selectDestination(gesture.pin);
        }
        gesture = null;
        return true;
    }

    @Override
    public boolean mouseScrolled(double x, double y, double horizontal, double vertical) {
        Rectangle suggestions = suggestionBounds();
        if (suggestions != null && suggestions.contains(x, y) && vertical != 0) {
            int rows = suggestions.height() / ITEM_SUGGESTION_ROW;
            if (rows < itemSuggestions.size()) {
                int step = vertical > 0 ? -1 : 1;
                firstSuggestion = Math.clamp(visibleSuggestionStart(rows) + step, 0, itemSuggestions.size() - rows);
                selectedSuggestion = Math.clamp(selectedSuggestion, firstSuggestion, firstSuggestion + rows - 1);
                return true;
            }
        }
        if (canvas.contains(x, y) && currentPage() != null && gesture == null && vertical != 0) {
            double previousScale = mapScale();
            double dx = x - canvas.centerX();
            double dy = y - canvas.centerY();
            zoom = Math.clamp(zoom * Math.pow(1.18, vertical), 0.55, 8.0);
            double nextScale = mapScale();
            viewX += dx / previousScale - dx / nextScale;
            viewY += dy / previousScale - dy / nextScale;
            limitView();
            return true;
        }
        if (panel.contains(x, y) && vertical != 0 && maxScroll() > 0) {
            if (inputs.get(Field.DESCRIPTION) instanceof DescriptionField description
                    && x < panel.right() - 5 && description.scrollText(x, y, horizontal, vertical)) {
                return true;
            }
            scroll -= (int) Math.copySign(27, vertical);
            positionPanelWidgets();
            return true;
        }
        return super.mouseScrolled(x, y, horizontal, vertical);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        Rectangle suggestions = suggestionBounds();
        if (suggestions != null) {
            int rows = suggestions.height() / ITEM_SUGGESTION_ROW;
            switch (keyCode) {
                case GLFW.GLFW_KEY_TAB, GLFW.GLFW_KEY_ENTER -> {
                    selectItemSuggestion(selectedSuggestion);
                    return true;
                }
                case GLFW.GLFW_KEY_DOWN, GLFW.GLFW_KEY_UP -> {
                    int step = keyCode == GLFW.GLFW_KEY_DOWN ? 1 : -1;
                    selectedSuggestion = Math.clamp(selectedSuggestion + step, 0, itemSuggestions.size() - 1);
                    firstSuggestion = visibleSuggestionStart(rows);
                    return true;
                }
                case GLFW.GLFW_KEY_ESCAPE -> {
                    itemSuggestions = List.of();
                    return true;
                }
                default -> { }
            }
        }
        if (maxScroll() > 0 && (keyCode == GLFW.GLFW_KEY_PAGE_UP || keyCode == GLFW.GLFW_KEY_PAGE_DOWN)) {
            int step = Math.max(24, panel.height() - 24);
            scroll += keyCode == GLFW.GLFW_KEY_PAGE_UP ? -step : step;
            positionPanelWidgets();
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    private Destination pinAt(double x, double y) {
        Destination selected = selectedDestination();
        if (belongsToPage(selected) && hitsPin(selected, x, y)) {
            return selected;
        }
        Destination hit = null;
        for (Destination destination : destinations.values()) {
            if (belongsToPage(destination) && hitsPin(destination, x, y)) {
                hit = destination;
            }
        }
        return hit;
    }

    private boolean hitsPin(Destination destination, double x, double y) {
        return Math.abs(x - screenX(destination.uiX())) <= PIN_RADIUS
                && Math.abs(y - screenY(destination.uiY())) <= PIN_RADIUS;
    }

    private void fitMap() {
        Page page = currentPage();
        if (page != null) {
            viewX = page.canvasWidth() / 2.0;
            viewY = page.canvasHeight() / 2.0;
        }
        zoom = 1.0;
        gesture = null;
    }

    private void limitView() {
        Page page = currentPage();
        if (page != null) {
            viewX = Math.clamp(viewX, 0.0, page.canvasWidth());
            viewY = Math.clamp(viewY, 0.0, page.canvasHeight());
        }
    }

    private double mapScale() {
        Page page = currentPage();
        return zoom * Math.min((double) canvas.width() / page.canvasWidth(), (double) canvas.height() / page.canvasHeight());
    }

    private int screenX(double x) {
        return (int) Math.round(canvas.centerX() + (x - viewX) * mapScale());
    }

    private int screenY(double y) {
        return (int) Math.round(canvas.centerY() + (y - viewY) * mapScale());
    }

    private List<Page> sortedPages() {
        return pages.values().stream().sorted(Comparator.comparingInt(Page::order).thenComparing(Page::id)).toList();
    }

    private Page currentPage() {
        return pageId == null ? null : pages.get(pageId);
    }

    private Destination selectedDestination() {
        return selectedId == null ? null : destinations.get(selectedId);
    }

    private boolean belongsToPage(Destination destination) {
        return destination != null && destination.pageId().equals(pageId);
    }

    private void selectPage(String id) {
        if (!Objects.equals(pageId, id) && acceptForm()) {
            pageId = id;
            selectedId = null;
            fitMap();
            refreshSelection();
        }
    }

    private boolean selectDestination(Destination destination) {
        if (Objects.equals(selectedId, destination.id()) && !pageSettings) {
            return true;
        }
        if (!acceptForm()) {
            return false;
        }
        pageSettings = false;
        selectedId = destination.id();
        refreshSelection();
        return true;
    }

    private void cycleDestination(int direction) {
        List<Destination> available = destinations.values().stream().filter(this::belongsToPage).toList();
        if (available.isEmpty()) {
            return;
        }
        int selected = available.indexOf(selectedDestination());
        int next = selected < 0 ? (direction < 0 ? available.size() - 1 : 0)
                : Math.floorMod(selected + direction, available.size());
        Destination destination = available.get(next);
        if (selectDestination(destination)) {
            if (!canvas.contains(screenX(destination.uiX()), screenY(destination.uiY()))) {
                viewX = destination.uiX();
                viewY = destination.uiY();
            }
        }
    }

    private void togglePageSettings() {
        if (acceptForm()) {
            pageSettings = !pageSettings;
            refreshSelection();
        }
    }

    private void togglePreview() {
        if (acceptForm()) {
            preview = !preview;
            refreshSelection();
        }
    }

    private void refreshSelection() {
        resetTripOptions();
        loadForm();
        scroll = 0;
        rebuildRequested = true;
    }

    private void resetTripOptions() {
        if (Objects.equals(tripSelectionId, selectedId)) return;
        tripSelectionId = selectedId;
        allowRiskyFall = false;
        allowFlight = false;
    }

    private void loadForm() {
        itemSuggestions = List.of();
        values.clear();
        values.putAll(formValues());
        routeOptions.clear();
        routeOptions.addAll(selectedRouteOptions());
        Page page = currentPage();
        if (pageSettings && page != null) {
            selectedBackground = page.background();
        }
    }

    private EnumSet<RouteOption> selectedRouteOptions() {
        EnumSet<RouteOption> selected = EnumSet.noneOf(RouteOption.class);
        Destination destination = selectedDestination();
        if (!pageSettings && destination != null) {
            for (RouteOption option : RouteOption.values()) {
                if (option.enabled.test(destination)) {
                    selected.add(option);
                }
            }
        }
        return selected;
    }

    private Map<Field, String> formValues() {
        Page page = currentPage();
        if (pageSettings && page != null) {
            return Map.of(Field.TITLE, page.title(),
                    Field.WIDTH, Integer.toString(page.canvasWidth()),
                    Field.HEIGHT, Integer.toString(page.canvasHeight()),
                    Field.ORDER, Integer.toString(page.order()));
        }
        Destination destination = selectedDestination();
        if (destination == null) {
            return Map.of();
        }
        return Map.of(Field.ID, destination.id(),
                Field.NAME, destination.name(),
                Field.DESCRIPTION, destination.description(),
                Field.DIMENSION, destination.dimension(),
                Field.X, Integer.toString(destination.x()),
                Field.Y, Integer.toString(destination.y()),
                Field.Z, Integer.toString(destination.z()),
                Field.SIZE, Integer.toString(destination.arrivalSize()),
                Field.ICON, destination.item());
    }

    private String text(Field field) {
        return values.getOrDefault(field, "").strip();
    }

    private int integer(Field field) {
        try {
            return Integer.parseInt(text(field));
        } catch (NumberFormatException exception) {
            throw new InvalidField(field, "정수를 입력하세요.");
        }
    }

    private String required(Field field) {
        String value = text(field);
        if (value.isEmpty()) {
            throw new InvalidField(field, "값을 입력하세요.");
        }
        return value;
    }

    private String resourceId(Field field) {
        String value = required(field);
        if (parseResourceId(value) == null) {
            throw new InvalidField(field, "minecraft:overworld와 같은 형식으로 입력하세요.");
        }
        return value;
    }

    private Identifier parseResourceId(String value) {
        int separator = value.indexOf(':');
        if (separator < 1 || separator == value.length() - 1) {
            return null;
        }
        return Identifier.tryParse(value);
    }

    private boolean acceptForm() {
        if (!isEditor() || saving) {
            return !saving;
        }
        try {
            Page page = currentPage();
            Destination destination = selectedDestination();
            if (pageSettings && page != null) {
                updatePage(page);
            } else if (destination != null) {
                updateDestination(destination);
            }
            return true;
        } catch (InvalidField failure) {
            invalidField = failure.field;
            showStatus(failure.field.label + " · " + failure.getMessage(), true);
            return false;
        }
    }

    private void updatePage(Page page) {
        String title = required(Field.TITLE);
        int width = integer(Field.WIDTH);
        int height = integer(Field.HEIGHT);
        if (width < 1 || width > 8192) {
            throw new InvalidField(Field.WIDTH, "1~8192 사이의 너비를 입력하세요.");
        }
        if (height < 1 || height > 8192) {
            throw new InvalidField(Field.HEIGHT, "1~8192 사이의 높이를 입력하세요.");
        }
        for (Destination destination : destinations.values()) {
            if (belongsToPage(destination)) {
                if (destination.uiX() > width) {
                    throw new InvalidField(Field.WIDTH, destination.name() + " 아이콘이 새 너비를 벗어납니다.");
                }
                if (destination.uiY() > height) {
                    throw new InvalidField(Field.HEIGHT, destination.name() + " 아이콘이 새 높이를 벗어납니다.");
                }
            }
        }
        int order = integer(Field.ORDER);
        pages.put(page.id(), new Page(page.id(), title, selectedBackground, width, height, order));
        limitView();
    }

    private void updateDestination(Destination destination) {
        String id = required(Field.ID);
        if (!ID.matcher(id).matches()) {
            throw new InvalidField(Field.ID, "소문자, 숫자, 밑줄, 하이픈을 사용하세요.");
        }
        if (!id.equals(destination.id()) && destinations.containsKey(id)) {
            throw new InvalidField(Field.ID, "이미 사용 중인 목적지 ID입니다.");
        }
        String name = required(Field.NAME);
        String dimension = resourceId(Field.DIMENSION);
        int x = integer(Field.X);
        int y = integer(Field.Y);
        int z = integer(Field.Z);
        validateCoordinate(Field.X, x, -29_999_984, 29_999_984);
        validateCoordinate(Field.Y, y, -2048, 2047);
        validateCoordinate(Field.Z, z, -29_999_984, 29_999_984);
        int size = integer(Field.SIZE);
        if (size < 1 || size > MAX_ARRIVAL_SIZE || size % 2 == 0) {
            throw new InvalidField(Field.SIZE, "1~31 사이의 홀수를 입력하세요.");
        }
        String item = resourceId(Field.ICON);
        if (!item.equals(destination.item()) && findItem(item) == null) {
            throw new InvalidField(Field.ICON, "등록된 아이템 ID를 입력하세요.");
        }
        if (!id.equals(destination.id())) {
            destinations.remove(destination.id());
        }
        destinations.put(id, new Destination(id, destination.pageId(), name, values.getOrDefault(Field.DESCRIPTION, ""),
                dimension, x, y, z, size, destination.uiX(), destination.uiY(), item,
                routeOptions.contains(RouteOption.BREAK), routeOptions.contains(RouteOption.PLACE),
                destination.allowWaterLanding(), destination.ignoreFallDamage(), destination.allowFlight()));
        selectedId = id;
    }

    private void validateCoordinate(Field field, int value, int minimum, int maximum) {
        if (value < minimum || value > maximum) {
            throw new InvalidField(field, minimum + "부터 " + maximum + " 사이의 좌표를 입력하세요.");
        }
    }

    private void addPage() {
        if (pages.size() >= 32) {
            showStatus("페이지는 최대 32개까지 만들 수 있습니다.", true);
            return;
        }
        if (!acceptForm()) {
            return;
        }
        String id = uniqueId("page", pages);
        int order = pages.values().stream().mapToInt(Page::order).max().orElse(-1);
        pages.put(id, new Page(id, "새 지도", "", DEFAULT_WIDTH, DEFAULT_HEIGHT,
                order == Integer.MAX_VALUE ? order : order + 1));
        pageId = id;
        pageSettings = true;
        selectedId = null;
        fitMap();
        refreshSelection();
    }

    private void addDestination() {
        if (destinations.size() >= 256) {
            showStatus("목적지는 최대 256개까지 만들 수 있습니다.", true);
            return;
        }
        if (!acceptForm()) {
            return;
        }
        String id = uniqueId("destination", destinations);
        String dimension = client.player == null ? "minecraft:overworld"
                : client.player.getWorld().getRegistryKey().getValue().toString();
        destinations.put(id, new Destination(id, pageId, "새 목적지", "", dimension, 0, 0, 0, 3,
                viewX, viewY, NavigationClient.DEFAULT_MAP_ITEM.toString()));
        selectedId = id;
        refreshSelection();
        values.put(Field.X, "");
        values.put(Field.Y, "");
        values.put(Field.Z, "");
        showStatus("실제 월드 X·Y·Z를 입력하고 아이콘을 배치하세요.", false);
    }

    private static String uniqueId(String prefix, Map<String, ?> existing) {
        int suffix = 1;
        while (existing.containsKey(prefix + "_" + suffix)) {
            suffix++;
        }
        return prefix + "_" + suffix;
    }

    private void moveDestination(int direction) {
        if (!acceptForm()) {
            return;
        }
        Destination destination = selectedDestination();
        List<Page> ordered = sortedPages();
        Page page = ordered.get(ordered.indexOf(currentPage()) + direction);
        pageId = page.id();
        destinations.put(destination.id(), reposition(destination, pageId,
                Math.min(destination.uiX(), page.canvasWidth()), Math.min(destination.uiY(), page.canvasHeight())));
        fitMap();
        refreshSelection();
    }

    private static Destination reposition(Destination destination, String pageId, double x, double y) {
        return new Destination(destination.id(), pageId, destination.name(), destination.description(),
                destination.dimension(), destination.x(), destination.y(), destination.z(), destination.arrivalSize(),
                x, y, destination.item(), destination.allowBreak(), destination.allowPlace(),
                destination.allowWaterLanding(), destination.ignoreFallDamage(), destination.allowFlight());
    }

    private void cycleBackground(int direction) {
        List<String> options = new ArrayList<>();
        options.add("");
        options.addAll(backgrounds);
        if (!selectedBackground.isEmpty() && !options.contains(selectedBackground)) {
            options.add(selectedBackground);
        }
        selectedBackground = options.get(Math.floorMod(options.indexOf(selectedBackground) + direction, options.size()));
    }

    private void deleteDestination() {
        Destination destination = selectedDestination();
        if (destination != null) {
            confirm("목적지를 삭제할까요?", destination.name(), "삭제", () -> {
                destinations.remove(destination.id());
                selectedId = null;
                refreshSelection();
            });
        }
    }

    private void deletePage() {
        Page page = currentPage();
        if (page == null || pages.size() <= 1) {
            return;
        }
        long total = destinations.values().stream().filter(this::belongsToPage).count();
        confirm("페이지를 삭제할까요?", page.title() + "와 이 페이지의 목적지 " + total + "개를 삭제합니다.", "삭제", () -> {
            destinations.values().removeIf(destination -> destination.pageId().equals(page.id()));
            pages.remove(page.id());
            pageId = sortedPages().stream().map(Page::id).findFirst().orElse(null);
            selectedId = null;
            fitMap();
            refreshSelection();
        });
    }

    private void confirmReload() {
        confirm("서버 지도를 불러올까요?", "편집 초안을 지우고 최신 서버 내용을 불러옵니다.", "불러오기", () -> {
            resetDraft(conflictingSnapshot);
            showStatus("서버의 최신 지도를 불러왔습니다.", false);
            scroll = 0;
        });
    }

    private void confirm(String title, String message, String action, Runnable confirmed) {
        client.setScreen(new ConfirmScreen(accepted -> {
            if (accepted) {
                confirmed.run();
            }
            client.setScreen(this);
        }, Text.literal(title), Text.literal(message), Text.literal(action), Text.literal("취소")));
    }

    private void submit() {
        if (saving || conflictingSnapshot != null || !acceptForm()) {
            return;
        }
        Snapshot proposal = new NavigationData.Snapshot(base.revision(), sortedPages(), List.copyOf(destinations.values()));
        try {
            NavigationData.validate(proposal);
        } catch (IllegalArgumentException invalid) {
            showStatus(invalid.getMessage(), true);
            return;
        }
        saving = true;
        showStatus("", false);
        rebuildRequested = true;
        save.accept(base.revision(), proposal);
    }

    private void showStatus(String message, boolean error) {
        status = message;
        this.error = error;
    }

    private void focusInvalidField() {
        if (invalidField == null) {
            return;
        }
        ClickableWidget invalid = inputs.get(invalidField);
        invalidField = null;
        if (invalid == null) {
            return;
        }
        if (!invalid.visible) {
            scroll += invalid.getY() - panel.top() - 12;
            positionPanelWidgets();
        }
        setFocused(invalid);
    }

    private enum RouteOption {
        BREAK("블록 파괴 허용", "블록을 부수고 통과하는 경로를 안내합니다.", Destination::allowBreak),
        PLACE("블록 설치 허용", "블록을 설치해 건너는 경로를 안내합니다.", Destination::allowPlace);

        private final String label;
        private final String help;
        private final Predicate<Destination> enabled;

        RouteOption(String label, String help, Predicate<Destination> enabled) {
            this.label = label;
            this.help = help;
            this.enabled = enabled;
        }
    }

    private enum Field {
        ID("목적지 ID", 48),
        NAME("표시 이름", 80),
        DESCRIPTION("설명", 512),
        DIMENSION("차원 ID", 128),
        X("X", 11),
        Y("Y", 11),
        Z("Z", 11),
        SIZE("안내 허용 범위", 11),
        ICON("아이템 이름 또는 ID", 128),
        TITLE("페이지 제목", 80),
        WIDTH("캔버스 너비", 5),
        HEIGHT("캔버스 높이", 5),
        ORDER("정렬 순서", 11);

        private final String label;
        private final int length;

        Field(String label, int length) {
            this.label = label;
            this.length = length;
        }
    }

    private record Rectangle(int left, int top, int right, int bottom) {
        int width() { return right - left; }
        int height() { return bottom - top; }
        double centerX() { return (left + right) / 2.0; }
        double centerY() { return (top + bottom) / 2.0; }
        boolean contains(double x, double y) { return x >= left && x < right && y >= top && y < bottom; }
    }

    private static final class DescriptionField extends EditBoxWidget {
        private DescriptionField(TextRenderer renderer, int x, int y, int width, int height, Text message) {
            super(renderer, x, y, width, height, Text.empty(), message);
        }

        private boolean scrollText(double x, double y, double horizontal, double vertical) {
            if (!isMouseOver(x, y) || getMaxScrollY() <= 0) return false;
            double before = getScrollY();
            mouseScrolled(x, y, horizontal, vertical);
            return getScrollY() != before;
        }
    }

    private record PanelWidget(ClickableWidget widget, int offset) {}
    private record PanelLabel(int offset, int x, int color, Supplier<OrderedText> value) {}
    private record RankedItem(ItemSuggestion item, int rank) {}
    private record ItemSuggestion(Identifier id, String name) {
        int rank(String query) {
            String nameKey = name.toLowerCase(Locale.ROOT);
            if (nameKey.equals(query) || id.getPath().equals(query)) return 0;
            if (id.toString().startsWith(query) || id.getPath().startsWith(query) || nameKey.startsWith(query)) return 1;
            return id.toString().contains(query) || nameKey.contains(query) ? 2 : Integer.MAX_VALUE;
        }
    }

    private static final class Gesture {
        private final double x;
        private final double y;
        private final double viewX;
        private final double viewY;
        private final Destination pin;
        private boolean moved;

        private Gesture(double x, double y, double viewX, double viewY, Destination pin) {
            this.x = x;
            this.y = y;
            this.viewX = viewX;
            this.viewY = viewY;
            this.pin = pin;
        }
    }

    private static final class InvalidField extends IllegalArgumentException {
        private final Field field;

        private InvalidField(Field field, String message) {
            super(message);
            this.field = field;
        }
    }
}
