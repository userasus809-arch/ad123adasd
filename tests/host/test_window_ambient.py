# SPDX-License-Identifier: GPL-3.0-or-later
"""Real window owner and foreground helper; Android services are fixtures."""
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
ROOT = Path(__file__).resolve().parents[2]
PANEL = ROOT / "app/src/dev/idroid/panel"


def method(source, signature):
    start = source.index(signature)
    end = source.index("{", start) + 1
    depth = 1
    while depth:
        depth += (source[end] == "{") - (source[end] == "}")
        end += 1
    return source[start:end]


HARNESS = r'''

package dev.idroid.panel;
import java.util.*;

class SharedPreferences {
    final Map<String,Object> values = new HashMap<>();
    boolean contains(String key) { return values.containsKey(key); }
    boolean getBoolean(String key, boolean fallback) {
        return contains(key) ? (Boolean) values.get(key) : fallback;
    }
    int getInt(String key, int fallback) { return contains(key) ? (Integer) values.get(key) : fallback; }
}
class WindowManager {
    static class LayoutParams { static final float BRIGHTNESS_OVERRIDE_NONE=-1; float screenBrightness=-1; }
}
class Window {
    WindowManager.LayoutParams attrs = new WindowManager.LayoutParams();
    int writes;
    WindowManager.LayoutParams getAttributes() { return attrs; }
    void setAttributes(WindowManager.LayoutParams p) { attrs=p; writes++; }
}
class Sensor { static final int TYPE_LIGHT=5; }
class SensorEvent { final float[] values; SensorEvent(float value) { values=new float[]{value}; } }
interface SensorEventListener {
    void onSensorChanged(SensorEvent e); void onAccuracyChanged(Sensor s, int accuracy);
}
class SensorManager {
    static final int SENSOR_DELAY_NORMAL=3;
    SensorEventListener current, retired;
    boolean present=true, permitted=true;
    int registrations;
    Sensor getDefaultSensor(int kind) { return present ? new Sensor() : null; }
    boolean registerListener(SensorEventListener l, Sensor s, int delay) {
        if (!permitted) throw new SecurityException();
        current=l; registrations++; return true;
    }
    void unregisterListener(SensorEventListener l) { retired=l; current=null; }
    void sample(float value) { if (current!=null) current.onSensorChanged(new SensorEvent(value)); }
}
enum Device { PHONE, PAD, WATCH, MAC; static Device current(Activity a) { return a.device; } }
class Activity {
    static final int MODE_PRIVATE=0;
    boolean focus=true, pip;
    Device device=Device.PHONE;
    final Window window=new Window();
    final SharedPreferences prefs=new SharedPreferences();
    final SensorManager sensors=new SensorManager();
    SharedPreferences getSharedPreferences(String name, int mode) { return prefs; }
    Window getWindow() { return window; }
    boolean hasWindowFocus() { return focus; }
    boolean isInPictureInPictureMode() { return pip; }
    <T> T getSystemService(Class<T> type) { return type.cast(sensors); }
}

class PanelView {
    int guest=30;
    void applyBrightness(Activity a){WindowBrightness.apply(a,guest);}
}
class MainActivity extends Activity {
    boolean resumed=true;
    PanelView panel=new PanelView();
    final WindowBrightness.Ambient ambient=new WindowBrightness.Ambient();
    MAIN_APPLY
}
public class AmbientLifecycleTest {
    static int checks;
    static void check(boolean ok,String why){++checks;if(!ok)throw new AssertionError(why);}
    static void level(Activity a,float v,String why){check(Math.abs(a.window.attrs.screenBrightness-v)<.00001f,why);}
    public static void main(String[] args){
        MainActivity a=new MainActivity();
        a.prefs.values.put("windowBrightnessFollowSystem",false);a.prefs.values.put("windowBrightness",54);
        a.prefs.values.put(WindowBrightness.GUEST,true);
        a.applyPanelBrightness();level(a,.3f,"disabled ambient guest");check(a.sensors.current==null,"disabled sensor");
        a.prefs.values.put(WindowBrightness.AMBIENT,true);a.applyPanelBrightness();level(a,.54f,"startup fallback");
        check(a.sensors.current!=null && a.sensors.registrations==1,"registration");
        a.applyPanelBrightness();check(a.sensors.registrations==1,"duplicate registration");
        a.sensors.sample(0);level(a,.08f,"dim response");int writes=a.window.writes;
        a.sensors.sample(-1);a.sensors.sample(Float.NaN);a.sensors.sample(Float.POSITIVE_INFINITY);
        check(a.window.writes==writes,"invalid readings");a.sensors.sample(100);
        int room=AmbientLevel.next(100,8);level(a,room/100f,"room response");
        a.sensors.sample(120);level(a,room/100f,"hysteresis");
        a.resumed=false;a.applyPanelBrightness();level(a,-1,"pause kept brightness override");
        SensorEventListener retired=a.sensors.retired;check(a.sensors.current==null,"pause kept sensor");
        retired.onSensorChanged(new SensorEvent(100000));level(a,-1,"late sample");
        a.resumed=true;a.focus=false;a.applyPanelBrightness();level(a,-1,"unfocused override");
        check(a.sensors.current==null,"unfocused sensor");a.focus=true;a.pip=true;
        a.applyPanelBrightness();level(a,-1,"PiP override");
        a.pip=false;a.applyPanelBrightness();check(a.sensors.current!=null,"resume sensor");
        a.sensors.sample(0);level(a,.08f,"resumed sample");
        a.prefs.values.put(WindowBrightness.AMBIENT,false);a.applyPanelBrightness();level(a,.3f,"disable restores guest");
        check(a.sensors.current==null,"disable sensor");a.prefs.values.put(WindowBrightness.AMBIENT,true);
        a.sensors.present=false;a.applyPanelBrightness();check(a.sensors.current==null,"missing sensor");level(a,.54f,"missing fallback");
        a.sensors.present=true;a.sensors.permitted=false;a.applyPanelBrightness();check(a.sensors.current==null,"denied sensor");level(a,.54f,"denied fallback");
        a.prefs.values.put("windowBrightnessFollowSystem",true);a.applyPanelBrightness();level(a,-1,"system fallback");
        System.out.println("ambient lifecycle: "+checks+" checks passed");
    }
}
'''


class WindowAmbientTest(unittest.TestCase):
    @unittest.skipUnless(shutil.which("javac") and shutil.which("java"), "requires JDK")
    def test_foreground_sensor_ownership(self):
        main = (PANEL / "MainActivity.java").read_text()
        for signature in ("protected void onResume()", "protected void onPause()",
                          "public void onWindowFocusChanged(boolean hasFocus)",
                          "public void onPictureInPictureModeChanged(boolean small, android.content.res.Configuration config)"):
            self.assertIn("applyPanelBrightness();", method(main, signature))
        pause = method(main, "protected void onPause()")
        self.assertLess(pause.index("resumed = false;"), pause.index("applyPanelBrightness();"))
        panel = (PANEL / "PanelView.java").read_text()
        self.assertIn("((MainActivity) getContext()).applyPanelBrightness();", method(panel, "public void onBrightness("))
        window = (PANEL / "WindowBrightness.java").read_text()
        self.assertNotIn("Settings.System.put", window)
        self.assertNotIn("Settings.Global.put", window)
        owners = "package dev.idroid.panel;\n" + window[window.index("final class WindowBrightness {"):window.index("    static Switch controls(")] + "}\n"
        harness = HARNESS.replace("MAIN_APPLY", method(main, "void applyPanelBrightness()"))
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory)
            (path / "AmbientLifecycleTest.java").write_text(harness)
            (path / "WindowBrightness.java").write_text(owners)
            subprocess.run(["javac", "--release", "8", "-Xlint:-options", "-d", directory,
                            str(path / "AmbientLifecycleTest.java"), str(path / "WindowBrightness.java"),
                            str(PANEL / "AmbientLevel.java"), str(ROOT / "tests/android/AmbientLevelTest.java")],
                           check=True, timeout=30)
            subprocess.run(["java", "-cp", directory, "dev.idroid.panel.AmbientLevelTest"], check=True, timeout=20)
            subprocess.run(["java", "-cp", directory, "dev.idroid.panel.AmbientLifecycleTest"], check=True, timeout=20)


if __name__ == "__main__":
    unittest.main()
