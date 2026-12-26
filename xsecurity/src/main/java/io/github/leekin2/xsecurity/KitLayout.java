package io.github.leekin2.xsecurity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable lock screen kit layout: grid dimensions, vertical offset (0 = auto under clock,
 * 1..900 permille), and optional explicit cell placement (empty map = legacy centered flow).
 * Pure Java with no Android or JSON dependencies so it is fully JVM unit-tested.
 */
public final class KitLayout {
    static final int MAX_Y = 900;
    static final int NO_Y = -1;
    static final int MAX_STYLES = 24;
    static final int MAX_STYLES_LENGTH = 4000;
    static final int MAX_CELLS_LENGTH = 512;
    static final int MAX_KEY_LENGTH = 48;
    private static final int MAX_CELL_INDEX = 8;

    final LockKits.Grid grid;
    final int y;
    final Map<String, Integer> cells;

    KitLayout(LockKits.Grid grid, int y, Map<String, Integer> cells) {
        this.grid = grid != null ? grid : LockKits.Grid.WIDE;
        this.y = clampY(y);
        if (cells == null || cells.isEmpty()) {
            this.cells = Collections.emptyMap();
        } else {
            this.cells = Collections.unmodifiableMap(new LinkedHashMap<>(cells));
        }
    }

    static KitLayout flow(LockKits.Grid grid, int y) {
        return new KitLayout(grid, y, Collections.emptyMap());
    }

    /** Per-clock-style override entry: null grid = follow general grid+cells; NO_Y = follow general y. */
    static final class StyleEntry {
        final LockKits.Grid grid;
        final int y;
        final Map<String, Integer> cells;

        StyleEntry(LockKits.Grid grid, int y, Map<String, Integer> cells) {
            this.grid = grid;
            this.y = (y >= 0 && y <= MAX_Y) ? y : NO_Y;
            if (grid == null || cells == null || cells.isEmpty()) {
                this.cells = Collections.emptyMap();
            } else {
                this.cells = Collections.unmodifiableMap(new LinkedHashMap<>(cells));
            }
        }

        boolean isEmpty() {
            return grid == null && y == NO_Y;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof StyleEntry)) return false;
            StyleEntry other = (StyleEntry) o;
            return grid == other.grid && y == other.y && cells.equals(other.cells);
        }

        @Override
        public int hashCode() {
            return Objects.hash(grid, y, cells);
        }
    }

    static int clampY(int y) {
        return Math.max(0, Math.min(MAX_Y, y));
    }

    static LockKits.Grid parseGrid(String value) {
        if (value == null || value.isEmpty()) return null;
        for (LockKits.Grid g : LockKits.Grid.values()) {
            if (g.name().equals(value)) return g;
        }
        return null;
    }

    static boolean isValidStyleKey(String key) {
        if (key == null || key.isEmpty() || key.length() > MAX_KEY_LENGTH) return false;
        for (int i = 0; i < key.length(); i++) {
            if (!isKeyChar(key.charAt(i))) return false;
        }
        return true;
    }

    private static boolean isKeyChar(char c) {
        return (c >= 'A' && c <= 'Z')
                || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9')
                || c == '_' || c == '.' || c == '-';
    }

    /** Builds a validated style key from ClockBean templateId + style, or null if templateId is empty. */
    static String sanitizeStyleKey(String templateId, int style) {
        if (templateId == null || templateId.isEmpty()) return null;
        String raw = templateId + "_" + style;
        int len = Math.min(raw.length(), MAX_KEY_LENGTH);
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            char c = raw.charAt(i);
            sb.append(isKeyChar(c) ? c : '_');
        }
        String key = sb.toString();
        return isValidStyleKey(key) ? key : null;
    }

    /** Parses "date@0,device@2" into an immutable map; malformed or out-of-range entries are skipped. */
    static Map<String, Integer> readCells(String text) {
        if (text == null || text.isEmpty()) return Collections.emptyMap();
        LinkedHashMap<String, Integer> map = new LinkedHashMap<>();
        int start = 0;
        int len = text.length();
        while (start <= len) {
            int comma = text.indexOf(',', start);
            int end = comma < 0 ? len : comma;
            if (end > start) {
                int at = text.indexOf('@', start);
                int secondAt = at >= 0 ? text.indexOf('@', at + 1) : -1;
                if (at > start && at < end - 1 && (secondAt < 0 || secondAt >= end)) {
                    String id = text.substring(start, at);
                    String num = text.substring(at + 1, end);
                    if (LockKits.known(id)) {
                        Integer cell = parseNonNegativeInt(num);
                        if (cell != null && cell < MAX_CELL_INDEX) {
                            map.put(id, cell);
                        }
                    }
                }
            }
            if (comma < 0) break;
            start = comma + 1;
        }
        return map.isEmpty() ? Collections.emptyMap() : Collections.unmodifiableMap(map);
    }

    /** Serializes cell placements canonically sorted by cell index, then kit ID. */
    static String writeCells(Map<String, Integer> cells) {
        if (cells == null || cells.isEmpty()) return "";
        List<Map.Entry<String, Integer>> entries = new ArrayList<>();
        for (Map.Entry<String, Integer> e : cells.entrySet()) {
            String id = e.getKey();
            Integer c = e.getValue();
            if (id != null && c != null && LockKits.known(id) && c >= 0 && c < MAX_CELL_INDEX) {
                entries.add(e);
            }
        }
        if (entries.isEmpty()) return "";
        entries.sort(Comparator.<Map.Entry<String, Integer>>comparingInt(Map.Entry::getValue)
                .thenComparing(Map.Entry::getKey));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < entries.size(); i++) {
            if (i > 0) sb.append(',');
            Map.Entry<String, Integer> e = entries.get(i);
            sb.append(e.getKey()).append('@').append(e.getValue());
        }
        return sb.toString();
    }

    /** Parses "key|GRID|y|cells;..." preserving insertion order (oldest first, newest last). */
    static Map<String, StyleEntry> readStyles(String text) {
        if (text == null || text.isEmpty()) return Collections.emptyMap();
        LinkedHashMap<String, StyleEntry> map = new LinkedHashMap<>();
        int start = 0;
        int len = text.length();
        while (start <= len) {
            int semi = text.indexOf(';', start);
            int end = semi < 0 ? len : semi;
            if (end > start) {
                parseStyleRecord(text.substring(start, end), map);
            }
            if (semi < 0) break;
            start = semi + 1;
        }
        trimToMaxEntries(map);
        return map.isEmpty() ? Collections.emptyMap() : Collections.unmodifiableMap(map);
    }

    private static void parseStyleRecord(String record, LinkedHashMap<String, StyleEntry> out) {
        int p1 = record.indexOf('|');
        if (p1 <= 0) return;
        int p2 = record.indexOf('|', p1 + 1);
        if (p2 <= p1 + 1) return;
        int p3 = record.indexOf('|', p2 + 1);
        if (p3 <= p2 + 1) return;
        if (record.indexOf('|', p3 + 1) >= 0) return;

        String key = record.substring(0, p1);
        if (!isValidStyleKey(key)) return;

        String gridPart = record.substring(p1 + 1, p2);
        LockKits.Grid g;
        if ("-".equals(gridPart)) {
            g = null;
        } else {
            g = parseGrid(gridPart);
            if (g == null) return;
        }

        String yPart = record.substring(p2 + 1, p3);
        int yVal;
        if ("-".equals(yPart)) {
            yVal = NO_Y;
        } else {
            Integer parsed = parseNonNegativeInt(yPart);
            if (parsed == null || parsed > MAX_Y) return;
            yVal = parsed;
        }

        if (g == null && yVal == NO_Y) return;
        String cellsPart = record.substring(p3 + 1);
        Map<String, Integer> cells = g == null ? Collections.emptyMap() : readCells(cellsPart);
        out.remove(key);
        out.put(key, new StyleEntry(g, yVal, cells));
    }

    /** Serializes style entries, dropping oldest records to enforce MAX_STYLES and MAX_STYLES_LENGTH. */
    static String writeStyles(Map<String, StyleEntry> styles) {
        if (styles == null || styles.isEmpty()) return "";
        List<String> encoded = new ArrayList<>();
        for (Map.Entry<String, StyleEntry> e : styles.entrySet()) {
            String key = e.getKey();
            StyleEntry val = e.getValue();
            if (!isValidStyleKey(key) || val == null || val.isEmpty()) continue;
            String gridStr = val.grid == null ? "-" : val.grid.name();
            String yStr = val.y == NO_Y ? "-" : String.valueOf(val.y);
            String cellsStr = val.grid == null ? "" : writeCells(val.cells);
            String rec = key + "|" + gridStr + "|" + yStr + "|" + cellsStr;
            if (rec.length() <= MAX_STYLES_LENGTH) {
                encoded.add(rec);
            }
        }
        while (encoded.size() > MAX_STYLES) {
            encoded.remove(0);
        }
        int totalLen = 0;
        for (int i = 0; i < encoded.size(); i++) {
            totalLen += encoded.get(i).length() + (i > 0 ? 1 : 0);
        }
        while (totalLen > MAX_STYLES_LENGTH && !encoded.isEmpty()) {
            String removed = encoded.remove(0);
            totalLen -= removed.length() + (encoded.isEmpty() ? 0 : 1);
        }
        if (encoded.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(totalLen);
        for (int i = 0; i < encoded.size(); i++) {
            if (i > 0) sb.append(';');
            sb.append(encoded.get(i));
        }
        return sb.toString();
    }

    /**
     * Reconciles explicit cells against the active kit order and grid.
     * Empty cells stays empty (legacy flow). Unknown/out-of-bounds/overlapping cells are dropped,
     * unplaced kits go into the first free slot (falling back to empty/flow if any kit cannot fit),
     * and leading completely empty rows are shifted up.
     */
    static Map<String, Integer> reconcile(List<String> order, LockKits.Grid grid, Map<String, Integer> cells) {
        if (cells == null || cells.isEmpty() || order == null || order.isEmpty()) {
            return Collections.emptyMap();
        }
        LockKits.Grid g = grid != null ? grid : LockKits.Grid.WIDE;
        int cols = g.columns;
        int maxRows = g.maxRows;
        int total = cols * maxRows;
        boolean[] occ = new boolean[total];
        LinkedHashMap<String, Integer> placed = new LinkedHashMap<>();
        List<String> missing = new ArrayList<>();

        for (String id : order) {
            if (id == null || !LockKits.known(id)) continue;
            int need = LockKits.slots(id);
            Integer c = cells.get(id);
            if (c != null && canPlace(occ, cols, total, c, need)) {
                mark(occ, c, need, true);
                placed.put(id, c);
            } else {
                missing.add(id);
            }
        }

        for (String id : missing) {
            int need = LockKits.slots(id);
            int free = firstFreeCell(occ, cols, maxRows, need);
            if (free < 0) {
                return Collections.emptyMap();
            }
            mark(occ, free, need, true);
            placed.put(id, free);
        }

        if (placed.isEmpty()) return Collections.emptyMap();
        return shiftLeadingEmptyRows(placed, cols);
    }

    /**
     * The clock style whose record a screen follows: the first of {@code keys} that has one. Where
     * the clock style cannot be read at all, the record edited last, which the editor saved for the
     * lock screen in use. Null = the general layout.
     */
    static String recordKey(String stylesText, boolean readable, String... keys) {
        Map<String, StyleEntry> styles = readStyles(stylesText);
        for (String key : keys) {
            if (key != null && styles.containsKey(key)) return key;
        }
        String newest = null;
        if (!readable) for (String key : styles.keySet()) newest = key;
        return newest;
    }

    /** Resolves the effective layout for a clock style key with fallback to general or WIDE flow. */
    static KitLayout resolve(List<String> order, LockKits.Grid generalGrid, int generalY,
            String generalCellsText, String stylesText, String styleKey) {
        LockKits.Grid genGrid = generalGrid != null ? generalGrid : LockKits.Grid.WIDE;
        int genY = clampY(generalY);
        Map<String, Integer> genCells = readCells(generalCellsText);

        StyleEntry entry = null;
        if (isValidStyleKey(styleKey) && stylesText != null && !stylesText.isEmpty()) {
            entry = readStyles(stylesText).get(styleKey);
        }

        int resolvedY = (entry != null && entry.y != NO_Y) ? entry.y : genY;
        LockKits.Grid resolvedGrid;
        Map<String, Integer> resolvedCells;
        if (entry != null && entry.grid != null) {
            resolvedGrid = entry.grid;
            resolvedCells = entry.cells;
        } else {
            resolvedGrid = genGrid;
            resolvedCells = genCells;
        }

        List<String> list = order != null ? order : Collections.emptyList();
        if (!LockKits.fitsGrid(list, resolvedGrid)) {
            if (resolvedGrid != genGrid && LockKits.fitsGrid(list, genGrid)) {
                resolvedGrid = genGrid;
                resolvedCells = genCells;
            } else {
                resolvedGrid = LockKits.Grid.WIDE;
                resolvedCells = Collections.emptyMap();
            }
        }

        Map<String, Integer> reconciled = reconcile(list, resolvedGrid, resolvedCells);
        return new KitLayout(resolvedGrid, resolvedY, reconciled);
    }

    /** Converts legacy centered row flow into explicit cell coordinates. */
    static Map<String, Integer> fromFlow(List<String> order, LockKits.Grid grid) {
        if (order == null || order.isEmpty()) return Collections.emptyMap();
        LockKits.Grid g = grid != null ? grid : LockKits.Grid.WIDE;
        List<List<String>> rows = LockKits.rows(order, g);
        LinkedHashMap<String, Integer> map = new LinkedHashMap<>();
        for (int r = 0; r < rows.size(); r++) {
            List<String> row = rows.get(r);
            int used = 0;
            for (String id : row) used += LockKits.slots(id);
            int col = Math.max(0, (g.columns - used) / 2);
            for (String id : row) {
                map.put(id, r * g.columns + col);
                col += LockKits.slots(id);
            }
        }
        return map.isEmpty() ? Collections.emptyMap() : Collections.unmodifiableMap(map);
    }

    /**
     * Moves one kit to {@code targetCell}, swapping displaced kits into the vacated space (or
     * first free slot if they do not fit there). Returns null if the move cannot be satisfied.
     */
    static Map<String, Integer> move(List<String> order, LockKits.Grid grid, Map<String, Integer> cells,
            String id, int targetCell) {
        if (order == null || order.isEmpty() || id == null || !order.contains(id)) return null;
        LockKits.Grid g = grid != null ? grid : LockKits.Grid.WIDE;
        int cols = g.columns;
        int maxRows = g.maxRows;
        int total = cols * maxRows;
        if (targetCell < 0 || targetCell >= total) return null;

        int need = LockKits.slots(id);
        if (need > cols) return null;

        Map<String, Integer> base = (cells == null || cells.isEmpty())
                ? fromFlow(order, g)
                : reconcile(order, g, cells);
        if (base.isEmpty()) base = fromFlow(order, g);
        Integer oldCellObj = base.get(id);
        if (oldCellObj == null) return null;
        int oldCell = oldCellObj;

        int targetRow = targetCell / cols;
        int targetCol = targetCell % cols;
        if (targetCol + need > cols) targetCol = cols - need;
        int destCell = targetRow * cols + targetCol;
        if (destCell == oldCell) {
            return shiftLeadingEmptyRows(new LinkedHashMap<>(base), cols);
        }

        // Collect kits whose footprint intersects [destCell, destCell + need - 1].
        List<String> displaced = new ArrayList<>();
        for (String other : sorted(order, base)) {
            if (id.equals(other)) continue;
            Integer oc = base.get(other);
            if (oc == null) continue;
            int oNeed = LockKits.slots(other);
            if (spansOverlap(destCell, need, oc, oNeed)) {
                displaced.add(other);
            }
        }

        LinkedHashMap<String, Integer> next = new LinkedHashMap<>(base);
        for (String d : displaced) next.remove(d);
        next.put(id, destCell);

        boolean[] occ = new boolean[total];
        for (Map.Entry<String, Integer> e : next.entrySet()) {
            mark(occ, e.getValue(), LockKits.slots(e.getKey()), true);
        }

        for (String d : displaced) {
            int dNeed = LockKits.slots(d);
            int spot = findSpotInRange(occ, cols, total, oldCell, oldCell + need - 1, dNeed);
            if (spot < 0) {
                spot = firstFreeCell(occ, cols, maxRows, dNeed);
            }
            if (spot < 0) return null;
            mark(occ, spot, dNeed, true);
            next.put(d, spot);
        }

        return shiftLeadingEmptyRows(next, cols);
    }

    /** Preserves explicit cells across a grid resize only when column count matches and all fit. */
    static Map<String, Integer> remap(LockKits.Grid oldGrid, LockKits.Grid newGrid, Map<String, Integer> cells) {
        if (oldGrid == null || newGrid == null || cells == null || cells.isEmpty()) {
            return Collections.emptyMap();
        }
        if (oldGrid.columns != newGrid.columns) return Collections.emptyMap();
        int cols = newGrid.columns;
        int total = cols * newGrid.maxRows;
        for (Map.Entry<String, Integer> e : cells.entrySet()) {
            String id = e.getKey();
            Integer c = e.getValue();
            if (id == null || c == null || c < 0 || c >= total) return Collections.emptyMap();
            if ((c % cols) + LockKits.slots(id) > cols) return Collections.emptyMap();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(cells));
    }

    /** Computes the target grid for a corner-resize drag delta measured in cell steps. */
    static LockKits.Grid resizeTarget(LockKits.Grid startGrid, float dxCells, float dyCells) {
        LockKits.Grid start = startGrid != null ? startGrid : LockKits.Grid.WIDE;
        int cols = start.columns;
        int rows = start.maxRows;
        if (cols == 2 && dxCells >= 0.75f) {
            cols = 4;
        } else if (cols == 4 && dxCells <= -0.75f) {
            cols = 2;
        }
        if (rows == 2 && dyCells <= -0.5f) {
            rows = 1;
        } else if (rows == 1 && dyCells >= 0.5f) {
            rows = 2;
        }
        if (cols == 2) return LockKits.Grid.COMPACT;
        return rows == 1 ? LockKits.Grid.STRIP : LockKits.Grid.WIDE;
    }

    /** Returns {@code order} sorted by cell index when explicit cells exist, else a copy as-is. */
    static List<String> sorted(List<String> order, Map<String, Integer> cells) {
        if (order == null || order.isEmpty()) return Collections.emptyList();
        List<String> copy = new ArrayList<>(order);
        if (cells == null || cells.isEmpty()) return copy;
        copy.sort((a, b) -> {
            Integer ca = cells.get(a);
            Integer cb = cells.get(b);
            int ia = ca != null ? ca : Integer.MAX_VALUE;
            int ib = cb != null ? cb : Integer.MAX_VALUE;
            return Integer.compare(ia, ib);
        });
        return copy;
    }

    /**
     * Updates or inserts a style record and moves it to the end (most recent).
     * Passing {@code y == null} keeps the record's previous y (or NO_Y if new).
     * Passing {@code grid == null} keeps the record's previous grid+cells (or null if new).
     */
    static String putStyle(String stylesText, String key, LockKits.Grid grid, Integer y,
            Map<String, Integer> cells) {
        if (!isValidStyleKey(key)) return stylesText == null ? "" : stylesText;
        LinkedHashMap<String, StyleEntry> map = new LinkedHashMap<>(readStyles(stylesText));
        StyleEntry prev = map.remove(key);
        LockKits.Grid nextGrid = grid != null ? grid : (prev != null ? prev.grid : null);
        Map<String, Integer> nextCells = grid != null
                ? (cells == null ? Collections.emptyMap() : cells)
                : (prev != null ? prev.cells : Collections.emptyMap());
        int nextY = y != null ? clampY(y) : (prev != null ? prev.y : NO_Y);
        StyleEntry entry = new StyleEntry(nextGrid, nextY, nextCells);
        if (!entry.isEmpty()) {
            map.put(key, entry);
        }
        return writeStyles(map);
    }

    /**
     * Clears the y field and/or grid+cells field across all style records; entries where both
     * become unset are removed.
     */
    public static String clearStyles(String stylesText, boolean clearY, boolean clearGrid) {
        if (stylesText == null || stylesText.isEmpty()) return "";
        if (!clearY && !clearGrid) return stylesText;
        Map<String, StyleEntry> existing = readStyles(stylesText);
        if (existing.isEmpty()) return "";
        LinkedHashMap<String, StyleEntry> next = new LinkedHashMap<>();
        for (Map.Entry<String, StyleEntry> e : existing.entrySet()) {
            StyleEntry cur = e.getValue();
            LockKits.Grid g = clearGrid ? null : cur.grid;
            Map<String, Integer> c = clearGrid ? Collections.emptyMap() : cur.cells;
            int yVal = clearY ? NO_Y : cur.y;
            StyleEntry updated = new StyleEntry(g, yVal, c);
            if (!updated.isEmpty()) {
                next.put(e.getKey(), updated);
            }
        }
        return writeStyles(next);
    }

    private static boolean canPlace(boolean[] occ, int cols, int total, int cell, int need) {
        if (cell < 0 || cell + need > total) return false;
        if ((cell % cols) + need > cols) return false;
        for (int i = 0; i < need; i++) {
            if (occ[cell + i]) return false;
        }
        return true;
    }

    private static void mark(boolean[] occ, int cell, int need, boolean used) {
        for (int i = 0; i < need; i++) {
            occ[cell + i] = used;
        }
    }

    private static int firstFreeCell(boolean[] occ, int cols, int maxRows, int need) {
        int total = cols * maxRows;
        for (int r = 0; r < maxRows; r++) {
            int rowStart = r * cols;
            for (int c = 0; c <= cols - need; c++) {
                int idx = rowStart + c;
                if (canPlace(occ, cols, total, idx, need)) return idx;
            }
        }
        return -1;
    }

    private static int findSpotInRange(boolean[] occ, int cols, int total, int startCell, int endCell, int need) {
        for (int c = startCell; c <= endCell; c++) {
            if (canPlace(occ, cols, total, c, need)) return c;
        }
        return -1;
    }

    private static boolean spansOverlap(int aStart, int aLen, int bStart, int bLen) {
        return aStart < bStart + bLen && bStart < aStart + aLen;
    }

    private static Map<String, Integer> shiftLeadingEmptyRows(LinkedHashMap<String, Integer> placed, int cols) {
        int minRow = Integer.MAX_VALUE;
        for (int cell : placed.values()) {
            minRow = Math.min(minRow, cell / cols);
        }
        if (minRow > 0 && minRow < Integer.MAX_VALUE) {
            int shift = minRow * cols;
            LinkedHashMap<String, Integer> shifted = new LinkedHashMap<>(placed.size());
            for (Map.Entry<String, Integer> e : placed.entrySet()) {
                shifted.put(e.getKey(), e.getValue() - shift);
            }
            return Collections.unmodifiableMap(shifted);
        }
        return Collections.unmodifiableMap(placed);
    }

    private static void trimToMaxEntries(LinkedHashMap<String, StyleEntry> map) {
        while (map.size() > MAX_STYLES) {
            String oldest = map.keySet().iterator().next();
            map.remove(oldest);
        }
    }

    private static Integer parseNonNegativeInt(String s) {
        if (s == null || s.isEmpty() || s.length() > 9) return null;
        int value = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch < '0' || ch > '9') return null;
            value = value * 10 + (ch - '0');
        }
        return value;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof KitLayout)) return false;
        KitLayout other = (KitLayout) o;
        return grid == other.grid && y == other.y && cells.equals(other.cells);
    }

    @Override
    public int hashCode() {
        return Objects.hash(grid, y, cells);
    }

    @Override
    public String toString() {
        return "KitLayout{grid=" + grid + ", y=" + y + ", cells=" + writeCells(cells) + "}";
    }
}
