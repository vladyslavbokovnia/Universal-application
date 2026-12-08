package im.manus.plugins;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityEvent;
import android.accessibilityservice.AccessibilityService;
import android.widget.Toast;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Linux внутри хоста: Debian под PRoot без root (см. LinuxBridge в хосте). Другие модули могут вызывать
 * execute({"command": "...", "timeout": секунд}) и получать вывод команды (не из главного потока).
 * Последний вывод попадает в единый отчёт диагностики (diagnosticsReport) и пишется в
 * Загрузки/UniversalPlugins/linux-last.log.
 */
public class LinuxModule implements IPlugin, ISettingsProvider {

    private Context ctx;
    private Handler main;
    private volatile boolean busy;
    private static volatile String lastLog;

    @Override public String getName() { return "Linux"; }
    @Override public int getVersion() { return 2; }
    @Override public String getDescription() {
        return "Debian под PRoot без root: команды Linux для других модулей";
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
            sb.append("--- последний вывод ---\n");
            sb.append(t.length() > 8000 ? t.substring(t.length() - 8000) : t);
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
        l.add(SettingItem.section("🧰 Инструменты"));
        l.add(SettingItem.action("python", "🐍 Поставить Python и git", "Через apt, несколько минут"));
        l.add(SettingItem.action("mtk", "📱 Поставить mtkclient", "Сам поставит Python, git и libusb, потом зависимости в /opt/mtkenv; GUI-библиотеки не ставятся"));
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

    /** Базовые пакеты; повторный запуск безвреден. */
    private static final String PYTHON_SCRIPT =
            "export DEBIAN_FRONTEND=noninteractive\n"
            + "apt-get update 2>&1 | tail -n 3\n"
            + "apt-get install -y --no-install-recommends python3 python3-pip python3-venv git ca-certificates libusb-1.0-0 2>&1 | tail -n 5\n";

    /** Каждый пакет pip ставится отдельно, чтобы было видно, какой именно не встал. */
    private static final String MTK_SCRIPT =
            "mkdir -p /opt && cd /opt\n"
            + "[ -d mtkclient ] || git clone --depth 1 https://github.com/bkerler/mtkclient 2>&1 | tail -n 3\n"
            + "[ -d mtkclient ] || { echo FAIL_CLONE; exit 4; }\n"
            + "[ -x /opt/mtkenv/bin/python ] || python3 -m venv /opt/mtkenv 2>&1 | tail -n 3\n"
            + "[ -x /opt/mtkenv/bin/python ] || { echo FAIL_VENV; exit 5; }\n"
            + "for p in wheel setuptools pyusb pycryptodome pycryptodomex colorama pyserial capstone unicorn mfusepy keystone-engine; do\n"
            + "  if /opt/mtkenv/bin/pip install --no-input --only-binary=:all: $p > /tmp/pip.log 2>&1; then echo \"OK $p\";\n"
            + "  else echo \"FAIL $p\"; tail -n 3 /tmp/pip.log; fi\n"
            + "done\n"
            + "cd /opt/mtkclient && /opt/mtkenv/bin/python mtk --help 2>&1 | head -n 25\n";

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
