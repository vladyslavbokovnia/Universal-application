package im.manus.plugins;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.drawable.Drawable;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.IntentFilter;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.graphics.RectF;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.ToneGenerator;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import im.manus.universalhost.IPlugin;
import im.manus.universalhost.ISettingsProvider;
import im.manus.universalhost.ISettingsViewProvider;
import im.manus.universalhost.CoreAccessibilityService;
import im.manus.universalhost.IKeyHandler;
import im.manus.universalhost.IMotionHandler;
import im.manus.universalhost.SettingItem;
import im.manus.universalhost.ShizukuBridge;

import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Джойстики: геймпад и Bluetooth-пульт в одном модуле. Кнопки читаются из ядра через Shizuku (getevent), работает и с выключенным
 * экраном; у геймпада есть ещё два канала службы специальных возможностей (кнопки и, на Android 14+, оси). События одной кнопки из
 * разных каналов склеиваются.
 * У каждой кнопки три действия: одно, двойное, долгое нажатие. Одна схема (вкладки «Геймпад» и «Пульт»), одна таблица действий:
 * команды плеера (ap:), медиа, система, приложения, профили, папки закладок, Linux, циферблат.
 * Геймпад: четыре профиля (основной и три «для выбранных приложений»), стики как четыре кнопки каждый, курки и крестовина, стик-циферблат.
 * Пульт: «указка» различается по жесту (тап, свайп), «прыжок указки» выдаёт долгое нажатие, контексты «активная программа» (будильник),
 * настройка «Забирать пульт у Android» (помощник Grab через Shizuku, EVIOCGRAB).
 * Команды плеера идут тем же путём, что у пульта: закрытый doPerform модуля «Аудиоплеер» (без плеера: обычные медиа-команды).
 * Мост в Linux: сервер 127.0.0.1:8765 (строки «ИМЯ press|double|long»), общий для геймпада и пульта.
 * Старые модули «Геймпад» и «BtRemote» остаются: их настройки переносятся сюда при первом запуске, на время работы этого модуля их нужно выключить.
 */
public class JoysticksModule implements IPlugin, ISettingsProvider, ISettingsViewProvider, IKeyHandler, IMotionHandler {

    private static final String NAME = "Joysticks";
    private static final String PREFS = "module_" + NAME;
    private static final String PLAYER_LIVE_KEY = "manus.audioplayer.live";
    /**
     * Контекст «активная программа». Пока в System properties есть метка liveKey, кнопки работают в режиме этой программы:
     * назначения берутся из её собственной таблицы (fns — что можно назначать), а одиночное нажатие без назначения выполняет fallback.
     */
    private static final class Ctx {
        final String id, label, liveKey, fallback;
        final String[][] fns;
        Ctx(String id, String label, String liveKey, String fallback, String[][] fns) {
            this.id = id; this.label = label; this.liveKey = liveKey; this.fallback = fallback; this.fns = fns;
        }
    }

    /** Известные активные программы. Новая программа: строка здесь + метка liveKey в System properties, пока она активна. */
    private static final Ctx[] CTXS = {
            new Ctx("alarm", "⏰ Будильник звонит", "manus.alarmclock.ringing", "alarm_snooze",
                    new String[][]{{"alarm_snooze", "💤 Отложить"}, {"alarm_dismiss", "⏹ Выключить"}}),
    };

    /** id функции, подпись (эмодзи в начале рисуется на схеме). "ap:<id>" — команда модуля «Аудиоплеер». */
    private static final String[][] FNS = {
            {"play_pause", "⏯ Пауза / воспроизведение"}, {"next", "⏭ Следующий трек"},
            {"prev", "⏮ Предыдущий трек"}, {"ff", "⏩ Перемотка вперёд"}, {"rw", "⏪ Перемотка назад"},
            {"vol_up", "🔊 Громкость +"}, {"vol_down", "🔉 Громкость −"},
            {"ap:play_pause", "▶️ Плеер: пауза / пуск"}, {"ap:next", "➡️ Плеер: следующий трек"},
            {"ap:prev", "⬅️ Плеер: предыдущий трек"}, {"ap:seek_back", "↩️ Плеер: назад на шаг"},
            {"ap:seek_fwd", "↪️ Плеер: вперёд на шаг"}, {"ap:later", "🕓 Плеер: послушать позже"},
            {"ap:fav", "⭐ Плеер: в избранное"}, {"ap:pl_switch", "🔀 Плеер: сменить список"},
            {"ap:say", "🗣 Плеер: назвать трек"}, {"ap:say_pct", "📊 Плеер: сколько прослушано"},
            {"ap:speed_up", "🐇 Плеер: быстрее"}, {"ap:speed_down", "🐢 Плеер: медленнее"},
            {"ap:speed_reset", "🎚 Плеер: скорость 1×"}, {"ap:reverse", "🔃 Плеер: обратный порядок"},
            {"ap:stop_after", "🛑 Плеер: стоп после трека"}, {"ap:lock", "🔒 Плеер: блок касаний"},
            {"ap:auto_delete", "🗑 Плеер: автоудаление (вкл/выкл)"},
            {"ap:undelete", "↩ Плеер: отменить удаление"}, {"ap:bookmark", "🔖 Плеер: закладка (поставить / перейти)"},
            {"ap:yt_like", "👍 Плеер: лайк на YouTube"}, {"ap:yt_sub", "📺 Плеер: подписаться на канал"},
            {"dial", "🕒 Циферблат: стрелки → 0/25/50/75% трека"},
            {"play", "▶ Воспроизведение"}, {"pause", "⏸ Пауза"}, {"stop", "⏹ Стоп"}, {"mute", "🔇 Без звука"},
            {"seek_fwd", "⏭ Перемотка на шаг вперёд (медиасессия)"}, {"seek_back", "⏮ Перемотка на шаг назад (медиасессия)"},
            {"back", "◀️ Назад"}, {"home", "🏠 Домой"}, {"recents", "🗂 Недавние"}, {"notifications", "🔔 Шторка уведомлений"},
            {"quick_settings", "⚙️ Быстрые настройки"}, {"lock", "🔒 Экран: выключить / включить"}, {"screenshot", "📸 Скриншот"},
            {"power", "⏻ Меню питания"}, {"flashlight", "🔦 Фонарик"},
            {"swipe_up", "⬆️ Прокрутка вниз (свайп вверх)"}, {"swipe_down", "⬇️ Прокрутка вверх (свайп вниз)"},
            {"br:scroll_down", "⏬ Браузер: экран вниз"}, {"br:scroll_up", "⏫ Браузер: экран вверх"},
            {"br:scroll_top", "🔝 Браузер: в начало"}, {"br:scroll_bottom", "🔚 Браузер: в конец"},
            {"br:next_tab", "📑 Браузер: следующая вкладка"}, {"br:prev_tab", "📄 Браузер: предыдущая вкладка"},
            {"br:reload", "🔄 Браузер: обновить"},
            {"profile_next", "🔁 Профиль: следующий"}, {"profile_1", "1️⃣ Профиль 1"}, {"profile_2", "2️⃣ Профиль 2"},
            {"profile_3", "3️⃣ Профиль 3"}, {"profile_linux", "🐧 Режим Linux (все кнопки в Linux)"}, {"profile_auto", "🅰️ Профиль: автоматически"},
    };
    // Действий будильника (отложить, выключить) здесь нет: они назначаются отдельно, «при звонке» (CTXS), на ту же кнопку,
    // что и функция плеера, и не отнимают её.

    /** Типы нажатия: S — одно, D — двойное, L — долгое. */
    private static final String[] G = {"S", "D", "L"};
    private static final String[] G_NAME = {"Одно нажатие", "Двойное нажатие", "Долгое нажатие"};

    // ------------------------------------------------------------------ геймпад: схема, профили, действия по умолчанию

    private static final int APP_PROFILES = 4;             // 0 основной, 1..3 для выбранных приложений
    private static final int PROF_LINUX = 4;               // «Linux»: все кнопки идут в Linux, назначенная в этом профиле кнопка перекрывает
    private static final int PROFILES = 5;                 // профили, которые выбираются кнопкой (0..4)
    private static final int PROF_ALARM = 5;               // «Будильник»: включается сам, пока звонит; здесь только правка его таблицы
    private static final int CH_SERVICE = 0, CH_MOTION = 2, CH_EVDEV = 3;   // каналы ввода (номер бита): служба, оси службы, getevent

    /** Кнопки геймпада на схеме: имя, подпись, x, y, радиус, цвет (0 серый, 1 зелёный, 2 красный, 3 синий, 4 жёлтый); поле 1000 × 1250. */
    private static final Object[][] PAD_SLOTS = {
            {"BUTTON_L2", "L2", 190, 75, 62, 0}, {"BUTTON_R2", "R2", 810, 75, 62, 0},
            {"BUTTON_L1", "L1", 190, 215, 62, 0}, {"BUTTON_R1", "R1", 810, 215, 62, 0},
            {"BUTTON_MODE", "◉", 500, 150, 58, 0}, {"BUTTON_SELECT", "⏴", 385, 300, 48, 0}, {"BUTTON_START", "⏵", 615, 300, 48, 0},
            {"LS_UP", "▲", 230, 500, 46, 0}, {"LS_LEFT", "◀", 90, 640, 46, 0}, {"BUTTON_THUMBL", "LS", 230, 640, 72, 0},
            {"LS_RIGHT", "▶", 370, 640, 46, 0}, {"LS_DOWN", "▼", 230, 780, 46, 0},
            {"BUTTON_Y", "Y", 790, 390, 62, 4}, {"BUTTON_X", "X", 680, 500, 62, 3}, {"BUTTON_B", "B", 900, 500, 62, 2}, {"BUTTON_A", "A", 790, 610, 62, 1},
            {"DPAD_UP", "▲", 230, 905, 50, 0}, {"DPAD_LEFT", "◀", 115, 1010, 50, 0}, {"DPAD_RIGHT", "▶", 345, 1010, 50, 0}, {"DPAD_DOWN", "▼", 230, 1115, 50, 0},
            {"RS_UP", "▲", 730, 870, 46, 0}, {"RS_LEFT", "◀", 590, 1010, 46, 0}, {"BUTTON_THUMBR", "RS", 730, 1010, 72, 0},
            {"RS_RIGHT", "▶", 870, 1010, 46, 0}, {"RS_DOWN", "▼", 730, 1150, 46, 0},
    };

    /** Действия геймпада по умолчанию (основной профиль): «<кнопка>#<тип>» -> функция. Команды плеера, если он запущен, иначе обычные медиа-команды. */
    private static final Map<String, String> GDEF = new HashMap<String, String>();
    private static void gdef(String name, String g, String fn) { GDEF.put("G|" + name + "#" + g, fn); }
    static {
        gdef("BUTTON_A", "S", "ap:play_pause");
        gdef("BUTTON_B", "S", "back");
        gdef("DPAD_LEFT", "S", "ap:prev");
        gdef("DPAD_LEFT", "L", "ap:seek_back");
        gdef("DPAD_RIGHT", "S", "ap:next");
        gdef("DPAD_RIGHT", "L", "ap:seek_fwd");
        gdef("DPAD_UP", "S", "vol_up");
        gdef("DPAD_DOWN", "S", "vol_down");
        gdef("BUTTON_L1", "S", "ap:seek_back");
        gdef("BUTTON_R1", "S", "ap:seek_fwd");
        gdef("BUTTON_START", "S", "recents");
        gdef("BUTTON_SELECT", "S", "home");
        gdef("BUTTON_MODE", "S", "notifications");
        gdef("BUTTON_MODE", "L", "lock");
        gdef("BUTTON_THUMBL", "S", "flashlight");
        gdef("BUTTON_THUMBR", "S", "screenshot");
        gdef("LS_UP", "S", "vol_up");
        gdef("LS_DOWN", "S", "vol_down");
        gdef("LS_LEFT", "S", "ap:prev");
        gdef("LS_RIGHT", "S", "ap:next");
        gdef("RS_LEFT", "S", "ap:seek_back");
        gdef("RS_RIGHT", "S", "ap:seek_fwd");
        gdef("RS_UP", "S", "swipe_down");
        gdef("RS_DOWN", "S", "swipe_up");
    }

    /** Команда плеера -> обычная медиа-команда, если «Аудиоплеер» не запущен. */
    private static final Map<String, String> AP_FALLBACK = new HashMap<String, String>();
    static {
        AP_FALLBACK.put("play_pause", "play_pause");
        AP_FALLBACK.put("next", "next");
        AP_FALLBACK.put("prev", "prev");
        AP_FALLBACK.put("seek_back", "seek_back");
        AP_FALLBACK.put("seek_fwd", "seek_fwd");
    }

    /** Действия, которые повторяются, пока кнопка геймпада удерживается (если на неё нет двойного и долгого). */
    private static boolean isRepeatable(String fn) {
        return "vol_up".equals(fn) || "vol_down".equals(fn) || "seek_fwd".equals(fn) || "seek_back".equals(fn)
                || "ap:seek_fwd".equals(fn) || "ap:seek_back".equals(fn) || "swipe_up".equals(fn) || "swipe_down".equals(fn)
                || "br:scroll_down".equals(fn) || "br:scroll_up".equals(fn);
    }

    /** Кнопки на схеме: id, подпись, x, y, радиус (поле 1000 × 1500). */
    private static final Object[][] SLOTS = {
            {"up", "▲", 500, 250, 120}, {"left", "◀", 290, 460, 120}, {"right", "▶", 710, 460, 120},
            {"down", "▼", 500, 670, 120}, {"heart", "♥", 500, 460, 105}, {"cam", "📷", 500, 1120, 150},
    };

    private static final long GESTURE_GAP_MS = 150;

    /** Циферблат: стрелки схемы по часовой стрелке (вверх, вправо, вниз, влево) и доля трека, на которую каждая переходит. */
    private static final String[] DIAL_SLOTS = {"up", "right", "down", "left"};
    private static final int[] DIAL_PCT = {0, 25, 50, 75};

    private Context ctx;
    private static volatile Context sCtx;
    private volatile AccessibilityService svc;
    private Handler main;
    private SharedPreferences prefs;

    /** "<кнопка>#<тип>" -> id функции */
    private final Map<String, String> bound = new ConcurrentHashMap<String, String>();
    /** "<программа>#<кнопка>#<тип>" -> id функции: назначения «при активной программе» (см. CTXS). */
    private final Map<String, String> ctxBound = new ConcurrentHashMap<String, String>();
    private volatile int uiOpen;                       // открытых экранов настроек: действия не выполняются
    private volatile String lastSig;
    private volatile long lastSigAt;
    private volatile Runnable pressCb;                 // уведомление экрана настроек (главный поток)

    private volatile boolean dialMode;                 // режим «Циферблат»: стрелки переходят по месту в треке
    private Runnable dialTimer;                        // автовыключение режима (главный поток)

    // захват пульта: помощник от имени оболочки забирает устройства пульта у Android и сам присылает их события
    private final Object grabLock = new Object();
    private final Object lineLock = new Object();      // строки getevent и помощника разбирает один поток за раз
    private int grabGen;                               // номер текущего цикла захвата (под grabLock)
    private volatile Process grabProc;
    private volatile String grabState = "выключено";
    private final LinkedList<String> grabLog = new LinkedList<String>();
    private final Set<String> grabbed = new HashSet<String>();

    private static final class KeyState {
        boolean down, longFired, suppress;
        Runnable longTimer, tapTimer, repeatT;
    }
    private final Map<String, KeyState> keyStates = new HashMap<String, KeyState>();
    /** Нажатие, начатое «прыжком указки»: по нему идёт таймер долгого нажатия (главный поток). */
    private static final class Pre { String key; long at; boolean fired; Runnable timer; }
    private Pre pre;
    /** «Прыжок указки» -> кнопка (выучивается по коротким нажатиям); "?" — у разных кнопок одинаковый прыжок. */
    private final Map<String, String> preMap = new ConcurrentHashMap<String, String>();

    /** Состояние «указки» одного устройства (поток чтения). */
    private static final class Ptr {
        boolean down;
        long t0;
        float sx, sy, cx, cy, rx, ry;
        long upAt, jAt;                        // конец прошлого жеста; последний «прыжок» указки
        float jx, jy, ox, oy;                  // «прыжок» в угол и сдвиг после него
        int oc;                                // сколько компонент сдвига уже пришло
    }
    private final Map<String, Ptr> ptrs = new HashMap<String, Ptr>();
    private final Set<String> excluded = new HashSet<String>();    // сенсорный экран и кнопки самого телефона

    // диагностика кнопок
    private volatile String capLabel;
    private long capT0;
    private final StringBuilder capBuf = new StringBuilder();
    private final Map<String, Integer> capCount = new HashMap<String, Integer>();
    private volatile String devDump = "";
    private volatile Runnable diagCb;

    // геймпад через getevent: кнопки и оси идут в PadMapper модуля «Аудиоплеер», в том числе при выключенном экране
    private static final Pattern ABS_RE = Pattern.compile("(ABS_[A-Z0-9_]+)\\s*:\\s*value\\s+-?\\d+,\\s*min\\s+(-?\\d+),\\s*max\\s+(-?\\d+)");
    private volatile Map<String, Map<String, int[]>> absRange = new HashMap<String, Map<String, int[]>>();
    private volatile Set<String> padPaths = new HashSet<String>();
    private final Map<String, float[]> padAxes = new HashMap<String, float[]>();     // lx, ly, rx, ry, hx, hy, lt, rt
    private final Map<String, float[]> padSent = new HashMap<String, float[]>();
    private final Map<String, Boolean> padVirt = new HashMap<String, Boolean>();

    private volatile boolean alive;
    private volatile Process proc;
    private Thread reader;
    private volatile String readerState = "не запущено";
    private final Map<String, String> devNames = new HashMap<String, String>();
    private String curPath;

    private final Object lock = new Object();
    private final LinkedList<String> evlog = new LinkedList<String>();
    private float gdx, gdy;
    private String gDev = "";

    private final Runnable gestureEnd = new Runnable() { @Override public void run() { finishGesture(); } };
    private final Runnable readyCb = new Runnable() { @Override public void run() { startReader(); startGrab(); } };

    @Override public String getName() { return NAME; }
    @Override public int getVersion() { return 9; }
    @Override public String getDescription() {
        return "Геймпад и пульт, мост кнопок в Linux, мост USB (ADB), команды телефона";
    }
    @Override public String getIconName() { return "ic_launcher"; }

    @Override
    public void init(Context context) {
        ctx = context;
        sCtx = context;
        if (context instanceof AccessibilityService) svc = (AccessibilityService) context;
        alive = true;
        main = new Handler(Looper.getMainLooper());
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        importOld(context);
        if (!prefs.getBoolean("groups_v5", false)) prefs.edit().remove(ORDER_PREF).putBoolean("groups_v5", true).apply();
        migrate();
        loadBindings();
        ShizukuBridge.addReadyListener(readyCb);
        applyChannels();
        if (prefs.getBoolean("usb_adb", false)) usb.start(context);
        if (prefs.getBoolean("phone_api", false)) phone.start(context);
        startReader();
        startGrab();
    }

    @Override
    public void stop() {
        alive = false;
        dialMode = false;
        ShizukuBridge.removeReadyListener(readyCb);
        synchronized (grabLock) { grabGen++; }
        killGrab();
        killProcess();
        stopLinuxServer();
        usb.stop();
        phone.stop();
        try { if (svc instanceof CoreAccessibilityService) ((CoreAccessibilityService) svc).setMotionCapture(false); } catch (Throwable ignored) { }
        if (main != null) main.removeCallbacksAndMessages(null);
        ctx = null;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event, AccessibilityService service) {
        boolean first = svc == null;
        svc = service;
        if (first) applyChannels();
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && event.getPackageName() != null) {
            String pkg = event.getPackageName().toString();
            if (!isIgnoredPackage(service, pkg)) fgPackage = pkg;
        }
    }

    /** execute({"command": "run:<id функции>"}) — выполнить функцию (для других модулей). */
    @Override
    public Object execute(Map<String, ?> data) {
        if (data == null) return null;
        Object cmd = data.get("command");
        if (cmd instanceof String && ((String) cmd).startsWith("run:")) {
            run(((String) cmd).substring(4));
            return "ok";
        }
        Object line = data.get("line");
        if ("linux".equals(data.get("cmd")) && line instanceof String) {      // как у прежнего модуля «Геймпад»: «ИМЯ:вид»
            String s = (String) line;
            int i = s.lastIndexOf(':');
            if (i > 0) { linuxSend(s.substring(0, i), s.substring(i + 1)); return "ok"; }
        }
        return null;
    }

    // ------------------------------------------------------------------ чтение событий ядра

    private void startReader() {
        if (!alive || ctx == null) return;
        synchronized (lock) { if (reader != null && reader.isAlive()) return; }
        if (!ShizukuBridge.hasPermission()) {
            readerState = ShizukuBridge.isRunning() ? "у приложения нет разрешения Shizuku" : "Shizuku не запущен";
            return;
        }
        Thread t = new Thread(new Runnable() { @Override public void run() { readLoop(); } }, "Joysticks-getevent");
        t.setDaemon(true);
        synchronized (lock) { reader = t; }
        t.start();
    }

    private void killProcess() {
        Process p = proc;
        proc = null;
        if (p != null) { try { p.destroy(); } catch (Throwable t) { } }
    }

    /**
     * Читает «getevent -lp»: сенсорный экран (INPUT_PROP_DIRECT) и кнопки самого телефона (шина 0019) пульта не касаются,
     * их не читаем; геймпады (есть BTN_GAMEPAD/BTN_SOUTH/BTN_TL) и пределы осей запоминаем; текст описания устройств идёт в отчёт.
     */
    private void scanExcluded() {
        try {
            String out = ShizukuBridge.exec("getevent -ilp").getOut();
            Set<String> ex = new HashSet<String>(), pads = new HashSet<String>();
            Map<String, Map<String, int[]>> ranges = new HashMap<String, Map<String, int[]>>();
            StringBuilder dump = new StringBuilder(), blk = new StringBuilder();
            Map<String, int[]> rng = new HashMap<String, int[]>();
            String path = null, bus = "";
            boolean direct = false, pad = false;
            for (String raw : (out + "\nadd device").split("\n")) {
                String s = raw.trim();
                if (s.startsWith("add device")) {
                    if (path != null) {
                        if (direct || !externalBus(bus)) ex.add(path);
                        else { dump.append(blk).append('\n'); ranges.put(path, rng); if (pad) pads.add(path); }
                    }
                    int i = s.indexOf(": ");
                    path = i > 0 ? s.substring(i + 2).trim() : null;
                    bus = ""; direct = false; pad = false;
                    blk.setLength(0); blk.append(s).append('\n');
                    rng = new HashMap<String, int[]>();
                    continue;
                }
                blk.append(raw).append('\n');
                if (s.startsWith("bus:")) bus = s.substring(4).trim();
                if (s.contains("INPUT_PROP_DIRECT")) direct = true;
                if (s.contains("BTN_GAMEPAD") || s.contains("BTN_SOUTH") || s.contains("BTN_TL")) pad = true;
                Matcher m = ABS_RE.matcher(s);
                if (m.find()) rng.put(m.group(1), new int[]{Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3))});
            }
            synchronized (lock) { excluded.clear(); excluded.addAll(ex); devDump = dump.toString(); }
            padPaths = pads;
            absRange = ranges;
        } catch (Throwable t) { }
    }

    private void readLoop() {
        while (alive) {
            scanExcluded();
            readStartAt = SystemClock.uptimeMillis();
            Process p = ShizukuBridge.startProcess("exec getevent -l");
            if (p == null) { readerState = "не удалось запустить getevent через Shizuku"; return; }
            proc = p;
            readerState = "читаю события пульта";
            try {
                BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
                try {
                    String line;
                    while (alive && (line = r.readLine()) != null) feed(line);
                } finally { r.close(); }
            } catch (Throwable t) { }
            killProcess();
            if (!alive) return;
            readerState = "getevent завершился, перезапуск";
            try { Thread.sleep(2000); } catch (InterruptedException e) { return; }
        }
    }

    private void postMain(Runnable r) { Handler h = main; if (h != null) h.post(r); }

    private static int parseHex(String h) {
        try { return (int) Long.parseLong(h, 16); } catch (NumberFormatException e) { return 0; }
    }

    private static boolean isPointerBtn(String code) {
        return "BTN_LEFT".equals(code) || "BTN_TOUCH".equals(code) || "BTN_MOUSE".equals(code);
    }

    /** Разбор строки «getevent -l» (поток чтения). */
    private void handleLine(String line) {
        String s = line.trim();
        if (s.length() == 0) return;
        if (s.startsWith("add device")) {
            int i = s.indexOf(": ");
            curPath = i > 0 ? s.substring(i + 2).trim() : null;
            scheduleRescan();
            return;
        }
        if (s.startsWith("name:")) {
            int a = s.indexOf('"'), b = s.lastIndexOf('"');
            if (curPath != null && a >= 0 && b > a) synchronized (devNames) { devNames.put(curPath, s.substring(a + 1, b)); }
            return;
        }
        if (!s.startsWith("/dev/input/")) return;
        int c = s.indexOf(':');
        if (c < 0) return;
        String path = s.substring(0, c);
        String[] t = s.substring(c + 1).trim().split("\\s+");
        if (t.length < 3) return;
        String type = t[0], code = t[1], val = t[2];
        synchronized (lock) { if (excluded.contains(path)) return; }
        capture(path, s);
        if (padPaths.contains(path)) { handlePad(path, type, code, val); return; }
        if ("EV_SYN".equals(type) || "EV_MSC".equals(type) || "EV_LED".equals(type)) return;

        String dev;
        synchronized (devNames) { dev = devNames.get(path); }
        if (dev == null) dev = path;
        dev = dev.replace('|', '/').replace('#', '/');
        Ptr p = ptrs.get(dev);
        if (p == null) { p = new Ptr(); ptrs.put(dev, p); }

        if ("EV_ABS".equals(type)) {
            int v = parseHex(val);
            if ("ABS_X".equals(code) || "ABS_MT_POSITION_X".equals(code)) p.cx = v;
            else if ("ABS_Y".equals(code) || "ABS_MT_POSITION_Y".equals(code)) p.cy = v;
        } else if ("EV_REL".equals(type)) {
            int v = parseHex(val);
            if ("REL_X".equals(code) || "REL_Y".equals(code)) {
                if (p.down) { if ("REL_X".equals(code)) p.rx += v; else p.ry += v; }
                else { preamble(p, code, v); addRel(dev, "REL_X".equals(code), v); }
            } else if ("REL_WHEEL".equals(code) && v != 0) {
                postPress("R|WHEEL_" + (v > 0 ? "UP" : "DOWN") + "|" + dev, 0);
            } else if ("REL_HWHEEL".equals(code) && v != 0) {
                postPress("R|HWHEEL_" + (v > 0 ? "RIGHT" : "LEFT") + "|" + dev, 0);
            }
        } else if ("EV_KEY".equals(type)) {
            if (code.startsWith("BTN_TOOL")) return;
            if (isPointerBtn(code)) {
                if ("DOWN".equals(val)) {
                    p.down = true; p.t0 = SystemClock.uptimeMillis();
                    p.sx = p.cx; p.sy = p.cy; p.rx = 0; p.ry = 0;
                    postMain(new Runnable() { @Override public void run() { cancelPre(); } });
                } else if ("UP".equals(val) && p.down) {
                    p.down = false;
                    p.upAt = SystemClock.uptimeMillis();
                    float dx = p.cx - p.sx + p.rx, dy = p.cy - p.sy + p.ry;
                    float ax = Math.abs(dx), ay = Math.abs(dy);
                    int min = prefs != null ? prefs.getInt("swipe_min", 20) : 20;
                    String g = Math.max(ax, ay) < min ? "TAP"
                            : ay >= ax ? (dy > 0 ? "SWIPE_DOWN" : "SWIPE_UP") : (dx > 0 ? "SWIPE_RIGHT" : "SWIPE_LEFT");
                    Long ka; synchronized (keyAt) { ka = keyAt.get(devBase(dev)); }
                    if ("TAP".equals(g) && ka != null && SystemClock.uptimeMillis() - ka < 500) return; // камера: клавиша + тап, тап лишний
                    final String psig = "P|" + g + "|" + dev;
                    final long pdur = SystemClock.uptimeMillis() - p.t0;
                    postMain(new Runnable() { @Override public void run() { pointerGesture(psig, pdur); } });
                }
                return;
            }
            if (dev.startsWith("BLE-M3") && "KEY_VOLUMEUP".equals(code)) code = "KEY_VOLUMEDOWN";   // камера шлёт то VOLUMEUP, то VOLUMEDOWN: это одна кнопка
            final String sig = "K|" + code + "|" + dev;
            if ("DOWN".equals(val)) synchronized (keyAt) { keyAt.put(devBase(dev), SystemClock.uptimeMillis()); }
            if ("DOWN".equals(val)) postMain(new Runnable() { @Override public void run() { keyDown(sig); } });
            else if ("UP".equals(val)) postMain(new Runnable() { @Override public void run() { keyUp(sig); } });
            else if ("REPEAT".equals(val)) postMain(new Runnable() { @Override public void run() { keyRepeat(sig); } });
        }
    }

    private final java.util.HashMap<String, Long> keyAt = new java.util.HashMap<String, Long>();
    /** «BLE-M3 Mouse» и «BLE-M3 Consumer Control» — один пульт: общая часть имени до первого пробела. */
    private static String devBase(String dev) { int i = dev.indexOf(' '); return i > 0 ? dev.substring(0, i) : dev; }

    private void postPress(final String sig, final long dur) {
        postMain(new Runnable() { @Override public void run() { pressDone(sig, dur); } });
    }

    /**
     * «Прыжок указки» (поток чтения): в начале каждого нажатия пульт бросает указку в угол и сдвигает её на величину,
     * своя у каждой кнопки. Пока кнопку держат, приходит только он: по нему запускается таймер долгого нажатия.
     * Такой же прыжок пульт делает сразу после жеста (хвост): его отсекаем по времени.
     */
    private void preamble(Ptr p, String code, int v) {
        boolean isX = "REL_X".equals(code);
        long now = SystemClock.uptimeMillis();
        if (now - p.upAt < 250) return;
        if (Math.abs(v) >= 1500) {
            if (now - p.jAt > 150) { p.jx = 0; p.jy = 0; p.ox = 0; p.oy = 0; p.oc = 0; }
            p.jAt = now;
            if (isX) p.jx = v; else p.jy = v;
            return;
        }
        if (p.jAt == 0 || now - p.jAt > 150) return;
        if (isX) p.ox = v; else p.oy = v;
        if (p.oc++ > 0) return;
        final Ptr fp = p;
        Handler h = main;
        if (h != null) h.postDelayed(new Runnable() { @Override public void run() { armPre(preKey(fp)); } }, 40);
    }

    private static String preKey(Ptr p) {
        return "c" + (p.jx > 0 ? "p" : "m") + (p.jy > 0 ? "p" : "m") + "_" + (int) p.ox + "_" + (int) p.oy;
    }

    /** Начало нажатия: если для этого прыжка известна кнопка с долгим действием, запускается таймер (главный поток). */
    private void armPre(String key) {
        cancelPre();
        final Pre pr = new Pre();
        pr.key = key;
        pr.at = SystemClock.uptimeMillis();
        pre = pr;
        if (uiOpen > 0) return;
        final String sig = preMap.get(key);
        if (sig == null || "?".equals(sig) || !has(sig, "L")) return;
        if (dialMode && dialIndex(sig) >= 0) return;   // циферблат: стрелка не должна запускать своё долгое действие
        pr.timer = new Runnable() {
            @Override public void run() {
                pr.timer = null;
                if (pre == pr && uiOpen == 0) { pr.fired = true; fire(sig, "L"); }
            }
        };
        main.postDelayed(pr.timer, longMs());
    }

    private void cancelPre() {
        Pre pr = pre;
        if (pr != null && pr.timer != null) { main.removeCallbacks(pr.timer); pr.timer = null; }
    }

    /** Жест указки закончился (главный поток): если долгое уже выполнено по таймеру, жест пропускается, иначе идёт как обычно. */
    private void pointerGesture(String sig, long dur) {
        Pre pr = pre;
        cancelPre();
        pre = null;
        if (pr != null && pr.fired) {
            synchronized (lock) { evlog.addFirst("   жест после долгого пропущен"); while (evlog.size() > 12) evlog.removeLast(); }
            return;
        }
        learnPre(pr, sig);
        pressDone(sig, dur);
    }

    /** Прыжок указки перед жестом запоминается за кнопкой этого жеста; если за одним прыжком пришли разные жесты, он помечается "?". */
    private void learnPre(Pre pr, String sig) {
        if (pr == null || sig == null || prefs == null) return;
        if (SystemClock.uptimeMillis() - pr.at > 500) return;
        String old = preMap.get(pr.key);
        if (old == null) {
            preMap.put(pr.key, sig);
            prefs.edit().putString("pre#" + pr.key, sig).apply();
        } else if (!old.equals(sig) && !"?".equals(old)) {
            preMap.put(pr.key, "?");
            prefs.edit().putString("pre#" + pr.key, "?").apply();
        }
    }

    /** Клавиша пришла сразу после прыжка указки (короткое нажатие): прыжок закрепляется за этой клавишей, прежнее соответствие заменяется. */
    private void learnPreKey(Pre pr, String sig) {
        if (pr == null || sig == null || prefs == null) return;
        if (SystemClock.uptimeMillis() - pr.at > 400) return;
        if (sig.equals(preMap.get(pr.key))) return;
        preMap.put(pr.key, sig);
        prefs.edit().putString("pre#" + pr.key, sig).apply();
    }

    /** Выученные соответствия «прыжок указки -> кнопка» из настроек. */
    private void loadPre() {
        Map<String, String> pm = new HashMap<String, String>();
        for (Map.Entry<String, ?> e : prefs.getAll().entrySet()) {
            String k = e.getKey();
            if (k.startsWith("pre#") && e.getValue() instanceof String) pm.put(k.substring(4), (String) e.getValue());
        }
        preMap.clear();
        preMap.putAll(pm);
    }

    private void addRel(String dev, boolean isX, int v) {
        synchronized (lock) { if (isX) gdx += v; else gdy += v; gDev = dev; }
        if (main != null) { main.removeCallbacks(gestureEnd); main.postDelayed(gestureEnd, GESTURE_GAP_MS); }
    }

    /** Пауза в движении указки без нажатия: заметный рывок становится кнопкой. */
    private void finishGesture() {
        float dx, dy; String dev;
        synchronized (lock) { dx = gdx; dy = gdy; dev = gDev; gdx = 0; gdy = 0; }
        if (true) return; // рывки указки пульт делает сам после каждой кнопки: это шум, а не кнопка
        float ax = Math.abs(dx), ay = Math.abs(dy), mx = Math.max(ax, ay);
        int min = prefs != null ? prefs.getInt("swipe_min", 20) : 20;
        if (mx < min) return;
        String d = (ay >= mx * 0.4f ? (dy > 0 ? "DOWN" : "UP") : "") + (ax >= mx * 0.4f ? (dx > 0 ? "RIGHT" : "LEFT") : "");
        pressDone("R|MOVE_" + d + "|" + dev, 0);
    }

    // ------------------------------------------------------------------ захват пульта (Android не получает его события)

    private static final Map<Integer, String> KEY_NAMES = table("0:KEY_RESERVED,KEY_ESC,KEY_1,KEY_2,KEY_3,KEY_4,KEY_5,KEY_6,KEY_7,KEY_8,KEY_9,KEY_0,KEY_MINUS,KEY_EQUAL,KEY_BACKSPACE,KEY_TAB,KEY_Q,KEY_W,KEY_E,KEY_R,KEY_T,KEY_Y,KEY_U,KEY_I,KEY_O,KEY_P,KEY_LEFTBRACE,KEY_RIGHTBRACE,KEY_ENTER,KEY_LEFTCTRL,KEY_A,KEY_S,KEY_D,KEY_F,KEY_G,KEY_H,KEY_J,KEY_K,KEY_L,KEY_SEMICOLON,KEY_APOSTROPHE,KEY_GRAVE,KEY_LEFTSHIFT,KEY_BACKSLASH,KEY_Z,KEY_X,KEY_C,KEY_V,KEY_B,KEY_N,KEY_M,KEY_COMMA,KEY_DOT,KEY_SLASH,KEY_RIGHTSHIFT,KEY_KPASTERISK,KEY_LEFTALT,KEY_SPACE,KEY_CAPSLOCK,KEY_F1,KEY_F2,KEY_F3,KEY_F4,KEY_F5,KEY_F6,KEY_F7,KEY_F8,KEY_F9,KEY_F10,KEY_NUMLOCK,KEY_SCROLLLOCK,KEY_KP7,KEY_KP8,KEY_KP9,KEY_KPMINUS,KEY_KP4,KEY_KP5,KEY_KP6,KEY_KPPLUS,KEY_KP1,KEY_KP2,KEY_KP3,KEY_KP0,KEY_KPDOT;85:KEY_ZENKAKUHANKAKU,KEY_102ND,KEY_F11,KEY_F12,KEY_RO,KEY_KATAKANA,KEY_HIRAGANA,KEY_HENKAN,KEY_KATAKANAHIRAGANA,KEY_MUHENKAN,KEY_KPJPCOMMA,KEY_KPENTER,KEY_RIGHTCTRL,KEY_KPSLASH,KEY_SYSRQ,KEY_RIGHTALT,KEY_LINEFEED,KEY_HOME,KEY_UP,KEY_PAGEUP,KEY_LEFT,KEY_RIGHT,KEY_END,KEY_DOWN,KEY_PAGEDOWN,KEY_INSERT,KEY_DELETE,KEY_MACRO,KEY_MUTE,KEY_VOLUMEDOWN,KEY_VOLUMEUP,KEY_POWER,KEY_KPEQUAL,KEY_KPPLUSMINUS,KEY_PAUSE,KEY_SCALE,KEY_KPCOMMA,KEY_HANGEUL,KEY_HANJA,KEY_YEN,KEY_LEFTMETA,KEY_RIGHTMETA,KEY_COMPOSE,KEY_STOP,KEY_AGAIN,KEY_PROPS,KEY_UNDO,KEY_FRONT,KEY_COPY,KEY_OPEN,KEY_PASTE,KEY_FIND,KEY_CUT,KEY_HELP,KEY_MENU,KEY_CALC,KEY_SETUP,KEY_SLEEP,KEY_WAKEUP,KEY_FILE,KEY_SENDFILE,KEY_DELETEFILE,KEY_XFER,KEY_PROG1,KEY_PROG2,KEY_WWW,KEY_MSDOS,KEY_COFFEE,KEY_ROTATE_DISPLAY,KEY_CYCLEWINDOWS,KEY_MAIL,KEY_BOOKMARKS,KEY_COMPUTER,KEY_BACK,KEY_FORWARD,KEY_CLOSECD,KEY_EJECTCD,KEY_EJECTCLOSECD,KEY_NEXTSONG,KEY_PLAYPAUSE,KEY_PREVIOUSSONG,KEY_STOPCD,KEY_RECORD,KEY_REWIND,KEY_PHONE,KEY_ISO,KEY_CONFIG,KEY_HOMEPAGE,KEY_REFRESH,KEY_EXIT,KEY_MOVE,KEY_EDIT,KEY_SCROLLUP,KEY_SCROLLDOWN,KEY_KPLEFTPAREN,KEY_KPRIGHTPAREN,KEY_NEW,KEY_REDO,KEY_F13,KEY_F14,KEY_F15,KEY_F16,KEY_F17,KEY_F18,KEY_F19,KEY_F20,KEY_F21,KEY_F22,KEY_F23,KEY_F24;200:KEY_PLAYCD,KEY_PAUSECD,KEY_PROG3,KEY_PROG4,KEY_ALL_APPLICATIONS,KEY_SUSPEND,KEY_CLOSE,KEY_PLAY,KEY_FASTFORWARD,KEY_BASSBOOST,KEY_PRINT,KEY_HP,KEY_CAMERA,KEY_SOUND,KEY_QUESTION,KEY_EMAIL,KEY_CHAT,KEY_SEARCH,KEY_CONNECT,KEY_FINANCE,KEY_SPORT,KEY_SHOP,KEY_ALTERASE,KEY_CANCEL,KEY_BRIGHTNESSDOWN,KEY_BRIGHTNESSUP,KEY_MEDIA,KEY_SWITCHVIDEOMODE,KEY_KBDILLUMTOGGLE,KEY_KBDILLUMDOWN,KEY_KBDILLUMUP,KEY_SEND,KEY_REPLY,KEY_FORWARDMAIL,KEY_SAVE,KEY_DOCUMENTS,KEY_BATTERY,KEY_BLUETOOTH,KEY_WLAN,KEY_UWB,KEY_UNKNOWN,KEY_VIDEO_NEXT,KEY_VIDEO_PREV,KEY_BRIGHTNESS_CYCLE,KEY_BRIGHTNESS_AUTO,KEY_DISPLAY_OFF,KEY_WWAN,KEY_RFKILL,KEY_MICMUTE;256:BTN_MISC,BTN_1,BTN_2,BTN_3,BTN_4,BTN_5,BTN_6,BTN_7,BTN_8,BTN_9;272:BTN_MOUSE,BTN_RIGHT,BTN_MIDDLE,BTN_SIDE,BTN_EXTRA,BTN_FORWARD,BTN_BACK,BTN_TASK;288:BTN_JOYSTICK,BTN_THUMB,BTN_THUMB2,BTN_TOP,BTN_TOP2,BTN_PINKIE,BTN_BASE,BTN_BASE2,BTN_BASE3,BTN_BASE4,BTN_BASE5,BTN_BASE6;303:BTN_DEAD,BTN_GAMEPAD,BTN_EAST,BTN_C,BTN_NORTH,BTN_WEST,BTN_Z,BTN_TL,BTN_TR,BTN_TL2,BTN_TR2,BTN_SELECT,BTN_START,BTN_MODE,BTN_THUMBL,BTN_THUMBR;320:BTN_DIGI,BTN_TOOL_RUBBER,BTN_TOOL_BRUSH,BTN_TOOL_PENCIL,BTN_TOOL_AIRBRUSH,BTN_TOOL_FINGER,BTN_TOOL_MOUSE,BTN_TOOL_LENS,BTN_TOOL_QUINTTAP,BTN_STYLUS3,BTN_TOUCH,BTN_STYLUS,BTN_STYLUS2,BTN_TOOL_DOUBLETAP,BTN_TOOL_TRIPLETAP,BTN_TOOL_QUADTAP,BTN_WHEEL,BTN_GEAR_UP;352:KEY_OK,KEY_SELECT,KEY_GOTO,KEY_CLEAR,KEY_POWER2,KEY_OPTION,KEY_INFO,KEY_TIME,KEY_VENDOR,KEY_ARCHIVE,KEY_PROGRAM,KEY_CHANNEL,KEY_FAVORITES,KEY_EPG,KEY_PVR,KEY_MHP,KEY_LANGUAGE,KEY_TITLE,KEY_SUBTITLE,KEY_ANGLE,KEY_FULL_SCREEN,KEY_MODE,KEY_KEYBOARD,KEY_ASPECT_RATIO,KEY_PC,KEY_TV,KEY_TV2,KEY_VCR,KEY_VCR2,KEY_SAT,KEY_SAT2,KEY_CD,KEY_TAPE,KEY_RADIO,KEY_TUNER,KEY_PLAYER,KEY_TEXT,KEY_DVD,KEY_AUX,KEY_MP3,KEY_AUDIO,KEY_VIDEO,KEY_DIRECTORY,KEY_LIST,KEY_MEMO,KEY_CALENDAR,KEY_RED,KEY_GREEN,KEY_YELLOW,KEY_BLUE,KEY_CHANNELUP,KEY_CHANNELDOWN,KEY_FIRST,KEY_LAST,KEY_AB,KEY_NEXT,KEY_RESTART,KEY_SLOW,KEY_SHUFFLE,KEY_BREAK,KEY_PREVIOUS,KEY_DIGITS,KEY_TEEN,KEY_TWEN,KEY_VIDEOPHONE,KEY_GAMES,KEY_ZOOMIN,KEY_ZOOMOUT,KEY_ZOOMRESET,KEY_WORDPROCESSOR,KEY_EDITOR,KEY_SPREADSHEET,KEY_GRAPHICSEDITOR,KEY_PRESENTATION,KEY_DATABASE,KEY_NEWS,KEY_VOICEMAIL,KEY_ADDRESSBOOK,KEY_MESSENGER,KEY_DISPLAYTOGGLE,KEY_SPELLCHECK,KEY_LOGOFF,KEY_DOLLAR,KEY_EURO,KEY_FRAMEBACK,KEY_FRAMEFORWARD,KEY_CONTEXT_MENU,KEY_MEDIA_REPEAT,KEY_10CHANNELSUP,KEY_10CHANNELSDOWN,KEY_IMAGES;444:KEY_NOTIFICATION_CENTER,KEY_PICKUP_PHONE,KEY_HANGUP_PHONE,KEY_LINK_PHONE,KEY_DEL_EOL,KEY_DEL_EOS,KEY_INS_LINE,KEY_DEL_LINE;464:KEY_FN,KEY_FN_ESC,KEY_FN_F1,KEY_FN_F2,KEY_FN_F3,KEY_FN_F4,KEY_FN_F5,KEY_FN_F6,KEY_FN_F7,KEY_FN_F8,KEY_FN_F9,KEY_FN_F10,KEY_FN_F11,KEY_FN_F12,KEY_FN_1,KEY_FN_2,KEY_FN_D,KEY_FN_E,KEY_FN_F,KEY_FN_S,KEY_FN_B,KEY_FN_RIGHT_SHIFT;497:KEY_BRL_DOT1,KEY_BRL_DOT2,KEY_BRL_DOT3,KEY_BRL_DOT4,KEY_BRL_DOT5,KEY_BRL_DOT6,KEY_BRL_DOT7,KEY_BRL_DOT8,KEY_BRL_DOT9,KEY_BRL_DOT10;512:KEY_NUMERIC_0,KEY_NUMERIC_1,KEY_NUMERIC_2,KEY_NUMERIC_3,KEY_NUMERIC_4,KEY_NUMERIC_5,KEY_NUMERIC_6,KEY_NUMERIC_7,KEY_NUMERIC_8,KEY_NUMERIC_9,KEY_NUMERIC_STAR,KEY_NUMERIC_POUND,KEY_NUMERIC_A,KEY_NUMERIC_B,KEY_NUMERIC_C,KEY_NUMERIC_D,KEY_CAMERA_FOCUS,KEY_WPS_BUTTON,KEY_TOUCHPAD_TOGGLE,KEY_TOUCHPAD_ON,KEY_TOUCHPAD_OFF,KEY_CAMERA_ZOOMIN,KEY_CAMERA_ZOOMOUT,KEY_CAMERA_UP,KEY_CAMERA_DOWN,KEY_CAMERA_LEFT,KEY_CAMERA_RIGHT,KEY_ATTENDANT_ON,KEY_ATTENDANT_OFF,KEY_ATTENDANT_TOGGLE,KEY_LIGHTS_TOGGLE;544:BTN_DPAD_UP,BTN_DPAD_DOWN,BTN_DPAD_LEFT,BTN_DPAD_RIGHT;560:KEY_ALS_TOGGLE,KEY_ROTATE_LOCK_TOGGLE,KEY_REFRESH_RATE_TOGGLE;576:KEY_BUTTONCONFIG,KEY_TASKMANAGER,KEY_JOURNAL,KEY_CONTROLPANEL,KEY_APPSELECT,KEY_SCREENSAVER,KEY_VOICECOMMAND,KEY_ASSISTANT,KEY_KBD_LAYOUT_NEXT,KEY_EMOJI_PICKER,KEY_DICTATE,KEY_CAMERA_ACCESS_ENABLE,KEY_CAMERA_ACCESS_DISABLE,KEY_CAMERA_ACCESS_TOGGLE,KEY_ACCESSIBILITY,KEY_DO_NOT_DISTURB,KEY_BRIGHTNESS_MIN;608:KEY_KBDINPUTASSIST_PREV,KEY_KBDINPUTASSIST_NEXT,KEY_KBDINPUTASSIST_PREVGROUP,KEY_KBDINPUTASSIST_NEXTGROUP,KEY_KBDINPUTASSIST_ACCEPT,KEY_KBDINPUTASSIST_CANCEL,KEY_RIGHT_UP,KEY_RIGHT_DOWN,KEY_LEFT_UP,KEY_LEFT_DOWN,KEY_ROOT_MENU,KEY_MEDIA_TOP_MENU,KEY_NUMERIC_11,KEY_NUMERIC_12,KEY_AUDIO_DESC,KEY_3D_MODE,KEY_NEXT_FAVORITE,KEY_STOP_RECORD,KEY_PAUSE_RECORD,KEY_VOD,KEY_UNMUTE,KEY_FASTREVERSE,KEY_SLOWREVERSE,KEY_DATA,KEY_ONSCREEN_KEYBOARD,KEY_PRIVACY_SCREEN_TOGGLE,KEY_SELECTIVE_SCREENSHOT,KEY_NEXT_ELEMENT,KEY_PREVIOUS_ELEMENT,KEY_AUTOPILOT_ENGAGE_TOGGLE,KEY_MARK_WAYPOINT,KEY_SOS,KEY_NAV_CHART,KEY_FISHING_CHART,KEY_SINGLE_RANGE_RADAR,KEY_DUAL_RANGE_RADAR,KEY_RADAR_OVERLAY,KEY_TRADITIONAL_SONAR,KEY_CLEARVU_SONAR,KEY_SIDEVU_SONAR,KEY_NAV_INFO,KEY_BRIGHTNESS_MENU;656:KEY_MACRO1,KEY_MACRO2,KEY_MACRO3,KEY_MACRO4,KEY_MACRO5,KEY_MACRO6,KEY_MACRO7,KEY_MACRO8,KEY_MACRO9,KEY_MACRO10,KEY_MACRO11,KEY_MACRO12,KEY_MACRO13,KEY_MACRO14,KEY_MACRO15,KEY_MACRO16,KEY_MACRO17,KEY_MACRO18,KEY_MACRO19,KEY_MACRO20,KEY_MACRO21,KEY_MACRO22,KEY_MACRO23,KEY_MACRO24,KEY_MACRO25,KEY_MACRO26,KEY_MACRO27,KEY_MACRO28,KEY_MACRO29,KEY_MACRO30;688:KEY_MACRO_RECORD_START,KEY_MACRO_RECORD_STOP,KEY_MACRO_PRESET_CYCLE,KEY_MACRO_PRESET1,KEY_MACRO_PRESET2,KEY_MACRO_PRESET3;696:KEY_KBD_LCD_MENU1,KEY_KBD_LCD_MENU2,KEY_KBD_LCD_MENU3,KEY_KBD_LCD_MENU4,KEY_KBD_LCD_MENU5;704:BTN_TRIGGER_HAPPY,BTN_TRIGGER_HAPPY2,BTN_TRIGGER_HAPPY3,BTN_TRIGGER_HAPPY4,BTN_TRIGGER_HAPPY5,BTN_TRIGGER_HAPPY6,BTN_TRIGGER_HAPPY7,BTN_TRIGGER_HAPPY8,BTN_TRIGGER_HAPPY9,BTN_TRIGGER_HAPPY10,BTN_TRIGGER_HAPPY11,BTN_TRIGGER_HAPPY12,BTN_TRIGGER_HAPPY13,BTN_TRIGGER_HAPPY14,BTN_TRIGGER_HAPPY15,BTN_TRIGGER_HAPPY16,BTN_TRIGGER_HAPPY17,BTN_TRIGGER_HAPPY18,BTN_TRIGGER_HAPPY19,BTN_TRIGGER_HAPPY20,BTN_TRIGGER_HAPPY21,BTN_TRIGGER_HAPPY22,BTN_TRIGGER_HAPPY23,BTN_TRIGGER_HAPPY24,BTN_TRIGGER_HAPPY25,BTN_TRIGGER_HAPPY26,BTN_TRIGGER_HAPPY27,BTN_TRIGGER_HAPPY28,BTN_TRIGGER_HAPPY29,BTN_TRIGGER_HAPPY30,BTN_TRIGGER_HAPPY31,BTN_TRIGGER_HAPPY32,BTN_TRIGGER_HAPPY33,BTN_TRIGGER_HAPPY34,BTN_TRIGGER_HAPPY35,BTN_TRIGGER_HAPPY36,BTN_TRIGGER_HAPPY37,BTN_TRIGGER_HAPPY38,BTN_TRIGGER_HAPPY39,BTN_TRIGGER_HAPPY40");
    private static final Map<Integer, String> REL_NAMES = table("0:REL_X,REL_Y,REL_Z,REL_RX,REL_RY,REL_RZ,REL_HWHEEL,REL_DIAL,REL_WHEEL,REL_MISC,REL_RESERVED,REL_WHEEL_HI_RES,REL_HWHEEL_HI_RES");
    private static final Map<Integer, String> ABS_NAMES = table("0:ABS_X,ABS_Y,ABS_Z,ABS_RX,ABS_RY,ABS_RZ,ABS_THROTTLE,ABS_RUDDER,ABS_WHEEL,ABS_GAS,ABS_BRAKE;16:ABS_HAT0X,ABS_HAT0Y,ABS_HAT1X,ABS_HAT1Y,ABS_HAT2X,ABS_HAT2Y,ABS_HAT3X,ABS_HAT3Y,ABS_PRESSURE,ABS_DISTANCE,ABS_TILT_X,ABS_TILT_Y,ABS_TOOL_WIDTH;32:ABS_VOLUME,ABS_PROFILE;40:ABS_MISC;46:ABS_RESERVED,ABS_MT_SLOT,ABS_MT_TOUCH_MAJOR,ABS_MT_TOUCH_MINOR,ABS_MT_WIDTH_MAJOR,ABS_MT_WIDTH_MINOR,ABS_MT_ORIENTATION,ABS_MT_POSITION_X,ABS_MT_POSITION_Y,ABS_MT_TOOL_TYPE,ABS_MT_BLOB_ID,ABS_MT_TRACKING_ID,ABS_MT_PRESSURE,ABS_MT_DISTANCE,ABS_MT_TOOL_X,ABS_MT_TOOL_Y");

    /** Таблица имён кодов: «начало:имя,имя,...;начало:...». Имена как в «getevent -l», чтобы записанные кнопки совпадали. */
    private static Map<Integer, String> table(String spec) {
        Map<Integer, String> m = new HashMap<Integer, String>();
        for (String run : spec.split(";")) {
            int c = run.indexOf(':');
            int n = Integer.parseInt(run.substring(0, c));
            for (String name : run.substring(c + 1).split(",")) m.put(Integer.valueOf(n++), name);
        }
        return m;
    }

    private static String codeName(Map<Integer, String> m, int code) {
        String s = m.get(Integer.valueOf(code));
        return s != null ? s : String.format("%04x", code);
    }

    /** Событие помощника (тип, код, значение) в виде строки «getevent -l», которую разбирает handleLine. */
    private static String eventLine(String path, int type, int code, int val) {
        if (type == 1) return path + ": EV_KEY       " + codeName(KEY_NAMES, code) + " " + (val == 0 ? "UP" : val == 1 ? "DOWN" : "REPEAT");
        if (type == 2) return path + ": EV_REL       " + codeName(REL_NAMES, code) + " " + String.format("%08x", val);
        if (type == 3) return path + ": EV_ABS       " + codeName(ABS_NAMES, code) + " " + String.format("%08x", val);
        return null;
    }

    private void feed(String line) {
        synchronized (lineLock) { handleLine(line); }
    }

    private boolean grabOn() { return prefs != null && prefs.getBoolean("grab", false); }

    private void glog(String s) {
        synchronized (lock) { grabLog.addFirst(s); while (grabLog.size() > 8) grabLog.removeLast(); }
    }

    private static void sleepMs(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { }
    }

    /** Запускает цикл захвата заново (старый цикл и его помощник останавливаются), если включена настройка «grab». */
    private void startGrab() {
        if (!alive || ctx == null || prefs == null) return;
        final int gen;
        synchronized (grabLock) { gen = ++grabGen; }
        killGrab();
        if (!grabOn()) { grabState = "выключено"; return; }
        if (!ShizukuBridge.hasPermission()) {
            grabState = ShizukuBridge.isRunning() ? "у приложения нет разрешения Shizuku" : "Shizuku не запущен";
            return;
        }
        grabState = "запуск…";
        Thread t = new Thread(new Runnable() { @Override public void run() { grabLoop(gen); } }, "Joysticks-grab");
        t.setDaemon(true);
        t.start();
    }

    /** Останавливает помощника: закрытие его ввода и сигнал завершения, захват снимается вместе с процессом. */
    private void killGrab() {
        Process p = grabProc;
        grabProc = null;
        if (p != null) {
            try { p.getOutputStream().close(); } catch (Throwable t) { }
            try { p.destroy(); } catch (Throwable t) { }
        }
    }

    private boolean gen(int gen) {
        synchronized (grabLock) { return alive && gen == grabGen && grabOn(); }
    }

    /** Имена устройств по путям из «getevent -lp» (пульт мог переподключиться под другим номером). */
    private void scanNames() {
        try {
            String out = ShizukuBridge.exec("getevent -ilp").getOut();
            Map<String, String> fresh = new HashMap<String, String>();
            Set<String> ext = new HashSet<String>();
            String path = null;
            for (String raw : out.split("\n")) {
                String s = raw.trim();
                if (s.startsWith("add device")) {
                    int i = s.indexOf(": ");
                    path = i > 0 ? s.substring(i + 2).trim() : null;
                } else if (s.startsWith("bus:") && path != null) {
                    if (externalBus(s.substring(4).trim())) ext.add(path);
                } else if (s.startsWith("name:") && path != null) {
                    int a = s.indexOf('"'), b = s.lastIndexOf('"');
                    if (a >= 0 && b > a) fresh.put(path, s.substring(a + 1, b));
                }
            }
            if (!fresh.isEmpty()) synchronized (devNames) { devNames.clear(); devNames.putAll(fresh); }
            external = ext;
        } catch (Throwable t) { }
    }

    /** Только внешние устройства (USB, Bluetooth). Кнопки самого телефона захватывать нельзя: пропадает кнопка питания. */
    private static boolean externalBus(String bus) { return "0003".equals(bus) || "0005".equals(bus); }

    private volatile Set<String> external = new HashSet<String>();

    private static void addDev(Set<String> out, String sig) {
        if (sig == null) return;
        String[] p = sig.split("\\|", 3);
        if (p.length == 3 && p[2].length() > 0) out.add(p[2]);
    }

    /** Устройства, от которых есть назначенные кнопки (имена из сигналов), кроме геймпадов и самого телефона. */
    private List<String> grabPaths() {
        Set<String> names = new HashSet<String>();
        for (String k : bound.keySet()) { int i = k.lastIndexOf('#'); addDev(names, i > 0 ? k.substring(0, i) : k); }
        for (Object[] sl : SLOTS) addDev(names, slotSig((String) sl[0]));
        for (String v : preMap.values()) addDev(names, v);
        List<String> res = new ArrayList<String>();
        synchronized (devNames) {
            for (Map.Entry<String, String> e : devNames.entrySet()) {
                String path = e.getKey();
                String nm = e.getValue().replace('|', '/').replace('#', '/');
                if (!external.contains(path) || !names.contains(nm) || !path.matches("/dev/input/event\\d+") || padPaths.contains(path)) continue;
                synchronized (lock) { if (excluded.contains(path)) continue; }
                res.add(path);
            }
        }
        Collections.sort(res);
        return res;
    }

    private void grabLoop(int gen) {
        while (gen(gen)) {
            scanNames();
            List<String> paths = grabPaths();
            if (paths.isEmpty()) { grabState = "жду пульт: нет устройств с назначенными кнопками"; sleepMs(4000); continue; }
            java.io.File dex;
            try {
                dex = new java.io.File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS),
                        "UniversalPlugins/JoysticksModule.dex");
            } catch (Throwable t) { dex = new java.io.File("/sdcard/Download/UniversalPlugins/JoysticksModule.dex"); }
            if (!dex.isFile()) { grabState = "не найден файл модуля: " + dex; sleepMs(10000); continue; }
            StringBuilder cmd = new StringBuilder("CLASSPATH='").append(dex.getAbsolutePath())
                    .append("' exec app_process /system/bin 'im.manus.plugins.JoysticksModule$Grab'");
            for (String p : paths) cmd.append(' ').append(p);
            cmd.append(" 2>&1");
            Process p = ShizukuBridge.startProcess(cmd.toString());
            if (p == null) { grabState = "не удалось запустить помощника через Shizuku"; sleepMs(5000); continue; }
            if (!gen(gen)) { try { p.destroy(); } catch (Throwable t) { } return; }
            grabProc = p;
            synchronized (lock) { grabbed.clear(); }
            grabState = "помощник запущен: " + paths;
            glog("запуск: " + paths);
            try {
                BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
                try {
                    String line;
                    while ((line = r.readLine()) != null) grabLine(line);
                } finally { r.close(); }
            } catch (Throwable t) { }
            try { p.getOutputStream().close(); } catch (Throwable t) { }
            try { p.destroy(); } catch (Throwable t) { }
            if (grabProc == p) grabProc = null;
            if (!gen(gen)) return;
            grabState = "помощник завершился, перезапуск";
            sleepMs(3000);
        }
    }

    /** Строка от помощника: «E путь тип код значение» — событие; «S ...» — состояние; остальное — вывод ошибок. */
    private void grabLine(String line) {
        if (line.startsWith("E ")) {
            String[] f = line.split(" ");
            if (f.length < 5) return;
            try {
                String l = eventLine(f[1], Integer.parseInt(f[2]), Integer.parseInt(f[3]), Integer.parseInt(f[4]));
                if (l != null) feed(l);
            } catch (NumberFormatException e) { }
            return;
        }
        glog(line);
        if (line.startsWith("S OK ")) {
            int n;
            synchronized (lock) { grabbed.add(line.substring(5)); n = grabbed.size(); }
            grabState = "забрал устройств: " + n;
        } else if (line.startsWith("S ERR ")) {
            grabState = "ошибка: " + line.substring(6);
        }
    }

    /**
     * Помощник захвата. Запускается через Shizuku от имени оболочки: app_process с .dex модуля в CLASSPATH.
     * Для каждого устройства берёт его в исключительное пользование (EVIOCGRAB: Android событий больше не получает)
     * и печатает события: «E путь тип код значение». Захват снимается, когда процесс завершается; завершается он,
     * когда модуль закрывает его ввод или читать выход больше некому.
     */
    public static final class Grab {
        private static final int EVIOCGRAB = 0x40044590;
        private static int open;

        private static synchronized void say(String s) {
            System.out.println(s);
            System.out.flush();
            if (System.out.checkError()) Runtime.getRuntime().halt(0);
        }

        /** Возвращает null при успехе, иначе текст ошибки. */
        private static String grab(java.io.FileDescriptor fd) {
            try {
                Class<?> lc = Class.forName("libcore.io.Libcore");
                Object os = lc.getField("os").get(null);
                Class<?> osi = Class.forName("libcore.io.Os");
                try {
                    osi.getMethod("ioctlInt", java.io.FileDescriptor.class, int.class).invoke(os, fd, Integer.valueOf(EVIOCGRAB));
                } catch (NoSuchMethodException e) {
                    Class<?> ref = Class.forName("android.system.Int32Ref");
                    Object v = ref.getConstructor(int.class).newInstance(Integer.valueOf(1));
                    osi.getMethod("ioctlInt", java.io.FileDescriptor.class, int.class, ref).invoke(os, fd, Integer.valueOf(EVIOCGRAB), v);
                }
                return null;
            } catch (java.lang.reflect.InvocationTargetException e) {
                return String.valueOf(e.getCause());
            } catch (Throwable t) {
                return String.valueOf(t);
            }
        }

        private static void pump(String path, int sz, int off) {
            java.io.FileInputStream in = null;
            try {
                in = new java.io.FileInputStream(path);
                String err = null;
                for (int i = 0; i < 15; i++) {
                    err = grab(in.getFD());
                    if (err == null || !err.contains("EBUSY")) break;
                    try { Thread.sleep(200); } catch (InterruptedException e) { }
                }
                if (err != null) { say("S ERR " + path + " " + err); return; }
                say("S OK " + path);
                byte[] buf = new byte[sz * 64];
                int len;
                while ((len = in.read(buf)) > 0) {
                    for (int p = 0; p + sz <= len; p += sz) {
                        int type = (buf[p + off] & 0xff) | ((buf[p + off + 1] & 0xff) << 8);
                        int code = (buf[p + off + 2] & 0xff) | ((buf[p + off + 3] & 0xff) << 8);
                        int val = (buf[p + off + 4] & 0xff) | ((buf[p + off + 5] & 0xff) << 8)
                                | ((buf[p + off + 6] & 0xff) << 16) | ((buf[p + off + 7] & 0xff) << 24);
                        if (type == 1 || type == 2 || type == 3) say("E " + path + " " + type + " " + code + " " + val);
                    }
                }
            } catch (Throwable t) {
                say("S END " + path + " " + t);
            } finally {
                if (in != null) { try { in.close(); } catch (Throwable t) { } }
                synchronized (Grab.class) { open--; if (open <= 0) Runtime.getRuntime().halt(0); }
            }
        }

        public static void main(String[] args) {
            boolean b64 = android.os.Process.is64Bit();
            final int sz = b64 ? 24 : 16;
            final int off = b64 ? 16 : 8;
            open = args.length;
            for (final String path : args) {
                Thread t = new Thread(new Runnable() { @Override public void run() { pump(path, sz, off); } });
                t.start();
            }
            try {
                while (System.in.read() >= 0) { }
            } catch (Throwable t) { }
            Runtime.getRuntime().halt(0);
        }
    }

    // ------------------------------------------------------------------ диагностика кнопок

    /** Запись сырых строк getevent выбранной кнопки (поток чтения). */
    private void capture(String path, String raw) {
        if (capLabel == null) return;
        String dev;
        synchronized (devNames) { dev = devNames.get(path); }
        synchronized (lock) {
            String label = capLabel;
            if (label == null || capBuf.length() > 60000) return;
            capBuf.append('+').append(SystemClock.uptimeMillis() - capT0).append(' ').append(dev == null ? path : dev)
                    .append(' ').append(raw.substring(raw.indexOf(':') + 1).trim()).append('\n');
            if (!raw.contains("EV_SYN")) { Integer n = capCount.get(label); capCount.put(label, n == null ? 1 : n + 1); }
        }
    }

    private void startCapture(final String label, long ms) {
        synchronized (lock) {
            capLabel = label;
            capT0 = SystemClock.uptimeMillis();
            capBuf.append("\n== ").append(label).append(" ==\n");
            capCount.put(label, 0);
        }
        if (main == null) return;
        main.postDelayed(new Runnable() {
            @Override public void run() {
                synchronized (lock) { if (label.equals(capLabel)) capLabel = null; }
                Runnable cb = diagCb;
                if (cb != null) cb.run();
            }
        }, ms);
    }

    /** Для общей диагностики хоста (значок в верхней панели). */
    public String diagnosticsReport() { return report(); }

    private String report() {
        String pads;
        try { pads = String.valueOf(padPaths); } catch (RuntimeException e) { pads = "?"; }
        StringBuilder sb = new StringBuilder("Joysticks v").append(getVersion()).append('\n').append(linuxStatus()).append('\n');
        sb.append("Shizuku: ").append(readerState).append('\n');
        sb.append("USB: ").append(usb.state).append('\n');
        sb.append("Захват пульта: ").append(grabOn() ? "включён, " : "выключен, ").append(grabState).append('\n');
        synchronized (lock) { for (String g : grabLog) sb.append("  помощник: ").append(g).append('\n'); }
        synchronized (lock) {
            sb.append("исключены: ").append(excluded).append("\nгеймпады: ").append(pads).append("\nжурнал:\n");
            for (String s : evlog) sb.append("  ").append(s).append('\n');
            sb.append(capBuf);
        }
        sb.append("\n== устройства ==\n").append(devDump);
        String r = sb.toString();
        return r.length() > 90000 ? r.substring(0, 90000) : r;
    }

    // ------------------------------------------------------------------ геймпад через getevent (работает и при выключенном экране)

    private static final Map<String, Integer> PAD_KEYS = new HashMap<String, Integer>();
    static {
        String[] n = {"BTN_GAMEPAD", "BTN_SOUTH", "BTN_A", "BTN_EAST", "BTN_B", "BTN_NORTH", "BTN_X", "BTN_WEST", "BTN_Y", "BTN_TL", "BTN_TR",
                "BTN_TL2", "BTN_TR2", "BTN_SELECT", "BTN_START", "BTN_MODE", "BTN_THUMBL", "BTN_THUMBR",
                "BTN_DPAD_UP", "BTN_DPAD_DOWN", "BTN_DPAD_LEFT", "BTN_DPAD_RIGHT"};
        int[] k = {KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BUTTON_B,
                KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_BUTTON_Y, KeyEvent.KEYCODE_BUTTON_Y,
                KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_BUTTON_L2, KeyEvent.KEYCODE_BUTTON_R2,
                KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_BUTTON_MODE,
                KeyEvent.KEYCODE_BUTTON_THUMBL, KeyEvent.KEYCODE_BUTTON_THUMBR,
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT};
        for (int i = 0; i < n.length; i++) PAD_KEYS.put(n[i], Integer.valueOf(k[i]));
    }

    private static String bridgeName(int code) {
        String n = KeyEvent.keyCodeToString(code);
        return n.startsWith("KEYCODE_") ? n.substring(8) : "KEY_" + code;
    }

    private static boolean isPadEvent(KeyEvent e) {
        if ((e.getSource() & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD) return true;
        return KeyEvent.isGamepadButton(e.getKeyCode());
    }

    /** События геймпада из getevent (поток чтения): кнопки и оси идут в общую обработку модуля (главный поток). */
    private void handlePad(String path, String type, String code, String val) {
        if ("EV_KEY".equals(type)) {
            final boolean down;
            if ("DOWN".equals(val)) down = true;
            else if ("UP".equals(val)) down = false;
            else return;
            Integer k = PAD_KEYS.get(code);
            final String name = k != null ? bridgeName(k.intValue()) : code.replaceAll("[^A-Za-z0-9_]", "_");
            postMain(new Runnable() { @Override public void run() { padRoute(name, down, CH_EVDEV); } });
            return;
        }
        float[] a = padAxes.get(path);
        if (a == null) { a = new float[8]; padAxes.put(path, a); padSent.put(path, new float[8]); }
        if ("EV_SYN".equals(type)) {
            float[] last = padSent.get(path);
            boolean changed = false;
            for (int i = 0; i < 8; i++) if (a[i] != last[i]) { changed = true; break; }
            if (changed) {
                System.arraycopy(a, 0, last, 0, 8);
                final float[] ac = a.clone();
                postMain(new Runnable() { @Override public void run() { padAxesMain(CH_EVDEV, ac); } });
            }
            return;
        }
        if (!"EV_ABS".equals(type)) return;
        Map<String, int[]> rg = absRange.get(path);
        int[] r = rg == null ? null : rg.get(code);
        int v = parseHex(val);
        float span = r == null ? 0f : (float) (r[1] - r[0]);
        float n = span == 0f ? 0f : (v - r[0]) * 2f / span - 1f;
        float u = span == 0f ? 0f : (v - r[0]) / span;
        boolean hasRx = rg != null && rg.containsKey("ABS_RX");
        if ("ABS_X".equals(code)) a[0] = n;
        else if ("ABS_Y".equals(code)) a[1] = n;
        else if ("ABS_RX".equals(code)) a[2] = n;
        else if ("ABS_RY".equals(code)) a[3] = n;
        else if ("ABS_Z".equals(code)) { if (hasRx) a[6] = u; else a[2] = n; }
        else if ("ABS_RZ".equals(code)) { if (hasRx) a[7] = u; else a[3] = n; }
        else if ("ABS_BRAKE".equals(code)) a[6] = u;
        else if ("ABS_GAS".equals(code)) a[7] = u;
        else if ("ABS_HAT0X".equals(code)) a[4] = v;
        else if ("ABS_HAT0Y".equals(code)) a[5] = v;
    }

    // ---- новое устройство (геймпад проснулся и появился под новым номером): список геймпадов и пределы осей читаются заново

    private volatile long readStartAt;
    private final Runnable rescanR = new Runnable() {
        @Override public void run() {
            Thread t = new Thread(new Runnable() { @Override public void run() { scanExcluded(); scanNames(); } }, "Joysticks-rescan");
            t.setDaemon(true);
            t.start();
        }
    };

    private void scheduleRescan() {
        if (SystemClock.uptimeMillis() - readStartAt < 3000) return;   // при запуске getevent сам перечисляет все устройства
        Handler h = main;
        if (h == null) return;
        h.removeCallbacks(rescanR);
        h.postDelayed(rescanR, 400);
    }

    // ---- общий вход кнопок геймпада: из getevent и из службы; события одной кнопки из разных каналов склеиваются

    private final Map<String, long[]> padMask = new HashMap<String, long[]>();      // имя -> {биты каналов, время нажатия}
    private final Map<String, Boolean> padV = new HashMap<String, Boolean>();       // виртуальные кнопки осей по каналам

    /** Главный поток. Действие стартует с первого канала, а заканчивается, когда отпущен последний. */
    private void padRoute(String name, boolean down, int ch) {
        if (!alive || main == null) return;
        long[] m = padMask.get(name);
        if (m == null) { m = new long[2]; padMask.put(name, m); }
        long now = SystemClock.uptimeMillis();
        String sig = "G|" + name;
        if (down) {
            if (m[0] != 0 && now - m[1] > 4000) m[0] = 0;            // залипшая кнопка
            boolean first = m[0] == 0;
            m[0] |= 1L << ch;
            m[1] = now;
            if (first) keyDown(sig);
        } else {
            if ((m[0] & (1L << ch)) == 0) return;                    // это отпускание уже учтено
            m[0] &= ~(1L << ch);
            if (m[0] == 0) keyUp(sig);
        }
    }

    /** Порог с гистерезисом: включается выше 0.55, выключается ниже 0.35. */
    private void padHyst(int ch, String name, float v) {
        String k = ch + name;
        Boolean cur = padV.get(k);
        boolean was = cur != null && cur.booleanValue();
        boolean on = was ? v > 0.35f : v > 0.55f;
        if (on != was) { padV.put(k, Boolean.valueOf(on)); padRoute(name, on, ch); }
    }

    /** Стик как четыре кнопки; при диагонали побеждает ось с большим отклонением. */
    private void padStick(int ch, String up, String down, String left, String right, float x, float y) {
        float ax = Math.abs(x), ay = Math.abs(y);
        float xv = ax >= ay ? x : 0f;
        float yv = ay > ax ? y : 0f;
        padHyst(ch, left, -xv);
        padHyst(ch, right, xv);
        padHyst(ch, up, -yv);
        padHyst(ch, down, yv);
    }

    /** Все оси: стики -1..1, курки 0..1, крестовина -1..1 (a: lx, ly, rx, ry, hx, hy, lt, rt). Главный поток. */
    private void padAxesMain(int ch, float[] a) {
        if (!alive || prefs == null) return;
        boolean dialOn = prefs.getBoolean("pad_dial", true) && uiOpen == 0 && activeCtx() == null && !linuxMode();
        boolean dl = prefs.getBoolean("pad_dial_left", false);
        if (dialOn) padDial(dl ? a[0] : a[2], dl ? a[1] : a[3]);
        else if (padDialActive) padDial(0f, 0f);
        boolean dialStick = prefs.getBoolean("pad_dial", true) && !linuxMode();      // стик-циферблат не работает как четыре кнопки
        padStick(ch, "LS_UP", "LS_DOWN", "LS_LEFT", "LS_RIGHT", dialStick && dl ? 0f : a[0], dialStick && dl ? 0f : a[1]);
        padStick(ch, "RS_UP", "RS_DOWN", "RS_LEFT", "RS_RIGHT", dialStick && !dl ? 0f : a[2], dialStick && !dl ? 0f : a[3]);
        padHyst(ch, "BUTTON_L2", a[6]);
        padHyst(ch, "BUTTON_R2", a[7]);
        padHyst(ch, "DPAD_LEFT", -a[4]);
        padHyst(ch, "DPAD_RIGHT", a[4]);
        padHyst(ch, "DPAD_UP", -a[5]);
        padHyst(ch, "DPAD_DOWN", a[5]);
    }

    // ---- стик-циферблат: вверх 0%, вправо 25%, вниз 50%, влево 75%; пока стик отклонён, плеер идёт на указанное место

    private boolean padDialActive;
    private float padDialPos = -1f, padDialSent = -1f;
    private long padDialSentAt;

    private void padDial(float x, float y) {
        float r = (float) Math.hypot(x, y);
        if (!padDialActive) {
            if (r < 0.75f) return;
            padDialActive = true;
            padDialSent = -1f;
        } else if (r < 0.45f) {
            padDialActive = false;
            float f = padDialPos;
            padDialPos = -1f;
            if (f >= 0f && Math.abs(f - padDialSent) > 0.002f) padSeek(f);
            padDialSent = -1f;
            return;
        }
        if (r < 0.6f) return;
        double deg = Math.toDegrees(Math.atan2(x, -y));
        if (deg < 0) deg += 360;
        padDialPos = (float) (deg / 360.0);
        long now = SystemClock.uptimeMillis();
        if (now - padDialSentAt >= 250 && (padDialSent < 0f || Math.abs(padDialPos - padDialSent) >= 0.01f)) {
            padDialSentAt = now;
            padDialSent = padDialPos;
            padSeek(padDialPos);
        }
    }

    /** Перемотка на долю трека: тот же seekFractionAny плеера, что у циферблата пульта; без плеера — через медиасессию. */
    private void padSeek(float f) {
        try {
            Object ap = playerObj();
            if (ap != null) {
                Method m = ap.getClass().getDeclaredMethod("seekFractionAny", float.class);
                m.setAccessible(true);
                m.invoke(ap, Float.valueOf(f));
                return;
            }
        } catch (Throwable t) { }
        Context c = ctx;
        if (c == null) return;
        try {
            List<MediaController> list = sessions(c);
            if (list == null) return;
            MediaController mc = pickController(list);
            if (mc == null) return;
            MediaMetadata md = mc.getMetadata();
            long dur = md == null ? 0 : md.getLong(MediaMetadata.METADATA_KEY_DURATION);
            PlaybackState ps = mc.getPlaybackState();
            if (dur <= 0 || ps == null || (ps.getActions() & PlaybackState.ACTION_SEEK_TO) == 0) return;
            mc.getTransportControls().seekTo((long) (dur * Math.max(0f, Math.min(1f, f))));
        } catch (Throwable t) { }
    }

    // ---- служба специальных возможностей: кнопки и (Android 14+) оси

    @Override
    public boolean onKeyEvent(KeyEvent e) {
        try {
            if (!alive || main == null || !isPadEvent(e)) return false;
            String name = bridgeName(e.getKeyCode());
            boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
            if (down && e.getRepeatCount() > 0) return padConsumes(name);
            padRoute(name, down, CH_SERVICE);
            return padConsumes(name);
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public void onMotionEvent(MotionEvent e) {
        try {
            feedMotion(e);
        } catch (Throwable ignored) { }
    }

    private static boolean hasAxis(InputDevice d, int axis) {
        return d != null && d.getMotionRange(axis) != null;
    }

    private void feedMotion(MotionEvent e) {
        if ((e.getSource() & InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK) return;
        if (e.getActionMasked() != MotionEvent.ACTION_MOVE) return;
        InputDevice dev = e.getDevice();
        float lx = e.getAxisValue(MotionEvent.AXIS_X), ly = e.getAxisValue(MotionEvent.AXIS_Y);
        float rx, ry, lt, rt;
        boolean trig = hasAxis(dev, MotionEvent.AXIS_LTRIGGER) || hasAxis(dev, MotionEvent.AXIS_BRAKE);
        boolean rxy = hasAxis(dev, MotionEvent.AXIS_RX) && hasAxis(dev, MotionEvent.AXIS_RY);
        if (trig) {
            lt = Math.max(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE));
            rt = Math.max(e.getAxisValue(MotionEvent.AXIS_RTRIGGER), e.getAxisValue(MotionEvent.AXIS_GAS));
            if (rxy && !hasAxis(dev, MotionEvent.AXIS_Z)) {
                rx = e.getAxisValue(MotionEvent.AXIS_RX);
                ry = e.getAxisValue(MotionEvent.AXIS_RY);
            } else {
                rx = e.getAxisValue(MotionEvent.AXIS_Z);
                ry = e.getAxisValue(MotionEvent.AXIS_RZ);
            }
        } else if (rxy) {
            rx = e.getAxisValue(MotionEvent.AXIS_RX);
            ry = e.getAxisValue(MotionEvent.AXIS_RY);
            lt = Math.max(0f, e.getAxisValue(MotionEvent.AXIS_Z));
            rt = Math.max(0f, e.getAxisValue(MotionEvent.AXIS_RZ));
        } else {
            rx = e.getAxisValue(MotionEvent.AXIS_Z);
            ry = e.getAxisValue(MotionEvent.AXIS_RZ);
            lt = 0f;
            rt = 0f;
        }
        float[] a = {lx, ly, rx, ry, e.getAxisValue(MotionEvent.AXIS_HAT_X), e.getAxisValue(MotionEvent.AXIS_HAT_Y), lt, rt};
        padAxesMain(CH_MOTION, a);
    }

    /** Нужно ли поглотить событие службы: на кнопку есть действие в текущем профиле и включён перехват (или открыт экран настроек). */
    private boolean padConsumes(String name) {
        if (uiOpen > 0) return true;
        SharedPreferences p = prefs;
        if (p == null) return false;
        int pr = curProfile();
        String sig = "G|" + name;
        boolean mapped = resolve(sig, "S", pr) != null || resolve(sig, "D", pr) != null || resolve(sig, "L", pr) != null;
        return mapped && p.getBoolean("intercept_" + pr, true);
    }

    // ---- назначения кнопок геймпада и профили

    /**
     * Функция кнопки в профиле [prof]. Профили общие для геймпада и пульта. В профиле 1..3 незаданное берётся
     * из основного, явное «none» значит «не назначено»; в основном профиле у геймпада действует умолчание GDEF, пока нет своего значения.
     * Профиль «Режим Linux»: всё, что не назначено в нём самом, уходит в Linux (поэтому в нём стоит назначить кнопку выхода: «Профиль: …»).
     */
    private String resolve(String sig, String g, int prof) {
        if (prof == PROF_LINUX) {                       // всё в Linux, если в этом профиле кнопке не назначено своё
            String own = bound.get(sig + "#" + g + "@" + prof);
            if (own != null) return "none".equals(own) ? null : own;
            return "linux";
        }
        if (prof > 0) {
            String v = bound.get(sig + "#" + g + "@" + prof);
            if (v != null) return "none".equals(v) ? null : v;
        }
        String v = bound.get(sig + "#" + g);
        if (v == null) v = GDEF.get(sig + "#" + g);
        return v == null || "none".equals(v) ? null : v;
    }

    private volatile String fgPackage;
    private volatile String mediaPkg;
    private long fgCheckedAt, mediaCheckedAt;

    private static boolean isIgnoredPackage(Context c, String pkg) {
        if (pkg.equals(c.getPackageName()) || pkg.equals("com.android.systemui")) return true;
        try {
            String ime = Settings.Secure.getString(c.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
            if (ime != null) {
                ComponentName cn = ComponentName.unflattenFromString(ime);
                if (cn != null && pkg.equals(cn.getPackageName())) return true;
            }
        } catch (Throwable ignored) { }
        return false;
    }

    /** Приложение на переднем плане: события окон и раз в 0,4 с активное окно; при выключенном экране остаётся последнее известное. */
    private String foreground() {
        AccessibilityService s = svc;
        long now = SystemClock.uptimeMillis();
        if (s != null && now - fgCheckedAt > 400) {
            fgCheckedAt = now;
            try {
                AccessibilityNodeInfo root = s.getRootInActiveWindow();
                if (root != null) {
                    CharSequence pk = root.getPackageName();
                    root.recycle();
                    if (pk != null && !isIgnoredPackage(s, pk.toString())) fgPackage = pk.toString();
                }
            } catch (Throwable ignored) { }
        }
        return fgPackage;
    }

    /** Владелец сессии плеера (нужен доступ к уведомлениям); раз в 0,4 с. */
    private String mediaOwner() {
        Context c = ctx;
        long now = SystemClock.uptimeMillis();
        if (c != null && now - mediaCheckedAt > 400) {
            mediaCheckedAt = now;
            List<MediaController> list = sessions(c);
            if (list != null) {
                MediaController mc = pickController(list);
                mediaPkg = mc == null ? null : mc.getPackageName();
            }
        }
        return mediaPkg;
    }

    private static String profileApps(SharedPreferences p, int n) {
        String s = p.getString("profile_apps_" + n, null);
        if (s == null && n == 1) s = p.getString("profile_apps", "");
        return s == null ? "" : s;
    }

    private static int profileFor(SharedPreferences p, String pkg) {
        for (int n = 1; n < APP_PROFILES; n++) {
            String csv = profileApps(p, n);
            if (csv.length() == 0) continue;
            for (String x : csv.split("[,; \\n]+")) if (x.equals(pkg)) return n;
        }
        return 0;
    }

    private static String profName(int n) { return n == 0 ? "Основной" : n == PROF_LINUX ? "Режим Linux" : n == PROF_ALARM ? "Будильник" : "Профиль " + n; }

    /** Действующий профиль (общий для геймпада и пульта): ручной выбор, затем Linux (если скрипт подключён и это разрешено), затем приложение с медиасессией, затем приложение в окне; иначе основной. Будильник включается отдельно (activeCtx). */
    private int curProfile() {
        SharedPreferences p = prefs;
        if (p == null) return 0;
        int manual = p.getInt("manual_profile", 0);
        if (manual >= 1 && manual < PROFILES) return manual;
        if (p.getBoolean("linux_auto", false) && !linuxClients.isEmpty()) return PROF_LINUX;
        String[] cands = {mediaOwner(), foreground()};
        for (String pkg : cands) {
            if (pkg == null) continue;
            int n = profileFor(p, pkg);
            if (n != 0) return n;
        }
        return 0;
    }

    /** Профиль «Режим Linux» действует сейчас (будильник, пока звонит, главнее). */
    private boolean linuxMode() {
        return activeCtx() == null && curProfile() == PROF_LINUX;
    }

    private void setManualProfile(String a) {
        SharedPreferences p = prefs;
        if (p == null) return;
        int cur = p.getInt("manual_profile", 0);
        int next;
        if (a.equals("profile_next")) next = cur >= PROFILES - 1 ? 0 : cur + 1;
        else if (a.equals("profile_auto")) next = 0;
        else if (a.equals("profile_linux")) next = PROF_LINUX;
        else next = a.charAt(8) - '0';
        if (next < 0 || next >= PROFILES) next = 0;
        p.edit().putInt("manual_profile", next).apply();
        beep(next);
    }

    /** Столько коротких сигналов, какой номер профиля; один длинный низкий сигнал: автоматический выбор. */
    private void beep(final int n) {
        final Handler h = main;
        if (h == null) return;
        try {
            final ToneGenerator tg = new ToneGenerator(AudioManager.STREAM_MUSIC, 90);
            long total;
            if (n <= 0) {
                tg.startTone(ToneGenerator.TONE_PROP_NACK, 400);
                total = 700;
            } else {
                for (int i = 0; i < n; i++) {
                    h.postDelayed(new Runnable() { @Override public void run() { tg.startTone(ToneGenerator.TONE_PROP_BEEP, 150); } }, i * 320L);
                }
                total = n * 320L + 500;
            }
            h.postDelayed(new Runnable() { @Override public void run() { tg.release(); } }, total);
        } catch (Throwable ignored) { }
    }

    private void applyChannels() {
        SharedPreferences p = prefs;
        AccessibilityService s = svc;
        boolean axes = p == null || p.getBoolean("axes_service", true);
        if (s instanceof CoreAccessibilityService) ((CoreAccessibilityService) s).setMotionCapture(axes);
        if (p == null || p.getBoolean("linux_bridge", true)) startLinuxServer();
        else stopLinuxServer();
    }

    // ---- системные действия и управление плеером через медиасессию

    private long seekTarget, seekAt;
    private boolean torchOn;
    private String torchId;

    private static List<MediaController> sessions(Context c) {
        try {
            MediaSessionManager msm = (MediaSessionManager) c.getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (msm == null) return null;
            return msm.getActiveSessions(new ComponentName(c, "im.manus.universalhost.CoreNotificationListener"));
        } catch (Throwable t) {
            return null;
        }
    }

    /** Сессия плеера: играющая, иначе самая приоритетная. */
    private static MediaController pickController(List<MediaController> list) {
        MediaController first = null;
        for (MediaController mc : list) {
            PlaybackState ps = mc.getPlaybackState();
            if (ps != null && ps.getState() == PlaybackState.STATE_PLAYING) return mc;
            if (first == null) first = mc;
        }
        return first;
    }

    private static boolean isMediaAction(String a) {
        return "play_pause".equals(a) || "play".equals(a) || "pause".equals(a) || "next".equals(a)
                || "prev".equals(a) || "stop".equals(a) || "seek_fwd".equals(a) || "seek_back".equals(a);
    }

    /** Команда напрямую сессии плеера. 1: выполнено. 2: активной сессии нет. 0: идти обычной медиаклавишей. */
    private int viaController(Context c, String a) {
        if (!isMediaAction(a)) return 0;
        SharedPreferences p = prefs;
        if (p != null && !p.getBoolean("direct_control", true)) return 0;
        List<MediaController> list = sessions(c);
        if (list == null) return 0;
        MediaController mc = pickController(list);
        if (mc == null) return 2;
        MediaController.TransportControls tc = mc.getTransportControls();
        PlaybackState ps = mc.getPlaybackState();
        boolean playing = ps != null && ps.getState() == PlaybackState.STATE_PLAYING;
        if (a.equals("play_pause")) { if (playing) tc.pause(); else tc.play(); }
        else if (a.equals("play")) tc.play();
        else if (a.equals("pause")) tc.pause();
        else if (a.equals("next")) tc.skipToNext();
        else if (a.equals("prev")) tc.skipToPrevious();
        else if (a.equals("stop")) tc.stop();
        else {
            if (ps == null || (ps.getActions() & PlaybackState.ACTION_SEEK_TO) == 0) return 0;
            long now = SystemClock.elapsedRealtime();
            long pos;
            if (now - seekAt < 600) {
                pos = seekTarget;     // при удержании плеер не успевает обновить позицию, считаем от прошлой цели
            } else {
                pos = ps.getPosition();
                if (playing) pos += (long) ((now - ps.getLastPositionUpdateTime()) * ps.getPlaybackSpeed());
            }
            long step = (p == null ? 10 : p.getInt("seek_s", 10)) * 1000L;
            seekTarget = Math.max(0, pos + (a.equals("seek_fwd") ? step : -step));
            seekAt = now;
            tc.seekTo(seekTarget);
        }
        return 1;
    }

    private long screenAt;                             // защита от двойного срабатывания: два нажатия подряд вернули бы экран назад

    /** Экран выключить или включить клавишей питания через Shizuku (служба спецвозможностей умеет только выключать). */
    private void toggleScreen() {
        long now = SystemClock.elapsedRealtime();
        if (now - screenAt < 700) return;
        screenAt = now;
        new Thread(new Runnable() {
            @Override public void run() {
                if (ShizukuBridge.exec("input keyevent 26").getCode() == 0) return;
                postMain(new Runnable() { @Override public void run() { toast("Shizuku не выполнил клавишу питания"); } });
            }
        }, "Joysticks-screen").start();
    }

    private static boolean isSystemFn(String fn) {
        return "back".equals(fn) || "home".equals(fn) || "recents".equals(fn) || "notifications".equals(fn)
                || "quick_settings".equals(fn) || "power".equals(fn) || "lock".equals(fn) || "screenshot".equals(fn)
                || "swipe_up".equals(fn) || "swipe_down".equals(fn);
    }

    private void runSystem(String fn) {
        AccessibilityService s = svc;
        if (s == null) { toast("Нужна служба специальных возможностей"); return; }
        if (fn.equals("back")) s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK);
        else if (fn.equals("home")) s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME);
        else if (fn.equals("recents")) s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS);
        else if (fn.equals("notifications")) s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS);
        else if (fn.equals("quick_settings")) s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS);
        else if (fn.equals("power")) s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_POWER_DIALOG);
        else if (fn.equals("lock")) { if (Build.VERSION.SDK_INT >= 28) s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN); }
        else if (fn.equals("screenshot")) { if (Build.VERSION.SDK_INT >= 28) s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT); }
        else if (fn.equals("swipe_up")) swipe(s, true);
        else if (fn.equals("swipe_down")) swipe(s, false);
    }

    private static void swipe(AccessibilityService s, boolean up) {
        android.util.DisplayMetrics dm = s.getResources().getDisplayMetrics();
        float x = dm.widthPixels / 2f;
        float y1 = dm.heightPixels * (up ? 0.7f : 0.3f);
        float y2 = dm.heightPixels * (up ? 0.3f : 0.7f);
        Path p = new Path();
        p.moveTo(x, y1);
        p.lineTo(x, y2);
        GestureDescription.Builder b = new GestureDescription.Builder();
        b.addStroke(new GestureDescription.StrokeDescription(p, 0, 220));
        s.dispatchGesture(b.build(), null, null);
    }

    private void torch(Context c) throws Exception {
        CameraManager cm = (CameraManager) c.getSystemService(Context.CAMERA_SERVICE);
        if (cm == null) return;
        if (torchId == null) {
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                Boolean flash = cc.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
                if (flash != null && flash.booleanValue() && facing != null && facing.intValue() == CameraCharacteristics.LENS_FACING_BACK) {
                    torchId = id;
                    break;
                }
            }
        }
        if (torchId == null) return;
        torchOn = !torchOn;
        cm.setTorchMode(torchId, torchOn);
    }

    private void launchApp(String pkg) {
        Context c = ctx;
        if (c == null) return;
        try {
            Intent i = c.getPackageManager().getLaunchIntentForPackage(pkg);
            if (i == null) { toast("Приложение не найдено: " + pkg); return; }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
        } catch (Throwable t) { toast("Не удалось открыть приложение"); }
    }

    // ---- мост в Linux: сервер на 127.0.0.1:8765, строки «ИМЯ press|double|long» (имена геймпада: BUTTON_A, LS_UP; пульта: REMOTE_…)

    private static final int LINUX_PORT = 8765;
    private volatile boolean linuxRun;
    private volatile ServerSocket linuxServer;
    private volatile String linuxError = "";
    private final List<Socket> linuxClients = new CopyOnWriteArrayList<Socket>();
    private ExecutorService linuxWriter;
    private int linuxSent;

    private synchronized void startLinuxServer() {
        if (linuxRun) return;
        linuxRun = true;
        if (linuxWriter == null) linuxWriter = Executors.newSingleThreadExecutor();
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                while (linuxRun) {
                    ServerSocket ss = null;
                    try {
                        ss = new ServerSocket();
                        ss.setReuseAddress(true);
                        ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), LINUX_PORT), 8);
                        linuxServer = ss;
                        linuxError = "";
                        while (linuxRun && !ss.isClosed()) {
                            Socket c = ss.accept();
                            c.setTcpNoDelay(true);
                            linuxClients.add(c);
                        }
                    } catch (IOException e) {
                        if (linuxRun) linuxError = "порт " + LINUX_PORT + ": " + e.getMessage() + " (выключен ли модуль «Геймпад»?)";
                    } finally {
                        try { if (ss != null) ss.close(); } catch (IOException ignored) { }
                        if (linuxServer == ss) linuxServer = null;
                    }
                    if (!linuxRun) break;
                    try { Thread.sleep(5000); } catch (InterruptedException e) { break; }
                }
            }
        }, "Joysticks-linux-accept");
        t.setDaemon(true);
        t.start();
    }

    private synchronized void stopLinuxServer() {
        linuxRun = false;
        ServerSocket ss = linuxServer;
        linuxServer = null;
        try { if (ss != null) ss.close(); } catch (IOException ignored) { }
        for (Socket c : linuxClients) { try { c.close(); } catch (IOException ignored) { } }
        linuxClients.clear();
        if (linuxWriter != null) linuxWriter.shutdownNow();
        linuxWriter = null;
    }

    private void linuxSend(String name, String kind) {
        ExecutorService w = linuxWriter;
        if (w == null) return;
        final byte[] bytes = (name + " " + kind + "\n").getBytes();
        linuxSent++;
        try {
            w.execute(new Runnable() {
                @Override public void run() {
                    for (Socket c : linuxClients) {
                        try {
                            OutputStream o = c.getOutputStream();
                            o.write(bytes);
                            o.flush();
                        } catch (IOException e) {
                            linuxClients.remove(c);
                            try { c.close(); } catch (IOException ignored) { }
                        }
                    }
                }
            });
        } catch (Throwable ignored) { }
    }

    private String linuxStatus() {
        return "Linux: " + (linuxServer != null ? "сервер слушает 127.0.0.1:" + LINUX_PORT : "сервер не запущен " + linuxError)
                + ", клиентов " + linuxClients.size() + ", отправлено " + linuxSent;
    }

    /** Кнопка в Linux: «BUTTON_A press» у геймпада; у пульта «REMOTE_up press» по месту на схеме, а пока кнопка к схеме не привязана, «REMOTE_<код> press». */
    private void sendLinux(String sig, String g) {
        String name;
        if (sig.startsWith("G|")) {
            name = sig.substring(2);
        } else {
            String slot = slotOf(sig);
            if (slot != null) {
                name = "REMOTE_" + slot;
            } else {
                String[] parts = sig.split("\\|");
                name = "REMOTE_" + (parts.length > 1 ? parts[1] : sig);
            }
        }
        name = name.replaceAll("[^A-Za-z0-9_]", "_");
        linuxSend(name, "D".equals(g) ? "double" : "L".equals(g) ? "long" : "press");
    }

    // ---- мост USB: ADB другого телефона (кабель OTG) <-> 127.0.0.1:15555

    /** Ключ порядка плиток в настройках (как ORDER_KEY хоста). */
    private static final String ORDER_PREF = "_host_order";

    private static final String USB_HELP = "Второй телефон подключается кабелем OTG, на нём включена отладка по USB.\n"
            + "В Linux (Omalauncher):\n"
            + "  sudo pacman -S --needed android-tools\n"
            + "  adb connect 127.0.0.1:15555\n"
            + "На втором телефоне подтвердите отладку.\n"
            + "Прямой доступ к USB (MediaTek, mtkclient) есть в самом лаунчере: omalauncher usb list, omalauncher usb open.";

    private final AdbBridge usb = new AdbBridge();

    /**
     * Дескриптор USB-устройства другому приложению не передать, поэтому обмен с телефоном ведёт сам модуль,
     * а Linux подключается обычным «adb connect» по локальному TCP. Один клиент за раз.
     */
    private static final class AdbBridge {
        private static final int PORT = 15555, CHUNK = 16384, MAX_PAYLOAD = 4 << 20;
        private static final String PERM = "im.manus.universalhost.usb.USB_PERMISSION";
        volatile String state = "мост выключен";
        private volatile ServerSocket server;
        private volatile Socket client;
        private Context watchContext;
        private BroadcastReceiver attach;

        /** Спросить разрешение заранее, до adb connect. */
        private void ask(final Context c) {
            Thread t = new Thread(new Runnable() {
                @Override public void run() {
                    UsbManager um = (UsbManager) c.getSystemService(Context.USB_SERVICE);
                    if (um == null) return;
                    try {
                        for (UsbDevice d : um.getDeviceList().values()) if (adbInterface(d) != null) permission(c, um, d);
                    } catch (Exception e) {
                        state = "запрос разрешения не прошёл: " + e.getMessage();
                    }
                }
            }, "Joysticks-usb-ask");
            t.setDaemon(true);
            t.start();
        }

        synchronized void start(final Context c) {
            if (server != null) return;
            final ServerSocket ss;
            try {
                ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 1);
            } catch (IOException e) {
                state = "порт " + PORT + " не открылся: " + e.getMessage();
                return;
            }
            server = ss;
            watchContext = c;
            attach = new BroadcastReceiver() {
                @Override public void onReceive(Context cc, Intent i) { ask(c); }
            };
            IntentFilter f = new IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED);
            if (Build.VERSION.SDK_INT >= 33) c.registerReceiver(attach, f, Context.RECEIVER_NOT_EXPORTED);
            else c.registerReceiver(attach, f);
            ask(c);
            state = "жду adb connect 127.0.0.1:" + PORT;
            Thread t = new Thread(new Runnable() {
                @Override public void run() {
                    while (!ss.isClosed()) {
                        try {
                            Socket s = ss.accept();
                            client = s;
                            try {
                                serve(c, s);
                            } catch (Throwable e) {
                                state = "ошибка: " + e.getMessage();
                            } finally {
                                client = null;
                                s.close();
                            }
                        } catch (IOException e) {
                            break;
                        }
                    }
                }
            }, "Joysticks-usb");
            t.setDaemon(true);
            t.start();
        }

        synchronized void stop() {
            if (attach != null) { watchContext.unregisterReceiver(attach); attach = null; }
            ServerSocket ss = server;
            server = null;
            Socket s = client;
            try { if (ss != null) ss.close(); } catch (IOException ignored) { }
            try { if (s != null) s.close(); } catch (IOException ignored) { }
            state = "мост выключен";
        }

        String status(Context c) {
            UsbManager um = (UsbManager) c.getSystemService(Context.USB_SERVICE);
            if (um == null) return "на этом телефоне нет USB-хоста";
            StringBuilder sb = new StringBuilder(state);
            if (um.getDeviceList().isEmpty()) sb.append("\nUSB-устройств не видно");
            for (UsbDevice d : um.getDeviceList().values()) {
                sb.append('\n').append(adbInterface(d) != null ? "📲 " : "🔌 ").append(label(d));
            }
            return sb.toString();
        }

        private static String label(UsbDevice d) {
            String n = d.getProductName();
            return (n != null ? n : "устройство") + String.format(java.util.Locale.US, " (%04x:%04x)", d.getVendorId(), d.getProductId());
        }

        /** Интерфейс ADB: класс 0xFF, подкласс 0x42, протокол 1. */
        private static UsbInterface adbInterface(UsbDevice d) {
            for (int i = 0; i < d.getInterfaceCount(); i++) {
                UsbInterface f = d.getInterface(i);
                if (f.getInterfaceClass() == UsbConstants.USB_CLASS_VENDOR_SPEC && f.getInterfaceSubclass() == 0x42
                        && f.getInterfaceProtocol() == 1) return f;
            }
            return null;
        }

        private void serve(Context c, final Socket s) throws Exception {
            final UsbManager um = (UsbManager) c.getSystemService(Context.USB_SERVICE);
            UsbDevice found = null;
            if (um != null) for (UsbDevice d : um.getDeviceList().values()) if (adbInterface(d) != null) found = d;
            if (found == null) { state = "нет телефона с отладкой по USB"; return; }
            final UsbDevice dev = found;
            if (!permission(c, um, dev)) { state = "нет разрешения на " + label(dev); return; }
            UsbInterface itf = adbInterface(dev);
            UsbEndpoint in = null, out = null;
            for (int i = 0; i < itf.getEndpointCount(); i++) {
                UsbEndpoint e = itf.getEndpoint(i);
                if (e.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
                if (e.getDirection() == UsbConstants.USB_DIR_IN) in = e; else out = e;
            }
            final UsbDeviceConnection conn = um.openDevice(dev);
            if (conn == null || in == null || out == null || !conn.claimInterface(itf, true)) {
                if (conn != null) conn.close();
                state = "не удалось открыть " + label(dev);
                return;
            }
            state = "подключено: " + label(dev);
            final UsbEndpoint epIn = in;
            Thread down = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        fromPhone(um, dev, conn, epIn, s);
                    } catch (Throwable ignored) { }
                    try { s.close(); } catch (IOException ignored) { }
                }
            }, "Joysticks-usb-in");
            down.start();
            try {
                toPhone(conn, out, new DataInputStream(s.getInputStream()));
            } catch (IOException ignored) {
                // клиент отключился
            } finally {
                s.close();
                down.join();
                conn.releaseInterface(itf);
                conn.close();
                state = "жду adb connect 127.0.0.1:" + PORT;
            }
        }

        private static int le(byte[] b, int at) {
            return (b[at] & 0xff) | (b[at + 1] & 0xff) << 8 | (b[at + 2] & 0xff) << 16 | (b[at + 3] & 0xff) << 24;
        }

        /** Сообщение ADB: заголовок 24 байта (длина данных в байтах 12..15) и данные; по USB это отдельные передачи. */
        private static void toPhone(UsbDeviceConnection conn, UsbEndpoint out, DataInputStream in) throws IOException {
            byte[] head = new byte[24];
            while (true) {
                in.readFully(head);
                int size = le(head, 12);
                if (size < 0 || size > MAX_PAYLOAD) throw new IOException("неверная длина");
                byte[] body = new byte[size];
                in.readFully(body);
                write(conn, out, head);
                if (size == 0) continue;
                write(conn, out, body);
                if (size % out.getMaxPacketSize() == 0) conn.bulkTransfer(out, head, 0, 1000);   // пустой пакет в конце
            }
        }

        private static void write(UsbDeviceConnection conn, UsbEndpoint out, byte[] data) throws IOException {
            int done = 0;
            while (done < data.length) {
                int n = conn.bulkTransfer(out, data, done, Math.min(CHUNK, data.length - done), 5000);
                if (n <= 0) throw new IOException("запись USB не прошла");
                done += n;
            }
        }

        private static void fromPhone(UsbManager um, UsbDevice dev, UsbDeviceConnection conn, UsbEndpoint in, Socket s) throws IOException {
            byte[] buf = new byte[CHUNK];
            OutputStream o = s.getOutputStream();
            while (!s.isClosed() && um.getDeviceList().containsKey(dev.getDeviceName())) {
                int n = conn.bulkTransfer(in, buf, CHUNK, 500);             // -1: данных пока нет
                if (n != 24 || (le(buf, 0) ^ le(buf, 20)) != -1) continue;    // ждём заголовок, остатки прошлого сеанса пропускаем
                int left = le(buf, 12);
                if (left < 0 || left > MAX_PAYLOAD) continue;
                o.write(buf, 0, 24);
                while (left > 0) {
                    n = conn.bulkTransfer(in, buf, Math.min(CHUNK, left), 5000);
                    if (n <= 0) throw new IOException("чтение USB оборвалось");
                    o.write(buf, 0, n);
                    left -= n;
                }
                o.flush();
            }
        }

        /** Диалог разрешения Android; ждёт ответа до минуты, не из главного потока. */
        private static synchronized boolean permission(Context c, UsbManager um, UsbDevice dev) throws InterruptedException {
            if (um.hasPermission(dev)) return true;
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            BroadcastReceiver r = new BroadcastReceiver() {
                @Override public void onReceive(Context cc, Intent i) { latch.countDown(); }
            };
            if (Build.VERSION.SDK_INT >= 33) c.registerReceiver(r, new IntentFilter(PERM), Context.RECEIVER_NOT_EXPORTED);
            else c.registerReceiver(r, new IntentFilter(PERM));
            try {
                int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
                um.requestPermission(dev, PendingIntent.getBroadcast(c, 0, new Intent(PERM).setPackage(c.getPackageName()), flags));
                latch.await(60, java.util.concurrent.TimeUnit.SECONDS);
                return um.hasPermission(dev);
            } finally {
                c.unregisterReceiver(r);
            }
        }
    }

    // ---- команды телефона для Linux (по образцу Termux:API): 127.0.0.1:8766, клиент linux/phone

    private static final String PHONE_INSTALL_CMD = "mkdir -p ~/.local/bin && curl -fsSL "
            + "https://raw.githubusercontent.com/vladyslavbokovnia/Universal-application/main/linux/phone "
            + "-o ~/.local/bin/phone && chmod +x ~/.local/bin/phone && ~/.local/bin/phone help";

    private final PhoneApi phone = new PhoneApi();

    /** Один запрос на подключение: строка «API1», строка JSON {"args":[...]}; ответ: код возврата строкой и текст. */
    private static final class PhoneApi {
        private static final int PORT = 8766;
        private static final String HELP = "Приложения (Shizuku, работает с выключенным экраном):\n"
                + "  sh КОМАНДА            любая команда оболочки Android\n"
                + "  apps [часть имени]    список пакетов\n"
                + "  app-start|app-stop|app-kill|app-disable|app-enable ПАКЕТ\n"
                + "  app-current           приложение на экране\n"
                + "  screen on|off|status, key КОД, tap X Y, text СТРОКА\n"
                + "Телефон:\n"
                + "  battery, device, volume [ПОТОК ЧИСЛО], brightness 0-255, torch on|off, vibrate [мс]\n"
                + "  wifi [on|off|scan], bluetooth on|off, location, sensors, sensor ИМЯ, ir ЧАСТОТА a,b,c\n"
                + "  toast ТЕКСТ, notify ЗАГОЛОВОК ТЕКСТ, notify-remove, tts ТЕКСТ\n"
                + "  clipboard-get, clipboard-set ТЕКСТ, open ССЫЛКА, share ТЕКСТ, download ССЫЛКА\n"
                + "  contacts, call НОМЕР, call-log [N], sms-list [N], sms-send НОМЕР ТЕКСТ\n"
                + "  stt [ЯЗЫК]            распознать одну фразу с микрофона (по умолчанию ru-RU)\n"
                + "  cameras, photo [КАМЕРА], mic-start, mic-stop, wallpaper ФАЙЛ, scan ФАЙЛ\n"
                + "Системный выбор (пути ФАЙЛ — Android, /sdcard/...):\n"
                + "  storage-get ФАЙЛ      выбрать файл и скопировать его в ФАЙЛ\n"
                + "  saf-dir               выбрать папку (доступ запоминается), saf-dirs — список\n"
                + "  saf-ls URI, saf-read URI ФАЙЛ, saf-write URI ФАЙЛ, saf-create URI ИМЯ, saf-mkdir URI ИМЯ, saf-rm URI\n"
                + "  perms                 выдать все разрешения через Shizuku\n"
                + "Пути к файлам — Android (/sdcard/...).\n";

        /** Разрешения, которые выдаются командой pm grant (объявлены в манифесте приложения). */
        private static final String[] PERMS = {"RECORD_AUDIO", "CAMERA", "ACCESS_FINE_LOCATION", "ACCESS_COARSE_LOCATION",
                "ACCESS_BACKGROUND_LOCATION", "READ_CONTACTS", "WRITE_CONTACTS", "READ_SMS", "SEND_SMS", "RECEIVE_SMS",
                "READ_CALL_LOG", "WRITE_CALL_LOG", "READ_PHONE_STATE", "CALL_PHONE", "ANSWER_PHONE_CALLS", "READ_CALENDAR",
                "WRITE_CALENDAR", "BODY_SENSORS", "ACTIVITY_RECOGNITION", "BLUETOOTH_CONNECT", "BLUETOOTH_SCAN",
                "NEARBY_WIFI_DEVICES", "POST_NOTIFICATIONS", "READ_EXTERNAL_STORAGE", "WRITE_EXTERNAL_STORAGE",
                "READ_MEDIA_AUDIO", "READ_MEDIA_VIDEO", "READ_MEDIA_IMAGES", "WRITE_SECURE_SETTINGS"};

        volatile String state = "сервер выключен";
        private volatile ServerSocket server;
        private Context c;
        private android.media.MediaRecorder recorder;
        private String recording;
        private android.speech.tts.TextToSpeech tts;

        synchronized void start(Context context) {
            if (server != null) return;
            c = context;
            final ServerSocket ss;
            try {
                ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 8);
            } catch (IOException e) {
                state = "порт " + PORT + " не открылся: " + e.getMessage();
                return;
            }
            server = ss;
            state = "сервер слушает 127.0.0.1:" + PORT;
            Thread t = new Thread(new Runnable() {
                @Override public void run() {
                    while (!ss.isClosed()) {
                        try {
                            final Socket s = ss.accept();
                            new Thread(new Runnable() { @Override public void run() { handle(s); } }, "Joysticks-api-client").start();
                        } catch (IOException e) {
                            break;
                        }
                    }
                }
            }, "Joysticks-api");
            t.setDaemon(true);
            t.start();
        }

        synchronized void stop() {
            ServerSocket ss = server;
            server = null;
            try { if (ss != null) ss.close(); } catch (IOException ignored) { }
            try { if (recorder != null) micStop(); } catch (Throwable ignored) { }
            if (tts != null) tts.shutdown();
            tts = null;
            state = "сервер выключен";
        }

        private void handle(Socket s) {
            try {
                s.setSoTimeout(10000);
                BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8"));
                // первая строка отсекает веб-страницы: браузер может обратиться к порту только HTTP-запросом
                if (!"API1".equals(r.readLine())) return;
                org.json.JSONArray a = new org.json.JSONObject(r.readLine()).getJSONArray("args");
                String[] args = new String[a.length()];
                for (int i = 0; i < args.length; i++) args[i] = a.getString(i);
                String out;
                int code = 0;
                try {
                    out = command(args);
                } catch (SecurityException e) {
                    code = 1;
                    out = "нет разрешения (phone perms): " + e.getMessage();
                } catch (IndexOutOfBoundsException e) {
                    code = 2;
                    out = "мало аргументов\n" + HELP;
                } catch (Throwable e) {
                    code = 1;
                    out = "ошибка: " + e;
                }
                s.getOutputStream().write((code + "\n" + out + "\n").getBytes("UTF-8"));
            } catch (Throwable ignored) {
            } finally {
                try { s.close(); } catch (IOException ignored) { }
            }
        }

        private static String join(String[] a, int from) {
            if (a.length <= from) throw new IndexOutOfBoundsException();
            StringBuilder sb = new StringBuilder(a[from]);
            for (int i = from + 1; i < a.length; i++) sb.append(' ').append(a[i]);
            return sb.toString();
        }

        private static String quote(String s) { return "'" + s.replace("'", "'\\''") + "'"; }

        private static String shell(String cmd) {
            im.manus.universalhost.ShizukuResult r = ShizukuBridge.exec(cmd);
            if (r.getCode() != 0) throw new IllegalStateException("код " + r.getCode() + " " + r.getErr() + " " + r.getOut());
            return r.getErr().length() == 0 ? r.getOut() : r.getOut() + "\n" + r.getErr();
        }

        private Object service(String name) {
            Object o = c.getSystemService(name);
            if (o == null) throw new IllegalStateException("на этом телефоне нет службы " + name);
            return o;
        }

        private void open(Intent i) { c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }

        private String query(android.net.Uri uri, String[] cols, String order, int limit) {
            android.database.Cursor cur = c.getContentResolver().query(uri, cols, null, null, order);
            if (cur == null) return "пусто";
            StringBuilder sb = new StringBuilder();
            try {
                for (int n = 0; n < limit && cur.moveToNext(); n++) {
                    for (int i = 0; i < cur.getColumnCount(); i++) sb.append(i > 0 ? "\t" : "").append(String.valueOf(cur.getString(i)).replace('\n', ' '));
                    sb.append('\n');
                }
            } finally {
                cur.close();
            }
            return sb.toString();
        }

        private static File outFile(String ext) {
            File dir = new File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS), "UniversalPlugins");
            dir.mkdirs();
            return new File(dir, "phone-" + System.currentTimeMillis() + ext);
        }

        private String command(String[] a) throws Exception {
            String cmd = a.length == 0 ? "help" : a[0];
            switch (cmd) {
                case "help": return HELP;
                case "sh": return shell(join(a, 1));
                case "apps": return shell("pm list packages" + (a.length > 1 ? " " + quote(a[1]) : "") + " | sed s/package://");
                case "app-start": {
                    Intent i = c.getPackageManager().getLaunchIntentForPackage(a[1]);
                    if (i == null || i.getComponent() == null) throw new IllegalArgumentException("нет такого приложения");
                    return shell("am start -n " + quote(i.getComponent().flattenToString()));
                }
                case "app-stop": return shell("am force-stop " + quote(a[1]));
                case "app-kill": return shell("am kill " + quote(a[1]));
                case "app-disable": return shell("pm disable-user --user 0 " + quote(a[1]));
                case "app-enable": return shell("pm enable " + quote(a[1]));
                case "app-current": return shell("dumpsys activity activities | grep -m 2 -E 'ResumedActivity'");
                case "screen":
                    if ("status".equals(a[1])) return ((android.os.PowerManager) service(Context.POWER_SERVICE)).isInteractive() ? "on" : "off";
                    return shell("input keyevent " + ("on".equals(a[1]) ? "224" : "223"));
                case "key": return shell("input keyevent " + quote(a[1]));
                case "tap": return shell("input tap " + Integer.parseInt(a[1]) + " " + Integer.parseInt(a[2]));
                case "text": return shell("input text " + quote(join(a, 1).replace(" ", "%s")));
                case "brightness": return shell("settings put system screen_brightness " + Integer.parseInt(a[1]));
                case "bluetooth": return shell("svc bluetooth " + ("on".equals(a[1]) ? "enable" : "disable"));
                case "battery": {
                    Intent b = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                    return "percent " + b.getIntExtra("level", 0) * 100 / b.getIntExtra("scale", 100)
                            + "\nplugged " + b.getIntExtra("plugged", 0) + "\nstatus " + b.getIntExtra("status", 0)
                            + "\ntemperature " + b.getIntExtra("temperature", 0) / 10.0;
                }
                case "device": return Build.MANUFACTURER + " " + Build.MODEL + "\nAndroid " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")";
                case "volume": {
                    AudioManager am = (AudioManager) service(Context.AUDIO_SERVICE);
                    String[] names = {"call", "system", "ring", "music", "alarm", "notification"};
                    if (a.length > 2) {
                        int n = java.util.Arrays.asList(names).indexOf(a[1]);
                        if (n < 0) throw new IllegalArgumentException("поток: call system ring music alarm notification");
                        am.setStreamVolume(n, Integer.parseInt(a[2]), 0);
                    }
                    StringBuilder sb = new StringBuilder();
                    for (int n = 0; n < names.length; n++) sb.append(names[n]).append(' ').append(am.getStreamVolume(n)).append('/').append(am.getStreamMaxVolume(n)).append('\n');
                    return sb.toString();
                }
                case "torch": {
                    CameraManager cm = (CameraManager) service(Context.CAMERA_SERVICE);
                    for (String id : cm.getCameraIdList()) {
                        if (Boolean.TRUE.equals(cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE))) {
                            cm.setTorchMode(id, "on".equals(a[1]));
                            return "ok";
                        }
                    }
                    return "нет вспышки";
                }
                case "vibrate":
                    ((android.os.Vibrator) service(Context.VIBRATOR_SERVICE)).vibrate(a.length > 1 ? Long.parseLong(a[1]) : 500L);
                    return "ok";
                case "wifi": {
                    if (a.length > 1 && !"scan".equals(a[1])) return shell("svc wifi " + ("on".equals(a[1]) ? "enable" : "disable"));
                    android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                    if (a.length == 1) return String.valueOf(wm.getConnectionInfo());
                    wm.startScan();
                    StringBuilder sb = new StringBuilder();
                    for (android.net.wifi.ScanResult r : wm.getScanResults()) sb.append(r.level).append('\t').append(r.BSSID).append('\t').append(r.SSID).append('\n');
                    return sb.toString();
                }
                case "location": return location();
                case "sensors": {
                    StringBuilder sb = new StringBuilder();
                    for (android.hardware.Sensor s : ((android.hardware.SensorManager) service(Context.SENSOR_SERVICE)).getSensorList(android.hardware.Sensor.TYPE_ALL)) sb.append(s.getName()).append('\n');
                    return sb.toString();
                }
                case "sensor": return sensor(join(a, 1));
                case "ir": {
                    String[] p = a[2].split(",");
                    int[] pattern = new int[p.length];
                    for (int i = 0; i < p.length; i++) pattern[i] = Integer.parseInt(p[i].trim());
                    ((android.hardware.ConsumerIrManager) service(Context.CONSUMER_IR_SERVICE)).transmit(Integer.parseInt(a[1]), pattern);
                    return "ok";
                }
                case "toast": im.manus.universalhost.HostToast.show(c, join(a, 1), Toast.LENGTH_LONG); return "ok";
                case "notify": {
                    android.app.NotificationManager nm = (android.app.NotificationManager) service(Context.NOTIFICATION_SERVICE);
                    android.app.Notification.Builder b;
                    if (Build.VERSION.SDK_INT >= 26) {
                        nm.createNotificationChannel(new android.app.NotificationChannel("phone_api", "Команды Linux", android.app.NotificationManager.IMPORTANCE_DEFAULT));
                        b = new android.app.Notification.Builder(c, "phone_api");
                    } else {
                        b = new android.app.Notification.Builder(c);
                    }
                    nm.notify(8766, b.setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle(a[1]).setContentText(join(a, 2)).build());
                    return "ok";
                }
                case "notify-remove": ((android.app.NotificationManager) service(Context.NOTIFICATION_SERVICE)).cancel(8766); return "ok";
                case "tts": return speak(join(a, 1));
                case "clipboard-get": {
                    ClipData d = ((ClipboardManager) service(Context.CLIPBOARD_SERVICE)).getPrimaryClip();
                    return d == null || d.getItemCount() == 0 ? "пусто (Android 10+ отдаёт буфер только текущей клавиатуре)" : String.valueOf(d.getItemAt(0).coerceToText(c));
                }
                case "clipboard-set": ((ClipboardManager) service(Context.CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("phone", join(a, 1))); return "ok";
                case "open": open(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(a[1]))); return "ok";
                case "share": open(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, join(a, 1)), null)); return "ok";
                case "download": {
                    android.net.Uri u = android.net.Uri.parse(a[1]);
                    String name = u.getLastPathSegment() == null ? "download" : u.getLastPathSegment();
                    ((android.app.DownloadManager) service(Context.DOWNLOAD_SERVICE)).enqueue(new android.app.DownloadManager.Request(u)
                            .setDestinationInExternalPublicDir(android.os.Environment.DIRECTORY_DOWNLOADS, name));
                    return "Download/" + name;
                }
                case "contacts": return query(android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                        new String[]{"display_name", "data1"}, "display_name", 5000);
                case "sms-list": return query(android.net.Uri.parse("content://sms"), new String[]{"date", "type", "address", "body"},
                        "date DESC", a.length > 1 ? Integer.parseInt(a[1]) : 20);
                case "call-log": return query(android.provider.CallLog.Calls.CONTENT_URI, new String[]{"date", "type", "number", "duration"},
                        "date DESC", a.length > 1 ? Integer.parseInt(a[1]) : 20);
                case "sms-send": {
                    android.telephony.SmsManager sm = android.telephony.SmsManager.getDefault();
                    sm.sendMultipartTextMessage(a[1], null, sm.divideMessage(join(a, 2)), null, null);
                    return "отправлено в очередь";
                }
                case "call": return shell("am start -a android.intent.action.CALL -d " + quote("tel:" + android.net.Uri.encode(a[1])));
                case "cameras": {
                    CameraManager cm = (CameraManager) service(Context.CAMERA_SERVICE);
                    StringBuilder sb = new StringBuilder();
                    for (String id : cm.getCameraIdList()) sb.append(id).append(' ').append(Integer.valueOf(0).equals(cm.getCameraCharacteristics(id)
                            .get(CameraCharacteristics.LENS_FACING)) ? "front" : "back").append('\n');
                    return sb.toString();
                }
                case "photo": return photo(a.length > 1 ? a[1] : "0");
                case "mic-start": return micStart();
                case "mic-stop": return micStop();
                case "stt": return recognize(a.length > 1 ? a[1] : "ru-RU");
                case "wallpaper": {
                    java.io.FileInputStream in = new java.io.FileInputStream(a[1]);
                    try { android.app.WallpaperManager.getInstance(c).setStream(in); } finally { in.close(); }
                    return "ok";
                }
                case "scan": android.media.MediaScannerConnection.scanFile(c, new String[]{a[1]}, null, null); return "ok";
                case "perms": return grantAll();
                case "storage-get": {
                    String target = a[1];
                    return copy(c.getContentResolver().openInputStream(android.net.Uri.parse(pick(false))), new java.io.FileOutputStream(target), target);
                }
                case "saf-dir": return pick(true);
                case "saf-dirs": {
                    StringBuilder sb = new StringBuilder();
                    for (android.content.UriPermission p : c.getContentResolver().getPersistedUriPermissions()) sb.append(p.getUri()).append('\n');
                    return sb.toString();
                }
                case "saf-ls": return list(android.net.Uri.parse(a[1]));
                case "saf-read": return copy(c.getContentResolver().openInputStream(document(a[1])), new java.io.FileOutputStream(a[2]), a[2]);
                case "saf-write": return copy(new java.io.FileInputStream(a[2]), c.getContentResolver().openOutputStream(document(a[1]), "wt"), a[1]);
                case "saf-create": return create(a[1], "application/octet-stream", join(a, 2));
                case "saf-mkdir": return create(a[1], android.provider.DocumentsContract.Document.MIME_TYPE_DIR, join(a, 2));
                case "saf-rm": return android.provider.DocumentsContract.deleteDocument(c.getContentResolver(), document(a[1])) ? "ok" : "не удалено";
                default: throw new IllegalArgumentException("нет такой команды, см. help");
            }
        }

        /** Только из фонового потока: выдаёт всё, что можно выдать от имени оболочки. */
        String grantAll() {
            if (!ShizukuBridge.hasPermission()) return "Shizuku не запущен или нет разрешения";
            String pkg = c.getPackageName();
            StringBuilder failed = new StringBuilder();
            for (String p : PERMS) {
                if (ShizukuBridge.exec("pm grant " + pkg + " android.permission." + p).getCode() != 0) failed.append(' ').append(p);
            }
            for (String op : new String[]{"MANAGE_EXTERNAL_STORAGE", "SYSTEM_ALERT_WINDOW", "WRITE_SETTINGS", "GET_USAGE_STATS"}) {
                if (ShizukuBridge.exec("appops set " + pkg + " " + op + " allow").getCode() != 0) failed.append(' ').append(op);
            }
            return failed.length() == 0 ? "все разрешения выданы" : "не выданы (нет в этой версии Android или в APK):" + failed;
        }

        private String location() throws Exception {
            final android.location.LocationManager lm = (android.location.LocationManager) service(Context.LOCATION_SERVICE);
            final android.location.Location[] got = new android.location.Location[1];
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            android.location.LocationListener listener = new android.location.LocationListener() {
                @Override public void onLocationChanged(android.location.Location l) { got[0] = l; latch.countDown(); }
                @Override public void onStatusChanged(String p, int s, android.os.Bundle b) { }
                @Override public void onProviderEnabled(String p) { }
                @Override public void onProviderDisabled(String p) { }
            };
            List<String> providers = lm.getProviders(true);
            for (String p : providers) lm.requestLocationUpdates(p, 0, 0, listener, Looper.getMainLooper());
            try {
                latch.await(20, java.util.concurrent.TimeUnit.SECONDS);
            } finally {
                lm.removeUpdates(listener);
            }
            android.location.Location l = got[0];
            for (String p : providers) if (l == null) l = lm.getLastKnownLocation(p);
            if (l == null) return "местоположение не получено";
            return "latitude " + l.getLatitude() + "\nlongitude " + l.getLongitude() + "\naccuracy " + l.getAccuracy()
                    + "\nage_s " + (System.currentTimeMillis() - l.getTime()) / 1000;
        }

        private String sensor(String name) throws Exception {
            android.hardware.SensorManager sm = (android.hardware.SensorManager) service(Context.SENSOR_SERVICE);
            for (android.hardware.Sensor s : sm.getSensorList(android.hardware.Sensor.TYPE_ALL)) {
                if (!s.getName().toLowerCase().contains(name.toLowerCase())) continue;
                final float[][] got = new float[1][];
                final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
                android.hardware.SensorEventListener l = new android.hardware.SensorEventListener() {
                    @Override public void onSensorChanged(android.hardware.SensorEvent e) { got[0] = e.values.clone(); latch.countDown(); }
                    @Override public void onAccuracyChanged(android.hardware.Sensor x, int y) { }
                };
                sm.registerListener(l, s, android.hardware.SensorManager.SENSOR_DELAY_NORMAL, new Handler(Looper.getMainLooper()));
                try {
                    latch.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } finally {
                    sm.unregisterListener(l);
                }
                return s.getName() + " " + java.util.Arrays.toString(got[0]);
            }
            return "нет такого датчика, см. sensors";
        }

        private String speak(String text) throws Exception {
            if (tts == null) {
                final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
                tts = new android.speech.tts.TextToSpeech(c, new android.speech.tts.TextToSpeech.OnInitListener() {
                    @Override public void onInit(int status) { latch.countDown(); }
                });
                latch.await(10, java.util.concurrent.TimeUnit.SECONDS);
            }
            return tts.speak(text, android.speech.tts.TextToSpeech.QUEUE_ADD, null, "phone") == 0 ? "ok" : "синтезатор не готов";
        }

        private synchronized String micStart() throws Exception {
            if (recorder != null) return "запись уже идёт: " + recording;
            android.media.MediaRecorder r = new android.media.MediaRecorder();
            String file = outFile(".m4a").getPath();
            try {
                r.setAudioSource(android.media.MediaRecorder.AudioSource.MIC);
                r.setOutputFormat(android.media.MediaRecorder.OutputFormat.MPEG_4);
                r.setAudioEncoder(android.media.MediaRecorder.AudioEncoder.AAC);
                r.setOutputFile(file);
                r.prepare();
                r.start();
            } catch (Exception e) {
                r.release();
                throw e;
            }
            recorder = r;
            recording = file;
            return file;
        }

        private synchronized String micStop() {
            if (recorder == null) return "запись не идёт";
            try { recorder.stop(); } finally { recorder.release(); recorder = null; }
            return recording;
        }

        /** Открывает системное окно выбора и ждёт ответа. */
        private synchronized String pick(boolean tree) throws Exception {
            final String[] got = new String[1];
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            android.os.ResultReceiver reply = new android.os.ResultReceiver(new Handler(Looper.getMainLooper())) {
                @Override protected void onReceiveResult(int code, android.os.Bundle b) {
                    got[0] = b.getString("uri");
                    latch.countDown();
                }
            };
            try {
                open(new Intent().setClassName(c.getPackageName(), "im.manus.universalhost.SafPickActivity")
                        .putExtra("tree", tree).putExtra("reply", reply));
            } catch (android.content.ActivityNotFoundException e) {
                throw new IllegalStateException("обновите APK приложения");
            }
            latch.await(110, java.util.concurrent.TimeUnit.SECONDS);
            if (got[0] == null) throw new IllegalStateException("ничего не выбрано");
            return got[0];
        }

        /** Папка из saf-dir — это «дерево»; для работы с ней нужен адрес документа внутри него. */
        private android.net.Uri document(String text) {
            android.net.Uri u = android.net.Uri.parse(text);
            if (android.provider.DocumentsContract.isDocumentUri(c, u)) return u;
            return android.provider.DocumentsContract.buildDocumentUriUsingTree(u, android.provider.DocumentsContract.getTreeDocumentId(u));
        }

        private String list(android.net.Uri u) {
            android.net.Uri dir = document(u.toString());
            android.database.Cursor cur = c.getContentResolver().query(
                    android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(dir, android.provider.DocumentsContract.getDocumentId(dir)),
                    new String[]{"document_id", "mime_type", "_size", "_display_name"}, null, null, null);
            if (cur == null) return "пусто";
            StringBuilder sb = new StringBuilder();
            try {
                while (cur.moveToNext()) {
                    sb.append(android.provider.DocumentsContract.buildDocumentUriUsingTree(dir, cur.getString(0)))
                            .append('\t').append(cur.getString(1)).append('\t').append(cur.getLong(2)).append('\t').append(cur.getString(3)).append('\n');
                }
            } finally {
                cur.close();
            }
            return sb.toString();
        }

        private String create(String parent, String mime, String name) throws Exception {
            android.net.Uri made = android.provider.DocumentsContract.createDocument(c.getContentResolver(), document(parent), mime, name);
            if (made == null) throw new IllegalStateException("не создано");
            return made.toString();
        }

        private static String copy(java.io.InputStream in, OutputStream out, String result) throws IOException {
            try {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            } finally {
                in.close();
                out.close();
            }
            return result;
        }

        /** Одна фраза: распознаватели телефона по очереди (офлайн Android, службы Google, остальные, системный). */
        private synchronized String recognize(String lang) throws Exception {
            List<String> engines = new ArrayList<String>();
            if (Build.VERSION.SDK_INT >= 31 && android.speech.SpeechRecognizer.isOnDeviceRecognitionAvailable(c)) engines.add("device");
            int google = engines.size();
            for (ResolveInfo ri : c.getPackageManager().queryIntentServices(new Intent("android.speech.RecognitionService"), 0)) {
                String name = ri.serviceInfo.packageName + "/" + ri.serviceInfo.name;
                if (name.startsWith("com.google.")) engines.add(google++, name); else engines.add(name);
            }
            engines.add("");
            StringBuilder errors = new StringBuilder();
            for (String engine : engines) {
                String[] r = listenOnce(engine, lang);
                if (r[0] != null) return r[0];
                errors.append('\n').append(engine.length() == 0 ? "системный" : engine.split("/")[0]).append(": ").append(r[1]);
                if (r[1].startsWith("ничего")) break;     // распознаватель работает, просто тишина
            }
            throw new IllegalStateException("распознавание не удалось" + errors);
        }

        /** {текст, null} или {null, ошибка}. SpeechRecognizer работает только из главного потока. */
        private String[] listenOnce(final String engine, final String lang) throws Exception {
            final String[] result = {null, "нет ответа"};
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            final android.speech.SpeechRecognizer[] rec = new android.speech.SpeechRecognizer[1];
            Handler h = new Handler(Looper.getMainLooper());
            h.post(new Runnable() {
                @Override public void run() {
                    try {
                        if (engine.equals("device")) rec[0] = android.speech.SpeechRecognizer.createOnDeviceSpeechRecognizer(c);
                        else if (engine.length() == 0) rec[0] = android.speech.SpeechRecognizer.createSpeechRecognizer(c);
                        else rec[0] = android.speech.SpeechRecognizer.createSpeechRecognizer(c, ComponentName.unflattenFromString(engine));
                        rec[0].setRecognitionListener(new android.speech.RecognitionListener() {
                            @Override public void onResults(android.os.Bundle b) {
                                ArrayList<String> l = b == null ? null : b.getStringArrayList(android.speech.SpeechRecognizer.RESULTS_RECOGNITION);
                                if (l != null && !l.isEmpty()) result[0] = l.get(0); else result[1] = "ничего не расслышал";
                                latch.countDown();
                            }
                            @Override public void onError(int error) {
                                result[1] = error == android.speech.SpeechRecognizer.ERROR_NO_MATCH
                                        || error == android.speech.SpeechRecognizer.ERROR_SPEECH_TIMEOUT ? "ничего не расслышал" : "код " + error;
                                latch.countDown();
                            }
                            @Override public void onReadyForSpeech(android.os.Bundle b) {
                                new ToneGenerator(AudioManager.STREAM_MUSIC, 80).startTone(ToneGenerator.TONE_PROP_BEEP, 150);
                            }
                            @Override public void onBeginningOfSpeech() { }
                            @Override public void onRmsChanged(float v) { }
                            @Override public void onBufferReceived(byte[] b) { }
                            @Override public void onEndOfSpeech() { }
                            @Override public void onPartialResults(android.os.Bundle b) { }
                            @Override public void onEvent(int t, android.os.Bundle b) { }
                        });
                        rec[0].startListening(new Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                                .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                                .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, lang)
                                .putExtra(android.speech.RecognizerIntent.EXTRA_CALLING_PACKAGE, c.getPackageName()));
                    } catch (Throwable t) {
                        result[1] = String.valueOf(t);
                        latch.countDown();
                    }
                }
            });
            try {
                latch.await(30, java.util.concurrent.TimeUnit.SECONDS);
            } finally {
                h.post(new Runnable() { @Override public void run() { if (rec[0] != null) rec[0].destroy(); } });
            }
            return result;
        }

        /** Снимок без предпросмотра. Android может не дать камеру приложению в фоне: тогда вернётся ошибка. */
        private synchronized String photo(String id) throws Exception {
            CameraManager cm = (CameraManager) service(Context.CAMERA_SERVICE);
            android.util.Size best = null;
            for (android.util.Size s : cm.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    .getOutputSizes(android.graphics.ImageFormat.JPEG)) {
                if (best == null || (long) s.getWidth() * s.getHeight() > (long) best.getWidth() * best.getHeight()) best = s;
            }
            android.os.HandlerThread ht = new android.os.HandlerThread("Joysticks-photo");
            ht.start();
            final Handler h = new Handler(ht.getLooper());
            final android.media.ImageReader reader = android.media.ImageReader.newInstance(best.getWidth(), best.getHeight(), android.graphics.ImageFormat.JPEG, 2);
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            final String[] result = {"камера не ответила"};
            final android.hardware.camera2.CameraDevice[] dev = new android.hardware.camera2.CameraDevice[1];
            final File file = outFile(".jpg");
            reader.setOnImageAvailableListener(new android.media.ImageReader.OnImageAvailableListener() {
                @Override public void onImageAvailable(android.media.ImageReader r) {
                    try {
                        android.media.Image img = r.acquireNextImage();
                        java.nio.ByteBuffer b = img.getPlanes()[0].getBuffer();
                        byte[] data = new byte[b.remaining()];
                        b.get(data);
                        img.close();
                        java.io.FileOutputStream o = new java.io.FileOutputStream(file);
                        try { o.write(data); } finally { o.close(); }
                        result[0] = file.getPath();
                    } catch (Exception e) {
                        result[0] = "ошибка: " + e;
                    }
                    latch.countDown();
                }
            }, h);
            try {
                cm.openCamera(id, new android.hardware.camera2.CameraDevice.StateCallback() {
                    @Override public void onOpened(final android.hardware.camera2.CameraDevice d) {
                        dev[0] = d;
                        try {
                            d.createCaptureSession(java.util.Collections.singletonList(reader.getSurface()),
                                    new android.hardware.camera2.CameraCaptureSession.StateCallback() {
                                        @Override public void onConfigured(android.hardware.camera2.CameraCaptureSession s) {
                                            try {
                                                android.hardware.camera2.CaptureRequest.Builder q = d.createCaptureRequest(android.hardware.camera2.CameraDevice.TEMPLATE_STILL_CAPTURE);
                                                q.addTarget(reader.getSurface());
                                                s.capture(q.build(), null, h);
                                            } catch (Exception e) {
                                                result[0] = "ошибка: " + e;
                                                latch.countDown();
                                            }
                                        }
                                        @Override public void onConfigureFailed(android.hardware.camera2.CameraCaptureSession s) { latch.countDown(); }
                                    }, h);
                        } catch (Exception e) {
                            result[0] = "ошибка: " + e;
                            latch.countDown();
                        }
                    }
                    @Override public void onDisconnected(android.hardware.camera2.CameraDevice d) { d.close(); latch.countDown(); }
                    @Override public void onError(android.hardware.camera2.CameraDevice d, int error) { result[0] = "ошибка камеры " + error; d.close(); latch.countDown(); }
                }, h);
                latch.await(10, java.util.concurrent.TimeUnit.SECONDS);
            } finally {
                if (dev[0] != null) dev[0].close();
                reader.close();
                ht.quitSafely();
            }
            return result[0];
        }
    }

    // ---- перенос настроек из прежних модулей «BtRemote» и «Gamepad» (один раз; сами они не меняются)

    private static void copyPref(SharedPreferences.Editor ed, String k, Object v) {
        if (v instanceof String) ed.putString(k, (String) v);
        else if (v instanceof Boolean) ed.putBoolean(k, ((Boolean) v).booleanValue());
        else if (v instanceof Integer) ed.putInt(k, ((Integer) v).intValue());
        else if (v instanceof Long) ed.putLong(k, ((Long) v).longValue());
        else if (v instanceof Float) ed.putFloat(k, ((Float) v).floatValue());
    }

    private static String oldPadName(int code) {
        switch (code) {
            case 1001: return "LS_UP";
            case 1002: return "LS_DOWN";
            case 1003: return "LS_LEFT";
            case 1004: return "LS_RIGHT";
            case 1005: return "RS_UP";
            case 1006: return "RS_DOWN";
            case 1007: return "RS_LEFT";
            case 1008: return "RS_RIGHT";
            default: break;
        }
        if (code >= 2000) return codeName(KEY_NAMES, code - 2000).replaceAll("[^A-Za-z0-9_]", "_");
        return bridgeName(code);
    }

    private static boolean inPadSlots(String name) {
        for (Object[] s : PAD_SLOTS) if (name.equals(s[0])) return true;
        return false;
    }

    private void importOld(Context c) {
        if (prefs.getBoolean("imported_v1", false)) return;
        SharedPreferences.Editor ed = prefs.edit();
        try {
            SharedPreferences br = c.getSharedPreferences("module_Bt" + "Remote", Context.MODE_PRIVATE);
            for (Map.Entry<String, ?> e : br.getAll().entrySet()) copyPref(ed, e.getKey(), e.getValue());
            SharedPreferences gp = c.getSharedPreferences("module_Gamepad", Context.MODE_PRIVATE);
            Pattern pt = Pattern.compile("m(\\d)_(\\d+)_([tdl])");
            StringBuilder extras = new StringBuilder();
            for (Map.Entry<String, ?> e : gp.getAll().entrySet()) {
                String k = e.getKey();
                Object v = e.getValue();
                Matcher m = pt.matcher(k);
                if (m.matches() && v instanceof String) {
                    String name = oldPadName(Integer.parseInt(m.group(2)));
                    String t = m.group(3);
                    String gk = "t".equals(t) ? "S" : "d".equals(t) ? "D" : "L";
                    int pr = Integer.parseInt(m.group(1));
                    String fn = ((String) v).length() == 0 ? "none" : (String) v;
                    ed.putString("act#G|" + name + "#" + gk + (pr > 0 ? "@" + pr : ""), fn);
                    if (!inPadSlots(name) && extras.indexOf("," + name + ",") < 0) extras.append(',').append(name).append(',');
                } else if (k.startsWith("profile_apps") || k.startsWith("intercept_") || "seek_s".equals(k)
                        || "direct_control".equals(k) || "axes_service".equals(k)) {
                    copyPref(ed, k, v);
                } else if ("dial".equals(k) && v instanceof Boolean) {
                    ed.putBoolean("pad_dial", ((Boolean) v).booleanValue());
                } else if ("dial_left".equals(k) && v instanceof Boolean) {
                    ed.putBoolean("pad_dial_left", ((Boolean) v).booleanValue());
                } else if ("extra_codes".equals(k) && v instanceof String) {
                    for (String s : ((String) v).split(",")) {
                        if (s.length() == 0) continue;
                        try {
                            String name = oldPadName(Integer.parseInt(s));
                            if (!inPadSlots(name) && extras.indexOf("," + name + ",") < 0) extras.append(',').append(name).append(',');
                        } catch (NumberFormatException ignored) { }
                    }
                }
            }
            if (extras.length() > 0) ed.putString("extra_sigs", extras.toString().replace(",,", ","));
        } catch (Throwable t) { }
        ed.putBoolean("imported_v1", true);
        ed.apply();
    }

    // ------------------------------------------------------------------ одно, двойное, долгое нажатие

    private long longMs() { return prefs != null ? prefs.getInt("long_ms", 600) : 600; }
    private long doubleMs() { return prefs != null ? prefs.getInt("double_ms", 350) : 350; }
    /** Назначено ли действие на этот тип нажатия: в режиме активной программы — по её таблице (действие по умолчанию не считается). */
    private boolean has(String sig, String g) {
        Ctx cx = activeCtx();
        return cx != null ? ctxBound.containsKey(cx.id + "#" + sig + "#" + g) : resolve(sig, g, curProfile()) != null;
    }

    private void fire(String sig, String g) {
        if (uiOpen > 0) return;                       // экран настроек открыт: нажатия только выбирают кнопку
        String fn = fnFor(sig, g);
        if (fn != null) {
            synchronized (lock) {
                evlog.addFirst("   ⚡ " + g + " → " + fn);
                while (evlog.size() > 12) evlog.removeLast();
                if (capLabel != null) capBuf.append("  FIRE ").append(g).append(' ').append(fn).append('\n');
            }
            Runnable cb = pressCb; if (cb != null) cb.run();
            if ("linux".equals(fn)) sendLinux(sig, g);
            else run(fn);
        }
    }

    private KeyState stateOf(String sig) {
        KeyState st = keyStates.get(sig);
        if (st == null) { st = new KeyState(); keyStates.put(sig, st); }
        return st;
    }

    /** Любая нажатая кнопка: в журнал и на открытый экран настроек (главный поток). */
    private void note(String sig) {
        synchronized (lock) {
            evlog.addFirst(describe(sig));
            while (evlog.size() > 12) evlog.removeLast();
            if (capLabel != null && capBuf.length() < 60000) capBuf.append("  -> ").append(sig).append('\n');
        }
        lastSig = sig;
        lastSigAt = SystemClock.uptimeMillis();
        Runnable cb = pressCb;
        if (cb != null) cb.run();
    }

    private void keyDown(final String sig) {
        final KeyState st = stateOf(sig);
        if (st.longTimer != null) { main.removeCallbacks(st.longTimer); st.longTimer = null; }
        if (st.repeatT != null) { main.removeCallbacks(st.repeatT); st.repeatT = null; }
        st.down = true; st.longFired = false; st.suppress = false;
        note(sig);
        Pre kp = pre;
        if (kp != null && sig.startsWith("K|") && SystemClock.uptimeMillis() - kp.at < 10000) {
            if (kp.fired && sig.equals(preMap.get(kp.key))) {   // долгое нажатие уже выполнено по таймеру: клавиша пришла при отпускании
                pre = null;
                st.suppress = true;
                return;
            }
            learnPreKey(kp, sig);
        }
        if (uiOpen > 0) { st.suppress = true; return; }
        if (dialIntercept(sig)) { st.suppress = true; return; }   // циферблат: стрелка = переход по треку
        boolean hasL = has(sig, "L"), hasD = has(sig, "D");
        if (!hasL && !hasD) { fire(sig, "S"); startRepeat(sig, st); return; }
        if (hasL) {
            st.longTimer = new Runnable() {
                @Override public void run() {
                    st.longTimer = null;
                    if (st.down) { st.longFired = true; fire(sig, "L"); }
                }
            };
            main.postDelayed(st.longTimer, longMs());
        }
    }

    private void keyUp(final String sig) {
        final KeyState st = stateOf(sig);
        if (!st.down) return;
        st.down = false;
        if (st.repeatT != null) { main.removeCallbacks(st.repeatT); st.repeatT = null; }
        if (st.longTimer != null) { main.removeCallbacks(st.longTimer); st.longTimer = null; }
        if (st.suppress) { st.suppress = false; return; }
        if (st.longFired) { st.longFired = false; return; }
        shortPress(sig, st, true);
    }

    /** Короткое нажатие: одно или двойное. [afterRelease] — одиночное без двойного и долгого уже сработало при нажатии. */
    private void shortPress(final String sig, final KeyState st, boolean afterRelease) {
        boolean hasL = has(sig, "L"), hasD = has(sig, "D");
        if (afterRelease && !hasL && !hasD) return;
        if (hasD) {
            if (st.tapTimer != null) {
                main.removeCallbacks(st.tapTimer); st.tapTimer = null;
                fire(sig, "D");
            } else {
                st.tapTimer = new Runnable() {
                    @Override public void run() { st.tapTimer = null; fire(sig, "S"); }
                };
                main.postDelayed(st.tapTimer, doubleMs());
            }
        } else {
            fire(sig, "S");
        }
    }

    /** Удержание кнопки геймпада повторяет громкость, перемотку и прокрутку (если на кнопку нет двойного и долгого). */
    private void startRepeat(final String sig, final KeyState st) {
        if (!sig.startsWith("G|") || uiOpen > 0) return;
        final String fn = fnFor(sig, "S");
        if (!isRepeatable(fn)) return;
        final long t0 = SystemClock.uptimeMillis();
        st.repeatT = new Runnable() {
            @Override public void run() {
                if (!st.down || SystemClock.uptimeMillis() - t0 > 30000 || uiOpen > 0) { st.repeatT = null; return; }
                JoysticksModule.this.run(fn);
                main.postDelayed(this, fn.startsWith("br:") ? 60 : 140);
            }
        };
        main.postDelayed(st.repeatT, 450);
    }

    private void keyRepeat(String sig) {
        if (uiOpen > 0 || has(sig, "L") || has(sig, "D")) return;
        if (dialMode && dialIndex(sig) >= 0) return;
        String fn = fnFor(sig, "S");
        if ("vol_up".equals(fn) || "vol_down".equals(fn)) run(fn);
    }

    /** Завершённое нажатие указки или колеса: длительность известна только в конце, поэтому долгое срабатывает при отпускании. */
    private void pressDone(String sig, long dur) {
        note(sig);
        if (dur > 0) synchronized (lock) { if (!evlog.isEmpty()) evlog.set(0, evlog.getFirst() + " · " + dur + " мс"); }
        if (uiOpen > 0) return;
        if (dialIntercept(sig)) return;               // циферблат: стрелка = переход по треку
        if (dur >= longMs() && has(sig, "L")) { fire(sig, "L"); return; }
        shortPress(sig, stateOf(sig), false);
    }

    // ------------------------------------------------------------------ контексты: активная программа -> свои назначения

    /** Активная сейчас программа из CTXS (её метка есть в System properties); null — обычный режим. */
    private static Ctx activeCtx() {
        for (Ctx c : CTXS) {
            try { if (System.getProperties().get(c.liveKey) != null) return c; } catch (Throwable ignored) { }
        }
        return null;
    }

    /**
     * Функция для нажатия. В обычном режиме — назначение кнопки. Пока активна программа из CTXS — только её назначения
     * («при звонке»), а одиночное нажатие без назначения выполняет действие по умолчанию (у будильника «отложить»);
     * обычные функции кнопок в это время не выполняются.
     */
    /** Функция для показа на схеме: у профиля «Будильник» — его таблица, у остальных обычное разрешение. */
    private String shownFn(String sig, String g, int pf) {
        if (pf != PROF_ALARM) return resolve(sig, g, pf);
        if (CTXS.length == 0) return null;
        Ctx cx = CTXS[0];
        String f = ctxBound.get(cx.id + "#" + sig + "#" + g);
        return f == null && "S".equals(g) ? cx.fallback : f;
    }

    private String fnFor(String sig, String g) {
        Ctx cx = activeCtx();
        if (cx == null) return resolve(sig, g, curProfile());
        String f = ctxBound.get(cx.id + "#" + sig + "#" + g);
        return f == null && "S".equals(g) ? cx.fallback : f;
    }

    // ------------------------------------------------------------------ циферблат: стрелки пульта -> место в треке

    /** Номер стрелки циферблата (0 вверх, 1 вправо, 2 вниз, 3 влево) для кнопки; -1, если это не стрелка. */
    private int dialIndex(String sig) {
        if (sig == null || prefs == null) return -1;
        for (int i = 0; i < DIAL_SLOTS.length; i++) {
            if (sig.equals(slotSig(DIAL_SLOTS[i]))) return i;
        }
        return -1;
    }

    /** Режим «Циферблат» включён и нажата стрелка: переход по треку вместо её обычного действия (главный поток). */
    private boolean dialIntercept(String sig) {
        if (!dialMode || uiOpen > 0 || activeCtx() != null || linuxMode()) return false;
        int i = dialIndex(sig);
        if (i < 0) return false;
        dialJump(DIAL_PCT[i]);
        return true;
    }

    /** Действие «Циферблат»: включает режим стрелок (голос: «Циферблат») или выключает его. */
    private void toggleDial() {
        if (dialMode) { dialStop(true); return; }
        if (playerObj() == null) { toast("Аудиоплеер не запущен"); return; }
        dialMode = true;
        armDialTimer();
        sayPlayerPercent();
    }

    /** При включении режима голос называет только текущий процент трека (его собственный sayPercent у плеера). */
    private void sayPlayerPercent() {
        try {
            Object ap = playerObj();
            if (ap == null) { toast("Аудиоплеер не запущен"); return; }
            Method m = ap.getClass().getDeclaredMethod("sayPercent");
            m.setAccessible(true);
            m.invoke(ap);
        } catch (Throwable t) { }
    }

    private void dialStop(boolean say) {
        dialMode = false;
        Handler h = main;
        if (h != null && dialTimer != null) h.removeCallbacks(dialTimer);
        dialTimer = null;
        if (say) sayPlayer("Циферблат выключен");
    }

    /** Режим сам выключается через «dial_sec» секунд без нажатий стрелок; каждый переход отсчёт начинает заново. */
    private void armDialTimer() {
        final Handler h = main;
        if (h == null) return;
        if (dialTimer != null) h.removeCallbacks(dialTimer);
        dialTimer = new Runnable() {
            @Override public void run() {
                dialTimer = null;
                if (dialMode) dialStop(false);   // автовыключение молча
            }
        };
        h.postDelayed(dialTimer, (prefs != null ? prefs.getInt("dial_sec", 10) : 10) * 1000L);
    }

    /** Переход на долю трека: тот же закрытый seekFractionAny плеера, что у стика-циферблата геймпада; голосом называется процент. */
    private void dialJump(int pct) {
        armDialTimer();
        try {
            Object ap = playerObj();
            if (ap == null) { toast("Аудиоплеер не запущен"); return; }
            Method m = ap.getClass().getDeclaredMethod("seekFractionAny", float.class);
            m.setAccessible(true);
            m.invoke(ap, Float.valueOf(pct / 100f));
            synchronized (lock) {
                evlog.addFirst("   🕒 переход на " + pct + "%");
                while (evlog.size() > 12) evlog.removeLast();
            }
            sayPlayer(pct + " процентов");
        } catch (Throwable t) { t.printStackTrace(); toast("Не удалось перемотать трек"); }
    }

    private Object playerObj() {
        try { return System.getProperties().get(PLAYER_LIVE_KEY); } catch (Throwable t) { return null; }
    }

    /** Озвучка голосом плеера (его закрытый speak); если плеера нет, текст показывается на экране. */
    private void sayPlayer(String text) {
        try {
            Object ap = playerObj();
            if (ap == null) { toast(text); return; }
            Method m = ap.getClass().getDeclaredMethod("speak", String.class);
            m.setAccessible(true);
            m.invoke(ap, text);
        } catch (Throwable t) { toast(text); }
    }

    // ------------------------------------------------------------------ назначения

    private static String oldKey(String fn, String g) { return ("S".equals(g) ? "bind_" : "bind" + g + "_") + fn; }

    /** Назначения прежних версий (по функциям) переносятся в «кнопка#тип -> функция». */
    private void migrate() {
        migrateOld();
        moveAlarmToCtx();
        mergeVolKeys();
    }

    /** Камера пульта шлёт то VOLUMEUP, то VOLUMEDOWN: это одна кнопка (VOLUMEDOWN), прежние назначения на VOLUMEUP переносятся, если место свободно. */
    private void mergeVolKeys() {
        if (prefs.getBoolean("mig15", false)) return;
        final String up = "K|KEY_VOLUMEUP|BLE-M3", down = "K|KEY_VOLUMEDOWN|BLE-M3";
        Map<String, Object> all = new HashMap<String, Object>(prefs.getAll());
        SharedPreferences.Editor ed = prefs.edit();
        for (Map.Entry<String, Object> e : all.entrySet()) {
            String k = e.getKey();
            Object v = e.getValue();
            if ((k.startsWith("act#") || k.startsWith("cx#")) && k.contains(up)) {
                String nk = k.replace(up, down);
                ed.remove(k);
                if (!all.containsKey(nk) && v instanceof String) ed.putString(nk, (String) v);
            } else if ((k.startsWith("slot_") || k.startsWith("pre#")) && v instanceof String && ((String) v).startsWith(up)) {
                ed.putString(k, down + ((String) v).substring(up.length()));
            }
        }
        ed.putBoolean("mig15", true);
        ed.apply();
    }

    /** Действия будильника переехали из общего списка в контекст «будильник звонит»: прежние назначения переносятся туда, кнопки освобождаются. */
    private void moveAlarmToCtx() {
        if (prefs.getBoolean("mig14", false)) return;
        SharedPreferences.Editor ed = prefs.edit();
        for (Map.Entry<String, ?> e : prefs.getAll().entrySet()) {
            String k = e.getKey();
            String v = e.getValue() instanceof String ? (String) e.getValue() : null;
            if (!k.startsWith("act#") || v == null || !v.startsWith("alarm_")) continue;
            ed.remove(k);
            ed.putString("cx#alarm#" + k.substring(4), v);
        }
        ed.putBoolean("mig14", true);
        ed.apply();
    }

    /** Убранные из списка действия (стоп, без звука): прежние назначения на них сбрасываются. */
    private void cleanRemoved() {
        if (prefs.getBoolean("mig6", false)) return;
        SharedPreferences.Editor ed = prefs.edit();
        for (Map.Entry<String, ?> e : prefs.getAll().entrySet()) {
            if (e.getKey().startsWith("act#") && ("stop".equals(e.getValue()) || "mute".equals(e.getValue()))) ed.remove(e.getKey());
        }
        ed.putBoolean("mig6", true);
        ed.apply();
    }

    private void migrateOld() {
        if (prefs.getBoolean("mig5", false)) return;
        SharedPreferences.Editor ed = prefs.edit();
        for (String[] f : FNS) {
            for (String g : G) {
                String sig = prefs.getString(oldKey(f[0], g), null);
                if (sig == null) continue;
                ed.putString("act#" + sig + "#" + g, f[0]);
                ed.remove(oldKey(f[0], g));
            }
        }
        ed.putBoolean("mig5", true);
        ed.apply();
    }

    private void loadBindings() {
        loadFolders();
        Map<String, String> m = new HashMap<String, String>();
        for (Map.Entry<String, ?> e : prefs.getAll().entrySet()) {
            String k = e.getKey();
            if (!k.startsWith("act#") || !(e.getValue() instanceof String)) continue;
            int i = k.lastIndexOf('#');
            if (i <= 4) continue;
            m.put(k.substring(4, i) + "#" + k.substring(i + 1), (String) e.getValue());
        }
        bound.clear();
        bound.putAll(m);
        Map<String, String> cm = new HashMap<String, String>();
        for (Map.Entry<String, ?> e : prefs.getAll().entrySet()) {
            String k = e.getKey();
            if (k.startsWith("cx#") && e.getValue() instanceof String) cm.put(k.substring(3), (String) e.getValue());
        }
        ctxBound.clear();
        ctxBound.putAll(cm);
        loadPre();
    }

    private void setAct(String sig, String g, String fn) {
        String k = "act#" + sig + "#" + g;
        SharedPreferences.Editor ed = prefs.edit();
        if (fn == null) ed.remove(k); else ed.putString(k, fn);
        ed.apply();
        loadBindings();
    }

    private void setCtxAct(Ctx cx, String sig, String g, String fn) {
        String k = "cx#" + cx.id + "#" + sig + "#" + g;
        SharedPreferences.Editor ed = prefs.edit();
        if (fn == null) ed.remove(k); else ed.putString(k, fn);
        ed.apply();
        loadBindings();
    }

    private String slotSig(String id) { return prefs.getString("slot_" + id, null); }

    private String slotOf(String sig) {
        for (Object[] s : SLOTS) if (sig.equals(slotSig((String) s[0]))) return (String) s[0];
        return null;
    }

    // ------------------------------------------------------------------ функции

    private void run(String fn) {
        Context c = ctx;
        if (c == null || fn == null) return;
        if (fn.startsWith("ap:")) {
            String id = fn.substring(3);
            if (playerObj() == null && AP_FALLBACK.containsKey(id)) { run(AP_FALLBACK.get(id)); return; }   // плеер не запущен: обычные медиа-команды
            runPlayer(id);
            return;
        }
        if ("dial".equals(fn)) { toggleDial(); return; }
        if (fn.startsWith("br:")) {
            c.sendBroadcast(new Intent("im.manus.universalhost.BROWSER_COMMAND").setPackage(c.getPackageName()).putExtra("cmd", fn.substring(3)));
            return;
        }
        if (fn.startsWith("bmf:")) { runFolder(fn.substring(4), "bmcycle"); return; }
        if ("voicetab".equals(fn)) { runFolder("-1", "bmvoice"); return; }
        if (fn.startsWith("bmv:")) { runFolder(fn.substring(4), "bmvoice"); return; }
        if (fn.startsWith("bmn:")) { runFolder(fn.substring(4), "bmnext"); return; }
        if (fn.startsWith("alarm_")) { runAlarm(fn.substring(6)); return; }
        if (fn.startsWith("app:")) { launchApp(fn.substring(4)); return; }
        if (fn.startsWith("profile_")) { setManualProfile(fn); return; }
        if ("lock".equals(fn) && ShizukuBridge.hasPermission()) { toggleScreen(); return; }
        try {
            if (isSystemFn(fn)) { runSystem(fn); return; }
            if ("flashlight".equals(fn)) { torch(c); return; }
            if (viaController(c, fn) != 0) return;
        } catch (Throwable t) { t.printStackTrace(); return; }
        AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        try {
            if ("play_pause".equals(fn)) media(am, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
            else if ("play".equals(fn)) media(am, KeyEvent.KEYCODE_MEDIA_PLAY);
            else if ("pause".equals(fn)) media(am, KeyEvent.KEYCODE_MEDIA_PAUSE);
            else if ("next".equals(fn)) media(am, KeyEvent.KEYCODE_MEDIA_NEXT);
            else if ("prev".equals(fn)) media(am, KeyEvent.KEYCODE_MEDIA_PREVIOUS);
            else if ("ff".equals(fn) || "seek_fwd".equals(fn)) media(am, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD);
            else if ("rw".equals(fn) || "seek_back".equals(fn)) media(am, KeyEvent.KEYCODE_MEDIA_REWIND);
            else if ("stop".equals(fn)) media(am, KeyEvent.KEYCODE_MEDIA_STOP);
            else if ("vol_up".equals(fn)) am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI);
            else if ("vol_down".equals(fn)) am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI);
            else if ("mute".equals(fn)) am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI);
        } catch (Throwable t) { t.printStackTrace(); }
    }

    /**
     * Команды модуля «Будильник» (отложить, выключить): его приёмник команд ALARM_SNOOZE / ALARM_DISMISS.
     * Звонящий будильник их выполняет и сам озвучивает («Отложено на 10 минут», «Будильник выключен»); если не звонит, ничего не происходит.
     */
    private void runAlarm(String cmd) {
        Context c = ctx;
        if (c == null) return;
        try {
            Intent i = new Intent("snooze".equals(cmd) ? "im.manus.universalhost.ALARM_SNOOZE" : "im.manus.universalhost.ALARM_DISMISS");
            i.setPackage(c.getPackageName());
            c.sendBroadcast(i);
        } catch (Throwable t) { t.printStackTrace(); toast("Не удалось передать команду будильнику"); }
    }

    /**
     * Папка закладок браузера: открывает следующую закладку папки по кругу, в её профиле и группе.
     * Тот же запуск, что у ярлыка папки: окно браузера с extra bmcycle (id папки).
     */
    private void runFolder(String id, String extra) {
        Context c = ctx;
        if (c == null) return;
        try {
            // открытый голосовой чат получает нажатие напрямую: работает с выключенным экраном
            if (!"bmcycle".equals(extra)) {
                Object hook = System.getProperties().get("ua.voicechat");
                if (hook instanceof Handler.Callback && android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                    android.os.Message m = android.os.Message.obtain();
                    m.obj = Long.parseLong(id);
                    m.arg1 = "bmnext".equals(extra) ? 1 : 0;
                    if (((Handler.Callback) hook).handleMessage(m)) return;
                }
            }
            Intent i = new Intent(Intent.ACTION_VIEW)
                    .setClassName(c.getPackageName(), "im.manus.universalhost.BrowserApp")
                    .putExtra("bmnext".equals(extra) ? "bmvoice" : extra, Long.parseLong(id))
                    .putExtra("bmnext", "bmnext".equals(extra))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            c.startActivity(i);
        } catch (Throwable t) { t.printStackTrace(); toast("Не удалось открыть папку закладок"); }
    }

    private static void media(AudioManager am, int code) {
        long t = SystemClock.uptimeMillis();
        am.dispatchMediaKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0));
        am.dispatchMediaKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0));
    }

    /** Команда модуля «Аудиоплеер»: его закрытый doPerform(id) через рефлексию (тот же, что у геймпада). */
    private void runPlayer(String id) {
        try {
            Object ap = System.getProperties().get(PLAYER_LIVE_KEY);
            if (ap == null) { toast("Аудиоплеер не запущен"); return; }
            Method m = ap.getClass().getDeclaredMethod("doPerform", String.class);
            m.setAccessible(true);
            m.invoke(ap, id);
        } catch (Throwable t) { t.printStackTrace(); toast("Не удалось вызвать команду плеера"); }
    }

    // ------------------------------------------------------------------ подписи

    /** Названия папок закладок браузера по id: подпись функции «bmf:<id>» (заполняется в loadFolders). */
    private static final Map<String, String> FOLDER_TITLES = new ConcurrentHashMap<String, String>();

    private static String fnLabel(String fn) {
        if ("linux".equals(fn)) return "🐧 → Linux";     // прежнее назначение одной кнопки: остаётся работать
        for (String[] f : FNS) if (f[0].equals(fn)) return f[1];
        for (Ctx c : CTXS) for (String[] f : c.fns) if (f[0].equals(fn)) return f[1];
        if (fn != null && fn.startsWith("app:")) {
            String pkg = fn.substring(4);
            Context sc = sCtx;
            if (sc != null) {
                try { return "📱 " + sc.getPackageManager().getApplicationLabel(sc.getPackageManager().getApplicationInfo(pkg, 0)); } catch (Throwable ignored) { }
            }
            return "📱 " + pkg;
        }
        if (fn != null && fn.startsWith("bmf:")) {
            String t = FOLDER_TITLES.get(fn.substring(4));
            return "📂 Папка: " + (t == null ? "закладок" : t);
        }
        if ("voicetab".equals(fn)) return "🎙 Голос в активной вкладке";
        if (fn != null && fn.startsWith("bmv:")) {
            String t = FOLDER_TITLES.get(fn.substring(4));
            return "🎙 Голосовой чат: " + (t == null ? "папка закладок" : t);
        }
        if (fn != null && fn.startsWith("bmn:")) {
            String t = FOLDER_TITLES.get(fn.substring(4));
            return "⏭ Следующий голосовой чат: " + (t == null ? "папка закладок" : t);
        }
        return null;
    }

    /**
     * Папки закладок модуля «Браузер»: {id, название}. Читаются из его настроек (файл PREFS из Browser.java),
     * названия запоминаются для подписей уже назначенных кнопок.
     */
    private List<String[]> loadFolders() {
        List<String[]> out = new ArrayList<String[]>();
        Context c = ctx;
        if (c == null) return out;
        try {
            String raw = c.getSharedPreferences("module________", Context.MODE_PRIVATE).getString("bookmarks", null);
            if (raw == null) return out;
            org.json.JSONArray a = raw.trim().startsWith("{")
                    ? new org.json.JSONObject(raw).optJSONArray("items") : new org.json.JSONArray(raw);
            if (a == null) return out;
            for (int i = 0; i < a.length(); i++) {
                org.json.JSONObject o = a.getJSONObject(i);
                if (o.optInt("f", 0) != 1) continue;
                String id = String.valueOf(o.optLong("i"));
                String t = o.optString("t", "").trim();
                if (t.length() == 0) t = "Папка";
                FOLDER_TITLES.put(id, t);
                out.add(new String[]{id, t});
            }
        } catch (Throwable ignored) { }
        return out;
    }

    private static String fnEmoji(String fn) {
        String l = fnLabel(fn);
        if (l == null) return "";
        int sp = l.indexOf(' ');
        return sp > 0 ? l.substring(0, sp) : "";
    }

    private static String describe(String sig) {
        String[] p = sig.split("\\|", 3);
        if (p.length < 2) return sig;
        String dev = p.length > 2 && p[2].length() > 0 ? " · " + p[2] : "";
        String g = p[1];
        if ("G".equals(p[0])) return "🎮 " + g;
        if ("K".equals(p[0])) return g + dev;
        if ("TAP".equals(g)) g = "тап";
        else if (g.startsWith("SWIPE_")) g = "свайп " + dirName(g.substring(6));
        else if (g.startsWith("MOVE_")) g = "рывок указки " + dirName(g.substring(5));
        else if (g.startsWith("WHEEL")) g = "колесо " + (g.endsWith("UP") ? "вверх" : "вниз");
        else if (g.startsWith("HWHEEL")) g = "колесо " + (g.endsWith("LEFT") ? "влево" : "вправо");
        return g + dev;
    }

    private static String dirName(String d) {
        return d.replace("UP", "↑").replace("DOWN", "↓").replace("LEFT", "←").replace("RIGHT", "→");
    }

    private void toast(final String text) {
        final Context c = ctx;
        if (c == null || main == null) return;
        main.post(new Runnable() { @Override public void run() { im.manus.universalhost.HostToast.show(c, text, Toast.LENGTH_LONG); } });
    }

    // ------------------------------------------------------------------ настройки

    @Override
    public List<SettingItem> getSettingsSchema() {
        List<SettingItem> l = new ArrayList<SettingItem>();
        l.add(SettingItem.section("🎮🎛 Схема геймпада и пульта"));
        l.add(SettingItem.custom("view", "🎮🎛 Геймпад и пульт", "Нажмите кнопку на устройстве или на схеме, потом выберите действия"));
        l.add(SettingItem.section("⏱ Нажатия"));
        l.add(SettingItem.slider("long_ms", "⏱ Долгое нажатие, мс", "Сколько держать кнопку", 300, 1500, 50, 600));
        l.add(SettingItem.slider("double_ms", "⚡ Пауза двойного нажатия, мс", "Чем больше, тем позже сработает одиночное", 150, 800, 25, 350));
        l.add(SettingItem.section("🕒 Перемотка и циферблат"));
        l.add(SettingItem.slider("seek_s", "⏩ Шаг перемотки, с", "Перемотка кнопками геймпада через медиасессию", 3, 60, 1, 10));
        l.add(SettingItem.toggle("pad_dial", "🕒 Стик-циферблат", "Стик: вверх 0%, вправо 25%, вниз 50%, влево 75% трека; пока стик отклонён, плеер идёт на это место", true));
        l.add(SettingItem.toggle("pad_dial_left", "↔ Циферблат на левом стике", "Выключено: на правом", false));
        l.add(SettingItem.slider("dial_sec", "🕒 Циферблат пульта: ждать стрелку, с", "Через сколько секунд без нажатий стрелок режим «Циферблат» выключится сам", 3, 30, 1, 10));
        l.add(SettingItem.section("🎮 Геймпад"));
        l.add(SettingItem.toggle("axes_service", "🕹 Оси через службу (Android 14+)", "Стики, курки и крестовина через службу специальных возможностей; перехваченные оси другим приложениям не доходят", true));
        l.add(SettingItem.section("🎛 Пульт"));
        l.add(SettingItem.toggle("grab", "🛡 Забирать пульт у Android", "Пока включено, Android не получает события пульта (указка и клавиши не дёргают экран), их читает только модуль. Нужен Shizuku. Выключено — как раньше", false));
        l.add(SettingItem.slider("swipe_min", "📏 Порог свайпа указки", "Меньше порога — тап, больше — свайп", 2, 500, 2, 20));
        l.add(SettingItem.section("🎵 Плеер"));
        l.add(SettingItem.toggle("direct_control", "🎯 Команды прямо плееру", "Пауза, треки и перемотка идут медиасессии плеера, а не медиаклавишей (нужен доступ к уведомлениям)", true));
        l.add(SettingItem.action("grant_notifications", "🔔 Доступ к уведомлениям", "Открывает настройки: он нужен для команд медиасессии и выбора профиля по плееру"));
        l.add(SettingItem.section("🐧 Linux"));
        l.add(SettingItem.toggle("linux_bridge", "🐧 Мост в Linux", "Сервер 127.0.0.1:8765 для действия «→ Linux»; порт должен быть свободен (старый модуль «Геймпад» выключить)", true));
        l.add(SettingItem.toggle("linux_auto", "🐧 Режим Linux сам, пока скрипт подключён", "Профиль «Режим Linux» включается сам, когда скрипт в Linux подключился к мосту, и выключается, когда он отключился. Вручную: кнопкой с действием «Режим Linux» или в экране модуля", false));
        l.add(SettingItem.section("🛠 Сервис"));
        l.add(SettingItem.action("restart", "🔄 Перезапустить чтение", "Если пульт или геймпад переподключали"));
        l.add(SettingItem.action("unbind_all", "🗑 Сбросить все назначения", "Кнопки и действия геймпада и пульта"));
        return l;
    }

    @Override
    public void onSettingChanged(String key) {
        if (key == null || prefs == null) return;
        if ("unbind_all".equals(key)) {
            SharedPreferences.Editor ed = prefs.edit();
            for (String k : new ArrayList<String>(prefs.getAll().keySet())) {
                if (k.startsWith("act#") || k.startsWith("cx#") || k.startsWith("slot_") || k.startsWith("pre#") || k.equals("extra_sigs")) ed.remove(k);
            }
            ed.apply();
            loadBindings();
            toast("Все назначения сброшены");
        } else if ("grab".equals(key)) {
            startGrab();
            toast(grabOn() ? "Захват пульта включается, состояние в журнале" : "Захват пульта выключен");
        } else if ("axes_service".equals(key) || "linux_bridge".equals(key)) {
            applyChannels();
        } else if ("grant_notifications".equals(key)) {
            try {
                Context c = ctx;
                if (c != null) c.startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Throwable t) { toast("Не удалось открыть настройки"); }
        } else if ("restart".equals(key)) {
            killProcess();
            startReader();
            startGrab();
            toast("Чтение событий перезапущено");
        }
    }

    /** Значок модуля: контур геймпада (крестовина слева, две кнопки справа). */
    @Override public Bitmap createIcon(int sizePx) {
        Bitmap b = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        float s = sizePx / 96f;
        c.translate(0, -6 * s);
        p.setColor(Color.WHITE);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(4f * s);
        p.setStrokeJoin(Paint.Join.ROUND);
        p.setStrokeCap(Paint.Cap.ROUND);
        Path body = new Path();                                   // корпус с двумя рукоятками
        body.moveTo(28 * s, 28 * s);
        body.lineTo(68 * s, 28 * s);
        body.cubicTo(80 * s, 28 * s, 88 * s, 38 * s, 90 * s, 52 * s);
        body.lineTo(92 * s, 66 * s);
        body.cubicTo(93 * s, 74 * s, 88 * s, 80 * s, 80 * s, 80 * s);
        body.cubicTo(72 * s, 80 * s, 68 * s, 72 * s, 64 * s, 66 * s);
        body.lineTo(32 * s, 66 * s);
        body.cubicTo(28 * s, 72 * s, 24 * s, 80 * s, 16 * s, 80 * s);
        body.cubicTo(8 * s, 80 * s, 3 * s, 74 * s, 4 * s, 66 * s);
        body.lineTo(6 * s, 52 * s);
        body.cubicTo(8 * s, 38 * s, 16 * s, 28 * s, 28 * s, 28 * s);
        body.close();
        c.drawPath(body, p);
        c.drawLine(18 * s, 46 * s, 34 * s, 46 * s, p);            // крестовина
        c.drawLine(26 * s, 38 * s, 26 * s, 54 * s, p);
        p.setStyle(Paint.Style.FILL);                             // кнопки
        c.drawCircle(66 * s, 42 * s, 4 * s, p);
        c.drawCircle(76 * s, 52 * s, 4 * s, p);
        return b;
    }

    @Override
    public View createSettingsView(Context context, String key) {
        if (prefs == null) prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (main == null) main = new Handler(Looper.getMainLooper());
        if (bound.isEmpty()) { migrate(); loadBindings(); }
        return new HubView(context);
    }

    // ------------------------------------------------------------------ экран настроек: схема пульта и геймпада

    private int dp(Context c, float v) { return Math.round(v * c.getResources().getDisplayMetrics().density); }

    private TextView tv(Context c, String s, float sp, int color) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        return t;
    }

    /** Одна команда для Linux (Arch): скачать скрипт с GitHub и установить приложение joysticks в лаунчер. Файлы лежат в репозитории: linux/. */
    private static final String LINUX_INSTALL_CMD = "mkdir -p ~/.local/bin && curl -fsSL "
            + "https://raw.githubusercontent.com/vladyslavbokovnia/Universal-application/main/linux/joysticks-arch.py "
            + "-o ~/.local/bin/joysticks-arch.py && python3 ~/.local/bin/joysticks-arch.py";

    private static final String LINUX_HELP = "Как подключить Linux (Arch):\n"
            + "1. Один раз поставьте пакеты: pacman -S --needed python curl (с sudo, если вы не root).\n"
            + "2. Нажмите «Скопировать команду» и вставьте скопированную команду в терминал Linux: она установит приложение «joysticks» в список приложений лаунчера. "
            + "Та же команда обновляет скрипт.\n"
            + "3. Включите профиль «Режим Linux»: кнопкой с действием «Режим Linux», кнопкой «Включить этот профиль сейчас» на его вкладке "
            + "или автоматически, пока скрипт подключён (настройка модуля). Все кнопки геймпада и пульта пойдут в Linux. "
            + "Чтобы выйти кнопкой, назначьте в этом профиле какой-нибудь кнопке действие «Профиль: …».\n"
            + "4. В приложении joysticks нажмите кнопку на схеме и назначьте команды на одно, двойное и долгое нажатие. "
            + "Кнопки пульта, привязанные к схеме в этом приложении, назначаются прямо на схеме, нажимать на пульте не нужно. "
            + "Приложение в Linux само обновляется при открытии.\n"
            + "Без окна (только выполнять команды): python3 ~/.local/bin/joysticks-arch.py --daemon (не закрывайте этот терминал)\n\n";

    // ------------------------------------------------------------------ экран настроек: одна схема для геймпада и пульта

    private final Map<String, Drawable> appIcons = new HashMap<String, Drawable>();

    private Drawable appIcon(String fn) {
        if (fn == null || !fn.startsWith("app:") || ctx == null) return null;
        Drawable d = appIcons.get(fn);
        if (d == null) {
            try {
                d = ctx.getPackageManager().getApplicationIcon(fn.substring(4));
                appIcons.put(fn, d);
            } catch (Throwable ignored) { }
        }
        return d;
    }

    private List<String> padExtras() {
        List<String> res = new ArrayList<String>();
        String csv = prefs.getString("extra_sigs", "");
        if (csv == null) return res;
        for (String s : csv.split(",")) if (s.length() > 0 && !res.contains(s)) res.add(s);
        return res;
    }

    private void addPadExtra(String name) {
        List<String> ex = padExtras();
        if (ex.contains(name) || ex.size() >= 18) return;
        StringBuilder sb = new StringBuilder();
        for (String s : ex) sb.append(s).append(',');
        sb.append(name);
        prefs.edit().putString("extra_sigs", sb.toString()).apply();
    }

    private static String shortName(String n) {
        String s = n.replace("BTN_", "").replace("KEY_", "").replace("TRIGGER_HAPPY", "TH");
        return s.length() > 6 ? s.substring(0, 6) : s;
    }

    /** Кнопка на схеме: sig (null — кнопка пульта ещё не привязана), id слота пульта, подпись, центр, радиус, цвет. */
    private static final class Sl {
        String sig, id, glyph;
        float x, y, r;
        int color;
    }

    private List<Sl> slotsOf(int tab) {
        List<Sl> res = new ArrayList<Sl>();
        if (tab == 0) {
            for (Object[] s : PAD_SLOTS) {
                Sl o = new Sl();
                o.sig = "G|" + s[0];
                o.glyph = (String) s[1];
                o.x = ((Integer) s[2]).intValue();
                o.y = ((Integer) s[3]).intValue();
                o.r = ((Integer) s[4]).intValue();
                o.color = ((Integer) s[5]).intValue();
                res.add(o);
            }
            List<String> ex = padExtras();
            for (int i = 0; i < ex.size(); i++) {
                Sl o = new Sl();
                o.sig = "G|" + ex.get(i);
                o.glyph = shortName(ex.get(i));
                o.x = 110 + (i % 6) * 156;
                o.y = 1340 + (i / 6) * 150;
                o.r = 56;
                res.add(o);
            }
        } else {
            for (Object[] s : SLOTS) {
                Sl o = new Sl();
                o.id = (String) s[0];
                o.sig = slotSig(o.id);
                o.glyph = (String) s[1];
                o.x = ((Integer) s[2]).intValue();
                o.y = ((Integer) s[3]).intValue();
                o.r = ((Integer) s[4]).intValue();
                res.add(o);
            }
        }
        return res;
    }

    private int fieldHeight(int tab) {
        if (tab != 0) return 1500;
        int n = padExtras().size();
        return n == 0 ? 1250 : 1290 + ((n + 5) / 6) * 150;
    }

    private static String lbl(String fn) {
        String l = fnLabel(fn);
        return l != null ? l : String.valueOf(fn);
    }

    private interface AppsCb { void done(List<Object[]> apps); }

    private final class HubView extends LinearLayout {
        private int tab;                        // 0 геймпад, 1 пульт
        private int prof;                       // редактируемый профиль геймпада
        private final Scheme scheme;
        private final LinearLayout panel, profBox;
        private final TextView status, info, linuxTv, usbTv, tabPad, tabRemote;
        private String pending;                 // нажатая кнопка пульта, которую ещё не поставили на схему
        private String current;                 // кнопка, чьи действия открыты

        private final Runnable onPress = new Runnable() { @Override public void run() { pressed(); } };
        private final Runnable onDiag = new Runnable() { @Override public void run() { refreshDiag(); } };
        private final List<TextView> diagRows = new ArrayList<TextView>();
        private final String[] diagNames = {"▲ вверх", "◀ влево", "▶ вправо", "▼ вниз", "♥ сердечко", "📷 камера", "🎮 геймпад (любая кнопка)"};

        HubView(Context c) {
            super(c);
            setOrientation(VERTICAL);
            status = tv(c, "", 14f, Color.LTGRAY);
            status.setPadding(dp(c, 16), dp(c, 8), dp(c, 16), dp(c, 8));
            addView(status);

            LinearLayout tabs = new LinearLayout(c);
            tabs.setOrientation(HORIZONTAL);
            tabPad = tabView(c, "🎮 Геймпад", 0);
            tabRemote = tabView(c, "🎛 Пульт", 1);
            tabs.addView(tabPad, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            tabs.addView(tabRemote, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            addView(tabs, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            profBox = new LinearLayout(c);
            profBox.setOrientation(VERTICAL);
            addView(profBox, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            scheme = new Scheme(c);
            addView(scheme, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            panel = new LinearLayout(c);
            panel.setOrientation(VERTICAL);
            panel.setBackgroundColor(Color.rgb(26, 26, 26));
            addView(panel, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            LinearLayout st = fold(c, "ℹ️ Состояние и журнал");
            info = note(c, st, "");

            LinearLayout lin = fold(c, "🐧 Мост в Linux");
            linuxTv = note(c, lin, "");
            lin.addView(diagButton(c, "📋 Скопировать команду для Linux (Arch)", new OnClickListener() {
                @Override public void onClick(View v) {
                    try {
                        ClipboardManager cm = (ClipboardManager) getContext().getSystemService(Context.CLIPBOARD_SERVICE);
                        cm.setPrimaryClip(ClipData.newPlainText("joysticks-arch", LINUX_INSTALL_CMD));
                        im.manus.universalhost.HostToast.show(getContext(), "Команда скопирована", Toast.LENGTH_SHORT);
                    } catch (Throwable t) { im.manus.universalhost.HostToast.show(getContext(), "Не удалось скопировать", Toast.LENGTH_SHORT); }
                }
            }), new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            final LinearLayout help = fold(c, lin, "❓ Как подключить");
            note(c, help, LINUX_HELP);

            LinearLayout ub = fold(c, "🔌 Мост USB");
            usbTv = note(c, ub, "");
            final TextView[] sw = new TextView[1];
            sw[0] = diagButton(c, adbLabel(), new OnClickListener() {
                @Override public void onClick(View v) {
                    boolean on = !prefs.getBoolean("usb_adb", false);
                    prefs.edit().putBoolean("usb_adb", on).apply();
                    if (on && ctx != null) usb.start(ctx); else usb.stop();
                    sw[0].setText(adbLabel());
                    postDelayed(new Runnable() { @Override public void run() { refreshUsb(); } }, 300);
                }
            });
            ub.addView(sw[0]);
            ub.addView(diagButton(c, "🔄 Обновить список USB", new OnClickListener() {
                @Override public void onClick(View v) { refreshUsb(); }
            }));
            note(c, fold(c, ub, "❓ Как подключить"), USB_HELP);

            LinearLayout pa = fold(c, "📱 Команды телефона");
            final TextView paState = note(c, pa, phone.state);
            final TextView[] on = new TextView[1];
            on[0] = diagButton(c, phoneLabel(), new OnClickListener() {
                @Override public void onClick(View v) {
                    boolean enable = !prefs.getBoolean("phone_api", false);
                    prefs.edit().putBoolean("phone_api", enable).apply();
                    if (enable && ctx != null) phone.start(ctx); else phone.stop();
                    on[0].setText(phoneLabel());
                    paState.setText(phone.state);
                }
            });
            pa.addView(on[0]);
            pa.addView(diagButton(c, "🔑 Выдать все разрешения (Shizuku)", new OnClickListener() {
                @Override public void onClick(View v) {
                    if (ctx == null) return;
                    if (!prefs.getBoolean("phone_api", false)) { paState.setText("Сначала включите команды телефона"); return; }
                    paState.setText("Выдаю…");
                    new Thread(new Runnable() {
                        @Override public void run() {
                            final String result = phone.grantAll();
                            post(new Runnable() { @Override public void run() { paState.setText(result); } });
                        }
                    }, "Joysticks-perms").start();
                }
            }));
            pa.addView(diagButton(c, "📋 Скопировать команду установки", new OnClickListener() {
                @Override public void onClick(View v) {
                    ((ClipboardManager) getContext().getSystemService(Context.CLIPBOARD_SERVICE))
                            .setPrimaryClip(ClipData.newPlainText("phone", PHONE_INSTALL_CMD));
                    im.manus.universalhost.HostToast.show(getContext(), "Команда скопирована", Toast.LENGTH_SHORT);
                }
            }));
            note(c, fold(c, pa, "❓ Список команд"), "В Linux: phone КОМАНДА\n" + PhoneApi.HELP
                    + "\nПока сервер включён, команды может отправить любое приложение этого телефона.");

            fold(c, "🔬 Диагностика кнопок").addView(diagView(c));
            applyTab();
        }

        /** Свёрнутая группа: заголовок, по нажатию раскрывается содержимое. */
        private LinearLayout fold(Context c, final String title) { return fold(c, this, title); }

        private LinearLayout fold(Context c, LinearLayout parent, final String title) {
            final LinearLayout body = new LinearLayout(c);
            body.setOrientation(VERTICAL);
            body.setVisibility(GONE);
            final TextView head = tv(c, "▸ " + title, 18f, Color.WHITE);
            head.setPadding(dp(c, 16), dp(c, 16), dp(c, 16), dp(c, 16));
            head.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) {
                    boolean open = body.getVisibility() != VISIBLE;
                    body.setVisibility(open ? VISIBLE : GONE);
                    head.setText((open ? "▾ " : "▸ ") + title);
                    if (open) { refreshStatus(); refreshUsb(); }
                }
            });
            parent.addView(head, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            parent.addView(body, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return body;
        }

        private TextView note(Context c, LinearLayout parent, String text) {
            TextView t = tv(c, text, 13f, Color.LTGRAY);
            t.setPadding(dp(c, 16), 0, dp(c, 16), dp(c, 8));
            parent.addView(t);
            return t;
        }

        private String adbLabel() {
            return prefs.getBoolean("usb_adb", false) ? "✓ ADB по USB: включён" : "○ ADB по USB: выключен";
        }

        private String phoneLabel() {
            return prefs.getBoolean("phone_api", false) ? "✓ Команды телефона: включены" : "○ Команды телефона: выключены";
        }

        private void refreshUsb() {
            usbTv.setText(usb.status(getContext()));
        }

        private TextView tabView(Context c, String text, final int n) {
            TextView t = tv(c, text, 17f, Color.WHITE);
            t.setGravity(Gravity.CENTER);
            t.setPadding(dp(c, 8), dp(c, 14), dp(c, 8), dp(c, 14));
            t.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) { tab = n; current = null; pending = null; panel.removeAllViews(); applyTab(); refreshStatus(); }
            });
            return t;
        }

        private void applyTab() {
            tabPad.setBackgroundColor(tab == 0 ? Color.rgb(70, 70, 70) : Color.rgb(30, 30, 30));
            tabRemote.setBackgroundColor(tab == 1 ? Color.rgb(70, 70, 70) : Color.rgb(30, 30, 30));
            rebuildProf();
            scheme.requestLayout();
            scheme.invalidate();
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            uiOpen++;
            pressCb = onPress;
            diagCb = onDiag;
            refreshStatus();
        }

        @Override protected void onDetachedFromWindow() {
            if (uiOpen > 0) uiOpen--;
            if (uiOpen == 0) { pressCb = null; diagCb = null; }
            super.onDetachedFromWindow();
        }

        private void refreshStatus() {
            SharedPreferences p = prefs;
            int manual = p == null ? 0 : p.getInt("manual_profile", 0);
            StringBuilder top = new StringBuilder("Профиль: ").append(activeCtx() != null ? "Будильник" : profName(curProfile()))
                    .append(manual != 0 ? " (вручную)" : "");
            if (!"читаю события пульта".equals(readerState)) top.append("\nShizuku: ").append(readerState);
            if (tab == 1 && pending != null) top.append("\nНажата: ").append(describe(pending)).append(". Коснитесь её места на схеме.");
            status.setText(top.toString());

            StringBuilder sb = new StringBuilder("Shizuku: " + readerState);
            if (grabOn()) sb.append("\nЗахват пульта: ").append(grabState);
            sb.append("\nПрофиль общий для геймпада и пульта. При открытом экране действия не выполняются.");
            for (Ctx cx : CTXS) sb.append("\n").append(cx.label).append(": работают назначения «при активной программе», остальные кнопки — ").append(fnLabel(cx.fallback));
            synchronized (lock) {
                if (!evlog.isEmpty()) sb.append("\nЖурнал:");
                for (String s : evlog) sb.append("\n  ").append(s);
            }
            info.setText(sb.toString());
            linuxTv.setText(linuxStatus());
        }

        /** Нажата физическая кнопка: открывается её редактор, вкладка переключается сама. */
        private void pressed() {
            String sig = lastSig;
            if (sig == null) return;
            if (sig.startsWith("G|")) {
                if (tab != 0) { tab = 0; applyTab(); }
                String n = sig.substring(2);
                if (!inPadSlots(n)) addPadExtra(n);
                pending = null;
                edit(sig);
            } else {
                if (tab != 1) { tab = 1; applyTab(); }
                if (slotOf(sig) != null || hasAnyAct(sig)) { pending = null; edit(sig); }
                else { pending = sig; current = null; panel.removeAllViews(); otherRow(sig); }
            }
            refreshStatus();
            scheme.requestLayout();
            scheme.invalidate();
        }

        // ---- профили (общие для геймпада и пульта)

        private void rebuildProf() {
            profBox.removeAllViews();
            profBox.setVisibility(VISIBLE);
            final Context c = getContext();
            LinearLayout r = new LinearLayout(c);
            r.setOrientation(HORIZONTAL);
            for (int n = 0; n <= PROF_ALARM; n++) {
                final int pn = n;
                TextView t = tv(c, n == 0 ? "Осн." : n == PROF_LINUX ? "🐧" : n == PROF_ALARM ? "⏰" : "П" + n, 15f, Color.WHITE);
                t.setGravity(Gravity.CENTER);
                t.setPadding(dp(c, 4), dp(c, 12), dp(c, 4), dp(c, 12));
                t.setBackgroundColor(n == prof ? Color.rgb(70, 70, 70) : Color.rgb(30, 30, 30));
                t.setOnClickListener(new OnClickListener() {
                    @Override public void onClick(View v) { prof = pn; current = null; panel.removeAllViews(); rebuildProf(); scheme.invalidate(); refreshStatus(); }
                });
                r.addView(t, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            }
            profBox.addView(r, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            TextView nm = tv(c, "Профиль: " + profName(prof), 13f, Color.LTGRAY);
            nm.setPadding(dp(c, 16), dp(c, 6), dp(c, 16), dp(c, 2));
            profBox.addView(nm);
            if (tab == 0 && prof != PROF_ALARM) {   // перехват службой относится только к геймпаду
                boolean ic = prefs.getBoolean("intercept_" + prof, true);
                rowIn(profBox, ic ? "🛡" : "○", "Перехват кнопок службой: " + (ic ? "включён" : "выключен"), new OnClickListener() {
                    @Override public void onClick(View v) {
                        prefs.edit().putBoolean("intercept_" + prof, !prefs.getBoolean("intercept_" + prof, true)).apply();
                        rebuildProf();
                    }
                });
            }
            if (prof >= 1 && prof != PROF_ALARM) {
                final int man = prefs.getInt("manual_profile", 0);
                if (man != prof) {
                    rowIn(profBox, "▶", "Включить этот профиль сейчас", new OnClickListener() {
                        @Override public void onClick(View v) { prefs.edit().putInt("manual_profile", prof).apply(); rebuildProf(); refreshStatus(); }
                    });
                }
                if (man != 0) {
                    rowIn(profBox, "🅰️", "Вернуть автоматический выбор профиля", new OnClickListener() {
                        @Override public void onClick(View v) { prefs.edit().putInt("manual_profile", 0).apply(); rebuildProf(); refreshStatus(); }
                    });
                }
            }
            if (prof == PROF_LINUX) {
                boolean la = prefs.getBoolean("linux_auto", false);
                rowIn(profBox, la ? "✓" : "○", "Включать сам, пока скрипт в Linux подключён: " + (la ? "да" : "нет"), new OnClickListener() {
                    @Override public void onClick(View v) {
                        prefs.edit().putBoolean("linux_auto", !prefs.getBoolean("linux_auto", false)).apply();
                        rebuildProf();
                        refreshStatus();
                    }
                });
            } else if (prof == PROF_ALARM) {
                rowIn(profBox, "⏰", "Включается сам, пока звонит будильник; главнее остальных профилей", null);
            }
            if (prof >= 1 && prof < APP_PROFILES) {
                String csv = profileApps(prefs, prof);
                int cnt = 0;
                for (String s : csv.split("[,; \\n]+")) if (s.length() > 0) cnt++;
                rowIn(profBox, "📱", "Приложения профиля: " + (cnt == 0 ? "не выбраны" : String.valueOf(cnt)), new OnClickListener() {
                    @Override public void onClick(View v) { showProfileApps(prof); }
                });
            }
        }

        // ---- общие строки

        private TextView diagButton(final Context c, String text, OnClickListener click) {
            TextView r = tv(c, text, 16f, Color.WHITE);
            r.setPadding(dp(c, 16), dp(c, 12), dp(c, 16), dp(c, 12));
            r.setBackgroundColor(Color.rgb(26, 26, 26));
            r.setOnClickListener(click);
            return r;
        }

        private TextView rowIn(LinearLayout parent, String emoji, String text, OnClickListener click) {
            Context c = getContext();
            TextView t = tv(c, (emoji == null ? "" : emoji + "  ") + text, 18f, Color.WHITE);
            t.setPadding(dp(c, 16), dp(c, 14), dp(c, 16), dp(c, 14));
            t.setMinHeight(dp(c, 56));
            t.setGravity(Gravity.CENTER_VERTICAL);
            if (click != null) t.setOnClickListener(click);
            parent.addView(t, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            View sep = new View(c);
            sep.setBackgroundColor(Color.rgb(70, 70, 70));
            parent.addView(sep, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));
            return t;
        }

        private TextView row(String emoji, String text, OnClickListener click) { return rowIn(panel, emoji, text, click); }

        private void otherRow(final String sig) {
            row(null, "Это другая кнопка (нет на схеме)", new OnClickListener() {
                @Override public void onClick(View v) { pending = null; edit(sig); refreshStatus(); }
            });
        }

        private boolean hasAnyAct(String sig) {
            for (String g : G) {
                if (bound.containsKey(sig + "#" + g)) return true;
                for (Ctx cx : CTXS) if (ctxBound.containsKey(cx.id + "#" + sig + "#" + g)) return true;
            }
            return false;
        }

        // ---- редактор кнопки

        /** Ключ типа нажатия: в профиле 1..3 (общем для геймпада и пульта) с суффиксом «@профиль». */
        private String actKey(String sig, int gi) { return prof > 0 ? G[gi] + "@" + prof : G[gi]; }

        private void edit(final String sig) {
            current = sig;
            panel.removeAllViews();
            final boolean g = sig.startsWith("G|");
            String sl = g ? null : slotOf(sig);
            String name = (g ? "Кнопка геймпада " + sig.substring(2) : (sl == null ? "Другая кнопка" : "Кнопка " + slotGlyph(sl))) + " · " + profName(prof);
            row(null, name + ": " + describe(sig), null);
            for (int i = 0; i < 3; i++) {
                final int gi = i;
                String fn, shown;
                fn = resolve(sig, G[i], prof);
                boolean own = bound.containsKey(sig + "#" + actKey(sig, i));
                shown = fn == null ? "не назначено" : lbl(fn);
                if (prof > 0 && !own) shown = (prof == PROF_LINUX ? "по умолчанию: " : "как в основном: ") + shown;
                if (prof != PROF_ALARM) row(fn == null ? "○" : fnEmoji(fn), G_NAME[i] + ": " + shown,
                        new OnClickListener() { @Override public void onClick(View v) { choose(sig, gi, null); } });
            }
            for (final Ctx cx : (prof == PROF_ALARM ? CTXS : new Ctx[0])) {
                row(null, cx.label + " — что делает эта кнопка:", null);
                for (int i = 0; i < 3; i++) {
                    final int gi = i;
                    String fn = ctxBound.get(cx.id + "#" + sig + "#" + G[i]);
                    String shown = fn != null ? lbl(fn) : ("S".equals(G[i]) ? "по умолчанию — " + fnLabel(cx.fallback) : "не назначено");
                    row(fn == null ? "○" : fnEmoji(fn), G_NAME[i] + ": " + shown,
                            new OnClickListener() { @Override public void onClick(View v) { choose(sig, gi, cx); } });
                }
            }
            row(null, "Закрыть", new OnClickListener() {
                @Override public void onClick(View v) { current = null; panel.removeAllViews(); refreshStatus(); scheme.invalidate(); }
            });
            scheme.invalidate();
        }

        /** Выбор функции для нажатия: обычной ([cx] == null) или «при активной программе» из её списка. */
        private void choose(final String sig, final int gi, final Ctx cx) {
            panel.removeAllViews();
            final boolean g = cx == null;          // обычные действия зависят от профиля у геймпада и у пульта
            final String key = g ? actKey(sig, gi) : G[gi];
            final String raw = cx != null ? ctxBound.get(cx.id + "#" + sig + "#" + G[gi]) : bound.get(sig + "#" + key);
            final String eff = cx != null ? raw : (g ? resolve(sig, G[gi], prof) : raw);
            final String marked = raw != null ? raw : (g && prof > 0 ? null : eff);
            row(null, (cx == null ? "" : cx.label + " · ") + G_NAME[gi] + (g ? " · " + profName(prof) : "") + ":", null);
            if (g && prof > 0) {
                row(null, (raw == null ? "✓ " : "") + (prof == PROF_LINUX ? "↩ По умолчанию (в Linux)" : "↩ Как в основном профиле"), new OnClickListener() {
                    @Override public void onClick(View v) { setAct(sig, key, null); edit(sig); }
                });
            }
            String none = "Не назначено" + (cx != null && "S".equals(G[gi]) ? " (по умолчанию: " + fnLabel(cx.fallback) + ")" : "");
            final boolean noneMarked = cx == null && (g ? ("none".equals(raw) || (raw == null && prof == 0 && eff == null)) : raw == null) || (cx != null && raw == null);
            row(null, (noneMarked ? "✓ " : "") + none, new OnClickListener() {
                @Override public void onClick(View v) {
                    if (cx != null) setCtxAct(cx, sig, G[gi], null);
                    else if (g) setAct(sig, key, (prof > 0 || GDEF.containsKey(sig + "#" + G[gi])) ? "none" : null);
                    else setAct(sig, key, null);
                    edit(sig);
                }
            });
            for (final String[] f : (cx == null ? FNS : cx.fns)) {
                row(null, (f[0].equals(marked) ? "✓ " : "") + f[1], new OnClickListener() {
                    @Override public void onClick(View v) {
                        if (cx == null) setAct(sig, key, f[0]); else setCtxAct(cx, sig, G[gi], f[0]);
                        edit(sig);
                    }
                });
            }
            if (cx == null) {
                row(null, (marked != null && marked.startsWith("app:") ? "✓ " : "") + "📱 Приложение…", new OnClickListener() {
                    @Override public void onClick(View v) { showApps(sig, gi, key); }
                });
                row(null, ("voicetab".equals(marked) ? "✓ " : "") + "🎙 Голос в активной вкладке", new OnClickListener() {
                    @Override public void onClick(View v) { setAct(sig, key, "voicetab"); edit(sig); }
                });
                for (final String[] fo : loadFolders()) {
                    final String fid = "bmf:" + fo[0];
                    row(null, (fid.equals(marked) ? "✓ " : "") + "📂 Папка: " + fo[1] + " (следующая закладка)", new OnClickListener() {
                        @Override public void onClick(View v) { setAct(sig, key, fid); edit(sig); }
                    });
                    final String vid = "bmv:" + fo[0];
                    row(null, (vid.equals(marked) ? "✓ " : "") + "🎙 Папка: " + fo[1] + " (голосовой чат)", new OnClickListener() {
                        @Override public void onClick(View v) { setAct(sig, key, vid); edit(sig); }
                    });
                    final String nid = "bmn:" + fo[0];
                    row(null, (nid.equals(marked) ? "✓ " : "") + "⏭ Папка: " + fo[1] + " (следующий голосовой чат)", new OnClickListener() {
                        @Override public void onClick(View v) { setAct(sig, key, nid); edit(sig); }
                    });
                }
            }
            row(null, "← Назад", new OnClickListener() { @Override public void onClick(View v) { edit(sig); } });
        }

        // ---- приложения: запуск кнопкой и список приложений профиля

        private void loadApps(final AppsCb cb) {
            final Context c = getContext();
            Thread t = new Thread(new Runnable() {
                @Override public void run() {
                    PackageManager pm = c.getPackageManager();
                    Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
                    final List<Object[]> apps = new ArrayList<Object[]>();
                    Set<String> seen = new HashSet<String>();
                    for (ResolveInfo ri : pm.queryIntentActivities(launcher, 0)) {
                        String pkg = ri.activityInfo.packageName;
                        if (!seen.add(pkg)) continue;
                        apps.add(new Object[]{pkg, ri.loadLabel(pm).toString(), ri.loadIcon(pm)});
                    }
                    Collections.sort(apps, new java.util.Comparator<Object[]>() {
                        @Override public int compare(Object[] x, Object[] y) { return ((String) x[1]).compareToIgnoreCase((String) y[1]); }
                    });
                    post(new Runnable() { @Override public void run() { if (isAttachedToWindow()) cb.done(apps); } });
                }
            }, "Joysticks-apps");
            t.setDaemon(true);
            t.start();
        }

        private void appRow(Drawable icon, String text, OnClickListener click) {
            TextView t = row(null, text, click);
            if (icon != null) {
                int s = dp(getContext(), 36);
                icon.setBounds(0, 0, s, s);
                t.setCompoundDrawables(icon, null, null, null);
                t.setCompoundDrawablePadding(dp(getContext(), 12));
            }
        }

        private void showApps(final String sig, final int gi, final String key) {
            panel.removeAllViews();
            row(null, "Загрузка приложений…", null);
            loadApps(new AppsCb() {
                @Override public void done(List<Object[]> apps) {
                    panel.removeAllViews();
                    row(null, "Приложение для кнопки:", null);
                    for (final Object[] a : apps) {
                        appRow((Drawable) a[2], (String) a[1], new OnClickListener() {
                            @Override public void onClick(View v) { setAct(sig, key, "app:" + a[0]); edit(sig); }
                        });
                    }
                    row(null, "← Назад", new OnClickListener() { @Override public void onClick(View v) { choose(sig, gi, null); } });
                }
            });
        }

        /** Приложения профиля: отметки меняются сразу. Если приложение в нескольких профилях, действует с меньшим номером. */
        private void showProfileApps(final int n) {
            panel.removeAllViews();
            row(null, "Загрузка приложений…", null);
            loadApps(new AppsCb() {
                @Override public void done(List<Object[]> apps) {
                    final Set<String> chosen = new java.util.LinkedHashSet<String>();
                    for (String s : profileApps(prefs, n).split("[,; \\n]+")) if (s.length() > 0) chosen.add(s);
                    Collections.sort(apps, new java.util.Comparator<Object[]>() {
                        @Override public int compare(Object[] x, Object[] y) {
                            boolean cx = chosen.contains((String) x[0]), cy = chosen.contains((String) y[0]);
                            if (cx != cy) return cx ? -1 : 1;
                            return ((String) x[1]).compareToIgnoreCase((String) y[1]);
                        }
                    });
                    panel.removeAllViews();
                    row(null, profName(n) + ": для каких приложений включается", null);
                    for (final Object[] a : apps) {
                        final String pkg = (String) a[0];
                        final String label = (String) a[1];
                        final TextView[] holder = new TextView[1];
                        appRow((Drawable) a[2], (chosen.contains(pkg) ? "✓ " : "☐ ") + label, new OnClickListener() {
                            @Override public void onClick(View v) {
                                boolean on = !chosen.contains(pkg);
                                if (on) chosen.add(pkg); else chosen.remove(pkg);
                                ((TextView) v).setText((on ? "✓ " : "☐ ") + label);
                                StringBuilder sb = new StringBuilder();
                                for (String x : chosen) { if (sb.length() > 0) sb.append(','); sb.append(x); }
                                prefs.edit().putString("profile_apps_" + n, sb.toString()).apply();
                            }
                        });
                    }
                    row(null, "Готово", new OnClickListener() {
                        @Override public void onClick(View v) { panel.removeAllViews(); rebuildProf(); }
                    });
                }
            });
        }

        private String slotGlyph(String id) {
            for (Object[] s : SLOTS) if (id.equals(s[0])) return (String) s[1];
            return id;
        }

        // ---- диагностика кнопок

        private void refreshDiag() {
            for (int i = 0; i < diagRows.size(); i++) {
                Integer n;
                synchronized (lock) { n = capCount.get(diagNames[i]); }
                String mark = diagNames[i].equals(capLabel) ? "⏺ нажмите сейчас…" : (n == null ? "" : "событий: " + n);
                diagRows.get(i).setText(diagNames[i] + (mark.length() > 0 ? "  —  " + mark : ""));
            }
        }

        private LinearLayout diagView(final Context c) {
            LinearLayout box = new LinearLayout(c);
            box.setOrientation(VERTICAL);
            TextView hint = tv(c, "Нажмите строку и в течение 4 секунд один раз нажмите эту кнопку на пульте. Когда запишете все, нажмите значок диагностики 📋 вверху главного экрана (долгое нажатие: отправить) и вставьте текст сюда.", 13f, Color.LTGRAY);
            hint.setPadding(dp(c, 16), 0, dp(c, 16), dp(c, 8));
            box.addView(hint);
            for (final String n : diagNames) {
                TextView r = diagButton(c, n, new OnClickListener() {
                    @Override public void onClick(View v) {
                        startCapture(n, 4000);
                        refreshDiag();
                        im.manus.universalhost.HostToast.show(c, "Нажмите кнопку сейчас (4 с)", Toast.LENGTH_SHORT);
                    }
                });
                diagRows.add(r);
                box.addView(r, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            refreshDiag();
            return box;
        }

        // ---- крупная схема: кнопки как на устройстве, на каждой значок действия, двойное и долгое отмечены внизу

        private final class Scheme extends View {
            private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

            Scheme(Context c) { super(c); }

            @Override protected void onMeasure(int w, int h) {
                int width = MeasureSpec.getSize(w);
                setMeasuredDimension(width, Math.round(width * fieldHeight(tab) / 1000f));
            }

            private void text(Canvas c, String s, float x, float y, float size, int color) {
                p.setStyle(Paint.Style.FILL);
                p.setTextAlign(Paint.Align.CENTER);
                p.setTextSize(size);
                p.setColor(color);
                Paint.FontMetrics fm = p.getFontMetrics();
                c.drawText(s, x, y - (fm.ascent + fm.descent) / 2f, p);
            }

            private int ring(int color, boolean any) {
                if (!any) return Color.rgb(90, 90, 90);
                switch (color) {
                    case 1: return Color.rgb(90, 200, 110);
                    case 2: return Color.rgb(230, 90, 90);
                    case 3: return Color.rgb(100, 150, 240);
                    case 4: return Color.rgb(235, 200, 70);
                    default: return Color.rgb(190, 190, 190);
                }
            }

            /** Отметка двойного (круг) или долгого (квадрат) нажатия с значком действия внутри. */
            private void mark(Canvas c, float x, float y, float r, boolean square, String emoji) {
                p.setStyle(Paint.Style.FILL);
                p.setColor(Color.rgb(16, 16, 16));
                RectF rf = new RectF(x - r, y - r, x + r, y + r);
                if (square) c.drawRoundRect(rf, r * 0.3f, r * 0.3f, p); else c.drawCircle(x, y, r, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(4);
                p.setColor(Color.WHITE);
                if (square) c.drawRoundRect(rf, r * 0.3f, r * 0.3f, p); else c.drawCircle(x, y, r, p);
                text(c, emoji, x, y, r * 1.15f, Color.WHITE);
            }

            @Override protected void onDraw(Canvas c) {
                float sc = getWidth() / 1000f;
                c.drawColor(Color.rgb(18, 18, 18));
                c.save();
                c.scale(sc, sc);
                if (tab == 1) {
                    p.setStyle(Paint.Style.FILL);
                    p.setColor(Color.rgb(34, 34, 34));
                    c.drawRoundRect(new RectF(60, 20, 940, 1460), 420, 420, p);
                }
                for (Sl s : slotsOf(tab)) {
                    float x = s.x, y = s.y, r = s.r;
                    boolean sel = s.sig != null && s.sig.equals(current);
                    String sf = null, df = null, lf = null;
                    if (s.sig != null) {
                        int pf = prof;
                        sf = shownFn(s.sig, "S", pf);
                        df = shownFn(s.sig, "D", pf);
                        lf = shownFn(s.sig, "L", pf);
                    }
                    boolean any = s.sig != null;
                    p.setStyle(Paint.Style.FILL);
                    int bg = sel ? 72 : 44;
                    p.setColor(Color.rgb(bg, bg, bg));
                    c.drawCircle(x, y, r, p);
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeWidth(sel ? 10 : 5);
                    p.setColor(sel ? Color.WHITE : ring(s.color, any));
                    c.drawCircle(x, y, r - 4, p);
                    boolean marks = df != null || lf != null;
                    float dy = marks ? r * 0.14f : 0f;
                    Drawable ic = appIcon(sf);
                    if (ic != null) {
                        int hs = Math.round(r * 0.62f);
                        ic.setBounds(Math.round(x - hs), Math.round(y - hs - dy), Math.round(x + hs), Math.round(y + hs - dy));
                        ic.draw(c);
                    } else if (sf != null) {
                        text(c, fnEmoji(sf), x, y - dy, r * 1.05f, Color.WHITE);
                    } else {
                        text(c, s.glyph, x, y - dy, r * 0.62f, Color.rgb(marks ? 110 : 150, marks ? 110 : 150, marks ? 110 : 150));
                    }
                    float mr = r * 0.42f;
                    if (df != null) mark(c, x - r * 0.6f, y + r * 0.74f, mr, false, fnEmoji(df));
                    if (lf != null) mark(c, x + r * 0.6f, y + r * 0.74f, mr, true, fnEmoji(lf));
                }
                c.restore();
            }

            @Override public boolean onTouchEvent(MotionEvent e) {
                if (e.getAction() != MotionEvent.ACTION_UP) return true;
                float sc = getWidth() / 1000f;
                float x = e.getX() / sc, y = e.getY() / sc;
                for (Sl s : slotsOf(tab)) {
                    float dx = x - s.x, dy = y - s.y;
                    float r = s.r * 1.15f;
                    if (dx * dx + dy * dy > r * r) continue;
                    if (tab == 0) {
                        pending = null;
                        edit(s.sig);
                    } else if (pending != null) {
                        prefs.edit().putString("slot_" + s.id, pending).apply();
                        String sig = pending;
                        pending = null;
                        edit(sig);
                    } else if (s.sig != null) {
                        edit(s.sig);
                    } else {
                        current = null;
                        panel.removeAllViews();
                        status.setText("Эта кнопка ещё не привязана: нажмите её на пульте.");
                        return true;
                    }
                    refreshStatus();
                    performClick();
                    return true;
                }
                return true;
            }

            @Override public boolean performClick() { return super.performClick(); }
        }
    }
}
