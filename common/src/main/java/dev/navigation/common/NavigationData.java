package dev.navigation.common;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

public final class NavigationData {
    public static final int MAX_ARRIVAL_SIZE = 31;
    private static final Pattern KEY = Pattern.compile("[a-z0-9][a-z0-9_-]{0,47}");
    private static final Pattern IDENTIFIER = Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+");
    private static final Pattern PNG = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,94}\\.png");

    private NavigationData() {}

    public record Page(String id, String title, String background, int canvasWidth, int canvasHeight, int order) {}

    public record Destination(String id, String pageId, String name, String description, String dimension,
                              int x, int y, int z, int arrivalSize, double uiX, double uiY, String item,
                              boolean allowBreak, boolean allowPlace, boolean allowWaterLanding, boolean ignoreFallDamage,
                              boolean allowFlight) {
        public Destination(String id, String pageId, String name, String description, String dimension,
                           int x, int y, int z, int arrivalSize, double uiX, double uiY, String item,
                           boolean allowBreak, boolean allowPlace, boolean allowWaterLanding, boolean ignoreFallDamage) {
            this(id, pageId, name, description, dimension, x, y, z, arrivalSize, uiX, uiY, item,
                    allowBreak, allowPlace, allowWaterLanding, ignoreFallDamage, false);
        }

        public Destination(String id, String pageId, String name, String description, String dimension,
                           int x, int y, int z, int arrivalSize, double uiX, double uiY, String item) {
            this(id, pageId, name, description, dimension, x, y, z, arrivalSize, uiX, uiY, item,
                    false, false, false, false);
        }
    }

    public record Snapshot(long revision, List<Page> pages, List<Destination> destinations) {
        public Snapshot {
            pages = List.copyOf(pages);
            destinations = List.copyOf(destinations);
        }
    }

    public static Snapshot empty() {
        return new Snapshot(0, List.of(new Page("main", "목적지", "", 1920, 1080, 0)), List.of());
    }

    public static boolean validBackground(String name) {
        return name != null && PNG.matcher(name).matches();
    }

    public static void validate(Snapshot snapshot) {
        Objects.requireNonNull(snapshot, "목적지 데이터가 없습니다.");
        require(snapshot.revision() >= 0 && snapshot.revision() < Long.MAX_VALUE, "잘못된 데이터 버전입니다.");
        require(!snapshot.pages().isEmpty() && snapshot.pages().size() <= 32, "페이지는 1~32개여야 합니다.");
        require(snapshot.destinations().size() <= 256, "목적지는 최대 256개입니다.");
        var pages = new HashMap<String, Page>();
        for (Page page : snapshot.pages()) {
            require(matches(KEY, page.id()) && pages.putIfAbsent(page.id(), page) == null, "페이지 ID가 잘못됐거나 중복됩니다.");
            require(text(page.title(), 80, false), "페이지 이름을 확인하세요.");
            require("".equals(page.background()) || validBackground(page.background()), "PNG 파일 이름을 확인하세요.");
            require(page.canvasWidth() > 0 && page.canvasWidth() <= 8192
                    && page.canvasHeight() > 0 && page.canvasHeight() <= 8192, "캔버스 크기를 확인하세요.");
        }
        var ids = new HashSet<String>();
        for (Destination destination : snapshot.destinations()) {
            require(matches(KEY, destination.id()) && ids.add(destination.id()), "목적지 ID가 잘못됐거나 중복됩니다.");
            Page page = pages.get(destination.pageId());
            require(page != null, "목적지가 속한 페이지가 없습니다.");
            require(text(destination.name(), 80, false) && text(destination.description(), 512, true), "목적지 이름과 설명을 확인하세요.");
            require(matches(IDENTIFIER, destination.dimension()) && destination.dimension().length() <= 128
                    && matches(IDENTIFIER, destination.item()) && destination.item().length() <= 128, "차원과 아이템 ID를 확인하세요.");
            require(Math.abs((long) destination.x()) <= 29_999_984 && Math.abs((long) destination.z()) <= 29_999_984
                    && destination.y() >= -2048 && destination.y() <= 2047, "목적지 좌표가 범위를 벗어났습니다.");
            require(destination.arrivalSize() > 0 && destination.arrivalSize() <= MAX_ARRIVAL_SIZE && destination.arrivalSize() % 2 == 1,
                    "안내 허용 범위는 1~31의 홀수여야 합니다.");
            require(between(destination.uiX(), page.canvasWidth()) && between(destination.uiY(), page.canvasHeight()),
                    "아이콘 위치가 캔버스를 벗어났습니다.");
        }
    }

    private static boolean between(double value, int limit) {
        return value >= 0 && value <= limit;
    }

    private static boolean matches(Pattern pattern, String value) {
        return value != null && pattern.matcher(value).matches();
    }

    private static boolean text(String value, int limit, boolean empty) {
        return value != null && value.length() <= limit && (empty || !value.isBlank());
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }
}
