package im.manus.plugins;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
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
    private static final String LOGIN_URL = "https://github.com/settings/tokens/new?description=UniversalHost&scopes=public_repo";
    private static final Pattern TOKEN = Pattern.compile("(ghp_|github_pat_)[A-Za-z0-9_]{20,}");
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

    private boolean watching;
    private int watchTicks;

    @Override public String getName() { return "Linux"; }
    @Override public int getVersion() { return 4; }
    @Override public String getDescription() {
        return "Debian под PRoot без root: терминал с озвучкой и команды Linux для других модулей";
    }
    @Override public String getIconName() { return "ic_launcher"; }

    @Override
    public void init(Context context) {
        ctx = context;
        main = new Handler(Looper.getMainLooper());
        initTts(context);
    }

    @Override
    public void stop() {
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
            sb.append("GitHub: ").append(token(c).length() > 0 ? "вход выполнен" : "вход не выполнен").append('\n');
            sb.append("Сеанс терминала: ").append(sessAlive ? "работает" : "не запущен").append('\n');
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
        List<SettingItem> l = new ArrayList<SettingItem>();
        l.add(SettingItem.section("🐧 Linux"));
        l.add(SettingItem.action("status", "🩺 Состояние", "Есть ли PRoot и установлен ли Debian"));
        l.add(SettingItem.action("install", "⬇ Установить Debian", "Образ trixie-slim из Docker Hub, около 30 МБ, после распаковки около 100 МБ"));
        l.add(SettingItem.action("test", "▶ Проверка", "uname, версия Debian, пользователь"));
        l.add(SettingItem.toggle("tts_term", "🔊 Озвучивать терминал", "Новый вывод терминала читается вслух, полезно для чат-CLI", true));
        l.add(SettingItem.section("🧰 Инструменты"));
        l.add(SettingItem.action("python", "🐍 Поставить Python и git", "Через apt, несколько минут"));
        l.add(SettingItem.action("mtk", "📱 Поставить mtkclient", "Сам поставит Python, git, libusb и libfuse, потом зависимости в /opt/mtkenv; запуск: cd /opt/mtkclient && /opt/mtkenv/bin/python mtk.py --help"));
        l.add(SettingItem.section("🐙 GitHub"));
        l.add(SettingItem.action("gh_login", "🐙 Войти в GitHub", "Откроет браузер: нажмите Generate token и значок копирования, токен сохранится сам"));
        l.add(SettingItem.action("diag", "📤 Отправить диагностику", "То же, что кнопка диагностики в главном окне: отчёт уходит в ветку device-logs"));
        l.add(SettingItem.action("gh_logout", "🚪 Выйти из GitHub", "Удалит сохранённый токен"));
        l.add(SettingItem.section("🗑"));
        l.add(SettingItem.action("remove", "🗑 Удалить Linux", "Удалит папку files/linux целиком"));
        return l;
    }

    @Override
    public void onSettingChanged(final String key) {
        final Context c = ctx;
        if (c == null) return;
        if ("status".equals(key)) {
            String s = LinuxBridge.status(c);
            toast(s);
            say(s, true);
            return;
        }
        if ("gh_login".equals(key)) {
            ghLogin(c);
            return;
        }
        if ("gh_logout".equals(key)) {
            c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("gh_token").apply();
            toast("🚪 Токен удалён");
            say("Выход из GitHub выполнен", true);
            return;
        }
        if (!"install".equals(key) && !"test".equals(key) && !"python".equals(key) && !"mtk".equals(key)
                && !"remove".equals(key) && !"diag".equals(key)) {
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
            } else if ("diag".equals(key)) {
                String t = DiagnosticsCollector.INSTANCE.collect(c);
                int i = t.lastIndexOf('\n', t.length() - 2);
                String last = t.substring(i + 1).trim();
                toast(last);
                say(last.startsWith("✅") ? "Диагностика отправлена" : "Диагностика не отправлена", true);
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

    // ---------------------------------------------------------------- вход в GitHub через браузер

    private static String token(Context c) {
        String t = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("gh_token", "");
        return t == null ? "" : t.trim();
    }

    /**
     * Открывает в браузере страницу создания токена с уже заполненными правами (public_repo). Пользователь жмёт
     * Generate token и значок копирования; пока модуль жив, он раз в две секунды смотрит буфер обмена
     * (Android отдаёт его только приложению на переднем плане, поэтому токен подхватывается уже при возврате
     * в хост) и сохраняет токен, если он похож на ghp_… или github_pat_…; буфер очищается.
     */
    private void ghLogin(Context c) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(LOGIN_URL));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
        } catch (Throwable t) {
            toast("⚠️ Не удалось открыть браузер: " + t);
            return;
        }
        say("Открываю GitHub. Нажмите Generate token, затем значок копирования рядом с токеном. Токен сохранится сам", true);
        if (watching) {
            watchTicks = 0;
            return;
        }
        watching = true;
        watchTicks = 0;
        final Handler h = main;
        h.postDelayed(new Runnable() {
            @Override public void run() {
                Context cc = ctx;
                if (cc == null) {
                    watching = false;
                    return;
                }
                if (grabToken(cc) || ++watchTicks > 300) {
                    watching = false;
                    return;
                }
                main.postDelayed(this, 2000);
            }
        }, 4000);
    }

    private boolean grabToken(Context c) {
        try {
            ClipboardManager cm = (ClipboardManager) c.getSystemService(Context.CLIPBOARD_SERVICE);
            ClipData d = cm.getPrimaryClip();
            if (d == null || d.getItemCount() == 0) return false;
            CharSequence t = d.getItemAt(0).coerceToText(c);
            String s = t == null ? "" : t.toString().trim();
            if (!TOKEN.matcher(s).matches()) return false;
            c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("gh_token", s).apply();
            if (Build.VERSION.SDK_INT >= 28) cm.clearPrimaryClip();
            else cm.setPrimaryClip(ClipData.newPlainText("", ""));
            toast("🐙 Вход выполнен");
            say("Вход в GitHub выполнен", true);
            return true;
        } catch (Throwable e) {
            return false;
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
            for (String line : all.split("\n")) {
                String s = line.trim();
                if (s.startsWith("$ ")) s = s.substring(2).trim();
                if (s.length() < 2 || s.equals(echo) || s.equals("$")) continue;
                boolean text = false;
                for (int i = 0; i < s.length(); i++) {
                    if (Character.isLetterOrDigit(s.charAt(i))) {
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
    }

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

    private void toast(final String text) {
        final Context c = ctx;
        if (c == null || main == null) return;
        main.post(new Runnable() {
            @Override public void run() { Toast.makeText(c, text, Toast.LENGTH_LONG).show(); }
        });
    }
}
