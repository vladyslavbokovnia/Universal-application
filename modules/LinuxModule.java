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

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Linux внутри хоста: Debian под PRoot без root (см. LinuxBridge в хосте). Другие модули могут вызывать
 * execute({"command": "...", "timeout": секунд}) и получать вывод команды (не из главного потока).
 * Полный вывод последней долгой команды пишется в Загрузки/UniversalPlugins/linux-last.log.
 */
public class LinuxModule implements IPlugin, ISettingsProvider {

    private Context ctx;
    private Handler main;
    private volatile boolean busy;

    @Override public String getName() { return "Linux"; }
    @Override public int getVersion() { return 1; }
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
        l.add(SettingItem.action("mtk", "📱 Поставить mtkclient", "Клонирует репозиторий и ставит зависимости в /opt/mtkenv; GUI-библиотеки не ставятся"));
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
                toast("✅ Debian установлен");
            } else if ("test".equals(key)) {
                run(c, "uname -a; cat /etc/debian_version; id; echo HOME=$HOME; ls /sdcard | head -n 5", 120000L);
            } else if ("python".equals(key)) {
                run(c, "export DEBIAN_FRONTEND=noninteractive; apt-get update && apt-get install -y --no-install-recommends "
                        + "python3 python3-pip python3-venv git ca-certificates && python3 --version && git --version", 1800000L);
            } else if ("mtk".equals(key)) {
                run(c, MTK_SCRIPT, 3600000L);
            } else if ("remove".equals(key)) {
                LinuxBridge.uninstall(c);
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

    private static final String MTK_SCRIPT =
            "set -e\n"
            + "mkdir -p /opt && cd /opt\n"
            + "[ -d mtkclient ] || git clone --depth 1 https://github.com/bkerler/mtkclient\n"
            + "[ -x /opt/mtkenv/bin/python ] || python3 -m venv /opt/mtkenv\n"
            + "/opt/mtkenv/bin/pip install --no-input --only-binary=:all: wheel setuptools pyusb pycryptodome pycryptodomex "
            + "colorama pyserial capstone unicorn mfusepy\n"
            + "/opt/mtkenv/bin/pip install --no-input --only-binary=:all: keystone-engine || echo KEYSTONE_MISSING\n"
            + "cd /opt/mtkclient && /opt/mtkenv/bin/python mtk --help | head -n 25\n";

    private void run(Context c, String cmd, long timeoutMs) throws IOException {
        toast("▶");
        LinuxBridge.Result r = LinuxBridge.exec(c, cmd, timeoutMs);
        String head = r.timedOut ? "⏱ время вышло\n" : "код " + r.code + "\n";
        log(head + r.out);
        String tail = r.out.length() > 400 ? r.out.substring(r.out.length() - 400) : r.out;
        toast(head + tail);
    }

    /** Полный вывод в Загрузки/UniversalPlugins/linux-last.log: тосты длинный вывод не показывают. */
    private void log(String text) {
        try {
            File f = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "UniversalPlugins/linux-last.log");
            f.getParentFile().mkdirs();
            FileOutputStream o = new FileOutputStream(f);
            try {
                o.write(text.getBytes("UTF-8"));
            } finally {
                o.close();
            }
        } catch (IOException ignored) { }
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
