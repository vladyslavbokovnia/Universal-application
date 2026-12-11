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
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityEvent;
import android.widget.Toast;
import im.manus.universalhost.IPlugin;
import im.manus.universalhost.ISettingsProvider;
import im.manus.universalhost.SettingItem;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * LinuxGamepadBridge — кнопки геймпада в Linux форка Omalauncher (и в любой другой Linux на этом телефоне).
 *
 * Модуль «Геймпад» (GamepadModule) читает кнопки при любом экране: службой специальных возможностей и
 * сырыми событиями ядра через Shizuku. Каждое нажатие он передаёт этому модулю. Модуль слушает 127.0.0.1:порт
 * (доступно только с самого телефона, из Linux лаунчера тоже) и отправляет строки вида «BUTTON_A press».
 *
 * События одной кнопки:
 *  - down / up — нажата / отпущена;
 *  - press — короткое нажатие, приходит при отпускании;
 *  - long — удержание дольше заданного времени, приходит один раз, до отпускания.
 * Имена: BUTTON_A, BUTTON_B, BUTTON_X, BUTTON_Y, BUTTON_L1, BUTTON_R1, BUTTON_L2, BUTTON_R2, BUTTON_THUMBL,
 * BUTTON_THUMBR, BUTTON_START, BUTTON_SELECT, BUTTON_MODE, DPAD_UP/DOWN/LEFT/RIGHT, стики как кнопки:
 * LS_UP/DOWN/LEFT/RIGHT и RS_UP/DOWN/LEFT/RIGHT. Незнакомая кнопка: RAW_xxx.
 *
 * Режим «Только в Linux»: модуль «Геймпад» перестаёт выполнять свои действия на кнопки (медиа, назад и так далее),
 * они идут только в Linux. Пока сервер не запущен (порт занят), кнопки остаются у «Геймпада».
 *
 * Клиент для Linux: действие «Скопировать скрипт для Linux» в настройках. Он читает ~/.config/gamepad-bridge/config
 * (строки «BUTTON_A=команда», «BUTTON_A:long=команда») и запускает команды. Модуль только отдаёт события и
 * ничего не принимает.
 */
public class LinuxGamepadBridgeModule implements IPlugin, ISettingsProvider {

    private static final String PREFS = "module_LinuxGamepadBridge";

    private static final int MODE_OFF = 0;
    private static final int MODE_PARALLEL = 1;
    private static final int MODE_ONLY_LINUX = 2;

    private AccessibilityService svc;
    private Handler main;
    private SharedPreferences sp;
    private volatile boolean active;

    private int mode;
    private int port;
    private long longMs;

    private volatile ServerSocket server;
    private volatile boolean listening;
    private String serverError = "";
    private final List<Socket> clients = new CopyOnWriteArrayList<Socket>();
    private ExecutorService writer;
    private int sent;

    private final Map<String, Press> presses = new HashMap<String, Press>();

    private static final class Press {
        int mask;
        boolean down;
        boolean longFired;
        Runnable longR;
    }

    private static final String SCRIPT =
            "#!/usr/bin/env bash\n"
            + "# Кнопки геймпада из универсального приложения. Файл с командами: ~/.config/gamepad-bridge/config\n"
            + "#   BUTTON_A=notify-send \"A\"          короткое нажатие\n"
            + "#   BUTTON_A:long=omalauncher ...      удержание (ещё :down и :up)\n"
            + "# Запуск: bash ~/gamepad-bridge.sh &\n"
            + "PORT=${GAMEPAD_BRIDGE_PORT:-%PORT%}\n"
            + "CONF=${GAMEPAD_BRIDGE_CONF:-$HOME/.config/gamepad-bridge/config}\n"
            + "mkdir -p \"$(dirname \"$CONF\")\"; [ -f \"$CONF\" ] || printf '# BUTTON_A=echo A >> /tmp/pad.log\\n' > \"$CONF\"\n"
            + "while true; do\n"
            + "  if exec 3<>\"/dev/tcp/127.0.0.1/$PORT\" 2>/dev/null; then\n"
            + "    while IFS= read -r -u 3 line; do\n"
            + "      line=${line%$'\\r'}\n"
            + "      name=${line% *}; kind=${line#* }\n"
            + "      key=$name; [ \"$kind\" = press ] || key=$name:$kind\n"
            + "      while IFS='=' read -r k v; do\n"
            + "        if [ \"$k\" = \"$key\" ] && [ -n \"$v\" ]; then bash -c \"$v\" >/dev/null 2>&1 & break; fi\n"
            + "      done < \"$CONF\"\n"
            + "    done\n"
            + "    exec 3<&-\n"
            + "  fi\n"
            + "  sleep 2\n"
            + "done\n";

    // ---------------------------------------------------------------- IPlugin

    @Override public String getName() { return "LinuxGamepadBridge"; }
    @Override public int getVersion() { return 1; }
    @Override public String getDescription() {
        return "Кнопки геймпада в Linux форка Omalauncher по localhost: нажатие, удержание, стики как кнопки";
    }
    @Override public String getIconName() { return "ic_launcher"; }

    @Override
    public void init(Context context) {
        stop();
        if (!(context instanceof AccessibilityService)) return;
        svc = (AccessibilityService) context;
        main = new Handler(Looper.getMainLooper());
        sp = svc.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        writer = Executors.newSingleThreadExecutor();
        loadConfig();
        active = true;
        if (mode != MODE_OFF) startServer();
    }

    @Override
    public void stop() {
        active = false;
        stopServer();
        if (main != null) main.removeCallbacksAndMessages(null);
        presses.clear();
        if (writer != null) writer.shutdownNow();
        writer = null;
        svc = null;
    }

    /**
     * От модуля «Геймпад»:
     *  {"cmd": "button", "name": "BUTTON_A", "down": true|false} — возвращает true, если кнопку забрал Linux
     *  {"cmd": "exclusive"} — true, если действия «Геймпада» на кнопки сейчас отключены
     */
    @Override
    public Object execute(Map<String, ?> data) {
        if (!active || data == null) return Boolean.FALSE;
        Object cmd = data.get("cmd");
        if ("exclusive".equals(cmd)) return Boolean.valueOf(exclusive());
        if ("button".equals(cmd)) {
            Object n = data.get("name");
            Object d = data.get("down");
            if (!(n instanceof String) || !(d instanceof Boolean) || mode == MODE_OFF || !listening) return Boolean.FALSE;
            final String name = (String) n;
            final boolean down = ((Boolean) d).booleanValue();
            main.post(new Runnable() {
                @Override public void run() { onButton(name, down); }
            });
            return Boolean.valueOf(exclusive());
        }
        return Boolean.FALSE;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event, AccessibilityService service) { }

    private boolean exclusive() {
        return active && mode == MODE_ONLY_LINUX && listening;
    }

    // ---------------------------------------------------------------- кнопки

    private void onButton(final String name, boolean down) {
        Press p = presses.get(name);
        if (p == null) {
            p = new Press();
            presses.put(name, p);
        }
        if (down) {
            if (p.down) return;
            p.down = true;
            p.longFired = false;
            send(name + " down");
            final Press fp = p;
            fp.longR = new Runnable() {
                @Override public void run() {
                    if (!fp.down) return;
                    fp.longFired = true;
                    send(name + " long");
                }
            };
            main.postDelayed(fp.longR, longMs);
        } else {
            if (!p.down) return;
            p.down = false;
            if (p.longR != null) main.removeCallbacks(p.longR);
            send(name + " up");
            if (!p.longFired) send(name + " press");
            p.longFired = false;
        }
    }

    // ---------------------------------------------------------------- сервер

    private void startServer() {
        if (listening) return;
        final int prt = port;
        serverError = "";
        new Thread(new Runnable() {
            @Override public void run() {
                ServerSocket ss = null;
                try {
                    ss = new ServerSocket();
                    ss.setReuseAddress(true);
                    ss.bind(new java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), prt), 8);
                    server = ss;
                    listening = true;
                    while (active && !ss.isClosed()) {
                        Socket s = ss.accept();
                        s.setTcpNoDelay(true);
                        clients.add(s);
                    }
                } catch (IOException e) {
                    if (active) serverError = "порт " + prt + ": " + e.getMessage();
                } finally {
                    listening = false;
                    try { if (ss != null) ss.close(); } catch (IOException ignored) { }
                    if (server == ss) server = null;
                }
            }
        }, "LinuxGamepadBridge-accept").start();
    }

    private void stopServer() {
        listening = false;
        ServerSocket ss = server;
        server = null;
        try { if (ss != null) ss.close(); } catch (IOException ignored) { }
        for (Socket s : clients) {
            try { s.close(); } catch (IOException ignored) { }
        }
        clients.clear();
    }

    private void send(String line) {
        ExecutorService w = writer;
        if (w == null || clients.isEmpty()) return;
        final byte[] bytes = (line + "\n").getBytes();
        sent++;
        try {
            w.execute(new Runnable() {
                @Override public void run() {
                    for (Socket s : clients) {
                        try {
                            OutputStream o = s.getOutputStream();
                            o.write(bytes);
                            o.flush();
                        } catch (IOException e) {
                            clients.remove(s);
                            try { s.close(); } catch (IOException ignored) { }
                        }
                    }
                }
            });
        } catch (Throwable ignored) { }
    }

    // ---------------------------------------------------------------- настройки

    private static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }

    private void loadConfig() {
        mode = clamp(sp.getInt("mode", MODE_PARALLEL), MODE_OFF, MODE_ONLY_LINUX);
        port = clamp(sp.getInt("port", 8765), 1024, 65535);
        longMs = clamp(sp.getInt("long_ms", 500), 250, 2000);
    }

    @Override
    public List<SettingItem> getSettingsSchema() {
        List<SettingItem> l = new ArrayList<SettingItem>();
        l.add(SettingItem.section("🎮 Геймпад → Linux"));
        l.add(SettingItem.choice("mode", "Режим", "Кнопки читает модуль «Геймпад», он должен быть включён",
                Arrays.asList("Выключен", "Параллельно (Android тоже реагирует)", "Только в Linux (действия «Геймпада» отключены)"), MODE_PARALLEL));
        l.add(SettingItem.slider("port", "Порт на localhost", "Тот же порт в скрипте для Linux", 1024, 65535, 1, 8765));
        l.add(SettingItem.slider("long_ms", "Удержание, мс", "Дольше этого времени приходит «long»", 250, 2000, 50, 500));
        l.add(SettingItem.section("🐧 Linux"));
        l.add(SettingItem.action("script", "📋 Скопировать скрипт для Linux", "Вставь в терминале: cat > ~/gamepad-bridge.sh, потом bash ~/gamepad-bridge.sh &"));
        l.add(SettingItem.action("test", "🔔 Пробное событие", "Отправит TEST в Linux; «клиентов» ниже должно быть больше нуля"));
        l.add(SettingItem.action("status", "🔍 Состояние", "Сервер, клиенты, отправлено событий"));
        return l;
    }

    @Override
    public void onSettingChanged(String key) {
        Context c = svc;
        if (c == null || !active) return;
        if ("script".equals(key)) {
            copy(c, SCRIPT.replace("%PORT%", String.valueOf(port)));
            toast(c, "Скрипт скопирован в буфер обмена");
            return;
        }
        if ("test".equals(key)) { send("TEST press"); toast(c, statusText()); return; }
        if ("status".equals(key)) { toast(c, statusText()); return; }
        int oldPort = port;
        int oldMode = mode;
        loadConfig();
        if (mode == MODE_OFF || port != oldPort) stopServer();
        if (mode != MODE_OFF && !listening) startServer();
        if (oldMode != mode) presses.clear();
    }

    private String statusText() {
        return "LinuxGamepadBridge: режим "
                + (mode == MODE_OFF ? "выключен" : mode == MODE_PARALLEL ? "параллельно" : "только в Linux")
                + "\nсервер: " + (listening ? "слушает 127.0.0.1:" + port : mode == MODE_OFF ? "не запущен" : "НЕ запущен " + serverError)
                + "\nклиентов: " + clients.size() + ", отправлено событий: " + sent;
    }

    @Override
    public Bitmap createIcon(int size) {
        Bitmap b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        float s = size;
        p.setColor(Color.rgb(70, 180, 110));
        cv.drawRoundRect(new RectF(s * 0.12f, s * 0.30f, s * 0.88f, s * 0.72f), s * 0.20f, s * 0.20f, p);
        p.setColor(Color.WHITE);
        cv.drawRect(s * 0.26f, s * 0.46f, s * 0.46f, s * 0.54f, p);
        cv.drawRect(s * 0.32f, s * 0.40f, s * 0.40f, s * 0.60f, p);
        cv.drawCircle(s * 0.64f, s * 0.46f, s * 0.04f, p);
        cv.drawCircle(s * 0.72f, s * 0.54f, s * 0.04f, p);
        return b;
    }

    private void copy(Context c, String text) {
        try {
            ClipboardManager cm = (ClipboardManager) c.getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("gamepad-bridge", text));
        } catch (Throwable ignored) { }
    }

    private void toast(final Context c, final String text) {
        main.post(new Runnable() {
            @Override public void run() {
                try { Toast.makeText(c, text, Toast.LENGTH_LONG).show(); } catch (Throwable ignored) { }
            }
        });
    }
}
