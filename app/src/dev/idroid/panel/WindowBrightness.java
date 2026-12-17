// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Activity;
import android.content.SharedPreferences;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.view.Window;
import android.view.WindowManager;
import android.widget.SeekBar;
import android.widget.Switch;

/** Overrides only the panel's own window. No WRITE_SETTINGS or global changes. */
final class WindowBrightness {
    static final String GUEST = "windowBrightnessGuest";
    private static final String KEY = "windowBrightness";

    private static final String FOLLOW = "windowBrightnessFollowSystem";

    private static SharedPreferences prefs(Activity a) {
        return a.getSharedPreferences("panel", Activity.MODE_PRIVATE);
    }

    private static void set(Window w, int value) {
        WindowManager.LayoutParams p = w.getAttributes();
        float level = value < 0 ? WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                : Math.max(.04f, value / 100f);
        if (p.screenBrightness == level) return;
        p.screenBrightness = level;
        w.setAttributes(p);
    }

    private static boolean followsSystem(SharedPreferences prefs) {
        // 兼容旧版仅保存自定义亮度的配置。
        return prefs.getBoolean(FOLLOW, !prefs.contains(KEY));
    }

    static void apply(Activity a, int guest) {
        if (guest >= 0 && prefs(a).getBoolean(GUEST, false) && !ambientEnabled(a)
                && Device.current(a) == Device.PHONE)
            set(a.getWindow(), guest);
        else apply(a);
    }

    static void release(Activity a) {
        set(a.getWindow(), -1);
    }

    static void apply(Activity a) {
        SharedPreferences p = prefs(a);
        set(a.getWindow(), followsSystem(p) ? -1 : p.getInt(KEY, 50));
    }

    static final String AMBIENT = "panelAmbient";

    static boolean ambientEnabled(Activity a) {
        return prefs(a).getBoolean(AMBIENT, false);
    }

    // One listener per foreground panel. The existing policy is the fallback until
    // the first valid sample arrives, including on devices with no light sensor.
    static final class Ambient implements SensorEventListener {
        private SensorManager manager;
        private Window window;
        private int level = -1;

        void start(Activity a) {
            if (!ambientEnabled(a)) {
                stop();
                apply(a);
                return;
            }
            if (manager != null) return;
            apply(a);
            SensorManager sensors = a.getSystemService(SensorManager.class);
            Sensor light = sensors == null ? null : sensors.getDefaultSensor(Sensor.TYPE_LIGHT);
            if (light == null) return;
            try {
                if (sensors.registerListener(this, light, SensorManager.SENSOR_DELAY_NORMAL)) {
                    manager = sensors;
                    window = a.getWindow();
                }
            } catch (SecurityException ignored) { /* Device policy may restrict sensors. */ }
        }

        void stop() {
            if (manager != null) manager.unregisterListener(this);
            manager = null;
            window = null;
            level = -1;
        }

        @Override public void onSensorChanged(SensorEvent event) {
            if (window == null || event.values.length == 0) return;
            int next = AmbientLevel.next(event.values[0], level);
            if (next == level) return;
            level = next;
            set(window, level);
        }

        @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}
    }

    static Switch controls(Activity a, Window overlay, SeekBar bar) {
        SharedPreferences p = prefs(a);
        bar.setContentDescription(a.getString(R.string.panel_brightness));
        bar.setMax(100);
        Switch follow = new Switch(bar.getContext()) {
            @Override
            public void onWindowFocusChanged(boolean focused) {
                super.onWindowFocusChanged(focused);
                if (focused) refresh(a, overlay, this, bar);
            }
        };
        follow.setText(R.string.panel_brightness_follow);
        follow.setOnCheckedChangeListener((button, checked) -> {
            if (checked == followsSystem(p)) return; // refresh() restores the saved state
            p.edit().putBoolean(FOLLOW, checked).apply();
            refresh(a, overlay, follow, bar);
        });
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar view, int value, boolean user) {
                if (!user || followsSystem(p)) return;
                p.edit().putInt(KEY, value).apply();
                set(a.getWindow(), value);
                if (overlay != null) set(overlay, value);
            }
            public void onStartTrackingTouch(SeekBar view) {}
            public void onStopTrackingTouch(SeekBar view) {}
        });
        refresh(a, overlay, follow, bar);
        return follow;
    }

    private static void refresh(Activity a, Window overlay, Switch follow, SeekBar bar) {
        SharedPreferences p = prefs(a);
        boolean system = followsSystem(p);
        int custom = p.getInt(KEY, 50);
        follow.setChecked(system);
        bar.setEnabled(!system);
        bar.setProgress(custom);
        set(a.getWindow(), system ? -1 : custom);
        if (overlay != null) set(overlay, system ? -1 : custom);
    }
}
