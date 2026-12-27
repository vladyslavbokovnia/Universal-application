package im.manus.plugins;

import android.accessibilityservice.AccessibilityService;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.view.accessibility.AccessibilityEvent;
import android.widget.Toast;
import im.manus.universalhost.DiagnosticsCollector;
import im.manus.universalhost.IPlugin;
import im.manus.universalhost.ISettingsProvider;
import im.manus.universalhost.PluginRegistry;
import im.manus.universalhost.SettingItem;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * GitHub без ручного ввода токена. «Войти» открывает страницу создания токена в браузере приложения
 * (модуль Browser, где вы уже вошли в GitHub, в том числе через Google). Пользовательский скрипт
 * github-login.user.js, который модуль сам кладёт в папку скриптов браузера, сам нажимает
 * Generate token и кладёт токен в буфер обмена; модуль забирает его оттуда и сохраняет. Дальше
 * диагностика уходит на GitHub сама (DiagnosticsUpload в хосте, ветка device-logs).
 *
 * Токен хранится в SharedPreferences "module_GitHub" (ключ token). Права токена: public_repo, срок 30 дней.
 */
public class GitHubModule implements IPlugin, ISettingsProvider {

    private static final String PREFS = "module_GitHub";
    private static final String LOGIN_URL =
            "https://github.com/settings/tokens/new?description=UniversalHost&scopes=public_repo";
    private static final Pattern TOKEN = Pattern.compile("(ghp_|github_pat_)[A-Za-z0-9_]{20,}");
    private static final String SCRIPT_NAME = "github-login.user.js";

    /** Скрипт браузера. Без обратных слешей в коде, чтобы не путать экранирование в Java. */
    private static final String SCRIPT =
            "// ==UserScript==\n"
            + "// @name         GitHub: токен для Universal\n"
            + "// @namespace    universal-host\n"
            + "// @version      1.0\n"
            + "// @description  Сам нажимает Generate token на странице создания токена и кладёт токен в буфер обмена для модуля GitHub\n"
            + "// @match        https://github.com/settings/tokens/new*\n"
            + "// @match        https://github.com/settings/tokens\n"
            + "// @grant        GM_setClipboard\n"
            + "// @run-at       document-idle\n"
            + "// ==/UserScript==\n"
            + "(function () {\n"
            + "  'use strict';\n"
            + "  var KEY = 'universal-token-clicked';\n"
            + "  function note(t) {\n"
            + "    var d = document.createElement('div');\n"
            + "    d.textContent = t;\n"
            + "    d.style.cssText = 'position:fixed;left:0;right:0;top:0;z-index:99999;background:#000;color:#fff;font:20px sans-serif;padding:14px;text-align:center';\n"
            + "    document.body.appendChild(d);\n"
            + "  }\n"
            + "  function findToken() {\n"
            + "    var el = document.getElementById('new-oauth-token');\n"
            + "    var t = el ? el.textContent.trim() : '';\n"
            + "    if (!/^(ghp_|github_pat_)[A-Za-z0-9_]{20,}$/.test(t)) {\n"
            + "      var m = (document.body.innerText || '').match(/(ghp_|github_pat_)[A-Za-z0-9_]{20,}/);\n"
            + "      t = m ? m[0] : '';\n"
            + "    }\n"
            + "    return t;\n"
            + "  }\n"
            + "  if (location.pathname === '/settings/tokens/new') {\n"
            + "    var ts = parseInt(sessionStorage.getItem(KEY) || '0', 10);\n"
            + "    if (Date.now() - ts < 120000) return;\n"
            + "    var btn = null;\n"
            + "    var bs = document.querySelectorAll('button[type=\"submit\"], input[type=\"submit\"]');\n"
            + "    for (var i = 0; i < bs.length; i++) {\n"
            + "      if (/Generate token/i.test(bs[i].textContent || bs[i].value || '')) btn = bs[i];\n"
            + "    }\n"
            + "    if (!btn) return;\n"
            + "    var cb = document.querySelector('input[type=\"checkbox\"][value=\"public_repo\"]');\n"
            + "    if (cb && !cb.checked) cb.click();\n"
            + "    sessionStorage.setItem(KEY, String(Date.now()));\n"
            + "    note('Выпускаю токен…');\n"
            + "    setTimeout(function () { btn.click(); }, 1500);\n"
            + "  } else if (location.pathname === '/settings/tokens') {\n"
            + "    var tok = findToken();\n"
            + "    if (!tok) return;\n"
            + "    GM_setClipboard(tok);\n"
            + "    sessionStorage.removeItem(KEY);\n"
            + "    note('Токен скопирован. Вернитесь в приложение.');\n"
            + "  }\n"
            + "})();\n";

    private Context ctx;
    private Handler main;
    private TextToSpeech tts;
    private volatile boolean ttsReady;
    private volatile String pendingSpeech;
    private boolean watching;
    private int watchTicks;

    @Override public String getName() { return "GitHub"; }
    @Override public int getVersion() { return 3; }
    @Override public String getDescription() {
        return "Вход в GitHub через браузер приложения без ручного ввода токена и автоматическая отправка диагностики";
    }
    @Override public String getIconName() { return "ic_launcher"; }

    @Override
    public void init(Context context) {
        ctx = context;
        main = new Handler(Looper.getMainLooper());
        tts = new TextToSpeech(context.getApplicationContext(), new TextToSpeech.OnInitListener() {
            @Override public void onInit(int status) {
                if (status != TextToSpeech.SUCCESS || tts == null) return;
                tts.setLanguage(new Locale("ru", "RU"));
                ttsReady = true;
                String p = pendingSpeech;
                pendingSpeech = null;
                if (p != null) tts.speak(p, TextToSpeech.QUEUE_FLUSH, null, "gh");
            }
        });
    }

    @Override
    public void stop() {
        ctx = null;
        try {
            if (tts != null) tts.shutdown();
        } catch (Throwable ignored) { }
        tts = null;
        ttsReady = false;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event, AccessibilityService service) { }

    @Override
    public Object execute(Map<String, ?> data) {
        return null;
    }

    /** Отчёт для единой диагностики хоста. Сам токен в отчёт не попадает. */
    public String diagnosticsReport() {
        Context c = ctx;
        if (c == null) return "";
        StringBuilder sb = new StringBuilder();
        sb.append("Вход: ").append(token(c).length() > 0 ? "выполнен (токен есть)" : "не выполнен").append('\n');
        sb.append("Скрипт браузера: ").append(scriptFile().isFile() ? "установлен" : "не установлен").append('\n');
        return sb.toString();
    }

    // ---------------------------------------------------------------- настройки

    @Override
    public List<SettingItem> getSettingsSchema() {
        List<SettingItem> l = new ArrayList<SettingItem>();
        l.add(SettingItem.section("🐙 GitHub"));
        l.add(SettingItem.action("login", "🐙 Войти в GitHub", "Откроет браузер приложения; токен выпустится и сохранится сам, нужен вход в GitHub в профиле браузера"));
        l.add(SettingItem.action("diag", "📤 Отправить диагностику", "Отчёт всех модулей уходит в ветку device-logs репозитория"));
        l.add(SettingItem.toggle("auto_send", "📤 Автоотправка диагностики", "Включено: вывод терминала сам копируется в буфер обмена, а кнопка диагностики отправляет отчёт на GitHub. Выключено: терминал не копируется, диагностика не отправляется", true));
        l.add(SettingItem.action("status", "🩺 Состояние", "Вошли ли в GitHub"));
        l.add(SettingItem.action("logout", "🚪 Выйти", "Удалит сохранённый токен"));
        return l;
    }

    @Override
    public void onSettingChanged(final String key) {
        final Context c = ctx;
        if (c == null) return;
        if ("login".equals(key)) {
            login(c);
        } else if ("status".equals(key)) {
            String s = token(c).length() > 0 ? "Вход в GitHub выполнен" : "Вход в GitHub не выполнен";
            toast(s);
            say(s);
        } else if ("logout".equals(key)) {
            c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("token").apply();
            toast("🚪 Токен удалён");
            say("Выход выполнен");
        } else if ("diag".equals(key)) {
            new Thread(new Runnable() {
                @Override public void run() {
                    String t = DiagnosticsCollector.INSTANCE.collect(c, true);
                    int i = t.lastIndexOf('\n', t.length() - 2);
                    String last = t.substring(i + 1).trim();
                    toast(last);
                    say(last.startsWith("✅") ? "Диагностика отправлена" : "Диагностика не отправлена");
                }
            }, "GitHubDiag").start();
        }
    }

    // ---------------------------------------------------------------- вход

    private static String token(Context c) {
        String t = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("token", "");
        return t == null ? "" : t.trim();
    }

    private static File scriptFile() {
        return new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "UniversalPlugins/BrowserScripts/" + SCRIPT_NAME);
    }

    /** Кладёт скрипт в папку скриптов браузера (если его нет или он изменился). */
    private static boolean installScript() {
        try {
            File f = scriptFile();
            byte[] want = SCRIPT.getBytes("UTF-8");
            if (f.isFile()) {
                InputStream in = new FileInputStream(f);
                try {
                    ByteArrayOutputStream b = new ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
                    if (java.util.Arrays.equals(b.toByteArray(), want)) return true;
                } finally {
                    in.close();
                }
            }
            f.getParentFile().mkdirs();
            FileOutputStream o = new FileOutputStream(f);
            try {
                o.write(want);
            } finally {
                o.close();
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Скрипт кладётся в папку браузера, страница открывается в модуле Browser (профиль 0); если модуля нет или
     * он выключен, страница открывается в браузере системы (токен тогда нужно скопировать вручную).
     * Пока модуль жив, буфер обмена проверяется раз в две секунды до десяти минут.
     */
    private void login(final Context c) {
        final boolean scriptOk = installScript();
        main.post(new Runnable() {
            @Override public void run() {
                boolean opened = false;
                if (scriptOk) {
                    try {
                        IPlugin b = PluginRegistry.INSTANCE.find(c, "Browser");
                        if (b != null) {
                            Map<String, Object> m = new HashMap<String, Object>();
                            m.put("cmd", "open");
                            m.put("url", LOGIN_URL);
                            m.put("profile", Integer.valueOf(0));
                            Object r = b.execute(m);
                            opened = !(r instanceof Boolean) || ((Boolean) r).booleanValue();
                        }
                    } catch (Throwable ignored) { }
                }
                if (!opened) {
                    try {
                        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(LOGIN_URL));
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        c.startActivity(i);
                        say("Модуля браузера нет, открываю системный. Нажмите Generate token и значок копирования");
                    } catch (Throwable t) {
                        toast("⚠️ Не удалось открыть браузер: " + t);
                        return;
                    }
                } else {
                    say("Открываю браузер. Если GitHub попросит подтвердить доступ, подтвердите. Токен выпустится сам");
                }
                startWatch();
            }
        });
    }

    private void startWatch() {
        watchTicks = 0;
        if (watching) return;
        watching = true;
        main.postDelayed(new Runnable() {
            @Override public void run() {
                Context cc = ctx;
                if (cc == null) {
                    watching = false;
                    return;
                }
                if (grabToken(cc)) {
                    watching = false;
                    return;
                }
                if (++watchTicks > 300) {
                    watching = false;
                    say("Токен не получен");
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
            c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("token", s).apply();
            if (Build.VERSION.SDK_INT >= 28) cm.clearPrimaryClip();
            else cm.setPrimaryClip(ClipData.newPlainText("", ""));
            toast("🐙 Вход выполнен");
            say("Вход в GitHub выполнен");
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    // ---------------------------------------------------------------- звук и тосты

    private void say(String text) {
        TextToSpeech t = tts;
        if (t == null || !ttsReady) {
            pendingSpeech = text;
            return;
        }
        t.speak(text, TextToSpeech.QUEUE_FLUSH, null, "gh");
    }

    @Override
    public Bitmap createIcon(int size) {
        Bitmap b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        android.graphics.Canvas c = new android.graphics.Canvas(b);
        android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        float s = size / 96f;
        c.scale(s, s);                                   // дальше координаты в сетке 96×96
        p.setColor(0xFFFFFFFF);
        p.setStyle(android.graphics.Paint.Style.STROKE);
        p.setStrokeWidth(6f);
        p.setStrokeCap(android.graphics.Paint.Cap.ROUND);
        p.setStrokeJoin(android.graphics.Paint.Join.ROUND);
        c.drawLine(30, 28, 30, 68, p);                              // ветки
        c.drawLine(66, 36, 66, 40, p);
        c.drawArc(new android.graphics.RectF(30, 16, 66, 64), 0, 90, false, p);
        c.drawCircle(30, 20, 9, p);
        c.drawCircle(30, 76, 9, p);
        c.drawCircle(66, 27, 9, p);
        return b;
    }

    private void toast(final String text) {
        final Context c = ctx;
        if (c == null || main == null) return;
        main.post(new Runnable() {
            @Override public void run() { im.manus.universalhost.HostToast.show(c, text, Toast.LENGTH_LONG); }
        });
    }
}
