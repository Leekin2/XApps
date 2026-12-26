package io.github.leekin2.xsecurity;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import io.github.leekin2.xapps.common.RootShell;
import io.github.libxposed.service.XposedService;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * "Lock screen kits" editor: the chosen kits on a lock-screen-like preview, each with a remove
 * badge (tap a kit to move it one place earlier), and the "Add kit" grid below. Opened from the
 * XAod panel and from the lock screen editor; choices go to XAod's settings at once.
 */
public final class KitsActivity extends Activity {
    private static final int BG_COLOR = 0xFF111114;
    private static final long RESTART_TIMEOUT_SEC = 10L;
    private static final int MAX_SHELL_OUTPUT = 4096;

    private SharedPreferences prefs;
    private List<String> order = new ArrayList<>();
    private LinearLayout rootView, preview, grid;
    private TextView slots, layoutLabel, positionLabel;
    private SeekBar positionBar;
    private int currentY;
    private TextView[] shapeOptions;
    private final List<View> gridCells = new ArrayList<>();
    private final List<String> gridIds = new ArrayList<>();
    private final Map<String, Switch> toggles = new LinkedHashMap<>();
    private Runnable serviceWaiter;
    private boolean syncingUi;
    private boolean resumedOnce;
    private float dp;
    private final ExecutorService prefWorker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "XSecurity-kits-prefs");
        t.setDaemon(true);
        return t;
    });

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        dp = getResources().getDisplayMetrics().density;
        prefs = readRemotePreferences();
        order = LockKits.filterSupported(this, LockKits.stored(prefs));
        if (prefs != null) {
            LockKits.grid = LockKits.Grid.read(prefs.getString(Features.AOD_KITS_GRID, null));
            LockKits.square = prefs.getBoolean(Features.AOD_KITS_SQUARE, false);
        }
        String[] t = texts();

        LinearLayout root = new LinearLayout(this);
        rootView = root;
        root.setOrientation(LinearLayout.VERTICAL);
        final int pad = px(18);
        root.setPadding(pad, pad, pad, pad);

        root.addView(label(t[0], 26, true, 0xFFFFFFFF));
        TextView summary = label(t[1], 13, false, 0xB3FFFFFF);
        summary.setPadding(0, px(6), 0, px(14));
        root.addView(summary);
        if (prefs == null) {
            TextView none = label(t[12], 13, false, 0xFFFF8A80);
            none.setPadding(0, 0, 0, px(12));
            root.addView(none);
            // Opened from Settings, the process just started and LSPosed binds a moment later:
            // reopen once as soon as the settings really open (at most 5 s of tries).
            int[] tries = {0};
            serviceWaiter = () -> {
                if (isFinishing() || isDestroyed()) return;
                if (readRemotePreferences() != null) {
                    recreate();
                } else if (++tries[0] < 20 && rootView != null) {
                    rootView.postDelayed(serviceWaiter, 250);
                }
            };
            root.postDelayed(serviceWaiter, 250);
        }

        // The feature's own switch, so this page works also when opened from HyperOS Settings.
        String[] m = master();
        root.addView(toggle(m[0], m[1], Features.AOD_KITS));
        TextView hint = label(m[2], 12, false, 0x99FFFFFF);
        hint.setPadding(0, 0, 0, px(6));
        root.addView(hint);
        Button restart = new Button(this);
        restart.setText(m[3]);
        restart.setAllCaps(false);
        restart.setOnClickListener(v -> restartSystemUi(restart, m[4]));
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rp.bottomMargin = px(14);
        root.addView(restart, rp);

        // A lock-screen-like card behind the kits, so the glass looks as it will on the phone.
        FrameLayout card = new FrameLayout(this);
        GradientDrawable wall = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[] {0xFFE8774A, 0xFFB8336A, 0xFF4B2C7A});
        wall.setCornerRadius(px(26));
        card.setBackground(wall);
        card.setPadding(px(10), px(22), px(10), px(22));
        preview = new LinearLayout(this);
        preview.setOrientation(LinearLayout.VERTICAL);
        preview.setGravity(Gravity.CENTER_HORIZONTAL);
        card.addView(preview, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        root.addView(card, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        slots = label("", 12, false, 0xB3FFFFFF);
        slots.setPadding(0, px(10), 0, px(18));
        root.addView(slots);

        root.addView(label(t[2], 18, true, 0xFFFFFFFF));
        grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        grid.setPadding(0, px(12), 0, px(12));
        buildCatalogGrid();
        root.addView(grid);

        if (Features.allowAodHardware()) {
            root.addView(toggle(t[3], t[4], Features.AOD_KITS_ON_AOD));
        }
        root.addView(toggle(t[5], t[6], Features.AOD_KITS_HIDE_NOTIF));
        root.addView(positionPicker());
        root.addView(shapePicker());
        layoutLabel = label("", 16, false, 0xFFFFFFFF);
        layoutLabel.setPadding(0, px(12), 0, px(4));
        layoutLabel.setText(LockKits.gridTitle() + "  " + LockKits.grid.label);
        layoutLabel.setOnClickListener(v -> {
            if (prefs == null) return;
            LockKits.chooseGrid(this, order, LockKits.grid, selected -> {
                writePref((target, edit) -> {
                    edit.putString(Features.AOD_KITS_GRID, selected.name());
                    edit.putString(Features.AOD_KITS_CELLS, "");
                    String cleared = KitLayout.clearStyles(target.getString(Features.AOD_KITS_STYLES, ""), false, true);
                    edit.putString(Features.AOD_KITS_STYLES, cleared);
                }, false);
                LockKits.grid = selected;
                layoutLabel.setText(LockKits.gridTitle() + "  " + selected.label);
                tellSystemUi(false, true, true);
                refresh();
            });
        });
        root.addView(layoutLabel);
        TextView layoutScopeNote = label(globalScopeNote(), 12, false, 0x99FFFFFF);
        layoutScopeNote.setPadding(0, 0, 0, px(8));
        root.addView(layoutScopeNote);
        TextView note = label(t[11], 12, false, 0x99FFFFFF);
        note.setPadding(0, px(14), 0, 0);
        root.addView(note);

        FrameLayout viewport = new FrameLayout(this);
        viewport.setBackgroundColor(BG_COLOR);
        ScrollView scroll = new ScrollView(this);
        scroll.setClipToPadding(false);
        scroll.setFillViewport(true);
        int screenWidthDp = getResources().getConfiguration().screenWidthDp;
        int effectiveDp = resolvedContentWidthDp(screenWidthDp);
        int contentWidth = (effectiveDp > 0 && screenWidthDp > effectiveDp)
                ? px(effectiveDp) : ViewGroup.LayoutParams.MATCH_PARENT;
        FrameLayout container = new FrameLayout(this);
        container.addView(root, new FrameLayout.LayoutParams(
                contentWidth, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));
        scroll.addView(container, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        viewport.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        viewport.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            // Keep top/horizontal system bar and cutout padding on the non-scrolling viewport so
            // scrolled content never slides under the status bar or tablet window handle; keep
            // bottom inset inside the scroll container for edge-to-edge scrolling.
            v.setPadding(bars.left, bars.top, bars.right, 0);
            container.setPadding(0, 0, 0, bars.bottom);
            if (effectiveDp > 0 && root.getLayoutParams() instanceof FrameLayout.LayoutParams lp) {
                int hostWidth = v.getWidth() > 0 ? v.getWidth() : getResources().getDisplayMetrics().widthPixels;
                int avail = hostWidth - bars.left - bars.right;
                int target = (avail > 0 && avail > px(effectiveDp))
                        ? px(effectiveDp) : ViewGroup.LayoutParams.MATCH_PARENT;
                if (lp.width != target) {
                    lp.width = target;
                    root.setLayoutParams(lp);
                }
            }
            return insets;
        });
        if (effectiveDp > 0) {
            viewport.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                int avail = (right - left) - v.getPaddingLeft() - v.getPaddingRight();
                if (avail > 0 && root.getLayoutParams() instanceof FrameLayout.LayoutParams lp) {
                    int target = avail > px(effectiveDp)
                            ? px(effectiveDp) : ViewGroup.LayoutParams.MATCH_PARENT;
                    if (lp.width != target) {
                        lp.width = target;
                        root.setLayoutParams(lp);
                    }
                }
            });
        }
        Window window = getWindow();
        window.setDecorFitsSystemWindows(false);
        setContentView(viewport);
        WindowInsetsController controller = window.getInsetsController();
        if (controller != null) {
            // Keep status/navigation icons light on this fixed dark surface regardless of device theme.
            controller.setSystemBarsAppearance(0,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
        }
        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!resumedOnce) {
            resumedOnce = true;
            return;
        }
        if (prefs == null) {
            if (readRemotePreferences() != null) recreate();
            return;
        }
        if (preview == null) return;
        // The lock screen editor or XAod panel may have changed kits, grid, shape or switches meanwhile.
        boolean changed = false;
        try {
            List<String> now = LockKits.filterSupported(this, LockKits.stored(prefs));
            if (!now.equals(order)) {
                order = now;
                changed = true;
            }
            LockKits.Grid storedGrid = LockKits.Grid.read(prefs.getString(Features.AOD_KITS_GRID, null));
            if (storedGrid != LockKits.grid) {
                LockKits.grid = storedGrid;
                if (layoutLabel != null) layoutLabel.setText(LockKits.gridTitle() + "  " + storedGrid.label);
                changed = true;
            }
            boolean storedSquare = prefs.getBoolean(Features.AOD_KITS_SQUARE, false);
            if (storedSquare != LockKits.square) {
                LockKits.square = storedSquare;
                if (shapeOptions != null) paintShape(shapeOptions, storedSquare);
                invalidateKits(grid);
                changed = true;
            }
            syncingUi = true;
            try {
                for (Map.Entry<String, Switch> entry : toggles.entrySet()) {
                    boolean val = prefs.getBoolean(entry.getKey(), false);
                    if (entry.getValue().isChecked() != val) entry.getValue().setChecked(val);
                }
                int storedY = clampY(prefs.getInt(Features.AOD_KITS_Y, 0));
                if (storedY != currentY) {
                    currentY = storedY;
                    if (positionBar != null) positionBar.setProgress(yToProgress(storedY));
                    updatePositionLabel(storedY);
                }
            } finally {
                syncingUi = false;
            }
        } catch (Throwable ignored) { }
        if (changed) refresh();
        fillValues(grid);
    }

    @Override
    protected void onDestroy() {
        if (rootView != null && serviceWaiter != null) {
            rootView.removeCallbacks(serviceWaiter);
            serviceWaiter = null;
        }
        prefWorker.shutdown();
        super.onDestroy();
    }

    private static SharedPreferences readRemotePreferences() {
        XposedService service = XSecurityApp.current();
        if (service == null) return null;
        try { return service.getRemotePreferences(Features.GROUP); }
        catch (Throwable t) { return null; }
    }

    private interface PrefWrite { void apply(SharedPreferences target, SharedPreferences.Editor edit); }

    private void writePref(PrefWrite write, boolean sync) {
        final SharedPreferences target = prefs;
        if (target == null) return;
        Runnable task = () -> {
            try {
                SharedPreferences.Editor edit = target.edit();
                write.apply(target, edit);
                edit.commit();
            } catch (Throwable ignored) { }
        };
        if (prefWorker.isShutdown()) {
            if (sync) task.run();
            return;
        }
        try {
            prefWorker.execute(task);
        } catch (Throwable ignored) {
            if (sync) task.run();
        }
    }

    /** Applies the kits switch: System UI loads the lock screen kits when it starts. */
    private void restartSystemUi(Button button, String noRoot) {
        button.setEnabled(false);
        Thread t = new Thread(() -> {
            // Flush any queued RemotePreferences commits before killing System UI / AOD.
            if (!prefWorker.isShutdown()) {
                try { prefWorker.submit(() -> { }).get(2, TimeUnit.SECONDS); } catch (Throwable ignored) { }
            }
            boolean ok = false;
            Process p = null;
            Thread reader = null;
            try {
                String cmd = "id -u; for p in $(pidof com.miui.aod com.miui.aod:keyguardeditor com.android.systemui); do kill \"$p\"; done; true";
                p = new ProcessBuilder("su", "-c", RootShell.bounded(cmd, (int) RESTART_TIMEOUT_SEC))
                        .redirectErrorStream(true).start();
                try { p.getOutputStream().close(); } catch (Throwable ignored) { }
                final InputStream in = p.getInputStream();
                final ByteArrayOutputStream buf = new ByteArrayOutputStream();
                reader = new Thread(() -> {
                    byte[] chunk = new byte[512];
                    int n;
                    try (InputStream stream = in) {
                        while ((n = stream.read(chunk)) != -1) {
                            if (buf.size() < MAX_SHELL_OUTPUT) {
                                buf.write(chunk, 0, Math.min(n, MAX_SHELL_OUTPUT - buf.size()));
                            }
                        }
                    } catch (Throwable ignored) { }
                }, "XAod-RestartRead");
                reader.setDaemon(true);
                reader.start();
                boolean finished = p.waitFor(RESTART_TIMEOUT_SEC, TimeUnit.SECONDS);
                if (!finished) {
                    p.destroyForcibly();
                    reader.interrupt();
                    try { reader.join(500); } catch (InterruptedException ignored) { }
                } else {
                    reader.join(500);
                    String out = new String(buf.toByteArray(), StandardCharsets.UTF_8);
                    int nl = out.indexOf('\n');
                    String firstLine = (nl >= 0 ? out.substring(0, nl) : out).trim();
                    ok = p.exitValue() == 0 && "0".equals(firstLine);
                }
            } catch (Throwable ignored) {
            } finally {
                if (p != null) {
                    try { p.getInputStream().close(); } catch (Throwable ignored) { }
                    try { p.getErrorStream().close(); } catch (Throwable ignored) { }
                    if (p.isAlive()) p.destroyForcibly();
                }
            }
            final boolean done = ok;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                button.setEnabled(true);
                if (!done) Toast.makeText(this, noRoot, Toast.LENGTH_SHORT).show();
            });
        }, "XApps restart System UI");
        t.setDaemon(true);
        t.start();
    }

    /** Switch title, its summary, restart hint, restart button, root needed. */
    private static String[] master() {
        switch (lang()) {
            case "tr": return new String[] {"Kilit ekranı kitlerini göster", "Saatin altında cam göstergeler; kilit ekranı düzenleyicisinde de düzenlenir",
                    "Anahtarı değiştirdikten sonra Sistem Arayüzünü yeniden başlatın.", "Sistem Arayüzünü yeniden başlat", "Root izni gerekli"};
            case "ru": return new String[] {"Показывать виджеты экрана блокировки", "Стеклянные индикаторы под часами; их можно менять и в редакторе экрана блокировки",
                    "После переключения перезапустите System UI.", "Перезапустить System UI", "Нужен root-доступ"};
            case "es": return new String[] {"Mostrar kits en la pantalla de bloqueo", "Indicadores de cristal bajo el reloj; también se editan en el editor de la pantalla de bloqueo",
                    "Tras cambiar el interruptor, reinicia System UI.", "Reiniciar System UI", "Se necesita acceso root"};
            case "zh": return new String[] {"显示锁屏小组件", "时钟下方的玻璃仪表；也可在锁屏编辑器中编辑",
                    "切换开关后请重启系统界面。", "重启系统界面", "需要 Root 权限"};
            default: return new String[] {"Show lock screen kits", "Glass gauges under the clock; also edited in the lock screen editor",
                    "After changing the switch, restart System UI.", "Restart System UI", "Root access required"};
        }
    }

    /** Caps content width to 720 dp centered on wide tablet screens (>= 600 dp). */
    static int maxContentWidthDp(int screenWidthDp) {
        return screenWidthDp >= 600 ? 720 : -1;
    }

    /** Effective centered content width capped to Math.min(screenWidthDp, 720) so 600-719 dp never overflows. */
    static int resolvedContentWidthDp(int screenWidthDp) {
        int maxDp = maxContentWidthDp(screenWidthDp);
        return maxDp > 0 ? Math.min(screenWidthDp, maxDp) : -1;
    }

    /** Builds the static "Add kit" catalog once; later updates only dim cells or invalidate shapes. */
    private void buildCatalogGrid() {
        grid.removeAllViews();
        gridCells.clear();
        gridIds.clear();
        int gap = px(10);
        int size = px(64);
        LinearLayout row = null;
        int used = 0;
        for (String id : LockKits.availableKits(this)) {
            int need = LockKits.slots(id);
            if (row == null || used + need > LockKits.SLOTS_PER_ROW) {
                row = new LinearLayout(this);
                row.setGravity(Gravity.CENTER_HORIZONTAL);
                LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rp.bottomMargin = px(12);
                grid.addView(row, rp);
                used = 0;
            }
            used += need;
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER_HORIZONTAL);
            LockKits.Kit kit = new LockKits.Kit(this, id);
            item.addView(kit, new LinearLayout.LayoutParams(LockKits.wide(id) ? size * 2 + gap : size, size));
            TextView name = label(name(id), 11, false, 0xCCFFFFFF);
            name.setGravity(Gravity.CENTER);
            name.setPadding(0, px(4), 0, 0);
            item.addView(name, new LinearLayout.LayoutParams(LockKits.wide(id) ? size * 2 + gap : px(76), ViewGroup.LayoutParams.WRAP_CONTENT));
            item.setOnClickListener(v -> add(id));
            LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            ip.leftMargin = px(4);
            ip.rightMargin = px(4);
            row.addView(item, ip);
            gridCells.add(item);
            gridIds.add(id);
        }
        fillValues(grid);
    }

    private void updateCatalogAlpha() {
        for (int i = 0; i < gridCells.size(); i++) {
            gridCells.get(i).setAlpha(order.contains(gridIds.get(i)) ? 0.35f : 1f);
        }
    }

    private static void invalidateKits(View v) {
        if (v instanceof LockKits.Kit) { v.invalidate(); return; }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) invalidateKits(g.getChildAt(i));
        }
    }

    private void refresh() {
        String[] t = texts();
        preview.removeAllViews();
        int gap = px(10);
        int size = px(64);
        int index = 0;
        for (List<String> ids : LockKits.rows(order)) {
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER);
            for (int i = 0; i < ids.size(); i++) {
                String id = ids.get(i);
                final int at = index++;
                FrameLayout cell = new FrameLayout(this);
                LockKits.Kit kit = new LockKits.Kit(this, id);
                cell.addView(kit, new FrameLayout.LayoutParams(LockKits.wide(id) ? size * 2 + gap : size, size, Gravity.CENTER));
                cell.setPadding(px(6), px(6), px(6), px(6));
                cell.setOnClickListener(v -> move(at));
                TextView minus = new TextView(this);
                minus.setText("−");
                minus.setGravity(Gravity.CENTER);
                minus.setTextColor(0xFF000000);
                minus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                GradientDrawable dot = new GradientDrawable();
                dot.setShape(GradientDrawable.OVAL);
                dot.setColor(0xFFFFFFFF);
                minus.setBackground(dot);
                minus.setContentDescription(t[9]);
                minus.setOnClickListener(v -> remove(at));
                cell.addView(minus, new FrameLayout.LayoutParams(px(22), px(22), Gravity.TOP | Gravity.END));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                row.addView(cell, lp);
            }
            preview.addView(row);
        }
        if (order.isEmpty()) {
            TextView empty = label(t[10], 14, false, 0xE6FFFFFF);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, px(20), 0, px(20));
            preview.addView(empty, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        fillValues(preview);
        slots.setText(String.format(Locale.getDefault(), t[7], LockKits.usedSlots(order), LockKits.grid.columns * LockKits.grid.maxRows));
        updateCatalogAlpha();
    }

    /** Live values for every kit view under {@code group} (samples where there is none). */
    private void fillValues(ViewGroup group) {
        if (group == null) return;
        List<LockKits.Kit> kits = new ArrayList<>();
        collect(group, kits);
        LockKits.fillKits(this, kits, true);
    }

    private static void collect(View v, List<LockKits.Kit> out) {
        if (v instanceof LockKits.Kit) { out.add((LockKits.Kit) v); return; }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collect(g.getChildAt(i), out);
        }
    }

    private void add(String id) {
        String[] t = texts();
        if (order.contains(id)) {
            Toast.makeText(this, t[13], Toast.LENGTH_SHORT).show();
            return;
        }
        if (!LockKits.fits(order, id)) {
            Toast.makeText(this, t[8], Toast.LENGTH_SHORT).show();
            return;
        }
        order.add(id);
        save();
    }

    private void remove(int at) {
        if (at < 0 || at >= order.size()) return;
        order.remove(at);
        save();
    }

    private void move(int at) {
        if (at <= 0 || at >= order.size()) return;
        String id = order.remove(at);
        order.add(at - 1, id);
        // A wide kit moved into a full row would drop the last kit: keep the old order then.
        int before = 0;
        for (List<String> r : LockKits.rows(order)) before += r.size();
        if (before != order.size()) {
            order.remove(at - 1);
            order.add(at, id);
            return;
        }
        writePref((target, edit) -> {
            edit.putStringSet(Features.AOD_KIT_LIST, LockKits.encode(order));
            edit.putString(Features.AOD_KITS_CELLS, "");
        }, false);
        tellSystemUi(false, false, true);
        refresh();
    }

    private void save() {
        writePref((target, edit) -> edit.putStringSet(Features.AOD_KIT_LIST, LockKits.encode(order)), false);
        tellSystemUi();
        refresh();
    }

    private boolean toggleState(String key) {
        Switch sw = toggles.get(key);
        if (sw != null) return sw.isChecked();
        return prefs != null && prefs.getBoolean(key, false);
    }

    /** System UI and AOD keep the settings they started with: send them the new choice right away. */
    private void tellSystemUi() {
        tellSystemUi(false, false, false);
    }

    private void tellSystemUi(boolean yAll, boolean gridAll, boolean clearCells) {
        if (prefs == null) return;
        boolean onAod = toggleState(Features.AOD_KITS_ON_AOD);
        boolean hideNotif = toggleState(Features.AOD_KITS_HIDE_NOTIF);
        boolean enabled = toggleState(Features.AOD_KITS);
        String gridName = LockKits.grid.name();
        boolean squareShape = LockKits.square;
        for (String targetPkg : new String[] {"com.android.systemui", "com.miui.aod"}) {
            try {
                Intent intent = new Intent(AodOverlay.ACTION_KITS).setPackage(targetPkg)
                        .putExtra("order", String.join(",", order))
                        .putExtra("on_aod", onAod)
                        .putExtra("hide_notif", hideNotif)
                        .putExtra("y", currentY)
                        .putExtra("enabled", enabled)
                        .putExtra("grid", gridName)
                        .putExtra("square", squareShape);
                if (yAll) intent.putExtra("y_all", true);
                if (gridAll) intent.putExtra("grid_all", true);
                if (clearCells) intent.putExtra("cells", "");
                sendBroadcast(intent);
            } catch (Throwable ignored) { }
        }
    }

    private static final int Y_MIN = 60;
    private static final int Y_MAX = 900;
    private static final int Y_SLIDER_MAX = 85; // 0 = Auto, 1..85 = 6%..90% (60..900)

    static int clampY(int y) {
        if (y <= 0) return 0;
        return Math.max(Y_MIN, Math.min(Y_MAX, y));
    }

    static int yToProgress(int y) {
        if (y <= 0) return 0;
        return Math.max(1, Math.min(Y_SLIDER_MAX, ((clampY(y) - Y_MIN) / 10) + 1));
    }

    static int progressToY(int progress) {
        if (progress <= 0) return 0;
        return Math.min(Y_MAX, Y_MIN + (progress - 1) * 10);
    }

    private View positionPicker() {
        String[] p = positionTexts();
        currentY = clampY(prefs != null ? prefs.getInt(Features.AOD_KITS_Y, 0) : 0);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, px(10), 0, px(10));
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(label(p[0], 16, false, 0xFFFFFFFF),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        positionLabel = label("", 13, false, 0xCCFFFFFF);
        header.addView(positionLabel);
        box.addView(header);
        TextView desc = label(p[1], 12, false, 0x99FFFFFF);
        desc.setPadding(0, px(2), 0, px(8));
        box.addView(desc);
        SeekBar bar = new SeekBar(this);
        bar.setMax(Y_SLIDER_MAX); // 0 = Auto, 1..85 = 6%..90% (60..900)
        bar.setProgress(yToProgress(currentY));
        bar.setEnabled(prefs != null);
        positionBar = bar;
        updatePositionLabel(currentY);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (syncingUi || !fromUser || prefs == null) return;
                currentY = progressToY(progress);
                updatePositionLabel(currentY);
                tellSystemUi(true, false, false);
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) { }
            @Override public void onStopTrackingTouch(SeekBar seekBar) {
                if (prefs == null) return;
                int y = currentY;
                writePref((target, edit) -> {
                    edit.putInt(Features.AOD_KITS_Y, y);
                    String cleared = KitLayout.clearStyles(target.getString(Features.AOD_KITS_STYLES, ""), true, false);
                    edit.putString(Features.AOD_KITS_STYLES, cleared);
                }, false);
                tellSystemUi(true, false, false);
            }
        });
        box.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView scopeNote = label(globalScopeNote(), 12, false, 0x99FFFFFF);
        scopeNote.setPadding(0, px(6), 0, 0);
        box.addView(scopeNote);
        return box;
    }

    private static String globalScopeNote() {
        switch (lang()) {
            case "tr": return "Burada seçilen bütün saat stillerine uygulanır; stile özel ayar kilit ekranı düzenleyicisinde yapılır.";
            case "ru": return "Выбор здесь применяется ко всем стилям часов; отдельное расположение настраивается в редакторе экрана блокировки.";
            case "es": return "Lo elegido aquí se aplica a todos los estilos de reloj; el ajuste por estilo se hace en el editor de la pantalla de bloqueo.";
            case "zh": return "此处的设置适用于所有时钟样式；单个样式的布局请在锁屏编辑器中调整。";
            default: return "Choices here apply to all clock styles; per-style placement is set in the lock screen editor.";
        }
    }

    private void updatePositionLabel(int y) {
        if (positionLabel == null) return;
        String[] p = positionTexts();
        positionLabel.setText(y <= 0 ? p[2] : (y / 10) + "%");
    }

    private static String[] positionTexts() {
        switch (lang()) {
            case "tr": return new String[] {"Dikey konum", "Kilit ekranı ve AOD kitlerinin saatten sonraki yüksekliği", "Otomatik"};
            case "ru": return new String[] {"Вертикальное положение", "Высота виджетов экрана блокировки и AOD", "Авто"};
            case "es": return new String[] {"Posición vertical", "Altura de los kits en pantalla de bloqueo y AOD", "Automático"};
            case "zh": return new String[] {"垂直位置", "锁屏与息屏小组件的垂直高度", "自动"};
            default: return new String[] {"Vertical position", "Vertical height of lock screen & AOD kits", "Auto"};
        }
    }

    /** kashi's "Kit shape": pill & circle, or rounded square & rectangle. */
    private View shapePicker() {
        String[] s = shapeTexts();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, px(10), 0, px(10));
        box.addView(label(s[0], 16, false, 0xFFFFFFFF));
        LinearLayout choices = new LinearLayout(this);
        choices.setPadding(0, px(8), 0, 0);
        boolean squareNow = prefs != null && prefs.getBoolean(Features.AOD_KITS_SQUARE, false);
        TextView[] options = new TextView[2];
        shapeOptions = options;
        for (int i = 0; i < 2; i++) {
            boolean square = i == 1;
            TextView option = label(s[1 + i], 14, false, 0xFFFFFFFF);
            option.setGravity(Gravity.CENTER);
            option.setPadding(px(10), px(10), px(10), px(10));
            options[i] = option;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            if (i == 1) lp.leftMargin = px(8);
            choices.addView(option, lp);
            option.setOnClickListener(v -> {
                if (prefs == null) return;
                writePref((target, edit) -> edit.putBoolean(Features.AOD_KITS_SQUARE, square), true);
                LockKits.square = square;
                paintShape(options, square);
                invalidateKits(preview);
                invalidateKits(grid);
                tellSystemUi();
            });
        }
        paintShape(options, squareNow);
        LockKits.square = squareNow;
        box.addView(choices);
        return box;
    }

    private void paintShape(TextView[] options, boolean square) {
        for (int i = 0; i < options.length; i++) {
            boolean on = (i == 1) == square;
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(px(14));
            bg.setColor(on ? 0xFF2F6BFF : 0x22FFFFFF);
            options[i].setBackground(bg);
            options[i].setAlpha(prefs == null ? 0.5f : 1f);
        }
    }

    private static String[] shapeTexts() {
        switch (lang()) {
            case "tr": return new String[] {"Kit şekli", "Hap ve daire", "Yuvarlak kare ve dikdörtgen"};
            case "ru": return new String[] {"Форма виджетов", "Капсула и круг", "Скруглённый квадрат и прямоугольник"};
            case "es": return new String[] {"Forma de los kits", "Pastilla y círculo", "Cuadrado redondeado y rectángulo"};
            case "zh": return new String[] {"小组件形状", "胶囊与圆形", "圆角方形与矩形"};
            default: return new String[] {"Kit shape", "Pill & circle", "Rounded square & rectangle"};
        }
    }

    private View toggle(String title, String summary, String key) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(0, px(10), 0, px(10));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(label(title, 16, false, 0xFFFFFFFF));
        texts.addView(label(summary, 12, false, 0x99FFFFFF));
        box.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Switch sw = new Switch(this);
        sw.setChecked(prefs != null && prefs.getBoolean(key, false));
        sw.setEnabled(prefs != null);
        toggles.put(key, sw);
        sw.setOnCheckedChangeListener((v, on) -> {
            if (syncingUi || prefs == null) return;
            writePref((target, edit) -> edit.putBoolean(key, on), true);
            if (Features.AOD_KITS.equals(key)) {
                try {
                    getSharedPreferences("xsecurity_switches", MODE_PRIVATE).edit().putBoolean(key, on).apply();
                } catch (Throwable ignored) { }
            }
            tellSystemUi();
        });
        box.addView(sw);
        return box;
    }

    private TextView label(String value, int sp, boolean bold, int color) {
        TextView v = new TextView(this);
        v.setText(value);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        v.setTextColor(color);
        if (bold) v.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return v;
    }

    private int px(int value) {
        return Math.round(value * dp);
    }

    private static String lang() {
        return Locale.getDefault().getLanguage();
    }

    static String name(String id) {
        String l = lang();
        // In LockKits.ALL's order.
        String[] tr = {"Adımlar", "Sıcaklık", "Alarm", "Pil", "Gün doğumu/batımı", "UV", "Hava kalitesi", "Takvim",
                "Zamanlayıcı", "Kronometre", "El feneri", "Rahatsız etmeyin", "Hesap makinesi", "Notlar", "Ses kaydedici", "Arama",
                "Cihaz pili", "Kulaklık", "Bugünün havası", "Etkinlik"};
        String[] en = {"Steps", "Temperature", "Alarm", "Battery", "Sunrise & sunset", "UV", "Air quality", "Calendar",
                "Timer", "Stopwatch", "Flashlight", "Do not disturb", "Calculator", "Notes", "Recorder", "Call",
                "Device battery", "Buds", "Today's weather", "Event"};
        String[] ru = {"Шаги", "Температура", "Будильник", "Батарея", "Восход и закат", "УФ", "Качество воздуха", "Календарь",
                "Таймер", "Секундомер", "Фонарик", "Не беспокоить", "Калькулятор", "Заметки", "Диктофон", "Вызов",
                "Батарея устройства", "Наушники", "Погода на сегодня", "Событие"};
        String[] es = {"Pasos", "Temperatura", "Alarma", "Batería", "Amanecer y atardecer", "UV", "Calidad del aire", "Calendario",
                "Temporizador", "Cronómetro", "Linterna", "No molestar", "Calculadora", "Notas", "Grabadora", "Llamar",
                "Batería del dispositivo", "Auriculares", "El tiempo de hoy", "Evento"};
        String[] zh = {"步数", "温度", "闹钟", "电量", "日出日落", "紫外线", "空气质量", "日历",
                "计时器", "秒表", "手电筒", "勿扰", "计算器", "笔记", "录音机", "通话",
                "设备电量", "耳机", "今日天气", "日程"};
        String[] names = "tr".equals(l) ? tr : "ru".equals(l) ? ru : "es".equals(l) ? es : "zh".equals(l) ? zh : en;
        for (int i = 0; i < LockKits.ALL.length; i++) if (LockKits.ALL[i].equals(id)) return names[i];
        return id;
    }

    /** title, summary, add, aod, aod summary, hide, hide summary, slots, no space, remove, empty, note, no service, added. */
    private static String[] texts() {
        switch (lang()) {
            case "tr": return new String[] {"Kilit ekranı kitleri", "Saatin altında cam göstergeler. Bir kite dokunarak bir öne alın, (−) ile kaldırın.", "Kit ekle",
                    "AOD'de de göster", "Kitler her zaman açık ekranda saatin altında da görünür", "Bildirim varken gizle", "Kilit ekranında bildirim olduğunda kitler gizlenir",
                    "%1$d / %2$d yuva kullanılıyor", "Yer kalmadı, önce bir kit kaldırın", "Kaldır", "Kit yok. Aşağıdan ekleyin.",
                    "Değişiklikler kilit ekranında hemen görünür. Kilit ekranına uzun basıp Özelleştir'den de düzenleyebilirsiniz.", "XApps LSPosed'da etkin değil; seçimler kaydedilemez.", "Bu kit zaten ekli"};
            case "ru": return new String[] {"Виджеты экрана блокировки", "Стеклянные индикаторы под часами. Нажмите на виджет, чтобы сдвинуть его вперёд, (−) — удалить.", "Добавить виджет",
                    "Показывать на AOD", "Виджеты видны и под часами AOD", "Скрывать при уведомлениях", "Виджеты скрываются, когда на экране блокировки есть уведомления",
                    "Занято слотов: %1$d из %2$d", "Нет места, сначала удалите виджет", "Удалить", "Нет виджетов. Добавьте ниже.",
                    "Изменения сразу видны на экране блокировки. Их также можно менять: удерживайте экран блокировки и откройте «Настроить».", "XApps не активен в LSPosed; выбор не сохранится.", "Этот виджет уже добавлен"};
            case "es": return new String[] {"Kits de la pantalla de bloqueo", "Indicadores de cristal bajo el reloj. Toca un kit para adelantarlo, (−) para quitarlo.", "Añadir kit",
                    "Mostrar también en AOD", "Los kits se ven también bajo el reloj de la pantalla siempre activa", "Ocultar con notificaciones", "Los kits se ocultan cuando hay notificaciones en la pantalla de bloqueo",
                    "%1$d de %2$d espacios usados", "No hay espacio, quita un kit primero", "Quitar", "No hay kits. Añádelos abajo.",
                    "Los cambios se ven al momento en la pantalla de bloqueo. También puedes editarlos manteniendo pulsada la pantalla de bloqueo y abriendo Personalizar.", "XApps no está activo en LSPosed; no se guardará.", "Este kit ya está añadido"};
            case "zh": return new String[] {"锁屏小组件", "时钟下方的玻璃仪表。点按小组件可前移，点 (−) 移除。", "添加小组件",
                    "息屏也显示", "小组件也显示在息屏时钟下方", "有通知时隐藏", "锁屏有通知时隐藏小组件",
                    "已用 %1$d / %2$d 个位置", "没有空间了，请先移除一个", "移除", "没有小组件，请在下方添加。",
                    "更改会立即显示在锁屏上。也可长按锁屏并进入自定义进行编辑。", "XApps 未在 LSPosed 中启用，无法保存。", "已添加此小组件"};
            default: return new String[] {"Lock screen kits", "Glass gauges under the clock. Tap a kit to move it one place earlier, (−) to remove it.", "Add kit",
                    "Show on AOD too", "The kits also show under the always-on display clock", "Hide while notifications show", "The kits hide when the lock screen has notifications",
                    "%1$d of %2$d slots used", "No space left, remove a kit first", "Remove", "No kits. Add some below.",
                    "Changes show on the lock screen right away. You can also edit them: long-press the lock screen and open Customize.", "XApps is not active in LSPosed; choices cannot be saved.", "This kit is already added"};
        }
    }
}
