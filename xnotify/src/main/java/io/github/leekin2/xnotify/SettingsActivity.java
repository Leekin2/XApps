package io.github.leekin2.xnotify;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.text.InputFilter;
import android.util.TypedValue;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import io.github.leekin2.xapps.common.ServiceHub;
import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Simple on/off switches for each part of XNotify, stored in LSPosed's remote preferences so
 * System UI and Interconnectivity can read them without extra permissions.
 */
public final class SettingsActivity extends Activity {
    static final String GROUP = "settings";
    /** Phone -> tablet notifications (Interconnectivity, tablet pop-ups). */
    static final String FORWARD = "forward";
    /** Xiaomi reply box and buttons for every notification (System UI). */
    static final String REPLY = "reply";
    /** Music island: live spectrum bars in place of HyperOS' canned wave (System UI). */
    static final String MUSIC_SPECTRUM = "music_spectrum";
    /** Charging island: live battery wattage for 10s instead of rated max (System UI). */
    static final String CHARGE_ISLAND = "charge_island";
    /** "Clear all" erodes every notification card into drifting white dust (System UI). */
    static final String CLEAR_PARTICLES = "clear_particles";
    /** Shade's clear-all pill turned into a circle (System UI). */
    static final String ROUND_CLEAR = "round_clear";
    /** Replace the carrier name shown on the lock screen and shade (System UI). */
    static final String CUSTOM_CARRIER = "custom_carrier";
    static final String CARRIER_TEXT = "carrier_text";

    private XposedServiceHelper.OnServiceListener serviceListener;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setTitle("XNotify");

        int pad = Math.round(24 * getResources().getDisplayMetrics().density);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(pad, pad, pad, pad);

        XposedService service = ScopeApp.service != null ? ScopeApp.service : ServiceHub.current();
        SharedPreferences prefs = null;
        if (service != null) {
            try { prefs = service.getRemotePreferences(GROUP); } catch (Throwable ignored) { }
        }
        if (prefs == null) {
            list.addView(text(getString(R.string.settings_no_service), 14));
            // LSPosed may bind right after the process starts; recreate once prefs become available.
            if (service == null) {
                serviceListener = new XposedServiceHelper.OnServiceListener() {
                    @Override public void onServiceBind(XposedService value) {
                        if (value == null) return;
                        try {
                            if (value.getRemotePreferences(GROUP) == null) return;
                        } catch (Throwable ignored) {
                            return;
                        }
                        runOnUiThread(() -> {
                            if (!isFinishing() && !isDestroyed()) recreate();
                        });
                    }
                    @Override public void onServiceDied(XposedService value) { }
                };
                ServiceHub.register(serviceListener);
            }
        }
        list.addView(header(R.string.settings_section_shade));
        list.addView(toggle(prefs, REPLY, R.string.settings_reply, R.string.settings_reply_summary, true));
        list.addView(toggle(prefs, CLEAR_PARTICLES, R.string.settings_clear_particles, R.string.settings_clear_particles_summary, false));
        list.addView(toggle(prefs, ROUND_CLEAR, R.string.settings_round_clear, R.string.settings_round_clear_summary, false));
        list.addView(toggle(prefs, CUSTOM_CARRIER, R.string.settings_custom_carrier, R.string.settings_custom_carrier_summary, false));
        list.addView(carrierText(prefs));
        list.addView(header(R.string.settings_section_island));
        list.addView(toggle(prefs, CHARGE_ISLAND, R.string.settings_charge_island, R.string.settings_charge_island_summary, false));
        list.addView(toggle(prefs, MUSIC_SPECTRUM, R.string.settings_music_spectrum, R.string.settings_music_spectrum_summary, false));
        list.addView(header(R.string.settings_section_devices));
        list.addView(toggle(prefs, FORWARD, R.string.settings_forward, R.string.settings_forward_summary, true));
        list.addView(restartButton());
        list.addView(text(getString(R.string.settings_restart), 13));

        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.addView(list);
        setContentView(scroll);
    }

    @Override
    protected void onDestroy() {
        if (serviceListener != null) {
            ServiceHub.unregister(serviceListener);
            serviceListener = null;
        }
        super.onDestroy();
    }

    private TextView carrierText(SharedPreferences prefs) {
        TextView row = text(getString(R.string.settings_carrier_text), 16);
        row.setEnabled(prefs != null);
        float dp = getResources().getDisplayMetrics().density;
        int bottomPad = Math.round(16 * dp);
        row.setPadding(0, 0, 0, bottomPad);
        if (prefs == null) return row;
        Runnable refresh = () -> {
            String value = "";
            try {
                String stored = prefs.getString(CARRIER_TEXT, "");
                if (stored != null) value = stored;
            } catch (Throwable ignored) { }
            row.setText(getString(R.string.settings_carrier_text) + (value.isEmpty() ? "" : "   " + value));
        };
        refresh.run();
        row.setOnClickListener(v -> {
            EditText edit = new EditText(this);
            edit.setSingleLine(true);
            edit.setFilters(new InputFilter[]{new InputFilter.LengthFilter(40)});
            String current = "";
            try {
                String stored = prefs.getString(CARRIER_TEXT, "");
                if (stored != null) current = stored;
            } catch (Throwable ignored) { }
            edit.setText(current);
            edit.setSelectAllOnFocus(true);
            FrameLayout box = new FrameLayout(this);
            int margin = Math.round(20 * dp);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins(margin, Math.round(8 * dp), margin, 0);
            box.addView(edit, lp);
            new AlertDialog.Builder(this)
                    .setTitle(R.string.settings_carrier_text).setView(box)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok, (dialog, button) -> {
                        try {
                            prefs.edit().putString(CARRIER_TEXT, edit.getText().toString().trim()).apply();
                        } catch (Throwable ignored) { }
                        refresh.run();
                    }).show();
        });
        return row;
    }

    private LinearLayout toggle(SharedPreferences prefs, String key, int title, int summary, boolean byDefault) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(0, 0, 0, Math.round(20 * getResources().getDisplayMetrics().density));
        Switch toggle = new Switch(this);
        toggle.setText(title);
        toggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        boolean checked = byDefault;
        if (prefs != null) {
            try { checked = prefs.getBoolean(key, byDefault); } catch (Throwable ignored) { }
        }
        toggle.setChecked(checked);
        toggle.setEnabled(prefs != null);
        if (prefs != null) {
            toggle.setOnCheckedChangeListener((v, on) -> {
                try { prefs.edit().putBoolean(key, on).apply(); } catch (Throwable ignored) { }
            });
        }
        row.addView(toggle);
        TextView hint = text(getString(summary), 13);
        hint.setAlpha(0.7f);
        row.addView(hint);
        return row;
    }

    /** A small coloured title above a group of switches. */
    private TextView header(int title) {
        TextView view = text(getString(title), 13);
        float dp = getResources().getDisplayMetrics().density;
        view.setPadding(0, Math.round(8 * dp), 0, Math.round(12 * dp));
        view.setTextColor(0xFFFF8A00);
        view.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        view.setAllCaps(true);
        view.setLetterSpacing(0.05f);
        return view;
    }

    /** One-tap root restart of System UI so shade/island switches apply without a full reboot. */
    private Button restartButton() {
        Button btn = new Button(this);
        btn.setText(restartLabel());
        btn.setOnClickListener(v -> {
            btn.setEnabled(false);
            WeakReference<SettingsActivity> activityRef = new WeakReference<>(this);
            WeakReference<Button> buttonRef = new WeakReference<>(btn);
            Thread worker = new Thread(() -> {
                boolean ok = runRootRestart();
                SettingsActivity activity = activityRef.get();
                if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
                activity.runOnUiThread(() -> {
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    Button b = buttonRef.get();
                    if (b != null) b.setEnabled(true);
                    if (!ok) Toast.makeText(activity, activity.rootLabel(), Toast.LENGTH_SHORT).show();
                });
            }, "xnotify-restart");
            worker.setDaemon(true);
            worker.start();
        });
        return btn;
    }

    private static boolean runRootRestart() {
        Process p = null;
        try {
            p = new ProcessBuilder("su", "-c", "id -u; killall com.android.systemui; true")
                    .redirectErrorStream(true).start();
            ByteArrayOutputStream output = new ByteArrayOutputStream(64);
            InputStream stream = p.getInputStream();
            Thread reader = new Thread(() -> {
                byte[] buf = new byte[256];
                int total = 0;
                try {
                    int n;
                    while ((n = stream.read(buf)) > 0) {
                        int keep = Math.min(n, 4096 - total);
                        if (keep > 0) {
                            output.write(buf, 0, keep);
                            total += keep;
                        }
                    }
                } catch (Throwable ignored) { }
            }, "xnotify-su-read");
            reader.setDaemon(true);
            reader.start();
            boolean finished = p.waitFor(15, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return false;
            }
            reader.join(500);
            String text = output.toString(StandardCharsets.UTF_8.name()).trim();
            return p.exitValue() == 0 && text.startsWith("0");
        } catch (Throwable ignored) {
            if (p != null) p.destroyForcibly();
            return false;
        }
    }

    private String rootLabel() {
        switch (Texts.primaryLocale(this).getLanguage()) {
            case "tr": return "Root izni gerekli";
            case "ru": return "Нужен root-доступ";
            case "es": return "Se necesita acceso root";
            case "zh": return "需要 root 权限";
            default: return "Root access required";
        }
    }

    private String restartLabel() {
        switch (Texts.primaryLocale(this).getLanguage()) {
            case "tr": return "Sistem Arayüzünü yeniden başlat";
            case "ru": return "Перезапустить System UI";
            case "es": return "Reiniciar System UI";
            case "zh": return "重启系统界面";
            default: return "Restart System UI";
        }
    }

    private TextView text(String value, int sp) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        view.setPadding(0, Math.round(4 * getResources().getDisplayMetrics().density), 0, 0);
        return view;
    }
}
