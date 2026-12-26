package io.github.leekin2.xsecurity;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.SharedPreferences;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.Test;

/** Unit tests for KitLayout parsing, serialization, reconciliation, move, resize, and per-style resolution. */
public final class KitLayoutTest {

    @Test
    public void cellsRoundTripAndMalformedEntriesAreSkipped() {
        Map<String, Integer> cells = new LinkedHashMap<>();
        cells.put(LockKits.DEVICE, 2);
        cells.put(LockKits.DATE, 0);
        String encoded = KitLayout.writeCells(cells);
        assertEquals("date@0,device@2", encoded);
        assertEquals(cells, KitLayout.readCells(encoded));

        assertTrue(KitLayout.readCells(null).isEmpty());
        assertTrue(KitLayout.readCells("").isEmpty());
        assertEquals("", KitLayout.writeCells(Collections.emptyMap()));

        // Unknown IDs, negative/out-of-range indices, missing '@', extra '@' are silently ignored.
        Map<String, Integer> dirty = KitLayout.readCells(
                "unknown@0,date@-1,temp@8,alarm@abc,battery,date@1@2,steps@3,,uv@5");
        assertEquals(2, dirty.size());
        assertEquals(Integer.valueOf(3), dirty.get(LockKits.STEPS));
        assertEquals(Integer.valueOf(5), dirty.get(LockKits.UV));
    }

    @Test
    public void stylesRoundTripMalformedRecordsAnd24Cap() {
        String s = "";
        s = KitLayout.putStyle(s, "classic_1", LockKits.Grid.COMPACT, 320,
                Map.of(LockKits.DATE, 0, LockKits.TEMP, 3));
        s = KitLayout.putStyle(s, "magazine_2", LockKits.Grid.STRIP, null,
                Map.of(LockKits.ALARM, 1));
        s = KitLayout.putStyle(s, "minimal_0", null, 500, null);

        Map<String, KitLayout.StyleEntry> parsed = KitLayout.readStyles(s);
        assertEquals(3, parsed.size());
        assertEquals(LockKits.Grid.COMPACT, parsed.get("classic_1").grid);
        assertEquals(320, parsed.get("classic_1").y);
        assertEquals(Integer.valueOf(3), parsed.get("classic_1").cells.get(LockKits.TEMP));

        assertEquals(LockKits.Grid.STRIP, parsed.get("magazine_2").grid);
        assertEquals(KitLayout.NO_Y, parsed.get("magazine_2").y);
        assertEquals(Integer.valueOf(1), parsed.get("magazine_2").cells.get(LockKits.ALARM));

        assertNull(parsed.get("minimal_0").grid);
        assertEquals(500, parsed.get("minimal_0").y);
        assertTrue(parsed.get("minimal_0").cells.isEmpty());

        assertEquals(parsed, KitLayout.readStyles(KitLayout.writeStyles(parsed)));

        // Malformed records are skipped without affecting valid ones.
        String corrupted = "bad key|WIDE|100|date@0;"
                + "badgrid|UNKNOWN|100|date@0;"
                + "bady|WIDE|999|date@0;"
                + "bothdash|-|-|date@0;"
                + "too_few|WIDE|100;"
                + "too_many|WIDE|100|date@0|extra;"
                + "ok_style|WIDE|250|date@0,bad@99";
        Map<String, KitLayout.StyleEntry> cleaned = KitLayout.readStyles(corrupted);
        assertEquals(1, cleaned.size());
        assertTrue(cleaned.containsKey("ok_style"));
        assertEquals(250, cleaned.get("ok_style").y);
        assertEquals(Map.of(LockKits.DATE, 0), cleaned.get("ok_style").cells);

        // 24-entry cap drops oldest; updating an existing entry moves it to the end.
        String many = "";
        for (int i = 0; i < 24; i++) {
            many = KitLayout.putStyle(many, "style_" + i, LockKits.Grid.WIDE, 100 + i, Collections.emptyMap());
        }
        // Touch style_0 so style_1 becomes the oldest.
        many = KitLayout.putStyle(many, "style_0", LockKits.Grid.STRIP, null, Collections.emptyMap());
        many = KitLayout.putStyle(many, "style_24", LockKits.Grid.COMPACT, 200, Collections.emptyMap());
        Map<String, KitLayout.StyleEntry> capped = KitLayout.readStyles(many);
        assertEquals(KitLayout.MAX_STYLES, capped.size());
        assertFalse("Oldest untouched style_1 should be evicted", capped.containsKey("style_1"));
        assertTrue("Updated style_0 should survive eviction", capped.containsKey("style_0"));
        assertEquals(100, capped.get("style_0").y);
        assertEquals(LockKits.Grid.STRIP, capped.get("style_0").grid);
        assertTrue(capped.containsKey("style_24"));

        // Sanitizer replaces illegal characters and truncates to 48 chars.
        assertNull(KitLayout.sanitizeStyleKey(null, 0));
        assertNull(KitLayout.sanitizeStyleKey("", 1));
        assertEquals("a_b_c_3", KitLayout.sanitizeStyleKey("a b/c", 3));
        String longKey = KitLayout.sanitizeStyleKey("x".repeat(60), 7);
        assertNotNull(longKey);
        assertEquals(48, longKey.length());
        assertTrue(KitLayout.isValidStyleKey(longKey));
    }

    @Test
    public void resolvePrioritiesFallbackAndLegacyFlowUnchanged() {
        List<String> four = Arrays.asList(LockKits.DATE, LockKits.TEMP, LockKits.ALARM, LockKits.BATTERY);

        // With empty cells and styles, resolve produces legacy flow identically.
        KitLayout legacy = KitLayout.resolve(four, LockKits.Grid.WIDE, 220, "", "", "classic_0");
        assertEquals(LockKits.Grid.WIDE, legacy.grid);
        assertEquals(220, legacy.y);
        assertTrue(legacy.cells.isEmpty());

        // Style overrides grid+cells while inheriting general y.
        String styles = KitLayout.putStyle("", "s1", LockKits.Grid.COMPACT, null,
                Map.of(LockKits.DATE, 0, LockKits.TEMP, 1, LockKits.ALARM, 2, LockKits.BATTERY, 3));
        KitLayout r1 = KitLayout.resolve(four, LockKits.Grid.WIDE, 220, "", styles, "s1");
        assertEquals(LockKits.Grid.COMPACT, r1.grid);
        assertEquals(220, r1.y);
        assertEquals(Integer.valueOf(3), r1.cells.get(LockKits.BATTERY));

        // Style overrides only y while inheriting general grid+cells.
        styles = KitLayout.putStyle(styles, "s2", null, 410, null);
        KitLayout r2 = KitLayout.resolve(four, LockKits.Grid.STRIP, 220, "date@0,temp@1,alarm@2,battery@3", styles, "s2");
        assertEquals(LockKits.Grid.STRIP, r2.grid);
        assertEquals(410, r2.y);
        assertEquals(Integer.valueOf(2), r2.cells.get(LockKits.ALARM));

        // Style grid too small for 6 kits -> falls back to general grid first, then WIDE flow.
        List<String> six = Arrays.asList(
                LockKits.DATE, LockKits.TEMP, LockKits.ALARM, LockKits.BATTERY, LockKits.UV, LockKits.AQI);
        KitLayout fallbackToGeneral = KitLayout.resolve(six, LockKits.Grid.WIDE, 150, "", styles, "s1");
        assertEquals(LockKits.Grid.WIDE, fallbackToGeneral.grid);
        assertEquals(150, fallbackToGeneral.y);
        assertTrue(fallbackToGeneral.cells.isEmpty());

        // Neither style grid (COMPACT) nor general grid (STRIP) fits 6 kits -> WIDE + flow.
        KitLayout fallbackToWide = KitLayout.resolve(six, LockKits.Grid.STRIP, 150, "date@0", styles, "s1");
        assertEquals(LockKits.Grid.WIDE, fallbackToWide.grid);
        assertTrue(fallbackToWide.cells.isEmpty());
    }

    @Test
    public void reconcileHandlesAdditionsRemovalsCollisionsAndLeadingEmptyRow() {
        // Empty cells stays empty (legacy flow preserved).
        List<String> order = Arrays.asList(LockKits.DATE, LockKits.TEMP);
        assertTrue(KitLayout.reconcile(order, LockKits.Grid.WIDE, Collections.emptyMap()).isEmpty());

        // Removed kit is dropped; added kit takes first free slot.
        Map<String, Integer> initial = new LinkedHashMap<>();
        initial.put(LockKits.DATE, 1);
        initial.put(LockKits.STEPS, 2); // removed from order
        List<String> updated = Arrays.asList(LockKits.DATE, LockKits.TEMP);
        Map<String, Integer> rec = KitLayout.reconcile(updated, LockKits.Grid.WIDE, initial);
        assertEquals(Integer.valueOf(1), rec.get(LockKits.DATE));
        assertEquals(Integer.valueOf(0), rec.get(LockKits.TEMP));
        assertFalse(rec.containsKey(LockKits.STEPS));

        // Leading completely empty row shifts up while keeping columns.
        Map<String, Integer> row1Only = Map.of(LockKits.DATE, 5, LockKits.TEMP, 7);
        Map<String, Integer> shifted = KitLayout.reconcile(order, LockKits.Grid.WIDE, row1Only);
        assertEquals(Integer.valueOf(1), shifted.get(LockKits.DATE));
        assertEquals(Integer.valueOf(3), shifted.get(LockKits.TEMP));

        // Fragmented 4x1 row cannot fit a newly added wide kit -> falls back to empty (flow).
        List<String> withWide = Arrays.asList(LockKits.DATE, LockKits.TEMP, LockKits.DEVICE);
        Map<String, Integer> fragmented = Map.of(LockKits.DATE, 0, LockKits.TEMP, 2);
        assertTrue(KitLayout.reconcile(withWide, LockKits.Grid.STRIP, fragmented).isEmpty());
    }

    @Test
    public void moveCoversEmptySwapWideAndImpossibleCases() {
        // 1. Move to empty cell (from flow -> initializes cells via fromFlow).
        List<String> two = Arrays.asList(LockKits.DATE, LockKits.TEMP);
        // Flow on WIDE 4x2 centers two 1-slot kits at columns 1 and 2 -> cells 1, 2.
        Map<String, Integer> flow = KitLayout.fromFlow(two, LockKits.Grid.WIDE);
        assertEquals(Map.of(LockKits.DATE, 1, LockKits.TEMP, 2), flow);

        Map<String, Integer> toEmpty = KitLayout.move(two, LockKits.Grid.WIDE, Collections.emptyMap(), LockKits.DATE, 0);
        assertNotNull(toEmpty);
        assertEquals(Integer.valueOf(0), toEmpty.get(LockKits.DATE));
        assertEquals(Integer.valueOf(2), toEmpty.get(LockKits.TEMP));

        // 2. 1 <-> 1 swap.
        Map<String, Integer> swap11 = KitLayout.move(two, LockKits.Grid.WIDE, toEmpty, LockKits.DATE, 2);
        assertNotNull(swap11);
        assertEquals(Integer.valueOf(2), swap11.get(LockKits.DATE));
        assertEquals(Integer.valueOf(0), swap11.get(LockKits.TEMP));

        // 3. Wide kit swapped with two single kits.
        List<String> wideAndTwo = Arrays.asList(LockKits.DEVICE, LockKits.DATE, LockKits.TEMP);
        Map<String, Integer> startWide = Map.of(LockKits.DEVICE, 0, LockKits.DATE, 2, LockKits.TEMP, 3);
        Map<String, Integer> swappedWide = KitLayout.move(wideAndTwo, LockKits.Grid.STRIP, startWide, LockKits.DEVICE, 2);
        assertNotNull(swappedWide);
        assertEquals(Integer.valueOf(2), swappedWide.get(LockKits.DEVICE));
        assertEquals(Integer.valueOf(0), swappedWide.get(LockKits.DATE));
        assertEquals(Integer.valueOf(1), swappedWide.get(LockKits.TEMP));

        // 4. Wide kit dropped at row end (col 3) shifts left to col 2.
        Map<String, Integer> endShift = KitLayout.move(wideAndTwo, LockKits.Grid.STRIP, startWide, LockKits.DEVICE, 3);
        assertNotNull(endShift);
        assertEquals(Integer.valueOf(2), endShift.get(LockKits.DEVICE));
        assertEquals(Integer.valueOf(0), endShift.get(LockKits.DATE));
        assertEquals(Integer.valueOf(1), endShift.get(LockKits.TEMP));

        // 5. Impossible move: full STRIP [date@0, temp@1, device@2..3], moving date@0 to cell 2 leaves
        // cells 0 and 3 free (non-contiguous) so wide device cannot fit anywhere -> returns null.
        Map<String, Integer> fullStrip = Map.of(LockKits.DATE, 0, LockKits.TEMP, 1, LockKits.DEVICE, 2);
        assertNull(KitLayout.move(wideAndTwo, LockKits.Grid.STRIP, fullStrip, LockKits.DATE, 2));
    }

    @Test
    public void resizeTargetRemapSortedAndClearStyles() {
        // Resize target table.
        assertEquals(LockKits.Grid.WIDE, KitLayout.resizeTarget(LockKits.Grid.WIDE, 0f, 0f));
        assertEquals(LockKits.Grid.COMPACT, KitLayout.resizeTarget(LockKits.Grid.WIDE, -0.75f, 0f));
        assertEquals(LockKits.Grid.STRIP, KitLayout.resizeTarget(LockKits.Grid.WIDE, 0f, -0.5f));
        assertEquals(LockKits.Grid.COMPACT, KitLayout.resizeTarget(LockKits.Grid.WIDE, -0.8f, -0.6f));

        assertEquals(LockKits.Grid.STRIP, KitLayout.resizeTarget(LockKits.Grid.STRIP, 0f, 0.49f));
        assertEquals(LockKits.Grid.WIDE, KitLayout.resizeTarget(LockKits.Grid.STRIP, 0f, 0.5f));
        assertEquals(LockKits.Grid.COMPACT, KitLayout.resizeTarget(LockKits.Grid.STRIP, -0.75f, 0f));

        assertEquals(LockKits.Grid.COMPACT, KitLayout.resizeTarget(LockKits.Grid.COMPACT, 0.74f, 0f));
        assertEquals(LockKits.Grid.WIDE, KitLayout.resizeTarget(LockKits.Grid.COMPACT, 0.75f, 0f));
        assertEquals(LockKits.Grid.STRIP, KitLayout.resizeTarget(LockKits.Grid.COMPACT, 0.75f, -0.5f));
        assertEquals(LockKits.Grid.COMPACT, KitLayout.resizeTarget(LockKits.Grid.COMPACT, 0f, -0.8f));

        // Remap keeps cells when columns match and all cells fit, clears otherwise.
        Map<String, Integer> topRow = Map.of(LockKits.DATE, 0, LockKits.TEMP, 3);
        assertEquals(topRow, KitLayout.remap(LockKits.Grid.WIDE, LockKits.Grid.STRIP, topRow));
        assertTrue(KitLayout.remap(LockKits.Grid.WIDE, LockKits.Grid.COMPACT, topRow).isEmpty());
        Map<String, Integer> twoRows = Map.of(LockKits.DATE, 0, LockKits.TEMP, 5);
        assertTrue(KitLayout.remap(LockKits.Grid.WIDE, LockKits.Grid.STRIP, twoRows).isEmpty());

        // Sorted orders by cell index, keeps original order when cells empty.
        List<String> list = Arrays.asList(LockKits.TEMP, LockKits.DATE, LockKits.ALARM);
        assertEquals(list, KitLayout.sorted(list, Collections.emptyMap()));
        assertEquals(Arrays.asList(LockKits.ALARM, LockKits.DATE, LockKits.TEMP),
                KitLayout.sorted(list, Map.of(LockKits.ALARM, 0, LockKits.DATE, 2, LockKits.TEMP, 5)));

        // clearStyles clears requested field and drops entries where both become unset.
        String styles = "";
        styles = KitLayout.putStyle(styles, "both", LockKits.Grid.COMPACT, 300, Map.of(LockKits.DATE, 0));
        styles = KitLayout.putStyle(styles, "y_only", null, 450, null);
        styles = KitLayout.putStyle(styles, "g_only", LockKits.Grid.STRIP, null, Map.of(LockKits.TEMP, 1));

        String clearedY = KitLayout.clearStyles(styles, true, false);
        Map<String, KitLayout.StyleEntry> afterY = KitLayout.readStyles(clearedY);
        assertEquals(2, afterY.size());
        assertFalse(afterY.containsKey("y_only"));
        assertEquals(KitLayout.NO_Y, afterY.get("both").y);
        assertEquals(LockKits.Grid.COMPACT, afterY.get("both").grid);
        assertEquals(LockKits.Grid.STRIP, afterY.get("g_only").grid);

        String clearedGrid = KitLayout.clearStyles(styles, false, true);
        Map<String, KitLayout.StyleEntry> afterGrid = KitLayout.readStyles(clearedGrid);
        assertEquals(2, afterGrid.size());
        assertFalse(afterGrid.containsKey("g_only"));
        assertNull(afterGrid.get("both").grid);
        assertTrue(afterGrid.get("both").cells.isEmpty());
        assertEquals(300, afterGrid.get("both").y);
        assertEquals(450, afterGrid.get("y_only").y);

        assertEquals("", KitLayout.clearStyles(styles, true, true));
    }

    @Test
    public void recordKeyFollowsTheShownStyleThenTheLockScreensAndTheNewestWhenUnreadable() {
        String styles = "classic_1|WIDE|0|;rhombus_2|STRIP|400|";
        assertEquals("rhombus_2", KitLayout.recordKey(styles, true, "rhombus_2", "classic_1"));
        // An AOD clock without a record of its own goes by the lock screen's.
        assertEquals("classic_1", KitLayout.recordKey(styles, true, "doodle_3", "classic_1"));
        assertEquals("classic_1", KitLayout.recordKey(styles, true, null, "classic_1"));
        // A style that can be read but was never edited keeps the general layout.
        assertNull(KitLayout.recordKey(styles, true, "doodle_3", "doodle_3"));
        // No clock style can be read here: the record edited last.
        assertEquals("rhombus_2", KitLayout.recordKey(styles, false, null, null));
        assertNull(KitLayout.recordKey("", false, null, null));
    }

    @Test
    public void kitsProviderSavesPerStyleWithoutClobberingGeneralAndEnforcesLimits() {
        InMemoryPrefs prefs = new InMemoryPrefs();
        prefs.edit()
                .putString(Features.AOD_KITS_GRID, "WIDE")
                .putInt(Features.AOD_KITS_Y, 180)
                .putString(Features.AOD_KITS_CELLS, "date@0,temp@1")
                .putStringSet(Features.AOD_KIT_LIST, LockKits.encode(Arrays.asList(LockKits.DATE, LockKits.TEMP)))
                .commit();

        // Save per-style layout with explicit y: general grid/y/cells stay untouched.
        KitsProvider.SaveResult r1 = KitsProvider.saveToPrefs(
                prefs, "date,temp", 420, true, "COMPACT", true, "classic_1", true, "date@0,temp@3");
        assertTrue(r1.saved);
        assertNotNull(r1.styles);
        assertEquals("WIDE", prefs.getString(Features.AOD_KITS_GRID, null));
        assertEquals(180, prefs.getInt(Features.AOD_KITS_Y, -1));
        assertEquals("date@0,temp@1", prefs.getString(Features.AOD_KITS_CELLS, null));

        // Follow-up per-style save without y preserves that style's stored y (420).
        KitsProvider.SaveResult r2 = KitsProvider.saveToPrefs(
                prefs, "date,temp", -1, true, "STRIP", true, "classic_1", true, "date@1,temp@3");
        assertTrue(r2.saved);
        KitLayout.StyleEntry entry = KitLayout.readStyles(r2.styles).get("classic_1");
        assertNotNull(entry);
        assertEquals(LockKits.Grid.STRIP, entry.grid);
        assertEquals(420, entry.y);
        assertEquals(Integer.valueOf(3), entry.cells.get(LockKits.TEMP));

        // LOAD exposes cells and styles alongside existing fields.
        KitsProvider.LoadData loaded = KitsProvider.loadFromPrefs(prefs);
        assertEquals("date@0,temp@1", loaded.cells);
        assertEquals(r2.styles, loaded.styles);
        assertEquals("WIDE", loaded.grid);
        assertEquals(180, loaded.y);

        // Invalid style key, oversized cells, or non-fitting grid are rejected.
        assertFalse(KitsProvider.saveToPrefs(prefs, "date,temp", -1, true, "WIDE", true, "bad key!", true, "").saved);
        assertFalse(KitsProvider.saveToPrefs(prefs, "date,temp", -1, true, "WIDE", false, null, true, "a".repeat(513)).saved);
        assertFalse(KitsProvider.saveToPrefs(
                prefs, "date,temp,alarm,battery,uv", -1, true, "COMPACT", true, "classic_1", true, "").saved);

        // All styles share one list: once it outgrows the general layout, that one becomes the largest.
        prefs.edit().putString(Features.AOD_KITS_GRID, "COMPACT").commit();
        assertTrue(KitsProvider.saveToPrefs(
                prefs, "date,temp", -1, true, "WIDE", true, "classic_1", true, "").saved);
        assertEquals("COMPACT", prefs.getString(Features.AOD_KITS_GRID, null));
        assertTrue(KitsProvider.saveToPrefs(
                prefs, "date,temp,alarm,battery,uv", -1, true, "WIDE", true, "classic_1", true, "").saved);
        assertEquals("WIDE", prefs.getString(Features.AOD_KITS_GRID, null));
    }

    private static final class InMemoryPrefs implements SharedPreferences {
        private final Map<String, Object> data = new LinkedHashMap<>();

        @Override public Map<String, ?> getAll() { return new LinkedHashMap<>(data); }
        @Override public String getString(String key, String defValue) {
            Object v = data.get(key);
            return v instanceof String ? (String) v : defValue;
        }
        @SuppressWarnings("unchecked")
        @Override public Set<String> getStringSet(String key, Set<String> defValues) {
            Object v = data.get(key);
            return v instanceof Set<?> ? new HashSet<>((Set<String>) v) : defValues;
        }
        @Override public int getInt(String key, int defValue) {
            Object v = data.get(key);
            return v instanceof Integer ? (Integer) v : defValue;
        }
        @Override public long getLong(String key, long defValue) {
            Object v = data.get(key);
            return v instanceof Long ? (Long) v : defValue;
        }
        @Override public float getFloat(String key, float defValue) {
            Object v = data.get(key);
            return v instanceof Float ? (Float) v : defValue;
        }
        @Override public boolean getBoolean(String key, boolean defValue) {
            Object v = data.get(key);
            return v instanceof Boolean ? (Boolean) v : defValue;
        }
        @Override public boolean contains(String key) { return data.containsKey(key); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { }
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { }

        @Override
        public Editor edit() {
            return new Editor() {
                private final Map<String, Object> updates = new LinkedHashMap<>();
                private final Set<String> removals = new HashSet<>();
                private boolean clear;

                @Override public Editor putString(String k, String v) { updates.put(k, v); return this; }
                @Override public Editor putStringSet(String k, Set<String> v) {
                    updates.put(k, v == null ? null : new HashSet<>(v));
                    return this;
                }
                @Override public Editor putInt(String k, int v) { updates.put(k, v); return this; }
                @Override public Editor putLong(String k, long v) { updates.put(k, v); return this; }
                @Override public Editor putFloat(String k, float v) { updates.put(k, v); return this; }
                @Override public Editor putBoolean(String k, boolean v) { updates.put(k, v); return this; }
                @Override public Editor remove(String k) { removals.add(k); return this; }
                @Override public Editor clear() { clear = true; updates.clear(); removals.clear(); return this; }
                @Override public void apply() { commit(); }
                @Override public boolean commit() {
                    if (clear) data.clear();
                    for (String r : removals) data.remove(r);
                    for (Map.Entry<String, Object> e : updates.entrySet()) {
                        if (e.getValue() == null) data.remove(e.getKey());
                        else data.put(e.getKey(), e.getValue());
                    }
                    return true;
                }
            };
        }
    }
}
