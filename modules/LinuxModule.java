package im.manus.plugins;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityEvent;
import android.view.inputmethod.EditorInfo;
import android.accessibilityservice.AccessibilityService;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import im.manus.universalhost.DiagnosticsCollector;
import im.manus.universalhost.IMainViewProvider;
import im.manus.universalhost.IPlugin;
import im.manus.universalhost.ISettingsProvider;
import im.manus.universalhost.LinuxBridge;
import im.manus.universalhost.SettingItem;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Linux внутри хоста: Debian под PRoot без root (см. LinuxBridge в хосте).
 *
 * Жесты как у всего хоста: одно нажатие на строку настроек озвучивает её, долгое выполняет, а двойное
 * нажатие на клетке модуля в главном окне открывает терминал (IMainViewProvider). Терминал — живой
 * сеанс bash (через script, чтобы у программ был терминал), новый вывод озвучивается через TTS, так что
 * в нём можно общаться с чат-CLI.
 *
 * Другие модули могут вызывать execute({"command": "...", "timeout": секунд}) и получать вывод
 * команды (не из главного потока). Последний вывод кнопок и терминала попадает в единый отчёт
 * диагностики (diagnosticsReport) и пишется в Загрузки/UniversalPlugins/linux-last.log.
 */
public class LinuxModule implements IPlugin, ISettingsProvider, IMainViewProvider {

    private static final String PREFS = "module_Linux";
    private static final String PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin";
    private static final Pattern ANSI = Pattern.compile(
            "\u001b(\\[[0-9;?]*[ -/]*[@-~]|\\][^\u0007\u001b]*(\u0007|\u001b\\\\)|[()][0-9A-Za-z]|[=>78MDEHc])");

    private Context ctx;
    private Handler main;
    private volatile boolean busy;
    private static volatile String lastLog;

    // Терминал: сеанс живёт, пока жив процесс приложения
    private static final StringBuilder TERM = new StringBuilder();
    private static final Object SESS_LOCK = new Object();
    private static Process sess;
    private static volatile boolean sessAlive;
    private static volatile String lastSent = "";

    private volatile TextView termView;
    private volatile ScrollView termPage;
    private boolean refreshPending;

    private TextToSpeech tts;
    private volatile boolean ttsReady;
    private volatile String pendingSpeech;
    private final StringBuilder ttsBuf = new StringBuilder();

    @Override public String getName() { return "Linux"; }
    @Override public int getVersion() { return 9; }
    @Override public String getDescription() {
        return "Debian под PRoot без root: терминал с озвучкой, команды Linux для других модулей и мост USB (ADB к другому телефону, MediaTek)";
    }
    @Override public String getIconName() { return "ic_launcher"; }

    @Override
    public void init(Context context) {
        ctx = context;
        main = new Handler(Looper.getMainLooper());
        initTts(context);
        usbInit(context);
    }

    @Override
    public void stop() {
        usbStopServer();
        ctx = null;
        termView = null;
        termPage = null;
        try {
            if (tts != null) tts.shutdown();
        } catch (Throwable ignored) { }
        tts = null;
        ttsReady = false;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event, AccessibilityService service) { }

    /** execute({"command": "...", "timeout": секунды}) — команда в Debian, возвращает вывод. Не из главного потока. */
    @Override
    public Object execute(Map<String, ?> data) {
        Context c = ctx;
        if (c == null || data == null) return null;
        Object usb = data.get("usb");
        if (usb instanceof String) return usbExecute(c, (String) usb);
        Object cmd = data.get("command");
        if (!(cmd instanceof String)) return null;
        long timeout = 600000L;
        Object t = data.get("timeout");
        if (t instanceof Number) timeout = ((Number) t).longValue() * 1000L;
        try {
            return LinuxBridge.exec(c, (String) cmd, timeout).out;
        } catch (IOException e) {
            return "Ошибка: " + e.getMessage();
        }
    }

    /** Отчёт для единой диагностики хоста (DiagnosticsCollector вызывает его через reflection). */
    public String diagnosticsReport() {
        StringBuilder sb = new StringBuilder();
        Context c = ctx;
        if (c != null) {
            sb.append(LinuxBridge.status(c)).append('\n');
            sb.append("Сеанс терминала: ").append(sessAlive ? "работает" : "не запущен").append('\n');
            sb.append("USB-мост: ").append(usbRun ? "слушает" : "выключен").append(", ").append(usbStatus).append('\n');
        }
        String t = lastLog;
        if (t == null) t = readLog();
        if (t != null && t.length() > 0) {
            sb.append("--- последний вывод кнопки ---\n");
            sb.append(t.length() > 6000 ? t.substring(t.length() - 6000) : t);
            sb.append('\n');
        }
        String term;
        synchronized (TERM) {
            term = TERM.toString();
        }
        if (term.length() > 0) {
            sb.append("--- терминал ---\n");
            sb.append(term.length() > 6000 ? term.substring(term.length() - 6000) : term);
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- настройки

    @Override
    public List<SettingItem> getSettingsSchema() {
        List<SettingItem> l = linuxSchema();
        usbSchema(l);
        return l;
    }

    private List<SettingItem> linuxSchema() {
        List<SettingItem> l = new ArrayList<SettingItem>();
        l.add(SettingItem.section("🐧 Linux"));
        l.add(SettingItem.action("status", "🩺 Состояние", "Есть ли PRoot и установлен ли Debian"));
        l.add(SettingItem.action("install", "⬇ Установить Debian", "Образ trixie-slim из Docker Hub, около 30 МБ, после распаковки около 100 МБ"));
        l.add(SettingItem.action("test", "▶ Проверка", "uname, версия Debian, пользователь"));
        l.add(SettingItem.toggle("tts_term", "🔊 Озвучивать терминал", "Новый вывод терминала читается вслух, полезно для чат-CLI", true));
        l.add(SettingItem.toggle("tts_ru", "🇷🇺 Читать только русский", "Английский текст и ошибки не озвучиваются", true));
        l.add(SettingItem.section("🧰 Инструменты"));
        l.add(SettingItem.action("python", "🐍 Поставить Python и git", "Через apt, несколько минут"));
        l.add(SettingItem.action("mtk", "📱 Поставить mtkclient", "Сам поставит Python, git, libusb и libfuse, потом зависимости в /opt/mtkenv; запуск: cd /opt/mtkclient && /opt/mtkenv/bin/python mtk.py --help"));
        l.add(SettingItem.section("🗑"));
        l.add(SettingItem.action("remove", "🗑 Удалить Linux", "Удалит папку files/linux целиком"));
        return l;
    }

    @Override
    public void onSettingChanged(final String key) {
        final Context c = ctx;
        if (c == null) return;
        if (key != null && key.startsWith("usb_")) {
            usbSetting(c, key);
            return;
        }
        if ("status".equals(key)) {
            String s = LinuxBridge.status(c);
            toast(s);
            say(s, true);
            return;
        }
        if (!"install".equals(key) && !"test".equals(key) && !"python".equals(key) && !"mtk".equals(key)
                && !"remove".equals(key)) {
            return;     // переключатели хост хранит сам
        }
        if (busy) {
            toast("⏳ Уже выполняется другая операция");
            return;
        }
        busy = true;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    work(c, key);
                } finally {
                    busy = false;
                }
            }
        }, "LinuxWork").start();
    }

    private void work(Context c, String key) {
        try {
            if ("install".equals(key)) {
                say("Устанавливаю Debian", true);
                LinuxBridge.install(c, null, new LinuxBridge.Progress() {
                    @Override public void on(String text) { toast(text); }
                });
                log("Debian установлен");
                toast("✅ Debian установлен");
                say("Debian установлен", true);
            } else if ("test".equals(key)) {
                run(c, "uname -a; cat /etc/debian_version; id; echo HOME=$HOME; ls /sdcard | head -n 5", 120000L);
            } else if ("python".equals(key)) {
                run(c, PYTHON_SCRIPT + "python3 --version; git --version\n", 1800000L);
            } else if ("mtk".equals(key)) {
                run(c, PYTHON_SCRIPT + MTK_SCRIPT, 3600000L);
            } else if ("remove".equals(key)) {
                LinuxBridge.uninstall(c);
                log("Linux удалён");
                toast("🗑 Linux удалён");
                say("Linux удалён", true);
            }
        } catch (IOException e) {
            log("Ошибка: " + e.getMessage());
            toast("⚠️ " + e.getMessage());
            say("Ошибка. " + e.getMessage(), true);
        } catch (Throwable e) {
            log("Сбой: " + e);
            toast("⚠️ " + e);
            say("Сбой", true);
        }
    }

    /**
     * Сеть на телефоне иногда ненадёжна, поэтому сетевые команды повторяются до трёх раз.
     */
    private static final String RETRY =
            "retry() { n=0; until \"$@\"; do n=$((n+1)); [ $n -ge 4 ] && return 1; echo \"повтор $n: $1\"; sleep 3; done; }\n";

    /**
     * apt под PRoot: без смены пользователя на _apt и только по IPv4 (без этого имя deb.debian.org не разрешалось,
     * а pip с тем же DNS работал). apt-get update возвращает 0 даже при ошибках, поэтому повторы идут по журналу.
     */
    private static final String PYTHON_SCRIPT = RETRY
            + "export DEBIAN_FRONTEND=noninteractive\n"
            + "mkdir -p /etc/apt/apt.conf.d\n"
            + "printf 'APT::Sandbox::User \"root\";\\nAcquire::ForceIPv4 \"true\";\\nAcquire::Retries \"5\";\\n' > /etc/apt/apt.conf.d/99proot\n"
            + "for i in 1 2 3; do apt-get update > /tmp/apt.log 2>&1; grep -q 'Failed to fetch' /tmp/apt.log || break; sleep 3; done\n"
            + "tail -n 3 /tmp/apt.log\n"
            + "retry apt-get install -y --no-install-recommends python3 python3-pip python3-venv git ca-certificates libusb-1.0-0 > /tmp/apt.log 2>&1; tail -n 5 /tmp/apt.log\n"
            + "for f in libfuse3-4 libfuse2t64; do apt-get install -y --no-install-recommends $f > /tmp/apt2.log 2>&1 && echo \"OK $f\" || echo \"FAIL $f\"; done\n";

    /** Главный файл mtkclient — mtk.py. Каждый пакет pip ставится отдельно, чтобы было видно, какой не встал. */
    private static final String MTK_SCRIPT =
            "mkdir -p /opt && cd /opt\n"
            + "clone() { rm -rf /opt/mtkclient; git clone --depth 1 https://github.com/bkerler/mtkclient /opt/mtkclient; }\n"
            + "[ -f /opt/mtkclient/mtk.py ] || retry clone 2>&1 | tail -n 3\n"
            + "[ -f /opt/mtkclient/mtk.py ] || { echo FAIL_CLONE; exit 4; }\n"
            + "[ -x /opt/mtkenv/bin/python ] || python3 -m venv /opt/mtkenv 2>&1 | tail -n 3\n"
            + "[ -x /opt/mtkenv/bin/python ] || { echo FAIL_VENV; exit 5; }\n"
            + "for p in wheel setuptools pyusb pycryptodome pycryptodomex colorama pyserial capstone unicorn mfusepy keystone-engine; do\n"
            + "  if retry /opt/mtkenv/bin/pip install --no-input --retries 5 --timeout 30 --only-binary=:all: $p > /tmp/pip.log 2>&1; "
            + "then echo \"OK $p\";\n"
            + "  else echo \"FAIL $p\"; tail -n 3 /tmp/pip.log; fi\n"
            + "done\n"
            + "ldconfig -p 2>/dev/null | grep -qi libfuse || echo 'raise ImportError' > /opt/mtkclient/mfusepy.py\n"
            + "cd /opt/mtkclient && /opt/mtkenv/bin/python mtk.py --help 2>&1 | tail -n 25\n";

    private void run(Context c, String cmd, long timeoutMs) throws IOException {
        toast("▶");
        LinuxBridge.Result r = LinuxBridge.exec(c, cmd, timeoutMs);
        String head = r.timedOut ? "⏱ время вышло\n" : "код " + r.code + "\n";
        log(head + r.out);
        String tail = r.out.length() > 400 ? r.out.substring(r.out.length() - 400) : r.out;
        toast(head + tail);
        say(r.timedOut ? "Время вышло" : (r.code == 0 ? "Готово" : "Команда завершилась с ошибкой " + r.code), true);
    }

    private static File logFile() {
        return new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "UniversalPlugins/linux-last.log");
    }

    /** Полный вывод — в память (для диагностики) и в Загрузки/UniversalPlugins/linux-last.log. */
    private void log(String text) {
        lastLog = text;
        try {
            File f = logFile();
            f.getParentFile().mkdirs();
            FileOutputStream o = new FileOutputStream(f);
            try {
                o.write(text.getBytes("UTF-8"));
            } finally {
                o.close();
            }
        } catch (IOException ignored) { }
    }

    private static String readLog() {
        try {
            File f = logFile();
            if (!f.isFile()) return null;
            InputStream in = new FileInputStream(f);
            try {
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
                return b.toString("UTF-8");
            } finally {
                in.close();
            }
        } catch (IOException e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- озвучка

    private void initTts(Context c) {
        if (tts != null) return;
        tts = new TextToSpeech(c.getApplicationContext(), new TextToSpeech.OnInitListener() {
            @Override public void onInit(int status) {
                if (status != TextToSpeech.SUCCESS || tts == null) return;
                tts.setLanguage(new Locale("ru", "RU"));
                ttsReady = true;
                String p = pendingSpeech;
                pendingSpeech = null;
                if (p != null) tts.speak(p, TextToSpeech.QUEUE_FLUSH, null, "lx");
            }
        });
    }

    private void say(String text, boolean flush) {
        if (text == null || text.trim().length() == 0) return;
        TextToSpeech t = tts;
        if (t == null || !ttsReady) {
            pendingSpeech = text;
            return;
        }
        t.speak(text, flush ? TextToSpeech.QUEUE_FLUSH : TextToSpeech.QUEUE_ADD, null, "lx");
    }

    private boolean ttsRuOnly() {
        Context c = ctx;
        return c == null || c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("tts_ru", true);
    }

    private boolean ttsOn() {
        Context c = ctx;
        return c != null && c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("tts_term", true);
    }

    /** Новый вывод копится и озвучивается, когда он на полсекунды затих: чат-CLI выводит ответ кусками. */
    private void speakStream(String chunk) {
        if (!ttsOn() || main == null) return;
        synchronized (ttsBuf) {
            ttsBuf.append(chunk);
        }
        main.removeCallbacks(ttsFlush);
        main.postDelayed(ttsFlush, 900);
    }

    private final Runnable ttsFlush = new Runnable() {
        @Override public void run() {
            String all;
            synchronized (ttsBuf) {
                all = ttsBuf.toString();
                ttsBuf.setLength(0);
            }
            StringBuilder part = new StringBuilder();
            String echo = lastSent;
            boolean ruOnly = ttsRuOnly();
            for (String line : all.split("\n")) {
                String s = line.trim();
                if (s.startsWith("$ ")) s = s.substring(2).trim();
                if (s.length() < 2 || s.equals(echo) || s.equals("$")) continue;
                boolean text = false;
                for (int i = 0; i < s.length(); i++) {
                    char ch = s.charAt(i);
                    if (ruOnly ? Character.UnicodeBlock.of(ch) == Character.UnicodeBlock.CYRILLIC : Character.isLetterOrDigit(ch)) {
                        text = true;
                        break;
                    }
                }
                if (!text) continue;
                part.append(s).append(". ");
                if (part.length() > 1500) {
                    say(part.toString(), false);
                    part.setLength(0);
                }
            }
            if (part.length() > 0) say(part.toString(), false);
        }
    };

    // ---------------------------------------------------------------- терминал (главное окно модуля)

    /** Двойное нажатие на клетке «Linux» в главном окне открывает этот вид. */
    @Override
    public View createMainView(final Context context) {
        final float d = context.getResources().getDisplayMetrics().density;
        final int p = (int) (8 * d);

        final ScrollView page = new ScrollView(context);
        page.setFillViewport(true);
        page.setBackgroundColor(Color.BLACK);

        LinearLayout col = new LinearLayout(context);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(p, p, p, (int) (72 * d));        // нижний угол остаётся для шестерёнки окна

        final TextView out = new TextView(context);
        out.setTypeface(Typeface.MONOSPACE);
        out.setTextSize(13);
        out.setTextColor(Color.WHITE);
        out.setMinHeight((int) (context.getResources().getDisplayMetrics().heightPixels - 260 * d));
        out.setTextIsSelectable(true);
        out.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                // нажатие на вывод обрывает озвучку
                try {
                    if (tts != null) tts.stop();
                } catch (Throwable ignored) { }
            }
        });
        col.addView(out, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        final EditText in = new EditText(context);
        in.setSingleLine(true);
        in.setHint("$");
        in.setTypeface(Typeface.MONOSPACE);
        in.setTextColor(Color.WHITE);
        in.setHintTextColor(Color.GRAY);
        in.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        in.setImeOptions(EditorInfo.IME_ACTION_SEND);
        row.addView(in, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final Runnable submit = new Runnable() {
            @Override public void run() {
                String line = in.getText().toString();
                in.setText("");
                send(line);
            }
        };
        in.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int actionId, android.view.KeyEvent ev) {
                submit.run();
                return true;
            }
        });
        row.addView(glyph(context, "▶", "Отправить", new Runnable() {
            @Override public void run() { submit.run(); }
        }), new LinearLayout.LayoutParams((int) (48 * d), (int) (48 * d)));
        row.addView(glyph(context, "⏹", "Прервать, Ctrl+C", new Runnable() {
            @Override public void run() { sendRaw("\u0003"); }
        }), new LinearLayout.LayoutParams((int) (48 * d), (int) (48 * d)));
        row.addView(glyph(context, "🔊", "Озвучка включить или выключить", new Runnable() {
            @Override public void run() {
                Context c = ctx;
                if (c == null) return;
                boolean on = !ttsOn();
                c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("tts_term", on).apply();
                say(on ? "Озвучка включена" : "Озвучка выключена", true);
            }
        }), new LinearLayout.LayoutParams((int) (48 * d), (int) (48 * d)));
        row.addView(glyph(context, "🧹", "Очистить", new Runnable() {
            @Override public void run() {
                synchronized (TERM) {
                    TERM.setLength(0);
                }
                refreshView();
            }
        }), new LinearLayout.LayoutParams((int) (48 * d), (int) (48 * d)));
        col.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        page.addView(col, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        termView = out;
        termPage = page;
        refreshView();

        final Context app = context.getApplicationContext();
        if (!LinuxBridge.prootAvailable(app) || !LinuxBridge.installed(app)) {
            append("Linux не установлен. Настройки модуля, «Установить Debian».\n");
        } else if (!sessAlive) {
            new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        startSession(app);
                    } catch (IOException e) {
                        append("Ошибка: " + e.getMessage() + "\n");
                    }
                }
            }, "LinuxStart").start();
        }
        return page;
    }

    /** Кнопка-значок без текста: нажатие озвучивает подпись и добавляет она же выполняется по долгому нажатию. */
    private View glyph(Context context, String symbol, final String label, final Runnable action) {
        TextView t = new TextView(context);
        t.setText(symbol);
        t.setTextSize(24);
        t.setTextColor(Color.WHITE);
        t.setGravity(Gravity.CENTER);
        t.setContentDescription(label);
        t.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { action.run(); }
        });
        t.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) {
                say(label, true);
                return true;
            }
        });
        return t;
    }

    private static String[] sessionArgs(Context c) {
        // script даёт программам терминал (pty); если её нет, обычный bash
        String cmd = "export PS1='$ ' TERM=dumb LANG=C.UTF-8 COLUMNS=100; "
                + "if command -v script >/dev/null 2>&1; then exec script -qfc 'bash --norc --noprofile -i' /dev/null; "
                + "else exec bash --norc --noprofile -i; fi";
        List<String> a = new ArrayList<String>();
        a.add(LinuxBridge.proot(c).getPath());
        a.add("-0");
        a.add("--link2symlink");
        a.add("--kill-on-exit");
        a.add("-r"); a.add(LinuxBridge.root(c).getPath());
        a.add("-b"); a.add("/dev");
        a.add("-b"); a.add("/proc");
        a.add("-b"); a.add("/sys");
        a.add("-b"); a.add("/storage/emulated/0:/sdcard");
        a.add("-w"); a.add("/root");
        a.add("/usr/bin/env");
        a.add("-i");
        a.add("HOME=/root");
        a.add("PATH=" + PATH);
        a.add("/usr/bin/bash");
        a.add("-c");
        a.add(cmd);
        return a.toArray(new String[0]);
    }

    private void startSession(final Context c) throws IOException {
        synchronized (SESS_LOCK) {
            if (sess != null && sessAlive) return;
            File tmp = new File(LinuxBridge.base(c), "tmp");
            tmp.mkdirs();
            ProcessBuilder pb = new ProcessBuilder(sessionArgs(c));
            pb.redirectErrorStream(true);
            pb.directory(LinuxBridge.base(c));
            pb.environment().put("PROOT_LOADER", LinuxBridge.loader(c).getPath());
            pb.environment().put("PROOT_TMP_DIR", tmp.getPath());
            pb.environment().put("TMPDIR", tmp.getPath());
            final Process proc = pb.start();
            sess = proc;
            sessAlive = true;
            new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        InputStreamReader r = new InputStreamReader(proc.getInputStream(), "UTF-8");
                        char[] buf = new char[4096];
                        StringBuilder raw = new StringBuilder();
                        int n;
                        while ((n = r.read(buf)) > 0) {
                            raw.append(buf, 0, n);
                            String clean = takeClean(raw);
                            if (clean.length() > 0) onOutput(clean);
                        }
                    } catch (IOException ignored) {
                        // сеанс закрыт
                    }
                    sessAlive = false;
                    onOutput("\n[сеанс завершён]\n");
                }
            }, "LinuxSession").start();
        }
    }

    private void send(final String line) {
        final Context c = ctx;
        if (c == null) return;
        lastSent = line.trim();
        sendRaw(line + "\n");
    }

    private void sendRaw(final String text) {
        final Context c = ctx;
        if (c == null) return;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    startSession(c);
                    OutputStream o = sess.getOutputStream();
                    o.write(text.getBytes("UTF-8"));
                    o.flush();
                } catch (IOException e) {
                    append("Ошибка: " + e.getMessage() + "\n");
                }
            }
        }, "LinuxSend").start();
    }

    /** Забирает из буфера готовый текст без управляющих последовательностей; недочитанная последовательность в конце остаётся в буфере. */
    private static String takeClean(StringBuilder raw) {
        int end = raw.length();
        int esc = raw.lastIndexOf("\u001b");
        if (esc >= 0 && esc > raw.length() - 40) {
            String tail = raw.substring(esc);
            if (!ANSI.matcher(tail).lookingAt()) end = esc;
        }
        String part = raw.substring(0, end);
        raw.delete(0, end);
        part = ANSI.matcher(part).replaceAll("").replace("\r", "");
        StringBuilder o = new StringBuilder();
        for (int i = 0; i < part.length(); i++) {
            char ch = part.charAt(i);
            if (ch == '\b') {
                if (o.length() > 0 && o.charAt(o.length() - 1) != '\n') o.setLength(o.length() - 1);
            } else if (ch >= 32 || ch == '\n' || ch == '\t') {
                o.append(ch);
            }
        }
        return o.toString();
    }

    private void onOutput(String clean) {
        append(clean);
        speakStream(clean);
        scheduleCopy();
    }

    /** Если включена автоотправка (модуль GitHub), вывод терминала сам копируется в буфер обмена, чтобы вставить его в чат. */
    private void scheduleCopy() {
        Context c = ctx;
        if (c == null || main == null) return;
        if (!c.getSharedPreferences("module_GitHub", Context.MODE_PRIVATE).getBoolean("auto_send", true)) return;
        main.removeCallbacks(copyFlush);
        main.postDelayed(copyFlush, 1200);
    }

    private final Runnable copyFlush = new Runnable() {
        @Override public void run() {
            Context c = ctx;
            if (c == null) return;
            String t;
            synchronized (TERM) {
                t = TERM.toString();
            }
            if (t.length() > 8000) t = t.substring(t.length() - 8000);
            if (t.trim().length() == 0) return;
            try {
                ClipboardManager cm = (ClipboardManager) c.getSystemService(Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(ClipData.newPlainText("Linux", t));
            } catch (Throwable ignored) { }
        }
    };

    private void append(String t) {
        synchronized (TERM) {
            TERM.append(t);
            if (TERM.length() > 60000) TERM.delete(0, TERM.length() - 60000);
        }
        if (main == null) return;
        synchronized (this) {
            if (refreshPending) return;
            refreshPending = true;
        }
        // экран e-ink: не чаще раза в полсекунды
        main.postDelayed(new Runnable() {
            @Override public void run() {
                synchronized (LinuxModule.this) {
                    refreshPending = false;
                }
                refreshView();
            }
        }, 700);
    }

    private void refreshView() {
        final TextView out = termView;
        final ScrollView pg = termPage;
        if (out == null || pg == null) return;
        String t;
        synchronized (TERM) {
            t = TERM.toString();
        }
        if (t.length() > 20000) t = t.substring(t.length() - 20000);
        out.setText(t);
        pg.post(new Runnable() {
            @Override public void run() { pg.fullScroll(View.FOCUS_DOWN); }
        });
    }

    @Override
    public Bitmap createIcon(int sizePx) {
        return null;        // хост нарисует монограмму
    }

    // ---------------------------------------------------------------- USB-мост (бывший модуль «Usb», теперь часть Linux)

    /*
     * Мост USB-устройства в Linux (PRoot) без root, устроен как UsbBridge.kt в форке omalauncher: хост открывает
     * устройство через UsbManager (системный диалог разрешения) и отдаёт его файловый дескриптор гостю через
     * SCM_RIGHTS по abstract-сокету (так делает termux-usb). Сокет слушает сам модуль, пока включён «USB-мост»;
     * принимаются только процессы с тем же uid, то есть Debian внутри приложения. Гость: /usr/local/bin/usbfd
     * (Python, только стандартная библиотека и ctypes): принимает дескриптор и отдаёт его libusb_wrap_sys_device.
     * В отличие от прежней передачи через наследование дескриптора при fork()+exec(), здесь дескриптор приходит
     * гостю новым, внутри его процесса, и от того, как PRoot ведёт себя при ptrace, не зависит.
     * Для ADB к другому телефону: «usbfd adb» открывает его ADB-интерфейс и ставит мост USB <-> 127.0.0.1:15555,
     * после чего обычный adb из Debian подключается командой «adb connect 127.0.0.1:15555». Не проверено на устройстве.
     */
    private static final String USB_SOCKET = "universal-usb-bridge";
    private static final String USB_PERM = "im.manus.universalhost.usb.USB_PERMISSION";
    private static final String USBFD =
            "#!/usr/bin/env python3\n"
            + "# usbfd: USB-устройство телефона в Linux. Дескриптор приходит от Android по сокету через SCM_RIGHTS.\n"
            + "#   usbfd list               подключённые устройства (JSON)\n"
            + "#   usbfd test [ID]          открыть устройство через libusb и показать vid:pid\n"
            + "#   usbfd adb [ПОРТ] [ID]    телефон по ADB: мост USB <-> 127.0.0.1:ПОРТ (15555), дальше: adb connect 127.0.0.1:15555\n"
            + "import array, ctypes, json, socket, sys, threading, time\n"
            + "\n"
            + "NAME = 'universal-usb-bridge'\n"
            + "NL = chr(10)\n"
            + "vp = ctypes.c_void_p\n"
            + "\n"
            + "\n"
            + "def ask(line):\n"
            + "    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)\n"
            + "    s.settimeout(90)\n"
            + "    try:\n"
            + "        s.connect(bytes([0]) + NAME.encode())\n"
            + "    except OSError as e:\n"
            + "        sys.exit('нет связи с мостом: ' + str(e) + NL + 'включён ли «USB-мост» в настройках модуля Linux и работает ли приложение?')\n"
            + "    s.sendall((line + NL).encode())\n"
            + "    fds = array.array('i')\n"
            + "    data, anc, flags, addr = s.recvmsg(65536, socket.CMSG_LEN(fds.itemsize))\n"
            + "    for level, kind, payload in anc:\n"
            + "        if level == socket.SOL_SOCKET and kind == socket.SCM_RIGHTS:\n"
            + "            n = len(payload) - (len(payload) % fds.itemsize)\n"
            + "            fds.frombytes(payload[:n])\n"
            + "    while data[:1] == b'J' and not data.endswith(NL.encode()):\n"
            + "        more = s.recv(65536)\n"
            + "        if not more:\n"
            + "            break\n"
            + "        data += more\n"
            + "    s.close()\n"
            + "    return data, (fds[0] if len(fds) else -1)\n"
            + "\n"
            + "\n"
            + "def devices():\n"
            + "    data, fd = ask('list')\n"
            + "    if data[:1] != b'J':\n"
            + "        sys.exit(data[1:].decode(errors='replace').strip() or 'мост не ответил')\n"
            + "    return json.loads(data[1:].decode())\n"
            + "\n"
            + "\n"
            + "def pick(arg, adb):\n"
            + "    if arg is not None:\n"
            + "        return int(arg)\n"
            + "    devs = devices()\n"
            + "    if adb:\n"
            + "        devs = [d for d in devs if d.get('adb')]\n"
            + "        if not devs:\n"
            + "            sys.exit('среди подключённых устройств нет телефона с ADB (кабель OTG, на втором телефоне отладка по USB)')\n"
            + "    if not devs:\n"
            + "        sys.exit('USB-устройств не видно (кабель OTG, разрешение)')\n"
            + "    return devs[0]['deviceId']\n"
            + "\n"
            + "\n"
            + "def open_fd(dev):\n"
            + "    data, fd = ask('open ' + str(dev))\n"
            + "    if fd < 0:\n"
            + "        sys.exit(data[1:].decode(errors='replace').strip() or 'дескриптор не пришёл')\n"
            + "    return fd\n"
            + "\n"
            + "\n"
            + "def usb(fd):\n"
            + "    lib = ctypes.CDLL('libusb-1.0.so.0')\n"
            + "    lib.libusb_get_device.restype = vp\n"
            + "    lib.libusb_get_device.argtypes = [vp]\n"
            + "    lib.libusb_get_device_descriptor.argtypes = [vp, vp]\n"
            + "    lib.libusb_control_transfer.argtypes = [vp, ctypes.c_uint8, ctypes.c_uint8, ctypes.c_uint16, ctypes.c_uint16, vp, ctypes.c_uint16, ctypes.c_uint]\n"
            + "    lib.libusb_interrupt_transfer.argtypes = [vp, ctypes.c_ubyte, vp, ctypes.c_int, vp, ctypes.c_uint]\n"
            + "    if hasattr(lib, 'libusb_set_option'):\n"
            + "        lib.libusb_set_option(None, 2)      # без перебора устройств: на Android sysfs закрыт\n"
            + "    ctx = vp()\n"
            + "    if lib.libusb_init(ctypes.byref(ctx)) != 0:\n"
            + "        sys.exit('libusb_init не удался')\n"
            + "    if not hasattr(lib, 'libusb_wrap_sys_device'):\n"
            + "        sys.exit('libusb старше 1.0.23: нет libusb_wrap_sys_device')\n"
            + "    lib.libusb_wrap_sys_device.argtypes = [vp, ctypes.c_ssize_t, vp]\n"
            + "    h = vp()\n"
            + "    r = lib.libusb_wrap_sys_device(ctx, fd, ctypes.byref(h))\n"
            + "    if r != 0:\n"
            + "        sys.exit('libusb_wrap_sys_device: код %d (дескриптор %d не принят)' % (r, fd))\n"
            + "    return lib, ctx, h\n"
            + "\n"
            + "\n"
            + "def ids(lib, h):\n"
            + "    d = (ctypes.c_ubyte * 18)()\n"
            + "    lib.libusb_get_device_descriptor(lib.libusb_get_device(h), d)\n"
            + "    return d[8] | (d[9] << 8), d[10] | (d[11] << 8)\n"
            + "\n"
            + "\n"
            + "def cmd_list(args):\n"
            + "    print(json.dumps(devices(), ensure_ascii=False))\n"
            + "\n"
            + "\n"
            + "def cmd_test(args):\n"
            + "    dev = pick(args[0] if args else None, False)\n"
            + "    fd = open_fd(dev)\n"
            + "    lib, ctx, h = usb(fd)\n"
            + "    vid, pid = ids(lib, h)\n"
            + "    print('OK id=%d fd=%d vid=%04x pid=%04x' % (dev, fd, vid, pid))\n"
            + "    lib.libusb_close(h)\n"
            + "    lib.libusb_exit(ctx)\n"
            + "\n"
            + "\n"
            + "ADB = (255, 66, 1)\n"
            + "\n"
            + "\n"
            + "def find_adb(lib, h):\n"
            + "    buf = (ctypes.c_ubyte * 1024)()\n"
            + "    n = lib.libusb_control_transfer(h, 0x80, 6, 0x0200, 0, buf, 1024, 2000)\n"
            + "    if n < 9:\n"
            + "        sys.exit('конфигурация не прочитана: код %d' % n)\n"
            + "    data = bytes(buf[:n])\n"
            + "    i = 0\n"
            + "    cur = None\n"
            + "    found = None\n"
            + "    while i + 2 <= n and data[i] > 0:\n"
            + "        ln, typ = data[i], data[i + 1]\n"
            + "        if typ == 4:\n"
            + "            cur = {'num': data[i + 2], 'id': (data[i + 5], data[i + 6], data[i + 7]), 'in': None, 'out': None}\n"
            + "            if cur['id'] == ADB and found is None:\n"
            + "                found = cur\n"
            + "        elif typ == 5 and cur is not None and cur is found:\n"
            + "            addr, attr = data[i + 2], data[i + 3]\n"
            + "            if (attr & 3) == 2:\n"
            + "                cur['in' if addr & 0x80 else 'out'] = addr\n"
            + "        i += ln\n"
            + "    if found is None or found['in'] is None or found['out'] is None:\n"
            + "        sys.exit('у устройства нет интерфейса ADB (на втором телефоне включите отладку по USB)')\n"
            + "    return found\n"
            + "\n"
            + "\n"
            + "def usb_read(lib, h, ep, n, stop):\n"
            + "    buf = (ctypes.c_ubyte * n)()\n"
            + "    got = ctypes.c_int(0)\n"
            + "    out = b''\n"
            + "    while len(out) < n:\n"
            + "        if stop.is_set():\n"
            + "            raise OSError('остановлено')\n"
            + "        r = lib.libusb_bulk_transfer(h, ep, buf, n - len(out), ctypes.byref(got), 500)\n"
            + "        if got.value:\n"
            + "            out += bytes(buf[:got.value])\n"
            + "        if r not in (0, -7):\n"
            + "            raise OSError('чтение USB: код %d' % r)\n"
            + "    return out\n"
            + "\n"
            + "\n"
            + "def usb_write(lib, h, ep, data, stop):\n"
            + "    buf = (ctypes.c_ubyte * len(data)).from_buffer_copy(data)\n"
            + "    got = ctypes.c_int(0)\n"
            + "    done = 0\n"
            + "    while done < len(data):\n"
            + "        if stop.is_set():\n"
            + "            raise OSError('остановлено')\n"
            + "        r = lib.libusb_bulk_transfer(h, ep, ctypes.byref(buf, done), len(data) - done, ctypes.byref(got), 2000)\n"
            + "        done += got.value\n"
            + "        if r not in (0, -7):\n"
            + "            raise OSError('запись USB: код %d' % r)\n"
            + "\n"
            + "\n"
            + "def tcp_read(s, n):\n"
            + "    out = b''\n"
            + "    while len(out) < n:\n"
            + "        c = s.recv(n - len(out))\n"
            + "        if not c:\n"
            + "            raise OSError('клиент закрыл соединение')\n"
            + "        out += c\n"
            + "    return out\n"
            + "\n"
            + "\n"
            + "def serve(lib, h, itf, conn):\n"
            + "    # сообщение ADB: заголовок 24 байта (длина данных в байтах 12-15) и данные; по USB это отдельные передачи, по TCP поток\n"
            + "    stop = threading.Event()\n"
            + "\n"
            + "    def up():\n"
            + "        try:\n"
            + "            while not stop.is_set():\n"
            + "                head = tcp_read(conn, 24)\n"
            + "                size = int.from_bytes(head[12:16], 'little')\n"
            + "                body = tcp_read(conn, size) if size else b''\n"
            + "                usb_write(lib, h, itf['out'], head, stop)\n"
            + "                if body:\n"
            + "                    usb_write(lib, h, itf['out'], body, stop)\n"
            + "        except OSError:\n"
            + "            pass\n"
            + "        stop.set()\n"
            + "\n"
            + "    def down():\n"
            + "        try:\n"
            + "            while not stop.is_set():\n"
            + "                head = usb_read(lib, h, itf['in'], 24, stop)\n"
            + "                size = int.from_bytes(head[12:16], 'little')\n"
            + "                body = usb_read(lib, h, itf['in'], size, stop) if size else b''\n"
            + "                conn.sendall(head + body)\n"
            + "        except OSError:\n"
            + "            pass\n"
            + "        stop.set()\n"
            + "\n"
            + "    t1 = threading.Thread(target=up, daemon=True)\n"
            + "    t2 = threading.Thread(target=down, daemon=True)\n"
            + "    t1.start()\n"
            + "    t2.start()\n"
            + "    stop.wait()\n"
            + "    try:\n"
            + "        conn.shutdown(socket.SHUT_RDWR)\n"
            + "    except OSError:\n"
            + "        pass\n"
            + "    t1.join(3)\n"
            + "    t2.join(3)\n"
            + "\n"
            + "\n"
            + "def cmd_adb(args):\n"
            + "    port = int(args[0]) if args else 15555\n"
            + "    dev = pick(args[1] if len(args) > 1 else None, True)\n"
            + "    fd = open_fd(dev)\n"
            + "    lib, ctx, h = usb(fd)\n"
            + "    lib.libusb_bulk_transfer.argtypes = [vp, ctypes.c_ubyte, vp, ctypes.c_int, vp, ctypes.c_uint]\n"
            + "    itf = find_adb(lib, h)\n"
            + "    lib.libusb_set_auto_detach_kernel_driver(h, 1)\n"
            + "    r = lib.libusb_claim_interface(h, itf['num'])\n"
            + "    if r != 0:\n"
            + "        sys.exit('libusb_claim_interface: код %d' % r)\n"
            + "    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)\n"
            + "    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)\n"
            + "    srv.bind(('127.0.0.1', port))\n"
            + "    srv.listen(1)\n"
            + "    print('LISTEN 127.0.0.1:%d' % port, flush=True)\n"
            + "    while True:\n"
            + "        conn, addr = srv.accept()\n"
            + "        print('клиент подключился', flush=True)\n"
            + "        serve(lib, h, itf, conn)\n"
            + "        conn.close()\n"
            + "        print('клиент отключился', flush=True)\n"
            + "\n"
            + "\n"
            + "CMDS = {'list': cmd_list, 'test': cmd_test, 'adb': cmd_adb}\n"
            + "if len(sys.argv) < 2 or sys.argv[1] not in CMDS:\n"
            + "    sys.exit('usbfd list | test [ID] | adb [ПОРТ] [ID]')\n"
            + "CMDS[sys.argv[1]](sys.argv[2:])\n";

    private volatile LocalServerSocket usbServer;
    private volatile boolean usbRun;
    private volatile String usbStatus = "ещё не пробовали";

    private void usbInit(Context c) {
        if (c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("usb_server", true)) usbStartServer(c);
    }

    private void usbSchema(List<SettingItem> l) {
        l.add(SettingItem.section("🔌 USB → Linux"));
        l.add(SettingItem.toggle("usb_server", "🔌 USB-мост", "Модуль слушает сокет, и Debian получает USB-устройства через usbfd (ADB к другому телефону, MediaTek)", true));
        l.add(SettingItem.action("usb_list", "📋 USB-устройства", "Что подключено по OTG; 📲 — телефон с включённой отладкой по USB"));
        l.add(SettingItem.action("usb_install", "🧩 Поставить помощник usbfd", "Python, libusb и adb в Debian через apt, скрипт /usr/local/bin/usbfd"));
        l.add(SettingItem.action("usb_test", "🔌 Проверить передачу", "Первое устройство: разрешение Android, дескриптор в Debian, чтение vid:pid через libusb"));
        l.add(SettingItem.action("usb_adb", "📲 ADB к другому телефону", "Мост USB <-> 127.0.0.1:15555 в сеансе терминала Linux, затем adb connect; вывод в терминале модуля"));
        l.add(SettingItem.action("usb_status", "🩺 Результат последней проверки", ""));
    }

    private void usbSay(String text, String speech) {
        usbStatus = text;
        toast(text);
        say(speech, true);
    }

    private void usbSetting(final Context c, final String key) {
        if ("usb_server".equals(key)) {
            // переключатель хост сохраняет сам: читаем его чуть позже
            if (main != null) {
                main.postDelayed(new Runnable() {
                    @Override public void run() {
                        Context cc = ctx;
                        if (cc == null) return;
                        if (cc.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("usb_server", true)) usbStartServer(cc);
                        else usbStopServer();
                    }
                }, 400);
            }
            return;
        }
        if ("usb_status".equals(key)) {
            toast(usbStatus);
            say(usbStatus.length() > 200 ? "Результат на экране" : usbStatus, true);
            return;
        }
        if ("usb_list".equals(key)) {
            UsbManager um = (UsbManager) c.getSystemService(Context.USB_SERVICE);
            String t = um == null ? "нет UsbManager на этом устройстве" : usbText(um);
            usbSay(t, t.length() > 200 ? "Список на экране" : t);
            return;
        }
        if (busy) {
            toast("⏳ Уже выполняется другая операция");
            return;
        }
        busy = true;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    usbWork(c, key);
                } finally {
                    busy = false;
                }
            }
        }, "UsbWork").start();
    }

    private void usbWork(Context c, String key) {
        try {
            if ("usb_install".equals(key)) {
                run(c, PYTHON_SCRIPT + "retry apt-get install -y --no-install-recommends adb > /tmp/apt3.log 2>&1; tail -n 3 /tmp/apt3.log\n"
                        + "python3 --version; adb version | head -n 1\n", 1800000L);
                usbWriteHelper(c);
                usbSay("Помощник usbfd записан в /usr/local/bin/usbfd", "Помощник записан");
                return;
            }
            usbWriteHelper(c);
            if (!usbRun) {
                usbSay("USB-мост выключен: включите его в настройках модуля", "Мост выключен");
                return;
            }
            if ("usb_adb".equals(key)) {
                usbAdb(c);
                return;
            }
            String cmd = "command -v python3 >/dev/null || { echo 'NO_PYTHON: сначала «Поставить помощник usbfd»'; exit 3; }\n"
                    + "python3 /usr/local/bin/usbfd test\n";
            LinuxBridge.Result r = LinuxBridge.exec(c, cmd, 150000L);
            String out = r.out.trim();
            log("код " + r.code + "\n" + out);
            String tail = out.length() > 600 ? out.substring(out.length() - 600) : out;
            usbSay((r.timedOut ? "время вышло: " : (r.code == 0 ? "" : "код " + r.code + ": ")) + tail,
                    r.code == 0 && !r.timedOut ? "Готово" : "Ошибка");
        } catch (IOException e) {
            usbSay("Ошибка: " + e.getMessage(), "Ошибка");
        } catch (Throwable e) {
            usbSay("Сбой: " + e, "Сбой");
        }
    }

    /**
     * Мост ADB запускается в сеансе терминала, а не через exec(): exec() при выходе убивает фоновые процессы PRoot.
     * Скрипт ждёт строку LISTEN в журнале (пока пользователь отвечает на диалог разрешения) и подключает adb.
     */
    private void usbAdb(Context c) {
        if (!LinuxBridge.installed(c)) {
            usbSay("Linux не установлен: настройки модуля, «Установить Debian»", "Linux не установлен");
            return;
        }
        sendRaw("rm -f /tmp/usbfd-adb.log; python3 /usr/local/bin/usbfd adb 15555 > /tmp/usbfd-adb.log 2>&1 &\n"
                + "for i in $(seq 1 90); do grep -qE 'LISTEN|^[^a-zA-Z]' /tmp/usbfd-adb.log && break; sleep 1; done; cat /tmp/usbfd-adb.log\n"
                + "grep -q LISTEN /tmp/usbfd-adb.log && { adb connect 127.0.0.1:15555; sleep 2; adb devices; }\n");
        usbSay("Мост ADB запущен в терминале Linux: откройте терминал модуля. На втором телефоне подтвердите отладку", "Мост запущен в терминале");
    }

    private void usbWriteHelper(Context c) throws IOException {
        File f = new File(LinuxBridge.root(c), "usr/local/bin/usbfd");
        f.getParentFile().mkdirs();
        FileOutputStream o = new FileOutputStream(f);
        try {
            o.write(USBFD.getBytes("UTF-8"));
        } finally {
            o.close();
        }
        f.setExecutable(true, false);
    }

    /** execute({"usb": "list"}) — JSON-список устройств для других модулей. */
    private Object usbExecute(Context c, String op) {
        UsbManager um = (UsbManager) c.getSystemService(Context.USB_SERVICE);
        if (um == null) return "Ошибка: нет UsbManager";
        if ("list".equals(op)) return usbJson(um);
        return "Ошибка: неизвестная команда usb: " + op;
    }

    /** У телефона с включённой отладкой по USB есть интерфейс ADB: класс 0xFF, подкласс 0x42, протокол 1. */
    private static boolean usbIsAdb(UsbDevice d) {
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface f = d.getInterface(i);
            if (f.getInterfaceClass() == UsbConstants.USB_CLASS_VENDOR_SPEC && f.getInterfaceSubclass() == 0x42
                    && f.getInterfaceProtocol() == 1) return true;
        }
        return false;
    }

    private static String usbLabel(UsbDevice d) {
        String n = d.getProductName();
        return (n != null ? n : "устройство") + String.format(Locale.US, " (%04x:%04x)", d.getVendorId(), d.getProductId());
    }

    private static String usbText(UsbManager um) {
        if (um.getDeviceList().isEmpty()) return "USB-устройств не видно. Подключите OTG-кабель и устройство";
        StringBuilder sb = new StringBuilder();
        for (UsbDevice d : um.getDeviceList().values()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(usbIsAdb(d) ? "📲 " : "🔌 ").append(usbLabel(d)).append(" id=").append(d.getDeviceId());
        }
        return sb.toString();
    }

    private static String usbJson(UsbManager um) {
        JSONArray a = new JSONArray();
        for (UsbDevice d : um.getDeviceList().values()) {
            try {
                JSONObject o = new JSONObject();
                o.put("deviceId", d.getDeviceId());
                o.put("vendorId", String.format(Locale.US, "%04x", d.getVendorId()));
                o.put("productId", String.format(Locale.US, "%04x", d.getProductId()));
                o.put("name", d.getDeviceName());
                o.put("product", d.getProductName() == null ? JSONObject.NULL : d.getProductName());
                o.put("manufacturer", d.getManufacturerName() == null ? JSONObject.NULL : d.getManufacturerName());
                o.put("adb", usbIsAdb(d));
                a.put(o);
            } catch (JSONException ignored) { }
        }
        return a.toString();
    }

    /** Разрешение Android на устройство; блокирует поток до ответа пользователя (до минуты), не звать из главного потока. */
    private boolean usbPermission(Context c, UsbManager um, UsbDevice dev) {
        if (um.hasPermission(dev)) return true;
        final boolean[] granted = new boolean[1];
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override public void onReceive(Context cc, Intent i) {
                if (!USB_PERM.equals(i.getAction())) return;
                granted[0] = i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                latch.countDown();
            }
        };
        IntentFilter f = new IntentFilter(USB_PERM);
        if (Build.VERSION.SDK_INT >= 33) {
            c.registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            c.registerReceiver(r, f);
        }
        try {
            int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
            PendingIntent pi = PendingIntent.getBroadcast(c, 0, new Intent(USB_PERM).setPackage(c.getPackageName()), flags);
            um.requestPermission(dev, pi);
            try {
                latch.await(60, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                return false;
            }
            return granted[0];
        } finally {
            try {
                c.unregisterReceiver(r);
            } catch (Throwable ignored) { }
        }
    }

    private synchronized void usbStartServer(final Context c) {
        if (usbRun) return;
        final LocalServerSocket ss;
        try {
            ss = new LocalServerSocket(USB_SOCKET);
        } catch (IOException e) {
            usbStatus = "сокет моста не открылся: " + e.getMessage();
            return;
        }
        usbServer = ss;
        usbRun = true;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                while (usbRun) {
                    try {
                        final LocalSocket client = ss.accept();
                        if (!usbRun) {
                            client.close();
                            break;
                        }
                        new Thread(new Runnable() {
                            @Override public void run() { usbClient(c, client); }
                        }, "UsbClient").start();
                    } catch (IOException e) {
                        break;
                    }
                }
            }
        }, "UsbAccept");
        t.setDaemon(true);
        t.start();
    }

    private synchronized void usbStopServer() {
        if (!usbRun) return;
        usbRun = false;
        LocalServerSocket ss = usbServer;
        usbServer = null;
        // accept() не прерывается закрытием сокета: будим его пустым подключением
        try {
            LocalSocket w = new LocalSocket();
            w.connect(new LocalSocketAddress(USB_SOCKET));
            w.close();
        } catch (IOException ignored) { }
        if (ss != null) {
            try {
                ss.close();
            } catch (IOException ignored) { }
        }
    }

    private static void usbReply(OutputStream o, String text) throws IOException {
        o.write(text.getBytes("UTF-8"));
        o.flush();
    }

    /** Один запрос гостя: «list» — JSON со списком (ответ «J…»), «open ID» — дескриптор устройства (ответ «K» и fd), ошибка — «E…». */
    private void usbClient(Context c, LocalSocket client) {
        try {
            if (client.getPeerCredentials().getUid() != android.os.Process.myUid()) return;
            java.io.BufferedReader r = new java.io.BufferedReader(new InputStreamReader(client.getInputStream(), "UTF-8"));
            String line = r.readLine();
            if (line == null) return;
            line = line.trim();
            OutputStream o = client.getOutputStream();
            UsbManager um = (UsbManager) c.getSystemService(Context.USB_SERVICE);
            if (um == null) {
                usbReply(o, "Eнет UsbManager на этом устройстве\n");
            } else if ("list".equals(line)) {
                usbReply(o, "J" + usbJson(um) + "\n");
            } else if (line.startsWith("open ")) {
                int id;
                try {
                    id = Integer.parseInt(line.substring(5).trim());
                } catch (NumberFormatException e) {
                    usbReply(o, "Eнужен числовой deviceId\n");
                    return;
                }
                UsbDevice dev = null;
                for (UsbDevice d : um.getDeviceList().values()) {
                    if (d.getDeviceId() == id) dev = d;
                }
                if (dev == null) {
                    usbReply(o, "Eнет такого устройства; список мог измениться, устройство отключили\n");
                    return;
                }
                if (!usbPermission(c, um, dev)) {
                    usbReply(o, "Eнет разрешения на " + usbLabel(dev) + " (приложение должно быть на экране, чтобы показать диалог)\n");
                    return;
                }
                UsbDeviceConnection conn = um.openDevice(dev);
                if (conn == null) {
                    usbReply(o, "Eне удалось открыть " + usbLabel(dev) + "\n");
                    return;
                }
                ParcelFileDescriptor mine = null;
                try {
                    // свой дубликат дескриптора: исходный остаётся за UsbDeviceConnection и закроется её close()
                    ParcelFileDescriptor raw = ParcelFileDescriptor.adoptFd(conn.getFileDescriptor());
                    try {
                        mine = raw.dup();
                    } finally {
                        raw.detachFd();
                    }
                    client.setFileDescriptorsForSend(new java.io.FileDescriptor[] { mine.getFileDescriptor() });
                    o.write('K');
                    o.flush();
                    usbStatus = "передано в Linux: " + usbLabel(dev);
                } finally {
                    if (mine != null) {
                        try {
                            mine.close();
                        } catch (IOException ignored) { }
                    }
                    conn.close();
                }
            } else {
                usbReply(o, "Eнеизвестная команда\n");
            }
        } catch (Throwable e) {
            usbStatus = "ошибка моста: " + e;
        } finally {
            try {
                client.close();
            } catch (IOException ignored) { }
        }
    }

    private void toast(final String text) {
        final Context c = ctx;
        if (c == null || main == null) return;
        main.post(new Runnable() {
            @Override public void run() { im.manus.universalhost.HostToast.show(c, text, Toast.LENGTH_LONG); }
        });
    }
}
