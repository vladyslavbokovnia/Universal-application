package im.manus.plugins;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityEvent;
import android.view.inputmethod.EditorInfo;
import android.accessibilityservice.AccessibilityService;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import im.manus.universalhost.DiagnosticsCollector;
import im.manus.universalhost.IPlugin;
import im.manus.universalhost.ISettingsProvider;
import im.manus.universalhost.ISettingsViewProvider;
import im.manus.universalhost.LinuxBridge;
import im.manus.universalhost.SettingItem;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Linux внутри хоста: Debian под PRoot без root (см. LinuxBridge в хосте). Другие модули могут вызывать
 * execute({"command": "...", "timeout": секунд}) и получать вывод команды (не из главного потока).
 *
 * В настройках есть командная строка: команда запускается в Debian, вывод пишется в /root/.term.out и показывается
 * по мере появления (раз в полторы секунды, чтобы не мерцал экран e-ink); рабочая папка запоминается
 * между командами (/root/.term.cwd). Последний вывод кнопок и терминала попадает в единый отчёт
 * диагностики (diagnosticsReport) и пишется в Загрузки/UniversalPlugins/linux-last.log.
 */
public class LinuxModule implements IPlugin, ISettingsProvider, ISettingsViewProvider {

    private Context ctx;
    private Handler main;
    private volatile boolean busy;
    private static volatile String lastLog;

    // Командная строка: история живёт, пока жив процесс приложения
    private static final StringBuilder TERM = new StringBuilder();
    private static volatile boolean termRunning;
    private static volatile File termFile;

    @Override public String getName() { return "Linux"; }
    @Override public int getVersion() { return 3; }
    @Override public String getDescription() {
        return "Debian под PRoot без root: командная строка и команды Linux для других модулей";
    }
    @Override public String getIconName() { return "ic_launcher"; }

    @Override
    public void init(Context context) {
        ctx = context;
        main = new Handler(Looper.getMainLooper());
    }

    @Override
    public void stop() {
        ctx = null;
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
        if (c != null) sb.append(LinuxBridge.status(c)).append('\n');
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
            sb.append("--- командная строка ---\n");
            sb.append(term.length() > 6000 ? term.substring(term.length() - 6000) : term);
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- настройки

    @Override
    public List<SettingItem> getSettingsSchema() {
        List<SettingItem> l = new ArrayList<SettingItem>();
        l.add(SettingItem.section("⌨ Командная строка"));
        l.add(SettingItem.custom("term", "Командная строка Debian", "Введите команду и нажмите «▶»"));
        l.add(SettingItem.section("🐧 Linux"));
        l.add(SettingItem.action("status", "🩺 Состояние", "Есть ли PRoot и установлен ли Debian"));
        l.add(SettingItem.action("install", "⬇ Установить Debian", "Образ trixie-slim из Docker Hub, около 30 МБ, после распаковки около 100 МБ"));
        l.add(SettingItem.action("test", "▶ Проверка", "uname, версия Debian, пользователь"));
        l.add(SettingItem.section("🧰 Инструменты"));
        l.add(SettingItem.action("python", "🐍 Поставить Python и git", "Через apt, несколько минут"));
        l.add(SettingItem.action("mtk", "📱 Поставить mtkclient", "Сам поставит Python, git и libusb, потом зависимости в /opt/mtkenv; запуск: cd /opt/mtkclient && /opt/mtkenv/bin/python mtk.py --help"));
        l.add(SettingItem.section("🐙 Диагностика на GitHub"));
        l.add(SettingItem.text("gh_token", "🔑 Токен GitHub", "Fine-grained токен только на этот репозиторий, право Contents: Read and write", ""));
        l.add(SettingItem.text("gh_repo", "📁 Репозиторий для логов", "Пусто: vladyslavbokovnia/Universal-application, ветка device-logs. Репозиторий публичный: логи видны всем", ""));
        l.add(SettingItem.action("diag", "📤 Отправить диагностику сейчас", "То же, что кнопка диагностики в главном окне"));
        l.add(SettingItem.section("🗑"));
        l.add(SettingItem.action("remove", "🗑 Удалить Linux", "Удалит папку files/linux целиком"));
        return l;
    }

    @Override
    public void onSettingChanged(final String key) {
        final Context c = ctx;
        if (c == null) return;
        if ("status".equals(key)) {
            toast(LinuxBridge.status(c));
            return;
        }
        if (busy) {
            toast("⏳ Уже выполняется другая операция");
            return;
        }
        if (!"install".equals(key) && !"test".equals(key) && !"python".equals(key) && !"mtk".equals(key)
                && !"remove".equals(key) && !"diag".equals(key)) {
            return;     // значения текстовых полей хост хранит сам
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
                LinuxBridge.install(c, null, new LinuxBridge.Progress() {
                    @Override public void on(String text) { toast(text); }
                });
                log("Debian установлен");
                toast("✅ Debian установлен");
            } else if ("test".equals(key)) {
                run(c, "uname -a; cat /etc/debian_version; id; echo HOME=$HOME; ls /sdcard | head -n 5", 120000L);
            } else if ("python".equals(key)) {
                run(c, PYTHON_SCRIPT + "python3 --version; git --version\n", 1800000L);
            } else if ("mtk".equals(key)) {
                run(c, PYTHON_SCRIPT + MTK_SCRIPT, 3600000L);
            } else if ("diag".equals(key)) {
                String t = DiagnosticsCollector.INSTANCE.collect(c);
                int i = t.lastIndexOf('\n', t.length() - 2);
                toast(t.substring(i + 1).trim());
            } else if ("remove".equals(key)) {
                LinuxBridge.uninstall(c);
                log("Linux удалён");
                toast("🗑 Linux удалён");
            }
        } catch (IOException e) {
            log("Ошибка: " + e.getMessage());
            toast("⚠️ " + e.getMessage());
        } catch (Throwable e) {
            log("Сбой: " + e);
            toast("⚠️ " + e);
        }
    }

    /**
     * Сеть на телефоне иногда ненадёжна (DNS временно падает), поэтому сетевые команды повторяются до трёх раз.
     * Базовые пакеты; повторный запуск безвреден.
     */
    private static final String RETRY =
            "retry() { n=0; until \"$@\"; do n=$((n+1)); [ $n -ge 4 ] && return 1; echo \"повтор $n: $1\"; sleep 3; done; }\n";

    private static final String PYTHON_SCRIPT = RETRY
            + "export DEBIAN_FRONTEND=noninteractive\n"
            + "retry apt-get -o Acquire::Retries=5 update > /tmp/apt.log 2>&1; tail -n 3 /tmp/apt.log\n"
            + "retry apt-get -o Acquire::Retries=5 install -y --no-install-recommends python3 python3-pip python3-venv git "
            + "ca-certificates libusb-1.0-0 > /tmp/apt.log 2>&1; tail -n 5 /tmp/apt.log\n";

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

    // ---------------------------------------------------------------- командная строка

    @Override
    public View createSettingsView(final Context context, String key) {
        final Context app = context.getApplicationContext();
        final float d = context.getResources().getDisplayMetrics().density;
        final int p = (int) (6 * d);
        final Handler h = new Handler(Looper.getMainLooper());

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);

        final TextView out = new TextView(context);
        out.setTypeface(Typeface.MONOSPACE);
        out.setTextSize(11);
        out.setTextColor(Color.BLACK);
        out.setBackgroundColor(Color.WHITE);
        out.setPadding(p, p, p, p);
        out.setTextIsSelectable(true);

        final ScrollView sv = new ScrollView(context);
        sv.addView(out);
        sv.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) {
                // внутренняя прокрутка не должна уходить в родительский ScrollView
                if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(true);
                return false;
            }
        });
        root.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) (300 * d)));

        final EditText in = new EditText(context);
        in.setSingleLine(true);
        in.setHint("команда, например: ls /opt");
        in.setTypeface(Typeface.MONOSPACE);
        in.setTextColor(Color.BLACK);
        in.setHintTextColor(Color.GRAY);
        in.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        in.setImeOptions(EditorInfo.IME_ACTION_SEND);
        root.addView(in, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button go = new Button(context);
        go.setText("▶ Выполнить");
        Button copy = new Button(context);
        copy.setText("📋 Копировать");
        Button clear = new Button(context);
        clear.setText("🧹 Очистить");
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(go, lp);
        row.addView(copy, lp);
        row.addView(clear, lp);
        root.addView(row);

        final Runnable submit = new Runnable() {
            @Override public void run() {
                String cmd = in.getText().toString().trim();
                if (cmd.length() == 0) return;
                in.setText("");
                startCommand(app, cmd, out, sv, h);
            }
        };
        go.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { submit.run(); }
        });
        in.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int actionId, android.view.KeyEvent ev) {
                submit.run();
                return true;
            }
        });
        copy.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    ClipboardManager cm = (ClipboardManager) app.getSystemService(Context.CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(ClipData.newPlainText("Linux", out.getText().toString()));
                    Toast.makeText(app, "Скопировано", Toast.LENGTH_SHORT).show();
                } catch (Throwable ignored) { }
            }
        });
        clear.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                synchronized (TERM) {
                    TERM.setLength(0);
                }
                refresh(out, sv);
            }
        });

        refresh(out, sv);
        if (termRunning) pollLater(out, sv, h);
        return root;
    }

    private void startCommand(final Context app, final String cmd, final TextView out, final ScrollView sv, final Handler h) {
        if (busy || termRunning) {
            Toast.makeText(app, "⏳ Уже выполняется другая операция", Toast.LENGTH_SHORT).show();
            return;
        }
        busy = true;
        termRunning = true;
        termFile = new File(LinuxBridge.root(app), "root/.term.out");
        synchronized (TERM) {
            TERM.append("$ ").append(cmd).append('\n');
        }
        // рабочая папка сохраняется между командами; ввод не нужен (stdin пустой), вывод — в файл
        final String wrapped =
                "cd \"$(cat /root/.term.cwd 2>/dev/null || echo /root)\" 2>/dev/null || cd /root\n"
                + "{\n" + cmd + "\n} </dev/null >/root/.term.out 2>&1\n"
                + "echo \"[код $?]\" >> /root/.term.out\n"
                + "pwd > /root/.term.cwd\n";
        new Thread(new Runnable() {
            @Override public void run() {
                String err = null;
                try {
                    LinuxBridge.exec(app, wrapped, 1800000L);
                } catch (IOException e) {
                    err = "Ошибка: " + e.getMessage();
                }
                String o = err != null ? err : tailOf(termFile, 20000);
                synchronized (TERM) {
                    TERM.append(o).append('\n');
                    if (TERM.length() > 60000) TERM.delete(0, TERM.length() - 60000);
                }
                termRunning = false;
                busy = false;
                h.post(new Runnable() {
                    @Override public void run() { refresh(out, sv); }
                });
            }
        }, "LinuxTerm").start();
        refresh(out, sv);
        pollLater(out, sv, h);
    }

    /** Вывод обновляется раз в полторы секунды, пока команда работает и экран открыт. */
    private void pollLater(final TextView out, final ScrollView sv, final Handler h) {
        h.postDelayed(new Runnable() {
            @Override public void run() {
                if (!termRunning || !out.isAttachedToWindow()) return;
                refresh(out, sv);
                h.postDelayed(this, 1500);
            }
        }, 1500);
    }

    private static void refresh(final TextView out, final ScrollView sv) {
        String t;
        synchronized (TERM) {
            t = TERM.toString();
        }
        if (termRunning && termFile != null) t = t + tailOf(termFile, 20000);
        out.setText(t);
        sv.post(new Runnable() {
            @Override public void run() { sv.fullScroll(View.FOCUS_DOWN); }
        });
    }

    private static String tailOf(File f, int max) {
        try {
            if (f == null || !f.isFile()) return "";
            RandomAccessFile r = new RandomAccessFile(f, "r");
            try {
                long len = r.length();
                long from = Math.max(0, len - max);
                r.seek(from);
                byte[] b = new byte[(int) (len - from)];
                r.readFully(b);
                return new String(b, "UTF-8");
            } finally {
                r.close();
            }
        } catch (IOException e) {
            return "";
        }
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
