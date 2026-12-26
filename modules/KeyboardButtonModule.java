package im.manus.plugins;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.util.DisplayMetrics;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Toast;
import im.manus.universalhost.IPlugin;
import im.manus.universalhost.ISettingsProvider;
import im.manus.universalhost.SettingItem;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * KeyboardButton — помощник для сторонней клавиатуры (Gboard, в том числе пропатченного): одна маленькая
 * полупрозрачная кнопка поверх экрана.
 *
 *  - короткое нажатие — последняя выбранная функция; картинка кнопки показывает, какая это функция;
 *  - долгое нажатие — круговое меню значков без подписей вокруг кнопки: голосовой ввод, клавиатура,
 *    буфер обмена, переводчик, выбор клавиатуры (выбор — касанием значка, касание в стороне закрывает меню);
 *  - перетаскивание кнопки — положение запоминается.
 *
 * Как это работает: «клавиатура» скрывает/показывает любую экранную клавиатуру через
 * AccessibilityService.getSoftKeyboardController(); «голосовой ввод» идёт без клавиатуры, через распознавание
 * речи Android (SpeechRecognizer, по возможности офлайн); «выбор клавиатуры» открывает системное окно выбора
 * способа ввода; остальные функции нажимают соответствующий значок в окне клавиатуры (по подписи значка
 * для доступности — «Голосовой ввод», «Буфер обмена», «Перевод» и т.п.). Подписи зависят от языка и версии
 * Gboard, поэтому в настройках есть «Какие значки видит модуль».
 *
 * При остановке модуля режим показа клавиатуры возвращается в «авто», чтобы клавиатура не осталась скрытой.
 *
 * Микрофон для голосового ввода: если выбрана Bluetooth-гарнитура, перед нажатием значка голосового ввода
 * включается её микрофон, как при звонке (Android 12+: setCommunicationDevice, раньше — Bluetooth SCO).
 * Микрофон отпускается, когда клавиатура закрывается, при другой функции кнопки или по таймеру.
 */
public class KeyboardButtonModule implements IPlugin, ISettingsProvider {

    private static final String PREFS = "module_KeyboardButton";          // настройки, которые пишет хост
    private static final String STATE = "keyboard_button_state";          // положение кнопки и последняя функция

    private static final int F_VOICE = 0;
    private static final int F_KEYBOARD = 1;
    private static final int F_CLIPBOARD = 2;
    private static final int F_TRANSLATE = 3;
    private static final int F_PICKER = 4;
    private static final int F_KEYS = 5;
    private static final int FUNCTIONS = 6;
    private static final String DEF_KEYS = "⌫;⌫ слово;Enter;Пробел;.;,;?";

    private static final long LONG_PRESS_MS = 450L;
    private static final long VISIBILITY_DEBOUNCE_MS = 200L;
    private static final int MAX_ATTEMPTS = 8;
    private static final int MAX_NODES = 5000;          // потолок обхода дерева (веб-страницы очень глубокие и большие)
    private static final long EVENT_HINT_MS = 4000L;    // сколько доверяем событию «фокус в поле ввода»

    // подписи значков (в нижнем регистре, часть слова); Gboard на разных языках и в разных версиях называет их по-разному
    private static final String[] CLIPBOARD_KEYS = {"буфер", "clipboard"};
    private static final String[] TRANSLATE_KEYS = {"перевод", "перевест", "перекла", "translat"};

    private AccessibilityService svc;
    private Handler main;
    private SharedPreferences sp;
    private SharedPreferences st;
    private WindowManager wm;
    private FloatButton button;
    private WindowManager.LayoutParams buttonLp;
    private Ring ring;
    private boolean buttonShown;
    private boolean active;

    private int sizeDp = 52;
    private int alphaPercent = 55;
    private boolean onlyWhenInput;
    private boolean haptic = true;
    private long menuTimeoutMs = 6000L;
    private int last = F_KEYBOARD;
    private int sizePx;
    private long inputEventAt;
    private int evTotal, evInput;           // счётчики для проверки «Что видит модуль в поле ввода»
    private String infoProblem;             // что было не так с конфигурацией службы при запуске (null — всё в порядке)
    private boolean capsBroken;             // возможности службы = 0: модулем не чинится, нужен свежий APK хоста

    // Bluetooth-микрофон для голосового ввода (гарнитура по профилю звонков, HFP/SCO)
    private static final long BT_POLL_MS = 150L;
    private static final long BT_CONNECT_MS = 4000L;
    private boolean btMic;                  // включать Bluetooth-микрофон перед голосовым вводом
    private String btName = "";             // часть имени гарнитуры; пусто — любая
    private long btTimeoutMs;               // наибольшая длина диктовки, потом микрофон отпускается
    private boolean btActive;               // модуль сейчас держит Bluetooth-микрофон
    private int btSavedMode = AudioManager.MODE_NORMAL;

    private SpeechRecognizer recognizer;
    private boolean listening;              // идёт диктовка (или ждём микрофон гарнитуры)
    private String voiceLang = "ru-RU";
    private final List<String> engines = new ArrayList<String>();   // "device", компонент службы или "" (системная)
    private final StringBuilder voiceErrors = new StringBuilder();
    private boolean stopRequested;
    private boolean kbManual, kbSeen;       // клавиатура только по кнопке
    private int panelAlpha = 75;
    private String trLang = "en";
    private View panel;
    private WindowManager.LayoutParams panelLp;

    // ---------------------------------------------------------------- IPlugin

    @Override public String getName() { return "KeyboardButton"; }
    @Override public int getVersion() { return 14; }
    @Override public String getDescription() {
        return "Кнопка для Gboard: клавиатура, голосовой ввод, буфер обмена, переводчик, выбор клавиатуры";
    }
    @Override public String getIconName() { return "ic_launcher"; }

    @Override
    public void init(Context context) {
        stop();
        if (!(context instanceof AccessibilityService)) return;
        svc = (AccessibilityService) context;
        main = new Handler(Looper.getMainLooper());
        sp = svc.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        st = svc.getSharedPreferences(STATE, Context.MODE_PRIVATE);
        wm = (WindowManager) svc.getSystemService(Context.WINDOW_SERVICE);
        loadConfig();
        last = clamp(st.getInt("last", F_KEYBOARD), 0, FUNCTIONS - 1);
        active = true;
        repairServiceInfo();
        try {
            svc.getSoftKeyboardController().setShowMode(kbManual ? AccessibilityService.SHOW_MODE_HIDDEN : AccessibilityService.SHOW_MODE_AUTO);
            sizePx = dp(sizeDp);
            if (!onlyWhenInput) showButton(); else updateVisibility();
            main.postDelayed(raiseTask, 2000L);       // другие модули добавляют окна позже и могут оказаться поверх
        } catch (Throwable t) {
            toast("KeyboardButton: не удалось запуститься: " + t);
            stop();
        }
    }

    @Override
    public void stop() {
        cancelDictation();
        releaseBtMic();
        active = false;
        if (main != null) main.removeCallbacksAndMessages(null);
        if (svc != null) {
            try { svc.getSoftKeyboardController().setShowMode(AccessibilityService.SHOW_MODE_AUTO); } catch (Throwable ignored) { }
        }
        closePanel();
        dismissRing();
        hideButton();
        svc = null;
    }

    /** execute() — выполнить последнюю выбранную функцию, как короткое нажатие. */
    @Override
    public Object execute(Map<String, ?> data) {
        if (active) runFunction(last);
        return null;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event, AccessibilityService service) {
        if (!active || event == null) return;
        evTotal++;
        if (!onlyWhenInput && !kbManual) return;
        int t = event.getEventType();
        if (t == AccessibilityEvent.TYPE_VIEW_FOCUSED || t == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED
                || t == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
            try {
                AccessibilityNodeInfo src = event.getSource();      // само событие надёжнее поиска по дереву (особенно в WebView)
                if (src != null && src.isFocused() && isInputNode(src)) { inputEventAt = SystemClock.uptimeMillis(); evInput++; }
            } catch (Throwable ignored) { }
        }
        if (t == AccessibilityEvent.TYPE_WINDOWS_CHANGED || t == AccessibilityEvent.TYPE_VIEW_FOCUSED
                || t == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                || t == AccessibilityEvent.TYPE_VIEW_CLICKED
                || t == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED) {
            main.removeCallbacks(visibilityTask);
            main.postDelayed(visibilityTask, VISIBILITY_DEBOUNCE_MS);
            main.postDelayed(visibilityTask, 800L);                 // клавиатура появляется позже события — проверяем ещё раз
            if (SystemClock.uptimeMillis() - inputEventAt < EVENT_HINT_MS) main.postDelayed(visibilityTask, EVENT_HINT_MS + 200L);
        }
    }

    private final Runnable visibilityTask = new Runnable() {
        @Override public void run() { if (active) updateVisibility(); }
    };

    private final Runnable raiseTask = new Runnable() {
        @Override public void run() {
            if (!active || !buttonShown) return;
            hideButton();
            showButton();
        }
    };

    // ---------------------------------------------------------------- настройки (экран в хосте)

    private static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }

    private int dp(int v) { return (int) (v * svc.getResources().getDisplayMetrics().density + 0.5f); }

    private void loadConfig() {
        sizeDp = clamp(sp.getInt("button_size", 52), 32, 96);
        alphaPercent = clamp(sp.getInt("button_alpha", 55), 20, 100);
        onlyWhenInput = sp.getInt("visibility", 0) == 1;
        haptic = sp.getBoolean("haptic", true);
        kbManual = sp.getBoolean("kb_manual", false);
        panelAlpha = clamp(sp.getInt("panel_alpha", 75), 30, 100);
        trLang = sp.getString("tr_lang", "en").trim();
        menuTimeoutMs = clamp(sp.getInt("menu_timeout", 6), 2, 15) * 1000L;
        btMic = sp.getInt("voice_mic", 0) == 1;
        btName = sp.getString("bt_mic_name", "");
        if (btName == null) btName = "";
        btName = btName.trim().toLowerCase();
        voiceLang = sp.getString("voice_lang", "ru-RU");
        voiceLang = voiceLang == null || voiceLang.trim().length() == 0 ? "ru-RU" : voiceLang.trim();
        btTimeoutMs = clamp(sp.getInt("bt_mic_timeout", 90), 15, 600) * 1000L;
    }

    /**
     * Конфигурация службы (какие события присылать, можно ли читать окна) задана в accessibility_config.xml,
     * но на устройстве она может оказаться битой: например, другой код хоста переписывает serviceInfo
     * (перехват движений геймпада на Android 14+) и затирает типы событий или флаг окон — тогда служба жива,
     * кнопка рисуется, а событий и окон приходит ноль. Проверяем и чиним прямо из модуля.
     */
    private void repairServiceInfo() {
        try {
            AccessibilityServiceInfo info = svc.getServiceInfo();
            if (info == null) { infoProblem = "serviceInfo отсутствует"; return; }
            int needFlags = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                    | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                    | AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
            int needCaps = AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT
                    | AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES
                    | AccessibilityServiceInfo.CAPABILITY_CAN_REQUEST_FILTER_KEY_EVENTS;
            StringBuilder bad = new StringBuilder();
            if (info.eventTypes != AccessibilityEvent.TYPES_ALL_MASK) bad.append("типы событий=").append(info.eventTypes).append("; ");
            if ((info.flags & needFlags) != needFlags) bad.append("флаги=").append(info.flags).append("; ");
            if ((info.getCapabilities() & needCaps) != needCaps) bad.append("возможности=").append(info.getCapabilities()).append("; ");
            capsBroken = (info.getCapabilities() & AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT) == 0;
            if (bad.length() == 0) { infoProblem = null; return; }
            info.eventTypes = AccessibilityEvent.TYPES_ALL_MASK;
            info.flags |= needFlags;
            setCapabilities(info, info.getCapabilities() | needCaps);
            svc.setServiceInfo(info);
            infoProblem = bad.toString().trim();
        } catch (Throwable t) {
            infoProblem = "ошибка проверки конфигурации: " + t;
        }
    }

    /** setCapabilities в SDK, которым собирает CI, ещё нет (появился в API 33) — ставим рефлексией: метод или поле. */
    private static void setCapabilities(AccessibilityServiceInfo info, int caps) {
        try {
            AccessibilityServiceInfo.class.getMethod("setCapabilities", int.class).invoke(info, Integer.valueOf(caps));
            return;
        } catch (Throwable ignored) { }
        for (String name : new String[]{"capabilities", "mCapabilities"}) {
            try {
                java.lang.reflect.Field f = AccessibilityServiceInfo.class.getDeclaredField(name);
                f.setAccessible(true);
                f.setInt(info, caps);
                return;
            } catch (Throwable ignored) { }
        }
    }

    /**
     * Что реально стоит на телефоне: дата обновления APK хоста и конфиг службы доступности из самого APK.
     * Если APK свежий, а конфига с canRetrieveWindowContent в нём нет — APK собран не из текущего репозитория;
     * если конфиг есть, а возможности всё равно 0 — систему надо заставить перечитать манифест (службу перевключить).
     */
    private String hostApkText() {
        StringBuilder sb = new StringBuilder("APK хоста: ");
        try {
            android.content.pm.PackageInfo pi = svc.getPackageManager().getPackageInfo(svc.getPackageName(), 0);
            sb.append("обновлён ").append(new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT)
                    .format(new java.util.Date(pi.lastUpdateTime))).append("; ");
            android.content.ComponentName cn = new android.content.ComponentName(svc.getPackageName(), svc.getClass().getName());
            android.content.pm.ServiceInfo si = svc.getPackageManager()
                    .getServiceInfo(cn, android.content.pm.PackageManager.GET_META_DATA);
            int res = si.metaData != null ? si.metaData.getInt("android.accessibilityservice") : 0;
            if (res == 0) { sb.append("конфига службы в манифесте нет"); return sb.toString(); }
            android.content.res.XmlResourceParser x = svc.getResources().getXml(res);
            int ev = x.getEventType();
            String ns = "http://schemas.android.com/apk/res/android";
            for (int step = 0; ev != android.content.res.XmlResourceParser.END_DOCUMENT && step < 100; step++) {
                if (ev == android.content.res.XmlResourceParser.START_TAG) {
                    sb.append("конфиг: типы=").append(x.getAttributeValue(ns, "accessibilityEventTypes"))
                            .append(", флаги=").append(x.getAttributeValue(ns, "accessibilityFlags"))
                            .append(", окна=").append(x.getAttributeValue(ns, "canRetrieveWindowContent"))
                            .append(", жесты=").append(x.getAttributeValue(ns, "canPerformGestures"));
                    break;
                }
                ev = x.next();       // v7 забывал next() — парсер стоял на месте и вешал главный поток намертво
            }
        } catch (Throwable t) {
            sb.append("ошибка чтения: ").append(t);
        }
        return sb.toString();
    }

    private String serviceInfoText() {
        try {
            AccessibilityServiceInfo info = svc.getServiceInfo();
            if (info == null) return "служба: конфигурации нет";
            return "служба: типы событий=" + info.eventTypes + ", флаги=" + info.flags
                    + ", возможности=" + info.getCapabilities();
        } catch (Throwable t) {
            return "служба: ошибка чтения конфигурации: " + t;
        }
    }

    @Override
    public List<SettingItem> getSettingsSchema() {
        List<SettingItem> l = new ArrayList<SettingItem>();
        l.add(SettingItem.section("🔘 Кнопка"));
        l.add(SettingItem.slider("button_size", "📏 Размер кнопки", "dp", 32, 96, 4, 52));
        l.add(SettingItem.slider("button_alpha", "🌫 Непрозрачность кнопки", "%", 20, 100, 5, 55));
        l.add(SettingItem.choice("visibility", "👁 Когда показывать", "",
                Arrays.asList("Всегда", "Как клавиатура: только когда поле ввода активно"), 0));
        l.add(SettingItem.toggle("haptic", "📳 Виброотклик", "При долгом нажатии", true));
        l.add(SettingItem.slider("menu_timeout", "⏱ Автозакрытие меню, сек", "", 2, 15, 1, 6));
        l.add(SettingItem.toggle("kb_manual", "⌨ Клавиатура только по кнопке", "Сама не открывается при касании поля; открывается значком клавиатуры в круговом меню", false));
        l.add(SettingItem.text("keys", "🔘 Свои кнопки (через ;)", "⌫, ⌫ слово, Enter, Пробел, Очистить; другое вставляется как текст", DEF_KEYS));
        l.add(SettingItem.slider("panel_alpha", "🌫 Непрозрачность окон буфера и перевода", "%", 30, 100, 5, 75));
        l.add(SettingItem.text("tr_lang", "🔤 Переводить на", "en, uk, de…; текст на этом языке переводится на ru", "en"));
        l.add(SettingItem.section("🎙 Микрофон для голосового ввода"));
        l.add(SettingItem.text("voice_lang", "🌐 Язык диктовки", "Например ru-RU, uk-UA, en-US", "ru-RU"));
        l.add(SettingItem.choice("voice_mic", "🎙 Микрофон", "Bluetooth: перед голосовым вводом включается микрофон гарнитуры (как при звонке)",
                Arrays.asList("Обычный (телефона)", "Bluetooth-гарнитура"), 0));
        l.add(SettingItem.text("bt_mic_name", "🏷 Имя гарнитуры", "Часть имени из списка Bluetooth; пусто — любая подключённая", ""));
        l.add(SettingItem.slider("bt_mic_timeout", "⏱ Держать микрофон не дольше, сек", "Отпускается после диктовки, но не позже этого срока", 15, 600, 15, 90));
        l.add(SettingItem.action("bt_mic_test", "🔍 Какие гарнитуры видит модуль", "Список микрофонов для звонков и какой из них выбран"));
        l.add(SettingItem.section("🧪 Проверка"));
        l.add(SettingItem.action("diag", "🔍 Какие значки видит модуль", "Подписи кнопок в окне клавиатуры; открой клавиатуру и нажми"));
        l.add(SettingItem.action("diag_input", "🔎 Что видит модуль в поле ввода", "Нажми, открой браузер и поставь курсор в поле; через 8 секунд отчёт появится и скопируется в буфер"));
        l.add(SettingItem.action("reset_pos", "↩ Вернуть кнопку на место", ""));
        return l;
    }

    @Override
    public void onSettingChanged(String key) {
        if (svc == null || !active) return;
        if ("diag".equals(key)) { toast(diagText()); return; }
        if ("bt_mic_test".equals(key)) { String r = btDiagText(); copyToClipboard(r); toast(r + "\n(скопировано в буфер обмена)"); return; }
        if ("diag_input".equals(key)) {
            toast("KeyboardButton: открой браузер и поставь курсор в поле ввода — проверю через 8 секунд");
            main.postDelayed(new Runnable() {
                @Override public void run() {
                    if (!active || svc == null) return;
                    String report = inputDiagText();
                    copyToClipboard(report);
                    toast(report + "\n(скопировано в буфер обмена)");
                }
            }, 8000L);
            return;
        }
        if ("reset_pos".equals(key)) {
            st.edit().remove("posX").remove("posY").apply();
            hideButton();
            if (!onlyWhenInput || inputActive()) showButton();
            return;
        }
        Context c = svc;       // размер, прозрачность, режим показа — проще перезапустить
        stop();
        init(c);
    }

    @Override
    public Bitmap createIcon(int size) {
        Bitmap b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.WHITE);
        p.setStyle(Paint.Style.STROKE);       // клавиатура в кружке: у другого модуля значок — просто клавиатура
        p.setStrokeWidth(Math.max(1.5f, size * 0.06f));
        c.drawCircle(size / 2f, size / 2f, size * 0.45f, p);
        Icons.draw(c, F_KEYBOARD, size / 2f, size / 2f, size * 0.52f, Color.WHITE, p);
        return b;
    }

    // ---------------------------------------------------------------- служебное

    private void toast(final String text) {
        if (main == null || svc == null) return;
        final Context c = svc;
        main.post(new Runnable() {
            @Override public void run() {
                try { im.manus.universalhost.HostToast.show(c, text, Toast.LENGTH_LONG); } catch (Throwable ignored) { }
            }
        });
    }

    private void showButton() {
        if (buttonShown || svc == null) return;
        button = new FloatButton(svc);
        DisplayMetrics dm = svc.getResources().getDisplayMetrics();
        int defX = dm.widthPixels - sizePx - dp(8);
        int defY = (int) (dm.heightPixels * 0.55f);
        buttonLp = new WindowManager.LayoutParams(sizePx, sizePx,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        buttonLp.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
        buttonLp.x = clamp(st.getInt("posX", defX), 0, Math.max(0, dm.widthPixels - sizePx));
        buttonLp.y = clamp(st.getInt("posY", defY), 0, Math.max(0, dm.heightPixels - sizePx));
        try {
            wm.addView(button, buttonLp);
            buttonShown = true;
        } catch (Throwable t) {
            button = null;
            toast("KeyboardButton: не удалось показать кнопку: " + t);
        }
    }

    private void hideButton() {
        if (button != null && wm != null) {
            try { wm.removeView(button); } catch (Throwable ignored) { }
        }
        button = null;
        buttonShown = false;
    }

    private void savePosition() {
        if (buttonLp == null) return;
        st.edit().putInt("posX", buttonLp.x).putInt("posY", buttonLp.y).apply();
    }

    private void updateVisibility() {
        if (kbManual && svc.getSoftKeyboardController().getShowMode() == AccessibilityService.SHOW_MODE_AUTO) {
            if (imeVisible()) kbSeen = true;
            else if (kbSeen) { kbSeen = false; svc.getSoftKeyboardController().setShowMode(AccessibilityService.SHOW_MODE_HIDDEN); }
        }
        boolean want = !onlyWhenInput || inputActive();
        if (want && !buttonShown) {
            showButton();
        } else if (!want && buttonShown) {
            dismissRing();
            hideButton();
        }
    }

    private void buzz(View v) {
        if (haptic && v != null) v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
    }

    // ---------------------------------------------------------------- клавиатура и её окно

    private boolean imeVisible() {
        try {
            for (AccessibilityWindowInfo w : svc.getWindows()) {
                if (w.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD) return true;
            }
        } catch (Throwable ignored) { }
        return false;
    }

    private boolean inputActive() {
        if (imeVisible()) return true;
        if (SystemClock.uptimeMillis() - inputEventAt < EVENT_HINT_MS) return true;
        return findInputField(true) != null;
    }

    /** Узел — поле ввода? В WebView у веб-полей бывает не isEditable, а класс EditText или inputType. */
    private boolean isInputNode(AccessibilityNodeInfo n) {
        try {
            if (n.isEditable()) return true;
            CharSequence cn = n.getClassName();
            if (cn != null && cn.toString().contains("EditText")) return true;
            return n.getInputType() != 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Обход в ширину без рекурсии и без ограничения глубины (у веб-страниц она больше 40). */
    private AccessibilityNodeInfo findInput(AccessibilityNodeInfo root, boolean focusedOnly) {
        if (root == null) return null;
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<AccessibilityNodeInfo>();
        q.add(root);
        AccessibilityNodeInfo firstVisible = null;
        int seen = 0;
        while (!q.isEmpty() && seen < MAX_NODES) {
            AccessibilityNodeInfo n = q.poll();
            seen++;
            if (isInputNode(n)) {
                if (n.isFocused()) return n;
                if (!focusedOnly && firstVisible == null && n.isVisibleToUser()) firstVisible = n;
            }
            int c = n.getChildCount();
            for (int i = 0; i < c; i++) {
                AccessibilityNodeInfo ch = n.getChild(i);
                if (ch != null) q.add(ch);
            }
        }
        return firstVisible;
    }

    /** Поле ввода: сначала активное окно, потом остальные окна приложений. focusedOnly — только сфокусированное. */
    private AccessibilityNodeInfo findInputField(boolean focusedOnly) {
        try {
            AccessibilityNodeInfo root = svc.getRootInActiveWindow();
            if (root != null) {
                AccessibilityNodeInfo f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                if (f != null && !isInputNode(f)) f = null;     // WebView без активного поля тоже «в фокусе»
                if (f == null) f = findInput(root, focusedOnly);
                if (f != null) return f;
            }
            for (AccessibilityWindowInfo w : svc.getWindows()) {
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                AccessibilityNodeInfo wr = w.getRoot();
                if (wr == null) continue;
                AccessibilityNodeInfo f = wr.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                if (f != null && !isInputNode(f)) f = null;
                if (f == null) f = findInput(wr, focusedOnly);
                if (f != null) return f;
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private AccessibilityNodeInfo imeRoot() {
        try {
            for (AccessibilityWindowInfo w : svc.getWindows()) {
                if (w.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD) return w.getRoot();
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private boolean matches(AccessibilityNodeInfo n, String[] keys) {
        CharSequence d = n.getContentDescription();
        CharSequence t = n.getText();
        String s = ((d == null ? "" : d.toString()) + " " + (t == null ? "" : t.toString())).toLowerCase(Locale.ROOT);
        for (String k : keys) if (s.contains(k)) return true;
        return false;
    }

    private AccessibilityNodeInfo find(AccessibilityNodeInfo node, String[] keys, int depth) {
        if (node == null || depth > 40) return null;
        if (node.isVisibleToUser() && matches(node, keys)) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo r = find(node.getChild(i), keys, depth + 1);
            if (r != null) return r;
        }
        return null;
    }

    private boolean clickNode(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo n = node;
        for (int i = 0; i < 4 && n != null; i++) {
            if (n.isClickable() && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
            n = n.getParent();
        }
        return false;
    }

    private boolean clickImeNode(String[] keys) {
        AccessibilityNodeInfo root = imeRoot();
        if (root == null) return false;
        AccessibilityNodeInfo node = find(root, keys, 0);
        return node != null && clickNode(node);
    }

    /** Настоящее касание по центру узла: ACTION_CLICK на EditText/веб-поле часто не открывает клавиатуру. */
    private void tapNode(AccessibilityNodeInfo node) {
        try {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            if (r.isEmpty()) return;
            Path p = new Path();
            p.moveTo(r.exactCenterX(), r.exactCenterY());
            GestureDescription g = new GestureDescription.Builder()
                    .addStroke(new GestureDescription.StrokeDescription(p, 0L, 50L)).build();
            svc.dispatchGesture(g, null, null);
        } catch (Throwable ignored) { }
    }

    /** Показывает клавиатуру: фокус на поле (сфокусированное или первое видимое), клик, а если не помогло — тап. */
    private boolean focusInputField() {
        try {
            AccessibilityNodeInfo field = findInputField(true);
            if (field == null) field = findInputField(false);
            if (field == null) return false;
            final AccessibilityNodeInfo f = field;
            f.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            f.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            main.postDelayed(new Runnable() {
                @Override public void run() {
                    if (active && !imeVisible()) tapNode(f);
                }
            }, 250L);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private void ensureKeyboardShown() {
        AccessibilityService.SoftKeyboardController c = svc.getSoftKeyboardController();
        if (c.getShowMode() == AccessibilityService.SHOW_MODE_HIDDEN) c.setShowMode(AccessibilityService.SHOW_MODE_AUTO);
        if (!imeVisible() && !focusInputField()) toast("KeyboardButton: нет поля ввода, где можно открыть клавиатуру");
    }

    private void toggleKeyboard() {
        AccessibilityService.SoftKeyboardController c = svc.getSoftKeyboardController();
        if (c.getShowMode() == AccessibilityService.SHOW_MODE_HIDDEN) {
            c.setShowMode(AccessibilityService.SHOW_MODE_AUTO);
            main.postDelayed(new Runnable() {
                @Override public void run() {
                    if (active && !imeVisible() && !focusInputField()) toast("KeyboardButton: нет поля ввода, где можно открыть клавиатуру");
                }
            }, 250L);
        } else if (imeVisible()) {
            c.setShowMode(AccessibilityService.SHOW_MODE_HIDDEN);
        } else if (!focusInputField()) {
            toast("KeyboardButton: нет поля ввода, где можно открыть клавиатуру");
        }
    }

    /** Системное окно выбора клавиатуры (способа ввода). */
    private void showPicker() {
        try {
            ((InputMethodManager) svc.getSystemService(Context.INPUT_METHOD_SERVICE)).showInputMethodPicker();
        } catch (Throwable t) {
            toast("KeyboardButton: не удалось открыть выбор клавиатуры: " + t);
        }
    }

    private void imeAction(final String[] keys, final String what) {
        if (imeVisible() && clickImeNode(keys)) return;
        ensureKeyboardShown();
        pollClick(keys, what, 0);
    }

    private void pollClick(final String[] keys, final String what, final int attempt) {
        main.postDelayed(new Runnable() {
            @Override public void run() {
                if (!active) return;
                if (clickImeNode(keys)) return;
                if (attempt >= MAX_ATTEMPTS) {
                    toast("KeyboardButton: в клавиатуре не нашёл значок «" + what
                            + "». Открой клавиатуру и нажми «Какие значки видит модуль» в настройках");
                } else {
                    pollClick(keys, what, attempt + 1);
                }
            }
        }, 300L);
    }

    private void runFunction(int f) {
        if (svc == null) return;
        if (f != F_VOICE) { cancelDictation(); releaseBtMic(); }
        last = f;
        st.edit().putInt("last", f).apply();
        if (button != null) button.invalidate();
        switch (f) {
            case F_VOICE: voiceInput(); break;
            case F_CLIPBOARD: openPanel(false); break;
            case F_TRANSLATE: openPanel(true); break;
            case F_PICKER: showPicker(); break;
            case F_KEYS: openKeys(); break;
            default: toggleKeyboard(); break;
        }
    }

    // ---------------------------------------------------------------- Bluetooth-микрофон

    /** Диктовка без клавиатуры. Повторное нажатие — закончить. */
    private void voiceInput() {
        if (listening) {
            stopRequested = true;
            if (recognizer != null) recognizer.stopListening();
            else { cancelDictation(); releaseBtMic(); }
            return;
        }
        if (svc.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            toast("KeyboardButton: разреши микрофон: Настройки → Приложения → Universal Host → Разрешения");
            return;
        }
        setListening(true);
        AudioManager am = audio();
        if (btMic && am != null) {
            String err = startBtMic(am);
            if (err == null) { waitBtMic(am, SystemClock.uptimeMillis()); return; }
            toast("KeyboardButton: " + err + " — диктую в обычный микрофон");
        }
        startEngines();
    }

    private void setListening(boolean on) {
        listening = on;
        if (button != null) button.invalidate();
    }

    private void destroyRecognizer() {
        SpeechRecognizer r = recognizer;
        recognizer = null;
        if (r != null) {
            try { r.cancel(); } catch (Throwable ignored) { }
            try { r.destroy(); } catch (Throwable ignored) { }
        }
    }

    private void cancelDictation() {
        destroyRecognizer();
        setListening(false);
    }

    /** Все распознаватели телефона: прошлый удачный, офлайн Android, службы Google, остальные. */
    private List<String> findEngines() {
        List<String> out = new ArrayList<String>();
        if (Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(svc)) out.add("device");
        int google = out.size();
        for (android.content.pm.ResolveInfo ri : svc.getPackageManager()
                .queryIntentServices(new android.content.Intent("android.speech.RecognitionService"), 0)) {
            String c = ri.serviceInfo.packageName + "/" + ri.serviceInfo.name;
            if (c.startsWith("com.google.")) out.add(google++, c); else out.add(c);
        }
        out.add("");
        String good = st.getString("recognizer", null);
        if (good != null && out.remove(good)) out.add(0, good);
        return out;
    }

    private void startEngines() {
        stopRequested = false;
        voiceErrors.setLength(0);
        engines.clear();
        engines.addAll(findEngines());
        listen(0);
    }

    private void listen(final int i) {
        if (!active || !listening) return;
        destroyRecognizer();
        if (i >= engines.size() || stopRequested) { endDictation("распознавание не удалось." + voiceErrors); return; }
        final String engine = engines.get(i);
        final String label = engine.equals("device") ? "офлайн Android" : engine.length() == 0 ? "системный" : engine.split("/")[0];
        try {
            if (engine.equals("device")) recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(svc);
            else if (engine.length() == 0) recognizer = SpeechRecognizer.createSpeechRecognizer(svc);
            else recognizer = SpeechRecognizer.createSpeechRecognizer(svc, android.content.ComponentName.unflattenFromString(engine));
            final SpeechRecognizer mine = recognizer;
            final android.content.Intent ask = new android.content.Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, voiceLang)
                    .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                    .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, svc.getPackageName());
            recognizer.setRecognitionListener(new RecognitionListener() {
                @Override public void onResults(Bundle results) {
                    if (mine != recognizer) return;
                    ArrayList<String> l = results == null ? null : results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    st.edit().putString("recognizer", engine).apply();
                    endDictation(null);
                    if (l != null && !l.isEmpty()) insertText(l.get(0));
                }
                @Override public void onError(int error) {
                    if (mine != recognizer) return;
                    if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                        endDictation("ничего не расслышал");
                        return;
                    }
                    voiceErrors.append('\n').append(label).append(": код ").append(error);
                    if (error == 13 && Build.VERSION.SDK_INT >= 33) {      // язык не скачан
                        mine.triggerModelDownload(ask);
                        recognizer = null;                                 // не уничтожаем, чтобы запрос дошёл
                        voiceErrors.append(" (запрошена загрузка языка)");
                    }
                    next(i + 1);
                }
                @Override public void onReadyForSpeech(Bundle params) { buzz(button); }
                @Override public void onBeginningOfSpeech() { }
                @Override public void onRmsChanged(float rms) { }
                @Override public void onBufferReceived(byte[] buffer) { }
                @Override public void onEndOfSpeech() { }
                @Override public void onPartialResults(Bundle partial) { }
                @Override public void onEvent(int type, Bundle params) { }
            });
            recognizer.startListening(ask);
        } catch (Throwable t) {
            voiceErrors.append('\n').append(label).append(": ").append(t);
            next(i + 1);
        }
    }

    private void next(final int i) {
        destroyRecognizer();
        main.postDelayed(new Runnable() {
            @Override public void run() { listen(i); }
        }, 150L);
    }

    private void endDictation(String problem) {
        cancelDictation();
        releaseBtMic();
        if (problem == null) return;
        if (!problem.startsWith("ничего")) { copyToClipboard("KeyboardButton: " + problem); problem += "\n(скопировано в буфер обмена)"; }
        toast("KeyboardButton: " + problem);
    }

    // ---------------------------------------------------------------- окна буфера и перевода (без клавиатуры)

    private void closePanel() {
        if (panel != null && wm != null) {
            try { wm.removeView(panel); } catch (Throwable ignored) { }
        }
        panel = null;
    }

    private android.widget.TextView row(android.widget.LinearLayout box, String text, final Runnable tap) {
        android.widget.TextView t = new android.widget.TextView(svc);
        t.setText(text);
        t.setTextColor(Color.WHITE);
        t.setTextSize(16f);
        t.setMaxLines(4);
        t.setPadding(dp(14), dp(10), dp(14), dp(10));
        if (tap != null) t.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { tap.run(); }
        });
        box.addView(t);
        return t;
    }

    /** Окно внизу, а если поле ввода в нижней половине экрана — вверху, чтобы не закрыть его. */
    private android.widget.LinearLayout openWindow(AccessibilityNodeInfo field, boolean focusable) {
        closePanel();
        android.widget.LinearLayout box = new android.widget.LinearLayout(svc);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        android.widget.ScrollView scroll = new android.widget.ScrollView(svc);
        scroll.addView(box);
        scroll.setBackgroundColor(Color.BLACK);
        scroll.setAlpha(panelAlpha / 100f);
        DisplayMetrics dm = svc.getResources().getDisplayMetrics();
        panelLp = new WindowManager.LayoutParams(-1, focusable ? dm.heightPixels * 2 / 5 : -2,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                focusable ? 0 : WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT);
        android.graphics.Rect at = new android.graphics.Rect();
        if (field != null) field.getBoundsInScreen(at);
        panelLp.gravity = at.centerY() > dm.heightPixels / 2 ? android.view.Gravity.TOP : android.view.Gravity.BOTTOM;
        panel = scroll;
        try { wm.addView(panel, panelLp); } catch (Throwable t) { panel = null; }
        return box;
    }

    /** Окно на миг берёт фокус: иначе Android не даёт прочитать буфер обмена. */
    private void openPanel(final boolean translate) {
        final AccessibilityNodeInfo field = findInputField(true);
        final android.widget.LinearLayout box = openWindow(field, true);
        final View mine = panel;
        if (mine == null) return;
        main.postDelayed(new Runnable() {
            @Override public void run() {
                if (panel != mine) return;
                String clip = readClip();
                panelLp.flags |= WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;    // фокус возвращается приложению
                try { wm.updateViewLayout(panel, panelLp); } catch (Throwable ignored) { }
                if (translate) {
                    row(box, "✕ Закрыть", new Runnable() { @Override public void run() { closePanel(); } });
                    fillTranslation(box, field, clip);
                } else fillClipboard(box);
            }
        }, 250L);
    }

    /** Второй круг вокруг кнопки: свои клавиши из настройки «Свои кнопки». */
    private void openKeys() {
        closePanel();
        List<String> keys = new ArrayList<String>();
        for (String k : sp.getString("keys", DEF_KEYS).split(";")) if (k.trim().length() > 0 && keys.size() < 10) keys.add(k.trim());
        if (keys.isEmpty()) { toast("KeyboardButton: список «Свои кнопки» пуст"); return; }
        showRing(keys);
    }

    private void keyGrid(android.widget.LinearLayout box, List<String> keys) {
        android.widget.LinearLayout line = null;
        for (int i = 0; i < keys.size(); i++) {
            if (i % 4 == 0) { line = new android.widget.LinearLayout(svc); box.addView(line); }
            final String k = keys.get(i);
            android.widget.Button btn = new android.widget.Button(svc);
            btn.setText(k);
            btn.setAllCaps(false);
            btn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { press(k); }
            });
            line.addView(btn, new android.widget.LinearLayout.LayoutParams(0, -2, 1f));
        }
    }

    private boolean selecting;              // «◀ ▶» расширяют выделение

    private void press(String key) {
        if (key.equals("✕")) { selecting = false; closePanel(); return; }
        AccessibilityNodeInfo f = findInputField(true);
        if (f == null) { toast("KeyboardButton: сначала поставь курсор в поле ввода"); return; }
        f.refresh();
        String k = key.toLowerCase();
        if (k.equals("вставить")) { f.performAction(AccessibilityNodeInfo.ACTION_PASTE); return; }
        if (k.equals("копировать")) { f.performAction(AccessibilityNodeInfo.ACTION_COPY); return; }
        if (k.equals("вырезать")) { f.performAction(AccessibilityNodeInfo.ACTION_CUT); return; }
        if (k.equals("выделять")) { selecting = !selecting; toast(selecting ? "Выделение включено" : "Выделение выключено"); return; }
        if (k.equals("enter") && Build.VERSION.SDK_INT >= 30
                && f.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId())) return;
        if (f.isPassword()) { toast("KeyboardButton: в поле пароля это не работает"); return; }
        CharSequence cur = f.getText();
        String t = cur == null || (Build.VERSION.SDK_INT >= 26 && f.isShowingHintText()) ? "" : cur.toString();
        int a = f.getTextSelectionStart(), b = f.getTextSelectionEnd();
        if (a < 0 || b < 0 || a > t.length() || b > t.length()) a = b = t.length();
        int from = Math.min(a, b), to = Math.max(a, b);
        if (k.equals("всё")) { select(f, 0, t.length()); return; }
        if (k.equals("◀") || k.equals("▶")) {
            int n = k.equals("◀") ? (b > 0 ? t.offsetByCodePoints(b, -1) : 0) : (b < t.length() ? t.offsetByCodePoints(b, 1) : b);
            select(f, selecting ? a : n, n);
            return;
        }
        String put = key;
        if (k.equals("enter")) put = "\n";
        else if (k.equals("пробел")) put = " ";
        else if (k.equals("очистить")) { put = ""; from = 0; to = t.length(); }
        else if (k.equals("⌫") || k.equals("удалить")) {
            put = "";
            if (from == to && from > 0) from = t.offsetByCodePoints(from, -1);
        } else if (k.equals("⌫ слово") || k.equals("удалить слово")) {
            put = "";
            while (from > 0 && Character.isWhitespace(t.charAt(from - 1))) from--;
            while (from > 0 && !Character.isWhitespace(t.charAt(from - 1))) from--;
        }
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, t.substring(0, from) + put + t.substring(to));
        if (f.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) select(f, from + put.length(), from + put.length());
    }

    private void select(AccessibilityNodeInfo f, int from, int to) {
        Bundle sel = new Bundle();
        sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, from);
        sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, to);
        f.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel);
    }

    /** Читает буфер и добавляет в историю модуля (скрытое, например пароли, не запоминается). */
    private String readClip() {
        try {
            ClipboardManager cm = (ClipboardManager) svc.getSystemService(Context.CLIPBOARD_SERVICE);
            ClipData d = cm.getPrimaryClip();
            if (d == null || d.getItemCount() == 0) return "";
            CharSequence c = d.getItemAt(0).coerceToText(svc);
            if (c == null || c.length() == 0) return "";
            android.os.PersistableBundle x = d.getDescription().getExtras();
            if (x != null && x.getBoolean("android.content.extra.IS_SENSITIVE")) return c.toString();
            List<String> h = history();
            h.remove(c.toString());
            h.add(0, c.toString());
            org.json.JSONArray a = new org.json.JSONArray();
            for (int i = 0; i < h.size() && i < 20; i++) a.put(h.get(i));
            st.edit().putString("clips", a.toString()).apply();
            return c.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private List<String> history() {
        return stored("clips");
    }

    private List<String> stored(String key) {
        List<String> h = new ArrayList<String>();
        try {
            org.json.JSONArray a = new org.json.JSONArray(st.getString(key, "[]"));
            for (int i = 0; i < a.length(); i++) h.add(a.getString(i));
        } catch (Throwable ignored) { }
        return h;
    }

    private void store(String key, List<String> list) {
        st.edit().putString(key, new org.json.JSONArray(list).toString()).apply();
    }

    private void fillClipboard(final android.widget.LinearLayout box) {
        box.removeAllViews();
        keyGrid(box, Arrays.asList("Всё", "Копировать", "Вырезать", "Вставить", "◀", "▶", "Выделять", "⌫", "✕"));
        final List<String> pins = stored("pins");
        List<String> all = new ArrayList<String>(pins);
        for (String c : history()) if (!pins.contains(c)) all.add(c);
        for (final String c : all) {
            android.widget.LinearLayout line = new android.widget.LinearLayout(svc);
            box.addView(line);
            android.widget.LinearLayout cell = new android.widget.LinearLayout(svc);
            line.addView(cell, new android.widget.LinearLayout.LayoutParams(0, -2, 1f));
            row(cell, c, new Runnable() {
                @Override public void run() { closePanel(); insertText(c); }
            });
            row(line, pins.contains(c) ? "📌" : "📍", new Runnable() {
                @Override public void run() {
                    if (!pins.remove(c)) pins.add(0, c);
                    store("pins", pins);
                    fillClipboard(box);
                }
            });
            row(line, "🗑", new Runnable() {
                @Override public void run() {
                    pins.remove(c);
                    store("pins", pins);
                    List<String> h = history();
                    h.remove(c);
                    store("clips", h);
                    fillClipboard(box);
                }
            });
        }
    }

    private void fillTranslation(final android.widget.LinearLayout box, final AccessibilityNodeInfo field, String clip) {
        String text = "";
        boolean whole = false;
        if (field != null && !field.isPassword() && field.getText() != null
                && !(Build.VERSION.SDK_INT >= 26 && field.isShowingHintText())) {
            String all = field.getText().toString();
            int a = field.getTextSelectionStart(), b = field.getTextSelectionEnd();
            if (a >= 0 && b >= 0 && a != b && Math.max(a, b) <= all.length()) text = all.substring(Math.min(a, b), Math.max(a, b));
            else { text = all; whole = all.length() > 0; }
        }
        if (text.length() == 0) text = clip;
        if (text.length() == 0) { row(box, "Нечего переводить: выдели или скопируй текст", null); return; }
        if (text.length() > 1500) text = text.substring(0, 1500);
        final String source = text;
        final boolean replaceAll = whole;
        final android.widget.TextView out = row(box, "Перевожу…", null);
        row(box, "↗ Открыть в Google Переводчике", new Runnable() {
            @Override public void run() {
                closePanel();
                try {
                    svc.startActivity(new android.content.Intent(android.content.Intent.ACTION_PROCESS_TEXT)
                            .setType("text/plain").setPackage("com.google.android.apps.translate")
                            .putExtra(android.content.Intent.EXTRA_PROCESS_TEXT, source)
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (Throwable t) {
                    toast("KeyboardButton: не удалось открыть Google Переводчик");
                }
            }
        });
        final View mine = panel;
        new Thread() {
            @Override public void run() {
                String done = null, problem = null;
                try {
                    done = translateAny(source, trLang);
                } catch (Throwable t) {
                    problem = "Не удалось перевести: Google и MyMemory не ответили (" + t.getClass().getSimpleName() + "). Можно открыть в Google Переводчике.";
                }
                final String result = done, error = problem;
                main.post(new Runnable() {
                    @Override public void run() {
                        if (panel != mine) return;
                        if (result == null) { out.setText(error); copyToClipboard(error); return; }
                        out.setText(result);
                        out.setMaxLines(100);
                        row(box, "📋 Копировать", new Runnable() {
                            @Override public void run() { copyToClipboard(result); closePanel(); }
                        });
                        row(box, "⤵ Вставить в поле", new Runnable() {
                            @Override public void run() {
                                closePanel();
                                if (replaceAll && field != null) {
                                    Bundle args = new Bundle();
                                    args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, result);
                                    if (field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return;
                                }
                                insertText(result);
                            }
                        });
                    }
                });
            }
        }.start();
    }

    /** Две точки Google, потом MyMemory. Если текст уже на языке перевода — переводим на ru. */
    private static String translateAny(String text, String to) throws Exception {
        try {
            String q = "&sl=auto&tl=" + enc(to) + "&q=" + enc(text);
            try {
                org.json.JSONArray j = new org.json.JSONArray(get("https://translate.googleapis.com/translate_a/single?client=gtx&dt=t" + q));
                if (!to.equals("ru") && j.optString(2).equals(to)) return translateAny(text, "ru");
                StringBuilder sb = new StringBuilder();
                org.json.JSONArray parts = j.getJSONArray(0);
                for (int i = 0; i < parts.length(); i++) sb.append(parts.getJSONArray(i).getString(0));
                return sb.toString();
            } catch (java.io.IOException blocked) {
                org.json.JSONArray j = new org.json.JSONArray(get("https://clients5.google.com/translate_a/t?client=dict-chrome-ex" + q)).getJSONArray(0);
                if (!to.equals("ru") && j.optString(1).equals(to)) return translateAny(text, "ru");
                return j.getString(0);
            }
        } catch (Exception google) {
            if (to.equals("en") && !text.matches("(?s).*\\p{IsCyrillic}.*")) to = "ru";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < text.length(); ) {                // MyMemory берёт не больше 500 байт за раз
                int end = Math.min(text.length(), i + 160);
                int space = text.lastIndexOf(' ', end);
                if (end < text.length() && space > i) end = space + 1;
                org.json.JSONObject j = new org.json.JSONObject(get("https://api.mymemory.translated.net/get?langpair="
                        + enc("Autodetect|" + to) + "&q=" + enc(text.substring(i, end))));
                if (j.optInt("responseStatus") != 200) throw new java.io.IOException("MyMemory");
                sb.append(j.getJSONObject("responseData").getString("translatedText")).append(' ');
                i = end;
            }
            return sb.toString().trim();
        }
    }

    private static String enc(String x) throws Exception {
        return java.net.URLEncoder.encode(x, "UTF-8");
    }

    private static String get(String url) throws java.io.IOException {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        try {
            java.util.Scanner in = new java.util.Scanner(c.getInputStream(), "UTF-8").useDelimiter("\\A");
            return in.hasNext() ? in.next() : "";
        } finally {
            c.disconnect();
        }
    }

    /** Вставляет текст в активное поле, не открывая клавиатуру; если поля нет — в буфер обмена. */
    private void insertText(String said) {
        AccessibilityNodeInfo f = findInputField(true);
        if (f != null && !f.isPassword()) {
            CharSequence cur = f.getText();
            String old = cur == null || (Build.VERSION.SDK_INT >= 26 && f.isShowingHintText()) ? "" : cur.toString();
            int a = f.getTextSelectionStart(), b = f.getTextSelectionEnd();
            if (a < 0 || b < 0 || a > old.length() || b > old.length()) a = b = old.length();
            String head = old.substring(0, Math.min(a, b));
            boolean space = head.length() > 0 && !Character.isWhitespace(head.charAt(head.length() - 1));
            String start = head + (space ? " " : "") + said;
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, start + old.substring(Math.max(a, b)));
            if (f.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                Bundle sel = new Bundle();
                sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start.length());
                sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, start.length());
                f.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel);
                return;
            }
        }
        copyToClipboard(said);
        if (f == null || !f.performAction(AccessibilityNodeInfo.ACTION_PASTE)) toast("KeyboardButton: скопировано в буфер: " + said);
    }

    private AudioManager audio() {
        return svc == null ? null : (AudioManager) svc.getSystemService(Context.AUDIO_SERVICE);
    }

    /** Android 12+: гарнитуры, через которые можно говорить (профиль звонков или LE Audio). */
    private List<AudioDeviceInfo> btHeadsets(AudioManager am) {
        List<AudioDeviceInfo> out = new ArrayList<AudioDeviceInfo>();
        if (Build.VERSION.SDK_INT < 31) return out;
        for (AudioDeviceInfo d : am.getAvailableCommunicationDevices()) {
            int t = d.getType();
            if (t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || t == AudioDeviceInfo.TYPE_BLE_HEADSET) out.add(d);
        }
        return out;
    }

    private AudioDeviceInfo pickHeadset(AudioManager am) {
        for (AudioDeviceInfo d : btHeadsets(am)) {
            String n = String.valueOf(d.getProductName()).toLowerCase();
            if (btName.length() == 0 || n.contains(btName)) return d;
        }
        return null;
    }

    /** Включает микрофон гарнитуры. null — получилось (или ждём подключения), иначе текст ошибки. */
    private String startBtMic(AudioManager am) {
        try {
            btSavedMode = am.getMode();
            if (Build.VERSION.SDK_INT >= 31) {
                AudioDeviceInfo d = pickHeadset(am);
                if (d == null) {
                    return btName.length() == 0 ? "Bluetooth-гарнитура с микрофоном не подключена"
                            : "не нашёл подключённую гарнитуру «" + btName + "»";
                }
                am.setMode(AudioManager.MODE_IN_COMMUNICATION);
                if (!am.setCommunicationDevice(d)) {
                    am.setMode(btSavedMode);
                    return "Android не дал включить микрофон «" + d.getProductName() + "»";
                }
            } else {
                if (!am.isBluetoothScoAvailableOffCall()) return "этот телефон не даёт включить микрофон гарнитуры вне звонка";
                am.setMode(AudioManager.MODE_IN_COMMUNICATION);
                am.startBluetoothSco();
                am.setBluetoothScoOn(true);
            }
        } catch (SecurityException e) {
            return "нет разрешения на управление звуком — нужен свежий APK хоста";
        } catch (Throwable t) {
            return "не удалось включить Bluetooth-микрофон: " + t;
        }
        btActive = true;
        return null;
    }

    @SuppressWarnings("deprecation")
    private boolean btMicReady(AudioManager am) {
        if (Build.VERSION.SDK_INT >= 31) {
            AudioDeviceInfo d = am.getCommunicationDevice();
            if (d == null) return false;
            int t = d.getType();
            return t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || t == AudioDeviceInfo.TYPE_BLE_HEADSET;
        }
        return am.isBluetoothScoOn();
    }

    private void waitBtMic(final AudioManager am, final long since) {
        if (!active || !btActive || !listening) return;
        if (btMicReady(am)) {
            startEngines();
            main.postDelayed(btWatch, btTimeoutMs);
            return;
        }
        if (SystemClock.uptimeMillis() - since > BT_CONNECT_MS) {
            releaseBtMic();
            toast("KeyboardButton: гарнитура не включила микрофон за " + (BT_CONNECT_MS / 1000) + " с — диктую в обычный микрофон");
            startEngines();
            return;
        }
        main.postDelayed(new Runnable() {
            @Override public void run() { waitBtMic(am, since); }
        }, BT_POLL_MS);
    }

    /** Страховка: микрофон гарнитуры не держится дольше заданного срока. */
    private final Runnable btWatch = new Runnable() {
        @Override public void run() {
            if (btActive) endDictation(null);
        }
    };

    @SuppressWarnings("deprecation")
    private void releaseBtMic() {
        if (!btActive) return;
        btActive = false;
        if (main != null) main.removeCallbacks(btWatch);
        AudioManager am = audio();
        if (am == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                am.clearCommunicationDevice();
            } else {
                am.setBluetoothScoOn(false);
                am.stopBluetoothSco();
            }
            am.setMode(btSavedMode);
        } catch (Throwable ignored) { }
    }

    private String btDiagText() {
        AudioManager am = audio();
        if (am == null) return "KeyboardButton: звук недоступен";
        StringBuilder sb = new StringBuilder("Микрофон для голосового ввода: ")
                .append(btMic ? "Bluetooth" : "обычный")
                .append(btName.length() > 0 ? ", имя «" + btName + "»" : "").append('\n');
        if (Build.VERSION.SDK_INT >= 31) {
            List<AudioDeviceInfo> l = btHeadsets(am);
            if (l.isEmpty()) sb.append("Гарнитур с микрофоном не видно (подключи по Bluetooth; нужна поддержка звонков)\n");
            for (AudioDeviceInfo d : l) {
                sb.append("• ").append(d.getProductName())
                        .append(d.getType() == AudioDeviceInfo.TYPE_BLE_HEADSET ? " (LE Audio)" : " (звонки, SCO)");
                if (btName.length() > 0 && String.valueOf(d.getProductName()).toLowerCase().contains(btName)) sb.append(" ← выбрана");
                sb.append('\n');
            }
            AudioDeviceInfo cur = am.getCommunicationDevice();
            sb.append("Сейчас для разговора: ").append(cur == null ? "—" : cur.getProductName() + " (тип " + cur.getType() + ")");
        } else {
            sb.append("Android ").append(Build.VERSION.RELEASE).append(": гарнитура выбирается системой (последняя подключённая)\n")
                    .append("Микрофон гарнитуры вне звонка: ").append(am.isBluetoothScoAvailableOffCall() ? "можно" : "нельзя");
        }
        if (btActive) sb.append("\nМодуль сейчас держит Bluetooth-микрофон");
        return sb.toString();
    }

    private String diagText() {
        AccessibilityNodeInfo root = imeRoot();
        if (root == null) return "KeyboardButton: окно клавиатуры не найдено — откройте клавиатуру и нажмите ещё раз";
        List<String> names = new ArrayList<String>();
        collectNames(root, names, 0);
        if (names.isEmpty()) return "KeyboardButton: в окне клавиатуры нет подписанных кнопок";
        StringBuilder sb = new StringBuilder("Значки клавиатуры (" + names.size() + "):\n");
        for (int i = 0; i < names.size() && i < 30; i++) sb.append(names.get(i)).append(i + 1 < names.size() ? " | " : "");
        return sb.toString();
    }

    private void copyToClipboard(String text) {
        try {
            ClipboardManager cm = (ClipboardManager) svc.getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("KeyboardButton", text));
        } catch (Throwable ignored) { }
    }

    /** Отчёт о том, что модуль видит в окне с полем ввода: окна, активный корень, узлы, поля, события. */
    private String inputDiagText() {
        StringBuilder sb = new StringBuilder("KeyboardButton v8, поле ввода:\n");
        try {
            repairServiceInfo();
            sb.append(serviceInfoText()).append('\n');
            sb.append(hostApkText()).append('\n');
            if (capsBroken) sb.append("возможности службы = 0: чтение окон запрещено системой. Это задаётся только в APK хоста (accessibility_config.xml) и модулем не чинится — нужен свежий app-debug.apk из CI, после установки службу доступности перевключить\n");
            else if (infoProblem != null) sb.append("конфигурация службы была сломана (").append(infoProblem)
                    .append(") — только что исправил, подожди 5 секунд и нажми проверку ещё раз\n");
            int app = 0, ime = 0, ovl = 0, other = 0;
            for (AccessibilityWindowInfo w : svc.getWindows()) {
                int t = w.getType();
                if (t == AccessibilityWindowInfo.TYPE_APPLICATION) app++;
                else if (t == AccessibilityWindowInfo.TYPE_INPUT_METHOD) ime++;
                else if (t == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) ovl++;
                else other++;
            }
            sb.append("окна: приложений ").append(app).append(", клавиатура ").append(ime)
                    .append(", оверлеи ").append(ovl).append(", другие ").append(other).append('\n');
            sb.append("события: всего ").append(evTotal).append(", из полей ввода ").append(evInput)
                    .append(", режим «только с полем» ").append(onlyWhenInput ? "да" : "нет").append('\n');
            AccessibilityNodeInfo root = svc.getRootInActiveWindow();
            if (root == null) { sb.append("активное окно: корня нет"); return sb.toString(); }
            sb.append("активное окно: ").append(root.getPackageName()).append('\n');
            AccessibilityNodeInfo fi = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            sb.append("FOCUS_INPUT: ").append(fi == null ? "нет" : "есть, " + fi.getClassName()).append('\n');
            ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<AccessibilityNodeInfo>();
            ArrayDeque<Integer> qd = new ArrayDeque<Integer>();
            q.add(root);
            qd.add(Integer.valueOf(0));
            int seen = 0, maxDepth = 0, inputs = 0, focused = 0, web = 0;
            String first = "";
            while (!q.isEmpty() && seen < 8000) {
                AccessibilityNodeInfo n = q.poll();
                int d = qd.poll().intValue();
                seen++;
                if (d > maxDepth) maxDepth = d;
                CharSequence cn = n.getClassName();
                if (cn != null && cn.toString().contains("WebView")) web++;
                if (isInputNode(n)) {
                    inputs++;
                    if (n.isFocused()) focused++;
                    if (first.length() == 0) {
                        first = cn + (n.isEditable() ? ", editable" : "") + (n.isFocused() ? ", в фокусе" : "")
                                + (n.isVisibleToUser() ? ", видим" : ", не видим") + ", глубина " + d;
                    }
                }
                int c = n.getChildCount();
                for (int i = 0; i < c; i++) {
                    AccessibilityNodeInfo ch = n.getChild(i);
                    if (ch != null) { q.add(ch); qd.add(Integer.valueOf(d + 1)); }
                }
            }
            sb.append("узлов ").append(seen).append(q.isEmpty() ? "" : "+ (обход оборван)")
                    .append(", глубина ").append(maxDepth).append(", WebView ").append(web).append('\n');
            sb.append("полей ввода ").append(inputs).append(", в фокусе ").append(focused);
            if (first.length() > 0) sb.append("\nпервое: ").append(first);
            sb.append("\nклавиатура видна: ").append(imeVisible() ? "да" : "нет");
        } catch (Throwable t) {
            sb.append("ошибка: ").append(t);
        }
        return sb.toString();
    }

    private void collectNames(AccessibilityNodeInfo node, List<String> out, int depth) {
        if (node == null || depth > 40 || out.size() >= 60) return;
        CharSequence d = node.getContentDescription();
        if (d != null && d.toString().trim().length() > 1 && node.isVisibleToUser()) out.add(d.toString().trim());
        for (int i = 0; i < node.getChildCount(); i++) collectNames(node.getChild(i), out, depth + 1);
    }

    // ---------------------------------------------------------------- кнопка

    private final class FloatButton extends View {
        private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int slop;
        private float downX, downY;
        private int startX, startY;
        private boolean dragging, longFired;

        private final Runnable longTask = new Runnable() {
            @Override public void run() {
                if (dragging) return;
                longFired = true;
                buzz(FloatButton.this);
                showRing(null);
            }
        };

        FloatButton(Context c) {
            super(c);
            slop = ViewConfiguration.get(c).getScaledTouchSlop();
            setAlpha(alphaPercent / 100f);        // вся кнопка вместе со значком полупрозрачная
        }

        @Override protected void onDraw(Canvas canvas) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            float border = Math.max(1.5f, sizePx * 0.025f);
            float r = Math.min(cx, cy) - border;
            bg.setStyle(Paint.Style.FILL);
            bg.setColor(listening ? Color.argb(230, 211, 47, 47) : Color.argb(200, 0, 0, 0));   // красная — слушаю
            canvas.drawCircle(cx, cy, r, bg);
            line.setStyle(Paint.Style.STROKE);
            line.setColor(Color.WHITE);
            line.setStrokeWidth(border);
            canvas.drawCircle(cx, cy, r, line);
            Icons.draw(canvas, last, cx, cy, r * 1.25f, Color.WHITE, line);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getRawX();
                    downY = e.getRawY();
                    startX = buttonLp.x;
                    startY = buttonLp.y;
                    dragging = false;
                    longFired = false;
                    postDelayed(longTask, LONG_PRESS_MS);
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = e.getRawX() - downX, dy = e.getRawY() - downY;
                    if (!dragging && !longFired && Math.hypot(dx, dy) > slop) {
                        dragging = true;
                        removeCallbacks(longTask);
                    }
                    if (dragging) {
                        DisplayMetrics dm = getResources().getDisplayMetrics();
                        buttonLp.x = clamp(startX + (int) dx, 0, Math.max(0, dm.widthPixels - sizePx));
                        buttonLp.y = clamp(startY + (int) dy, 0, Math.max(0, dm.heightPixels - sizePx));
                        try { wm.updateViewLayout(this, buttonLp); } catch (Throwable ignored) { }
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    removeCallbacks(longTask);
                    if (dragging) savePosition();
                    else if (!longFired) runFunction(last);
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    removeCallbacks(longTask);
                    return true;
                default:
                    return true;
            }
        }
    }

    // ---------------------------------------------------------------- круговое меню

    private final Runnable dismissRingTask = new Runnable() {
        @Override public void run() { dismissRing(); }
    };

    private void showRing(List<String> keys) {
        dismissRing();
        if (svc == null || buttonLp == null) return;
        ring = new Ring(svc, buttonLp.x + sizePx / 2f, buttonLp.y + sizePx / 2f, keys);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(-1, -1,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
        try {
            wm.addView(ring, lp);
            main.postDelayed(dismissRingTask, menuTimeoutMs);
        } catch (Throwable t) {
            ring = null;
        }
    }

    private void dismissRing() {
        if (main != null) main.removeCallbacks(dismissRingTask);
        if (ring != null && wm != null) {
            try { wm.removeView(ring); } catch (Throwable ignored) { }
        }
        ring = null;
    }

    private final class Ring extends View {
        private final float anchorX, anchorY;
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final List<String> keys;        // null — меню функций
        private final int count;
        private final float[] px, py;
        private float btn;
        private int pressed = -1;

        Ring(Context c, float anchorX, float anchorY, List<String> keys) {
            super(c);
            this.keys = keys;
            count = keys == null ? FUNCTIONS : keys.size();
            px = new float[count];
            py = new float[count];
            this.anchorX = anchorX;
            this.anchorY = anchorY;
            line.setStyle(Paint.Style.STROKE);
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            super.onSizeChanged(w, h, ow, oh);
            btn = Math.max(dp(24), sizePx * 0.55f);
            float radius = Math.max(sizePx * 0.5f + btn + dp(10), count * (2 * btn + dp(6)) / 6.283f);
            float extent = radius + btn + dp(4);
            float cx = Math.max(extent, Math.min(w - extent, anchorX));
            float cy = Math.max(extent, Math.min(h - extent, anchorY));
            for (int i = 0; i < count; i++) {
                double a = Math.toRadians(-90.0 + i * 360.0 / count);          // первая сверху, дальше по часовой
                px[i] = cx + (float) Math.cos(a) * radius;
                py[i] = cy + (float) Math.sin(a) * radius;
            }
        }

        @Override protected void onDraw(Canvas canvas) {
            canvas.drawColor(Color.argb(40, 0, 0, 0));
            for (int i = 0; i < count; i++) {
                boolean on = i == pressed;
                fill.setStyle(Paint.Style.FILL);
                fill.setColor(on ? Color.WHITE : Color.argb(215, 0, 0, 0));
                canvas.drawCircle(px[i], py[i], btn, fill);
                line.setStyle(Paint.Style.STROKE);
                line.setColor(on ? Color.BLACK : Color.WHITE);
                line.setStrokeWidth(keys == null && i == last ? dp(3) : dp(1));        // последняя выбранная функция обведена жирнее
                canvas.drawCircle(px[i], py[i], btn - dp(1), line);
                if (keys == null) {
                    Icons.draw(canvas, i, px[i], py[i], btn * 1.3f, on ? Color.BLACK : Color.WHITE, line);
                } else {
                    String k = keys.get(i);
                    fill.setColor(on ? Color.BLACK : Color.WHITE);
                    fill.setTextAlign(Paint.Align.CENTER);
                    fill.setTextSize(btn * 0.8f);
                    float wide = fill.measureText(k);
                    if (wide > btn * 1.7f) fill.setTextSize(btn * 0.8f * btn * 1.7f / wide);
                    canvas.drawText(k, px[i], py[i] - (fill.ascent() + fill.descent()) / 2f, fill);
                }
            }
        }

        private int hit(float x, float y) {
            int best = -1;
            float bestD = Float.MAX_VALUE;
            float r = btn + dp(8);
            for (int i = 0; i < count; i++) {
                float dx = x - px[i], dy = y - py[i], d = dx * dx + dy * dy;
                if (d <= r * r && d < bestD) { bestD = d; best = i; }
            }
            return best;
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                case MotionEvent.ACTION_MOVE: {
                    int h = hit(e.getX(), e.getY());
                    if (h != pressed) { pressed = h; invalidate(); }
                    return true;
                }
                case MotionEvent.ACTION_UP: {
                    int h = hit(e.getX(), e.getY());
                    if (keys != null && h >= 0) {       // клавиши: меню остаётся для повторных нажатий
                        pressed = -1;
                        invalidate();
                        main.removeCallbacks(dismissRingTask);
                        main.postDelayed(dismissRingTask, menuTimeoutMs);
                        press(keys.get(h));
                        return true;
                    }
                    dismissRing();
                    if (h >= 0) runFunction(h);
                    return true;
                }
                case MotionEvent.ACTION_CANCEL:
                    dismissRing();
                    return true;
                default:
                    return true;
            }
        }
    }

    // ---------------------------------------------------------------- значки (рисуются кодом, без ресурсов)

    private static final class Icons {
        /** Значок функции kind в центре (cx, cy) размером s; p — кисть, её параметры меняются. */
        static void draw(Canvas c, int kind, float cx, float cy, float s, int color, Paint p) {
            p.setColor(color);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(1.5f, s * 0.07f));
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            switch (kind) {
                case F_VOICE: voice(c, cx, cy, s, p); break;
                case F_CLIPBOARD: clipboard(c, cx, cy, s, p); break;
                case F_TRANSLATE: translate(c, cx, cy, s, p); break;
                case F_PICKER: picker(c, cx, cy, s, p); break;
                case F_KEYS:                                                   // стрелка Enter
                    c.drawLine(cx + s * 0.3f, cy - s * 0.25f, cx + s * 0.3f, cy + s * 0.1f, p);
                    c.drawLine(cx + s * 0.3f, cy + s * 0.1f, cx - s * 0.3f, cy + s * 0.1f, p);
                    c.drawLine(cx - s * 0.3f, cy + s * 0.1f, cx - s * 0.1f, cy - s * 0.1f, p);
                    c.drawLine(cx - s * 0.3f, cy + s * 0.1f, cx - s * 0.1f, cy + s * 0.3f, p);
                    break;
                default: keyboard(c, cx, cy, s, p); break;
            }
        }

        private static void keyboard(Canvas c, float cx, float cy, float s, Paint p) {
            float w = s * 0.62f, h = s * 0.4f;
            c.drawRoundRect(new RectF(cx - w, cy - h, cx + w, cy + h), s * 0.08f, s * 0.08f, p);
            p.setStyle(Paint.Style.FILL);
            for (int row = 0; row < 2; row++) {
                for (int i = 0; i < 4; i++) {
                    c.drawCircle(cx - w * 0.6f + i * w * 0.4f, cy - h * 0.45f + row * h * 0.5f, s * 0.035f, p);
                }
            }
            p.setStyle(Paint.Style.STROKE);
            c.drawLine(cx - w * 0.45f, cy + h * 0.55f, cx + w * 0.45f, cy + h * 0.55f, p);
        }

        private static void voice(Canvas c, float cx, float cy, float s, Paint p) {
            c.drawRoundRect(new RectF(cx - s * 0.13f, cy - s * 0.42f, cx + s * 0.13f, cy + s * 0.06f), s * 0.13f, s * 0.13f, p);
            c.drawArc(new RectF(cx - s * 0.26f, cy - s * 0.22f, cx + s * 0.26f, cy + s * 0.28f), 0f, 180f, false, p);
            c.drawLine(cx, cy + s * 0.28f, cx, cy + s * 0.42f, p);
            c.drawLine(cx - s * 0.14f, cy + s * 0.42f, cx + s * 0.14f, cy + s * 0.42f, p);
        }

        private static void clipboard(Canvas c, float cx, float cy, float s, Paint p) {
            c.drawRoundRect(new RectF(cx - s * 0.3f, cy - s * 0.36f, cx + s * 0.3f, cy + s * 0.42f), s * 0.06f, s * 0.06f, p);
            p.setStyle(Paint.Style.FILL);
            c.drawRoundRect(new RectF(cx - s * 0.14f, cy - s * 0.46f, cx + s * 0.14f, cy - s * 0.28f), s * 0.04f, s * 0.04f, p);
            p.setStyle(Paint.Style.STROKE);
            for (int i = 0; i < 3; i++) {
                float y = cy - s * 0.06f + i * s * 0.17f;
                c.drawLine(cx - s * 0.17f, y, cx + s * 0.17f, y, p);
            }
        }

        private static void translate(Canvas c, float cx, float cy, float s, Paint p) {
            RectF a = new RectF(cx - s * 0.46f, cy - s * 0.4f, cx + s * 0.06f, cy + s * 0.1f);
            RectF b = new RectF(cx - s * 0.06f, cy - s * 0.1f, cx + s * 0.46f, cy + s * 0.4f);
            c.drawRoundRect(a, s * 0.06f, s * 0.06f, p);
            c.drawRoundRect(b, s * 0.06f, s * 0.06f, p);
            p.setStyle(Paint.Style.FILL);
            p.setTextAlign(Paint.Align.CENTER);
            p.setTypeface(Typeface.DEFAULT_BOLD);
            p.setTextSize(s * 0.34f);
            Paint.FontMetrics fm = p.getFontMetrics();
            c.drawText("A", (a.left + a.right) / 2f, (a.top + a.bottom) / 2f - (fm.ascent + fm.descent) / 2f, p);
            c.drawText("\u6587", (b.left + b.right) / 2f, (b.top + b.bottom) / 2f - (fm.ascent + fm.descent) / 2f, p);
            p.setStyle(Paint.Style.STROKE);
            p.setTypeface(Typeface.DEFAULT);
        }

        /** Выбор клавиатуры: глобус (способ ввода) и стрелка переключения. */
        private static void picker(Canvas c, float cx, float cy, float s, Paint p) {
            c.drawCircle(cx, cy, s * 0.34f, p);
            c.drawOval(new RectF(cx - s * 0.15f, cy - s * 0.34f, cx + s * 0.15f, cy + s * 0.34f), p);
            c.drawLine(cx - s * 0.34f, cy, cx + s * 0.34f, cy, p);
            c.drawLine(cx + s * 0.40f, cy + s * 0.20f, cx + s * 0.52f, cy + s * 0.32f, p);
            c.drawLine(cx + s * 0.52f, cy + s * 0.32f, cx + s * 0.40f, cy + s * 0.44f, p);
        }
    }
}
