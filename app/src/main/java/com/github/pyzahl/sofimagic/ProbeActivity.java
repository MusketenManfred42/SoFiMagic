package com.github.pyzahl.sofimagic;

import android.app.Activity;
import android.hardware.Camera;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.util.Pair;
import android.view.KeyEvent;
import android.widget.TextView;

import java.io.File;
import java.io.FileWriter;
import java.lang.reflect.Array;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.Date;
import java.util.Locale;

/**
 * SoFiProbe: liest per Reflection aus, was die Kamera-API im aktuellen Zustand anbietet
 * (unterstuetzte Verschlusszeiten, Silent-Shutter-Methoden usw.) und schreibt alles nach
 * SOFIPROBE/PROBE.TXT auf die SD-Karte. Aendert nichts dauerhaft: Silent-Einstellungen
 * werden testweise gesetzt und danach auf den Originalwert zurueckgestellt.
 */
public class ProbeActivity extends Activity {

    private static final String CAMERA_EX = "com.sony.scalar.hardware.CameraEx";

    private TextView view;
    private final Handler handler = new Handler();
    private FileWriter out;
    private String logPath = "(keine Logdatei)";
    private int lines = 0;
    private boolean started = false;
    private Object cameraEx;
    private Camera normal;
    private final StringBuilder mem = new StringBuilder();
    private final java.util.ArrayList<String> key = new java.util.ArrayList<String>();
    private String attempts = "";
    private boolean tried = false;
    private final java.util.ArrayList<String> ends = new java.util.ArrayList<String>();
    private boolean methodDump = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        view = new TextView(this);
        view.setTextSize(13);
        view.setPadding(16, 16, 16, 16);
        setContentView(view);
        try {
            openLog();
            line("onCreate erreicht " + now());
        } catch (Throwable t) {
            attempts += "onCreate FEHLER: " + describe(t) + "\n";
        }
        view.setText("SoFiProbe\n\nLog: " + logPath + "\n" + attempts + "\nStartet gleich ...");
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!started) {
            started = true;
            handler.postDelayed(new Runnable() {
                public void run() {
                    try {
                        runProbe();
                    } catch (Throwable t) {
                        view.setText("SoFiProbe ABSTURZ im Ablauf:\n" + describe(t) + "\n\nLog: " + logPath
                                + "\n" + attempts);
                    }
                }
            }, 800);
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        finish();
        return true;
    }

    // ------------------------------------------------------------------ Ablauf

    void runProbe() {
        openLog();
        line("SoFiProbe gestartet " + now());
        line("Build.MODEL=" + Build.MODEL + "  SDK=" + Build.VERSION.SDK_INT);
        try {
            openCamera();
            if (cameraEx != null) {
                inspect();
            }
        } catch (Throwable t) {
            line("FEHLER im Ablauf: " + describe(t));
        } finally {
            closeCamera();
        }
        line("SoFiProbe fertig " + now());
        closeLog();
        showSummary();
        handler.postDelayed(new Runnable() {
            public void run() {
                finish();
            }
        }, 90000);
    }

    private void openCamera() {
        try {
            Class<?> cx = Class.forName(CAMERA_EX);
            Class<?> oc = Class.forName(CAMERA_EX + "$OpenOptions");
            Method open = cx.getMethod("open", int.class, oc);
            cameraEx = open.invoke(null, 0, null);
            line("CameraEx.open: ok");
            normal = (Camera) invoke(cameraEx, "getNormalCamera", new Class<?>[0]);
        } catch (Throwable t) {
            line("CameraEx.open FEHLGESCHLAGEN: " + describe(t));
        }
    }

    private void closeCamera() {
        if (cameraEx != null) {
            try {
                invoke(cameraEx, "release", new Class<?>[0]);
                line("CameraEx.release: ok");
            } catch (Throwable t) {
                line("release FEHLER: " + describe(t));
            }
        }
    }

    private void inspect() {
        dumpMethods("CameraEx", cameraEx.getClass());

        String[] safe = {"getInhibitionInfo", "hasSupportedParameters", "getFlashStatus"};
        for (String name : safe) {
            try {
                line("CameraEx." + name + " = " + fmt(invoke(cameraEx, name, new Class<?>[0])));
            } catch (Throwable t) {
                line("CameraEx." + name + " !! " + describe(t));
            }
        }

        if (normal == null) {
            line("Kein normales Camera-Objekt, Abbruch der Parameterauswertung.");
            return;
        }

        Camera.Parameters cur = null;
        try {
            cur = normal.getParameters();
            line("Parameters (aktuell) flatten: " + cur.flatten());
        } catch (Throwable t) {
            line("getParameters FEHLER: " + describe(t));
        }

        Camera.Parameters sup = supportedParameters();
        if (sup != null) {
            try {
                line("Parameters (unterstuetzt) flatten: " + sup.flatten());
            } catch (Throwable t) {
                line("flatten(supported) FEHLER: " + describe(t));
            }
        }

        Object modCur = modifier(cur);
        Object modSup = modifier(sup);
        if (modCur != null) {
            dumpMethods("ParametersModifier", modCur.getClass());
            dumpGetters("MOD(aktuell)", modCur);
        }
        if (modSup != null) {
            dumpGetters("MOD(unterstuetzt)", modSup);
        }

        trySilentShutter();
        walkShutter();
    }

    /** Schaltet testweise Silent-Methoden auf true, liest neu aus und stellt den Originalwert wieder her. */
    private void trySilentShutter() {
        line("=== Phase 2: Silent-Methoden ===");
        Camera.Parameters p;
        Object m;
        try {
            p = normal.getParameters();
            m = modifier(p);
        } catch (Throwable t) {
            line("Phase 2 abgebrochen: " + describe(t));
            return;
        }
        if (m == null) {
            line("Phase 2: kein ParametersModifier.");
            return;
        }
        boolean found = false;
        for (Method setter : m.getClass().getMethods()) {
            String n = setter.getName();
            if (!n.startsWith("set") || !n.toLowerCase(Locale.US).contains("silent")) continue;
            Class<?>[] pt = setter.getParameterTypes();
            if (pt.length != 1 || pt[0] != boolean.class) {
                line("Silent-Methode mit anderer Signatur (nicht getestet): " + n);
                continue;
            }
            found = true;
            String rest = n.substring(3);
            Object original = null;
            Method getter = findGetter(m.getClass(), rest);
            if (getter != null) {
                try {
                    original = getter.invoke(m);
                } catch (Throwable t) {
                    line(n + ": Original nicht lesbar: " + describe(t));
                }
            }
            if (!(original instanceof Boolean)) {
                line(n + ": Originalwert unbekannt (" + fmt(original) + "), uebersprungen, um nichts zu veraendern.");
                continue;
            }
            line(n + ": Originalwert = " + original);
            try {
                setter.invoke(m, true);
                normal.setParameters(p);
                line(n + "(true) angewendet");
                Camera.Parameters sup = supportedParameters();
                Object modSup = modifier(sup);
                if (modSup != null) {
                    dumpGetters("MOD(unterstuetzt) mit " + n + "=true", modSup);
                }
                Object modNow = modifier(normal.getParameters());
                if (modNow != null) {
                    dumpGetters("MOD(aktuell) mit " + n + "=true", modNow);
                }
            } catch (Throwable t) {
                line(n + "(true) FEHLER: " + describe(t));
            } finally {
                try {
                    Camera.Parameters back = normal.getParameters();
                    Object mb = modifier(back);
                    setter.invoke(mb, original);
                    normal.setParameters(back);
                    line(n + ": Originalwert " + original + " wiederhergestellt");
                } catch (Throwable t) {
                    line(n + ": Wiederherstellen FEHLER: " + describe(t)
                            + "  -> Silent Shooting im Kameramenue pruefen!");
                }
            }
        }
        if (!found) {
            line("Keine setXxxSilentXxx(boolean)-Methode im ParametersModifier gefunden.");
        }
    }

    // ------------------------------------------------------------------ Phase 3

    private String currentSpeed() {
        try {
            Camera.Parameters p = normal.getParameters();
            return p.get("shutter-speed-nume") + "/" + p.get("shutter-speed-deno");
        } catch (Throwable t) {
            return "?";
        }
    }

    private double ratio(String s) {
        try {
            String[] a = s.split("/");
            return Double.parseDouble(a[0]) / Double.parseDouble(a[1]);
        } catch (Throwable t) {
            return Double.NaN;
        }
    }

    private void step(String name) {
        try {
            invoke(cameraEx, name, new Class<?>[0]);
        } catch (Throwable t) {
            line("  " + name + " FEHLER: " + describe(t));
        }
        try {
            Thread.sleep(200);
        } catch (InterruptedException ignored) {
        }
    }

    private boolean setSilent(boolean value) {
        try {
            Camera.Parameters p = normal.getParameters();
            Object m = modifier(p);
            m.getClass().getMethod("setSilentShutterMode", boolean.class).invoke(m, value);
            normal.setParameters(p);
            Object got = "?";
            try {
                Object now = modifier(normal.getParameters());
                Method g = findGetter(now.getClass(), "SilentShutterMode");
                if (g != null) got = g.invoke(now);
            } catch (Throwable t) {
                got = "nicht lesbar (" + describe(t) + ")";
            }
            line("Silent gesetzt auf " + value + ", Kamera meldet " + got);
            return true;
        } catch (Throwable t) {
            line("Silent setzen FEHLER: " + describe(t));
            return false;
        }
    }

    /** Geht die Verschlusszeiten Schritt fuer Schritt Richtung "langsam" durch und geht danach zurueck. */
    private void walk(String label) {
        String start = currentSpeed();
        line(label + " Start = " + start);
        double r0 = ratio(start);
        if (Double.isNaN(r0)) {
            line(label + " Verschlusszeit nicht lesbar, Abbruch.");
            return;
        }
        String slow = null, fast = null;
        step("decrementShutterSpeed");
        String a = currentSpeed();
        if (ratio(a) != r0 && !Double.isNaN(ratio(a))) {
            if (ratio(a) > r0) { slow = "decrementShutterSpeed"; fast = "incrementShutterSpeed"; }
            else { slow = "incrementShutterSpeed"; fast = "decrementShutterSpeed"; }
            step(ratio(a) > r0 ? "incrementShutterSpeed" : "decrementShutterSpeed");
        } else {
            step("incrementShutterSpeed");
            String b = currentSpeed();
            if (ratio(b) != r0 && !Double.isNaN(ratio(b))) {
                if (ratio(b) > r0) { slow = "incrementShutterSpeed"; fast = "decrementShutterSpeed"; }
                else { slow = "decrementShutterSpeed"; fast = "incrementShutterSpeed"; }
                step(ratio(b) > r0 ? "decrementShutterSpeed" : "incrementShutterSpeed");
            }
        }
        if (slow == null) {
            line(label + " increment/decrement ohne Wirkung (evtl. ist eine laufende Vorschau noetig).");
            return;
        }
        line(label + " Richtung langsam = " + slow + ", nach Pruefschritt zurueck bei " + currentSpeed());
        String last = currentSpeed();
        int count = 0, same = 0;
        for (int i = 0; i < 90 && same < 3; i++) {
            step(slow);
            String cur = currentSpeed();
            if (cur.equals(last)) {
                same++;
            } else {
                same = 0;
                count++;
                line(label + " Schritt " + count + ": " + cur);
                last = cur;
            }
        }
        line(label + " ENDE nach " + count + " Schritten, letzter Wert = " + last);
        for (int i = 0; i < count; i++) {
            step(fast);
        }
        line(label + " zurueckgestellt auf " + currentSpeed() + " (Start war " + start + ")");
    }

    private void walkShutter() {
        line("=== Phase 3: Verschlusszeiten-Lauf (Aufnahmemodus M noetig) ===");
        try {
            if (!setSilent(false)) return;
            walk("[mechanisch]");
            if (setSilent(true)) {
                walk("[silent]");
            }
        } catch (Throwable t) {
            line("Phase 3 FEHLER: " + describe(t));
        } finally {
            setSilent(false);
        }
    }

    // ------------------------------------------------------------------ Reflection

    private Camera.Parameters supportedParameters() {
        try {
            return (Camera.Parameters) invoke(cameraEx, "getSupportedParameters", new Class<?>[0]);
        } catch (Throwable t) {
            line("getSupportedParameters FEHLER: " + describe(t));
            return null;
        }
    }

    private Object modifier(Camera.Parameters params) {
        if (params == null) return null;
        try {
            return invoke(cameraEx, "createParametersModifier", new Class<?>[]{Camera.Parameters.class}, params);
        } catch (Throwable t) {
            line("createParametersModifier FEHLER: " + describe(t));
            return null;
        }
    }

    private static Object invoke(Object target, String name, Class<?>[] types, Object... args) throws Exception {
        Method m = target.getClass().getMethod(name, types);
        m.setAccessible(true);
        return m.invoke(target, args);
    }

    private static Method findGetter(Class<?> c, String rest) {
        String[] candidates = {"get" + rest, "is" + rest};
        for (String name : candidates) {
            try {
                Method g = c.getMethod(name);
                g.setAccessible(true);
                return g;
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private void dumpMethods(String label, Class<?> c) {
        methodDump = true;
        line("--- Methoden " + label + " (" + c.getName() + ") ---");
        Method[] ms = c.getMethods();
        Arrays.sort(ms, new Comparator<Method>() {
            public int compare(Method a, Method b) {
                int r = a.getName().compareTo(b.getName());
                return r != 0 ? r : a.toString().compareTo(b.toString());
            }
        });
        for (Method m : ms) {
            if (m.getDeclaringClass() == Object.class) continue;
            StringBuilder sb = new StringBuilder();
            sb.append(m.getReturnType().getSimpleName()).append(' ').append(m.getName()).append('(');
            Class<?>[] pt = m.getParameterTypes();
            for (int i = 0; i < pt.length; i++) {
                if (i > 0) sb.append(", ");
                sb.append(pt[i].getSimpleName());
            }
            sb.append(')');
            line(sb.toString());
        }
        methodDump = false;
    }

    private void dumpGetters(String label, Object o) {
        line("--- Getter " + label + " ---");
        Method[] ms = o.getClass().getMethods();
        Arrays.sort(ms, new Comparator<Method>() {
            public int compare(Method a, Method b) {
                return a.getName().compareTo(b.getName());
            }
        });
        for (Method m : ms) {
            if (m.getDeclaringClass() == Object.class) continue;
            if (m.getParameterTypes().length != 0) continue;
            String n = m.getName();
            if (!(n.startsWith("get") || n.startsWith("is") || n.startsWith("has"))) continue;
            try {
                m.setAccessible(true);
                line(label + " " + n + " = " + fmt(m.invoke(o)));
            } catch (Throwable t) {
                line(label + " " + n + " !! " + describe(t));
            }
        }
    }

    private static String fmt(Object o) {
        if (o == null) return "null";
        if (o instanceof Pair) {
            Pair<?, ?> pr = (Pair<?, ?>) o;
            return "(" + fmt(pr.first) + "," + fmt(pr.second) + ")";
        }
        if (o.getClass().isArray()) {
            int n = Array.getLength(o);
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < n && i < 300; i++) {
                if (i > 0) sb.append(", ");
                sb.append(fmt(Array.get(o, i)));
            }
            if (n > 300) sb.append(", ...(").append(n).append(" insgesamt)");
            return sb.append("]").toString();
        }
        if (o instanceof Collection) {
            Collection<?> c = (Collection<?>) o;
            StringBuilder sb = new StringBuilder("[");
            int i = 0;
            for (Object e : c) {
                if (i > 0) sb.append(", ");
                if (i >= 300) {
                    sb.append("...(").append(c.size()).append(" insgesamt)");
                    break;
                }
                sb.append(fmt(e));
                i++;
            }
            return sb.append("]").toString();
        }
        return String.valueOf(o);
    }

    private static String describe(Throwable t) {
        Throwable c = t;
        if (t instanceof InvocationTargetException && t.getCause() != null) c = t.getCause();
        return c.getClass().getName() + ": " + c.getMessage();
    }

    // ------------------------------------------------------------------ Logging

    private static String now() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
    }

    private void openLog() {
        if (out != null || tried) return;
        tried = true;
        String[] roots = {
                Environment.getExternalStorageDirectory().getAbsolutePath(),
                "/storage/sdcard0",
                "/mnt/sdcard",
                "/sdcard"
        };
        // Ordnernamen mit hoechstens 8 Zeichen (wie SOFIMAGI, PMCADEMO); SOFIMAGI existiert bereits
        String[] dirs = {"SOFIPROB", "SOFIMAGI"};
        for (String root : roots) {
            for (String d : dirs) {
                try {
                    File dir = new File(root, d);
                    if (!dir.exists() && !dir.mkdirs()) {
                        attempts += root + "/" + d + ": mkdir fehlgeschlagen\n";
                        continue;
                    }
                    File f = new File(dir, "PROBE.TXT");
                    out = new FileWriter(f, true);
                    logPath = f.getAbsolutePath();
                    attempts += root + "/" + d + ": OK\n";
                    return;
                } catch (Throwable t) {
                    attempts += root + "/" + d + ": " + describe(t) + "\n";
                }
            }
        }
    }

    private void closeLog() {
        if (out != null) {
            try {
                out.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private void line(String s) {
        lines++;
        mem.append(s).append('\n');
        if (s.contains("ENDE nach") || s.contains("ohne Wirkung") || s.contains("Abbruch")) ends.add(s);
        String lower = s.toLowerCase(Locale.US);
        if (!methodDump && (lower.contains("shutterspeed") || lower.contains("silent") || lower.contains("fehler")
                || lower.contains("!!"))) {
            if (key.size() < 40) key.add(s.length() > 110 ? s.substring(0, 110) + "..." : s);
        }
        if (out != null) {
            try {
                out.write(s);
                out.write("\n");
                out.flush();
            } catch (Throwable ignored) {
            }
        }
    }

    private void showSummary() {
        StringBuilder sb = new StringBuilder();
        sb.append("SoFiProbe fertig, ").append(lines).append(" Zeilen\nLog: ").append(logPath).append("\n")
                .append(attempts).append("\n");
        int shown = 0;
        for (String e : ends) {
            sb.append(e).append('\n');
            shown++;
        }
        for (String k : key) {
            if (shown++ >= 14) break;
            sb.append(k).append('\n');
        }
        sb.append("\nTaste beendet, sonst Ende nach 90 s.");
        view.setText(sb.toString());
    }
}
