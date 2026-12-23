package im.manus.plugins;

import android.accessibilityservice.AccessibilityService;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.Toast;
import im.manus.universalhost.IPlugin;
import im.manus.universalhost.ISettingsProvider;
import im.manus.universalhost.SettingItem;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * BtMic — переключатель канала микрофона: обычный микрофон телефона или микрофон Bluetooth-гарнитуры
 * (как при звонке, профиль HFP/SCO). Нужен, чтобы диктовать в Gboard (и любую другую программу) через
 * гарнитуру, например электронную сигарету с микрофоном.
 *
 * Режимы:
 *  - «Выключен» — микрофон обычный, модуль ничего не делает;
 *  - «Включён» — микрофон гарнитуры держится всё время, пока включён модуль;
 *  - «Авто» — микрофон гарнитуры включается, когда в клавиатуре нажимают значок голосового ввода, и
 *    отпускается, когда клавиатура закрылась или вышло время.
 *
 * Переключить вручную: действие «Переключить сейчас» в настройках или execute() из других модулей
 * (execute({"action": "on" | "off" | "toggle"}), по умолчанию toggle; возвращает "on" или "off").
 *
 * Android 12+: setCommunicationDevice; раньше — Bluetooth SCO (startBluetoothSco). Нужно разрешение хоста
 * MODIFY_AUDIO_SETTINGS. Пока микрофон гарнитуры включён, звук в самой гарнитуре «телефонного» качества.
 */
public class BtMicModule implements IPlugin, ISettingsProvider {

    private static final String PREFS = "module_BtMic";

    private static final int MODE_OFF = 0;
    private static final int MODE_ON = 1;
    private static final int MODE_AUTO = 2;

    private static final long POLL_MS = 150L;
    private static final long CONNECT_MS = 4000L;
    private static final long WATCH_MS = 2000L;
    private static final long IME_GRACE_MS = 3000L;     // клавиатура может мигнуть при переходе в голосовой ввод
    private static final int LOG_MAX = 25;

    // подписи значка голосового ввода и экрана диктовки в разных клавиатурах и языках (нижний регистр, часть слова)
    private static final String[] VOICE_WORDS = {
        "голосов", "микрофон", "диктов", "говорите", "слушаю", "голосом",
        "voice", "microphone", "dictat", "speak now", "listening",
    };

    private AccessibilityService svc;
    private Handler main;
    private SharedPreferences sp;
    private boolean active;

    private int mode;
    private String name = "";
    private long timeoutMs;
    private boolean notify;

    private boolean held;                   // модуль сейчас держит микрофон гарнитуры
    private boolean connecting;
    private int savedMode = AudioManager.MODE_NORMAL;
    private long heldAt;
    private long imeGoneAt;
    private boolean imeSeen;
    private final ArrayDeque<String> log = new ArrayDeque<String>();

    // ---------------------------------------------------------------- IPlugin

    @Override public String getName() { return "BtMic"; }
    @Override public int getVersion() { return 1; }
    @Override public String getDescription() {
        return "Микрофон Bluetooth-гарнитуры для голосового ввода: выключен, включён или авто";
    }
    @Override public String getIconName() { return "ic_launcher"; }

    @Override
    public void init(Context context) {
        stop();
        if (!(context instanceof AccessibilityService)) return;
        svc = (AccessibilityService) context;
        main = new Handler(Looper.getMainLooper());
        sp = svc.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        loadConfig();
        active = true;
        if (mode == MODE_ON) hold("модуль включён в режиме «Включён»");
    }

    @Override
    public void stop() {
        release();
        active = false;
        if (main != null) main.removeCallbacksAndMessages(null);
        svc = null;
    }

    @Override
    public Object execute(Map<String, ?> data) {
        if (!active || svc == null) return null;
        Object a = data == null ? null : data.get("action");
        final String action = a instanceof String ? (String) a : "toggle";
        Runnable r = new Runnable() {
            @Override public void run() {
                if ("on".equals(action)) hold("команда другого модуля");
                else if ("off".equals(action)) release();
                else toggle();
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) r.run(); else main.post(r);
        return held || connecting ? "on" : "off";
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event, AccessibilityService service) {
        if (!active || event == null || mode != MODE_AUTO) return;
        int t = event.getEventType();
        if (t != AccessibilityEvent.TYPE_VIEW_CLICKED && t != AccessibilityEvent.TYPE_VIEW_LONG_CLICKED
                && t != AccessibilityEvent.TYPE_ANNOUNCEMENT && t != AccessibilityEvent.TYPE_VIEW_SELECTED) return;
        String pkg = String.valueOf(event.getPackageName());
        if (!isImePackage(pkg)) return;
        String text = eventText(event);
        remember(typeName(t) + " " + pkg + ": " + text);
        if (!matchesVoice(text)) return;
        if (held) { heldAt = SystemClock.uptimeMillis(); return; }
        hold("голосовой ввод в клавиатуре");
    }

    // ---------------------------------------------------------------- настройки

    private static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }

    private void loadConfig() {
        mode = clamp(sp.getInt("mode", MODE_AUTO), MODE_OFF, MODE_AUTO);
        String n = sp.getString("name", "");
        name = n == null ? "" : n.trim().toLowerCase();
        timeoutMs = clamp(sp.getInt("timeout", 90), 15, 600) * 1000L;
        notify = sp.getBoolean("notify", true);
    }

    @Override
    public List<SettingItem> getSettingsSchema() {
        List<SettingItem> l = new ArrayList<SettingItem>();
        l.add(SettingItem.section("🎙 Микрофон"));
        l.add(SettingItem.choice("mode", "🎙 Режим", "Авто: включается, когда в клавиатуре нажат голосовой ввод",
                Arrays.asList("Выключен (обычный микрофон)", "Включён (всегда гарнитура)", "Авто (при голосовом вводе)"), MODE_AUTO));
        l.add(SettingItem.text("name", "🏷 Имя гарнитуры", "Часть имени из списка Bluetooth; пусто — любая подключённая", ""));
        l.add(SettingItem.slider("timeout", "⏱ В режиме «Авто» держать не дольше, сек", "Потом микрофон отпускается, даже если клавиатура открыта", 15, 600, 15, 90));
        l.add(SettingItem.toggle("notify", "💬 Сообщать о переключении", "Короткое сообщение внизу экрана", true));
        l.add(SettingItem.action("toggle", "🔁 Переключить сейчас", "Гарнитура ↔ обычный микрофон"));
        l.add(SettingItem.section("🧪 Проверка"));
        l.add(SettingItem.action("diag", "🔍 Какие гарнитуры видит модуль", "Список микрофонов для звонков и какой сейчас выбран"));
        l.add(SettingItem.action("events", "🔎 Что модуль видел в клавиатуре", "Последние нажатия в окне клавиатуры: нажми голосовой ввод, потом сюда"));
        return l;
    }

    @Override
    public void onSettingChanged(String key) {
        if (svc == null || !active) return;
        if ("toggle".equals(key)) { toggle(); return; }
        if ("diag".equals(key)) { report(diagText()); return; }
        if ("events".equals(key)) { report(eventsText()); return; }
        int before = mode;
        loadConfig();
        if (mode == MODE_ON && !held) hold("режим «Включён»");
        if (mode == MODE_OFF || (before == MODE_ON && mode == MODE_AUTO)) release();
    }

    @Override
    public Bitmap createIcon(int size) {
        Bitmap b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        float s = size;
        p.setColor(Color.rgb(64, 156, 255));
        c.drawRoundRect(new RectF(s * 0.36f, s * 0.12f, s * 0.64f, s * 0.58f), s * 0.14f, s * 0.14f, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(s * 0.06f);
        p.setStrokeCap(Paint.Cap.ROUND);
        c.drawArc(new RectF(s * 0.26f, s * 0.28f, s * 0.74f, s * 0.70f), 0, 180, false, p);
        c.drawLine(s * 0.5f, s * 0.70f, s * 0.5f, s * 0.84f, p);
        c.drawLine(s * 0.36f, s * 0.86f, s * 0.64f, s * 0.86f, p);
        return b;
    }

    // ---------------------------------------------------------------- микрофон

    private AudioManager audio() {
        return svc == null ? null : (AudioManager) svc.getSystemService(Context.AUDIO_SERVICE);
    }

    private void toggle() {
        if (held || connecting) { release(); say("микрофон обычный"); }
        else hold("переключено вручную");
    }

    private List<AudioDeviceInfo> headsets(AudioManager am) {
        List<AudioDeviceInfo> out = new ArrayList<AudioDeviceInfo>();
        if (Build.VERSION.SDK_INT < 31) return out;
        for (AudioDeviceInfo d : am.getAvailableCommunicationDevices()) {
            int t = d.getType();
            if (t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || t == AudioDeviceInfo.TYPE_BLE_HEADSET) out.add(d);
        }
        return out;
    }

    private AudioDeviceInfo pick(AudioManager am) {
        for (AudioDeviceInfo d : headsets(am)) {
            if (name.length() == 0 || String.valueOf(d.getProductName()).toLowerCase().contains(name)) return d;
        }
        return null;
    }

    @SuppressWarnings("deprecation")
    private void hold(String why) {
        if (held || connecting) return;
        AudioManager am = audio();
        if (am == null) return;
        String label;
        try {
            savedMode = am.getMode();
            if (Build.VERSION.SDK_INT >= 31) {
                AudioDeviceInfo d = pick(am);
                if (d == null) {
                    say(name.length() == 0 ? "Bluetooth-гарнитура с микрофоном не подключена"
                            : "не нашёл подключённую гарнитуру «" + name + "»");
                    return;
                }
                label = String.valueOf(d.getProductName());
                am.setMode(AudioManager.MODE_IN_COMMUNICATION);
                if (!am.setCommunicationDevice(d)) {
                    am.setMode(savedMode);
                    say("Android не дал включить микрофон «" + label + "»");
                    return;
                }
            } else {
                if (!am.isBluetoothScoAvailableOffCall()) { say("этот телефон не даёт включить микрофон гарнитуры вне звонка"); return; }
                label = "гарнитура";
                am.setMode(AudioManager.MODE_IN_COMMUNICATION);
                am.startBluetoothSco();
                am.setBluetoothScoOn(true);
            }
        } catch (SecurityException e) {
            say("нет разрешения на управление звуком — поставь свежий APK хоста");
            return;
        } catch (Throwable t) {
            say("не удалось включить Bluetooth-микрофон: " + t);
            return;
        }
        connecting = true;
        heldAt = SystemClock.uptimeMillis();
        imeSeen = false;
        imeGoneAt = 0;
        remember("включаю: " + why);
        waitReady(am, label, SystemClock.uptimeMillis());
    }

    @SuppressWarnings("deprecation")
    private boolean ready(AudioManager am) {
        if (Build.VERSION.SDK_INT >= 31) {
            AudioDeviceInfo d = am.getCommunicationDevice();
            if (d == null) return false;
            int t = d.getType();
            return t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || t == AudioDeviceInfo.TYPE_BLE_HEADSET;
        }
        return am.isBluetoothScoOn();
    }

    private void waitReady(final AudioManager am, final String label, final long since) {
        if (!active || !connecting) return;
        if (ready(am)) {
            connecting = false;
            held = true;
            say("микрофон: " + label);
            if (mode == MODE_AUTO) main.postDelayed(watch, WATCH_MS);
            return;
        }
        if (SystemClock.uptimeMillis() - since > CONNECT_MS) {
            release();
            say("гарнитура не включила микрофон за " + (CONNECT_MS / 1000) + " с");
            return;
        }
        main.postDelayed(new Runnable() {
            @Override public void run() { waitReady(am, label, since); }
        }, POLL_MS);
    }

    /** Режим «Авто»: отпускает микрофон, когда клавиатура закрылась или вышло время. */
    private final Runnable watch = new Runnable() {
        @Override public void run() {
            if (!held || mode != MODE_AUTO) return;
            long now = SystemClock.uptimeMillis();
            if (imeVisible()) { imeSeen = true; imeGoneAt = 0; }
            else if (imeGoneAt == 0) imeGoneAt = now;
            boolean imeClosed = imeSeen && imeGoneAt != 0 && now - imeGoneAt > IME_GRACE_MS;
            if (now - heldAt > timeoutMs || imeClosed) {
                release();
                say("микрофон обычный");
                return;
            }
            if (main != null) main.postDelayed(this, WATCH_MS);
        }
    };

    @SuppressWarnings("deprecation")
    private void release() {
        if (!held && !connecting) return;
        held = false;
        connecting = false;
        if (main != null) main.removeCallbacks(watch);
        remember("отпускаю микрофон");
        AudioManager am = audio();
        if (am == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                am.clearCommunicationDevice();
            } else {
                am.setBluetoothScoOn(false);
                am.stopBluetoothSco();
            }
            am.setMode(savedMode);
        } catch (Throwable ignored) { }
    }

    // ---------------------------------------------------------------- клавиатура

    private boolean imeVisible() {
        if (svc == null) return false;
        try {
            for (AccessibilityWindowInfo w : svc.getWindows()) {
                if (w.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD) return true;
            }
        } catch (Throwable ignored) { }
        return false;
    }

    private boolean isImePackage(String pkg) {
        if (svc == null || pkg == null) return false;
        try {
            String cur = android.provider.Settings.Secure.getString(svc.getContentResolver(),
                    android.provider.Settings.Secure.DEFAULT_INPUT_METHOD);
            if (cur != null && cur.startsWith(pkg + "/")) return true;
        } catch (Throwable ignored) { }
        return pkg.contains("inputmethod") || pkg.contains("keyboard");
    }

    private static String eventText(AccessibilityEvent e) {
        StringBuilder sb = new StringBuilder();
        if (e.getContentDescription() != null) sb.append(e.getContentDescription());
        for (CharSequence t : e.getText()) {
            if (t == null) continue;
            if (sb.length() > 0) sb.append(" | ");
            sb.append(t);
        }
        return sb.toString();
    }

    private static boolean matchesVoice(String text) {
        String s = text.toLowerCase();
        for (String w : VOICE_WORDS) if (s.contains(w)) return true;
        return false;
    }

    private static String typeName(int t) {
        switch (t) {
            case AccessibilityEvent.TYPE_VIEW_CLICKED: return "нажатие";
            case AccessibilityEvent.TYPE_VIEW_LONG_CLICKED: return "долгое";
            case AccessibilityEvent.TYPE_ANNOUNCEMENT: return "объявление";
            case AccessibilityEvent.TYPE_VIEW_SELECTED: return "выбор";
            default: return "событие " + t;
        }
    }

    // ---------------------------------------------------------------- отчёты

    private void remember(String line) {
        log.addLast(line.length() > 160 ? line.substring(0, 160) + "…" : line);
        while (log.size() > LOG_MAX) log.removeFirst();
    }

    @SuppressWarnings("deprecation")
    private String diagText() {
        AudioManager am = audio();
        if (am == null) return "BtMic: звук недоступен";
        StringBuilder sb = new StringBuilder("BtMic: режим ")
                .append(mode == MODE_OFF ? "«Выключен»" : mode == MODE_ON ? "«Включён»" : "«Авто»")
                .append(name.length() > 0 ? ", имя «" + name + "»" : "")
                .append(held ? ", микрофон гарнитуры включён" : connecting ? ", подключаю гарнитуру" : ", микрофон обычный")
                .append('\n');
        if (Build.VERSION.SDK_INT >= 31) {
            List<AudioDeviceInfo> l = headsets(am);
            if (l.isEmpty()) sb.append("Гарнитур с микрофоном не видно (подключи по Bluetooth; нужна поддержка звонков)\n");
            for (AudioDeviceInfo d : l) {
                sb.append("• ").append(d.getProductName())
                        .append(d.getType() == AudioDeviceInfo.TYPE_BLE_HEADSET ? " (LE Audio)" : " (звонки, SCO)");
                if (name.length() > 0 && String.valueOf(d.getProductName()).toLowerCase().contains(name)) sb.append(" ← выбрана");
                sb.append('\n');
            }
            AudioDeviceInfo cur = am.getCommunicationDevice();
            sb.append("Сейчас для разговора: ").append(cur == null ? "—" : cur.getProductName() + " (тип " + cur.getType() + ")");
        } else {
            sb.append("Android ").append(Build.VERSION.RELEASE).append(": гарнитура выбирается системой (последняя подключённая)\n")
                    .append("Микрофон гарнитуры вне звонка: ").append(am.isBluetoothScoAvailableOffCall() ? "можно" : "нельзя")
                    .append("\nSCO сейчас: ").append(am.isBluetoothScoOn() ? "включён" : "выключен");
        }
        return sb.toString();
    }

    private String eventsText() {
        if (log.isEmpty()) {
            return "BtMic: в клавиатуре пока ничего не видно. Режим должен быть «Авто»; открой клавиатуру, нажми голосовой ввод и вернись сюда";
        }
        StringBuilder sb = new StringBuilder("BtMic: последние события (" + log.size() + "):\n");
        Iterator<String> it = log.descendingIterator();
        while (it.hasNext()) sb.append(it.next()).append('\n');
        return sb.toString().trim();
    }

    private void report(String text) {
        try {
            ClipboardManager cm = (ClipboardManager) svc.getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("BtMic", text));
            text += "\n(скопировано в буфер обмена)";
        } catch (Throwable ignored) { }
        toastNow(text);
    }

    private void say(String text) {
        remember(text);
        if (notify) toastNow("🎙 " + text);
    }

    private void toastNow(final String text) {
        if (svc == null || main == null) return;
        final Context c = svc;
        main.post(new Runnable() {
            @Override public void run() {
                try { im.manus.universalhost.HostToast.show(c, text, Toast.LENGTH_LONG); } catch (Throwable ignored) { }
            }
        });
    }
}
