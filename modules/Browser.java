package im.manus.plugins;

import android.accessibilityservice.AccessibilityService;
import android.app.Activity;
import android.app.DownloadManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.Base64;
import android.view.DragEvent;
import android.view.GestureDetector;
import android.view.HapticFeedbackConstants;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.MimeTypeMap;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebBackForwardList;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import im.manus.universalhost.IPlugin;
import im.manus.universalhost.ISettingsProvider;
import im.manus.universalhost.SettingItem;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FilenameFilter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Браузер на WebView: вкладки, отдельные сессии (профили) для входа в разные аккаунты,
 * пользовательские скрипты в духе Tampermonkey.
 *
 * Окно. DEX-модуль не может объявить activity, поэтому браузер живёт внутри окна-контейнера хоста
 * ModuleBrowserActivity: хост зовёт execute("cmd"="createView"), мы возвращаем вид. Окно хоста отдельная задача
 * в списке недавних, без показа поверх блокировки, не пересоздаётся при повороте экрана; хост пробрасывает сюда
 * onActivityResult (выбор файла для загрузки на сайт). Команды хоста: createView, newIntent, back,
 * activityResult, destroyView.
 * Открыть браузер: пункт «Открыть браузер» в настройках модуля или execute({"cmd":"open","url":"...","profile":0}) из другого модуля.
 *
 * Профили. Платформенный WebView не умеет держать несколько хранилищ, поэтому используется Profile API
 * из androidx.webkit (WebViewCompat.setProfile), вызываемый по имени через рефлексию: нужен androidx.webkit
 * в самом приложении-хосте и WebView с поддержкой MULTI_PROFILE. Профиль 1 — обычное хранилище WebView.
 * Если изоляции нет, вкладки профилей 2-6 НЕ открываются (чтобы не смешать аккаунты в одном хранилище).
 *
 * Скрипты. Файлы *.user.js из Загрузки/UniversalPlugins/BrowserScripts, их можно править любым редактором,
 * изменения подхватываются при следующей загрузке страницы. Поддерживаются @match/@include/@exclude/@run-at/@grant/@connect,
 * GM_getValue/setValue/deleteValue/listValues/addValueChangeListener, GM_addStyle, GM_registerMenuCommand,
 * GM_openInTab, GM_setClipboard, GM_xmlhttpRequest (с проверкой @connect), GM_info, объект GM.* (промисы), unsafeWindow.
 * Дополнительно: GM_notification (всплывающая подсказка), GM_download, GM_addElement, GM_getTab/saveTab/getTabs (заглушки).
 * Не поддерживаются: @require, @resource, GM_cookie, выполнение внутри iframe. Скрипты с @run-at document-start
 * вставляются средствами WebView (addDocumentStartJavaScript) до скриптов страницы, а если WebView это не умеет или
 * мост ещё не готов, при завершении загрузки.
 *
 * Интерфейс. Панель вкладок: карточка со снимком страницы, под ним только значок сайта и значок профиля; вкладки можно
 * собирать в группы (долгое нажатие на карточку), группа показывается снимком своей первой вкладки. Профилей шесть.
 * Во всех меню слева значок, потом текст. Полноэкранный режим: системные панели скрыты, нижняя панель браузера прячется
 * при прокрутке вниз. Браузер по настройке открывается с панели вкладок. «Ярлык на рабочий стол» закрепляет значок
 * «Браузер»: окно открывается своей задачей со своим названием и значком в недавних.
 *
 * Карточки вкладок: снимок страницы с крупными значками сайта и профиля поверх него. Вкладки перетаскиваются: вкладка на
 * вкладку создаёт группу, вкладка на группу добавляется в неё, группа на группу вкладывается в неё (вложенность любая); у края
 * карточки вкладка или группа встаёт рядом. Так же и в открытой группе. Пока тянут карточку, снизу выезжает круглая панель с двумя значками без текста: «закрыть» и «на уровень выше» (подержать над ним: панель переходит на уровень выше, перетаскивание продолжается, карточку можно положить там). Группа при этом не расформировывается.
 * Долгое нажатие и отпустить на месте открывает меню. В меню вкладки и в общем меню есть «Нарисовать эскиз»: белой линией
 * пальцем на снимке вкладки в полный размер вкладки; эскиз лежит поверх снимка и хранится отдельно, поэтому не пропадает
 * при обновлении снимка.
 * Закладки: ряд значков сайтов над карточками вкладок. Слева значок профиля, в котором откроются закладки (нажатие выбирает
 * другой профиль; по умолчанию профиль текущей вкладки), справа ⭐ добавляет текущую страницу. Нажатие на значок открывает
 * закладку в новой вкладке, долгое нажатие даёт меню (открыть в другом профиле, в фоне, переименовать, переместить, удалить).
 * Крестиков на карточках вкладок нет: вкладка закрывается смахиванием или из меню долгого нажатия.
 * Значок профиля меняется: эмодзи, номер или своя картинка (меню, «Значки профилей»). Цвет строки состояния берётся со
 * страницы (theme-color или фон). Окно браузера регистрируется в реестре окон хоста, поэтому модуль «Недавние» его показывает.
 *
 * Озвучка. WebView сам не озвучивает speechSynthesis, поэтому при включённой настройке «Озвучка для скриптов»
 * в страницы подставляются window.speechSynthesis и SpeechSynthesisUtterance поверх нативного Android TextToSpeech
 * (события start/end/error приходят из движка). Воспроизведение звука страницей разрешено без касания.
 */
public class Browser implements IPlugin, ISettingsProvider {
    /** Без кадров экрана requestAnimationFrame молчит: запасной таймер не даёт циклам скриптов встать. */
    private static final String RAF_JS = "(function(){var n=window.requestAnimationFrame.bind(window),c=window.cancelAnimationFrame.bind(window),m=new Map(),i=0;"
            + "window.requestAnimationFrame=function(f){var k=++i;function run(t){var e=m.get(k);if(!e)return;m.delete(k);c(e[0]);clearTimeout(e[1]);f(t)}"
            + "m.set(k,[n(run),setTimeout(function(){run(performance.now())},250)]);return k};"
            + "window.cancelAnimationFrame=function(k){var e=m.get(k);if(e){m.delete(k);c(e[0]);clearTimeout(e[1])}}})();";


    private static final String PREFS = "module________";
    private static final String VALUES_PREFS = "module_________values";
    private static final String BROWSER_ACTIVITY = "im.manus.universalhost.BrowserApp";     // активити-псевдоним из манифеста: свой значок и название
    private static final int REQ_PROFILE_IMG = 7312;
    private static final int REQ_FILE = 7311;
    private static final int REQ_BM_IMG = 7313;
    private static final float HUB_ALPHA = 0.62f;
    /** Разрешает масштабирование щипком там, где страница запретила его через viewport. */
    private static final String FORCE_ZOOM_JS =
            "(function(){try{if(window.__zf)return;window.__zf=1;"
            + "function f(){try{var ms=document.querySelectorAll('meta[name=viewport i]');"
            + "for(var i=0;i<ms.length;i++){var m=ms[i],c=m.getAttribute('content')||'',n=c;"
            + "n=n.replace(/user-scalable *= *[^,; ]*/ig,'user-scalable=yes').replace(/maximum-scale *= *[^,; ]*/ig,'maximum-scale=10').replace(/minimum-scale *= *[^,; ]*/ig,'minimum-scale=0.1');"
            + "if(!/user-scalable/i.test(n))n+=(n?',':'')+'user-scalable=yes';"
            + "if(!/maximum-scale/i.test(n))n+=',maximum-scale=10';"
            + "if(n!==c)m.setAttribute('content',n);}}catch(e){}}"
            + "var pend=false;function g(){if(pend)return;pend=true;setTimeout(function(){pend=false;f();},50);}"
            + "f();var o=new MutationObserver(g);"
            + "o.observe(document,{childList:true,subtree:true,attributes:true,attributeFilter:['content']});"
            + "window.addEventListener('load',function(){f();setTimeout(function(){o.disconnect();},3000);});"
            + "}catch(e){}})();";
    /**
     * «Ссылки только через скрипты»: настоящее нажатие на ссылку не выполняет переход (preventDefault в capture на window,
     * раньше обработчиков сайта и скриптов; распространение не останавливаем, поэтому скрипты свои клики получают).
     * Программные клики (a.click() из скриптов, например intent:) не затрагиваются: у них isTrusted == false.
     */
    private static final String LINKS_OFF_JS =
            "(function(){try{if(window.__lo)return;window.__lo=1;"
            + "window.addEventListener('click',function(e){try{if(!e.isTrusted)return;"
            + "var p=e.composedPath?e.composedPath():[e.target];"
            + "for(var i=0;i<p.length;i++){var n=p[i];if(n&&n.nodeType===1&&n.tagName==='A'&&n.hasAttribute('href')){e.preventDefault();return;}}"
            + "}catch(x){}},true);"
            + "}catch(e){}})();";
    /**
     * Загрузки blob:/data:. Запоминаем Blob при URL.createObjectURL (адрес из страницы потом нельзя прочитать вне её,
     * а fetch может запретить CSP) и имя из атрибута download у ссылки, по которой страница запускает скачивание.
     */
    private static final String FAST_SCROLL_CSS =
            "(function(){try{var s=document.createElement('style');s.textContent="
            + "'html,body{scroll-behavior:auto!important;-webkit-overflow-scrolling:touch;overscroll-behavior:none}';"
            + "document.head.appendChild(s);}catch(e){}})();";

    private static final String DL_NAME_JS =
            "(function(){try{if(window.__udn)return;window.__udn=1;window.__udName='';var M={},K=[];"
            + "var oc=URL.createObjectURL,orv=URL.revokeObjectURL;"
            + "URL.createObjectURL=function(b){var u=oc.apply(this,arguments);try{M[u]=b;K.push(u);"
            + "while(K.length>16){delete M[K.shift()];}}catch(e){}return u;};"
            + "URL.revokeObjectURL=function(u){var a=arguments;setTimeout(function(){try{delete M[u];}catch(e){}},60000);return orv.apply(this,a);};"
            + "window.__udBlob=function(u){return M[u];};"
            + "var oa=HTMLAnchorElement.prototype.click;"
            + "HTMLAnchorElement.prototype.click=function(){try{if(this.hasAttribute('download')&&/^(blob|data):/i.test(this.href||''))"
            + "window.__udName=this.getAttribute('download')||'';}catch(e){}return oa.apply(this,arguments);};"
            + "window.addEventListener('click',function(e){try{var p=e.composedPath?e.composedPath():[e.target];"
            + "for(var i=0;i<p.length;i++){var n=p[i];if(n&&n.nodeType===1&&n.tagName==='A'&&n.hasAttribute('download')&&/^(blob|data):/i.test(n.href||'')){"
            + "window.__udName=n.getAttribute('download')||'';return;}}}catch(x){}},true);"
            + "}catch(e){}})();";
    private static final String SCRIPTS_SUBDIR = "UniversalPlugins/BrowserScripts";
    private static final String DEF_HOME = "https://www.google.com/";
    private static final String DEF_SEARCH = "https://www.google.com/search?q=%s";
    private static final String DESKTOP_UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";
    private static final int PROFILES = 6;
    /** Предел вкладок, которые скрипты (GM_openInTab) могут открыть; раньше было 60 и отказ шёл молча. */
    private static final int SCRIPT_TAB_LIMIT = 500;
    private static final String[] PROFILE_DEFAULT_NAMES = {"Основной", "Профиль 2", "Профиль 3", "Профиль 4", "Профиль 5", "Профиль 6"};
    private static final int[] PROFILE_COLORS = {0xFF4FC3F7, 0xFFFFB74D, 0xFF81C784, 0xFFBA68C8, 0xFFE57373, 0xFFFFF176};

    // тёмная тема, белый текст: читается и глазами, и экранным диктором
    private static final int C_BG = 0xFF121212;
    private static final int C_SURFACE = 0xFF1E1E1E;
    private static final int C_SURFACE2 = 0xFF2C2C2C;
    private static final int C_TEXT = 0xFFFFFFFF;
    private static final int C_TEXT2 = 0xFFBDBDBD;
    private static final int C_ACCENT = 0xFF4FC3F7;

    private static final SecureRandom RNG = new SecureRandom();

    private volatile Context ctx;
    private volatile Handler main = new Handler(Looper.getMainLooper());
    private BrowserView view;

    // ---------------------------------------------------------------- IPlugin

    @Override public String getName() { return "Браузер"; }
    public String diagnosticsReport() {
        try {
            byte[] b = java.nio.file.Files.readAllBytes(new File(ctx.getFilesDir(), "browser_fail.log").toPath());
            return "Сбои страниц:\n" + new String(b, "UTF-8");
        } catch (Throwable e) { return "Сбои страниц: не записано"; }
    }
    @Override public int getVersion() { return 1; }
    @Override public String getDescription() {
        return "Браузер: вкладки, отдельные сессии для разных аккаунтов, пользовательские скрипты";
    }
    @Override public String getIconName() { return "ic_launcher"; }

    @Override
    public void init(Context context) {
        ctx = context;
        main = new Handler(Looper.getMainLooper());
    }

    @Override
    public void stop() {
        ctx = null;     // окно браузера живёт своей жизнью в ModuleWakeActivity и закрывается само
        final BrowserView v = view;
        if (v != null && v.isDetached()) {       // удержанный вид без окна: модуль выключают или обновляют, страницы отпускаем
            view = null;
            main.post(new Runnable() {
                @Override public void run() { v.shutdown(); }
            });
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event, AccessibilityService service) { }

    /**
     * Команды от ModuleWakeActivity: createView / newIntent / back / destroyView.
     * Команда другого модуля: {"cmd":"open","url":"https://...","profile":0}.
     */
    @Override
    public Object execute(Map<String, ?> data) {
        if (data == null) return null;
        Object cmd = data.get("cmd");
        if (!(cmd instanceof String)) return null;
        String c = (String) cmd;
        if ("createView".equals(c)) {
            Object a = data.get("activity");
            Object in = data.get("intent");
            if (!(a instanceof Activity)) return null;
            // Окно хоста закрывали (назад) или система его пересоздала: страницы остались живыми в удержанном виде, берём его заново
            if (view != null && view.canReattach()) {
                view.attach((Activity) a, in instanceof Intent ? (Intent) in : null);
                return view;
            }
            if (view != null) view.shutdown();
            BrowserView v = new BrowserView((Activity) a);
            view = v;
            v.start(in instanceof Intent ? (Intent) in : null);
            return v;
        }
        if ("newIntent".equals(c)) {
            Object in = data.get("intent");
            if (view != null && in instanceof Intent) view.handleIntent((Intent) in);
        } else if ("back".equals(c)) {
            if (view != null) view.saveTabs();
        } else if ("activityResult".equals(c)) {
            Object rc = data.get("requestCode");
            Object res = data.get("resultCode");
            Object d = data.get("data");
            if (view != null && rc instanceof Number && res instanceof Number) {
                view.activityResult(((Number) rc).intValue(), ((Number) res).intValue(), d instanceof Intent ? (Intent) d : null);
            }
        } else if ("destroyView".equals(c)) {
            Object a = data.get("activity");
            if (view != null) {
                if (!view.ownedBy(a)) return null;           // уже перехвачено новым окном: старое окно не трогает чужой вид
                if (view.keepAlive()) {
                    view.detach();                           // окно закрыто, вкладки остаются в памяти
                } else {
                    view.shutdown();
                    view = null;
                }
            }
        } else if ("command".equals(c)) {
            // Команда браузеру извне (Micro Gesture через ярлык, ссылку universal://browser/<команда> или broadcast)
            final Object nm = data.get("name");
            final BrowserView bv = view;
            if (bv == null || !(nm instanceof String)) return Boolean.FALSE;
            final String cname = (String) nm;
            main.post(new Runnable() {
                @Override public void run() { bv.runCommand(cname); }
            });
            return Boolean.TRUE;
        } else if ("open".equals(c)) {
            Object u = data.get("url");
            Object p = data.get("profile");
            return Boolean.valueOf(open(u instanceof String ? (String) u : null, p instanceof Number ? ((Number) p).intValue() : 0));
        }
        return null;
    }

    private boolean open(String url, int profile) {
        Context c = ctx;
        if (c == null) {
            toast("Модуль Browser выключен или не запущен");
            return false;
        }
        Intent i = new Intent().setClassName(c.getPackageName(), BROWSER_ACTIVITY)
                .putExtra("module", getName())
                .putExtra("stamp", SystemClock.elapsedRealtime())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (url != null && url.length() > 0) i.putExtra("url", url).putExtra("profile", profile);
        try {
            c.startActivity(i);
            return true;
        } catch (Throwable t) {
            toast("Не удалось открыть браузер: " + t);
            return false;
        }
    }

    /** Значок браузера: синий квадрат с глобусом. Нужен ярлыку и карточке окна в недавних. */
    static Bitmap makeIcon(int px) {
        Bitmap b = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.BLACK);
        c.drawRoundRect(new android.graphics.RectF(0, 0, px, px), px * 0.22f, px * 0.22f, p);
        p.setStyle(Paint.Style.STROKE);
        p.setColor(Color.WHITE);
        p.setStrokeWidth(px * 0.06f);
        float cx = px / 2f, cy = px / 2f, r = px * 0.38f;
        c.drawCircle(cx, cy, r, p);
        c.drawOval(new android.graphics.RectF(cx - r * 0.45f, cy - r, cx + r * 0.45f, cy + r), p);
        c.drawLine(cx - r, cy, cx + r, cy, p);
        return b;
    }

    /** Закрепляет на рабочем столе ярлык «Браузер»: окно хоста открывается своей задачей со своим значком и названием. */
    private void pinShortcut() {
        Context c = ctx;
        if (c == null) {
            toast("Модуль Browser выключен или не запущен");
            return;
        }
        try {
            if (Build.VERSION.SDK_INT < 26) {
                toast("Ярлыки на рабочем столе требуют Android 8 или новее");
                return;
            }
            android.content.pm.ShortcutManager sm = (android.content.pm.ShortcutManager) c.getSystemService(Context.SHORTCUT_SERVICE);
            if (sm == null || !sm.isRequestPinShortcutSupported()) {
                toast("Лаунчер не поддерживает закрепление ярлыков");
                return;
            }
            Intent i = new Intent(Intent.ACTION_VIEW).setClassName(c.getPackageName(), BROWSER_ACTIVITY)
                    .putExtra("module", getName())
                    .putExtra("shortcut", true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            android.content.pm.ShortcutInfo info = new android.content.pm.ShortcutInfo.Builder(c, "browser_main")
                    .setShortLabel("Браузер")
                    .setLongLabel("Браузер")
                    .setIcon(android.graphics.drawable.Icon.createWithBitmap(makeIcon(192)))
                    .setIntent(i)
                    .build();
            sm.requestPinShortcut(info, null);
            toast("Подтвердите добавление ярлыка на рабочий стол");
        } catch (Throwable t) {
            toast("Не удалось создать ярлык: " + t);
        }
    }

    // ---------------------------------------------------------------- настройки (экран в хосте)

    @Override
    public List<SettingItem> getSettingsSchema() {
        List<SettingItem> l = new ArrayList<SettingItem>();
        l.add(SettingItem.section("🌐 Браузер"));
        l.add(SettingItem.action("open", "🚀 Открыть браузер",
                "Окно с вкладками, отдельными сессиями и скриптами. Назад: по истории, потом закрывает окно, вкладки сохраняются"));
        l.add(SettingItem.text("home_url", "🏠 Домашняя страница", "Открывается в новой вкладке", DEF_HOME));
        l.add(SettingItem.text("search_url", "🔎 Поиск", "Адрес поискового запроса, %s подставляется вместо запроса", DEF_SEARCH));
        l.add(SettingItem.text("user_agent", "🕵 User-Agent",
                "Пусто: стандартный (без метки «wv»). Если сайт, например вход Google, не пускает во встроенный браузер, впишите строку мобильного Chrome", ""));
        l.add(SettingItem.toggle("external_commands", "🤲 Команды извне (жесты)",
                "Принимать команды от других приложений, например Micro Gesture: ярлыки «Браузер» в списке ярлыков приложения, ссылки universal://browser/next_tab и broadcast im.manus.universalhost.BROWSER_COMMAND с параметром cmd. Команды: next_tab, prev_tab, tabs, new_tab, close_tab, back, reload, scroll_down, scroll_up, scroll_top, scroll_bottom, hub, fullscreen, close_layer, page:xxx", true));
        l.add(SettingItem.toggle("restore_tabs", "♻ Восстанавливать вкладки", "При следующем открытии вернуть вкладки, которые были открыты", true));
        l.add(SettingItem.choice("restore_mode", "💾 Страницы после перезапуска",
                "Как вернуть вкладки после перезапуска приложения или смерти процесса. Состояние и кэш: история и место на странице, загрузка из кэша WebView. Снимок MHTML: сначала кэш WebView, а если страницы там нет, сохранённый файл; открывается без сети, но это статичный снимок без скриптов; ↻ открывает живую страницу",
                java.util.Arrays.asList("Состояние и кэш WebView", "Снимок MHTML (saveWebArchive)", "Выключено", "Снимок HTML (читается скриптом)"), 0));
        l.add(SettingItem.toggle("keep_screen_on", "💡 Не гасить экран", "Пока открыт браузер", false));
        l.add(SettingItem.toggle("fullscreen", "⛶ Полноэкранный режим",
                "Системные панели скрыты", false));
        l.add(SettingItem.toggle("autohide_dock", "👻 Прятать кнопку при прокрутке",
                "Кнопка прячется, когда страницу листают вниз, и возвращается при прокрутке вверх или в начале страницы", true));
        l.add(SettingItem.toggle("keep_alive", "🔋 Работать с выключенным экраном",
                "Страницы и скрипты не засыпают и держатся в памяти после закрытия окна. Расходует батарею", true));
        l.add(SettingItem.toggle("force_zoom", "🔍 Масштабирование на всех сайтах",
                "Разрешает масштаб щипком и там, где страница запретила его (user-scalable=no); применяется при загрузке страницы", true));
        l.add(SettingItem.toggle("links_by_scripts", "🔗 Ссылки только через скрипты",
                "Браузер сам не обрабатывает нажатие и долгое нажатие на ссылках: не переходит по ним и не показывает свои меню, всё делают пользовательские скрипты. Применяется к новым вкладкам и при загрузке страницы", true));
        l.add(SettingItem.toggle("open_tabs_first", "🗂 Открывать с панели вкладок", "При запуске браузера сначала показывать панель вкладок", true));
        l.add(SettingItem.choice("close_mode", "❌ Закрытие вкладок на панели", "Как закрыть карточку вкладки или группы",
                java.util.Arrays.asList("Двойное нажатие на карточку", "Двойное нажатие на карточку или нажатие на значок сайта",
                        "Только нажатие на значок сайта", "Двойное нажатие на значок сайта"), 0));
        l.add(SettingItem.choice("badge_style", "🏷 Значки на карточках вкладок", "Вид значков сайта и профиля поверх снимка",
                java.util.Arrays.asList("Непрозрачные", "Полупрозрачные", "На тёмном градиенте"), 1));
        l.add(SettingItem.action("pin_shortcut", "📌 Ярлык на рабочий стол",
                "Отдельный значок «Браузер»: окно открывается как самостоятельное приложение со своей карточкой в недавних"));
        l.add(SettingItem.toggle("tts_bridge", "🗣 Озвучка для скриптов",
                "Подставляет в страницы speechSynthesis поверх голоса Android, иначе скрипты в WebView молчат. Применяется при следующей загрузке страницы", true));
        l.add(SettingItem.toggle("ms_bridge", "🎧 Кнопки наушников и шторка для скриптов",
                "Подставляет в страницы navigator.mediaSession поверх системной медиа-сессии: озвучка скриптов слушается на кнопки наушников и часов. Применяется при следующей загрузке страницы", true));

        l.add(SettingItem.section("👤 Профили: отдельные сессии для входа в разные аккаунты"));
        for (int i = 0; i < PROFILES; i++) {
            l.add(SettingItem.text("profile_name_" + i, "Профиль " + (i + 1),
                    i == 0 ? "Обычное хранилище WebView, работает всегда" : "Свои cookies и хранилище, нужна поддержка изоляции",
                    PROFILE_DEFAULT_NAMES[i]));
        }
        l.add(SettingItem.action("isolation_status", "🧱 Проверить изоляцию сессий", "Покажет, работают ли профили 2-6 на этом устройстве"));

        l.add(SettingItem.section("📜 Скрипты"));
        File dir = ScriptStore.dir();
        List<UserScript> scripts = ScriptStore.list();
        l.add(SettingItem.action("scripts_info", "📂 Папка скриптов",
                dir.getPath() + ", найдено скриптов: " + scripts.size() + ". Файлы *.user.js можно править любым редактором"));
        l.add(SettingItem.text("install_url", "🔗 Ссылка на скрипт", "Адрес файла .user.js, например raw.githubusercontent.com/…", ""));
        l.add(SettingItem.action("install", "⬇ Установить или обновить по ссылке", "Скачивает скрипт по ссылке выше в папку скриптов"));
        l.add(SettingItem.action("update_all", "🔄 Обновить все скрипты", "По @downloadURL / @updateURL, только https"));
        l.add(SettingItem.toggle("auto_update", "🤖 Обновлять скрипты сами", "Раз в сутки при открытии браузера", true));
        for (UserScript s : scripts) {
            StringBuilder sum = new StringBuilder(s.runAt);
            List<String> where = s.match.isEmpty() ? s.include : s.match;
            for (int i = 0; i < where.size() && i < 2; i++) sum.append(i == 0 ? ": " : ", ").append(where.get(i));
            if (where.isEmpty()) sum.append(": без @match, не запустится");
            l.add(SettingItem.toggle("script_on:" + s.fileName, s.name + (s.version.length() > 0 ? " " + s.version : ""),
                    sum.toString(), true));
        }
        return l;
    }

    @Override
    public void onSettingChanged(String key) {
        SharedPreferences p = prefs();
        if ("open".equals(key)) {
            open(null, 0);
        } else if ("pin_shortcut".equals(key)) {
            pinShortcut();
        } else if ("isolation_status".equals(key)) {
            toast(Profiles.status());
        } else if ("scripts_info".equals(key)) {
            toast("Папка скриптов: " + ScriptStore.dir().getPath());
        } else if ("install".equals(key)) {
            final String url = p == null ? "" : p.getString("install_url", "").trim();
            new Thread(new Runnable() {
                @Override public void run() { toast(ScriptStore.install(url)); }
            }).start();
        } else if ("update_all".equals(key)) {
            new Thread(new Runnable() {
                @Override public void run() { toast(ScriptStore.updateAll()); }
            }).start();
        } else if ("user_agent".equals(key) || "keep_screen_on".equals(key) || "tts_bridge".equals(key) || "ms_bridge".equals(key) || "fullscreen".equals(key) || "keep_alive".equals(key)) {
            final BrowserView v = view;
            if (v != null) main.post(new Runnable() {
                @Override public void run() { v.applySettingsLive(); }
            });
        }
    }

    @Override
    public Bitmap createIcon(int sizePx) {
        return makeIcon(Math.max(48, sizePx));
    }

    private SharedPreferences prefs() {
        Context c = ctx;
        return c == null ? null : c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private void toast(final String text) {
        final Context c = ctx;
        final Handler h = main;
        if (c == null || h == null) return;
        h.post(new Runnable() {
            @Override public void run() { im.manus.universalhost.HostToast.show(c, text, Toast.LENGTH_LONG); }
        });
    }

    // ---------------------------------------------------------------- общие мелочи

    private static String randHex(int bytes) {
        byte[] b = new byte[bytes];
        RNG.nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format(Locale.ROOT, "%02x", x & 0xff));
        return sb.toString();
    }

    private static String hostOf(String url) {
        if (url == null) return "";
        try {
            String h = Uri.parse(url).getHost();
            return h == null ? "" : h.toLowerCase(Locale.ROOT);
        } catch (Throwable t) {
            return "";
        }
    }

    private static String stripFragment(String url) {
        int i = url.indexOf('#');
        return i < 0 ? url : url.substring(0, i);
    }

    /** JSON, безопасный для вставки в JS: U+2028 и U+2029 в старых движках рвут строковый литерал. */
    private static String forJs(String json) {
        return json.replace(String.valueOf((char) 0x2028), "\\u2028").replace(String.valueOf((char) 0x2029), "\\u2029");
    }

    private static String q(String s) {
        return s == null ? "null" : forJs(JSONObject.quote(s));
    }

    private static int compareVersions(String a, String b) {
        String[] x = a.split("[^0-9]+");
        String[] y = b.split("[^0-9]+");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            long p = 0, r = 0;
            try { if (i < x.length && x[i].length() > 0) p = Long.parseLong(x[i]); } catch (NumberFormatException ignored) { }
            try { if (i < y.length && y[i].length() > 0) r = Long.parseLong(y[i]); } catch (NumberFormatException ignored) { }
            if (p != r) return p > r ? 1 : -1;
        }
        return 0;
    }

    // ---------------------------------------------------------------- сеть

    private static final class Net {
        static byte[] readAll(InputStream in, int max) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (out.size() > max) throw new IOException("ответ больше " + (max / 1024) + " КБ");
            }
            return out.toByteArray();
        }

        /** Скачивает текст (UTF-8), редиректы идут вручную, схема только http/https, при httpsOnly и на редиректах тоже. */
        static String fetchText(String url, int maxBytes, boolean httpsOnly) throws IOException {
            String cur = url;
            for (int hop = 0; hop < 6; hop++) {
                URL u = new URL(cur);
                String proto = u.getProtocol();
                if (!(proto.equals("https") || (!httpsOnly && proto.equals("http")))) throw new IOException("нужна ссылка https");
                HttpURLConnection c = (HttpURLConnection) u.openConnection();
                try {
                    c.setInstanceFollowRedirects(false);
                    c.setConnectTimeout(15000);
                    c.setReadTimeout(20000);
                    c.setRequestProperty("User-Agent", "UniversalBrowser/1");
                    int code = c.getResponseCode();
                    if (code >= 300 && code < 400) {
                        String loc = c.getHeaderField("Location");
                        if (loc == null) throw new IOException("редирект без адреса");
                        cur = new URL(u, loc).toString();
                        continue;
                    }
                    if (code != 200) throw new IOException("HTTP " + code);
                    return new String(readAll(c.getInputStream(), maxBytes), Charset.forName("UTF-8"));
                } finally {
                    c.disconnect();
                }
            }
            throw new IOException("слишком много редиректов");
        }
    }

    // ---------------------------------------------------------------- профили (отдельные сессии)

    private static final class Profiles {
        private static Boolean supportedCache;

        static String backendName(int idx) { return "ub_acc" + idx; }

        /** WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) через рефлексию: androidx.webkit лежит в хосте, не в модуле. */
        static synchronized boolean supported() {
            if (supportedCache != null) return supportedCache.booleanValue();
            boolean ok = false;
            try {
                ClassLoader cl = Browser.class.getClassLoader();
                Class<?> f = Class.forName("androidx.webkit.WebViewFeature", true, cl);
                Object feature = f.getField("MULTI_PROFILE").get(null);
                Method m = f.getMethod("isFeatureSupported", String.class);
                ok = Boolean.TRUE.equals(m.invoke(null, feature));
            } catch (Throwable ignored) {
                ok = false;
            }
            supportedCache = Boolean.valueOf(ok);
            return ok;
        }

        /** Привязывает WebView к профилю; вызывать до первой загрузки. Для профиля 0 ничего не делает. */
        static boolean apply(WebView w, int idx) {
            if (idx <= 0) return true;
            if (!supported()) return false;
            try {
                Class<?> c = Class.forName("androidx.webkit.WebViewCompat", true, Browser.class.getClassLoader());
                c.getMethod("setProfile", WebView.class, String.class).invoke(null, w, backendName(idx));
                return true;
            } catch (Throwable t) {
                return false;
            }
        }

        static String status() {
            if (supported()) return "Отдельные сессии работают: профили 2-6 имеют свои cookies и хранилище";
            return "Отдельные сессии недоступны: в приложении-хосте нет androidx.webkit или WebView устройства не поддерживает "
                    + "профили. Профиль 1 работает, вкладки профилей 2-6 не открываются, чтобы аккаунты не смешались";
        }
    }

    // ---------------------------------------------------------------- пользовательские скрипты

    private static final class UserScript {
        File file;
        String fileName;
        long modified;
        long size;
        String source;
        String name;
        String namespace = "";
        String version = "";
        String description = "";
        String runAt = "document-idle";
        String updateUrl;
        String downloadUrl;
        boolean noFrames;
        final List<String> match = new ArrayList<String>();
        final List<String> include = new ArrayList<String>();
        final List<String> exclude = new ArrayList<String>();
        final List<String> excludeMatch = new ArrayList<String>();
        final List<String> grant = new ArrayList<String>();
        final List<String> connect = new ArrayList<String>();
        final List<String> require = new ArrayList<String>();
        private List<Pattern> matchP, includeP, excludeP;

        String id() { return namespace + "|" + name; }

        static UserScript parse(String fileName, String text) {
            int a = text.indexOf("==UserScript==");
            int b = text.indexOf("==/UserScript==");
            if (a < 0 || b < a) return null;
            UserScript s = new UserScript();
            s.fileName = fileName;
            s.source = text;
            for (String line : text.substring(a + 14, b).split("\r?\n")) {
                String t = line.trim();
                if (!t.startsWith("//")) continue;
                t = t.substring(2).trim();
                if (!t.startsWith("@")) continue;
                int sp = 1;
                while (sp < t.length() && !Character.isWhitespace(t.charAt(sp))) sp++;
                String key = t.substring(1, sp);
                String val = t.substring(sp).trim();
                if (key.equals("name") && s.name == null) s.name = val;
                else if (key.equals("namespace")) s.namespace = val;
                else if (key.equals("version")) s.version = val;
                else if (key.equals("description") && s.description.length() == 0) s.description = val;
                else if (key.equals("match")) s.match.add(val);
                else if (key.equals("include")) s.include.add(val);
                else if (key.equals("exclude")) s.exclude.add(val);
                else if (key.equals("exclude-match")) s.excludeMatch.add(val);
                else if (key.equals("grant")) s.grant.add(val);
                else if (key.equals("connect")) s.connect.add(val.toLowerCase(Locale.ROOT));
                else if (key.equals("require")) s.require.add(val);
                else if (key.equals("run-at")) s.runAt = val;
                else if (key.equals("noframes")) s.noFrames = true;
                else if (key.equals("updateURL")) s.updateUrl = val;
                else if (key.equals("downloadURL")) s.downloadUrl = val;
            }
            if (s.name == null || s.name.length() == 0) {
                s.name = fileName.toLowerCase(Locale.ROOT).endsWith(".user.js") ? fileName.substring(0, fileName.length() - 8) : fileName;
            }
            return s;
        }

        /** @match, затем @include; без обоих скрипт не запускается нигде. */
        synchronized boolean applies(String url) {
            if (matchP == null) {
                matchP = new ArrayList<Pattern>();
                includeP = new ArrayList<Pattern>();
                excludeP = new ArrayList<Pattern>();
                for (String m : match) addIfNotNull(matchP, matchToRegex(m));
                for (String g : include) addIfNotNull(includeP, includeToRegex(g));
                for (String g : exclude) addIfNotNull(excludeP, includeToRegex(g));
                for (String m : excludeMatch) addIfNotNull(excludeP, matchToRegex(m));
            }
            String u = stripFragment(url);
            boolean ok = false;
            for (Pattern p : matchP) if (p.matcher(u).matches()) { ok = true; break; }
            if (!ok) for (Pattern p : includeP) if (hit(p, u)) { ok = true; break; }
            if (!ok) return false;
            for (Pattern p : excludeP) if (hit(p, u)) return false;
            return true;
        }

        /** Регулярки /.../ ищутся в любом месте URL (как в Violentmonkey), глобы и @match сравниваются целиком. */
        private static final java.util.Set<Pattern> REGEX = java.util.Collections.synchronizedSet(
                java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Pattern, Boolean>()));
        private static boolean hit(Pattern p, String u) {
            return REGEX.contains(p) ? p.matcher(u).find() : p.matcher(u).matches();
        }

        private static void addIfNotNull(List<Pattern> l, Pattern p) { if (p != null) l.add(p); }

        private static String glob(String g, String star) {
            StringBuilder sb = new StringBuilder();
            int last = 0;
            for (int i = 0; i < g.length(); i++) {
                if (g.charAt(i) != '*') continue;
                if (i > last) sb.append(Pattern.quote(g.substring(last, i)));
                sb.append(star);
                last = i + 1;
            }
            if (last < g.length()) sb.append(Pattern.quote(g.substring(last)));
            return sb.toString();
        }

        static Pattern matchToRegex(String m) {
            try {
                if (m.equals("<all_urls>")) return Pattern.compile("^https?://.*$", Pattern.CASE_INSENSITIVE);
                int i = m.indexOf("://");
                if (i < 0) return null;
                String scheme = m.substring(0, i);
                String rest = m.substring(i + 3);
                int slash = rest.indexOf('/');
                String host = slash < 0 ? rest : rest.substring(0, slash);
                String path = slash < 0 ? "/*" : rest.substring(slash);
                StringBuilder sb = new StringBuilder("^");
                sb.append(scheme.equals("*") ? "https?" : Pattern.quote(scheme)).append("://");
                if (host.equals("*")) sb.append("[^/]*");
                else if (host.startsWith("*.")) sb.append("(?:[^/]*\\.)?").append(Pattern.quote(host.substring(2)));
                else sb.append(glob(host, "[^/]*"));
                sb.append(glob(path, ".*")).append("$");
                return Pattern.compile(sb.toString(), Pattern.CASE_INSENSITIVE);
            } catch (Throwable t) {
                return null;
            }
        }

        /** @include: /regex/ или /regex/i как есть, иначе glob со звёздочками. */
        static Pattern includeToRegex(String g) {
            try {
                if (g.length() >= 2 && g.startsWith("/") && (g.endsWith("/") || g.endsWith("/i"))) {
                    int end = g.lastIndexOf('/');
                    Pattern rp = Pattern.compile(g.substring(1, end), g.endsWith("/i") ? Pattern.CASE_INSENSITIVE : 0);
                    REGEX.add(rp);
                    return rp;
                }
                return Pattern.compile("^" + glob(g, ".*") + "$", Pattern.CASE_INSENSITIVE);
            } catch (Throwable t) {
                return null;
            }
        }
    }

    private static final class ScriptStore {
        private static final Map<String, UserScript> cache = new HashMap<String, UserScript>();

        @SuppressWarnings("deprecation")
        static File dir() {
            return new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), SCRIPTS_SUBDIR);
        }

        static synchronized List<UserScript> list() {
            List<UserScript> out = new ArrayList<UserScript>();
            File[] fs = dir().listFiles(new FilenameFilter() {
                @Override public boolean accept(File d, String n) { return n.toLowerCase(Locale.ROOT).endsWith(".user.js"); }
            });
            if (fs == null) return out;
            Arrays.sort(fs, new Comparator<File>() {
                @Override public int compare(File a, File b) { return a.getName().compareToIgnoreCase(b.getName()); }
            });
            java.util.HashSet<String> seen = new java.util.HashSet<String>();
            for (File f : fs) {
                String path = f.getAbsolutePath();
                seen.add(path);
                UserScript s = cache.get(path);
                if (s == null || s.modified != f.lastModified() || s.size != f.length()) {
                    s = null;
                    try {
                        if (f.length() <= 2 * 1024 * 1024) {
                            s = UserScript.parse(f.getName(), new String(readFile(f), Charset.forName("UTF-8")));
                        }
                    } catch (IOException ignored) { }
                    if (s != null) {
                        s.file = f;
                        s.modified = f.lastModified();
                        s.size = f.length();
                    }
                    if (s == null) cache.remove(path); else cache.put(path, s);
                }
                if (s != null) out.add(s);
            }
            cache.keySet().retainAll(seen);
            return out;
        }

        private static byte[] readFile(File f) throws IOException {
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            try {
                return Net.readAll(in, 2 * 1024 * 1024);
            } finally {
                in.close();
            }
        }

        private static void writeFile(File f, String text) throws IOException {
            OutputStream out = new FileOutputStream(f);
            try {
                out.write(text.getBytes(Charset.forName("UTF-8")));
            } finally {
                out.close();
            }
        }

        /** Удаляет файл скрипта из папки скриптов (кнопка ✕ на экране «Скрипты»). */
        static synchronized String remove(UserScript s) {
            if (s == null || s.file == null) return "Скрипт не найден";
            String path = s.file.getAbsolutePath();
            boolean ok = s.file.delete();
            cache.remove(path);
            return ok ? "Скрипт удалён: " + s.name : "Не удалось удалить файл " + path + " (нужен доступ ко всем файлам)";
        }

        private static String safeName(String name) {
            String n = name.replaceAll("[^\\p{L}\\p{N}._-]+", "_");
            while (n.startsWith(".")) n = n.substring(1);
            if (n.length() > 60) n = n.substring(0, 60);
            return n.length() == 0 ? "script" : n;
        }

        /** Скачивает скрипт по ссылке в папку скриптов; при совпадении @name+@namespace заменяет существующий файл. */
        static String install(String url) {
            if (url == null || !(url.startsWith("https://") || url.startsWith("http://"))) {
                return "Вставьте ссылку http(s) на файл .user.js";
            }
            try {
                String text = Net.fetchText(url, 2 * 1024 * 1024, false);
                UserScript s = UserScript.parse("x.user.js", text);
                if (s == null) return "Это не скрипт: в файле нет блока ==UserScript==";
                File d = dir();
                if (!d.exists() && !d.mkdirs()) return "Нет доступа к папке " + d + " (нужен доступ ко всем файлам)";
                File target = null;
                for (UserScript e : list()) if (e.id().equals(s.id())) { target = e.file; break; }
                if (target == null) target = new File(d, safeName(s.name) + ".user.js");
                writeFile(target, text);
                return "Скрипт установлен: " + s.name + (s.version.length() > 0 ? " " + s.version : "");
            } catch (IOException e) {
                return "Не удалось установить скрипт: " + e.getMessage();
            }
        }

        static String updateAll() {
            int total = 0, updated = 0, failed = 0;
            for (UserScript s : list()) {
                String u = s.downloadUrl != null ? s.downloadUrl : s.updateUrl;
                if (u == null) continue;
                total++;
                try {
                    String text = Net.fetchText(u, 2 * 1024 * 1024, true);
                    UserScript n = UserScript.parse(s.fileName, text);
                    if (n == null) { failed++; continue; }
                    if (compareVersions(n.version, s.version) > 0) {
                        writeFile(s.file, text);
                        updated++;
                    }
                } catch (IOException e) {
                    failed++;
                }
            }
            if (total == 0) return "Нет скриптов с @downloadURL или @updateURL";
            return "Скрипты: обновлено " + updated + " из " + total + (failed > 0 ? ", ошибок: " + failed : "");
        }
    }

    /** Один запуск скрипта в одной загруженной странице: ключ (nonce) выдаётся странице и проверяется при каждом вызове моста. */
    private static final class Injected {
        final UserScript script;
        final String nonce = randHex(12);
        final String disp = "ud" + randHex(8);
        final String guard = "ug" + randHex(8);
        boolean persistent;     // зарегистрирован как document-start скрипт вкладки: живёт между загрузками страниц
        Injected(UserScript s) { script = s; }
    }

    private static final class MenuCmd {
        final Injected inj;
        final int id;
        final String name;
        MenuCmd(Injected inj, int id, String name) { this.inj = inj; this.id = id; this.name = name; }
    }

    private static String buildInfo(UserScript s) {
        try {
            JSONObject sc = new JSONObject();
            sc.put("name", s.name);
            sc.put("namespace", s.namespace);
            sc.put("version", s.version);
            sc.put("description", s.description);
            sc.put("run-at", s.runAt);
            sc.put("grant", new JSONArray(s.grant));
            sc.put("matches", new JSONArray(s.match));
            sc.put("includes", new JSONArray(s.include));
            sc.put("excludes", new JSONArray(s.exclude));
            sc.put("connects", new JSONArray(s.connect));
            JSONObject info = new JSONObject();
            info.put("script", sc);
            // VOT (ilyhalight) считает «только прокси» любой менеджер, кроме Tampermonkey/Violentmonkey, и гонит перевод через
            // чужой worker вместо прямых запросов к Yandex, которые здесь работают. Только для VOT называемся Tampermonkey.
            boolean votCompat = "vot".equals(s.namespace) && s.name != null && s.name.startsWith("[VOT]");
            info.put("scriptHandler", votCompat ? "Tampermonkey" : "UniversalBrowser");
            info.put("version", "1");
            info.put("isIncognito", false);
            return forJs(info.toString());
        } catch (JSONException e) {
            return "{}";
        }
    }

    /** Исходник скрипта кладётся прямо в тело функции: "use strict" в начале скрипта продолжает работать. */
    private static String buildScript(UserScript s, Injected inj, String bridge) {
        int at = SHIM.indexOf("@@BODY@@");
        String head = fill(SHIM.substring(0, at), s, inj, bridge);
        String tail = fill(SHIM.substring(at + 8), s, inj, bridge);
        return head + s.source + "\n" + tail;
    }

    private static String fill(String t, UserScript s, Injected inj, String bridge) {
        return t.replace("@@BR@@", bridge).replace("@@NO@@", inj.nonce).replace("@@DP@@", inj.disp)
                .replace("@@GD@@", inj.guard).replace("@@INFO@@", buildInfo(s));
    }

    /** JS-прослойка GM_*: собрана из shim.js (проверена под Node). Маркеры @@..@@ подставляет buildScript(). */
    private static final String SHIM =
            "(function(){\n" +
            "var BR='@@BR@@',NO='@@NO@@',DP='@@DP@@',GD='@@GD@@';\n" +
            "var B=window[BR];\n" +
            "if(!B||window[GD])return;\n" +
            "try{Object.defineProperty(window,GD,{value:1,configurable:true});}catch(e){window[GD]=1;}\n" +
            "var info=@@INFO@@;\n" +
            "var menu={},menuN=0,xhr={},xhrN=0,vl={},vlN=0;\n" +
            "function jp(s,d){if(s===null||s===undefined)return d;try{return JSON.parse(s);}catch(e){return d;}}\n" +
            "function GM_getValue(k,d){var r=B.getValue(NO,String(k));return(r===null||r===undefined)?d:jp(r,d);}\n" +
            "function GM_setValue(k,v){B.setValue(NO,String(k),JSON.stringify(v===undefined?null:v));}\n" +
            "function GM_deleteValue(k){B.deleteValue(NO,String(k));}\n" +
            "function GM_listValues(){return jp(B.listValues(NO),[]);}\n" +
            "function GM_addValueChangeListener(k,f){var id=++vlN;vl[id]={k:String(k),f:f};return id;}\n" +
            "function GM_removeValueChangeListener(id){delete vl[id];}\n" +
            "function GM_addStyle(css){var s=document.createElement('style');s.textContent=css;(document.head||document.documentElement).appendChild(s);return s;}\n" +
            "function GM_registerMenuCommand(n,f){var id=++menuN;menu[id]=f;B.registerMenu(NO,id,String(n));return id;}\n" +
            "function GM_unregisterMenuCommand(id){delete menu[id];B.unregisterMenu(NO,id);}\n" +
            "function GM_openInTab(u,o){var bg=false,pr=-1;if(typeof o==='boolean')bg=o;else if(o){if(o.active===false||o.background)bg=true;if(typeof o.profile==='number'&&o.profile>=0)pr=o.profile|0;}if(pr>=0)B.openTabP(NO,String(u),bg,pr);else B.openTab(NO,String(u),bg);return{close:function(){},closed:false};}\n" +
            "GM_openInTab.profiles=function(){return jp(B.profiles(NO),[]);};\n" +
            "GM_openInTab.apps=function(){return jp(B.apps(NO),[]);};\n" +
            "GM_openInTab.darkTheme=function(on){return on===undefined?B.darkGet(NO):B.darkSet(NO,!!on);};\n" +
            "GM_openInTab.voice={armed:function(){return B.voiceArmed(NO);},start:function(){B.voiceStart(NO);},stop:function(){B.voiceStop(NO);},stage:function(n){B.voiceStage(NO,n);}};\n" +
            "function GM_setClipboard(t){B.setClipboard(NO,String(t));}\n" +
            "function GM_log(){try{console.log.apply(console,arguments);}catch(e){}}\n" +
            "function GM_notification(d,t,i,cb){var o=(typeof d==='object'&&d)?d:{text:String(d),title:t,image:i,onclick:cb};B.notif(NO,String(o.title||''),String(o.text||''));if(o.ondone){try{o.ondone();}catch(e){}}}\n" +
            "function GM_download(d,n){var o=(typeof d==='object'&&d)?d:{url:d,name:n};B.dl(NO,String(o.url),String(o.name||''));if(o.onload){setTimeout(function(){try{o.onload();}catch(e){}},0);}return{abort:function(){}};}\n" +
            "function GM_addElement(a,b,c){var p,tag,at;if(typeof a==='string'){p=document.head||document.documentElement;tag=a;at=b;}else{p=a||document.head||document.documentElement;tag=b;at=c;}var e=document.createElement(tag);for(var k in (at||{})){if(k==='textContent')e.textContent=at[k];else e.setAttribute(k,at[k]);}p.appendChild(e);return e;}\n" +
            "function GM_getResourceText(){return null;}\n" +
            "function GM_getResourceURL(){return null;}\n" +
            "function GM_getTab(cb){try{cb({});}catch(e){}}\n" +
            "function GM_saveTab(){}\n" +
            "function GM_getTabs(cb){try{cb({});}catch(e){}}\n" +
            "function u8b64(u8){var bs='';for(var bi=0;bi<u8.length;bi+=8192)bs+=String.fromCharCode.apply(null,u8.subarray(bi,bi+8192));return btoa(bs);}\n" +
            "function GM_xmlhttpRequest(d){\n" +
            "var id=++xhrN;xhr[id]=d;var gone=false;\n" +
            "var send=function(data,b64){B.xhr(NO,id,JSON.stringify({method:String(d.method||'GET').toUpperCase(),url:String(d.url),headers:d.headers||{},data:data,b64:b64,timeout:d.timeout||0,responseType:d.responseType||''}));};\n" +
            "var x=d.data;\n" +
            "if(x===undefined||x===null)send(null,null);\n" +
            "else if(x instanceof ArrayBuffer)send(null,u8b64(new Uint8Array(x)));\n" +
            "else if(ArrayBuffer.isView(x))send(null,u8b64(new Uint8Array(x.buffer,x.byteOffset,x.byteLength)));\n" +
            "else if(typeof Blob!=='undefined'&&x instanceof Blob){x.arrayBuffer().then(function(ab){if(!gone)send(null,u8b64(new Uint8Array(ab)));},function(e){if(!gone)D.x(id,{kind:'error',error:String(e)});});}\n" +
            "else send(String(x),null);\n" +
            "return{abort:function(){if(!gone){gone=true;B.xhrAbort(NO,id);D.x(id,{kind:'abort'});}}};\n" +
            "}\n" +
            "function b64ab(s){var bin=atob(s),n=bin.length,u=new Uint8Array(n);for(var i=0;i<n;i++)u[i]=bin.charCodeAt(i);return u.buffer;}\n" +
            "var D={\n" +
            "m:function(id){var f=menu[id];if(f){try{f();}catch(e){console.error(e);}}},\n" +
            "v:function(k,o,n,r){for(var i in vl){var l=vl[i];if(l.k===k){try{l.f(k,jp(o,undefined),jp(n,undefined),!!r);}catch(e){console.error(e);}}}},\n" +
            "x:function(id,r){\n" +
            "var d=xhr[id];if(!d)return;delete xhr[id];\n" +
            "var resp={readyState:4,status:r.status||0,statusText:r.statusText||'',responseHeaders:r.headers||'',finalUrl:r.finalUrl||d.url,responseText:'',response:null,context:d.context};\n" +
            "if(r.kind==='load'){\n" +
            "if(r.b64!==undefined){var ab=b64ab(r.b64);resp.response=(d.responseType==='blob')?new Blob([ab],{type:r.mime||''}):ab;}\n" +
            "else{resp.responseText=r.text||'';resp.response=(d.responseType==='json')?jp(resp.responseText,null):resp.responseText;}\n" +
            "}\n" +
            "var cb=r.kind==='load'?d.onload:r.kind==='timeout'?d.ontimeout:r.kind==='abort'?d.onabort:d.onerror;\n" +
            "if(r.kind==='error'){resp.error=r.error||'error';try{console.error('[UserScript] GM_xmlhttpRequest: '+d.url+' -> '+resp.error);}catch(e){}}\n" +
            "try{if(d.onreadystatechange)d.onreadystatechange(resp);if(cb)cb(resp);if(d.onloadend)d.onloadend(resp);}catch(e){console.error(e);}\n" +
            "}};\n" +
            "try{Object.defineProperty(window,DP,{value:D,configurable:true});}catch(e){}\n" +
            "function pr(f){return function(){var a=arguments;return new Promise(function(res,rej){try{res(f.apply(null,a));}catch(e){rej(e);}});};}\n" +
            "var GM={info:info,getValue:pr(GM_getValue),setValue:pr(GM_setValue),deleteValue:pr(GM_deleteValue),listValues:pr(GM_listValues),addStyle:pr(GM_addStyle),registerMenuCommand:GM_registerMenuCommand,unregisterMenuCommand:GM_unregisterMenuCommand,openInTab:GM_openInTab,setClipboard:pr(GM_setClipboard),log:GM_log,\n" +
            "xmlHttpRequest:function(d){return new Promise(function(res,rej){var o={};for(var k in d)o[k]=d[k];var l=d.onload,e=d.onerror;o.onload=function(r){if(l)l(r);res(r);};o.onerror=function(r){if(e)e(r);rej(r);};GM_xmlhttpRequest(o);});}};\n" +
            "GM.xmlhttpRequest=GM.xmlHttpRequest;\n" +
            "GM.addValueChangeListener=GM_addValueChangeListener;GM.removeValueChangeListener=GM_removeValueChangeListener;GM.notification=GM_notification;GM.download=GM_download;GM.addElement=GM_addElement;GM.getResourceUrl=pr(GM_getResourceURL);GM.getResourceText=pr(GM_getResourceText);GM.getTab=pr(GM_getTab);GM.saveTab=GM_saveTab;GM.getTabs=pr(GM_getTabs);\n" +
            "GM.getValues=pr(function(o){var r={},i,k;if(Array.isArray(o)){for(i=0;i<o.length;i++)r[o[i]]=GM_getValue(o[i]);}else if(o){for(k in o)r[k]=GM_getValue(k,o[k]);}return r;});\n" +
            "GM.setValues=pr(function(o){for(var k in (o||{}))GM_setValue(k,o[k]);});\n" +
            "GM.deleteValues=pr(function(a){for(var i=0;i<(a||[]).length;i++)GM_deleteValue(a[i]);});\n" +
            "var run=function(GM_info,GM_getValue,GM_setValue,GM_deleteValue,GM_listValues,GM_addValueChangeListener,GM_removeValueChangeListener,GM_addStyle,GM_registerMenuCommand,GM_unregisterMenuCommand,GM_openInTab,GM_setClipboard,GM_xmlhttpRequest,GM_log,GM,unsafeWindow,GM_notification,GM_download,GM_addElement,GM_getResourceText,GM_getResourceURL,GM_getResourceUrl,GM_getTab,GM_saveTab,GM_getTabs){\n" +
            "@@BODY@@\n" +
            "};\n" +
            "try{run.call(window,info,GM_getValue,GM_setValue,GM_deleteValue,GM_listValues,GM_addValueChangeListener,GM_removeValueChangeListener,GM_addStyle,GM_registerMenuCommand,GM_unregisterMenuCommand,GM_openInTab,GM_setClipboard,GM_xmlhttpRequest,GM_log,GM,window,GM_notification,GM_download,GM_addElement,GM_getResourceText,GM_getResourceURL,GM_getResourceURL,GM_getTab,GM_saveTab,GM_getTabs);}catch(e){console.error('[UserScript]',e);}\n" +
            "})();\n";

    /**
     * Подмена speechSynthesis поверх нативного TextToSpeech. Маркер @@TTS@@ заменяется именем моста вкладки.
     * Повторная вставка в тот же документ безвредна (защита __ubTts).
     */
    private static final String TTS_POLYFILL =
            "(function(){var B=window['@@TTS@@'];if(!B||window.__ubTts)return;\n" +
            "function def(o,k,v){try{Object.defineProperty(o,k,{value:v,configurable:true,writable:true});}catch(e){}}\n" +
            "def(window,'__ubTts',1);\n" +
            "var live={},held=[],cnt=0,voices=null,paused=false;\n" +
            "class U extends EventTarget{constructor(t){super();this.text=t===undefined?'':String(t);this.lang='';this.voice=null;this.volume=1;this.rate=1;this.pitch=1;\n" +
            "this.onstart=this.onend=this.onerror=this.onpause=this.onresume=this.onboundary=this.onmark=null;}}\n" +
            "function fire(u,type,err){var e=new Event(type);e.utterance=u;e.charIndex=0;e.elapsedTime=0;e.name='';if(err)e.error=err;\n" +
            "try{if(typeof u['on'+type]==='function')u['on'+type].call(u,e);}catch(x){console.error(x);}try{u.dispatchEvent(e);}catch(x){}}\n" +
            "function any(){for(var k in live)return true;return false;}\n" +
            "var S=new EventTarget();S.onvoiceschanged=null;\n" +
            "S.speak=function(u){var id='@@TTS@@_'+(++cnt);live[id]=u;\n" +
            "B.speak(id,u.text,(u.voice&&u.voice.lang)||u.lang||'',u.rate,u.pitch);};\n" +
            "S.cancel=function(){var l=live;live={};held=[];paused=false;B.cancel();for(var k in l)fire(l[k],'error','canceled');};\n" +
            "S.pause=function(){if(paused||!any())return;paused=true;held=[];for(var k in live)held.push(live[k]);live={};B.cancel();if(held[0])fire(held[0],'pause');};\n" +
            "S.resume=function(){if(!paused)return;paused=false;var h=held;held=[];h.forEach(function(u){S.speak(u);});if(h[0])fire(h[0],'resume');};\n" +
            "S.getVoices=function(){if(voices&&voices.length)return voices;var a=[];try{a=JSON.parse(B.voices());}catch(e){}\n" +
            "voices=a.map(function(v){return{name:v.n,lang:v.l,localService:true,default:false,voiceURI:v.n};});return voices;};\n" +
            "Object.defineProperty(S,'speaking',{get:function(){return any();}});\n" +
            "Object.defineProperty(S,'pending',{get:function(){return false;}});\n" +
            "Object.defineProperty(S,'paused',{get:function(){return paused;}});\n" +
            "def(window,'__ubTtsEv',function(id,kind){\n" +
            "if(kind==='voices'){voices=null;var e=new Event('voiceschanged');try{if(S.onvoiceschanged)S.onvoiceschanged(e);S.dispatchEvent(e);}catch(x){}return;}\n" +
            "var u=live[id];if(!u)return;if(kind!=='start')delete live[id];\n" +
            "fire(u,kind,kind==='error'?'synthesis-failed':null);});\n" +
            "def(window,'SpeechSynthesisUtterance',U);def(window,'speechSynthesis',S);\n" +
            "})();\n";

    /**
     * Подмена navigator.mediaSession (в этом WebView его нет) поверх нативной MediaSession: кнопки наушников, шторка и часы
     * приходят странице как обычные обработчики setActionHandler. Маркер @@MS@@ заменяется именем моста вкладки.
     * Работает только в самой странице (не во фреймах). Повторная вставка безвредна (защита __ubMs).
     */
    private static final String MS_POLYFILL =
            "(function(){var B=window['@@MS@@'];if(!B||window.__ubMs||window.top!==window||navigator.mediaSession)return;\n" +
            "function def(o,k,v){try{Object.defineProperty(o,k,{value:v,configurable:true,writable:true});}catch(e){}}\n" +
            "def(window,'__ubMs',1);\n" +
            "var handlers={},meta=null,state='none',pos=null,timer=0;\n" +
            "function MediaMetadata(i){i=i||{};this.title=i.title==null?'':String(i.title);this.artist=i.artist==null?'':String(i.artist);\n" +
            "this.album=i.album==null?'':String(i.album);this.artwork=i.artwork||[];}\n" +
            "function flush(){timer=0;try{B.update(JSON.stringify({s:state,t:meta?meta.title:'',a:meta?meta.artist:'',al:meta?meta.album:'',\n" +
            "h:Object.keys(handlers),p:pos?{d:+pos.duration||0,r:pos.playbackRate==null?1:+pos.playbackRate,x:+pos.position||0}:null}));}catch(e){}}\n" +
            "function push(){if(!timer)timer=setTimeout(flush,40);}\n" +
            "var MS={setActionHandler:function(a,f){a=String(a);if(typeof f==='function')handlers[a]=f;else delete handlers[a];push();},\n" +
            "setPositionState:function(p){pos=p||null;push();},setCameraActive:function(){},setMicrophoneActive:function(){}};\n" +
            "Object.defineProperty(MS,'metadata',{get:function(){return meta;},set:function(m){meta=m||null;push();},enumerable:true});\n" +
            "Object.defineProperty(MS,'playbackState',{get:function(){return state;},set:function(s){state=String(s);push();},enumerable:true});\n" +
            "def(window,'__ubMsAct',function(a,v){var f=handlers[a];if(!f)return;try{f({action:a,seekTime:v,seekOffset:v});}catch(e){console.error(e);}});\n" +
            "def(window,'MediaMetadata',MediaMetadata);def(navigator,'mediaSession',MS);\n" +
            "})();\n";

    // ---------------------------------------------------------------- вкладка и мелкие вью

    private static final class Tab {
        final int id;
        String url;
        String title = "";
        int profile;
        boolean blocked;
        boolean loading;
        boolean desktop;
        boolean popup;
        int progress = 100;
        WebView wv;
        Bundle saved;
        Bitmap thumb;
        String thumbUrl;      // адрес страницы, для которой сделан снимок thumb
        int voiceStage;       // голосовой чат: 0 нет, 1 ждёт скрипт, 2 диктовка, 3 текст готов
        String voiceHost;     // сайт этого чата
        Bitmap icon;
        String uid = randHex(5);
        String iconHost;
        int bar;                // цвет строки состояния для этой страницы, 0: не определён
        int group;              // 0: вне группы
        long lastUsed;
        boolean keepFiles;      // файлы снимка и значка нужны истории закрытых
        boolean wantSnap;
        String snapUrl;         // вкладка сейчас показывает MHTML-снимок этой страницы (адрес оригинала); null: живая страница
        boolean diskState;      // у вкладки может быть состояние WebView, сохранённое на диск (ubstate/uid.bin)
        boolean cacheOnce;      // первая загрузка после восстановления с диска идёт из кэша WebView, а не из сети
        Bitmap sketch;          // эскиз пальцем поверх снимка: прозрачная картинка с белыми линиями (файл uid_s.png)
        boolean sketchTried;
        Tab opener;
        JsResult pendingJs;
        final String bridgeName = "ub" + randHex(6);
        final String ttsName = "ut" + randHex(6);
        Object ttsDocumentStartScript;
        final String msName = "um" + randHex(6);
        final String dlName = "ud" + randHex(6);      // мост приёма файлов blob:/data: из страницы
        Object msDocumentStartScript;
        final Map<String, Object[]> docStart = new HashMap<String, Object[]>();    // файл скрипта -> {версия, ScriptHandler, Injected}
        final Map<String, Injected> injected = new ConcurrentHashMap<String, Injected>();
        final Map<String, Injected> byScript = new ConcurrentHashMap<String, Injected>();
        final List<MenuCmd> menu = new CopyOnWriteArrayList<MenuCmd>();
        final Map<String, HttpURLConnection> conns = new ConcurrentHashMap<String, HttpURLConnection>();
        final Set<String> aborted = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
        final List<String> consoleLog = new ArrayList<String>();     // ошибки и предупреждения консоли страницы, ошибки GM_xmlhttpRequest: последние 300 строк

        Tab(int id, String url, int profile) {
            this.id = id;
            this.url = url;
            this.profile = profile;
        }

        /** Новая страница: запуски обычных скриптов забываются, document-start скрипты вкладки остаются. */
        void resetScripts() {
            for (Injected i : new ArrayList<Injected>(injected.values())) if (!i.persistent) injected.remove(i.nonce);
            for (Map.Entry<String, Injected> e : new ArrayList<Map.Entry<String, Injected>>(byScript.entrySet())) {
                if (!e.getValue().persistent) byScript.remove(e.getKey());
            }
            menu.clear();
        }

        void clearScripts() {
            injected.clear();
            byScript.clear();
            menu.clear();
            docStart.clear();
        }
    }

    /** Группа вкладок: вкладки ссылаются на неё номером, порядок вкладок общий. */
    private static final class Group {
        final int id;
        String name;
        int lastTabId;          // вкладка группы, из которой вышли в последний раз: её снимок на обложке группы
        int parent;             // группа, в которую вложена эта группа; 0: верхний уровень
        String icon = "";       // значок темы группы (эмодзи) на её карточке; пусто: без значка
        Group(int id, String name) { this.id = id; this.name = name; }
    }

    /** Тонкая полоса над панелью: цвет профиля, поверх неё прогресс загрузки. */
    private static final class Bar extends View {
        private final Paint p = new Paint();
        private int progress = 100;
        private int color = C_ACCENT;

        Bar(Context c) {
            super(c);
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void set(int pr, int col) {
            progress = pr;
            color = col;
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            p.setColor((color & 0x00FFFFFF) | 0x66000000);
            c.drawRect(0, 0, getWidth(), getHeight(), p);
            if (progress < 100) {
                p.setColor(color);
                c.drawRect(0, 0, getWidth() * progress / 100f, getHeight(), p);
            }
        }
    }

    /** Полоса прогресса загрузки: всегда закрашена до доли frac (в отличие от Bar, который при 100% скрывается). */
    private static final class DlBar extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private float frac;
        private int color = C_ACCENT;

        DlBar(Context c) {
            super(c);
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void set(float f, int col) {
            frac = Math.max(0f, Math.min(1f, f));
            color = col;
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            float rad = getHeight() / 2f;
            p.setColor((color & 0x00FFFFFF) | 0x44000000);
            r.set(0, 0, getWidth(), getHeight());
            c.drawRoundRect(r, rad, rad, p);
            if (frac > 0f) {
                p.setColor(color);
                r.set(0, 0, Math.max(getHeight(), getWidth() * frac), getHeight());
                c.drawRoundRect(r, rad, rad, p);
            }
        }
    }

    /** ScrollView с потолком высоты: окна-панели не вылезают за экран. */
    private static final class MaxScroll extends ScrollView {
        private final int maxHeight;

        MaxScroll(Context c, int maxHeight) {
            super(c);
            this.maxHeight = maxHeight;
        }

        @Override protected void onMeasure(int w, int h) {
            super.onMeasure(w, MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST));
        }
    }

    private interface Pick { void on(int index); }

    // ---------------------------------------------------------------- окно браузера (вид внутри ModuleWakeActivity)

    private final class BrowserView extends FrameLayout {
        private Activity act;
        private boolean detached;
        private final SharedPreferences sp;
        private final Handler h = new Handler(Looper.getMainLooper());
        private final float density;
        private final List<Tab> tabs = new ArrayList<Tab>();
        private final ExecutorService pool = Executors.newCachedThreadPool();
        private final FrameLayout column;
        private final LinearLayout dock;
        private final FrameLayout content;
        private final Bar bar;
        private LinearLayout dlPanel;                    // панель загрузок поверх страницы
        private final List<Dl> dls = new ArrayList<Dl>();
        private final Map<String, Xfer> xfers = new ConcurrentHashMap<String, Xfer>();
        private boolean dlTickOn;
        private final EditText urlField;
        private final TextView btnBack, btnFwd, btnReload, btnTabs, btnMenu;
        private Tab cur;
        private int nextId = 1;
        private FrameLayout layer;
        private Runnable layerCancel;
        private View customView;
        private WebChromeClient.CustomViewCallback customCb;
        private int savedUi;
        private boolean backPending;
        private boolean closed;
        private Intent lastHandledIntent;     // тот же Intent повторно (поворот, пересоздание окна) вторую вкладку не открывает
        private ValueCallback<Uri[]> fileCb;
        private String defaultUa;
        private boolean fullscreen, dockHidden, started, wantPanel, tabsPanel, lightBar;
        private final String[] BADGE_NAMES = { "непрозрачные", "полупрозрачные", "растворяются по краям", "полупрозрачные и растворяются по краям" };
        private static final int BADGE_DP = 48;       // размер значков сайта и профиля на карточках вкладок
        private int savedScrollY;                 // положение списка панели вкладок, чтобы после перетаскивания и закрытия он не прыгал в начало
        private Group savedScrollGroup, panelGroup;
        private long savedScrollAt;
        private final List<Object[]> loadDots = new ArrayList<Object[]>();      // {точка загрузки, список вкладок}
        private Tab pendingNew, pendingFrom;      // пустая вкладка, открытая из «поиск и новая вкладка», и вкладка, с которой её открыли
        private ScrollView tabScroll;
        private FrameLayout underLayer;              // панель вкладок под меню вкладки
        private Object dragItem;
        private int dragScrollDir;
        private int pendingProfile = -1;
        private final List<Bookmark> bookmarks = new ArrayList<Bookmark>();
        private boolean bookmarksLoaded;
        private int bmProfile = -1;                 // профиль, в котором открываются закладки; -1: профиль текущей вкладки
        private final Map<Long, Long> bmDead = new HashMap<Long, Long>();   // удалённые закладки: id и время удаления (нужно для синхронизации)
        private long bmOrderStamp;                  // когда порядок закладок менялся в последний раз
        private long bmOpenFolder;                  // открытая папка закладок; 0: верхний уровень
        private boolean bmSyncing, bmDragging;
        private Runnable bmSyncJob;
        private final Map<Integer, Bitmap> profileImgs = new HashMap<Integer, Bitmap>();
        private int scrollAccum;
        private long dockToggleAt;
        private final List<Group> groups = new ArrayList<Group>();
        private int nextGroup = 1;
        private Group openGroup;
        private TextView hub;
        private int newTabGroupHint = -1;     // группа для новой вкладки, если её создают с панели вкладок (-1: группа текущей вкладки)
        private final java.util.Map<String, Long> pixelAt = new java.util.HashMap<String, Long>();
        private boolean startOpen, startForNew;
        private String startDraft;              // текст строки адреса, пока на стартовом экране выбирают профиль: экран пересоздаётся и текст не должен пропасть
        private long pendingBm = -1;
        private final List<View> ringViews = new ArrayList<View>();
        private final List<Runnable> ringActions = new ArrayList<Runnable>();
        private int ringHot = -1;
        private Bitmap glassBmp;          // размытый снимок окна для стеклянных кнопок кольца
        private long glassAt;
        private final Runnable hubReturn = new Runnable() {
            @Override public void run() {
                scrollAccum = 0;
                setDockHidden(false, true);
            }
        };

        BrowserView(Activity a) {
            super(a);
            act = a;
            sp = a.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            density = a.getResources().getDisplayMetrics().density;
            configureWindow();
            setBackgroundColor(C_BG);
            setFocusable(true);
            setFocusableInTouchMode(true);

            column = new FrameLayout(a);
            dock = new LinearLayout(a);
            dock.setOrientation(LinearLayout.VERTICAL);
            content = new FrameLayout(a);
            content.setBackgroundColor(C_BG);
            bar = new Bar(a);

            LinearLayout tool = new LinearLayout(a);
            tool.setOrientation(LinearLayout.HORIZONTAL);
            tool.setGravity(Gravity.CENTER_VERTICAL);
            tool.setBackgroundColor(C_SURFACE);
            tool.setPadding(dp(4), 0, dp(4), 0);

            btnBack = toolButton("‹", "Назад", new View.OnClickListener() {
                @Override public void onClick(View v) { goBackOrClose(); }
            });
            btnFwd = toolButton("›", "Вперёд", new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (cur != null && cur.wv != null && cur.wv.canGoForward()) cur.wv.goForward();
                }
            });
            urlField = new EditText(a);
            urlField.setSingleLine(true);
            urlField.setTextColor(C_TEXT);
            urlField.setHintTextColor(C_TEXT2);
            urlField.setHint("Адрес или запрос");
            urlField.setTextSize(15);
            urlField.setSelectAllOnFocus(true);
            urlField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            urlField.setImeOptions(EditorInfo.IME_ACTION_GO | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
            urlField.setBackground(round(C_SURFACE2, 20, 0, 0));
            urlField.setPadding(dp(14), 0, dp(14), 0);
            urlField.setOnFocusChangeListener(new View.OnFocusChangeListener() {
                @Override public void onFocusChange(View v, boolean focus) {
                    if (cur == null) return;
                    if (focus) {
                        setDockHidden(false, true);
                        urlField.setText(cur.url == null ? "" : cur.url);
                        urlField.selectAll();
                    } else {
                        urlField.setText(displayUrl(cur));
                        hideKeyboard();
                    }
                }
            });
            urlField.setOnEditorActionListener(new TextView.OnEditorActionListener() {
                @Override public boolean onEditorAction(TextView v, int actionId, KeyEvent e) {
                    boolean go = actionId == EditorInfo.IME_ACTION_GO
                            || (e != null && e.getKeyCode() == KeyEvent.KEYCODE_ENTER && e.getAction() == KeyEvent.ACTION_DOWN);
                    if (!go) return false;
                    String text = urlField.getText().toString();
                    urlField.clearFocus();
                    requestFocus();
                    if (cur != null) navigate(cur, text);
                    return true;
                }
            });
            installSwipeOnUrlField();
            btnReload = toolButton("↻", "Обновить", new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (cur == null || cur.wv == null) return;
                    if (cur.loading) cur.wv.stopLoading(); else reloadTab(cur);
                }
            });
            btnTabs = toolButton("📁", "Вкладки", new View.OnClickListener() {
                @Override public void onClick(View v) { openTabsRoot(); }
            });
            btnTabs.setTextSize(16);
            btnTabs.setBackground(pressableFrame());
            btnTabs.setOnLongClickListener(new View.OnLongClickListener() {
                @Override public boolean onLongClick(View v) {
                    newTabGroupHint = -1;
                    if (cur != null) newTab(home(), cur.profile, null, true, cur.group);
                    return true;
                }
            });
            btnMenu = toolButton("⋮", "Меню", new View.OnClickListener() {
                @Override public void onClick(View v) { newTabGroupHint = -1; showMenu(); }
            });

            tool.addView(btnBack, new LinearLayout.LayoutParams(dp(42), dp(52)));
            tool.addView(btnFwd, new LinearLayout.LayoutParams(dp(42), dp(52)));
            LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(0, dp(40), 1f);
            ulp.setMargins(dp(2), 0, dp(2), 0);
            tool.addView(urlField, ulp);
            tool.addView(btnReload, new LinearLayout.LayoutParams(dp(42), dp(52)));
            tool.addView(btnTabs, new LinearLayout.LayoutParams(dp(42), dp(40)));
            tool.addView(btnMenu, new LinearLayout.LayoutParams(dp(42), dp(52)));

            dock.addView(tool, new LinearLayout.LayoutParams(-1, dp(52)));
            dock.setVisibility(View.GONE);          // нижней панели больше нет; её кнопки живут скрытыми, их состояние обновляет refreshUi
            column.addView(content, new FrameLayout.LayoutParams(-1, -1));
            column.addView(dock, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
            column.addView(bar, new FrameLayout.LayoutParams(-1, dp(5), Gravity.TOP));      // было 3dp: строка загрузки чуть толще
            dlPanel = new LinearLayout(a);
            dlPanel.setOrientation(LinearLayout.VERTICAL);
            dlPanel.setVisibility(View.GONE);
            FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(-1, -2, Gravity.TOP);
            dlp.setMargins(dp(8), dp(12), dp(8), 0);
            column.addView(dlPanel, dlp);
            addView(column, new FrameLayout.LayoutParams(-1, -1));
            buildHub();
            loadGroups();
            applyFullscreen();
            try {       // своя карточка в системных «Недавних»: название и значок браузера, а не хоста
                act.setTaskDescription(new android.app.ActivityManager.TaskDescription("Браузер", makeIcon(128), C_BG));
            } catch (Throwable ignored) { }
        }

        // ------------------------------------------------------------ запуск и остановка

        void start(Intent in) {
            restoreTabs();
            cleanGroups();
            if (!tabs.isEmpty()) {
                int ci = Math.max(0, Math.min(tabs.size() - 1, sp.getInt("tabs_cur", 0)));
                selectTab(tabs.get(ci));
            }
            handleIntent(in);
            if (tabs.isEmpty()) newTab(home(), 0, null, true);
            requestFocus();
            started = true;
            flushPanel();
            maybeAutoUpdate();
            h.postDelayed(stateTick, 20000);
        }

        /** Запуск без адреса (ярлык, пункт «Открыть браузер», Недавние): по настройке сначала панель вкладок. */
        private void flushPanel() {
            if (!wantPanel) return;
            wantPanel = false;
            openGroup = null;
            showTabs();
        }

        /**
         * Команда извне: next_tab, prev_tab, tabs, new_tab, close_tab, back, reload, scroll_down, scroll_up,
         * scroll_top, scroll_bottom, hub, fullscreen, close_layer. Имя вида page:xxx уходит странице событием
         * universal-command (detail = xxx): его могут слушать пользовательские скрипты (озвучка и т.п.).
         * Вызывать в потоке интерфейса.
         */
        boolean runCommand(String name) {
            if (name == null || closed || (detached && !name.startsWith("scroll_"))) return false;
            if (!sp.getBoolean("external_commands", true)) return false;
            String n = name.trim().toLowerCase(Locale.ROOT);
            Tab t = cur;
            if (n.equals("next_tab")) { switchTab(1); return true; }
            if (n.equals("prev_tab")) { switchTab(-1); return true; }
            if (n.equals("tabs")) { openTabsRoot(); return true; }
            if (n.equals("new_tab")) { newTabWithStart(); return true; }
            if (n.equals("close_tab")) {
                if (t == null) return false;
                closeTabKeep(t);
                return true;
            }
            if (n.equals("back")) {
                if (canHandleBack()) doBack();
                return true;
            }
            if (n.equals("close_layer")) { closeLayer(false); return true; }
            if (n.equals("hub")) { setDockHidden(!dockHidden, true); return true; }
            if (n.equals("fullscreen")) {
                sp.edit().putBoolean("fullscreen", !sp.getBoolean("fullscreen", false)).apply();
                applyFullscreen();
                return true;
            }
            if (t == null || t.wv == null) return false;
            if (n.equals("reload")) {
                if (t.loading) t.wv.stopLoading(); else reloadTab(t);
                return true;
            }
            if (n.equals("scroll_down")) { jump(t.wv, 1); return true; }
            if (n.equals("scroll_up")) { jump(t.wv, -1); return true; }
            if (n.equals("scroll_top")) { t.wv.pageUp(true); return true; }
            if (n.equals("scroll_bottom")) { t.wv.pageDown(true); return true; }
            if (n.startsWith("page:")) {
                t.wv.evaluateJavascript("try{window.dispatchEvent(new CustomEvent('universal-command',{detail:"
                        + q(n.substring(5)) + "}))}catch(e){}", null);
                return true;
            }
            return false;
        }

        /** Мгновенный прыжок почти на экран, без анимации. */
        @SuppressWarnings("deprecation")
        private void jump(WebView w, int dir) {
            int max = Math.max(0, (int) (w.getContentHeight() * w.getScale()) - w.getHeight());
            w.scrollTo(w.getScrollX(), Math.max(0, Math.min(max, w.getScrollY() + dir * w.getHeight() * 9 / 10)));
        }

        void handleIntent(Intent in) {
            if (in == null) return;
            long stamp = in.getLongExtra("stamp", 0);
            if (stamp != 0 && stamp == sp.getLong("last_stamp", -1)) return;     // тот же запуск после поворота экрана
            sp.edit().putLong("last_stamp", stamp).apply();
            boolean replay = in == lastHandledIntent || (in.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0;
            lastHandledIntent = in;
            long voiceId = in.getLongExtra("bmvoice", 0);
            if (voiceId != 0) {         // кнопка «Голос по кругу»
                if (!replay) voicePress(voiceId, in.getBooleanExtra("bmnext", false));
                if (started) flushPanel();
                return;
            }
            long cycleId = in.getLongExtra("bmcycle", 0);
            if (cycleId != 0) {         // ярлык папки закладок: следующая закладка по кругу
                if (!replay) cycleFolder(cycleId);
                if (started) flushPanel();
                return;
            }
            String url = in.getStringExtra("url");
            String action = in.getAction();
            if (url == null || url.length() == 0) {
                if (Intent.ACTION_VIEW.equals(action) && in.getData() != null) {
                    String d = in.getData().toString();
                    String low = d.toLowerCase(Locale.ROOT);
                    if (low.startsWith("http://") || low.startsWith("https://")) url = d;      // из «Открыть с помощью»: веб-ссылки
                    else if (low.startsWith("content:") || low.startsWith("file:")) url = importLocalPage(in.getData());   // и локальные HTML
                } else if (Intent.ACTION_SEND.equals(action)) {
                    String text = in.getStringExtra(Intent.EXTRA_TEXT);                          // из «Поделиться»: ссылка или текст для поиска
                    if (text != null) {
                        Matcher m = Pattern.compile("https?://\\S+", Pattern.CASE_INSENSITIVE).matcher(text);
                        url = m.find() ? m.group() : text.trim();
                    }
                }
            }
            if (url != null && url.length() > 0 && replay) {
                if (started) flushPanel();      // тот же запуск (Недавние, пересоздание окна): страница уже открыта прежде
                return;
            }
            if (url != null && url.length() > 0) {
                String norm = normalize(url);
                if (norm != null) {
                    wantPanel = false;
                    closeLayer(false);                  // открытая панель вкладок или меню не должны закрывать новую страницу
                    int pr = in.getIntExtra("profile", 0);
                    if (!in.hasExtra("profile") && (Intent.ACTION_SEND.equals(action) || Intent.ACTION_VIEW.equals(action))) pr = -3;   // «Поделиться» и «Открыть с помощью» из других приложений: каждый раз выбор профиля
                    if (pr == -3) {                      // -3: сначала выбор профиля, потом страница открывается в выбранном (меню ссылки Аудиоплеера)
                        final String fnorm = norm;
                        chooseProfile("Открыть в профиле", new Pick() {
                            @Override public void on(int idx) { newTab(fnorm, idx, null, true); }
                        });
                    } else {
                        if (pr == -2) pr = sp.getInt("last_profile", 0);      // -2: профиль, выбранный последним
                        else if (pr < 0) pr = cur != null ? cur.profile : 0;  // -1: в профиле активной вкладки
                        if (pr != 0 && !Profiles.supported()) pr = 0;
                        newTab(norm, pr, null, true);
                    }
                }
            } else if (sp.getBoolean("open_tabs_first", true)) {
                wantPanel = true;
            }
            if (started) flushPanel();
        }

        /** Результат окна выбора файла: страница получает выбранные адреса или null, если выбор отменён. */
        void activityResult(int requestCode, int resultCode, Intent data) {
            if (requestCode == REQ_PROFILE_IMG) {
                final int idx = pendingProfile;
                pendingProfile = -1;
                if (idx >= 0 && resultCode == Activity.RESULT_OK && data != null && data.getData() != null) saveProfileImage(idx, data.getData());
                return;
            }
            if (requestCode == REQ_BM_IMG) {
                final long bmId = pendingBm;
                pendingBm = -1;
                if (bmId >= 0 && resultCode == Activity.RESULT_OK && data != null && data.getData() != null) saveBookmarkImage(bmId, data.getData());
                return;
            }
            if (requestCode != REQ_FILE) return;
            ValueCallback<Uri[]> cb = fileCb;
            fileCb = null;
            if (cb == null) return;
            Uri[] r = null;
            try {
                r = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
            } catch (Throwable ignored) { }
            cb.onReceiveValue(r);
        }

        // ------------------------------------------------------------ удержание страниц в памяти при закрытии окна

        boolean keepAlive() { return sp.getBoolean("keep_alive", true); }

        /** Служба хоста: процесс не засыпает и не выгружается, пока открыт браузер. */
        private void keepService(boolean on) {
            if (on && Build.VERSION.SDK_INT >= 23) try {        // самый частый режим экрана из доступных
                android.view.Display d = act.getWindowManager().getDefaultDisplay();
                android.view.Display.Mode cur = d.getMode(), best = cur;
                for (android.view.Display.Mode m : d.getSupportedModes())
                    if (m.getPhysicalWidth() == cur.getPhysicalWidth() && m.getPhysicalHeight() == cur.getPhysicalHeight()
                            && m.getRefreshRate() > best.getRefreshRate()) best = m;
                android.view.WindowManager.LayoutParams lp = act.getWindow().getAttributes();
                lp.preferredDisplayModeId = best.getModeId();
                act.getWindow().setAttributes(lp);
            } catch (Throwable ignored) { }
            try {
                Context c = act.getApplicationContext();
                Intent i = new Intent().setClassName(c.getPackageName(), "im.manus.universalhost.BrowserKeepService");
                if (on && keepAlive()) { if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i); }
                else c.stopService(i);
            } catch (Throwable ignored) { }
        }

        boolean isDetached() { return detached && !closed; }

        boolean canReattach() { return !closed && keepAlive(); }

        boolean ownedBy(Object a) { return a == null || a == act; }

        /** Окно хоста закрыто: вид снимается с него, вкладки и их WebView остаются живыми и ждут нового окна. */
        void detach() {
            if (closed || detached) return;
            saveTabs();
            for (Tab t : tabs) saveTabState(t, true);       // на случай, если систему убьёт процесс, пока окна нет
            saveSnapshot(cur);
            if (customView != null) hideCustomView();
            if (fileCb != null) { fileCb.onReceiveValue(null); fileCb = null; }
            closeLayer(false);
            urlField.clearFocus();
            try {
                ViewGroup p = (ViewGroup) getParent();
                if (p != null) p.removeView(this);
            } catch (Throwable ignored) { }
            detached = true;
            try { CookieManager.getInstance().flush(); } catch (Throwable ignored) { }
        }

        /** Новое окно хоста: те же вкладки, те же загруженные страницы; WebView получают контекст нового окна. */
        void attach(Activity a, Intent in) {
            act = a;
            detached = false;
            keepService(true);
            for (Tab t : tabs) rebaseContext(t.wv, a);
            configureWindow();
            applyFullscreen();
            applyBar(cur);
            try {
                act.setTaskDescription(new android.app.ActivityManager.TaskDescription("Браузер", makeIcon(128), C_BG));
            } catch (Throwable ignored) { }
            if (cur != null && cur.wv != null && cur.wv.getParent() == null) content.addView(cur.wv, new FrameLayout.LayoutParams(-1, -1));
            handleIntent(in);
            if (tabs.isEmpty()) newTab(home(), 0, null, true);
            requestFocus();
            started = true;
            flushPanel();
        }

        private void rebaseContext(WebView w, Activity a) {
            if (w == null) return;
            try {
                Context c = w.getContext();
                if (c instanceof android.content.MutableContextWrapper) ((android.content.MutableContextWrapper) c).setBaseContext(a);
            } catch (Throwable ignored) { }
        }

        /** Рендерер вкладки не понижается и не убивается системой первым, когда вкладка не на экране. */
        private void applyRendererPolicy(WebView w) {
            if (w == null || Build.VERSION.SDK_INT < 26) return;
            try {
                if (keepAlive()) w.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
                else w.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, true);
            } catch (Throwable ignored) { }
        }

        void shutdown() {
            if (closed) return;
            saveTabs();
            for (Tab t : tabs) saveTabState(t, true);
            closed = true;
            keepService(false);
            voiceAbort();
            voiceHookOff();
            if (fileCb != null) { fileCb.onReceiveValue(null); fileCb = null; }
            closeLayer(false);
            h.removeCallbacksAndMessages(null);
            msRelease();
            for (Tab t : tabs) destroyWebView(t);
            if (tts != null) {
                try { tts.stop(); tts.shutdown(); } catch (Throwable ignored) { }
                tts = null;
                ttsReady = false;
            }
            pool.shutdownNow();
            try { CookieManager.getInstance().flush(); } catch (Throwable ignored) { }
        }

        void applySettingsLive() {
            boolean ttsEnabled = sp.getBoolean("tts_bridge", true);
            keepService(true);
            if (detached && !keepAlive()) {          // удержание выключили, пока окна нет: страницы отпускаем
                view = null;
                shutdown();
                return;
            }
            for (Tab t : tabs) {
                applyUserAgent(t);
                applyRendererPolicy(t.wv);
                if (t.wv != null && !t.blocked) {
                    if (ttsEnabled) {
                        t.wv.addJavascriptInterface(new TtsBridge(t), t.ttsName);
                        installTtsDocumentStart(t, t.wv);
                        injectTtsPolyfill(t);
                    } else {
                        t.wv.removeJavascriptInterface(t.ttsName);
                    }
                    if (sp.getBoolean("ms_bridge", true)) {
                        t.wv.addJavascriptInterface(new MsBridge(t), t.msName);
                        installMsDocumentStart(t, t.wv);
                        injectMsPolyfill(t);
                    } else {
                        t.wv.removeJavascriptInterface(t.msName);
                        if (msTab == t) msRelease();
                    }
                }
            }
            if (sp.getBoolean("keep_screen_on", false)) act.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else act.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            applyFullscreen();
        }
        private Boolean docStartCache;

        /** WebViewFeature.DOCUMENT_START_SCRIPT: скрипт выполняется до скриптов страницы. Нужен androidx.webkit хоста и свежий WebView. */
        private boolean docStartSupported() {
            if (docStartCache != null) return docStartCache.booleanValue();
            boolean ok = false;
            try {
                ClassLoader cl = Browser.class.getClassLoader();
                Class<?> feature = Class.forName("androidx.webkit.WebViewFeature", true, cl);
                String featureName = String.valueOf(feature.getField("DOCUMENT_START_SCRIPT").get(null));
                Method supported = feature.getMethod("isFeatureSupported", String.class);
                ok = Boolean.TRUE.equals(supported.invoke(null, featureName));
            } catch (Throwable ignored) {
                ok = false;
            }
            docStartCache = Boolean.valueOf(ok);
            return ok;
        }

        /** Регистрирует JS, который WebView выполняет в начале каждого нового документа; возвращает ScriptHandler или null. */
        private Object addDocStart(WebView w, String code) {
            if (!docStartSupported()) return null;
            try {
                Class<?> compat = Class.forName("androidx.webkit.WebViewCompat", true, Browser.class.getClassLoader());
                Method add = compat.getMethod("addDocumentStartJavaScript", WebView.class, String.class, Set.class);
                Set<String> all = new HashSet<String>();
                all.add("*");
                try {
                    return add.invoke(null, w, code, all);
                } catch (Throwable first) {
                    Set<String> two = new HashSet<String>();
                    two.add("http://*");
                    two.add("https://*");
                    return add.invoke(null, w, code, two);
                }
            } catch (Throwable ignored) {
                return null;
            }
        }

        private void removeHandle(Object handle) {
            if (handle == null) return;
            try {
                Class<?> sh = Class.forName("androidx.webkit.ScriptHandler", true, Browser.class.getClassLoader());
                sh.getMethod("remove").invoke(handle);
            } catch (Throwable ignored) { }
        }

        /** Регистрирует полифилл до выполнения скриптов сайта. Старые WebView используют fallback из callbacks загрузки. */
        private void installTtsDocumentStart(Tab t, WebView w) {
            if (t.ttsDocumentStartScript != null) return;
            t.ttsDocumentStartScript = addDocStart(w, TTS_POLYFILL.replace("@@TTS@@", t.ttsName));
        }

        /**
         * Скрипты с @run-at document-start вставляются средствами WebView до скриптов страницы (onPageStarted слишком ранний:
         * вызов попадает ещё в старый документ). Вызывается перед загрузкой и после каждой загрузки, список файлов кэшируется.
         */
        private void syncDocStart(Tab t) {
            if (t.wv == null || t.blocked || closed || !docStartSupported()) return;
            Set<String> keep = new HashSet<String>();
            for (UserScript s : ScriptStore.list()) {
                if (!"document-start".equals(s.runAt)) continue;
                if (!sp.getBoolean("script_on:" + s.fileName, true)) continue;
                if (s.match.isEmpty() && s.include.isEmpty()) continue;
                keep.add(s.fileName);
                Long ver = Long.valueOf(s.modified + s.size);
                Object[] cur = t.docStart.get(s.fileName);
                if (cur != null && ver.equals(cur[0])) continue;
                if (cur != null) dropDocStart(t, s.fileName);
                Injected inj = new Injected(s);
                inj.persistent = true;
                String code = "(function(){var B=window['" + t.bridgeName + "'];try{if(!B||window.top!==window||!B.applies('"
                        + inj.nonce + "',location.href))return;}catch(e){return;}\n"
                        + buildScript(s, inj, t.bridgeName) + "\n})();";
                Object handle = addDocStart(t.wv, code);
                if (handle == null) continue;
                t.byScript.put(s.id(), inj);
                t.injected.put(inj.nonce, inj);
                t.docStart.put(s.fileName, new Object[]{ver, handle, inj});
            }
            for (String k : new ArrayList<String>(t.docStart.keySet())) {
                if (!keep.contains(k)) dropDocStart(t, k);
            }
        }

        private void dropDocStart(Tab t, String fileName) {
            Object[] cur = t.docStart.remove(fileName);
            if (cur == null) return;
            removeHandle(cur[1]);
            Injected inj = (Injected) cur[2];
            t.injected.remove(inj.nonce);
            if (t.byScript.get(inj.script.id()) == inj) t.byScript.remove(inj.script.id());
        }

        private void injectTtsPolyfill(Tab t) {
            if (t.wv == null || !sp.getBoolean("tts_bridge", true)) return;
            try { t.wv.evaluateJavascript(TTS_POLYFILL.replace("@@TTS@@", t.ttsName), null); }
            catch (Throwable ignored) { }
        }

        private void installMsDocumentStart(Tab t, WebView w) {
            if (t.msDocumentStartScript != null) return;
            t.msDocumentStartScript = addDocStart(w, MS_POLYFILL.replace("@@MS@@", t.msName));
        }

        private void injectMsPolyfill(Tab t) {
            if (t.wv == null || !sp.getBoolean("ms_bridge", true)) return;
            try { t.wv.evaluateJavascript(MS_POLYFILL.replace("@@MS@@", t.msName), null); }
            catch (Throwable ignored) { }
        }

        private void maybeAutoUpdate() {
            if (!sp.getBoolean("auto_update", true)) return;
            long now = System.currentTimeMillis();
            if (now - sp.getLong("scripts_checked", 0) < 24L * 3600 * 1000) return;
            sp.edit().putLong("scripts_checked", now).apply();
            pool.execute(new Runnable() {
                @Override public void run() {
                    final String r = ScriptStore.updateAll();
                    if (r.startsWith("Скрипты: обновлено 0") || r.startsWith("Нет скриптов")) return;
                    h.post(new Runnable() { @Override public void run() { toast(r); } });
                }
            });
        }

        /** Окно хоста по умолчанию показывается поверх блокировки, включает экран и занимает весь экран: браузеру это не нужно. */
        @SuppressWarnings("deprecation")
        private void configureWindow() {
            Window w = act.getWindow();
            w.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                    | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                    | WindowManager.LayoutParams.FLAG_FULLSCREEN);
            if (Build.VERSION.SDK_INT >= 27) {
                try {
                    act.setShowWhenLocked(false);
                    act.setTurnScreenOn(false);
                } catch (Throwable ignored) { }
            }
            if (sp.getBoolean("keep_screen_on", false)) w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            w.setStatusBarColor(C_BG);
            w.setNavigationBarColor(C_SURFACE);
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            requestFocus();
        }

        // ------------------------------------------------------------ полноэкранный режим

        /** Полноэкранный режим: системные панели скрыты, нижняя панель браузера лежит поверх страницы и прячется при прокрутке. */
        @SuppressWarnings("deprecation")
        private void applyFullscreen() {
            fullscreen = sp.getBoolean("fullscreen", false);
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) content.getLayoutParams();
            lp.bottomMargin = 0;
            content.setLayoutParams(lp);
            applyCutoutMode();
            applySysUi();
            setDockHidden(false, false);
        }

        /**
         * Вырез камеры: по умолчанию система закрашивает чёрным всю полосу над окном (у выреза сверху это и есть «чёрное наложение»
         * вместо полного экрана). В полноэкранном режиме разрешаем окну заходить под вырез по короткому краю.
         */
        private void applyCutoutMode() {
            if (Build.VERSION.SDK_INT < 28) return;
            try {
                Window w = act.getWindow();
                WindowManager.LayoutParams wl = w.getAttributes();
                int mode = fullscreen
                        ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                        : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT;
                if (wl.layoutInDisplayCutoutMode != mode) {
                    wl.layoutInDisplayCutoutMode = mode;
                    w.setAttributes(wl);
                }
            } catch (Throwable ignored) { }
        }

        /** Флаги системных панелей: полный экран или обычный режим со светлыми/тёмными значками в зависимости от цвета строки. */
        @SuppressWarnings("deprecation")
        private void applySysUi() {
            if (customView != null) return;
            int f = 0;
            if (fullscreen) {
                f = View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE;
            } else if (lightBar && Build.VERSION.SDK_INT >= 23) {
                f = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            }
            act.getWindow().getDecorView().setSystemUiVisibility(f);
        }

        /** Строка состояния берёт цвет страницы (theme-color или фон), а не остаётся чёрной полосой над ней. */
        private void applyBar(Tab t) {
            int col = t == null || t.bar == 0 ? C_BG : t.bar;
            lightBar = (0.299f * Color.red(col) + 0.587f * Color.green(col) + 0.114f * Color.blue(col)) > 150f;
            try { act.getWindow().setStatusBarColor(col); } catch (Throwable ignored) { }
            applySysUi();
        }

        private static final String BAR_JS = "(function(){try{var m=document.querySelector('meta[name=theme-color]');var c=m&&m.content;"
                + "if(!c){var e=document.body||document.documentElement;c=getComputedStyle(e).backgroundColor;"
                + "if(!c||c==='transparent'||/rgba\\(.*,\\s*0\\)$/.test(c)){c=getComputedStyle(document.documentElement).backgroundColor;}}"
                + "return c||'';}catch(e){return '';}})()";

        private void probeBar(final Tab t) {
            if (t.wv == null || t.blocked || closed) return;
            try {
                t.wv.evaluateJavascript(BAR_JS, new ValueCallback<String>() {
                    @Override public void onReceiveValue(String v) {
                        int col = parseCssColor(v);
                        t.bar = col;
                        if (t == cur) applyBar(t);
                    }
                });
            } catch (Throwable ignored) { }
        }

        /** #rgb, #rrggbb, rgb(), rgba(); прозрачное или непонятное считается белым фоном страницы. */
        private int parseCssColor(String raw) {
            if (raw == null) return 0xFFFFFFFF;
            String s = raw.replace("\"", "").trim().toLowerCase(Locale.ROOT);
            try {
                if (s.startsWith("#")) return Color.parseColor(s.length() == 4
                        ? "#" + s.charAt(1) + s.charAt(1) + s.charAt(2) + s.charAt(2) + s.charAt(3) + s.charAt(3) : s);
                Matcher m = Pattern.compile("rgba?\\(\\s*(\\d+)[ ,]+(\\d+)[ ,]+(\\d+)(?:[ ,/]+([0-9.]+))?").matcher(s);
                if (m.find()) {
                    float a = m.group(4) == null ? 1f : Float.parseFloat(m.group(4));
                    if (a < 0.5f) return 0xFFFFFFFF;
                    return Color.rgb(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)));
                }
            } catch (Throwable ignored) { }
            return 0xFFFFFFFF;
        }

        private void setDockHidden(boolean hide, boolean animate) {
            if (!sp.getBoolean("autohide_dock", true)) hide = false;
            if (hide && layer != null) hide = false;
            boolean changed = hide != dockHidden;
            dockHidden = hide;
            if (changed) dockToggleAt = SystemClock.uptimeMillis();
            if (hub == null) return;
            h.removeCallbacks(hubReturn);
            hub.animate().cancel();
            if (hide) {
                if (animate) {
                    hub.animate().alpha(0f).setDuration(150).withEndAction(new Runnable() {
                        @Override public void run() { if (dockHidden) hub.setVisibility(View.INVISIBLE); }
                    }).start();
                } else {
                    hub.setAlpha(0f);
                    hub.setVisibility(View.INVISIBLE);
                }
            } else {
                hub.setVisibility(View.VISIBLE);
                if (animate) hub.animate().alpha(HUB_ALPHA).setDuration(150).start();
                else hub.setAlpha(HUB_ALPHA);
            }
        }

        /** Движение пальца по странице: вверх (содержимое едет вниз) прячет нижнюю панель, вниз возвращает. Работает и там, где страница прокручивает свой внутренний блок. */
        private void onSwipe(Tab t, float dy) {
            if (t != cur) return;
            if ((dy > 0) != (scrollAccum > 0)) scrollAccum = 0;
            scrollAccum += Math.round(dy);
            if (scrollAccum > dp(24) && !dockHidden) setDockHidden(true, true);
            else if (scrollAccum < -dp(24) && dockHidden) setDockHidden(false, true);
        }

        /** Возврат к началу страницы возвращает панель. Остальное решает onSwipe; сразу после смены размера страницы событие прокрутки не в счёт. */
        private void onPageScroll(Tab t, int sy, int oy) {
            if (t != cur) return;
            if (sy <= dp(8) && SystemClock.uptimeMillis() - dockToggleAt > 400) {
                scrollAccum = 0;
                if (dockHidden) setDockHidden(false, true);
            }
        }

        // ------------------------------------------------------------ кнопка в центре экрана: нажатие, долгое нажатие, перетаскивание

        private void buildHub() {
            hub = new HubView(act);
            hub.setTextColor(0xFFFFFFFF);
            hub.setTextSize(15);
            hub.setTypeface(hub.getTypeface(), android.graphics.Typeface.BOLD);
            hub.setGravity(Gravity.CENTER);
            hub.setText("📁");
            hub.setBackground(null);      // фон и кольца задаёт HubView по уровню: верхний без фона, основной гладкий, глубже кольца
            ((HubView) hub).setRings(0);
            hub.setAlpha(HUB_ALPHA);
            hub.setClickable(true);
            hub.setFocusable(true);
            hub.setContentDescription("Вкладки");
            hub.setTranslationX(sp.getFloat("hub_dx", 0f));
            hub.setTranslationY(sp.getFloat("hub_dy", 0f));
            addView(hub, new FrameLayout.LayoutParams(dp(78), dp(78), Gravity.CENTER));
            installHubDrop();
            // для экранного диктора: двойное нажатие и долгое двойное нажатие; обычные касания разбирает слушатель ниже
            hub.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { openTabsRoot(); }
            });
            hub.setOnLongClickListener(new View.OnLongClickListener() {
                @Override public boolean onLongClick(View v) {
                    showRing();
                    return true;
                }
            });
            final float slop = ViewConfiguration.get(act).getScaledTouchSlop();
            hub.setOnTouchListener(new View.OnTouchListener() {
                private float downX, downY, startTx, startTy;
                private boolean moved, ringShown, longFired;
                private final Runnable longRun = new Runnable() {
                    @Override public void run() {
                        longFired = true;
                        hub.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                        showRing();
                        ringShown = layer != null;
                    }
                };

                @Override public boolean onTouch(View v, MotionEvent e) {
                    switch (e.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            downX = e.getRawX();
                            downY = e.getRawY();
                            startTx = v.getTranslationX();
                            startTy = v.getTranslationY();
                            moved = false;
                            longFired = false;
                            ringShown = false;
                            h.removeCallbacks(hubReturn);
                            v.animate().cancel();
                            v.setAlpha(1f);
                            v.postDelayed(longRun, ViewConfiguration.getLongPressTimeout());
                            prepareGlass();
                            if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(true);
                            return true;
                        case MotionEvent.ACTION_MOVE: {
                            if (ringShown) {
                                ringHover(e.getRawX(), e.getRawY());
                                return true;
                            }
                            float dx = e.getRawX() - downX;
                            float dy = e.getRawY() - downY;
                            if (!moved && !longFired && (Math.abs(dx) > slop * 2 || Math.abs(dy) > slop * 2)) {
                                moved = true;
                                v.removeCallbacks(longRun);
                            }
                            if (moved) moveHub(startTx + dx, startTy + dy);
                            return true;
                        }
                        case MotionEvent.ACTION_UP:
                            v.removeCallbacks(longRun);
                            v.setAlpha(HUB_ALPHA);
                            if (ringShown) ringRelease(e.getRawX(), e.getRawY());
                            else if (moved) sp.edit().putFloat("hub_dx", v.getTranslationX()).putFloat("hub_dy", v.getTranslationY()).apply();
                            else if (!longFired) openTabsRoot();
                            return true;
                        case MotionEvent.ACTION_CANCEL:
                            v.removeCallbacks(longRun);
                            v.setAlpha(HUB_ALPHA);
                            return true;
                        default:
                            return true;
                    }
                }
            });
        }

        private void moveHub(float tx, float ty) {
            float maxX = Math.max(0f, getWidth() / 2f - dp(39));
            float maxY = Math.max(0f, getHeight() / 2f - dp(39));
            hub.setTranslationX(Math.max(-maxX, Math.min(maxX, tx)));
            hub.setTranslationY(Math.max(-maxY, Math.min(maxY, ty)));
        }

        private void updateHub(Tab t) {
            if (hub == null) return;
            updateHubRings();
            hub.setContentDescription("Вкладки: открыто " + tabs.size() + ", сейчас " + (tabs.indexOf(t) + 1)
                    + ". Долгое нажатие: кнопки управления");
        }

        /** Число вкладок римскими цифрами: подбирается размер, при котором углы рамки текста касаются края круга. */
        private final class HubView extends TextView {
            private final Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint rp = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final android.graphics.Rect rb = new android.graphics.Rect();
            private int rings;
            private int level = -1;        // глубина показанного уровня: 0 верхний (только римские цифры), 1 основной (без колец), дальше кольца
            private boolean bare;          // верхний уровень: без фона, цифры с тёмной обводкой
            private final Paint op = new Paint(Paint.ANTI_ALIAS_FLAG);

            HubView(Context c) {
                super(c);
                tp.setTypeface(android.graphics.Typeface.create(android.graphics.Typeface.SERIF, android.graphics.Typeface.BOLD));
                rp.setStyle(Paint.Style.STROKE);
                op.setStyle(Paint.Style.STROKE);
                op.setStrokeJoin(Paint.Join.ROUND);
                op.setTypeface(tp.getTypeface());
            }

            /**
             * Уровень, который показывает панель (глубина группы): 0, верхний, только распределяет группы по темам: кнопка без фона, одни римские цифры;
             * 1, основной рабочий: кнопка без колец; дальше по одному кольцу на каждый уровень глубже.
             */
            void setRings(int depth) {
                depth = Math.max(0, depth);
                if (depth == level) return;
                level = depth;
                rings = Math.max(0, Math.min(6, depth - 1));
                bare = depth == 0;
                setBackground(bare ? null : round(0xCC000000, 39, 0, 0));
                invalidate();
            }

            @Override protected void onDraw(Canvas c) {
                String s = String.valueOf(getText());
                float d = Math.min(getWidth(), getHeight());
                float cx = getWidth() / 2f, cy = getHeight() / 2f;
                // кольца: одно внутри другого, самое внешнее у края кнопки; цифры вписываются в самое внутреннее
                float step = rings == 0 ? 0f : Math.min(dp(4), d * 0.22f / rings);
                rp.setStrokeWidth(Math.max(1f, step * 0.45f));       // тонкие, но чисто белые кольца
                rp.setColor(0xFFFFFFFF);
                for (int i = 0; i < rings; i++) {
                    c.drawCircle(cx, cy, d / 2f - dp(3) - i * step, rp);
                }
                if (s.length() == 0) return;
                if (s.startsWith("p:")) {       // свой нарисованный значок папки
                    int n = Math.round((d - 2f * (rings == 0 ? 0f : dp(3) + rings * step)) * 0.7f);
                    PathIconView v = new PathIconView(getContext(), s.substring(2), getCurrentTextColor(), true);
                    v.layout(0, 0, n, n);
                    c.save();
                    c.translate(cx - n / 2f, cy - n / 2f);
                    v.draw(c);
                    c.restore();
                    return;
                }
                float inner = d - 2f * (rings == 0 ? 0f : (dp(3) + rings * step));
                tp.setColor(getCurrentTextColor());
                tp.setTextSize(100f);
                tp.getTextBounds(s, 0, s.length(), rb);
                float w = rb.width();
                float hh = rb.height();
                if (w <= 0f || hh <= 0f) return;
                float k = 0.98f * inner / (float) Math.hypot(w, hh);
                tp.setTextSize(100f * k);
                tp.getTextBounds(s, 0, s.length(), rb);
                if (bare) {         // без фона цифры читаются на любой странице благодаря тёмной обводке
                    op.setTextSize(tp.getTextSize());
                    op.setStrokeWidth(Math.max(2f, tp.getTextSize() * 0.12f));
                    op.setColor(0xFF000000);
                    c.drawText(s, cx - rb.exactCenterX(), cy - rb.exactCenterY(), op);
                }
                c.drawText(s, cx - rb.exactCenterX(), cy - rb.exactCenterY(), tp);
            }
        }

        private String roman(int n) {
            if (n <= 0) return "0";
            int[] v = {1000, 900, 500, 400, 100, 90, 50, 40, 10, 9, 5, 4, 1};
            String[] r = {"M", "CM", "D", "CD", "C", "XC", "L", "XL", "X", "IX", "V", "IV", "I"};
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < v.length; i++) {
                while (n >= v[i]) {
                    b.append(r[i]);
                    n -= v[i];
                }
            }
            return b.toString();
        }

        private final class RingItem {
            final String glyph, desc;
            final boolean on;
            final Runnable run;

            RingItem(String glyph, String desc, boolean on, Runnable run) {
                this.glyph = glyph;
                this.desc = desc;
                this.on = on;
                this.run = run;
            }
        }

        /** Полное кольцо значков без текста вокруг кнопки. Можно, не отпуская палец, довести его до значка и отпустить, или нажать значок отдельно. */
        private void showRing() {
            final Tab t = cur;
            if (t == null || hub == null) return;
            final boolean fromTabs = tabsPanel && layer != null;
            newTabGroupHint = fromTabs ? (openGroup == null ? 0 : openGroup.id) : -1;       // новая вкладка из кольца: в группе, открытой на панели
            dropUnder();
            closeLayer(true);
            ringViews.clear();
            ringActions.clear();
            ringHot = -1;
            List<RingItem> items = new ArrayList<RingItem>();
            items.add(new RingItem(t.loading ? "✕" : "↻", t.loading ? "Остановить загрузку" : "Обновить страницу", true, new Runnable() {
                @Override public void run() {
                    if (t.wv == null) return;
                    if (t.loading) t.wv.stopLoading(); else reloadTab(t);
                }
            }));
            items.add(new RingItem("+", "Новая вкладка: поиск, адрес, закладки", true, new Runnable() { @Override public void run() { newTabWithStart(); } }));      // всё открывается в новой вкладке, текущая не меняется
            items.add(new RingItem("✎", "Нарисовать эскиз на снимке вкладки", true, new Runnable() { @Override public void run() {
                final Runnable back0 = fromTabs ? new Runnable() { @Override public void run() {
                    savedScrollAt = SystemClock.uptimeMillis();
                    showTabs();
                } } : null;
                captureThumbThen(t, new Runnable() { @Override public void run() { startSketch(t, back0); } });
            } }));
            items.add(new RingItem("⋮", "Меню", true, new Runnable() { @Override public void run() { showMenu(); } }));

            int[] hp = new int[2];
            int[] mp = new int[2];
            hub.getLocationOnScreen(hp);
            getLocationOnScreen(mp);
            float r = dp(130);
            float half = dp(73) / 2f;
            float cx = hp[0] - mp[0] + hub.getWidth() / 2f;
            float cy = hp[1] - mp[1] + hub.getHeight() / 2f;
            float[][] spots = ringSpots(items.size(), cx, cy, r, half, getWidth(), getHeight());

            FrameLayout l = new FrameLayout(act);
            l.setClickable(true);
            l.setClipChildren(false);
            l.setBackgroundColor(0x66000000);
            l.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { closeLayer(true); }
            });
            for (int i = 0; i < items.size(); i++) {
                final RingItem it = items.get(i);
                TextView v = glyph(it.glyph, C_TEXT);
                v.setTextSize(30);
                v.setBackground(glassBmp != null && SystemClock.uptimeMillis() - glassAt < 5000
                        ? (Drawable) new GlassDrawable(v, glassBmp) : round(0x12202124, 37, 0x80FFFFFF, 1));
                v.setContentDescription(it.desc);
                v.setAlpha(it.on ? 1f : 0.4f);
                v.setClickable(true);
                v.setFocusable(true);
                v.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View x) {
                        if (!it.on) return;
                        closeLayer(false);
                        it.run.run();
                    }
                });
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(73), dp(73), Gravity.TOP | Gravity.START);
                lp.leftMargin = Math.round(cx + spots[i][0] - half);
                lp.topMargin = Math.round(cy + spots[i][1] - half);
                l.addView(v, lp);
                ringViews.add(v);
                ringActions.add(it.on ? it.run : null);
            }
            layer = l;
            // вызвали с панели вкладок и ничего не выбрали: возвращаемся на панель, а не на страницу
            layerCancel = fromTabs ? new Runnable() { @Override public void run() { showTabs(); } } : null;
            addView(l, new FrameLayout.LayoutParams(-1, -1));
            column.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            l.announceForAccessibility("Кнопки управления браузером");
        }

        /**
         * Места значков кольца вокруг кнопки: смещения от центра кнопки в пикселях. Если круг помещается на экране, значки стоят
         * по кругу, первый сверху. У края экрана круг не сдвигается, а перестраивается в дугу по самому длинному свободному
         * участку; если на дуге тесно, остальные значки уходят на следующее кольцо побольше.
         */
        private float[][] ringSpots(int n, float cx, float cy, float r, float half, float w, float h) {
            final int step = 4;
            final int cnt = 360 / step;
            final float margin = half + dp(6);
            final float gap = 2 * half + dp(8);
            float[][] out = new float[n][2];
            int placed = 0;
            for (int k = 0; placed < n && k < 5; k++) {
                float rr = r + k * (2 * half + dp(10));
                boolean[] ok = new boolean[cnt];
                boolean all = true;
                for (int s = 0; s < cnt; s++) {
                    double a = Math.toRadians(s * step);
                    float x = cx + (float) (rr * Math.cos(a));
                    float y = cy + (float) (rr * Math.sin(a));
                    ok[s] = x >= margin && x <= w - margin && y >= margin && y <= h - margin;
                    if (!ok[s]) all = false;
                }
                int left = n - placed;
                double[] ang = null;
                if (all) {
                    int m = Math.min(left, (int) Math.floor(2 * Math.PI * rr / gap));
                    if (m > 0) {
                        ang = new double[m];
                        double start = -Math.PI / 2 + (k % 2 == 1 ? Math.PI / m : 0);
                        for (int i = 0; i < m; i++) ang[i] = start + 2 * Math.PI * i / m;
                    }
                } else {
                    int bestStart = -1, bestLen = 0;
                    for (int s0 = 0; s0 < cnt; s0++) {
                        if (!ok[s0] || ok[(s0 - 1 + cnt) % cnt]) continue;      // начало свободного участка (может переходить через 0)
                        int len = 0;
                        while (len < cnt && ok[(s0 + len) % cnt]) len++;
                        if (len > bestLen) { bestLen = len; bestStart = s0; }
                    }
                    if (bestStart >= 0) {
                        double span = (bestLen - 1) * step;                     // градусов
                        double arcLen = rr * Math.toRadians(span);
                        int m = Math.min(left, (int) Math.floor(arcLen / gap) + 1);
                        if (m > 0) {
                            double mid = bestStart * step + span / 2;
                            double stepA = m > 1 ? Math.min(span / (m - 1), Math.toDegrees(gap * 1.4 / rr)) : 0;
                            double first = mid - stepA * (m - 1) / 2;
                            ang = new double[m];
                            for (int i = 0; i < m; i++) ang[i] = Math.toRadians(first + i * stepA);
                        }
                    }
                }
                if (ang == null) continue;
                for (double a : ang) {
                    out[placed][0] = (float) (rr * Math.cos(a));
                    out[placed][1] = (float) (rr * Math.sin(a));
                    placed++;
                }
            }
            for (int i = placed; i < n; i++) {          // совсем крошечное окно: остаток кладём на первое кольцо подряд
                double a = -Math.PI / 2 + 2 * Math.PI * i / n;
                out[i][0] = (float) (r * Math.cos(a));
                out[i][1] = (float) (r * Math.sin(a));
            }
            return out;
        }

        /** Снимок окна в малом размере и размытие: фон стеклянных кнопок. Снимок делается заранее, при касании кнопки, пока кольца ещё нет. */
        private void prepareGlass() {
            if (Build.VERSION.SDK_INT < 26 || act.getWindow() == null) return;
            try {
                View dv = act.getWindow().getDecorView();
                if (dv.getWidth() <= 0 || dv.getHeight() <= 0) return;
                final Bitmap b = Bitmap.createBitmap(Math.max(8, dv.getWidth() / 8), Math.max(8, dv.getHeight() / 8), Bitmap.Config.ARGB_8888);
                android.view.PixelCopy.request(act.getWindow(), b, new android.view.PixelCopy.OnPixelCopyFinishedListener() {
                    @Override public void onPixelCopyFinished(int result) {
                        if (closed || result != android.view.PixelCopy.SUCCESS) return;
                        try {
                            boxBlur(b, 1);          // слабое размытие: за кнопкой угадывается страница
                            glassBmp = b;
                            glassAt = SystemClock.uptimeMillis();
                        } catch (Throwable ignored) { }
                    }
                }, h);
            } catch (Throwable ignored) { }
        }

        private void boxBlur(Bitmap b, int r) {
            int w = b.getWidth(), hh = b.getHeight();
            int[] px = new int[w * hh];
            int[] tmp = new int[w * hh];
            b.getPixels(px, 0, w, 0, 0, w, hh);
            for (int pass = 0; pass < 2; pass++) {
                int[] src = pass == 0 ? px : tmp;
                int[] dst = pass == 0 ? tmp : px;
                int lw = pass == 0 ? w : hh;           // длина линии
                int lc = pass == 0 ? hh : w;           // число линий
                int step = pass == 0 ? 1 : w;          // шаг внутри линии
                int lstep = pass == 0 ? w : 1;         // шаг между линиями
                int div = 2 * r + 1;
                for (int l = 0; l < lc; l++) {
                    int base = l * lstep;
                    for (int x = 0; x < lw; x++) {
                        int sr = 0, sg = 0, sb = 0;
                        for (int k = -r; k <= r; k++) {
                            int xx = Math.max(0, Math.min(lw - 1, x + k));
                            int c = src[base + xx * step];
                            sr += (c >> 16) & 0xFF;
                            sg += (c >> 8) & 0xFF;
                            sb += c & 0xFF;
                        }
                        dst[base + x * step] = 0xFF000000 | ((sr / div) << 16) | ((sg / div) << 8) | (sb / div);
                    }
                }
            }
            b.setPixels(px, 0, w, 0, 0, w, hh);
        }

        /** Круглая кнопка из стекла: размытый кусок того, что лежит под ней, тёмная вуаль и тонкая светлая кромка. */
        private final class GlassDrawable extends Drawable {
            private final View v;
            private final Bitmap bmp;
            private final Paint bp = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            private final Paint tint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint frost = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Path clip = new Path();
            private final android.graphics.Rect src = new android.graphics.Rect();

            GlassDrawable(View v, Bitmap bmp) {
                this.v = v;
                this.bmp = bmp;
                tint.setColor(0x08000000);
                frost.setColor(0x14FFFFFF);          // лёгкий иней: стекло светлее подложки
                edge.setStyle(Paint.Style.STROKE);
                edge.setStrokeWidth(dp(1) * 1.5f);
                edge.setColor(0x80FFFFFF);
            }

            @Override public void draw(Canvas c) {
                android.graphics.Rect b = getBounds();
                float rad = Math.min(b.width(), b.height()) / 2f;
                clip.reset();
                clip.addCircle(b.exactCenterX(), b.exactCenterY(), rad, Path.Direction.CW);
                View dv = act.getWindow().getDecorView();
                int[] loc = new int[2];
                v.getLocationInWindow(loc);
                float sx = bmp.getWidth() / (float) Math.max(1, dv.getWidth());
                float sy = bmp.getHeight() / (float) Math.max(1, dv.getHeight());
                src.set(Math.round(loc[0] * sx), Math.round(loc[1] * sy), Math.round((loc[0] + v.getWidth()) * sx), Math.round((loc[1] + v.getHeight()) * sy));
                c.save();
                c.clipPath(clip);
                c.drawBitmap(bmp, src, b, bp);
                c.drawCircle(b.exactCenterX(), b.exactCenterY(), rad, tint);
                c.drawCircle(b.exactCenterX(), b.exactCenterY(), rad, frost);
                c.restore();
                c.drawCircle(b.exactCenterX(), b.exactCenterY(), rad - edge.getStrokeWidth() / 2f, edge);
            }
            @Override public void setAlpha(int a) { }
            @Override public void setColorFilter(android.graphics.ColorFilter cf) { }
            @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        }

        private int ringIndexAt(float rx, float ry) {
            int best = -1;
            float bestD = dp(53);
            for (int i = 0; i < ringViews.size(); i++) {
                View v = ringViews.get(i);
                int[] p = new int[2];
                v.getLocationOnScreen(p);
                float d = (float) Math.hypot(rx - (p[0] + v.getWidth() / 2f), ry - (p[1] + v.getHeight() / 2f));
                if (d < bestD) {
                    bestD = d;
                    best = i;
                }
            }
            return best;
        }

        private void ringHover(float rx, float ry) {
            int i = ringIndexAt(rx, ry);
            if (i == ringHot) return;
            if (ringHot >= 0 && ringHot < ringViews.size()) {
                ringViews.get(ringHot).setScaleX(1f);
                ringViews.get(ringHot).setScaleY(1f);
            }
            ringHot = i;
            if (i >= 0) {
                ringViews.get(i).setScaleX(1.25f);
                ringViews.get(i).setScaleY(1.25f);
                try { ringViews.get(i).performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK); } catch (Throwable ignored) { }
            }
        }

        private void ringRelease(float rx, float ry) {
            int i = ringIndexAt(rx, ry);
            if (i < 0 || i >= ringActions.size()) return;       // отпустили не на значке: кольцо остаётся, значок можно нажать
            Runnable a = ringActions.get(i);
            if (a == null) return;
            closeLayer(false);
            a.run();
        }

        // ------------------------------------------------------------ стартовая страница: строка поиска и значки закладок

        private void newTabWithStart() {
            if (cur == null) return;
            final Tab from = cur;
            final int prof = bookmarkTargetProfile();
            if (prof != 0 && !Profiles.supported()) { toast(Profiles.status()); return; }
            captureThumbThen(from, new Runnable() {
                @Override public void run() {
                    // пустая вкладка: домашняя страница не грузится; назад из этого экрана вернёт на прежнюю вкладку
                    Tab nt = newTab("about:blank", prof, null, true, newTabGroup(from));
                    pendingNew = nt;
                    pendingFrom = from;
                    showStart(true, true);
                }
            });
        }

        /**
         * «＋» на экране поиска: сразу открыть новую вкладку с выбранным здесь профилем и введённым адресом или запросом,
         * без второго экрана ввода. Текущая вкладка не меняется. Пустая строка даёт пустую вкладку.
         */
        private void openNewTabFromStart(String text) {
            if (cur == null) return;
            final Tab from = cur;
            final int prof = bookmarkTargetProfile();
            if (prof != 0 && !Profiles.supported()) { toast(Profiles.status()); return; }
            String raw = text == null ? "" : text.trim();
            final String url = raw.length() == 0 ? "about:blank" : normalize(raw);
            if (url == null) return;
            bmProfile = -1;
            captureThumbThen(from, new Runnable() {
                @Override public void run() {
                    closeLayer(false);
                    newTab(url, prof, null, true, newTabGroup(from));        // с панели: в открытой там группе, со страницы: в группе этой вкладки
                }
            });
        }

        /** Введён поисковый запрос, а не адрес сайта (по тем же признакам, что в normalize). */
        private boolean looksLikeSearch(String input) {
            String s = input == null ? "" : input.trim();
            if (s.length() == 0) return false;
            String low = s.toLowerCase(Locale.ROOT);
            if (low.startsWith("about:") || low.startsWith("javascript:") || low.matches("^[a-z][a-z0-9+.-]*://.*")) return false;
            boolean hostLike = s.indexOf(' ') < 0 && !s.endsWith(".")
                    && (s.indexOf('.') > 0 || low.startsWith("localhost") || s.matches("^[0-9.]+(:[0-9]+)?(/.*)?$"));
            return !hostLike;
        }

        /** Адрес подсказок поиска для выбранной в настройках поисковой системы (ответ: [запрос, [подсказки…]]). */
        private String suggestUrl(String q) throws java.io.UnsupportedEncodingException {
            String tpl = sp.getString("search_url", DEF_SEARCH).toLowerCase(Locale.ROOT);
            String e = URLEncoder.encode(q, "UTF-8");
            if (tpl.contains("duckduckgo")) return "https://duckduckgo.com/ac/?type=list&q=" + e;
            if (tpl.contains("yandex")) return "https://suggest.yandex.ru/suggest-ff.cgi?part=" + e;
            if (tpl.contains("bing")) return "https://api.bing.com/osjson.aspx?query=" + e;
            return "https://suggestqueries.google.com/complete/search?client=firefox&q=" + e;
        }

        /** Подсказки поиска под строкой ввода; устаревшие ответы (строка уже изменилась) отбрасываются. */
        private void loadSuggestions(final String q, final int seq, final int[] current, final LinearLayout into) {
            try {
                pool.execute(new Runnable() {
                    @Override public void run() {
                        final List<String> found = new ArrayList<String>();
                        try {
                            JSONArray a = new JSONArray(Net.fetchText(suggestUrl(q), 64 * 1024, true));
                            JSONArray s = a.getJSONArray(1);
                            for (int i = 0; i < s.length() && found.size() < 8; i++) {
                                String x = s.optString(i, "");
                                if (x.length() > 0) found.add(x);
                            }
                        } catch (Throwable ignored) { }
                        h.post(new Runnable() {
                            @Override public void run() {
                                if (closed || seq != current[0] || !into.isAttachedToWindow()) return;
                                into.removeAllViews();
                                for (final String x : found) {
                                    TextView row = label("⌕   " + x, 16, C_TEXT, false);
                                    row.setSingleLine(true);
                                    row.setEllipsize(android.text.TextUtils.TruncateAt.END);
                                    row.setGravity(Gravity.CENTER_VERTICAL);
                                    row.setPadding(dp(18), 0, dp(18), 0);
                                    row.setClickable(true);
                                    row.setFocusable(true);
                                    row.setOnClickListener(new View.OnClickListener() {
                                        @Override public void onClick(View v) {
                                            if (!startForNew) {         // результаты поиска открываются в новой вкладке
                                                openNewTabFromStart(x);
                                                return;
                                            }
                                            closeLayer(false);
                                            if (cur != null) {
                                                applyStartProfile();
                                                navigate(cur, x);
                                            }
                                        }
                                    });
                                    into.addView(row, new LinearLayout.LayoutParams(-1, dp(44)));
                                }
                            }
                        });
                    }
                });
            } catch (Throwable ignored) { }
        }

        /** Выбрали другой профиль на стартовом экране: текущая вкладка остаётся с тем же адресом, но открывается в новом профиле. */
        private void applyStartProfile() {
            if (cur != null && bmProfile >= 0 && bmProfile != cur.profile) switchProfile(cur, bmProfile);
            bmProfile = -1;
        }

        private void switchProfile(Tab t, int profile) {
            if (t == null || t.profile == profile) return;
            if (profile != 0 && !Profiles.supported()) { toast(Profiles.status()); return; }
            boolean isCur = t == cur;
            if (t.wv != null) {
                try {
                    Bundle b = new Bundle();
                    t.wv.saveState(b);              // адрес и история сохраняются, меняется только хранилище сессии
                    t.saved = b;
                } catch (Throwable ignored) { }
                destroyWebView(t);
            }
            t.profile = profile;
            t.blocked = false;
            if (isCur) {
                ensureWebView(t, true);
                if (t.wv != null && t.wv.getParent() == null) content.addView(t.wv, new FrameLayout.LayoutParams(-1, -1));
                if (t.wv != null) t.wv.requestFocus();
            }
            refreshUi();
            saveTabs();
            toast("Профиль вкладки: " + profileName(profile));
        }

        /** Назад из слоя: пустую вкладку из «новая вкладка» убираем и возвращаемся на прежнюю; выбранный профиль применяется к текущей странице. */
        private void leaveLayer() {
            final boolean wasStart = startOpen, wasForNew = startForNew;
            closeLayer(true);
            if (pendingNew != null && cur == pendingNew) {
                Tab nt = pendingNew, from = pendingFrom;
                pendingNew = null;
                pendingFrom = null;
                closeTab(nt);
                if (from != null && tabs.contains(from) && cur != from) selectTab(from);
            } else if (wasStart && !wasForNew && cur != null && bmProfile >= 0 && bmProfile != cur.profile) {
                applyStartProfile();
            }
        }

        /** Обновить стартовую страницу после смены закладки. */
        private void afterBookmarkChange() {
            if (cur != null) showStart(startForNew, false);
        }

        private void showStart(final boolean forNew, boolean keyboard) {
            final Tab t = cur;
            if (t == null) return;
            loadBookmarks();
            if (keyboard) bmOpenFolder = 0;         // свежее открытие начинается с верхнего уровня закладок
            LinearLayout root = new LinearLayout(act);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setPadding(dp(12), dp(16), dp(12), 0);

            final EditText box = new EditText(act);
            box.setSingleLine(true);
            box.setTextColor(C_TEXT);
            box.setHintTextColor(C_TEXT2);
            box.setHint("Поиск или адрес");
            box.setTextSize(17);
            box.setSelectAllOnFocus(true);
            box.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            box.setImeOptions(EditorInfo.IME_ACTION_GO | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
            box.setBackground(round(C_SURFACE2, 24, 0, 0));
            box.setPadding(dp(18), 0, dp(18), 0);
            if (startDraft != null) { box.setText(startDraft); startDraft = null; }
            else if (!forNew && t.url != null) box.setText(t.url);
            else if (forNew && pendingFrom != null && pendingFrom.url != null && !pendingFrom.url.startsWith("about:")) box.setText(pendingFrom.url);      // адрес прежней вкладки: можно дублировать или стереть (при фокусе выделяется весь)
            box.setOnEditorActionListener(new TextView.OnEditorActionListener() {
                @Override public boolean onEditorAction(TextView v, int actionId, KeyEvent e) {
                    boolean go = actionId == EditorInfo.IME_ACTION_GO
                            || (e != null && e.getKeyCode() == KeyEvent.KEYCODE_ENTER && e.getAction() == KeyEvent.ACTION_DOWN);
                    if (!go) return false;
                    String text = box.getText().toString();
                    if (!forNew && looksLikeSearch(text)) {         // результаты поиска открываются в новой вкладке
                        openNewTabFromStart(text);
                        return true;
                    }
                    closeLayer(false);
                    if (cur != null) {
                        applyStartProfile();
                        navigate(cur, text);
                    }
                    return true;
                }
            });
            root.addView(box, new LinearLayout.LayoutParams(-1, dp(52)));

            // подсказки поиска под строкой: появляются по мере ввода
            final LinearLayout sug = new LinearLayout(act);
            sug.setOrientation(LinearLayout.VERTICAL);
            root.addView(sug, new LinearLayout.LayoutParams(-1, -2));
            final int[] sugSeq = new int[1];
            final Runnable[] sugJob = new Runnable[1];
            box.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
                @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
                @Override public void afterTextChanged(Editable s) {
                    final String q = s.toString().trim();
                    final int my = ++sugSeq[0];
                    if (sugJob[0] != null) h.removeCallbacks(sugJob[0]);
                    if (q.length() == 0 || q.indexOf("://") > 0) { sug.removeAllViews(); return; }
                    sugJob[0] = new Runnable() {
                        @Override public void run() { loadSuggestions(q, my, sugSeq, sug); }
                    };
                    h.postDelayed(sugJob[0], 220);
                }
            });

            final int sel = bookmarkTargetProfile();
            List<View> cells = new ArrayList<View>();

            final BmDrag drag = new BmDrag(new Runnable() {
                @Override public void run() { showStart(forNew, false); }
            });
            if (bmOpenFolder != 0) {            // внутри папки: «‹» ведёт наверх, и на него же можно бросить закладку, чтобы вынуть её
                TextView up = glyph("‹", C_TEXT);
                up.setTextSize(30);
                up.setBackground(round(C_SURFACE2, 28, 0, 0));
                up.setClickable(true);
                up.setFocusable(true);
                up.setContentDescription("Из папки наверх. Сюда можно перетащить закладку, чтобы вынуть её из папки");
                up.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        bmOpenFolder = 0;
                        showStart(forNew, false);
                    }
                });
                drag.addTarget(up, null);
                cells.add(up);

                TextView loop = glyph("🔁", C_TEXT);      // то же действие, что у кнопки пульта и ярлыка папки
                loop.setBackground(round(C_SURFACE2, 28, C_TEXT, 2));
                loop.setClickable(true);
                loop.setFocusable(true);
                loop.setContentDescription("Запуск по кругу: открыть следующую закладку этой папки");
                final long folderId = bmOpenFolder;
                loop.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (forNew && cur != null) cycleFolderHere(folderId); else cycleFolder(folderId);
                    }
                });
                cells.add(loop);
            }
            final Map<View, View> marks = new HashMap<View, View>();      // значок закладки -> значок её профиля
            for (final Bookmark b : visibleBookmarks()) {
                View ic = bookmarkIcon(b, 56);
                ic.setClickable(true);
                ic.setFocusable(true);
                ic.setContentDescription(b.folder ? "Папка: " + b.title
                        : "Закладка: " + b.title + ", " + hostOf(b.url) + (b.pp >= 0 ? ", профиль " + profileName(b.pp) : ""));
                Runnable tap = new Runnable() {
                    @Override public void run() {
                        if (b.folder) {
                            bmOpenFolder = b.id;
                            showStart(forNew, false);
                        } else if (forNew && cur != null) {
                            closeLayer(false);
                            applyStartProfile();
                            if (b.pp >= 0) switchProfile(cur, b.pp);
                            navigate(cur, b.url);         // новая вкладка сразу открывает закладку, пустой вкладки не остаётся
                        } else {
                            openBookmark(b, bookmarkProfile(b), true);
                        }
                    }
                };
                Runnable menu = new Runnable() {
                    @Override public void run() {
                        startForNew = forNew;
                        if (b.folder) showFolderMenu(b); else showBookmarkMenu(b);
                    }
                };
                drag.bind(ic, b, tap, menu);
                cells.add(ic);
                if (!b.folder && b.pp >= 0) {      // значок только у закладки со своим профилем
                    View mark = profileBadge(b.pp, 28);
                    mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);      // профиль уже назван в описании закладки
                    marks.put(ic, mark);
                }
            }

            TextView plus = glyph("⭐", C_TEXT);
            plus.setBackground(round(C_SURFACE2, 28, 0, 0));
            plus.setClickable(true);
            plus.setFocusable(true);
            plus.setContentDescription("Добавить текущую страницу в закладки");
            plus.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    addBookmark(cur);
                    showStart(forNew, false);
                }
            });
            cells.add(plus);

            ScrollView sv = new ScrollView(act);
            LinearLayout grid = new LinearLayout(act);
            grid.setOrientation(LinearLayout.VERTICAL);
            grid.setPadding(0, dp(16), 0, dp(24));
            sv.addView(grid, new ViewGroup.LayoutParams(-1, -2));
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-1, -2);
            plp.topMargin = dp(12);
            root.addView(profilePanel(sel, forNew, box), plp);
            final int cols = 4;
            LinearLayout row = null;
            for (int i = 0; i < cells.size(); i++) {
                if (i % cols == 0) {
                    row = new LinearLayout(act);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    grid.addView(row, new LinearLayout.LayoutParams(-1, -2));
                }
                FrameLayout cell = new FrameLayout(act);
                cell.addView(cells.get(i), new FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER));
                View mark = marks.get(cells.get(i));
                if (mark != null) {             // в правом нижнем углу значка; нажатие проходит к закладке
                    mark.setTranslationX(dp(20));
                    mark.setTranslationY(dp(20));
                    cell.addView(mark, new FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER));
                }
                row.addView(cell, new LinearLayout.LayoutParams(0, dp(76), 1f));
            }
            while (row != null && row.getChildCount() < cols) row.addView(new View(act), new LinearLayout.LayoutParams(0, dp(76), 1f));
            root.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1f));

            showLayer(root, true, null, "Поиск и закладки");
            startOpen = true;
            startForNew = forNew;
            if (keyboard) {
                box.requestFocus();
                box.postDelayed(new Runnable() {
                    @Override public void run() {
                        try {
                            ((InputMethodManager) act.getSystemService(Context.INPUT_METHOD_SERVICE)).showSoftInput(box, InputMethodManager.SHOW_IMPLICIT);
                        } catch (Throwable ignored) { }
                    }
                }, 200);
            }
        }

        /**
         * Профили на экране закладок: значки того же размера, что и закладки, с названиями, в общей рамке.
         * Выбранный отмечен толстой рамкой, галочкой и жирным названием (видно и на чёрно-белом экране).
         */
        private View profilePanel(final int sel, final boolean forNew, final EditText box) {
            final HorizontalScrollView hs = new HorizontalScrollView(act);
            hs.setHorizontalScrollBarEnabled(false);
            hs.setBackground(round(Color.TRANSPARENT, 24, C_TEXT2, 1));
            hs.setPadding(dp(4), dp(4), dp(4), dp(4));
            LinearLayout r = new LinearLayout(act);
            r.setOrientation(LinearLayout.HORIZONTAL);
            hs.addView(r, new ViewGroup.LayoutParams(-2, -2));
            View chosen = null;
            for (int i = 0; i < PROFILES; i++) {
                final int idx = i;
                final boolean on = idx == sel;
                final boolean ok = idx == 0 || Profiles.supported();
                LinearLayout tile = new LinearLayout(act);
                tile.setOrientation(LinearLayout.VERTICAL);
                tile.setGravity(Gravity.CENTER_HORIZONTAL);
                tile.setPadding(dp(4), dp(8), dp(4), dp(6));
                if (on) tile.setBackground(round(C_SURFACE2, 20, C_TEXT, 3));
                tile.addView(profileBadge(idx, 56), new LinearLayout.LayoutParams(dp(56), dp(56)));
                TextView name = new TextView(act);
                name.setText((on ? "✔ " : "") + profileName(idx));
                name.setTextColor(on ? C_TEXT : C_TEXT2);
                if (on) name.setTypeface(name.getTypeface(), android.graphics.Typeface.BOLD);
                name.setTextSize(12);
                name.setGravity(Gravity.CENTER);
                name.setSingleLine(true);
                name.setEllipsize(android.text.TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(-1, -2);
                nlp.topMargin = dp(4);
                tile.addView(name, nlp);
                if (!ok) tile.setAlpha(0.4f);
                tile.setClickable(true);
                tile.setFocusable(true);
                tile.setContentDescription("Профиль: " + profileName(idx) + (on ? ", выбран" : "")
                        + (ok ? "" : ", недоступен, нет изоляции сессий"));
                tile.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (!ok) { toast(Profiles.status()); return; }
                        bmProfile = idx;
                        sp.edit().putInt("last_profile", idx).apply();
                        startDraft = box.getText().toString();
                        showStart(forNew, false);
                    }
                });
                r.addView(tile, new LinearLayout.LayoutParams(dp(78), -2));
                if (on) chosen = tile;
            }
            final View show = chosen;
            if (show != null) hs.post(new Runnable() {
                @Override public void run() { hs.scrollTo(Math.max(0, show.getLeft() - (hs.getWidth() - show.getWidth()) / 2), 0); }
            });
            return hs;
        }

        /** Своя картинка для значка закладки: квадрат из середины выбранной картинки. */
        private void saveBookmarkImage(final long id, final Uri uri) {
            loadBookmarks();
            Bookmark found = null;
            for (Bookmark x : bookmarks) if (x.id == id) found = x;
            if (found == null) return;
            final Bookmark b = found;
            try {
                pool.execute(new Runnable() {
                    @Override public void run() {
                        try {
                            InputStream in = act.getContentResolver().openInputStream(uri);
                            byte[] data;
                            try {
                                data = Net.readAll(in, 12 * 1024 * 1024);
                            } finally {
                                if (in != null) in.close();
                            }
                            BitmapFactory.Options bo = new BitmapFactory.Options();
                            bo.inJustDecodeBounds = true;
                            BitmapFactory.decodeByteArray(data, 0, data.length, bo);
                            BitmapFactory.Options o = new BitmapFactory.Options();
                            o.inSampleSize = 1;
                            while (Math.max(bo.outWidth, bo.outHeight) / (o.inSampleSize * 2) >= 256) o.inSampleSize *= 2;
                            Bitmap src = BitmapFactory.decodeByteArray(data, 0, data.length, o);
                            if (src == null) throw new IOException("не картинка");
                            int side = Math.min(src.getWidth(), src.getHeight());
                            Bitmap sq = Bitmap.createBitmap(src, (src.getWidth() - side) / 2, (src.getHeight() - side) / 2, side, side);
                            final Bitmap fin = Bitmap.createScaledBitmap(sq, 128, 128, true);
                            OutputStream os = new FileOutputStream(bookmarkIconFile(b));
                            try { fin.compress(Bitmap.CompressFormat.PNG, 90, os); } finally { os.close(); }
                            h.post(new Runnable() {
                                @Override public void run() {
                                    if (closed) return;
                                    b.icon = fin;
                                    b.iconTried = true;
                                    toast("Значок закладки заменён");
                                    afterBookmarkChange();
                                }
                            });
                        } catch (Throwable ex) {
                            h.post(new Runnable() {
                                @Override public void run() {
                                    if (closed) return;
                                    toast("Не удалось взять эту картинку");
                                    afterBookmarkChange();
                                }
                            });
                        }
                    }
                });
            } catch (Throwable ignored) { }
        }

        // ------------------------------------------------------------ группы, снимки и значки сайтов (хранятся на диске)

        private void loadGroups() {
            groups.clear();
            nextGroup = sp.getInt("groups_next", 1);
            String raw = sp.getString("groups_json", null);
            if (raw == null) return;
            try {
                JSONArray a = new JSONArray(raw);
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.getJSONObject(i);
                    int id = o.optInt("i", 0);
                    if (id <= 0) continue;
                    Group lg = new Group(id, o.optString("n", "Группа"));
                    lg.lastTabId = o.optInt("l", 0);
                    lg.parent = o.optInt("p", 0);
                    lg.icon = o.optString("c", "");
                    groups.add(lg);
                    if (id >= nextGroup) nextGroup = id + 1;
                }
            } catch (JSONException ignored) { }
        }

        private void saveGroups() {
            try {
                JSONArray a = new JSONArray();
                for (Group g : groups) {
                    JSONObject o = new JSONObject();
                    o.put("i", g.id);
                    o.put("n", g.name);
                    o.put("l", g.lastTabId);
                    o.put("p", g.parent);
                    o.put("c", g.icon == null ? "" : g.icon);
                    a.put(o);
                }
                sp.edit().putString("groups_json", a.toString()).putInt("groups_next", nextGroup).apply();
            } catch (JSONException ignored) { }
        }

        /** Группа, в которую встанет новая вкладка: открытая на панели (если создают с панели), иначе группа вкладки from. */
        private int newTabGroup(Tab from) {
            int g = newTabGroupHint >= 0 ? newTabGroupHint : (from != null ? from.group : 0);
            if (g != 0 && groupById(g) == null) g = 0;
            return g;
        }

        /** Сколько уровней групп над этой группой считая её саму (0: верхний уровень). */
        private int groupDepth(Group g) {
            int n = 0;
            Group x = g;
            for (int i = 0; x != null && i < 100; i++) { n++; x = groupById(x.parent); }
            return n;
        }

        /** Кольца вокруг кнопки: по числу уровней группы, которую покажет или показывает панель вкладок. */
        private void updateHubRings() {
            if (!(hub instanceof HubView)) return;
            Group g = tabsPanel && layer != null ? openGroup : (cur != null && cur.group != 0 ? groupById(cur.group) : null);
            ((HubView) hub).setRings(groupDepth(g));
            showFolderIcon(g == null ? "🏠" : g.icon != null && g.icon.length() > 0 ? g.icon : "📁");
        }

        private String folderIcon;

        /** На кнопках вкладок значок, назначенный папке; если не назначен, обычная папка. Нарисованный значок ("p:") рисуется по контуру. */
        private void showFolderIcon(String ic) {
            if (ic.equals(folderIcon)) return;
            folderIcon = ic;
            hub.setText(ic);
            hub.invalidate();
            if (!ic.startsWith("p:")) { btnTabs.setText(ic); return; }
            int n = dp(24);
            android.graphics.Bitmap bm = android.graphics.Bitmap.createBitmap(n, n, android.graphics.Bitmap.Config.ARGB_8888);
            PathIconView v = new PathIconView(act, ic.substring(2), 0xFFFFFFFF, true);
            v.layout(0, 0, n, n);
            v.draw(new Canvas(bm));
            android.text.SpannableString span = new android.text.SpannableString(" ");
            span.setSpan(new android.text.style.ImageSpan(act, bm), 0, 1, 0);
            btnTabs.setText(span);
        }

        private Group groupById(int id) {
            for (Group g : groups) if (g.id == id) return g;
            return null;
        }

        /** Все вкладки группы, в том числе лежащие во вложенных в неё группах, в порядке общего списка. */
        private List<Tab> tabsOf(Group g) {
            List<Tab> out = new ArrayList<Tab>();
            for (Tab t : tabs) if (inGroup(t, g.id)) out.add(t);
            return out;
        }

        /** Вкладка лежит в группе gid или в любой группе, вложенной в неё. */
        private boolean inGroup(Tab t, int gid) {
            Group x = groupById(t.group);
            for (int i = 0; x != null && i < 100; i++) {
                if (x.id == gid) return true;
                x = groupById(x.parent);
            }
            return false;
        }

        /** Группа g вложена в ancestor (на любую глубину). */
        private boolean groupInside(Group g, Group ancestor) {
            Group x = groupById(g.parent);
            for (int i = 0; x != null && i < 100; i++) {
                if (x == ancestor) return true;
                x = groupById(x.parent);
            }
            return false;
        }

        /** Что стоит на уровне levelId (0: верхний) на месте вкладки t: сама вкладка или содержащая её группа; null, если вкладка лежит не на этом уровне. */
        private Object childAt(Tab t, int levelId) {
            if (t.group == levelId) return t;
            Group x = groupById(t.group);
            for (int i = 0; x != null && i < 100; i++) {
                if (x.parent == levelId) return x;
                x = groupById(x.parent);
            }
            return null;
        }

        private Group newGroup(int parent) {
            Group g = new Group(nextGroup++, "Группа " + (groups.size() + 1));
            g.parent = parent;
            groups.add(g);
            return g;
        }

        /** Расформировать группу на один уровень: её вкладки и вложенные группы переходят в группу выше (или на верхний уровень). */
        private void dissolve(Group g) {
            for (Tab x : tabs) if (x.group == g.id) x.group = g.parent;
            for (Group c : groups) if (c.parent == g.id) c.parent = g.parent;
        }

        /**
         * Пустые группы исчезают (группа с вложенными группами, в которых есть вкладки, не пуста), вкладки с неизвестной группой
         * выходят из групп, у группы с неизвестной родительской группой или с циклом родитель сбрасывается.
         */
        private void cleanGroups() {
            for (Tab t : tabs) if (t.group != 0 && groupById(t.group) == null) t.group = 0;
            for (Group g : groups) if (g.parent != 0 && (g.parent == g.id || groupById(g.parent) == null)) g.parent = 0;
            for (Group g : groups) {
                Group x = g;
                int n = 0;
                while (x != null && x.parent != 0 && n < 100) { x = groupById(x.parent); n++; }
                if (n >= 100) g.parent = 0;
            }
            Set<Integer> used = new HashSet<Integer>();
            for (Tab t : tabs) {
                Group x = groupById(t.group);
                for (int i = 0; x != null && i < 100; i++) { used.add(Integer.valueOf(x.id)); x = groupById(x.parent); }
            }
            Group og = openGroup;
            List<Group> keep = new ArrayList<Group>();
            for (Group g : groups) if (used.contains(Integer.valueOf(g.id))) keep.add(g);
            groups.clear();
            groups.addAll(keep);
            if (og != null && !groups.contains(og)) openGroup = groupById(og.parent);      // открытая группа опустела: на уровень выше
        }

        // ------------------------------------------------------------ состояние вкладок на диске (переживает смерть процесса)

        /** 0: состояние и кэш WebView, 1: MHTML-снимок, 2: выключено. Старая настройка cache_restore=false даёт «выключено». */
        private int restoreMode() {
            if (sp.contains("restore_mode")) return Math.max(0, Math.min(3, sp.getInt("restore_mode", 0)));
            return sp.getBoolean("cache_restore", true) ? 0 : 2;
        }

        private boolean isSnap(Tab t, String url) {
            return t.snapUrl != null && url != null && (url.startsWith("file:")
                    || html(t.snapUrl) && (url.startsWith("data:") || url.equals(t.snapUrl)));
        }

        private boolean isYt(String u) { String h0 = u == null ? null : hostOf(u); return h0 != null && h0.endsWith("youtube.com"); }

        /** Снимок HTML: в этом режиме и всегда для YouTube (в нём работают ссылки и скрипты). */
        private boolean html(String u) { return restoreMode() == 3 || restoreMode() != 2 && isYt(u); }

        private boolean ytLoop;
        private final Runnable ytSave = new Runnable() {
            @Override public void run() {
                if (closed) return;
                if (cur != null && !cur.loading && isYt(cur.url)) saveSnapshot(cur);
                h.postDelayed(this, 20000);
            }
        };

        private void logFail(Tab t, boolean crashed) {
            try {
                android.app.ActivityManager.MemoryInfo m = new android.app.ActivityManager.MemoryInfo();
                ((android.app.ActivityManager) act.getSystemService(Context.ACTIVITY_SERVICE)).getMemoryInfo(m);
                int live = 0;
                for (Tab x : tabs) if (x.wv != null) live++;
                String u = String.valueOf(t.url).split("[?#]")[0];
                File f = new File(act.getFilesDir(), "browser_fail.log");
                OutputStream o = new FileOutputStream(f, f.length() < 16000);
                try {
                    o.write((new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new java.util.Date())
                            + (crashed ? " страница упала" : " система выгрузила страницу")
                            + ", свободно " + (m.availMem >> 20) + " МБ" + (m.lowMemory ? " (мало памяти)" : "")
                            + ", живых вкладок " + live + ", " + u + "\n").getBytes("UTF-8"));
                } finally { o.close(); }
            } catch (Throwable ignored) { }
        }

        private File snapDir() {
            File d = new File(act.getFilesDir(), "ubsnap");
            if (!d.exists()) d.mkdirs();
            return d;
        }

        private File snapFile(Tab t) { return new File(snapDir(), t.uid + (html(t.url) ? ".html" : ".mhtml")); }

        /** Открыть снимок вкладки. HTML открывается под адресом оригинала (скрипты работают как на живой странице), MHTML из файла. */
        private boolean loadSnapshot(Tab t, WebView w) {
            File f = snapFile(t);
            if (!f.exists() || t.url == null || !(t.url.startsWith("http://") || t.url.startsWith("https://"))) return false;
            t.snapUrl = t.url;          // адрес вкладки остаётся адресом оригинала
            if (html(t.url)) {
                try {
                    byte[] data = new byte[(int) f.length()];
                    java.io.DataInputStream in = new java.io.DataInputStream(new java.io.FileInputStream(f));
                    try { in.readFully(data); } finally { in.close(); }
                    w.loadDataWithBaseURL(t.url, new String(data, "UTF-8"), "text/html", "utf-8", t.url);
                } catch (Throwable e) {
                    t.snapUrl = null;
                    return false;
                }
            } else {
                w.getSettings().setAllowFileAccess(true);     // только на время загрузки снимка, в onPageFinished снова выключается
                w.loadUrl(Uri.fromFile(f).toString());
            }
            return true;
        }

        /** Снимок HTML: разметка страницы без её скриптов и фреймов. */
        private void saveHtmlSnapshot(final Tab t) {
            final File f = snapFile(t);
            t.wv.evaluateJavascript("(function(){var d=document.documentElement.cloneNode(true);"
                    + "d.querySelectorAll('script,iframe,meta[http-equiv]').forEach(function(e){e.remove();});"
                    + "return '<!DOCTYPE html>'+d.outerHTML;})()", new ValueCallback<String>() {
                @Override public void onReceiveValue(final String v) {
                    if (closed || v == null || "null".equals(v)) return;
                    pool.execute(new Runnable() {
                        @Override public void run() {
                            try {
                                File tmp = new File(f.getPath() + ".tmp");
                                OutputStream o = new FileOutputStream(tmp);
                                try { o.write(new JSONArray("[" + v + "]").getString(0).getBytes("UTF-8")); } finally { o.close(); }
                                if (!tmp.renameTo(f)) tmp.delete();
                            } catch (Throwable ignored) { }
                        }
                    });
                }
            });
        }

        /** Вся страница одним файлом MHTML (WebView.saveWebArchive, только с главного потока). Пишется во временный файл и подменяет прежний снимок. */
        private void saveSnapshot(final Tab t) {
            if (closed || t == null || restoreMode() != 1 && !html(t.url) || t.wv == null || t.blocked || t.snapUrl != null || t.url == null
                    || !(t.url.startsWith("http://") || t.url.startsWith("https://"))) return;
            if (html(t.url)) { saveHtmlSnapshot(t); return; }
            try {
                final File f = snapFile(t);
                final File tmp = new File(f.getPath() + ".tmp");
                t.wv.saveWebArchive(tmp.getAbsolutePath(), false, new ValueCallback<String>() {
                    @Override public void onReceiveValue(String path) {
                        try {
                            if (path == null) tmp.delete(); else if (!tmp.renameTo(f)) tmp.delete();
                        } catch (Throwable ignored) { }
                    }
                });
            } catch (Throwable ignored) { }
        }

        /** Обновить: у снимка открывает живую страницу оригинала, у обычной страницы перезагружает её. */
        private void reloadTab(Tab t) {
            if (t == null || t.wv == null) return;
            if (t.snapUrl != null) {
                String u = t.snapUrl;
                t.snapUrl = null;
                t.url = u;
                t.wv.loadUrl(u);
            } else {
                t.wv.reload();
            }
        }

        private File stateDir() {
            File d = new File(act.getFilesDir(), "ubstate");
            if (!d.exists()) d.mkdirs();
            return d;
        }

        /** История, положение прокрутки и формы вкладки: WebView.saveState в файл. Живая вкладка сохраняется раз в 20 секунд и при закрытии окна. */
        private void saveTabState(Tab t, boolean sync) {
            if (closed || t == null || t.wv == null || t.blocked || t.loading || t.popup || t.snapUrl != null) return;
            try {
                Bundle b = new Bundle();
                if (t.wv.saveState(b) == null) return;
                android.os.Parcel p = android.os.Parcel.obtain();
                final byte[] data;
                try {
                    p.writeBundle(b);
                    data = p.marshall();
                } finally {
                    p.recycle();
                }
                final File f = new File(stateDir(), t.uid + ".bin");
                Runnable w = new Runnable() {
                    @Override public void run() {
                        try {
                            OutputStream o = new FileOutputStream(f);
                            try { o.write(data); } finally { o.close(); }
                        } catch (Throwable ignored) { }
                    }
                };
                if (sync) w.run(); else pool.execute(w);
            } catch (Throwable ignored) { }
        }

        private Bundle loadTabState(Tab t) {
            File f = new File(stateDir(), t.uid + ".bin");
            if (!f.exists()) return null;
            android.os.Parcel p = android.os.Parcel.obtain();
            try {
                byte[] data = Net.readAll(new java.io.FileInputStream(f), 8 * 1024 * 1024);
                p.unmarshall(data, 0, data.length);
                p.setDataPosition(0);
                return p.readBundle(Browser.class.getClassLoader());
            } catch (Throwable e) {
                return null;
            } finally {
                p.recycle();
            }
        }

        private final Runnable stateTick = new Runnable() {
            @Override public void run() {
                if (closed) return;
                for (Tab t : new ArrayList<Tab>(tabs)) saveTabState(t, false);
                h.postDelayed(this, 20000);
            }
        };

        private File thumbDir() {
            File d = new File(act.getFilesDir(), "ubthumbs");
            if (!d.exists()) d.mkdirs();
            return d;
        }

        private void saveBitmapAsync(final Bitmap b, final File f, final boolean png) {
            if (closed || b == null) return;
            try {
                pool.execute(new Runnable() {
                    @Override public void run() {
                        try {
                            OutputStream o = new FileOutputStream(f);
                            try {
                                b.compress(png ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG, 80, o);
                            } finally {
                                o.close();
                            }
                        } catch (Throwable ignored) { }
                    }
                });
            } catch (Throwable ignored) { }
        }

        private Bitmap loadBitmap(File f) {
            try {
                if (f.exists()) return android.graphics.BitmapFactory.decodeFile(f.getPath());
            } catch (Throwable ignored) { }
            return null;
        }

        private Bitmap thumbOf(Tab t) {
            if (t.thumb == null) {
                t.thumb = loadBitmap(new File(thumbDir(), t.uid + ".jpg"));
                if (t.thumb != null && t.thumbUrl == null) t.thumbUrl = t.url;
            }
            return t.thumb;
        }

        private Bitmap iconOf(Tab t) {
            if (t.icon == null) t.icon = loadBitmap(new File(thumbDir(), t.uid + "_i.png"));
            return t.icon;
        }

        /** Эскиз, нарисованный пальцем поверх снимка вкладки: прозрачная картинка с белыми линиями; null, если не рисовали. */
        private Bitmap sketchOf(Tab t) {
            if (t.sketch == null && !t.sketchTried) {
                t.sketchTried = true;
                t.sketch = loadBitmap(new File(thumbDir(), t.uid + "_s.png"));
            }
            return t.sketch;
        }

        /** Значок сайта, если страница не отдала его сама: favicon.ico с того же хоста, один раз на хост. */
        private void fetchFavicon(final Tab t) {
            final String u = t.url;
            final String host = hostOf(u);
            if (u == null || host.length() == 0 || host.equals(t.iconHost)) return;
            if (!(u.startsWith("http://") || u.startsWith("https://"))) return;
            t.iconHost = host;
            final String target = (u.startsWith("http://") ? "http://" : "https://") + host + "/favicon.ico";
            try {
                pool.execute(new Runnable() {
                    @Override public void run() {
                        HttpURLConnection c = null;
                        try {
                            c = (HttpURLConnection) new URL(target).openConnection();
                            c.setConnectTimeout(8000);
                            c.setReadTimeout(8000);
                            c.setRequestProperty("User-Agent", "UniversalBrowser/1");
                            if (c.getResponseCode() != 200) return;
                            byte[] data = Net.readAll(c.getInputStream(), 200 * 1024);
                            Bitmap b = android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length);
                            if (b == null || b.getWidth() < 8) return;
                            final Bitmap sc = Bitmap.createScaledBitmap(b, dp(32), dp(32), true);
                            h.post(new Runnable() {
                                @Override public void run() {
                                    if (closed || t.icon != null || !host.equals(hostOf(t.url))) return;
                                    t.icon = sc;
                                    saveBitmapAsync(sc, new File(thumbDir(), t.uid + "_i.png"), true);
                                }
                            });
                        } catch (Throwable ignored) {
                        } finally {
                            if (c != null) c.disconnect();
                        }
                    }
                });
            } catch (Throwable ignored) { }
        }

        // ------------------------------------------------------------ кнопка «Назад»

        @Override public boolean dispatchKeyEvent(KeyEvent e) {
            if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                if (e.getAction() == KeyEvent.ACTION_DOWN) {
                    backPending = canHandleBack();
                    if (backPending) return true;
                } else if (e.getAction() == KeyEvent.ACTION_UP && backPending) {
                    backPending = false;
                    doBack();
                    return true;
                }
            }
            return super.dispatchKeyEvent(e);
        }

        private boolean canHandleBack() {
            if (customView != null || layer != null || urlField.hasFocus()) return true;
            Tab t = cur;
            if (t == null) return false;
            return (t.wv != null && t.wv.canGoBack()) || (t.opener != null && tabs.contains(t.opener));
        }

        private void doBack() {
            if (customView != null) hideCustomView();
            else if (layer != null) {
                if (tabsPanel && openGroup != null) { openGroup = groupById(openGroup.parent); showTabs(); }      // из группы на уровень выше, а не сразу к странице
                else leaveLayer();
            }
            else if (urlField.hasFocus()) { urlField.clearFocus(); requestFocus(); }
            else goBackOrClose();
        }

        private void goBackOrClose() {
            Tab t = cur;
            if (t == null) return;
            if (t.wv != null && t.wv.canGoBack()) t.wv.goBack();
            else if (t.opener != null && tabs.contains(t.opener)) closeTabKeep(t);      // остаётся в истории закрытых
        }

        // ------------------------------------------------------------ вкладки

        private Tab newTab(String url, int profile, Tab opener, boolean select) {
            return newTab(url, profile, opener, select, opener != null ? opener.group : 0);
        }

        private Tab newTab(String url, int profile, Tab opener, boolean select, int group) {
            Tab t = new Tab(nextId++, url == null ? "" : url, Math.max(0, Math.min(PROFILES - 1, profile)));
            t.opener = opener;
            t.group = group;
            int at = tabs.size();
            if (opener != null) {
                // вкладка от скрипта или ссылки встаёт сразу за той, что её открыла (и за её прежними дочерними), а не в конец списка
                int oi = tabs.indexOf(opener);
                if (oi >= 0) {
                    at = oi + 1;
                    while (at < tabs.size() && descendsFrom(tabs.get(at), opener)) at++;
                }
            } else if (group != 0) {
                // вкладка прямо в группу (новая вкладка из строки поиска или меню): за последней вкладкой этой группы, в том числе вложенных
                for (int i = tabs.size() - 1; i >= 0; i--) {
                    if (inGroup(tabs.get(i), group)) { at = i + 1; break; }
                }
            }
            tabs.add(at, t);
            if (opener == null) newTabGroupHint = -1;
            if (select) selectTab(t); else refreshUi();
            saveTabs();
            return t;
        }

        private boolean descendsFrom(Tab t, Tab ancestor) {
            Tab x = t.opener;
            for (int i = 0; x != null && i < 50; i++) {
                if (x == ancestor) return true;
                x = x.opener;
            }
            return false;
        }

        private void selectTab(Tab t) {
            if (pendingNew != null && t != pendingNew) { pendingNew = null; pendingFrom = null; }
            if (cur != null && cur != t) {
                if (layer == null) captureThumb(cur);       // снимок при открытии панели вкладок уже есть: captureThumb его не затрёт
                if (cur.wv != null) content.removeView(cur.wv);
            }
            cur = t;
            applyBar(t);
            setDockHidden(false, false);
            t.lastUsed = SystemClock.uptimeMillis();
            boolean lastChanged = false;
            Group sg = t.group != 0 ? groupById(t.group) : null;
            for (int gi = 0; sg != null && gi < 100; gi++) {        // обложка каждой объемлющей группы показывает эту вкладку
                if (sg.lastTabId != t.id) { sg.lastTabId = t.id; lastChanged = true; }
                sg = groupById(sg.parent);
            }
            if (lastChanged) saveGroups();
            ensureWebView(t, true);
            if (t.wv != null && t.wv.getParent() == null) content.addView(t.wv, new FrameLayout.LayoutParams(-1, -1));
            if (t.wv != null) t.wv.requestFocus();
            requestFocus();
            if (urlField.hasFocus()) urlField.clearFocus();
            refreshUi();
            trimLive();
            saveTabs();
        }

        private void switchTab(int delta) {
            int n = tabs.size();
            if (n < 2) { toast("Открыта одна вкладка"); return; }
            int i = tabs.indexOf(cur);
            Tab t = tabs.get(((i + delta) % n + n) % n);
            selectTab(t);
            announceForAccessibility("Вкладка " + (tabs.indexOf(t) + 1) + " из " + n + ": " + tabTitle(t));
        }

        private void closeTab(Tab t) {
            int idx = tabs.indexOf(t);
            if (idx < 0) return;
            boolean wasCur = t == cur;
            destroyWebView(t);
            tabs.remove(t);
            t.thumb = null;
            t.icon = null;
            t.sketch = null;
            if (!t.keepFiles) {
                try {
                    new File(thumbDir(), t.uid + ".jpg").delete();
                    new File(thumbDir(), t.uid + "_i.png").delete();
                    new File(thumbDir(), t.uid + "_s.png").delete();
                    new File(stateDir(), t.uid + ".bin").delete();
                    new File(snapDir(), t.uid + ".mhtml").delete();
                    new File(snapDir(), t.uid + ".html").delete();
                } catch (Throwable ignored) { }
            }
            cleanGroups();
            for (Tab o : tabs) if (o.opener == t) o.opener = t.opener;
            if (tabs.isEmpty()) {
                cur = null;
                newTab(home(), 0, null, true);
                return;
            }
            if (wasCur) {
                Tab next = (t.opener != null && tabs.contains(t.opener)) ? t.opener : tabs.get(Math.min(idx, tabs.size() - 1));
                cur = null;
                selectTab(next);
            } else {
                refreshUi();
                saveTabs();
            }
        }

        /** Лимита вкладок в памяти нет: вкладка выгружается только вручную (меню вкладки, «Выгрузить из памяти»). */
        private void trimLive() { }

        /** Выгрузка вкладки из памяти: история и положение сохраняются, страница загрузится заново при выборе вкладки. */
        private void unloadTab(Tab t) {
            if (t == null || t == cur || t.wv == null) return;
            captureThumb(t);
            try {
                Bundle b = new Bundle();
                t.wv.saveState(b);
                t.saved = b;
            } catch (Throwable ignored) { }
            destroyWebView(t);
            toast("Выгружено из памяти: " + tabTitle(t));
        }

        private void destroyWebView(Tab t) {
            WebView w = t.wv;
            if (t.pendingJs != null) {
                try { t.pendingJs.cancel(); } catch (Throwable ignored) { }
                t.pendingJs = null;
            }
            for (HttpURLConnection c : t.conns.values()) {
                try { c.disconnect(); } catch (Throwable ignored) { }
            }
            if (ttsOwner.values().removeAll(Collections.singleton(t)) && tts != null) {
                try { tts.stop(); } catch (Throwable ignored) { }      // вкладка закрыта или выгружена: её речь больше никому не нужна
            }
            t.clearScripts();
            t.ttsDocumentStartScript = null;
            if (msTab == t) msRelease();
            t.msDocumentStartScript = null;
            if (w == null) return;
            t.wv = null;
            try {
                ViewGroup p = (ViewGroup) w.getParent();
                if (p != null) p.removeView(w);
                w.stopLoading();
                w.setWebViewClient(new WebViewClient());
                w.setWebChromeClient(null);
                w.removeAllViews();
                w.destroy();
            } catch (Throwable ignored) { }
        }

        private void captureThumb(Tab t) {
            if (t != null) {
                Long px = pixelAt.get(String.valueOf(t.uid));
                if (px != null && SystemClock.uptimeMillis() - px.longValue() < 4000) return;   // свежий снимок с экрана не затираем
                // Снимок этой страницы уже есть (его сделали PixelCopy при открытии панели вкладок или он сохранён на диске):
                // WebView.draw даёт другое место страницы и при переключении вкладок портил его, поэтому не затираем.
                if (t.url != null && t.url.equals(t.thumbUrl) && thumbOf(t) != null) return;
            }
            WebView w = t == null ? null : t.wv;
            if (w == null || t.blocked || w.getParent() == null || w.getWidth() <= 0 || w.getHeight() <= 0) return;
            try {
                int tw = dp(170);
                int th = Math.round(tw * (float) w.getHeight() / w.getWidth());
                Bitmap b = Bitmap.createBitmap(tw, th, Bitmap.Config.RGB_565);
                Canvas c = new Canvas(b);
                float sc = (float) tw / w.getWidth();
                c.scale(sc, sc);
                w.draw(c);
                t.thumb = b;
                t.thumbUrl = t.url;
                saveBitmapAsync(b, new File(thumbDir(), t.uid + ".jpg"), false);
            } catch (Throwable ignored) { }
        }

        /** Снимок того, что сейчас видно на экране (с масштабом и прокруткой), через PixelCopy; WebView.draw иногда рисует другое место. */
        private void captureThumbThen(final Tab t, final Runnable after) {
            final WebView w = t == null ? null : t.wv;
            if (Build.VERSION.SDK_INT < 26 || w == null || t != cur || layer != null || t.blocked || w.getParent() == null
                    || w.getWidth() <= 0 || w.getHeight() <= 0 || act.getWindow() == null) {
                captureThumb(t);
                if (after != null) after.run();
                return;
            }
            final boolean hubWas = hub != null && hub.getVisibility() == View.VISIBLE;
            if (hubWas) hub.setVisibility(View.INVISIBLE);       // кнопка не должна попасть на снимок
            final boolean[] done = new boolean[1];
            final Runnable finish = new Runnable() {
                @Override public void run() {
                    if (done[0]) return;
                    done[0] = true;
                    if (hubWas && hub != null && !dockHidden) hub.setVisibility(View.VISIBLE);
                    if (after != null) after.run();
                }
            };
            h.postDelayed(finish, 1500);                         // страховка, если копирование не ответит
            h.postDelayed(new Runnable() {
                @Override public void run() {
                    try {
                        if (done[0]) return;
                        if (closed || t.wv != w || w.getParent() == null) {
                            finish.run();
                            return;
                        }
                        int[] loc = new int[2];
                        w.getLocationInWindow(loc);
                        android.graphics.Rect srcRect = new android.graphics.Rect(loc[0], loc[1], loc[0] + w.getWidth(), loc[1] + w.getHeight());
                        int tw = dp(170);
                        int th = Math.round(tw * (float) w.getHeight() / w.getWidth());
                        final Bitmap full = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888);
                        android.view.PixelCopy.request(act.getWindow(), srcRect, full, new android.view.PixelCopy.OnPixelCopyFinishedListener() {
                            @Override public void onPixelCopyFinished(int result) {
                                try {
                                    if (!closed && result == android.view.PixelCopy.SUCCESS) {
                                        Bitmap small = full.copy(Bitmap.Config.RGB_565, false);
                                        Bitmap use = small != null ? small : full;
                                        t.thumb = use;
                                        t.thumbUrl = t.url;
                                        pixelAt.put(String.valueOf(t.uid), Long.valueOf(SystemClock.uptimeMillis()));
                                        saveBitmapAsync(use, new File(thumbDir(), t.uid + ".jpg"), false);
                                    } else if (!closed) {
                                        captureThumb(t);
                                    }
                                } catch (Throwable ignored) { }
                                finish.run();
                            }
                        }, h);
                    } catch (Throwable ex) {
                        captureThumb(t);
                        finish.run();
                    }
                }
            }, 90);
        }

        private void saveTabs() {
            if (closed) return;
            try {
                JSONArray a = new JSONArray();
                int ci = 0;
                for (int i = 0; i < tabs.size(); i++) {
                    Tab t = tabs.get(i);
                    if (t == cur) ci = i;
                    JSONObject o = new JSONObject();
                    o.put("u", t.url == null ? "" : t.url);
                    o.put("t", t.title);
                    o.put("p", t.profile);
                    o.put("k", t.uid);
                    o.put("g", t.group);
                    a.put(o);
                }
                sp.edit().putString("tabs_json", a.toString()).putInt("tabs_cur", ci).apply();
                saveGroups();
            } catch (JSONException ignored) { }
        }

        private void restoreTabs() {
            if (!sp.getBoolean("restore_tabs", true)) return;
            String raw = sp.getString("tabs_json", null);
            if (raw == null) return;
            try {
                JSONArray a = new JSONArray(raw);
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.getJSONObject(i);
                    Tab t = new Tab(nextId++, o.optString("u", ""), Math.max(0, Math.min(PROFILES - 1, o.optInt("p", 0))));
                    t.title = o.optString("t", "");
                    String k = o.optString("k", "");
                    if (k.length() > 0) t.uid = k;
                    t.group = o.optInt("g", 0);
                    t.diskState = true;
                    tabs.add(t);
                }
            } catch (JSONException ignored) { }
        }

        // ------------------------------------------------------------ WebView

        private String home() {
            String u = sp.getString("home_url", DEF_HOME).trim();
            return u.length() == 0 ? DEF_HOME : u;
        }

        // Локальная страница: копия в памяти приложения, отдаётся под служебным адресом (доступ WebView к файлам не нужен)
        private static final String LOCAL_PAGE = "https://localpage.invalid/";

        private java.io.File localPageDir() {
            return new java.io.File(getContext().getFilesDir(), "localpages");
        }

        private String importLocalPage(Uri u) {
            String name = Integer.toHexString(u.toString().hashCode()) + ".html";
            java.io.File dir = localPageDir(), out = new java.io.File(dir, name);
            try {
                if ("file".equals(u.getScheme()) && new java.io.File(u.getPath()).getCanonicalPath()
                        .startsWith(getContext().getFilesDir().getParentFile().getCanonicalPath())) return null;
                dir.mkdirs();
                try (java.io.InputStream is = getContext().getContentResolver().openInputStream(u)) {
                    java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
                    byte[] b = new byte[16384];
                    for (int n; (n = is.read(b)) > 0; ) {
                        buf.write(b, 0, n);
                        if (buf.size() > 20_000_000) { toast("Файл слишком большой"); return null; }
                    }
                    try (java.io.OutputStream os = new java.io.FileOutputStream(out)) { buf.writeTo(os); }
                }
            } catch (Throwable t) {
                if (!out.isFile()) { toast("Не удалось открыть файл"); return null; }
            }
            return LOCAL_PAGE + name;
        }

        private android.webkit.WebResourceResponse localPage(Uri u) {
            if (u == null || !u.toString().startsWith(LOCAL_PAGE)) return null;
            try {
                String name = u.getLastPathSegment();
                if (name == null || !name.matches("[0-9a-f]+\\.html")) return null;
                // кодировку не задаём: WebView берёт её из самой страницы
                return new android.webkit.WebResourceResponse("text/html", null,
                        new java.io.FileInputStream(new java.io.File(localPageDir(), name)));
            } catch (Throwable t) {
                return null;
            }
        }

        /** Адресная строка: адрес как есть; текст без точки и пробелов или с пробелами идёт в поиск. */
        private String normalize(String input) {
            String s = input.trim();
            if (s.length() == 0) return home();
            String low = s.toLowerCase(Locale.ROOT);
            if (low.startsWith("javascript:")) { toast("Адреса javascript: не поддерживаются"); return null; }
            if (low.startsWith("about:") || low.matches("^[a-z][a-z0-9+.-]*://.*")) return s;
            boolean hostLike = s.indexOf(' ') < 0 && !s.endsWith(".")
                    && (s.indexOf('.') > 0 || low.startsWith("localhost") || s.matches("^[0-9.]+(:[0-9]+)?(/.*)?$"));
            if (hostLike) {
                boolean local = low.startsWith("localhost") || s.matches("^(192\\.168|10\\.|127\\.)[0-9.]*(:[0-9]+)?(/.*)?$");
                return (local ? "http://" : "https://") + s;
            }
            String tpl = sp.getString("search_url", DEF_SEARCH);
            if (!tpl.contains("%s")) tpl = DEF_SEARCH;
            try {
                return tpl.replace("%s", URLEncoder.encode(s, "UTF-8"));
            } catch (java.io.UnsupportedEncodingException e) {
                return DEF_SEARCH.replace("%s", s);
            }
        }

        private void navigate(Tab t, String input) {
            String url = normalize(input);
            if (url == null) return;
            if (t.blocked) { toast(Profiles.status()); return; }
            if (isUserScriptUrl(url)) { offerInstall(url); return; }
            ensureWebView(t, false);
            if (t.wv == null) return;
            t.url = url;
            t.wv.loadUrl(url);
            refreshUi();
        }

        private String userAgentFor(Tab t) {
            if (t.desktop) return DESKTOP_UA;
            String custom = sp.getString("user_agent", "").trim();
            if (custom.length() > 0) return custom;
            if (defaultUa == null) defaultUa = WebSettings.getDefaultUserAgent(act).replace("; wv", "");
            return defaultUa;
        }

        private void applyUserAgent(Tab t) {
            if (t.wv != null && !t.blocked) {
                try { t.wv.getSettings().setUserAgentString(userAgentFor(t)); } catch (Throwable ignored) { }
            }
        }

        // ------------------------------------------------------------ тёмная тема сайтов (затемнение WebView)

        private Integer darkApiCache;

        /**
         * Какое затемнение есть у WebView устройства: 1 — WebViewFeature.ALGORITHMIC_DARKENING (androidx.webkit 1.7+),
         * 2 — старый FORCE_DARK, 0 — нет ничего. androidx.webkit лежит в хосте, поэтому всё через рефлексию.
         * Затемнение работает на сайтах без собственной тёмной темы; у сайтов с prefers-color-scheme остаётся их тема.
         */
        private int darkApi() {
            if (darkApiCache != null) return darkApiCache.intValue();
            int r = 0;
            ClassLoader cl = Browser.class.getClassLoader();
            try {
                Class<?> f = Class.forName("androidx.webkit.WebViewFeature", true, cl);
                Method sup = f.getMethod("isFeatureSupported", String.class);
                if (Boolean.TRUE.equals(sup.invoke(null, String.valueOf(f.getField("ALGORITHMIC_DARKENING").get(null))))) r = 1;
                else if (Boolean.TRUE.equals(sup.invoke(null, String.valueOf(f.getField("FORCE_DARK").get(null))))) r = 2;
            } catch (Throwable ignored) {
                if (r == 0) {
                    try {
                        Class<?> f = Class.forName("androidx.webkit.WebViewFeature", true, cl);
                        Method sup = f.getMethod("isFeatureSupported", String.class);
                        if (Boolean.TRUE.equals(sup.invoke(null, String.valueOf(f.getField("FORCE_DARK").get(null))))) r = 2;
                    } catch (Throwable ignored2) { }
                }
            }
            darkApiCache = Integer.valueOf(r);
            return r;
        }

        private boolean applyDarkening(WebView w, boolean on) {
            int api = darkApi();
            if (w == null || api == 0) return false;
            try {
                Class<?> c = Class.forName("androidx.webkit.WebSettingsCompat", true, Browser.class.getClassLoader());
                WebSettings st = w.getSettings();
                if (api == 1) {
                    c.getMethod("setAlgorithmicDarkeningAllowed", WebSettings.class, boolean.class).invoke(null, st, Boolean.valueOf(on));
                } else {
                    c.getMethod("setForceDark", WebSettings.class, int.class).invoke(null, st, Integer.valueOf(c.getField(on ? "FORCE_DARK_ON" : "FORCE_DARK_OFF").getInt(null)));
                    if (on) {
                        try {
                            c.getMethod("setForceDarkStrategy", WebSettings.class, int.class).invoke(null, st,
                                    Integer.valueOf(c.getField("DARK_STRATEGY_PREFER_WEB_THEME_OVER_USER_AGENT_DARKENING").getInt(null)));
                        } catch (Throwable ignored) { }
                    }
                }
                return true;
            } catch (Throwable t) {
                return false;
            }
        }

        /** Ключ сайта для списка тёмных: хост без www. */
        private String darkKey(String url) {
            String hst = hostOf(url == null ? "" : url).toLowerCase(Locale.ROOT);
            return hst.startsWith("www.") ? hst.substring(4) : hst;
        }

        private boolean darkHostOn(String url) {
            String k = darkKey(url);
            if (k.length() == 0) return false;
            for (String x : sp.getString("dark_hosts", "").split("\n")) if (x.equals(k)) return true;
            return false;
        }

        private void darkRemember(String url, boolean on) {
            String k = darkKey(url);
            if (k.length() == 0) return;
            StringBuilder sb = new StringBuilder();
            for (String x : sp.getString("dark_hosts", "").split("\n")) if (x.length() > 0 && !x.equals(k)) sb.append(x).append('\n');
            if (on) sb.append(k).append('\n');
            sp.edit().putString("dark_hosts", sb.toString()).apply();
        }

        /** Перед загрузкой страницы включает или выключает затемнение для её сайта. */
        private void refreshDark(Tab t, String url) {
            if (t.wv == null || t.blocked || darkApi() == 0) return;
            applyDarkening(t.wv, darkHostOn(url));
        }

        @SuppressWarnings({"deprecation", "SetJavaScriptEnabled"})
        private void ensureWebView(final Tab t, boolean load) {
            if (t.wv != null) return;
            final WebView w = new WebView(new android.content.MutableContextWrapper(act)) {   // контекст подменяется при смене окна хоста
                @Override protected void onWindowVisibilityChanged(int v) {
                    super.onWindowVisibilityChanged(keepAlive() ? View.VISIBLE : v);      // экран выключен, а страница считает себя видимой
                }
            };
            keepService(true);
            voiceHookOn();
            t.wv = w;
            applyRendererPolicy(w);
            w.setTag(t);
            w.setBackgroundColor(C_BG);
            t.blocked = !Profiles.apply(w, t.profile);      // без изоляции чужой профиль не открываем
            WebSettings s = w.getSettings();
            s.setAllowFileAccess(false);
            s.setAllowContentAccess(false);
            s.setAllowFileAccessFromFileURLs(false);
            s.setAllowUniversalAccessFromFileURLs(false);
            if (t.blocked) {
                s.setJavaScriptEnabled(false);
                w.setWebViewClient(new WebViewClient() {
                    @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) { return true; }
                });
                String name = profileName(t.profile);
                w.loadDataWithBaseURL(null, "<html><body style='background:#121212;color:#fff;font:18px sans-serif;padding:24px'>"
                        + "<h2>Профиль «" + escapeHtml(name) + "» недоступен</h2><p>" + escapeHtml(Profiles.status())
                        + "</p></body></html>", "text/html", "UTF-8", null);
                return;
            }
            s.setJavaScriptEnabled(true);
            s.setDomStorageEnabled(true);
            s.setDatabaseEnabled(true);
            s.setSupportMultipleWindows(true);
            s.setJavaScriptCanOpenWindowsAutomatically(false);
            s.setUseWideViewPort(true);
            s.setLoadWithOverviewMode(true);
            s.setSupportZoom(true);
            s.setBuiltInZoomControls(true);
            s.setDisplayZoomControls(false);
            s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
            s.setMediaPlaybackRequiresUserGesture(false);   // скрипты запускают звук (new Audio().play()) не из касания
            if (keepAlive()) addDocStart(w, RAF_JS);
            w.setLayerType(View.LAYER_TYPE_HARDWARE, null);
            w.setOverScrollMode(View.OVER_SCROLL_NEVER);
            applyUserAgent(t);
            try { CookieManager.getInstance().setAcceptThirdPartyCookies(w, true); } catch (Throwable ignored) { }
            w.addJavascriptInterface(new Bridge(t), t.bridgeName);
            w.addJavascriptInterface(new DlBridge(t), t.dlName);
            addDocStart(w, DL_NAME_JS);
            addDocStart(w, FAST_SCROLL_CSS);
            if (sp.getBoolean("tts_bridge", true)) {
                w.addJavascriptInterface(new TtsBridge(t), t.ttsName);
                installTtsDocumentStart(t, w);
            }
            if (sp.getBoolean("ms_bridge", true)) {
                w.addJavascriptInterface(new MsBridge(t), t.msName);
                installMsDocumentStart(t, w);
            }
            syncDocStart(t);
            if (sp.getBoolean("force_zoom", true)) addDocStart(w, FORCE_ZOOM_JS);
            if (sp.getBoolean("links_by_scripts", true)) addDocStart(w, LINKS_OFF_JS);
            w.setWebViewClient(new Client(t));
            w.setWebChromeClient(new Chrome(t));
            if (Build.VERSION.SDK_INT >= 23) {
                w.setOnScrollChangeListener(new View.OnScrollChangeListener() {
                    @Override public void onScrollChange(View v, int sx, int sy, int ox, int oy) { onPageScroll(t, sy, oy); }
                });
            }
            final float[] lastY = new float[1];
            w.setOnTouchListener(new View.OnTouchListener() {
                @Override public boolean onTouch(View v, MotionEvent e) {
                    if (e.getPointerCount() > 1) { lastY[0] = e.getY(); return false; }
                    switch (e.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN: lastY[0] = e.getY(); break;
                        case MotionEvent.ACTION_MOVE:
                            onSwipe(t, lastY[0] - e.getY());
                            lastY[0] = e.getY();
                            break;
                        default: break;
                    }
                    return false;                   // касание идёт странице как обычно
                }
            });
            // Долгое нажатие на ссылке (в том числе на картинке-ссылке) браузер не обрабатывает: ни выделения, ни меню
            w.setOnLongClickListener(new View.OnLongClickListener() {
                @Override public boolean onLongClick(View v) {
                    if (!sp.getBoolean("links_by_scripts", true)) return false;
                    WebView.HitTestResult r = ((WebView) v).getHitTestResult();
                    int ty = r == null ? 0 : r.getType();
                    return ty == WebView.HitTestResult.SRC_ANCHOR_TYPE || ty == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE;
                }
            });
            w.setDownloadListener(new DownloadListener() {
                @Override public void onDownloadStart(String url, String ua, String cd, String mime, long len) {
                    download(t, url, ua, cd, mime);
                }
            });
            if (!load) return;
            if (t.popup) { t.popup = false; return; }               // окно, открытое страницей: содержимое придёт от WebView
            int rm = restoreMode();
            if (t.saved == null && t.diskState && rm != 2) {
                t.diskState = false;
                t.saved = loadTabState(t);
                t.cacheOnce = rm == 1 || rm == 3 || t.saved != null;       // страница из прошлого запуска: сначала берём её из кэша, без трафика
            }
            // режим снимка: только кэш, при промахе onReceivedError открывает MHTML; иначе кэш, а при промахе сеть
            if (t.cacheOnce) s.setCacheMode(rm == 1 || rm == 3 ? WebSettings.LOAD_CACHE_ONLY : WebSettings.LOAD_CACHE_ELSE_NETWORK);
            // YouTube после сбоя или перезапуска: сначала снимок с прежней лентой, живая страница по ↻
            if (rm != 2 && (t.wantSnap || t.cacheOnce && isYt(t.url))) {
                t.wantSnap = false;
                t.cacheOnce = false;
                s.setCacheMode(WebSettings.LOAD_DEFAULT);
                if (loadSnapshot(t, w)) { t.saved = null; return; }
            }
            if (t.saved != null) {
                WebBackForwardList l = w.restoreState(t.saved);
                t.saved = null;
                if (l != null) return;
            }
            String u = t.url == null || t.url.length() == 0 ? home() : t.url;
            t.url = u;
            w.loadUrl(u);
        }

        private String escapeHtml(String s) {
            return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        }

        private final class Client extends WebViewClient {
            private final Tab t;
            Client(Tab t) { this.t = t; }

            @Override public void onPageStarted(WebView v, String url, Bitmap icon) {
                String prevHost = hostOf(t.url);
                boolean snap = isSnap(t, url);
                if (!snap) { t.snapUrl = null; t.url = url; }
                if (!snap && !prevHost.equals(hostOf(url))) {
                    t.icon = null;
                    t.iconHost = null;
                    try { new File(thumbDir(), t.uid + "_i.png").delete(); } catch (Throwable ignored) { }
                }
                if (t == cur) setDockHidden(false, true);
                t.loading = true;
                t.progress = 5;
                updateLoadDots();
                if (t.voiceStage >= 2) { t.voiceStage = 3; if (t == voiceTab) voiceAbort(); }     // страницу перезагрузили
                injectScripts(t, url, true);
                refreshDark(t, url);
                if (t == cur) refreshUi();
            }

            @Override public void onPageFinished(WebView v, String url) {
                if (t.cacheOnce) {
                    t.cacheOnce = false;
                    try { v.getSettings().setCacheMode(WebSettings.LOAD_DEFAULT); } catch (Throwable ignored) { }
                }
                if (isSnap(t, url)) {
                    try { v.getSettings().setAllowFileAccess(false); } catch (Throwable ignored) { }
                } else {
                    t.url = url;
                    final Tab st = t;
                    h.postDelayed(new Runnable() {
                        @Override public void run() { if (!closed && !st.loading) saveSnapshot(st); }
                    }, 2500);
                }
                if (!ytLoop && isYt(t.url)) { ytLoop = true; h.postDelayed(ytSave, 20000); }
                t.loading = false;
                t.progress = 100;
                updateLoadDots();
                injectScripts(t, url, false);
                syncDocStart(t);
                if (sp.getBoolean("force_zoom", true)) v.evaluateJavascript(FORCE_ZOOM_JS, null);
                if (sp.getBoolean("links_by_scripts", true)) v.evaluateJavascript(LINKS_OFF_JS, null);
                v.evaluateJavascript(DL_NAME_JS, null);
                probeBar(t);
                if (t.icon == null && iconOf(t) == null) fetchFavicon(t);
                if (t == cur) {
                    refreshUi();
                    final Tab tt = t;
                    h.postDelayed(new Runnable() {
                        @Override public void run() { if (!closed) captureThumb(tt); }
                    }, 900);
                }
                saveTabs();
            }

            @Override public android.webkit.WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return localPage(r.getUrl());
            }

            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                return handleUrl(t, r.getUrl().toString(), r.isForMainFrame(), r.hasGesture());
            }

            @Override public void doUpdateVisitedHistory(WebView v, String url, boolean isReload) {
                if (!isSnap(t, url)) t.url = url;
                if (t == cur) refreshUi();
            }

            @Override public void onReceivedError(final WebView v, android.webkit.WebResourceRequest req, android.webkit.WebResourceError err) {
                if (!t.cacheOnce || (restoreMode() != 1 && restoreMode() != 3) || !req.isForMainFrame()) return;
                t.cacheOnce = false;            // в кэше WebView страницы нет
                v.post(new Runnable() {
                    @Override public void run() {
                        if (closed || t.wv != v) return;
                        v.getSettings().setCacheMode(WebSettings.LOAD_DEFAULT);
                        if (!loadSnapshot(t, v)) v.reload();      // снимка нет: берём из сети
                    }
                });
            }

            @Override public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail d) {
                logFail(t, d.didCrash());
                t.wantSnap = isYt(t.url);
                renderGone(t);
                return true;
            }
        }

        private final class Chrome extends WebChromeClient {
            private final Tab t;
            Chrome(Tab t) { this.t = t; }

            @Override public void onProgressChanged(WebView v, int p) {
                t.progress = p;
                if (t == cur) refreshUi();
            }

            @Override public void onReceivedTitle(WebView v, String title) {
                t.title = title == null ? "" : title;
            }

            /** Ошибки и предупреждения консоли страницы (и сообщения VOT) идут в журнал вкладки: меню «Копировать ошибки консоли». */
            @Override public boolean onConsoleMessage(android.webkit.ConsoleMessage m) {
                try {
                    android.webkit.ConsoleMessage.MessageLevel lv = m.messageLevel();
                    String msg = m.message() == null ? "" : m.message();
                    boolean err = lv == android.webkit.ConsoleMessage.MessageLevel.ERROR;
                    boolean warn = lv == android.webkit.ConsoleMessage.MessageLevel.WARNING;
                    if (err || warn || msg.contains("VOT")) {
                        String src = m.sourceId() == null ? "" : m.sourceId();
                        if (src.length() > 80) src = "…" + src.substring(src.length() - 80);
                        consoleLog(t, err ? "ERROR" : (warn ? "WARN" : "LOG"), msg + (src.length() > 0 ? "  [" + src + ":" + m.lineNumber() + "]" : ""));
                    }
                } catch (Throwable ignored) { }
                return super.onConsoleMessage(m);
            }

            @Override public void onReceivedIcon(WebView v, Bitmap icon) {
                if (icon == null) return;
                try {
                    Bitmap sc = Bitmap.createScaledBitmap(icon, dp(32), dp(32), true);
                    t.icon = sc;
                    saveBitmapAsync(sc, new File(thumbDir(), t.uid + "_i.png"), true);
                } catch (Throwable ignored) { }
            }

            @Override public boolean onCreateWindow(WebView v, boolean isDialog, boolean isUserGesture, android.os.Message msg) {
                if (!isUserGesture) return false;                  // всплывающие окна без нажатия не открываем
                Tab n = new Tab(nextId++, "", t.profile);
                n.opener = t;
                n.group = t.group;
                n.popup = true;
                tabs.add(n);
                selectTab(n);
                if (n.wv == null || n.blocked) { closeTab(n); return false; }
                WebView.WebViewTransport tr = (WebView.WebViewTransport) msg.obj;
                tr.setWebView(n.wv);
                msg.sendToTarget();
                return true;
            }

            @Override public void onCloseWindow(WebView v) {
                if (tabs.size() > 1) closeTabKeep(t);       // страница закрыла себя сама: вкладка остаётся в истории закрытых
            }

            @Override public boolean onJsAlert(WebView v, String url, String message, final JsResult r) {
                t.pendingJs = r;
                showConfirm(hostOf(url) + " сообщает", message, "OK", null, new Runnable() {
                    @Override public void run() { done(r, true); }
                }, new Runnable() {
                    @Override public void run() { done(r, false); }
                });
                return true;
            }

            @Override public boolean onJsConfirm(WebView v, String url, String message, final JsResult r) {
                t.pendingJs = r;
                showConfirm(hostOf(url) + " спрашивает", message, "OK", "Отмена", new Runnable() {
                    @Override public void run() { done(r, true); }
                }, new Runnable() {
                    @Override public void run() { done(r, false); }
                });
                return true;
            }

            @Override public boolean onJsPrompt(WebView v, String url, String message, String def, final JsPromptResult r) {
                t.pendingJs = r;
                showPrompt(hostOf(url) + " спрашивает", message, def, new PromptDone() {
                    @Override public void done(String value) {
                        t.pendingJs = null;
                        if (value == null) r.cancel(); else r.confirm(value);
                    }
                });
                return true;
            }

            @Override public boolean onJsBeforeUnload(WebView v, String url, String message, JsResult r) {
                r.confirm();
                return true;
            }

            private void done(JsResult r, boolean ok) {
                t.pendingJs = null;
                if (ok) r.confirm(); else r.cancel();
            }

            @Override public void onShowCustomView(View v, CustomViewCallback cb) {
                if (customView != null) { cb.onCustomViewHidden(); return; }
                showCustomView(v, cb);
            }

            @Override public void onHideCustomView() { hideCustomView(); }

            @Override public Bitmap getDefaultVideoPoster() {
                return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
            }

            @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileCb != null) fileCb.onReceiveValue(null);          // предыдущий выбор не завершён: отвечаем «ничего»
                fileCb = cb;
                try {
                    act.startActivityForResult(p.createIntent(), REQ_FILE);
                } catch (Throwable e) {
                    fileCb = null;
                    cb.onReceiveValue(null);
                    toast("Нет приложения для выбора файла");
                }
                return true;
            }

            @Override public void onPermissionRequest(PermissionRequest r) { r.deny(); }

            @Override public void onGeolocationPermissionsShowPrompt(String origin, android.webkit.GeolocationPermissions.Callback cb) {
                cb.invoke(origin, false, false);
            }
        }

        private void renderGone(Tab t) {
            boolean wasCur = t == cur;
            if (t.wv != null && wasCur) content.removeView(t.wv);
            destroyWebView(t);
            toast("Страница аварийно закрылась, загружаю заново");
            if (wasCur) {
                cur = null;
                selectTab(t);
            }
        }

        private void showCustomView(View v, WebChromeClient.CustomViewCallback cb) {
            customView = v;
            customCb = cb;
            v.setBackgroundColor(Color.BLACK);
            addView(v, new FrameLayout.LayoutParams(-1, -1));
            column.setVisibility(View.GONE);
            savedUi = act.getWindow().getDecorView().getSystemUiVisibility();
            act.getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        }

        private void hideCustomView() {
            if (customView == null) return;
            removeView(customView);
            customView = null;
            column.setVisibility(View.VISIBLE);
            act.getWindow().getDecorView().setSystemUiVisibility(savedUi);
            WebChromeClient.CustomViewCallback cb = customCb;
            customCb = null;
            if (cb != null) cb.onCustomViewHidden();
            requestFocus();
        }

        private boolean isUserScriptUrl(String url) {
            String low = url.toLowerCase(Locale.ROOT);
            if (!(low.startsWith("http://") || low.startsWith("https://"))) return false;
            int end = low.length();
            int qm = low.indexOf('?');
            if (qm >= 0) end = qm;
            int hs = low.indexOf('#');
            if (hs >= 0 && hs < end) end = hs;
            return low.substring(0, end).endsWith(".user.js");
        }

        private boolean handleUrl(Tab t, String url, boolean mainFrame, boolean gesture) {
            String low = url.toLowerCase(Locale.ROOT);
            if (low.startsWith("http://") || low.startsWith("https://")) {
                if (mainFrame && isUserScriptUrl(url)) { offerInstall(url); return true; }
                return false;
            }
            if (low.startsWith("about:") || low.startsWith("data:") || low.startsWith("blob:") || low.startsWith("javascript:")) return false;
            if (low.startsWith("file:") || low.startsWith("content:")) return true;
            if (mainFrame || gesture) stayInBrowser(t, url, gesture);
            return true;
        }

        /**
         * Ссылки «для приложений» не уводят из браузера: берём веб-адрес той же страницы и открываем здесь.
         * Исключение: прямая отправка (intent: с SEND, например в NewPipe/SnapTube из скриптов) — это выбор пользователя.
         */
        private void stayInBrowser(final Tab t, String url, boolean gesture) {
            String web = null;
            try {
                if (url.startsWith("intent:")) {
                    Intent i = Intent.parseUri(url, Intent.URI_INTENT_SCHEME);
                    if (Intent.ACTION_SEND.equals(i.getAction()) || Intent.ACTION_SEND_MULTIPLE.equals(i.getAction())) {
                        launchExternal(t, url);
                        return;
                    }
                    web = i.getDataString();
                    if (!isWeb(web)) web = i.getStringExtra("browser_fallback_url");
                    if (!isWeb(web) && i.getData() != null && "market".equals(i.getData().getScheme())) web = marketToWeb(i.getData());
                } else if (url.startsWith("market:")) {
                    web = marketToWeb(Uri.parse(url));
                } else if (url.startsWith("vnd.youtube:")) {
                    String id = url.substring("vnd.youtube:".length()).replaceFirst("^/+", "");
                    int q = id.indexOf('?');
                    if (q >= 0) id = id.substring(0, q);
                    if (id.matches("[A-Za-z0-9_-]{11}")) web = "https://www.youtube.com/watch?v=" + id;
                }
            } catch (Throwable ignored) { }
            if (!isWeb(web)) {
                if (gesture) toast("Ссылка только для приложения — остаёмся в браузере");
                return;
            }
            // страница, которая снова и снова зовёт приложение, не должна зациклить перезагрузку
            long now = SystemClock.elapsedRealtime();
            if (web.equals(t.url) || (web.equals(lastAppLink) && now - lastAppLinkAt < 10000)) return;
            lastAppLink = web;
            lastAppLinkAt = now;
            final String target = web;
            h.post(new Runnable() {
                @Override public void run() { if (!closed) navigate(t, target); }
            });
        }

        private String lastAppLink;
        private long lastAppLinkAt;

        private boolean isWeb(String u) {
            return u != null && (u.startsWith("http://") || u.startsWith("https://"));
        }

        private String marketToWeb(Uri u) {
            String id = u.getQueryParameter("id");
            if (id != null) return "https://play.google.com/store/apps/details?id=" + Uri.encode(id);
            String q = u.getQueryParameter("q");
            if (q != null) return "https://play.google.com/store/search?c=apps&q=" + Uri.encode(q);
            return null;
        }

        /** intent: (в том числе прямая отправка в NewPipe, SnapTube и т. п.), market:, tel:, mailto: и другие схемы. */
        private void launchExternal(Tab t, String url) {
            try {
                Intent i;
                if (url.startsWith("intent:")) {
                    i = Intent.parseUri(url, Intent.URI_INTENT_SCHEME);
                    // Цели «Поделиться» (SEND) не объявляют категорию BROWSABLE — с ней они не находятся; прямая отправка в NewPipe/SnapTube
                    boolean send = Intent.ACTION_SEND.equals(i.getAction()) || Intent.ACTION_SEND_MULTIPLE.equals(i.getAction());
                    if (!send) i.addCategory(Intent.CATEGORY_BROWSABLE);
                    i.setComponent(null);
                    i.setSelector(null);
                    i.setFlags(i.getFlags() & ~(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION));
                } else {
                    i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                }
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    act.startActivity(i);
                } catch (ActivityNotFoundException e) {
                    String fb = url.startsWith("intent:") ? i.getStringExtra("browser_fallback_url") : null;
                    if (fb != null && (fb.startsWith("http://") || fb.startsWith("https://"))) navigate(t, fb);
                    else toast("Нет приложения для этой ссылки");
                }
            } catch (Throwable e) {
                toast("Не удалось открыть ссылку: " + e.getMessage());
            }
        }

        private void download(Tab t, String url, String ua, String cd, String mime) {
            if (url == null) return;
            String low = url.toLowerCase(Locale.ROOT);
            if (low.startsWith("blob:")) { startBlobDownload(t, url, cd, mime, null); return; }
            if (low.startsWith("data:")) { startDataDownload(url, cd, mime); return; }
            if (!(low.startsWith("http://") || low.startsWith("https://"))) {
                toast("Загрузка этого адреса не поддерживается");
                return;
            }
            if (t != null && t.profile != 0 && t.wv != null) {
                // у отдельного профиля свои cookies, DownloadManager их не получит: качаем из самой страницы (fetch с cookies профиля);
                // если страница не может (чужой домен, CORS), остаётся обычная загрузка без cookies
                final Tab ft = t;
                final String fu = url, fua = ua, fcd = cd, fmime = mime;
                startBlobDownload(t, url, cd, mime, new Runnable() {
                    @Override public void run() { downloadViaManager(ft, fu, fua, fcd, fmime); }
                });
                return;
            }
            downloadViaManager(t, url, ua, cd, mime);
        }

        private void downloadViaManager(Tab t, String url, String ua, String cd, String mime) {
            try {
                String name = URLUtil.guessFileName(url, cd, mime);
                DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url));
                if (mime != null && mime.length() > 0) r.setMimeType(mime);
                if (ua != null) r.addRequestHeader("User-Agent", ua);
                if (t.profile == 0) {
                    String ck = CookieManager.getInstance().getCookie(url);
                    if (ck != null) r.addRequestHeader("Cookie", ck);
                }
                r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                r.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
                final DownloadManager dm = (DownloadManager) act.getSystemService(Context.DOWNLOAD_SERVICE);
                final long id = dm.enqueue(r);
                final Dl d = newDl(name);
                d.dmId = id;
                d.mime = mime;
                if (t.profile != 0) d.hint = " · без cookies профиля";
                d.cancel = new Runnable() {
                    @Override public void run() { try { dm.remove(id); } catch (Throwable ignored) { } }
                };
                updateDl(d);
                startDlTick();
            } catch (Throwable e) {
                toast("Не удалось начать загрузку: " + e.getMessage());
            }
        }

        // ------------------------------------------------------------ панель загрузок

        /** Одна строка панели: имя, проценты, полоса, размер; крестик отменяет, после окончания нажатие открывает файл. */
        private final class Dl {
            String name;
            long dmId = -1;
            long done;
            long total = -1;
            boolean finished, ok, cancelled;
            Uri uri;
            String mime;
            String hint = "";
            int tick;
            Runnable cancel;
            LinearLayout row;
            TextView title, pct, info;
            DlBar pb;
        }

        private Dl newDl(String name) {
            final Dl d = new Dl();
            d.name = name;
            d.row = new LinearLayout(act);
            d.row.setOrientation(LinearLayout.VERTICAL);
            d.row.setPadding(dp(12), dp(8), dp(12), dp(10));
            d.row.setBackground(round(0xF01E1E1E, 14, C_ACCENT, 1));
            try { d.row.setElevation(dp(6)); } catch (Throwable ignored) { }
            LinearLayout top = new LinearLayout(act);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);
            d.title = new TextView(act);
            d.title.setTextColor(C_TEXT);
            d.title.setTextSize(14);
            d.title.setSingleLine(true);
            d.title.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            d.pct = new TextView(act);
            d.pct.setTextColor(C_ACCENT);
            d.pct.setTextSize(13);
            d.pct.setPadding(dp(8), 0, 0, 0);
            TextView x = new TextView(act);
            x.setText("✕");
            x.setTextColor(C_TEXT2);
            x.setTextSize(17);
            x.setPadding(dp(14), dp(2), dp(2), dp(2));
            x.setContentDescription("Отменить загрузку");
            x.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (d.finished) { removeDl(d); return; }
                    d.cancelled = true;
                    if (d.cancel != null) d.cancel.run();
                    finishDl(d, false, null);
                }
            });
            top.addView(d.title, new LinearLayout.LayoutParams(0, -2, 1f));
            top.addView(d.pct, new LinearLayout.LayoutParams(-2, -2));
            top.addView(x, new LinearLayout.LayoutParams(-2, -2));
            d.row.addView(top, new LinearLayout.LayoutParams(-1, -2));
            d.pb = new DlBar(act);
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-1, dp(5));
            plp.topMargin = dp(6);
            d.row.addView(d.pb, plp);
            d.info = new TextView(act);
            d.info.setTextColor(C_TEXT2);
            d.info.setTextSize(12);
            d.info.setPadding(0, dp(4), 0, 0);
            d.row.addView(d.info, new LinearLayout.LayoutParams(-1, -2));
            d.row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (!d.finished) return;
                    if (d.ok) openDl(d); else removeDl(d);
                }
            });
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
            rlp.bottomMargin = dp(6);
            // не больше четырёх строк: сначала убираем самые старые из завершённых
            while (dls.size() >= 4) {
                Dl old = null;
                for (Dl o : dls) if (o.finished) { old = o; break; }
                if (old == null) break;
                removeDl(old);
            }
            dls.add(d);
            dlPanel.addView(d.row, rlp);
            dlPanel.setVisibility(View.VISIBLE);
            updateDl(d);
            return d;
        }

        private void removeDl(Dl d) {
            dls.remove(d);
            if (d.row.getParent() == dlPanel) dlPanel.removeView(d.row);
            if (dls.isEmpty()) dlPanel.setVisibility(View.GONE);
        }

        private String fmtSize(long b) {
            if (b < 1024) return b + " Б";
            if (b < 1024L * 1024) return String.format(Locale.getDefault(), "%.0f КБ", b / 1024.0);
            if (b < 1024L * 1024 * 1024) return String.format(Locale.getDefault(), "%.1f МБ", b / 1048576.0);
            return String.format(Locale.getDefault(), "%.2f ГБ", b / 1073741824.0);
        }

        private void updateDl(Dl d) {
            if (d.finished) return;
            d.title.setText("⬇ " + d.name);
            if (d.total > 0) {
                int p = (int) Math.min(100, d.done * 100 / d.total);
                d.pct.setText(p + "%");
                d.pb.set(d.done / (float) d.total, C_ACCENT);
                d.info.setText(fmtSize(d.done) + " из " + fmtSize(d.total) + d.hint);
            } else {
                d.tick++;
                d.pct.setText(d.done > 0 ? fmtSize(d.done) : "");
                d.pb.set(((d.tick * 7) % 90 + 5) / 100f, C_ACCENT);       // размер неизвестен: полоса ходит туда-сюда
                d.info.setText((d.done > 0 ? "Размер неизвестен" : "Подготовка…") + d.hint);
            }
            d.row.setContentDescription("Загрузка " + d.name + (d.total > 0 ? ", " + (int) Math.min(100, d.done * 100 / d.total) + " процентов" : ""));
        }

        private void finishDl(final Dl d, boolean ok, String msg) {
            if (d.finished) return;
            d.finished = true;
            d.ok = ok;
            if (d.cancelled) {
                toast("Загрузка отменена: " + d.name);
                removeDl(d);
                return;
            }
            int col = ok ? 0xFF81C784 : 0xFFE57373;
            d.title.setText((ok ? "✔ " : "✕ ") + d.name);
            d.pct.setText(ok ? "100%" : "");
            d.pct.setTextColor(col);
            d.pb.set(ok ? 1f : (d.total > 0 ? d.done / (float) d.total : 0f), col);
            d.info.setText(ok ? "Сохранено в «Загрузки» · нажмите, чтобы открыть" : "Не удалось: " + msg + " · нажмите, чтобы убрать");
            d.row.setBackground(round(0xF01E1E1E, 14, col, 2));
            String say = ok ? "Файл сохранён: " + d.name : "Загрузка не удалась: " + d.name + ", " + msg;
            d.row.setContentDescription(say);
            try { d.row.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); } catch (Throwable ignored) { }
            try { d.row.announceForAccessibility(say); } catch (Throwable ignored) { }
            toast(say);
            if (ok) {
                h.postDelayed(new Runnable() {
                    @Override public void run() { if (dls.contains(d)) removeDl(d); }
                }, 12000);
            }
        }

        private void openDl(Dl d) {
            try {
                if (d.uri != null) {
                    Intent i = new Intent(Intent.ACTION_VIEW);
                    i.setDataAndType(d.uri, d.mime != null && d.mime.length() > 0 ? d.mime : "*/*");
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    act.startActivity(i);
                    return;
                }
            } catch (Throwable ignored) { }
            try {
                Intent i = new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                act.startActivity(i);
            } catch (Throwable e) {
                toast("Нет приложения, чтобы открыть файл");
            }
        }

        private final Runnable dlTick = new Runnable() {
            @Override public void run() {
                boolean any = false;
                for (Dl d : new ArrayList<Dl>(dls)) {
                    if (d.dmId >= 0 && !d.finished) { any = true; pollDm(d); }
                }
                if (any && !closed && !detached) h.postDelayed(this, 400); else dlTickOn = false;
            }
        };

        private void startDlTick() {
            if (dlTickOn) return;
            dlTickOn = true;
            h.postDelayed(dlTick, 300);
        }

        private String dmReason(int r, Dl d) {
            switch (r) {
                case DownloadManager.ERROR_INSUFFICIENT_SPACE: return "нет места на устройстве";
                case DownloadManager.ERROR_DEVICE_NOT_FOUND: return "нет накопителя";
                case DownloadManager.ERROR_FILE_ALREADY_EXISTS: return "файл уже существует";
                case DownloadManager.ERROR_FILE_ERROR: return "ошибка записи файла";
                case DownloadManager.ERROR_HTTP_DATA_ERROR: return "обрыв передачи";
                case DownloadManager.ERROR_TOO_MANY_REDIRECTS: return "слишком много перенаправлений";
                case DownloadManager.ERROR_UNHANDLED_HTTP_CODE: return "неожиданный ответ сервера";
                case DownloadManager.ERROR_CANNOT_RESUME: return "нельзя продолжить";
                default: break;
            }
            if (r >= 400 && r < 600) return "сервер ответил " + r + (d.hint.length() > 0 ? " (нужен вход: у профиля нет cookies)" : "");
            return "код " + r;
        }

        private void pollDm(Dl d) {
            android.database.Cursor c = null;
            try {
                DownloadManager dm = (DownloadManager) act.getSystemService(Context.DOWNLOAD_SERVICE);
                c = dm.query(new DownloadManager.Query().setFilterById(d.dmId));
                if (c == null || !c.moveToFirst()) {        // запись удалена из «Загрузок»
                    d.cancelled = true;
                    finishDl(d, false, null);
                    return;
                }
                int st = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                long got = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
                long tot = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES));
                int reason = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON));
                d.done = got;
                d.total = tot > 0 ? tot : -1;
                if (st == DownloadManager.STATUS_SUCCESSFUL) {
                    try { d.uri = dm.getUriForDownloadedFile(d.dmId); } catch (Throwable ignored) { }
                    String mt = c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_MEDIA_TYPE));
                    if (mt != null && mt.length() > 0) d.mime = mt;
                    finishDl(d, true, null);
                } else if (st == DownloadManager.STATUS_FAILED) {
                    finishDl(d, false, dmReason(reason, d));
                } else {
                    updateDl(d);
                    if (st == DownloadManager.STATUS_PAUSED) {
                        d.info.setText("Пауза: " + (reason == DownloadManager.PAUSED_WAITING_FOR_NETWORK ? "ждём сеть"
                                : reason == DownloadManager.PAUSED_QUEUED_FOR_WIFI ? "ждём Wi-Fi" : "ждём повтора") + d.hint);
                    } else if (st == DownloadManager.STATUS_PENDING) {
                        d.info.setText("В очереди" + d.hint);
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (c != null) try { c.close(); } catch (Throwable ignored) { }
            }
        }

        // ------------------------------------------------------------ загрузки blob: и data:

        /** Один приём файла: данные идут порциями из страницы (или разбираются из data:) прямо в «Загрузки». */
        private final class Xfer {
            final String token = randHex(12);
            Tab tab;
            Dl dl;
            String url, cd, mime, name;
            OutputStream os;
            Uri uri;
            File file;
            long size, got, lastUi;
            volatile long last = SystemClock.uptimeMillis();
            volatile boolean begun, done;
            Runnable fallback;           // что делать, если страница не смогла отдать файл (до начала записи)
        }

        private void startBlobDownload(Tab t, String url, String cd, String mime, Runnable fallback) {
            if (t == null || t.wv == null) { toast("Загрузка этого адреса не поддерживается"); return; }
            final Xfer x = new Xfer();
            x.tab = t;
            x.url = url;
            x.cd = cd;
            x.mime = mime;
            x.fallback = fallback;
            x.dl = newDl(fallback != null ? URLUtil.guessFileName(url, cd, mime) : "Файл из страницы");
            x.dl.cancel = new Runnable() { @Override public void run() { xferFail(x, "отменено"); } };
            xfers.put(x.token, x);
            String js = "(function(){var B=window[" + JSONObject.quote(t.dlName) + "],T=" + JSONObject.quote(x.token) + ",U=" + JSONObject.quote(url) + ";"
                    + "function F(m){try{B.fail(T,String(m));}catch(e){}}"
                    + "try{var nm=window.__udName||'',cdh='';window.__udName='';"
                    + "var src=window.__udBlob?window.__udBlob(U):null;"
                    + "(src?Promise.resolve(src):fetch(U,{credentials:'include'}).then(function(r){if(!r.ok)throw new Error('HTTP '+r.status);"
                    + "try{cdh=r.headers.get('content-disposition')||'';}catch(e){}return r.blob();}))"
                    + ".then(function(b){"
                    + "if(!B.begin(T,b.size,b.type||'',nm,cdh))return;"
                    + "var CH=786432,pos=0;"
                    + "function next(){if(pos>=b.size){B.end(T);return;}"
                    + "var rd=new FileReader();"
                    + "rd.onload=function(){var s=String(rd.result),i=s.indexOf(',');if(!B.chunk(T,s.substring(i+1)))return;pos+=CH;setTimeout(next,0);};"
                    + "rd.onerror=function(){F('не удалось прочитать файл');};"
                    + "rd.readAsDataURL(b.slice(pos,Math.min(pos+CH,b.size)));}"
                    + "next();})"
                    + ".catch(function(e){F(e&&e.message?e.message:e);});"
                    + "}catch(e){F(e);}})();";
            t.wv.evaluateJavascript(js, null);
            watchXfer(x);
        }

        private void startDataDownload(final String url, String cd, String mime) {
            final Xfer x = new Xfer();
            x.url = "";
            x.cd = cd;
            x.mime = mime;
            x.dl = newDl("Файл из страницы");
            x.dl.cancel = new Runnable() { @Override public void run() { xferFail(x, "отменено"); } };
            xfers.put(x.token, x);
            pool.execute(new Runnable() {
                @Override public void run() {
                    try {
                        int c = url.indexOf(',');
                        if (c < 0) throw new IOException("неверный адрес data:");
                        String meta = url.substring(5, c);
                        boolean b64 = meta.toLowerCase(Locale.ROOT).endsWith(";base64");
                        String mt = meta.split(";")[0];
                        String payload = url.substring(c + 1);
                        byte[] data = b64 ? Base64.decode(Uri.decode(payload), Base64.DEFAULT) : Uri.decode(payload).getBytes("UTF-8");
                        if (!xferBegin(x, data.length, mt, "", null)) return;
                        if (!xferWrite(x, data)) return;
                        xferEnd(x);
                    } catch (Throwable e) {
                        xferFail(x, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                    }
                }
            });
        }

        /** Если страница не отвечает (ушли на другой адрес, вкладку закрыли), приём не висит вечно. */
        private void watchXfer(final Xfer x) {
            h.postDelayed(new Runnable() {
                @Override public void run() {
                    if (x.done || closed) return;
                    long idle = SystemClock.uptimeMillis() - x.last;
                    if (idle > (x.begun ? 30000 : 20000)) { xferFail(x, "страница не передала файл"); return; }
                    h.postDelayed(this, 5000);
                }
            }, 5000);
        }

        private String nameFromCd(String cd) {
            if (cd == null) return null;
            Matcher m = Pattern.compile("filename\\*?\\s*=\\s*(?:[Uu][Tt][Ff]-8'[^']*')?\"?([^\";]+)\"?").matcher(cd);
            if (!m.find()) return null;
            String n = Uri.decode(m.group(1)).trim();
            return n.length() == 0 ? null : n;
        }

        private String cleanName(String n, String mime) {
            n = n == null ? "" : n.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
            while (n.startsWith(".")) n = n.substring(1);
            if (n.length() > 120) {
                int dot = n.lastIndexOf('.');
                String ext = dot > 0 && n.length() - dot <= 12 ? n.substring(dot) : "";
                n = n.substring(0, 120 - ext.length()) + ext;
            }
            if (n.length() == 0) n = "file";
            if (n.indexOf('.') < 0 && mime != null) {
                String ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime.split(";")[0].trim());
                if (ext != null) n = n + "." + ext;
            }
            return n;
        }

        private void openOut(Xfer x, String name, String mime) throws IOException {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentResolver cr = act.getContentResolver();
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                v.put(MediaStore.MediaColumns.IS_PENDING, 1);
                Uri u = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (u == null) throw new IOException("не удалось создать файл в «Загрузки»");
                x.uri = u;
                x.os = cr.openOutputStream(u);
                if (x.os == null) throw new IOException("не удалось открыть файл для записи");
            } else {
                File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                if (!dir.exists() && !dir.mkdirs()) throw new IOException("нет папки «Загрузки»");
                File f = new File(dir, name);
                int k = 1;
                int dot = name.lastIndexOf('.');
                String base = dot > 0 ? name.substring(0, dot) : name;
                String ext = dot > 0 ? name.substring(dot) : "";
                while (f.exists()) f = new File(dir, base + " (" + (k++) + ")" + ext);
                x.file = f;
                x.os = new FileOutputStream(f);
            }
        }

        private boolean xferBegin(final Xfer x, long size, String mime, String jsName, String cdHeader) {
            synchronized (x) {
                if (x.done) return false;
                String nm = nameFromCd(x.cd);
                if (nm == null) nm = nameFromCd(cdHeader);
                if (nm == null && jsName != null && jsName.trim().length() > 0) nm = jsName;
                String mt = mime != null && mime.length() > 0 ? mime : (x.mime != null && x.mime.length() > 0 ? x.mime : "application/octet-stream");
                if (nm == null) nm = URLUtil.guessFileName(x.url, x.cd, mt);
                nm = cleanName(nm, mt);
                try {
                    openOut(x, nm, mt);
                } catch (Throwable e) {
                    xferFail(x, e.getMessage() == null ? "не удалось создать файл" : e.getMessage());
                    return false;
                }
                x.name = nm;
                x.mime = mt;
                x.size = size;
                x.begun = true;
                x.last = SystemClock.uptimeMillis();
                final Dl d = x.dl;
                final String fn = nm;
                final long total = size;
                h.post(new Runnable() {
                    @Override public void run() {
                        d.name = fn;
                        d.total = total > 0 ? total : -1;
                        d.mime = x.mime;
                        updateDl(d);
                    }
                });
                return true;
            }
        }

        private boolean xferWrite(final Xfer x, byte[] b) {
            synchronized (x) {
                if (x.done || x.os == null) return false;
                try {
                    x.os.write(b);
                } catch (Throwable e) {
                    xferFail(x, e.getMessage() == null ? "ошибка записи" : e.getMessage());
                    return false;
                }
                x.got += b.length;
                long now = SystemClock.uptimeMillis();
                x.last = now;
                if (now - x.lastUi > 120) {
                    x.lastUi = now;
                    final long g = x.got;
                    final Dl d = x.dl;
                    h.post(new Runnable() { @Override public void run() { d.done = g; updateDl(d); } });
                }
                return true;
            }
        }

        private void xferClose(Xfer x, boolean deletePartial) {
            try { if (x.os != null) x.os.close(); } catch (Throwable ignored) { }
            x.os = null;
            if (deletePartial) {
                try {
                    if (x.uri != null) act.getContentResolver().delete(x.uri, null, null);
                    else if (x.file != null) x.file.delete();
                } catch (Throwable ignored) { }
            }
        }

        private void xferEnd(final Xfer x) {
            synchronized (x) {
                if (x.done) return;
                if (x.size > 0 && x.got != x.size) { xferFail(x, "получено " + x.got + " из " + x.size + " байт"); return; }
                xferClose(x, false);
                try {
                    if (x.uri != null) {
                        ContentValues v = new ContentValues();
                        v.put(MediaStore.MediaColumns.IS_PENDING, 0);
                        act.getContentResolver().update(x.uri, v, null, null);
                    }
                } catch (Throwable ignored) { }
                x.done = true;
                xfers.remove(x.token);
                final Dl d = x.dl;
                final long g = x.got;
                final Uri u = x.uri;
                h.post(new Runnable() {
                    @Override public void run() {
                        d.done = g;
                        d.total = g;
                        d.uri = u;
                        finishDl(d, true, null);
                    }
                });
            }
        }

        private void xferFail(final Xfer x, final String msg) {
            synchronized (x) {
                if (x.done) return;
                x.done = true;
                xfers.remove(x.token);
                xferClose(x, true);
            }
            final Dl d = x.dl;
            h.post(new Runnable() {
                @Override public void run() {
                    if (x.fallback != null && !x.begun && !d.cancelled && !d.finished) {
                        d.finished = true;
                        removeDl(d);
                        x.fallback.run();
                        return;
                    }
                    finishDl(d, false, msg == null ? "ошибка" : msg);
                }
            });
        }

        /** Мост приёма файла из страницы. Работает только по ключу (token), выданному при загрузке, которую начал сам браузер. */
        private final class DlBridge {
            private final Tab t;
            DlBridge(Tab t) { this.t = t; }

            private Xfer get(String token) {
                Xfer x = token == null ? null : xfers.get(token);
                return x != null && x.tab == t ? x : null;
            }

            @JavascriptInterface public boolean begin(String token, double size, String mime, String name, String cdh) {
                Xfer x = get(token);
                return x != null && xferBegin(x, (long) size, mime, name, cdh);
            }

            @JavascriptInterface public boolean chunk(String token, String b64) {
                Xfer x = get(token);
                if (x == null) return false;
                try {
                    return xferWrite(x, Base64.decode(b64, Base64.DEFAULT));
                } catch (Throwable e) {
                    xferFail(x, "повреждённые данные");
                    return false;
                }
            }

            @JavascriptInterface public void end(String token) {
                Xfer x = get(token);
                if (x != null) xferEnd(x);
            }

            @JavascriptInterface public void fail(String token, String msg) {
                Xfer x = get(token);
                if (x != null) xferFail(x, msg == null || msg.length() == 0 ? "ошибка страницы" : msg);
            }
        }

        private void offerInstall(final String url) {
            showConfirm("Установить скрипт?", url, "Установить", "Отмена", new Runnable() {
                @Override public void run() {
                    pool.execute(new Runnable() {
                        @Override public void run() {
                            final String r = ScriptStore.install(url);
                            h.post(new Runnable() { @Override public void run() { toast(r); } });
                        }
                    });
                }
            }, null);
        }

        // ------------------------------------------------------------ скрипты

        private void injectScripts(Tab t, String url, boolean early) {
            if (t.wv == null || t.blocked || url == null) return;
            if (isSnap(t, url)) url = t.snapUrl;                       // MHTML-снимок: скрипты подбираются и работают как для страницы-оригинала
            String low = url.toLowerCase(Locale.ROOT);
            if (!(low.startsWith("http://") || low.startsWith("https://"))) return;
            if (early) t.resetScripts();                               // началась новая страница
            if (early) consoleLog(t, "PAGE", url);
            if (early && msTab == t) msRelease();                      // старая страница больше не управляет медиа-сессией
            if (sp.getBoolean("tts_bridge", true)) {                   // fallback для WebView без document-start API
                injectTtsPolyfill(t);
            }
            injectMsPolyfill(t);
            for (UserScript s : ScriptStore.list()) {
                if (!sp.getBoolean("script_on:" + s.fileName, true)) continue;
                if (early && !"document-start".equals(s.runAt)) continue;
                if (early && t.docStart.containsKey(s.fileName)) continue;      // этот скрипт уже внедряется до страницы средствами WebView
                if (!s.applies(url)) continue;
                Injected inj = t.byScript.get(s.id());
                if (inj == null) {
                    inj = new Injected(s);
                    t.byScript.put(s.id(), inj);
                    t.injected.put(inj.nonce, inj);
                }
                try {
                    t.wv.evaluateJavascript(buildScript(s, inj, t.bridgeName), null);
                    consoleLog(t, "SCRIPT", "запущен " + s.name + (s.version.length() > 0 ? " " + s.version : "") + " (" + s.runAt + ")"
                            + (s.require.isEmpty() ? "" : "; @require не поддерживается, пропущено: " + s.require.size()));
                } catch (Throwable ignored) { }
            }
        }

        // ------------------------------------------------------------ журнал консоли вкладки (для «Копировать ошибки консоли»)

        /** Строка в журнал консоли вкладки; зовётся и из потока запросов, поэтому под замком. Хранятся последние 300 строк. */
        private void consoleLog(Tab t, String kind, String text) {
            if (t == null || text == null) return;
            String line = new java.text.SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new java.util.Date()) + " " + kind + ": "
                    + (text.length() > 600 ? text.substring(0, 600) + "…" : text);
            synchronized (t.consoleLog) {
                t.consoleLog.add(line);
                while (t.consoleLog.size() > 300) t.consoleLog.remove(0);
            }
        }

        private int consoleCount(Tab t) {
            synchronized (t.consoleLog) { return t.consoleLog.size(); }
        }

        /** Журнал вкладки одним текстом с шапкой (адрес, профиль, UA, версия Android); при переполнении остаётся конец. */
        private String consoleDump(Tab t) {
            List<String> copy;
            synchronized (t.consoleLog) { copy = new ArrayList<String>(t.consoleLog); }
            StringBuilder sb = new StringBuilder();
            sb.append("Страница: ").append(t.url == null ? "" : t.url).append('\n');
            sb.append("Профиль: ").append(profileName(t.profile)).append('\n');
            sb.append("UA: ").append(userAgentFor(t)).append('\n');
            sb.append("Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
            sb.append("Строк в журнале: ").append(copy.size()).append("\n\n");
            StringBuilder body = new StringBuilder();
            for (String s : copy) body.append(s).append('\n');
            String b = body.toString();
            if (b.length() > 90000) b = "…\n" + b.substring(b.length() - 90000);
            return sb.append(b).toString();
        }

        /** Отдаёт ссылку открытой страницы модулю «VOT перевод» (приёмник «Поделиться» хоста, тип text/x-votaudio). */
        private void sendToVot(Tab t) {
            if (t == null || t.url == null || t.url.length() == 0) return;
            try {
                Intent i = new Intent(Intent.ACTION_SEND).setType("text/x-votaudio")
                        .setClassName(act.getPackageName(), "im.manus.universalhost.ModuleShareActivity")
                        .putExtra(Intent.EXTRA_TEXT, t.url)
                        .putExtra(Intent.EXTRA_SUBJECT, t.title == null ? "" : t.title);
                act.startActivity(i);
            } catch (Throwable e) {
                toast("Модуль «VOT перевод» не установлен или выключен: " + e);
            }
        }

        private void copyConsole(Tab t) {
            if (t == null) return;
            int n = consoleCount(t);
            if (n == 0) { toast("Журнал консоли этой вкладки пуст: ошибок не было"); return; }
            try {
                ((ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE))
                        .setPrimaryClip(ClipData.newPlainText("console", consoleDump(t)));
                toast("Скопировано строк журнала консоли: " + n);
            } catch (Throwable e) {
                toast("Не удалось скопировать: " + e);
            }
        }

        private void clearConsole(Tab t) {
            if (t == null) return;
            synchronized (t.consoleLog) { t.consoleLog.clear(); }
            toast("Журнал консоли очищен");
        }

        private SharedPreferences values() {
            return act.getSharedPreferences(VALUES_PREFS, Context.MODE_PRIVATE);
        }

        private void broadcastValue(final Tab src, final Injected from, final String key, final String oldJ, final String newJ) {
            h.post(new Runnable() {
                @Override public void run() {
                    if (closed) return;
                    for (Tab t : tabs) {
                        Injected i = t.byScript.get(from.script.id());
                        if (i == null || t.wv == null) continue;
                        t.wv.evaluateJavascript("try{window['" + i.disp + "'].v(" + q(key) + "," + q(oldJ) + "," + q(newJ) + ","
                                + (t != src) + ")}catch(e){}", null);
                    }
                }
            });
        }

        private boolean hostAllowed(UserScript s, String pageHost, String target) {
            String host = target.toLowerCase(Locale.ROOT);
            if (host.length() == 0) return false;
            if (s.connect.isEmpty()) return host.equals(pageHost) || host.endsWith("." + pageHost);
            for (String c : s.connect) {
                if (c.equals("*")) return true;
                if (c.equals("self")) { if (host.equals(pageHost) || host.endsWith("." + pageHost)) return true; continue; }
                if (host.equals(c) || host.endsWith("." + c)) return true;
            }
            return false;
        }

        /** GM_xmlhttpRequest: только http/https, хост по @connect (без @connect только сайт самой страницы), редиректы проверяются заново. */
        private void runXhr(final Tab t, final Injected inj, final int id, String reqJson) {
            final JSONObject req;
            try {
                req = new JSONObject(reqJson);
            } catch (JSONException e) {
                return;
            }
            final String pageHost = hostOf(t.url);
            final String key = inj.nonce + ":" + id;
            try {
                pool.execute(new Runnable() {
                    @Override public void run() {
                        final JSONObject out = xhrFetch(t, inj, key, req, pageHost);
                        final String js = "try{window['" + inj.disp + "'].x(" + id + "," + forJs(out.toString()) + ")}catch(e){}";
                        h.post(new Runnable() {
                            @Override public void run() {
                                if (!closed && t.wv != null && t.injected.containsKey(inj.nonce)) t.wv.evaluateJavascript(js, null);
                            }
                        });
                    }
                });
            } catch (Throwable ignored) { }
        }

        private JSONObject xhrFetch(Tab t, Injected inj, String key, JSONObject req, String pageHost) {
            JSONObject out = new JSONObject();
            HttpURLConnection c = null;
            try {
                String method = req.optString("method", "GET").toUpperCase(Locale.ROOT);
                if (!(method.equals("GET") || method.equals("POST") || method.equals("HEAD") || method.equals("PUT")
                        || method.equals("DELETE") || method.equals("OPTIONS"))) throw new IOException("метод " + method + " не поддерживается");
                String cur = req.optString("url");
                String data = req.isNull("data") ? null : req.optString("data", null);
                String b64 = req.isNull("b64") ? null : req.optString("b64", null);
                // Бинарное тело (ArrayBuffer/Uint8Array, например protobuf у VOT) приходит в base64 — раньше превращалось в строку и портилось
                byte[] reqBody = b64 != null ? Base64.decode(b64, Base64.DEFAULT) : (data != null ? data.getBytes(Charset.forName("UTF-8")) : null);
                JSONObject headers = req.optJSONObject("headers");
                String type = req.optString("responseType", "");
                boolean binary = type.equals("arraybuffer") || type.equals("blob");
                int timeout = req.optInt("timeout", 0);
                for (int hop = 0; hop < 6; hop++) {
                    URL u = new URL(cur);
                    String proto = u.getProtocol();
                    if (!(proto.equals("http") || proto.equals("https"))) throw new SecurityException("схема " + proto);
                    if (!hostAllowed(inj.script, pageHost, u.getHost())) throw new SecurityException("хост " + u.getHost() + " не разрешён в @connect");
                    if (t.aborted.contains(key)) throw new InterruptedIOException2();
                    c = (HttpURLConnection) u.openConnection();
                    t.conns.put(key, c);
                    c.setInstanceFollowRedirects(false);
                    c.setConnectTimeout(timeout > 0 ? timeout : 20000);
                    c.setReadTimeout(timeout > 0 ? timeout : 30000);
                    c.setRequestMethod(method);
                    c.setRequestProperty("User-Agent", userAgentFor(t));   // WebView.getSettings() нельзя звать из потока запроса: падало «method was called on thread pool-…»
                    if (headers != null) {
                        java.util.Iterator<String> it = headers.keys();
                        while (it.hasNext()) {
                            String k = it.next();
                            if (k.equalsIgnoreCase("host") || k.equalsIgnoreCase("content-length")) continue;
                            c.setRequestProperty(k, headers.optString(k));
                        }
                    }
                    if (reqBody != null && !method.equals("GET") && !method.equals("HEAD")) {
                        c.setDoOutput(true);
                        OutputStream os = c.getOutputStream();
                        os.write(reqBody);
                        os.close();
                    }
                    int code = c.getResponseCode();
                    if (code >= 300 && code < 400 && c.getHeaderField("Location") != null) {
                        cur = new URL(u, c.getHeaderField("Location")).toString();
                        if (code == 303 || ((code == 301 || code == 302) && method.equals("POST"))) { method = "GET"; data = null; reqBody = null; }
                        c.disconnect();
                        continue;
                    }
                    if (code >= 400) consoleLog(t, "GM-XHR", inj.script.name + ": HTTP " + code + " " + method + " " + cur);
                    InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                    byte[] body = in == null ? new byte[0] : Net.readAll(in, binary ? 6 * 1024 * 1024 : 10 * 1024 * 1024);
                    if (t.aborted.contains(key)) throw new InterruptedIOException2();
                    out.put("kind", "load");
                    out.put("status", code);
                    out.put("statusText", c.getResponseMessage() == null ? "" : c.getResponseMessage());
                    out.put("finalUrl", cur);
                    StringBuilder hs = new StringBuilder();
                    for (Map.Entry<String, List<String>> e : c.getHeaderFields().entrySet()) {
                        if (e.getKey() == null) continue;
                        hs.append(e.getKey()).append(": ");
                        for (int i = 0; i < e.getValue().size(); i++) hs.append(i > 0 ? ", " : "").append(e.getValue().get(i));
                        hs.append("\r\n");
                    }
                    out.put("headers", hs.toString());
                    String ct = c.getContentType();
                    if (binary) {
                        out.put("b64", Base64.encodeToString(body, Base64.NO_WRAP));
                        out.put("mime", ct == null ? "" : ct);
                    } else {
                        Charset cs = Charset.forName("UTF-8");
                        if (ct != null) {
                            Matcher m = Pattern.compile("charset=([\\w-]+)", Pattern.CASE_INSENSITIVE).matcher(ct);
                            if (m.find()) { try { cs = Charset.forName(m.group(1)); } catch (Throwable ignored) { } }
                        }
                        out.put("text", new String(body, cs));
                    }
                    return out;
                }
                throw new IOException("слишком много редиректов");
            } catch (InterruptedIOException2 e) {
                put(out, "kind", "abort");
            } catch (SocketTimeoutException e) {
                put(out, "kind", "timeout");
                consoleLog(t, "GM-XHR", inj.script.name + ": таймаут " + req.optString("url"));
            } catch (Throwable e) {
                put(out, "kind", t.aborted.contains(key) ? "abort" : "error");
                put(out, "error", String.valueOf(e.getMessage()));
                if (!t.aborted.contains(key)) consoleLog(t, "GM-XHR", inj.script.name + ": ошибка " + req.optString("url") + " -> " + e);
                if (e instanceof SecurityException) {
                    final String why = inj.script.name + ": " + e.getMessage();
                    h.post(new Runnable() { @Override public void run() { if (!closed) toast(why); } });
                }
            } finally {
                t.conns.remove(key);
                t.aborted.remove(key);
                if (c != null) c.disconnect();
            }
            return out;
        }

        private void put(JSONObject o, String k, String v) {
            try { o.put(k, v); } catch (JSONException ignored) { }
        }

        /** Мост для страницы: каждый вызов проверяет ключ (nonce) запуска скрипта и его @grant. */
        private final class Bridge {
            private final Tab t;
            Bridge(Tab t) { this.t = t; }

            private Injected inj(String nonce) { return nonce == null ? null : t.injected.get(nonce); }

            private boolean granted(Injected i, String... names) {
                for (String g : i.script.grant) for (String n : names) if (g.equals(n)) return true;
                return false;
            }

            private String vkey(Injected i, String key) { return i.script.id() + "\t" + key; }

            @JavascriptInterface public String getValue(String nonce, String key) {
                Injected i = inj(nonce);
                return i == null || key == null ? null : values().getString(vkey(i, key), null);
            }

            @JavascriptInterface public void setValue(String nonce, String key, String json) {
                Injected i = inj(nonce);
                if (i == null || key == null || json == null || json.length() > 1024 * 1024) return;
                String old = values().getString(vkey(i, key), null);
                values().edit().putString(vkey(i, key), json).apply();
                broadcastValue(t, i, key, old, json);
            }

            @JavascriptInterface public void deleteValue(String nonce, String key) {
                Injected i = inj(nonce);
                if (i == null || key == null) return;
                String old = values().getString(vkey(i, key), null);
                values().edit().remove(vkey(i, key)).apply();
                if (old != null) broadcastValue(t, i, key, old, null);
            }

            @JavascriptInterface public String listValues(String nonce) {
                Injected i = inj(nonce);
                JSONArray a = new JSONArray();
                if (i != null) {
                    String prefix = i.script.id() + "\t";
                    for (String k : values().getAll().keySet()) if (k.startsWith(prefix)) a.put(k.substring(prefix.length()));
                }
                return forJs(a.toString());
            }

            @JavascriptInterface public boolean voiceArmed(String nonce) {
                return inj(nonce) != null && t.voiceStage == 1;
            }

            @JavascriptInterface public void voiceStart(String nonce) {
                if (inj(nonce) == null) return;
                h.post(new Runnable() { @Override public void run() {
                    if (!closed && t == cur && t.voiceStage > 0) BrowserView.this.voiceStart(t);
                } });
            }

            @JavascriptInterface public void voiceStop(String nonce) {
                if (inj(nonce) == null) return;
                h.post(new Runnable() { @Override public void run() { if (t == voiceTab) BrowserView.this.voiceStop(); } });
            }

            @JavascriptInterface public void voiceStage(String nonce, final int stage) {
                if (inj(nonce) == null) return;
                h.post(new Runnable() { @Override public void run() {
                    if (t.voiceStage > 0) t.voiceStage = stage;
                } });
            }

            @JavascriptInterface public void registerMenu(String nonce, int id, String name) {
                Injected i = inj(nonce);
                if (i != null && name != null && t.menu.size() < 50) t.menu.add(new MenuCmd(i, id, name));
            }

            @JavascriptInterface public void unregisterMenu(String nonce, int id) {
                Injected i = inj(nonce);
                if (i == null) return;
                for (MenuCmd m : t.menu) if (m.inj == i && m.id == id) t.menu.remove(m);
            }

            /** Скрипт просил вкладку, а её не открыли: раньше это было молча. Теперь причина — в журнале вкладки и всплывающей подсказкой. */
            private void rejectOpen(final String why) {
                consoleLog(t, "SCRIPT", "GM_openInTab отклонён: " + why);
                h.post(new Runnable() { @Override public void run() { if (!closed) toast("Вкладка не открыта: " + why); } });
            }

            /** Проверка запроса скрипта на новую вкладку; true — можно открывать. */
            private boolean openAllowed(String nonce, String url) {
                if (url == null) { rejectOpen("пустой адрес"); return false; }
                Injected i = inj(nonce);
                if (i == null) { rejectOpen("запуск скрипта устарел (обновите страницу)"); return false; }
                if (!granted(i, "GM_openInTab", "GM.openInTab")) { rejectOpen("у скрипта нет @grant GM_openInTab"); return false; }
                String low = url.toLowerCase(Locale.ROOT);
                if (!(low.startsWith("http://") || low.startsWith("https://"))) { rejectOpen("адрес не http(s): " + (url.length() > 60 ? url.substring(0, 60) + "…" : url)); return false; }
                return true;
            }

            @JavascriptInterface public void openTab(String nonce, final String url, final boolean background) {
                if (!openAllowed(nonce, url)) return;
                h.post(new Runnable() {
                    @Override public void run() {
                        if (closed) return;
                        if (tabs.size() >= SCRIPT_TAB_LIMIT) { toast("Вкладка не открыта: уже " + tabs.size() + " вкладок"); return; }
                        newTab(url, t.profile, t, !background);
                    }
                });
            }

            /** GM_openInTab(url, {profile: 0..5}): открыть вкладку в выбранном профиле (а не в профиле текущей вкладки). */
            @JavascriptInterface public void openTabP(String nonce, final String url, final boolean background, int profile) {
                if (!openAllowed(nonce, url)) return;
                final int p = Math.max(0, Math.min(PROFILES - 1, profile));
                h.post(new Runnable() {
                    @Override public void run() {
                        if (closed) return;
                        if (tabs.size() >= SCRIPT_TAB_LIMIT) { toast("Вкладка не открыта: уже " + tabs.size() + " вкладок"); return; }
                        newTab(url, p, t, !background);
                    }
                });
            }

            /**
             * GM_openInTab.apps(): [{p, n}] — пакет и название установленных приложений, которым можно отправить текст
             * (ACTION_SEND, text/plain), по алфавиту. Нужен скриптам для выбора приложения (кнопки меню YouTube TTS):
             * сама страница список приложений телефона увидеть не может. Доступно скриптам с @grant GM_openInTab.
             */
            @JavascriptInterface public String apps(String nonce) {
                Injected i = inj(nonce);
                JSONArray a = new JSONArray();
                if (i == null || !granted(i, "GM_openInTab", "GM.openInTab")) return a.toString();
                try {
                    android.content.pm.PackageManager pm = act.getPackageManager();
                    List<android.content.pm.ResolveInfo> l = pm.queryIntentActivities(new Intent(Intent.ACTION_SEND).setType("text/plain"), 0);
                    final Map<String, String> names = new java.util.HashMap<String, String>();
                    for (android.content.pm.ResolveInfo ri : l) {
                        if (ri.activityInfo == null) continue;
                        String pkg = ri.activityInfo.packageName;
                        if (pkg == null || pkg.equals(act.getPackageName()) || names.containsKey(pkg)) continue;
                        CharSequence lab = ri.loadLabel(pm);
                        names.put(pkg, lab == null ? pkg : lab.toString());
                    }
                    List<String> pk = new ArrayList<String>(names.keySet());
                    Collections.sort(pk, new Comparator<String>() {
                        @Override public int compare(String x, String y) {
                            return names.get(x).compareToIgnoreCase(names.get(y));
                        }
                    });
                    for (String pkg : pk) a.put(new JSONObject().put("p", pkg).put("n", names.get(pkg)));
                } catch (Throwable ignored) { }
                return a.toString();
            }

            /** GM_openInTab.profiles(): [{i, n, c, g, img, cur, ok}] — номер, имя, цвет, эмодзи, своя картинка (data:), «профиль текущей вкладки», доступен ли профиль. */
            @JavascriptInterface public String profiles(String nonce) {
                Injected i = inj(nonce);
                JSONArray a = new JSONArray();
                if (i != null && granted(i, "GM_openInTab", "GM.openInTab")) {
                    for (int k = 0; k < PROFILES; k++) {
                        JSONObject o = new JSONObject();
                        try {
                            o.put("i", k);
                            o.put("n", profileName(k));
                            o.put("c", String.format(Locale.ROOT, "#%06X", profileColor(k) & 0xFFFFFF));
                            o.put("cur", k == t.profile);
                            o.put("ok", k == 0 || Profiles.supported());
                            o.put("g", sp.getString("profile_glyph_" + k, ""));      // эмодзи профиля
                            String im = profileImageUri(k);                           // своя картинка профиля (data:), если задана
                            if (im != null) o.put("img", im);
                        } catch (JSONException ignored) { }
                        a.put(o);
                    }
                }
                return forJs(a.toString());
            }

            /** GM_openInTab.darkTheme(): -1 затемнения нет, 0 выключено, 1 включено для сайта текущей вкладки. */
            @JavascriptInterface public int darkGet(String nonce) {
                Injected i = inj(nonce);
                if (i == null || !granted(i, "GM_openInTab", "GM.openInTab") || darkApi() == 0) return -1;
                return darkHostOn(t.url) ? 1 : 0;
            }

            /** GM_openInTab.darkTheme(true/false): включить или выключить тёмную тему для сайта текущей вкладки (запоминается). */
            @JavascriptInterface public int darkSet(String nonce, final boolean on) {
                Injected i = inj(nonce);
                if (i == null || !granted(i, "GM_openInTab", "GM.openInTab") || darkApi() == 0 || darkKey(t.url).length() == 0) return -1;
                darkRemember(t.url, on);
                h.post(new Runnable() {
                    @Override public void run() { applyDarkening(t.wv, on); }
                });
                return on ? 1 : 0;
            }

            @JavascriptInterface public void setClipboard(String nonce, final String text) {
                Injected i = inj(nonce);
                if (i == null || text == null || !granted(i, "GM_setClipboard", "GM.setClipboard")) return;
                h.post(new Runnable() {
                    @Override public void run() {
                        try {
                            ((ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE))
                                    .setPrimaryClip(ClipData.newPlainText("script", text));
                            toast("Скопировано");
                        } catch (Throwable ignored) { }
                    }
                });
            }

            @JavascriptInterface public void xhr(String nonce, int id, String reqJson) {
                Injected i = inj(nonce);
                if (i == null || reqJson == null || !granted(i, "GM_xmlhttpRequest", "GM.xmlHttpRequest", "GM.xmlhttpRequest")) return;
                runXhr(t, i, id, reqJson);
            }

            /** document-start скрипт спрашивает, подходит ли ему адрес загруженной страницы (@match/@include/@exclude и выключатель). */
            @JavascriptInterface public boolean applies(String nonce, String url) {
                Injected i = inj(nonce);
                if (i == null || url == null) return false;
                if (!sp.getBoolean("script_on:" + i.script.fileName, true)) return false;
                if (isSnap(t, url)) url = t.snapUrl;                 // страница открыта из MHTML-снимка: сверяем адрес оригинала
                String low = url.toLowerCase(Locale.ROOT);
                if (!(low.startsWith("http://") || low.startsWith("https://"))) return false;
                return i.script.applies(url);
            }

            @JavascriptInterface public void notif(String nonce, String title, String text) {
                Injected i = inj(nonce);
                if (i == null || !granted(i, "GM_notification", "GM.notification")) return;
                final String msg = (title != null && title.length() > 0 ? title + ": " : "") + (text == null ? "" : text);
                h.post(new Runnable() {
                    @Override public void run() { if (!closed) BrowserView.this.toast(msg); }
                });
            }

            @JavascriptInterface public void dl(String nonce, final String url, final String name) {
                Injected i = inj(nonce);
                if (i == null || url == null || !granted(i, "GM_download", "GM.download")) return;
                h.post(new Runnable() {
                    @Override public void run() {
                        if (closed) return;
                        String cd = name != null && name.length() > 0 ? "attachment; filename=\"" + name.replace("\"", "") + "\"" : null;
                        BrowserView.this.download(t, url, t.wv != null ? t.wv.getSettings().getUserAgentString() : null, cd, null);
                    }
                });
            }

            @JavascriptInterface public void xhrAbort(String nonce, int id) {
                Injected i = inj(nonce);
                if (i == null) return;
                String key = i.nonce + ":" + id;
                t.aborted.add(key);
                HttpURLConnection c = t.conns.get(key);
                if (c != null) c.disconnect();
            }
        }

        // ------------------------------------------------------------ озвучка для скриптов (speechSynthesis поверх TextToSpeech)

        private volatile android.speech.tts.TextToSpeech tts;
        private volatile boolean ttsReady;
        private final List<Runnable> ttsPending = new ArrayList<Runnable>();          // только главный поток
        private final Map<String, Tab> ttsOwner = new ConcurrentHashMap<String, Tab>();

        /** Движок создаётся при первой фразе (или первом запросе голосов); вызывать на главном потоке. */
        private void ensureTts() {
            if (tts != null || closed) return;
            tts = new android.speech.tts.TextToSpeech(act.getApplicationContext(),
                    new android.speech.tts.TextToSpeech.OnInitListener() {
                @Override public void onInit(int status) {
                    ttsReady = status == android.speech.tts.TextToSpeech.SUCCESS;
                    if (ttsReady) {
                        tts.setOnUtteranceProgressListener(new android.speech.tts.UtteranceProgressListener() {
                            @Override public void onStart(String id) { ttsEvent(id, "start"); }
                            @Override public void onDone(String id) { ttsEvent(id, "end"); }
                            @Override public void onError(String id) { ttsEvent(id, "error"); }
                        });
                    }
                    h.post(new Runnable() {
                        @Override public void run() {
                            List<Runnable> jobs = new ArrayList<Runnable>(ttsPending);
                            ttsPending.clear();
                            if (ttsReady) for (Runnable r : jobs) r.run();
                            else if (!jobs.isEmpty()) toast("Не удалось запустить голосовой движок Android");
                            for (Tab t : tabs) {
                                if (t.wv != null) t.wv.evaluateJavascript("try{window.__ubTtsEv('','voices')}catch(e){}", null);
                            }
                        }
                    });
                }
            });
        }

        /** Событие движка (поток биндера) уходит странице на главном потоке. */
        private void ttsEvent(final String id, final String kind) {
            final Tab t = ttsOwner.get(id);
            if (t == null) return;
            if (!kind.equals("start")) ttsOwner.remove(id);
            h.post(new Runnable() {
                @Override public void run() {
                    if (!closed && t.wv != null) {
                        t.wv.evaluateJavascript("try{window.__ubTtsEv(" + q(id) + "," + q(kind) + ")}catch(e){}", null);
                    }
                }
            });
        }

        private final class TtsBridge {
            private final Tab t;
            TtsBridge(Tab t) { this.t = t; }

            @JavascriptInterface public void speak(final String id, final String text, final String lang,
                                                   final float rate, final float pitch) {
                if (id == null || text == null || text.length() == 0) return;
                h.post(new Runnable() {
                    @Override public void run() {
                        if (closed) return;
                        ensureTts();
                        Runnable job = new Runnable() {
                            @Override public void run() {
                                android.speech.tts.TextToSpeech e = tts;
                                if (e == null) return;
                                try {
                                    if (lang != null && lang.length() > 0) {
                                        int languageStatus = e.setLanguage(Locale.forLanguageTag(lang));
                                        if (languageStatus == android.speech.tts.TextToSpeech.LANG_MISSING_DATA
                                                || languageStatus == android.speech.tts.TextToSpeech.LANG_NOT_SUPPORTED) {
                                            e.setLanguage(Locale.getDefault());
                                        }
                                    }
                                    e.setSpeechRate(Math.max(0.1f, Math.min(2.0f, rate > 0 ? rate : 1f)));
                                    e.setPitch(Math.max(0.1f, Math.min(2.0f, pitch > 0 ? pitch : 1f)));
                                    ttsOwner.put(id, t);
                                    String part = text.length() > 3900 ? text.substring(0, 3900) : text;     // Android TTS limit
                                    int result = e.speak(part, android.speech.tts.TextToSpeech.QUEUE_ADD, null, id);
                                    if (result != android.speech.tts.TextToSpeech.SUCCESS) {
                                        ttsOwner.remove(id);
                                        ttsEvent(id, "error");
                                    }
                                } catch (Throwable error) {
                                    ttsOwner.remove(id);
                                    ttsEvent(id, "error");
                                }
                            }
                        };
                        if (ttsReady) job.run(); else ttsPending.add(job);
                    }
                });
            }

            @JavascriptInterface public void cancel() {
                h.post(new Runnable() {
                    @Override public void run() {
                        ttsPending.clear();
                        ttsOwner.clear();
                        android.speech.tts.TextToSpeech e = tts;
                        if (e != null) { try { e.stop(); } catch (Throwable ignored) { } }
                    }
                });
            }

            /** JSON [{n: имя, l: язык}]; пока движок не готов, пусто, а страница получит voiceschanged. */
            @JavascriptInterface public String voices() {
                JSONArray a = new JSONArray();
                android.speech.tts.TextToSpeech e = tts;
                if (e == null) {
                    h.post(new Runnable() { @Override public void run() { ensureTts(); } });
                    return "[]";
                }
                try {
                    if (ttsReady) {
                        Set<android.speech.tts.Voice> vs = e.getVoices();
                        if (vs != null) {
                            for (android.speech.tts.Voice v : vs) {
                                JSONObject o = new JSONObject();
                                o.put("n", v.getName());
                                o.put("l", v.getLocale().toLanguageTag());
                                a.put(o);
                            }
                        }
                    }
                } catch (Throwable ignored) { }
                return forJs(a.toString());
            }
        }

        // ------------------------------------------------------------ mediaSession для страниц (поверх нативной MediaSession)

        private android.media.session.MediaSession msSession;
        private Tab msTab;                  // вкладка, которой сейчас принадлежит сессия; только главный поток

        private final class MsBridge {
            private final Tab t;
            MsBridge(Tab t) { this.t = t; }

            @JavascriptInterface public void update(final String json) {
                if (json == null || json.length() > 20000) return;
                h.post(new Runnable() {
                    @Override public void run() { if (!closed) msUpdate(t, json); }
                });
            }
        }

        private long msAction(String name) {
            if (name.equals("play")) return android.media.session.PlaybackState.ACTION_PLAY;
            if (name.equals("pause")) return android.media.session.PlaybackState.ACTION_PAUSE;
            if (name.equals("stop")) return android.media.session.PlaybackState.ACTION_STOP;
            if (name.equals("nexttrack")) return android.media.session.PlaybackState.ACTION_SKIP_TO_NEXT;
            if (name.equals("previoustrack")) return android.media.session.PlaybackState.ACTION_SKIP_TO_PREVIOUS;
            if (name.equals("seekbackward")) return android.media.session.PlaybackState.ACTION_REWIND;
            if (name.equals("seekforward")) return android.media.session.PlaybackState.ACTION_FAST_FORWARD;
            if (name.equals("seekto")) return android.media.session.PlaybackState.ACTION_SEEK_TO;
            return 0;
        }

        /** Состояние страницы (метаданные, кнопки, позиция) переносится в системную MediaSession. */
        private void msUpdate(Tab t, String json) {
            try {
                JSONObject o = new JSONObject(json);
                JSONArray hs = o.optJSONArray("h");
                String state = o.optString("s", "none");
                boolean playing = state.equals("playing");
                if ((hs == null || hs.length() == 0) && !playing && !state.equals("paused")) {
                    if (msTab == t) msRelease();      // страница сняла все обработчики: сессия не нужна
                    return;
                }
                if (msSession == null) {
                    msSession = new android.media.session.MediaSession(act.getApplicationContext(), "BrowserPage");
                    msSession.setCallback(new android.media.session.MediaSession.Callback() {
                        @Override public void onPlay() { msAct("play", 0); }
                        @Override public void onPause() { msAct("pause", 0); }
                        @Override public void onStop() { msAct("stop", 0); }
                        @Override public void onSkipToNext() { msAct("nexttrack", 0); }
                        @Override public void onSkipToPrevious() { msAct("previoustrack", 0); }
                        @Override public void onRewind() { msAct("seekbackward", 10); }
                        @Override public void onFastForward() { msAct("seekforward", 10); }
                        @Override public void onSeekTo(long pos) { msAct("seekto", pos / 1000.0); }
                    }, h);
                }
                msTab = t;
                long actions = 0;
                if (hs != null) for (int i = 0; i < hs.length(); i++) actions |= msAction(hs.optString(i));
                long pos = android.media.session.PlaybackState.PLAYBACK_POSITION_UNKNOWN, dur = 0;
                float rate = playing ? 1f : 0f;
                JSONObject p = o.optJSONObject("p");
                if (p != null) {
                    dur = (long) (p.optDouble("d", 0) * 1000);
                    pos = (long) (p.optDouble("x", 0) * 1000);
                    if (playing) rate = (float) p.optDouble("r", 1);
                }
                msSession.setPlaybackState(new android.media.session.PlaybackState.Builder()
                        .setActions(actions)
                        .setState(playing ? android.media.session.PlaybackState.STATE_PLAYING
                                : android.media.session.PlaybackState.STATE_PAUSED, pos, rate)
                        .build());
                android.media.MediaMetadata.Builder mb = new android.media.MediaMetadata.Builder()
                        .putString(android.media.MediaMetadata.METADATA_KEY_TITLE, o.optString("t", ""))
                        .putString(android.media.MediaMetadata.METADATA_KEY_ARTIST, o.optString("a", ""))
                        .putString(android.media.MediaMetadata.METADATA_KEY_ALBUM, o.optString("al", ""));
                if (dur > 0) mb.putLong(android.media.MediaMetadata.METADATA_KEY_DURATION, dur);
                msSession.setMetadata(mb.build());
                msSession.setActive(true);
            } catch (Throwable ignored) { }
        }

        /** Команда с кнопки наушников или шторки уходит обработчику, который зарегистрировала страница. */
        private void msAct(String action, double v) {
            Tab t = msTab;
            if (closed || t == null || t.wv == null) return;
            t.wv.evaluateJavascript("try{window.__ubMsAct('" + action + "'," + v + ")}catch(e){}", null);
        }

        private void msRelease() {
            msTab = null;
            android.media.session.MediaSession s = msSession;
            msSession = null;
            if (s == null) return;
            try { s.setActive(false); s.release(); } catch (Throwable ignored) { }
        }

        // ------------------------------------------------------------ интерфейс

        private int dp(int v) { return Math.round(v * density); }

        private void toast(String s) { im.manus.universalhost.HostToast.show(act, s, Toast.LENGTH_LONG); }

        private String profileName(int idx) {
            int i = Math.max(0, Math.min(PROFILES - 1, idx));
            String n = sp.getString("profile_name_" + i, PROFILE_DEFAULT_NAMES[i]).trim();
            return n.length() == 0 ? PROFILE_DEFAULT_NAMES[i] : n;
        }

        private int profileColor(int idx) { return PROFILE_COLORS[Math.max(0, Math.min(PROFILES - 1, idx))]; }

        private String displayUrl(Tab t) {
            if (t.blocked) return "Профиль недоступен";
            String host = hostOf(t.url);
            if (host.startsWith("www.")) host = host.substring(4);
            if (host.length() > 0) return host;
            return t.url == null ? "" : t.url;
        }

        private String tabTitle(Tab t) {
            if (t.title != null && t.title.trim().length() > 0) return t.title.trim();
            String d = displayUrl(t);
            return d.length() == 0 ? "Новая вкладка" : d;
        }

        private void refreshUi() {
            Tab t = cur;
            if (t == null) return;
            if (!urlField.hasFocus()) urlField.setText(displayUrl(t));
            bar.set(t.progress, profileColor(t.profile));
            boolean back = (t.wv != null && t.wv.canGoBack()) || (t.opener != null && tabs.contains(t.opener));
            setEnabledLook(btnBack, back);
            setEnabledLook(btnFwd, t.wv != null && t.wv.canGoForward());
            btnReload.setText(t.loading ? "✕" : "↻");
            btnReload.setContentDescription(t.loading ? "Остановить загрузку" : "Обновить страницу");
            btnTabs.setContentDescription("Вкладки: открыто " + tabs.size() + ", сейчас " + (tabs.indexOf(t) + 1)
                    + ", профиль " + profileName(t.profile));
            updateHub(t);
        }

        private void setEnabledLook(TextView b, boolean on) {
            b.setEnabled(on);
            b.setAlpha(on ? 1f : 0.35f);
        }

        private void hideKeyboard() {
            try {
                InputMethodManager m = (InputMethodManager) act.getSystemService(Context.INPUT_METHOD_SERVICE);
                if (m != null) m.hideSoftInputFromWindow(getWindowToken(), 0);
            } catch (Throwable ignored) { }
        }

        private GradientDrawable round(int color, int radiusDp, int strokeColor, int strokeDp) {
            GradientDrawable g = new GradientDrawable();
            g.setColor(color);
            g.setCornerRadius(dp(radiusDp));
            if (strokeDp > 0) g.setStroke(dp(strokeDp), strokeColor);
            return g;
        }

        /** Подсветка нажатия и фокуса: фокус виден при управлении кнопками геймпада и клавиатуры. */
        private StateListDrawable pressable() {
            StateListDrawable sl = new StateListDrawable();
            sl.addState(new int[]{android.R.attr.state_pressed}, new ColorDrawable(0x44FFFFFF));
            sl.addState(new int[]{android.R.attr.state_focused}, new ColorDrawable(0x33FFFFFF));
            sl.addState(new int[]{}, new ColorDrawable(Color.TRANSPARENT));
            return sl;
        }

        private StateListDrawable pressableFrame() {
            StateListDrawable sl = new StateListDrawable();
            sl.addState(new int[]{android.R.attr.state_pressed}, round(0x44FFFFFF, 8, C_TEXT, 2));
            sl.addState(new int[]{android.R.attr.state_focused}, round(0x33FFFFFF, 8, C_TEXT, 2));
            sl.addState(new int[]{}, round(Color.TRANSPARENT, 8, C_TEXT2, 2));
            return sl;
        }

        private TextView toolButton(String glyph, String desc, View.OnClickListener l) {
            TextView b = new TextView(act);
            b.setText(glyph);
            b.setTextSize(24);
            b.setTextColor(C_TEXT);
            b.setGravity(Gravity.CENTER);
            b.setContentDescription(desc);
            b.setClickable(true);
            b.setFocusable(true);
            b.setBackground(pressable());
            b.setOnClickListener(l);
            return b;
        }

        private TextView label(String s, int sizeSp, int color, boolean bold) {
            TextView v = new TextView(act);
            v.setText(s);
            v.setTextSize(sizeSp);
            v.setTextColor(color);
            if (bold) v.setTypeface(v.getTypeface(), android.graphics.Typeface.BOLD);
            return v;
        }

        private TextView glyph(String g, int color) {
            TextView v = new TextView(act);
            v.setText(g);
            v.setTextSize(22);
            v.setTextColor(color);
            v.setGravity(Gravity.CENTER);
            return v;
        }

        private TextView glyph(String g) { return glyph(g, C_TEXT); }

        /** Строка меню: сначала значок, потом текст. Значок скрыт от экранного диктора, строку он читает по тексту. */
        private View row(View icon, String text, final Runnable action) {
            LinearLayout v = new LinearLayout(act);
            v.setOrientation(LinearLayout.HORIZONTAL);
            v.setGravity(Gravity.CENTER_VERTICAL);
            v.setPadding(dp(16), dp(8), dp(18), dp(8));
            v.setMinimumHeight(dp(52));
            v.setBackground(pressable());
            v.setClickable(true);
            v.setFocusable(true);
            v.setContentDescription(text);
            if (icon != null) {
                icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                v.addView(icon, new LinearLayout.LayoutParams(dp(34), dp(34)));
            }
            TextView tv = label(text, 17, C_TEXT, false);
            tv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, -2, 1f);
            tlp.setMargins(dp(12), 0, 0, 0);
            v.addView(tv, tlp);
            v.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View x) {
                    closeLayer(false);
                    if (action != null) action.run();
                }
            });
            return v;
        }

        /**
         * Фон под значком сайта: прозрачный. Только очень светлый значок (GitHub в тёмной теме отдаёт белый)
         * получает полупрозрачную тёмную подложку, иначе на светлом снимке страницы его не видно.
         */
        private int iconBg(Bitmap b) {
            try {
                int w = b.getWidth(), hh = b.getHeight(), n = 0;
                float sum = 0;
                for (int y = 0; y < 16; y++) {
                    for (int x = 0; x < 16; x++) {
                        int px = b.getPixel((int) ((x + 0.5f) * w / 16), (int) ((y + 0.5f) * hh / 16));
                        if (Color.alpha(px) < 128) continue;
                        sum += (0.299f * Color.red(px) + 0.587f * Color.green(px) + 0.114f * Color.blue(px)) / 255f;
                        n++;
                    }
                }
                if (n >= 8 && sum / n > 0.8f) return 0x99000000;
            } catch (Throwable ignored) { }
            return 0x00000000;
        }

        private GradientDrawable ring(int color, int sizeDp) {
            return round(color, sizeDp / 2, 0xB3000000, 2);        // тёмный контур, чтобы значок читался на любом снимке
        }

        /** Значок сайта: favicon, а если его нет, буква хоста в цветном круге. */
        private View siteIcon(Tab t, int sizeDp) {
            Bitmap ic = iconOf(t);
            if (ic != null) {
                ImageView iv = new ImageView(act);
                iv.setImageBitmap(ic);
                iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                iv.setBackground(ring(iconBg(ic), sizeDp));
                int pad = Math.max(1, dp(sizeDp) / 7);
                iv.setPadding(pad, pad, pad, pad);
                return iv;
            }
            String host = displayUrl(t);
            String letter = host.length() > 0 && Character.isLetterOrDigit(host.charAt(0))
                    ? host.substring(0, 1).toUpperCase(Locale.ROOT) : "🌐";
            int[] pal = {0xFF90A4AE, 0xFFA1887F, 0xFF9575CD, 0xFF4DB6AC, 0xFFF06292, 0xFFAED581};
            TextView tv = new TextView(act);
            tv.setText(letter);
            tv.setTextColor(0xFF121212);
            tv.setTypeface(tv.getTypeface(), android.graphics.Typeface.BOLD);
            tv.setTextSize(Math.max(10, sizeDp * 0.42f));
            tv.setGravity(Gravity.CENTER);
            tv.setBackground(ring(pal[Math.abs(host.hashCode()) % pal.length], sizeDp));
            return tv;
        }

        private final String[] PROFILE_GLYPHS = {"👤", "🏠", "💼", "🛒", "🎮", "📺", "🎵", "📚", "✈️", "💬",
                "⭐", "🔒", "❤️", "🍀", "🔧", "🎓", "📰", "💰", "📷", "🧪", "⚽", "🍕", "🐱", "🌍"};

        private File profileImageFile(int idx) { return new File(act.getFilesDir(), "ubprofile_" + idx + ".png"); }

        private Bitmap profileImage(int idx) {
            Integer k = Integer.valueOf(idx);
            Bitmap b = profileImgs.get(k);
            if (b == null) {
                b = loadBitmap(profileImageFile(idx));
                if (b != null) profileImgs.put(k, b);
            }
            return b;
        }

        private final java.util.HashMap<Integer, String> profileUriCache = new java.util.HashMap<Integer, String>();
        private final java.util.HashMap<Integer, Long> profileUriStamp = new java.util.HashMap<Integer, Long>();

        /** Своя картинка профиля как data:-ссылка 96×96 для скриптов (кэшируется, пока файл не изменён); null, если картинки нет. */
        private synchronized String profileImageUri(int idx) {
            try {
                Integer key = Integer.valueOf(idx);
                File f = profileImageFile(idx);
                if (!f.isFile()) { profileUriCache.remove(key); return null; }
                long stamp = f.lastModified();
                Long st = profileUriStamp.get(key);
                String cached = profileUriCache.get(key);
                if (cached != null && st != null && st.longValue() == stamp) return cached;
                Bitmap b = loadBitmap(f);
                if (b == null) return null;
                int side = Math.min(b.getWidth(), b.getHeight());
                Bitmap sq = Bitmap.createBitmap(b, (b.getWidth() - side) / 2, (b.getHeight() - side) / 2, side, side);
                Bitmap small = Bitmap.createScaledBitmap(sq, 96, 96, true);
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                small.compress(Bitmap.CompressFormat.PNG, 100, bo);
                String uri = "data:image/png;base64," + Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP);
                profileUriCache.put(key, uri);
                profileUriStamp.put(key, Long.valueOf(stamp));
                return uri;
            } catch (Throwable t) {
                return null;
            }
        }

        /** Значок профиля: своя картинка, либо эмодзи, либо номер, на цветном круге профиля. */
        private View profileBadge(int idx, int sizeDp) {
            int i = Math.max(0, Math.min(PROFILES - 1, idx));
            Bitmap img = profileImage(i);
            if (img != null) {
                ImageView iv = new ImageView(act);
                iv.setImageBitmap(img);
                iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                iv.setBackground(ring(profileColor(i), sizeDp));
                iv.setClipToOutline(true);
                iv.setContentDescription(profileName(i));
                return iv;
            }
            String glyph = sp.getString("profile_glyph_" + i, "");
            TextView tv = new TextView(act);
            tv.setText(glyph.length() > 0 ? glyph : String.valueOf(i + 1));
            tv.setTextColor(0xFF121212);
            if (glyph.length() == 0) tv.setTypeface(tv.getTypeface(), android.graphics.Typeface.BOLD);
            tv.setTextSize(Math.max(10, sizeDp * (glyph.length() > 0 ? 0.5f : 0.46f)));
            tv.setGravity(Gravity.CENTER);
            tv.setIncludeFontPadding(false);
            tv.setBackground(ring(profileColor(i), sizeDp));
            tv.setContentDescription(profileName(i));
            return tv;
        }

        private void saveProfileImage(final int idx, final Uri uri) {
            try {
                pool.execute(new Runnable() {
                    @Override public void run() {
                        try {
                            InputStream in = act.getContentResolver().openInputStream(uri);
                            Bitmap src;
                            try {
                                BitmapFactory.Options o = new BitmapFactory.Options();
                                o.inSampleSize = 1;
                                byte[] data = Net.readAll(in, 12 * 1024 * 1024);
                                BitmapFactory.Options b = new BitmapFactory.Options();
                                b.inJustDecodeBounds = true;
                                BitmapFactory.decodeByteArray(data, 0, data.length, b);
                                while (Math.max(b.outWidth, b.outHeight) / (o.inSampleSize * 2) >= 256) o.inSampleSize *= 2;
                                src = BitmapFactory.decodeByteArray(data, 0, data.length, o);
                            } finally {
                                if (in != null) in.close();
                            }
                            if (src == null) throw new IOException("не картинка");
                            int side = Math.min(src.getWidth(), src.getHeight());
                            Bitmap sq = Bitmap.createBitmap(src, (src.getWidth() - side) / 2, (src.getHeight() - side) / 2, side, side);
                            final Bitmap fin = Bitmap.createScaledBitmap(sq, 128, 128, true);
                            OutputStream o2 = new FileOutputStream(profileImageFile(idx));
                            try { fin.compress(Bitmap.CompressFormat.PNG, 90, o2); } finally { o2.close(); }
                            h.post(new Runnable() {
                                @Override public void run() {
                                    if (closed) return;
                                    profileImgs.put(Integer.valueOf(idx), fin);
                                    sp.edit().putString("profile_glyph_" + idx, "").apply();
                                    toast("Значок профиля заменён");
                                    if (tabsPanel) showTabs();
                                }
                            });
                        } catch (Throwable e) {
                            h.post(new Runnable() { @Override public void run() { toast("Не удалось использовать картинку"); } });
                        }
                    }
                });
            } catch (Throwable ignored) { }
        }

        /** Список профилей: тап открывает замену значка. */
        private void showProfileList() {
            List<Runnable> actions = new ArrayList<Runnable>();
            List<Boolean> ok = new ArrayList<Boolean>();
            for (int i = 0; i < PROFILES; i++) {
                final int idx = i;
                ok.add(Boolean.TRUE);
                actions.add(new Runnable() { @Override public void run() { showProfileIconEditor(idx); } });
            }
            showProfileGrid("Значки профилей", actions, ok);
        }

        /** Профили одними значками, без подписей и вдвое крупнее прежних (название читает экранный диктор). */
        private void showProfileGrid(String title, List<Runnable> actions, List<Boolean> enabled) {
            LinearLayout c = card();
            c.setPadding(dp(8), dp(14), dp(8), dp(14));
            final int cols = 3;
            LinearLayout rowL = null;
            for (int i = 0; i < PROFILES; i++) {
                if (i % cols == 0) {
                    rowL = new LinearLayout(act);
                    rowL.setOrientation(LinearLayout.HORIZONTAL);
                    c.addView(rowL, new LinearLayout.LayoutParams(-1, -2));
                }
                final Runnable act0 = actions.get(i);
                boolean on = enabled.get(i).booleanValue();
                FrameLayout cell = new FrameLayout(act);
                cell.setBackground(pressable());
                cell.setClickable(true);
                cell.setFocusable(true);
                cell.setContentDescription(profileName(i) + (on ? "" : ": недоступно, нет изоляции сессий"));
                View badge = profileBadge(i, 56);
                badge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                if (!on) badge.setAlpha(0.35f);
                cell.addView(badge, new FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER));
                cell.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        closeLayer(false);
                        act0.run();
                    }
                });
                rowL.addView(cell, new LinearLayout.LayoutParams(0, dp(84), 1f));
            }
            while (rowL != null && rowL.getChildCount() < cols) rowL.addView(new View(act), new LinearLayout.LayoutParams(0, dp(84), 1f));
            showLayer(c, false, null, title);
        }

        /** Замена значка профиля: эмодзи, номер, своя картинка; здесь же переименование. */
        private void showProfileIconEditor(final int idx) {
            LinearLayout c = card();
            c.addView(panelTitle("Значок: " + profileName(idx)));
            int perRow = 6;
            LinearLayout rowL = null;
            for (int i = 0; i < PROFILE_GLYPHS.length; i++) {
                if (i % perRow == 0) {
                    rowL = new LinearLayout(act);
                    rowL.setOrientation(LinearLayout.HORIZONTAL);
                    rowL.setPadding(dp(8), 0, dp(8), 0);
                    c.addView(rowL, new LinearLayout.LayoutParams(-1, -2));
                }
                final String g = PROFILE_GLYPHS[i];
                TextView cell = glyph(g);
                cell.setTextSize(26);
                cell.setBackground(pressable());
                cell.setClickable(true);
                cell.setFocusable(true);
                cell.setContentDescription("Значок " + g);
                cell.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        try { profileImageFile(idx).delete(); } catch (Throwable ignored) { }
                        profileImgs.remove(Integer.valueOf(idx));
                        sp.edit().putString("profile_glyph_" + idx, g).apply();
                        closeLayer(false);
                        if (tabsPanel) showTabs(); else showProfileList();
                    }
                });
                rowL.addView(cell, new LinearLayout.LayoutParams(0, dp(52), 1f));
            }
            c.addView(row(glyph("№"), "Показывать номер", new Runnable() { @Override public void run() {
                try { profileImageFile(idx).delete(); } catch (Throwable ignored) { }
                profileImgs.remove(Integer.valueOf(idx));
                sp.edit().putString("profile_glyph_" + idx, "").apply();
                if (tabsPanel) showTabs(); else showProfileList();
            } }));
            c.addView(row(glyph("🖼"), "Своя картинка…", new Runnable() { @Override public void run() {
                pendingProfile = idx;
                try {
                    act.startActivityForResult(new Intent(Intent.ACTION_GET_CONTENT).setType("image/*")
                            .addCategory(Intent.CATEGORY_OPENABLE), REQ_PROFILE_IMG);
                } catch (Throwable e) {
                    pendingProfile = -1;
                    toast("Нет приложения для выбора картинки");
                }
            } }));
            c.addView(row(glyph("✎"), "Переименовать профиль", new Runnable() { @Override public void run() {
                showPrompt("Название профиля", null, profileName(idx), new PromptDone() {
                    @Override public void done(String value) {
                        if (value != null && value.trim().length() > 0) sp.edit().putString("profile_name_" + idx, value.trim()).apply();
                        showProfileList();
                    }
                });
            } }));
            showLayer(c, false, null, "Значок профиля " + profileName(idx));
        }

        private void installSwipeOnUrlField() {
            final boolean[] flung = new boolean[1];
            final GestureDetector gd = new GestureDetector(act, new GestureDetector.SimpleOnGestureListener() {
                @Override public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
                    if (e1 == null || e2 == null) return false;
                    float dx = e2.getX() - e1.getX();
                    if (Math.abs(dx) > dp(60) && Math.abs(dx) > Math.abs(e2.getY() - e1.getY()) * 1.5f && Math.abs(vx) > 400) {
                        flung[0] = true;
                        switchTab(dx < 0 ? 1 : -1);          // смахивание по адресной строке переключает вкладки
                        return true;
                    }
                    return false;
                }
            });
            urlField.setOnTouchListener(new View.OnTouchListener() {
                @Override public boolean onTouch(View v, MotionEvent e) {
                    if (urlField.hasFocus()) return false;
                    gd.onTouchEvent(e);
                    int a = e.getActionMasked();
                    if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                        boolean f = flung[0];
                        flung[0] = false;
                        return f;
                    }
                    return false;
                }
            });
        }

        // ------------------------------------------------------------ панели поверх страницы (не всплывающие окна)

        private void showLayer(View body, boolean full, Runnable cancel, String announce) {
            dropUnder();
            closeLayer(true);
            setDockHidden(false, false);
            FrameLayout l = new FrameLayout(act);
            l.setClickable(true);
            if (full) {
                l.setBackgroundColor(C_BG);
                l.addView(body, new FrameLayout.LayoutParams(-1, -1));
            } else {
                l.setBackgroundColor(0xB3000000);
                l.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { closeLayer(true); }
                });
                MaxScroll sv = new MaxScroll(act, Math.round(act.getResources().getDisplayMetrics().heightPixels * 0.78f));
                sv.setBackground(round(C_SURFACE, 14, C_SURFACE2, 1));
                sv.setClickable(true);
                sv.addView(body, new ViewGroup.LayoutParams(-1, -2));
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER);
                lp.setMargins(dp(14), dp(14), dp(14), dp(14));
                l.addView(sv, lp);
            }
            layer = l;
            layerCancel = cancel;
            addView(l, new FrameLayout.LayoutParams(-1, -1));
            column.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            if (announce != null) l.announceForAccessibility(announce);
            if (full) {
                // панель вкладок и другие полноэкранные слои: клавиатура от адресной строки или поля на странице не должна оставаться
                try {
                    if (urlField != null && urlField.hasFocus()) urlField.clearFocus();
                    if (cur != null && cur.wv != null) cur.wv.clearFocus();
                    l.setFocusableInTouchMode(true);
                    l.requestFocus();
                } catch (Throwable ignored) { }
                hideKeyboard();
                h.postDelayed(new Runnable() {
                    @Override public void run() { if (layer != null) hideKeyboard(); }
                }, 150);
            }
        }

        private ScrollView swipeScroll() { return new ScrollView(act); }

        // ------------------------------------------------------------ история закрытых вкладок

        private final class Closed {
            String url = "", title = "", uid = "";
            int profile;
            long ts;
        }

        private final List<Closed> closedList = new ArrayList<Closed>();
        private boolean closedLoaded;

        private void loadClosed() {
            if (closedLoaded) return;
            closedLoaded = true;
            closedList.clear();
            try {
                JSONArray a = new JSONArray(sp.getString("closed_json", "[]"));
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.getJSONObject(i);
                    Closed c = new Closed();
                    c.url = o.optString("u", "");
                    c.title = o.optString("t", "");
                    c.uid = o.optString("i", "");
                    c.profile = o.optInt("p", 0);
                    c.ts = o.optLong("s", 0L);
                    if (c.url.length() > 0 && c.uid.length() > 0) closedList.add(c);
                }
            } catch (JSONException ignored) { }
        }

        private void saveClosed() {
            try {
                JSONArray a = new JSONArray();
                for (Closed c : closedList) {
                    JSONObject o = new JSONObject();
                    o.put("u", c.url);
                    o.put("t", c.title);
                    o.put("i", c.uid);
                    o.put("p", c.profile);
                    o.put("s", c.ts);
                    a.put(o);
                }
                sp.edit().putString("closed_json", a.toString()).apply();
            } catch (JSONException ignored) { }
        }

        private void deleteClosedFiles(String uid) {
            try {
                new File(thumbDir(), uid + ".jpg").delete();
                new File(thumbDir(), uid + "_i.png").delete();
                new File(thumbDir(), uid + "_s.png").delete();
            } catch (Throwable ignored) { }
        }

        /** Закрыть вкладку и запомнить её в истории: адрес, название, профиль, снимок и значок. */
        private void closeTabKeep(Tab t) {
            loadClosed();
            String u = t.url;
            if (u != null && (u.startsWith("http://") || u.startsWith("https://"))) {
                if (t.thumb != null && !new File(thumbDir(), t.uid + ".jpg").exists()) saveBitmapAsync(t.thumb, new File(thumbDir(), t.uid + ".jpg"), false);
                Closed c = new Closed();
                c.url = u;
                c.title = t.title == null ? "" : t.title;
                c.uid = t.uid;
                c.profile = t.profile;
                c.ts = System.currentTimeMillis();
                closedList.add(0, c);
                t.keepFiles = true;
                while (closedList.size() > 40) deleteClosedFiles(closedList.remove(closedList.size() - 1).uid);
                saveClosed();
            }
            closeTab(t);
        }

        private void restoreClosed(Closed c) {
            if (c.profile != 0 && !Profiles.supported()) { toast(Profiles.status()); return; }
            closedList.remove(c);
            saveClosed();
            closeLayer(false);
            Tab nt = newTab(c.url, c.profile, null, true);
            nt.title = c.title;
            try {
                File a = new File(thumbDir(), c.uid + ".jpg"), b = new File(thumbDir(), nt.uid + ".jpg");
                if (a.exists()) a.renameTo(b);
                File ai = new File(thumbDir(), c.uid + "_i.png"), bi = new File(thumbDir(), nt.uid + "_i.png");
                if (ai.exists()) ai.renameTo(bi);
                File sa = new File(thumbDir(), c.uid + "_s.png"), sb = new File(thumbDir(), nt.uid + "_s.png");
                if (sa.exists()) sa.renameTo(sb);
            } catch (Throwable ignored) { }
            saveTabs();
        }

        /** Закрытые вкладки в том же виде, что и панель вкладок: нажатие возвращает вкладку, двойное нажатие убирает из истории. */
        private void showClosed() {
            closeLayer(false);                  // слой с отменой не пересоздаём поверх себя: иначе отмена вернёт панель вкладок под него
            loadClosed();
            if (closedList.isEmpty()) {
                toast("История закрытых вкладок пуста");
                showTabs();
                return;
            }
            LinearLayout root = new LinearLayout(act);
            root.setOrientation(LinearLayout.VERTICAL);

            LinearLayout head = new LinearLayout(act);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);
            head.setPadding(dp(14), dp(10), dp(10), dp(6));
            TextView ht = label("Закрытые вкладки: " + closedList.size(), 17, C_TEXT, true);
            head.addView(ht, new LinearLayout.LayoutParams(0, -2, 1f));
            TextView clear = label("Очистить", 15, C_TEXT, true);
            clear.setBackground(round(C_SURFACE2, 16, 0, 0));
            clear.setPadding(dp(14), dp(8), dp(14), dp(8));
            clear.setClickable(true);
            clear.setFocusable(true);
            clear.setContentDescription("Очистить историю закрытых вкладок");
            clear.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    closeLayer(false);
                    for (Closed c : closedList) deleteClosedFiles(c.uid);
                    closedList.clear();
                    saveClosed();
                    showTabs();
                }
            });
            head.addView(clear, new LinearLayout.LayoutParams(-2, -2));
            root.addView(head, new LinearLayout.LayoutParams(-1, -2));

            ScrollView sv = swipeScroll();
            LinearLayout grid = new LinearLayout(act);
            grid.setOrientation(LinearLayout.VERTICAL);
            grid.setPadding(0, 0, 0, dp(24));
            sv.addView(grid, new ViewGroup.LayoutParams(-1, -2));
            root.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1f));

            loadDots.clear();
            LinearLayout rowL = null;
            for (int i = 0; i < closedList.size(); i++) {
                final Closed c = closedList.get(i);
                if (i % 2 == 0) {
                    rowL = new LinearLayout(act);
                    rowL.setOrientation(LinearLayout.HORIZONTAL);
                    grid.addView(rowL, new LinearLayout.LayoutParams(-1, -2));
                }
                Tab g = new Tab(-1, c.url, c.profile);
                g.uid = c.uid;
                g.title = c.title;
                final Runnable removeRun = new Runnable() {
                    @Override public void run() {
                        closedList.remove(c);
                        deleteClosedFiles(c.uid);
                        saveClosed();
                        showClosed();
                    }
                };
                FrameLayout box = cardBody(g, false, null, 0, removeRun);
                box.setContentDescription("Закрытая вкладка: " + tabTitle(g) + ", " + displayUrl(g)
                        + ". Нажмите, чтобы вернуть. Двойное нажатие убирает из истории");
                cardGestures(box, new Runnable() {
                    @Override public void run() { restoreClosed(c); }
                }, null, removeRun, null);
                rowL.addView(box, new LinearLayout.LayoutParams(0, -2, 1f));
            }
            if (closedList.size() % 2 == 1 && rowL != null) rowL.addView(new View(act), new LinearLayout.LayoutParams(0, 1, 1f));
            showLayer(root, true, new Runnable() {
                @Override public void run() { showTabs(); }
            }, "Закрытые вкладки: " + closedList.size());
        }

        // ------------------------------------------------------------ эскиз пальцем на снимке вкладки

        /**
         * Поле для рисования белой линией в полный размер вкладки: так проще рисовать на большом экране, а в карточке эскиз
         * уменьшается вместе со снимком. Под линией тонкая тёмная кромка, чтобы она читалась и на белой странице.
         */
        private final class SketchView extends View {
            private final Bitmap back, base;
            private final List<Path> strokes = new ArrayList<Path>();
            private final Paint bp = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            private final Paint under = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final android.graphics.Rect src = new android.graphics.Rect();
            private final android.graphics.RectF dst = new android.graphics.RectF();
            private Path live;
            private float lx, ly;
            private boolean moved, cleared;

            SketchView(Context c, Bitmap back, Bitmap base) {
                super(c);
                this.back = back;
                this.base = base;
                for (Paint p : new Paint[] { under, line }) {
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeCap(Paint.Cap.ROUND);
                    p.setStrokeJoin(Paint.Join.ROUND);
                }
                line.setColor(0xFFFFFFFF);
                line.setStrokeWidth(dp(9));
                under.setColor(0x80000000);
                under.setStrokeWidth(dp(12));
                setContentDescription("Поле для рисования: проведите пальцем");
            }

            @Override protected void onDraw(Canvas c) {
                int w = getWidth(), h = getHeight();
                c.drawColor(C_SURFACE2);
                if (back != null && w > 0 && h > 0) {
                    float k = Math.max(w / (float) back.getWidth(), h / (float) back.getHeight());
                    float sw = w / k, sh = h / k;
                    src.set(Math.round((back.getWidth() - sw) / 2f), Math.round((back.getHeight() - sh) / 2f),
                            Math.round((back.getWidth() + sw) / 2f), Math.round((back.getHeight() + sh) / 2f));
                    dst.set(0, 0, w, h);
                    c.drawBitmap(back, src, dst, bp);
                }
                if (base != null && !cleared) {
                    dst.set(0, 0, w, h);
                    c.drawBitmap(base, null, dst, bp);
                }
                for (Path p : strokes) {
                    c.drawPath(p, under);
                    c.drawPath(p, line);
                }
            }

            @Override public boolean onTouchEvent(MotionEvent e) {
                float x = e.getX(), y = e.getY();
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                        live = new Path();
                        live.moveTo(x, y);
                        lx = x;
                        ly = y;
                        moved = false;
                        strokes.add(live);
                        invalidate();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        if (live != null) {
                            for (int i = 0; i < e.getHistorySize(); i++) extend(e.getHistoricalX(i), e.getHistoricalY(i));
                            extend(x, y);
                            invalidate();
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (live != null) {
                            extend(x, y);
                            if (moved) live.lineTo(lx, ly); else live.lineTo(x + 0.1f, y + 0.1f);      // одиночное касание рисует точку
                            live = null;
                            invalidate();
                        }
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        live = null;
                        return true;
                    default:
                        return true;
                }
            }

            private void extend(float x, float y) {
                if (live == null) return;
                if (Math.abs(x - lx) < 0.5f && Math.abs(y - ly) < 0.5f) return;
                live.quadTo(lx, ly, (x + lx) / 2f, (y + ly) / 2f);
                lx = x;
                ly = y;
                moved = true;
            }

            void undo() {
                if (!strokes.isEmpty()) strokes.remove(strokes.size() - 1);
                invalidate();
            }

            void clearAll() {
                strokes.clear();
                cleared = true;
                invalidate();
            }

            boolean dirty() { return !strokes.isEmpty() || cleared; }

            /** Прозрачная картинка с линиями, пропорции как у поля рисования (то есть у вкладки); null, если рисунка не осталось. */
            Bitmap result() {
                int w = getWidth(), h = getHeight();
                if (w <= 0 || h <= 0) return null;
                boolean keepBase = base != null && !cleared;
                if (strokes.isEmpty() && !keepBase) return null;
                float sc = Math.min(1f, 600f / w);
                int sw = Math.max(1, Math.round(w * sc)), sh = Math.max(1, Math.round(h * sc));
                Bitmap b = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(b);
                if (keepBase) {
                    dst.set(0, 0, sw, sh);
                    c.drawBitmap(base, null, dst, bp);
                }
                c.scale(sc, sc);
                for (Path p : strokes) {
                    c.drawPath(p, under);
                    c.drawPath(p, line);
                }
                return b;
            }
        }

        private void saveSketch(Tab t, SketchView sv) {
            if (!sv.dirty()) return;
            File f = new File(thumbDir(), t.uid + "_s.png");
            Bitmap b = sv.result();
            t.sketchTried = true;
            if (b == null) {
                t.sketch = null;
                try { f.delete(); } catch (Throwable ignored) { }
                toast("Эскиз убран");
            } else {
                t.sketch = b;
                saveBitmapAsync(b, f, true);
                toast("Эскиз сохранён");
            }
        }

        private void addSketchButton(LinearLayout bar, String glyph, String desc, final Runnable action) {
            TextView b = glyph(glyph, C_TEXT);
            b.setTextSize(24);
            b.setContentDescription(desc);
            b.setBackground(pressable());
            b.setClickable(true);
            b.setFocusable(true);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { action.run(); }
            });
            bar.addView(b, new LinearLayout.LayoutParams(dp(56), dp(48)));
        }

        /**
         * Экран рисования эскиза на снимке вкладки t. «Готово» сохраняет и вызывает after; отмена и кнопка «Назад» выходят
         * без сохранения и тоже вызывают after (например, возвращают панель вкладок).
         */
        private void startSketch(final Tab t, final Runnable after) {
            if (t == null || closed) return;
            final SketchView sv = new SketchView(act, thumbOf(t), sketchOf(t));
            FrameLayout root = new FrameLayout(act);
            root.addView(sv, new FrameLayout.LayoutParams(-1, -1));
            LinearLayout bar = new LinearLayout(act);
            bar.setOrientation(LinearLayout.HORIZONTAL);
            bar.setGravity(Gravity.CENTER);
            bar.setPadding(dp(10), dp(8), dp(10), dp(8));
            bar.setBackground(round(0xCC202124, 34, 0x55FFFFFF, 1));
            addSketchButton(bar, "✕", "Отмена: выйти без сохранения", new Runnable() {
                @Override public void run() { closeLayer(true); }
            });
            addSketchButton(bar, "↩", "Отменить последний штрих", new Runnable() {
                @Override public void run() { sv.undo(); }
            });
            addSketchButton(bar, "🗑", "Стереть весь эскиз", new Runnable() {
                @Override public void run() { sv.clearAll(); }
            });
            addSketchButton(bar, "✔", "Готово: сохранить эскиз", new Runnable() {
                @Override public void run() {
                    saveSketch(t, sv);
                    closeLayer(false);
                    if (after != null) after.run();
                }
            });
            FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            blp.bottomMargin = dp(28);
            root.addView(bar, blp);
            showLayer(root, true, after, "Рисование эскиза на снимке вкладки: проведите пальцем. Кнопки внизу: отмена, шаг назад, стереть, готово");
        }

        private int closeMode() { return sp.getInt("close_mode", 0); }
        private int badgeStyle() { return Math.max(0, Math.min(BADGE_NAMES.length - 1, sp.getInt("badge_style", 1))); }

        private void rememberScroll() {
            if (tabScroll != null && tabScroll.isAttachedToWindow()) {
                savedScrollY = tabScroll.getScrollY();
                savedScrollGroup = panelGroup;
                savedScrollAt = SystemClock.uptimeMillis();
            }
        }

        private void dropUnder() {
            if (underLayer != null) {
                rememberScroll();
                removeView(underLayer);
                underLayer = null;
            }
        }

        private void closeLayer(boolean runCancel) {
            if (layer == null) return;
            if (tabsPanel) rememberScroll();
            if (!runCancel) {
                dropUnder();
                pendingNew = null;
                pendingFrom = null;
            }            // меню закрыто выбором пункта: панель под ним больше не нужна
            removeView(layer);
            layer = null;
            tabsPanel = false;
            startOpen = false;
            Runnable c = layerCancel;
            layerCancel = null;
            column.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
            hideKeyboard();
            requestFocus();
            updateHubRings();
            if (runCancel && c != null) c.run();
        }

        private LinearLayout card() {
            LinearLayout c = new LinearLayout(act);
            c.setOrientation(LinearLayout.VERTICAL);
            c.setPadding(0, dp(8), 0, dp(8));
            return c;
        }

        private TextView panelTitle(String s) {
            TextView v = label(s, 18, C_TEXT, true);
            v.setPadding(dp(18), dp(12), dp(18), dp(8));
            v.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            return v;
        }

        private void showList(String title, List<View> icons, List<String> labels, List<Runnable> actions) {
            LinearLayout c = card();
            c.addView(panelTitle(title));
            for (int i = 0; i < labels.size(); i++) c.addView(row(icons.get(i), labels.get(i), actions.get(i)));
            showLayer(c, false, null, title);
        }

        private void showConfirm(String title, String msg, String okLabel, String cancelLabel, final Runnable ok, final Runnable cancel) {
            LinearLayout c = card();
            c.addView(panelTitle(title));
            TextView m = label(msg == null ? "" : msg, 15, C_TEXT2, false);
            m.setPadding(dp(18), dp(4), dp(18), dp(12));
            m.setTextIsSelectable(false);
            c.addView(m);
            c.addView(row(glyph("✔", C_ACCENT), okLabel, ok));
            if (cancelLabel != null) c.addView(row(glyph("✕"), cancelLabel, cancel));
            showLayer(c, false, cancel, title + ". " + (msg == null ? "" : msg));
        }

        private abstract class PromptDone { abstract void done(String value); }

        private void showPrompt(String title, String msg, String def, final PromptDone cb) {
            LinearLayout c = card();
            c.addView(panelTitle(title));
            TextView m = label(msg == null ? "" : msg, 15, C_TEXT2, false);
            m.setPadding(dp(18), dp(4), dp(18), dp(8));
            c.addView(m);
            final EditText in = new EditText(act);
            in.setTextColor(C_TEXT);
            in.setText(def == null ? "" : def);
            in.setSingleLine(true);
            in.setBackground(round(C_SURFACE2, 8, 0, 0));
            in.setPadding(dp(12), dp(10), dp(12), dp(10));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.setMargins(dp(18), 0, dp(18), dp(8));
            c.addView(in, lp);
            c.addView(row(glyph("✔", C_ACCENT), "OK", new Runnable() {
                @Override public void run() { cb.done(in.getText().toString()); }
            }));
            c.addView(row(glyph("✕"), "Отмена", new Runnable() {
                @Override public void run() { cb.done(null); }
            }));
            showLayer(c, false, new Runnable() {
                @Override public void run() { cb.done(null); }
            }, title);
        }

        /** Выбор профиля: значки без подписей. */
        private void chooseProfile(String title, final Pick pick) {
            List<Runnable> actions = new ArrayList<Runnable>();
            List<Boolean> oks = new ArrayList<Boolean>();
            for (int i = 0; i < PROFILES; i++) {
                final int idx = i;
                boolean ok = i == 0 || Profiles.supported();
                oks.add(Boolean.valueOf(ok));
                actions.add(ok ? new Runnable() {
                    @Override public void run() {
                        sp.edit().putInt("last_profile", idx).apply();      // запоминаем для «последнего выбранного профиля»
                        pick.on(idx);
                    }
                } : new Runnable() {
                    @Override public void run() { toast(Profiles.status()); }
                });
            }
            showProfileGrid(title, actions, oks);
        }

        private void showMenu() {
            final Tab t = cur;
            if (t == null) return;
            final List<GridItem> items = new ArrayList<GridItem>();
            addG(items, "new", "＋", "Новая вкладка…", new Runnable() { @Override public void run() {
                chooseProfile("Новая вкладка: выберите профиль", new Pick() {
                    @Override public void on(int idx) { newTab(home(), idx, null, true, newTabGroup(t)); }
                });
            } });
            addG(items, "group", "📁", "Группа этой вкладки…", new Runnable() { @Override public void run() { showTabMenu(t); } });
            addG(items, "sketch", "✎", "Нарисовать эскиз на снимке вкладки", new Runnable() { @Override public void run() {
                captureThumbThen(t, new Runnable() { @Override public void run() { startSketch(t, null); } });
            } });
            if (tabs.size() > 1) {
                addG(items, "next", "›", "Следующая вкладка", new Runnable() { @Override public void run() { switchTab(1); } });
                addG(items, "prev", "‹", "Предыдущая вкладка", new Runnable() { @Override public void run() { switchTab(-1); } });
            }
            addG(items, "closetab", "✕", "Закрыть эту вкладку", new Runnable() { @Override public void run() { closeTabKeep(t); } });
            addG(items, "reload", t.loading ? "✕" : "↻", t.loading ? "Остановить загрузку" : "Обновить страницу", new Runnable() { @Override public void run() {
                if (t.wv == null) return;
                if (t.loading) t.wv.stopLoading(); else reloadTab(t);
            } });
            addG(items, "desktop", t.desktop ? "📱" : "🖥", t.desktop ? "Версия для телефона" : "Версия для компьютера", new Runnable() { @Override public void run() {
                t.desktop = !t.desktop;
                applyUserAgent(t);
                reloadTab(t);
            } });
            addG(items, "scripts", "🧩", "Скрипты", new Runnable() { @Override public void run() { showScripts(t); } });
            addG(items, "vot", "🗣", "Перевод VOT: скачать русское аудио", new Runnable() { @Override public void run() { sendToVot(t); } });
            addG(items, "console", "🐞", "Копировать ошибки консоли страницы", new Runnable() { @Override public void run() { copyConsole(t); } });
            addG(items, "console_clear", "🧹", "Очистить журнал консоли", new Runnable() { @Override public void run() { clearConsole(t); } });
            addG(items, "profiles", "🎭", "Значки профилей…",new Runnable() { @Override public void run() { showProfileList(); } });
            addG(items, "fullscreen", "⛶", fullscreen ? "Выйти из полноэкранного режима" : "Полноэкранный режим", new Runnable() { @Override public void run() {
                sp.edit().putBoolean("fullscreen", !sp.getBoolean("fullscreen", false)).apply();
                applyFullscreen();
            } });
            addG(items, "bookmark", "⭐", "Добавить в закладки", new Runnable() { @Override public void run() { addBookmark(t); } });
            addG(items, "bmsync", "☁", "Синхронизация закладок…", new Runnable() { @Override public void run() { showBookmarkSync(); } });
            addG(items, "copy", "🔗", "Скопировать ссылку", new Runnable() { @Override public void run() {
                try {
                    ((ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE))
                            .setPrimaryClip(ClipData.newPlainText("url", t.url == null ? "" : t.url));
                    toast("Ссылка скопирована");
                } catch (Throwable ignored) { }
            } });
            addG(items, "share", "↗", "Поделиться ссылкой", new Runnable() { @Override public void run() {
                Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, t.url == null ? "" : t.url);
                try { act.startActivity(Intent.createChooser(send, "Поделиться ссылкой").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
                catch (Throwable ignored) { }
            } });
            addG(items, "external", "⧉", "Открыть в другом приложении", new Runnable() { @Override public void run() {
                if (t.url != null) launchExternal(t, t.url);
            } });
            addG(items, "pin", "📌", "Ярлык на рабочий стол", new Runnable() { @Override public void run() { pinShortcut(); } });
            addG(items, "exit", "⏻", "Закрыть браузер", new Runnable() { @Override public void run() { act.finish(); } });
            showIconGrid("menu", "Меню · " + profileName(t.profile), items);
        }

        // ------------------------------------------------------------ меню сеткой значков: прозрачный фон, подсказка, перетаскивание, скрытие

        private final class GridItem {
            final String key;
            final String glyph;
            final String label;
            final Runnable action;

            GridItem(String key, String glyph, String label, Runnable action) {
                this.key = key;
                this.glyph = glyph;
                this.label = label;
                this.action = action;
            }
        }

        private void addG(List<GridItem> l, String key, String glyph, String label, Runnable action) {
            l.add(new GridItem(key, glyph, label, action));
        }

        private List<String> splitKeys(String s) {
            List<String> out = new ArrayList<String>();
            if (s == null) return out;
            for (String k : s.split(",")) if (k.length() > 0) out.add(k);
            return out;
        }

        private String joinKeys(java.util.Collection<String> c) {
            StringBuilder sb = new StringBuilder();
            for (String k : c) {
                if (sb.length() > 0) sb.append(',');
                sb.append(k);
            }
            return sb.toString();
        }

        /**
         * Меню сеткой круглых значков на прозрачном фоне. Нажатие выполняет пункт, долгое нажатие показывает пояснение,
         * удержание и движение перетаскивает значок на новое место. Значок «настроить» включает режим, где нажатие
         * скрывает пункт или возвращает его. Порядок и скрытые пункты хранятся отдельно для каждого меню (scope).
         */
        private void showIconGrid(String scope, String title, List<GridItem> items) { showIconGrid(scope, title, items, false); }

        /** overTabs: меню ложится поверх панели вкладок, а не вместо неё; закрыли меню, ничего не выбрав: остаёмся на панели. */
        private void showIconGrid(String scope, String title, List<GridItem> items, boolean overTabs) {
            final FrameLayout under;
            if (overTabs && tabsPanel && layer != null) {
                under = layer;
                layer = null;
                layerCancel = null;
            } else {
                dropUnder();
                closeLayer(true);
                under = null;
            }
            underLayer = under;
            setDockHidden(false, false);
            final GridPanel gp = new GridPanel(scope, title, items);
            FrameLayout l = new FrameLayout(act);
            l.setClickable(true);
            l.setBackgroundColor(0x33000000);
            l.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { closeLayer(true); }
            });
            l.setClipChildren(false);
            // сетка во всю ширину с небольшими полями: колонки делят её поровну
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
            lp.setMargins(dp(10), dp(8), dp(10), dp(18));
            l.addView(gp.box, lp);
            layer = l;
            layerCancel = under == null ? null : new Runnable() {
                @Override public void run() {
                    if (underLayer == under && under.getParent() == BrowserView.this) {
                        underLayer = null;
                        layer = under;
                        tabsPanel = true;
                        column.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
                    }
                }
            };
            addView(l, new FrameLayout.LayoutParams(-1, -1));
            column.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            l.announceForAccessibility(title);
        }

        private final class GridPanel {
            static final int COLS = 4;
            final String scope;
            final String title;
            final Map<String, GridItem> byKey = new HashMap<String, GridItem>();
            final List<String> order = new ArrayList<String>();
            final Set<String> hidden = new HashSet<String>();
            final LinearLayout box;
            final TextView tip;
            final LinearLayout cells;
            final List<String> shownKeys = new ArrayList<String>();
            final List<View> shownViews = new ArrayList<View>();
            boolean edit;

            GridPanel(String scope, String title, List<GridItem> items) {
                this.scope = scope;
                this.title = title;
                for (GridItem g : items) byKey.put(g.key, g);
                for (String k : splitKeys(sp.getString("grid_order_" + scope, ""))) if (byKey.containsKey(k) && !order.contains(k)) order.add(k);
                for (GridItem g : items) if (!order.contains(g.key)) order.add(g.key);
                hidden.addAll(splitKeys(sp.getString("grid_hidden_" + scope, "")));

                box = new LinearLayout(act);
                box.setOrientation(LinearLayout.VERTICAL);
                box.setGravity(Gravity.CENTER_HORIZONTAL);
                box.setClipChildren(false);
                tip = label("", 15, C_TEXT, false);
                tip.setGravity(Gravity.CENTER);
                tip.setBackground(round(0xCC202124, 16, 0x55FFFFFF, 1));
                tip.setPadding(dp(14), dp(8), dp(14), dp(8));
                tip.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(-2, -2);
                tlp.setMargins(0, 0, 0, dp(10));
                box.addView(tip, tlp);
                MaxScroll sv = new MaxScroll(act, Math.round(act.getResources().getDisplayMetrics().heightPixels * 0.7f));
                sv.setClipChildren(false);
                cells = new LinearLayout(act);
                cells.setOrientation(LinearLayout.VERTICAL);
                cells.setClipChildren(false);
                sv.addView(cells, new ViewGroup.LayoutParams(-1, -2));
                box.addView(sv, new LinearLayout.LayoutParams(-1, -2));
                redraw();
            }

            void save() {
                sp.edit().putString("grid_order_" + scope, joinKeys(order)).putString("grid_hidden_" + scope, joinKeys(hidden)).apply();
            }

            void redraw() {
                cells.removeAllViews();
                shownKeys.clear();
                shownViews.clear();
                tip.setText(edit ? "Нажмите на значок: скрыть или вернуть. Перетащите, чтобы переставить" : title);
                List<View> all = new ArrayList<View>();
                for (String k : order) {
                    if (!edit && hidden.contains(k)) continue;
                    View v = cellFor(k);
                    shownKeys.add(k);
                    shownViews.add(v);
                    all.add(v);
                }
                all.add(editCell());
                LinearLayout row = null;
                for (int i = 0; i < all.size(); i++) {
                    if (i % COLS == 0) {
                        row = new LinearLayout(act);
                        row.setOrientation(LinearLayout.HORIZONTAL);
                        row.setClipChildren(false);
                        cells.addView(row, new LinearLayout.LayoutParams(-1, -2));
                    }
                    FrameLayout slot = new FrameLayout(act);
                    slot.setClipChildren(false);
                    slot.addView(all.get(i), new FrameLayout.LayoutParams(dp(76), dp(76), Gravity.CENTER));
                    row.addView(slot, new LinearLayout.LayoutParams(0, dp(92), 1f));
                }
                // последняя строка неполная: пустые места, чтобы колонки не расползались
                while (row != null && row.getChildCount() < COLS) row.addView(new View(act), new LinearLayout.LayoutParams(0, dp(92), 1f));
            }

            private FrameLayout disc(String glyph, String desc) {
                FrameLayout cell = new FrameLayout(act);
                cell.setClipChildren(false);
                cell.setBackground(glassBmp != null && SystemClock.uptimeMillis() - glassAt < 30000
                        ? (Drawable) new GlassDrawable(cell, glassBmp) : round(0x12202124, 38, 0x80FFFFFF, 1));
                if (glyph.startsWith("p:")) {
                    View pv = new PathIconView(act, glyph.substring(2), C_TEXT, false);       // нарисованный значок вместо эмодзи
                    pv.setPadding(dp(18), dp(18), dp(18), dp(18));
                    pv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                    cell.addView(pv, new FrameLayout.LayoutParams(-1, -1));
                } else {
                    TextView g = glyph(glyph);
                    g.setTextSize(36);
                    g.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                    cell.addView(g, new FrameLayout.LayoutParams(-1, -1));
                }
                cell.setClickable(true);
                cell.setFocusable(true);
                cell.setContentDescription(desc);
                return cell;
            }

            private View editCell() {
                FrameLayout c = disc(edit ? "✔" : "⚙", edit ? "Готово" : "Настроить меню: скрыть пункты, переставить");
                final String lab = edit ? "Готово" : "Настроить меню";
                c.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        edit = !edit;
                        redraw();
                    }
                });
                c.setOnLongClickListener(new View.OnLongClickListener() {
                    @Override public boolean onLongClick(View v) {
                        tip.setText(lab);
                        return true;
                    }
                });
                return c;
            }

            private View cellFor(final String key) {
                final GridItem g = byKey.get(key);
                final boolean isHidden = hidden.contains(key);
                FrameLayout cell = disc(g.glyph, g.label + (edit ? (isHidden ? ", скрыт. Нажмите, чтобы вернуть" : ". Нажмите, чтобы скрыть") : ""));
                if (isHidden) cell.setAlpha(0.4f);
                if (edit) {
                    TextView badge = label(isHidden ? "🚫" : "👁", 11, C_TEXT, false);
                    badge.setGravity(Gravity.CENTER);
                    badge.setBackground(round(0xFF202124, 9, C_TEXT2, 1));
                    badge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                    cell.addView(badge, new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.TOP | Gravity.END));
                }
                final boolean[] held = new boolean[1];
                final boolean[] dragging = new boolean[1];
                final float[] down = new float[2];
                cell.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (edit) {
                            if (!hidden.remove(key)) hidden.add(key);
                            save();
                            redraw();
                        } else {
                            closeLayer(false);
                            if (g.action != null) g.action.run();
                        }
                    }
                });
                cell.setOnLongClickListener(new View.OnLongClickListener() {
                    @Override public boolean onLongClick(View v) {
                        held[0] = true;
                        tip.setText(g.label);
                        return true;
                    }
                });
                cell.setOnTouchListener(new View.OnTouchListener() {
                    @Override public boolean onTouch(View v, MotionEvent e) {
                        switch (e.getActionMasked()) {
                            case MotionEvent.ACTION_DOWN:
                                down[0] = e.getRawX();
                                down[1] = e.getRawY();
                                held[0] = false;
                                dragging[0] = false;
                                return false;
                            case MotionEvent.ACTION_MOVE:
                                if (!dragging[0] && held[0]
                                        && Math.hypot(e.getRawX() - down[0], e.getRawY() - down[1]) > dp(10)) {
                                    dragging[0] = true;
                                    v.getParent().requestDisallowInterceptTouchEvent(true);
                                    ((View) v.getParent()).setElevation(dp(12));
                                    v.setElevation(dp(12));
                                    v.setScaleX(1.15f);
                                    v.setScaleY(1.15f);
                                }
                                if (dragging[0]) {
                                    v.setTranslationX(e.getRawX() - down[0]);
                                    v.setTranslationY(e.getRawY() - down[1]);
                                    return true;
                                }
                                return false;
                            case MotionEvent.ACTION_UP:
                            case MotionEvent.ACTION_CANCEL:
                                if (dragging[0]) {
                                    dragging[0] = false;
                                    v.setPressed(false);
                                    if (e.getActionMasked() == MotionEvent.ACTION_UP) drop(key, e.getRawX(), e.getRawY());
                                    else redraw();
                                    return true;
                                }
                                return false;
                            default:
                                return false;
                        }
                    }
                });
                return cell;
            }

            /** Отпустили значок над другим: он встаёт на его место, остальные сдвигаются. */
            void drop(String key, float rawX, float rawY) {
                int[] loc = new int[2];
                for (int i = 0; i < shownViews.size(); i++) {
                    String tk = shownKeys.get(i);
                    if (tk.equals(key)) continue;
                    View v = shownViews.get(i);
                    v.getLocationOnScreen(loc);
                    if (rawX >= loc[0] && rawX <= loc[0] + v.getWidth() && rawY >= loc[1] && rawY <= loc[1] + v.getHeight()) {
                        int ti = order.indexOf(tk);
                        order.remove(key);
                        order.add(ti, key);
                        save();
                        break;
                    }
                }
                redraw();
            }
        }

        private void add(List<View> icons, List<String> labels, List<Runnable> actions, String glyph, String label, Runnable action) {
            icons.add(glyph(glyph));
            labels.add(label);
            actions.add(action);
        }

        private boolean scriptsDirty;
        private int scriptsScrollY;
        private View scriptsLayer;
        private ScrollView scriptsScroll;

        private View scriptSwitchRow(String text, boolean on, android.widget.CompoundButton.OnCheckedChangeListener l) {
            LinearLayout row = new LinearLayout(act);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(4), dp(10), dp(4), dp(10));
            final android.widget.Switch sw = new android.widget.Switch(act);
            sw.setChecked(on);
            sw.setContentDescription(text);
            sw.setOnCheckedChangeListener(l);
            row.addView(sw, new LinearLayout.LayoutParams(-2, -2));
            TextView tv = label(text, 18, C_TEXT, true);
            tv.setPadding(dp(14), 0, 0, 0);
            row.addView(tv, new LinearLayout.LayoutParams(0, -2, 1f));
            row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { sw.toggle(); }
            });
            return row;
        }

        /** Экран как окно Tampermonkey: скрипты с переключателями, под каждым его команды меню. Изменения включения применяются обновлением страницы при закрытии. */
        private void showScripts(Tab t) {
            scriptsDirty = false;
            scriptsScrollY = 0;
            buildScripts(t);
        }

        private void buildScripts(final Tab t) {
            closeLayer(false);                      // обновление списка не должно запускать обновление страницы
            final ScrollView sv = new ScrollView(act);
            LinearLayout col = new LinearLayout(act);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setPadding(dp(14), dp(14), dp(14), dp(28));
            sv.addView(col, new ViewGroup.LayoutParams(-1, -2));
            col.addView(panelTitle("Скрипты"));
            final TextView upd = label("↻  Обновить скрипты", 18, C_TEXT, true);
            upd.setPadding(dp(4), dp(10), dp(4), dp(14));
            upd.setClickable(true);
            upd.setContentDescription("Обновить скрипты по @downloadURL или @updateURL");
            upd.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    upd.setText("↻  Обновляю…");
                    upd.setEnabled(false);
                    final View mine = scriptsLayer;
                    new Thread(new Runnable() {
                        @Override public void run() {
                            final String r = ScriptStore.updateAll();
                            h.post(new Runnable() {
                                @Override public void run() {
                                    if (closed) return;
                                    toast(r);
                                    if (!r.startsWith("Скрипты: обновлено 0") && !r.startsWith("Нет скриптов")) scriptsDirty = true;
                                    if (layer != null && layer == mine) {
                                        if (scriptsScroll != null) scriptsScrollY = scriptsScroll.getScrollY();
                                        buildScripts(t);
                                    }
                                }
                            });
                        }
                    }).start();
                }
            });
            col.addView(upd);
            List<UserScript> scripts = ScriptStore.list();
            if (scripts.isEmpty()) {
                col.addView(label("Скриптов нет. Папка: " + ScriptStore.dir().getPath(), 15, C_TEXT2, false));
            }
            for (final UserScript s : scripts) {
                LinearLayout srow = (LinearLayout) scriptSwitchRow("🧩  " + s.name + (s.version.length() > 0 ? " " + s.version : ""),
                        sp.getBoolean("script_on:" + s.fileName, true),
                        new android.widget.CompoundButton.OnCheckedChangeListener() {
                            @Override public void onCheckedChanged(android.widget.CompoundButton b, boolean on) {
                                sp.edit().putBoolean("script_on:" + s.fileName, on).apply();
                                scriptsDirty = true;
                            }
                        });
                final TextView del = label("✕", 22, C_TEXT2, false);
                del.setPadding(dp(16), dp(6), dp(10), dp(6));
                del.setContentDescription("Удалить скрипт " + s.name);
                del.setOnClickListener(new View.OnClickListener() {
                    private boolean armed;
                    @Override public void onClick(View v) {
                        if (!armed) {          // первое нажатие просит подтверждение, второе удаляет файл
                            armed = true;
                            del.setText("Удалить? ✔");
                            del.setTextColor(C_TEXT);
                            return;
                        }
                        String r = ScriptStore.remove(s);
                        sp.edit().remove("script_on:" + s.fileName).apply();
                        scriptsDirty = true;
                        toast(r);
                        if (scriptsScroll != null) scriptsScrollY = scriptsScroll.getScrollY();
                        buildScripts(t);
                    }
                });
                srow.addView(del, new LinearLayout.LayoutParams(-2, -2));
                col.addView(srow);
                for (final MenuCmd m : new ArrayList<MenuCmd>(t.menu)) {
                    if (!m.inj.script.fileName.equals(s.fileName)) continue;
                    LinearLayout row = new LinearLayout(act);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setPadding(dp(20), dp(10), dp(4), dp(10));
                    TextView gear = label("⚙", 22, C_TEXT2, false);
                    row.addView(gear, new LinearLayout.LayoutParams(dp(34), -2));
                    row.addView(label(m.name, 16, C_TEXT, false), new LinearLayout.LayoutParams(0, -2, 1f));
                    row.setClickable(true);
                    row.setContentDescription(m.name);
                    row.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            if (t.wv != null) t.wv.evaluateJavascript("try{window['" + m.inj.disp + "'].m(" + m.id + ")}catch(e){}", null);
                            final View mine = scriptsLayer;
                            h.postDelayed(new Runnable() {
                                @Override public void run() {
                                    if (closed || layer == null || layer != mine) return;
                                    if (scriptsScroll != null) scriptsScrollY = scriptsScroll.getScrollY();
                                    buildScripts(t);       // скрипт мог переименовать команду, например «Жесты наклона: Вкл» -> «Выкл»
                                }
                            }, 450);
                        }
                    });
                    col.addView(row);
                }
            }
            showLayer(sv, true, new Runnable() {
                @Override public void run() {
                    if (scriptsDirty && t.wv != null) {
                        scriptsDirty = false;
                        reloadTab(t);
                    }
                }
            }, "Скрипты");
            scriptsLayer = layer;
            scriptsScroll = sv;
            sv.post(new Runnable() {
                @Override public void run() { sv.scrollTo(0, scriptsScrollY); }
            });
        }

        private void showScriptCommands(final Tab t) {
            List<View> icons = new ArrayList<View>();
            List<String> labels = new ArrayList<String>();
            List<Runnable> actions = new ArrayList<Runnable>();
            for (final MenuCmd m : t.menu) {
                icons.add(glyph("▶", C_ACCENT));
                labels.add(m.name + "  (" + m.inj.script.name + ")");
                actions.add(new Runnable() { @Override public void run() {
                    if (t.wv != null) t.wv.evaluateJavascript("try{window['" + m.inj.disp + "'].m(" + m.id + ")}catch(e){}", null);
                } });
            }
            showList("Команды скриптов", icons, labels, actions);
        }

        // ------------------------------------------------------------ закладки: ряд значков в панели вкладок

        private final class Bookmark {
            final long id;
            String url;
            String title;
            int profile;
            boolean folder;         // папка: в ней лежат закладки (один уровень)
            long parent;            // id папки; 0: верхний уровень
            long mod;               // время последнего изменения, по нему сливаются правки с разных устройств
            int pp = -1;            // закладка: профиль, заданный заранее (-1: как выбрано в ряду или профиль текущей вкладки)
            int gid;                // папка: группа вкладок, в которой открываются её закладки (0: группа текущей вкладки)
            Bitmap icon;
            boolean iconTried;

            Bookmark(long id, String url, String title, int profile) {
                this.id = id;
                this.url = url;
                this.title = title;
                this.profile = profile;
                this.mod = id;
            }
        }

        private File bookmarkIconFile(Bookmark b) { return new File(thumbDir(), "bm_" + b.id + ".png"); }

        private Bookmark bookmarkFromJson(JSONObject o, int i) {
            boolean folder = o.optInt("f", 0) == 1;
            String u = o.optString("u", "");
            if (u.length() == 0 && !folder) return null;
            long id = o.optLong("i", System.currentTimeMillis() + i);
            Bookmark b = new Bookmark(id, u, o.optString("t", ""), Math.max(0, Math.min(PROFILES - 1, o.optInt("p", 0))));
            b.folder = folder;
            b.parent = o.optLong("par", 0);
            b.mod = o.optLong("m", id);
            int pp = o.optInt("pp", -1);
            b.pp = pp >= 0 && pp < PROFILES ? pp : -1;
            b.gid = o.optInt("g", 0);
            return b;
        }

        private JSONObject bookmarkToJson(Bookmark b) throws JSONException {
            JSONObject o = new JSONObject();
            o.put("i", b.id);
            o.put("u", b.url);
            o.put("t", b.title);
            o.put("p", b.profile);
            if (b.folder) o.put("f", 1);
            if (b.parent != 0) o.put("par", b.parent);
            if (b.pp >= 0) o.put("pp", b.pp);
            if (b.gid != 0) o.put("g", b.gid);
            o.put("m", b.mod);
            return o;
        }

        /** Все закладки одной строкой: так они лежат и в настройках, и в файле синхронизации. */
        private String bookmarksJson() {
            try {
                JSONObject root = new JSONObject();
                root.put("v", 2);
                root.put("ot", bmOrderStamp);
                JSONArray a = new JSONArray();
                for (Bookmark b : bookmarks) a.put(bookmarkToJson(b));
                root.put("items", a);
                List<Long> ids = new ArrayList<Long>(bmDead.keySet());
                Collections.sort(ids);
                JSONArray d = new JSONArray();
                for (Long id : ids) {
                    JSONObject o = new JSONObject();
                    o.put("i", id.longValue());
                    o.put("m", bmDead.get(id).longValue());
                    d.put(o);
                }
                root.put("dead", d);
                return root.toString();
            } catch (Throwable e) {
                return "{}";
            }
        }

        /** Разбор строки закладок: и старый формат (просто список), и новый (закладки, папки, удалённые, время порядка). */
        private void parseBookmarks(String raw, List<Bookmark> items, Map<Long, Long> dead, long[] orderStamp) throws JSONException {
            JSONArray a;
            if (raw.trim().startsWith("{")) {
                JSONObject root = new JSONObject(raw);
                a = root.optJSONArray("items");
                if (a == null) a = new JSONArray();
                orderStamp[0] = root.optLong("ot", 0);
                JSONArray d = root.optJSONArray("dead");
                if (d != null) {
                    for (int i = 0; i < d.length(); i++) {
                        JSONObject o = d.getJSONObject(i);
                        dead.put(o.optLong("i"), o.optLong("m"));
                    }
                }
            } else {
                a = new JSONArray(raw);
            }
            for (int i = 0; i < a.length(); i++) {
                Bookmark b = bookmarkFromJson(a.getJSONObject(i), i);
                if (b != null) items.add(b);
            }
        }

        private void loadBookmarks() {
            if (bookmarksLoaded) return;
            bookmarksLoaded = true;
            bookmarks.clear();
            bmDead.clear();
            try {
                long[] ot = new long[1];
                parseBookmarks(sp.getString("bookmarks", "[]"), bookmarks, bmDead, ot);
                bmOrderStamp = ot[0];
            } catch (Throwable ignored) { }
            fixBookmarkParents();
            scheduleBookmarkSync(2500);
        }

        /** Папки только на одном уровне: закладка с несуществующей папкой или папка внутри папки уходит на верхний уровень. */
        private void fixBookmarkParents() {
            Set<Long> folders = new HashSet<Long>();
            for (Bookmark b : bookmarks) if (b.folder) folders.add(b.id);
            for (Bookmark b : bookmarks) {
                if (b.parent != 0 && (!folders.contains(b.parent) || b.folder || b.parent == b.id)) b.parent = 0;
            }
            if (bmOpenFolder != 0 && !folders.contains(bmOpenFolder)) bmOpenFolder = 0;
        }

        private Bookmark findBookmark(long id) {
            for (Bookmark b : bookmarks) if (b.id == id) return b;
            return null;
        }

        /** Закладки открытого уровня: верхнего или внутри открытой папки. */
        private List<Bookmark> visibleBookmarks() {
            fixBookmarkParents();
            List<Bookmark> out = new ArrayList<Bookmark>();
            for (Bookmark b : bookmarks) if (b.parent == bmOpenFolder) out.add(b);
            return out;
        }

        private void saveBookmarksLocal() {
            long cut = System.currentTimeMillis() - 90L * 24 * 3600 * 1000;
            java.util.Iterator<Map.Entry<Long, Long>> it = bmDead.entrySet().iterator();
            while (it.hasNext()) if (it.next().getValue().longValue() < cut) it.remove();
            try { sp.edit().putString("bookmarks", bookmarksJson()).apply(); } catch (Throwable ignored) { }
        }

        private void saveBookmarks() {
            saveBookmarksLocal();
            scheduleBookmarkSync(5000);
        }

        /** Удалить закладку или папку; время удаления запоминается, чтобы синхронизация не вернула её с другого устройства. */
        private void removeBookmark(Bookmark b) {
            bookmarks.remove(b);
            bmDead.put(b.id, System.currentTimeMillis());
            try { bookmarkIconFile(b).delete(); } catch (Throwable ignored) { }
        }

        private void addBookmark(Tab t) {
            loadBookmarks();
            // на экране «поиск и закладки» текущая вкладка пустая (about:blank): добавляется страница, с которой её открыли
            if (t != null && t == pendingNew && pendingFrom != null && (t.url == null || !t.url.startsWith("http"))) t = pendingFrom;
            String u = t == null ? null : t.url;
            if (u == null || !(u.startsWith("http://") || u.startsWith("https://"))) { toast("Эту страницу в закладки не добавить"); return; }
            // профиль новой закладки: выбранный в ряду закладок, а если не выбран, профиль вкладки
            final int prof = bmProfile >= 0 ? bmProfile : t.profile;
            // дубликат: тот же адрес в том же профиле; тот же адрес в другом профиле добавляется отдельной закладкой
            for (Bookmark x : bookmarks) {
                if (x.folder || !x.url.equals(u)) continue;
                if ((x.pp >= 0 ? x.pp : x.profile) == prof) { toast("Уже в закладках профиля: " + profileName(prof)); return; }
            }
            Bookmark b = new Bookmark(System.currentTimeMillis(), u, tabTitle(t), prof);
            if (bmProfile >= 0) b.pp = bmProfile;         // профиль выбран явно: закладка всегда открывается в нём
            b.parent = bmOpenFolder;            // в открытую папку, если она открыта
            bmOrderStamp = b.id;
            Bitmap ic = iconOf(t);
            if (ic != null) {
                b.icon = ic;
                b.iconTried = true;
                saveBitmapAsync(ic, bookmarkIconFile(b), true);
            }
            bookmarks.add(b);
            saveBookmarks();
            toast("Добавлено в закладки");
            if (ic == null) fetchBookmarkIcon(b);
        }

        private Bitmap bookmarkIconOf(Bookmark b) {
            if (b.folder) {
                // своя картинка папки, а если её нет, значок первой закладки внутри
                if (!b.iconTried) {
                    b.iconTried = true;
                    b.icon = loadBitmap(bookmarkIconFile(b));
                }
                if (b.icon != null) return b.icon;
                for (Bookmark c : bookmarks) if (c.parent == b.id && !c.folder) return bookmarkIconOf(c);
                return null;
            }
            if (b.icon == null && !b.iconTried) {
                b.iconTried = true;
                b.icon = loadBitmap(bookmarkIconFile(b));
                if (b.icon == null) fetchBookmarkIcon(b);
            }
            return b.icon;
        }

        /** Значок закладки: favicon.ico с хоста страницы; пока его нет, в ряду буква хоста. */
        private void fetchBookmarkIcon(final Bookmark b) {
            final String host = hostOf(b.url);
            if (host.length() == 0) return;
            final String target = (b.url.startsWith("http://") ? "http://" : "https://") + host + "/favicon.ico";
            try {
                pool.execute(new Runnable() {
                    @Override public void run() {
                        HttpURLConnection c = null;
                        try {
                            c = (HttpURLConnection) new URL(target).openConnection();
                            c.setConnectTimeout(8000);
                            c.setReadTimeout(8000);
                            c.setRequestProperty("User-Agent", "UniversalBrowser/1");
                            if (c.getResponseCode() != 200) return;
                            byte[] data = Net.readAll(c.getInputStream(), 200 * 1024);
                            Bitmap raw = android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length);
                            if (raw == null || raw.getWidth() < 8) return;
                            final Bitmap sc = Bitmap.createScaledBitmap(raw, dp(48), dp(48), true);
                            h.post(new Runnable() {
                                @Override public void run() {
                                    if (closed || !bookmarks.contains(b)) return;
                                    b.icon = sc;
                                    saveBitmapAsync(sc, bookmarkIconFile(b), true);
                                    if (tabsPanel && openGroup == null) showTabs();
                                }
                            });
                        } catch (Throwable ignored) {
                        } finally {
                            if (c != null) c.disconnect();
                        }
                    }
                });
            } catch (Throwable ignored) { }
        }

        private View bookmarkIcon(Bookmark b, int sizeDp) {
            if (b.folder && bookmarkIconOf(b) == null) {
                TextView f = new TextView(act);
                f.setText("📁");
                f.setTextSize(Math.max(10, sizeDp * 0.46f));
                f.setGravity(Gravity.CENTER);
                f.setBackground(round(C_SURFACE2, sizeDp / 2, C_TEXT2, 1));
                return f;
            }
            Bitmap ic = bookmarkIconOf(b);
            if (ic != null) {
                ImageView iv = new ImageView(act);
                iv.setImageBitmap(ic);
                iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                iv.setBackground(b.folder ? round(iconBg(ic), sizeDp / 2, C_TEXT, 2) : round(iconBg(ic), sizeDp / 2, C_SURFACE2, 1));
                int pad = Math.max(1, dp(sizeDp) / 6);
                iv.setPadding(pad, pad, pad, pad);
                return iv;
            }
            String host = hostOf(b.url);
            if (host.startsWith("www.")) host = host.substring(4);
            String letter = host.length() > 0 && Character.isLetterOrDigit(host.charAt(0))
                    ? host.substring(0, 1).toUpperCase(Locale.ROOT) : "🌐";
            int[] pal = {0xFF90A4AE, 0xFFA1887F, 0xFF9575CD, 0xFF4DB6AC, 0xFFF06292, 0xFFAED581};
            TextView tv = new TextView(act);
            tv.setText(letter);
            tv.setTextColor(0xFF121212);
            tv.setTypeface(tv.getTypeface(), android.graphics.Typeface.BOLD);
            tv.setTextSize(Math.max(10, sizeDp * 0.42f));
            tv.setGravity(Gravity.CENTER);
            tv.setBackground(round(pal[Math.abs(host.hashCode()) % pal.length], sizeDp / 2, C_SURFACE2, 1));
            return tv;
        }

        /** Профиль, в котором откроется закладка: выбранный в ряду, а если не выбран, профиль текущей вкладки. */
        private int bookmarkTargetProfile() {
            return bmProfile >= 0 ? bmProfile : (cur != null ? cur.profile : 0);
        }

        /** Профиль закладки: заданный заранее, а если не задан, выбранный в ряду или профиль текущей вкладки. */
        private int bookmarkProfile(Bookmark b) {
            return b.pp >= 0 ? b.pp : bookmarkTargetProfile();
        }

        private void openBookmark(Bookmark b, int profile, boolean select) {
            if (profile != 0 && !Profiles.supported()) { toast(Profiles.status()); return; }
            if (select) closeLayer(false);
            newTab(b.url, profile, null, select, newTabGroup(cur));
            if (!select) { toast("Открыто в фоне: " + b.title); showTabs(); }
        }

        /** Ряд значков закладок: слева значок профиля (выбор профиля для открытия), справа «+» (добавить текущую страницу). */
        private View bookmarkStrip() {
            loadBookmarks();
            final int sel = bookmarkTargetProfile();
            HorizontalScrollView hs = new HorizontalScrollView(act);
            hs.setHorizontalScrollBarEnabled(false);
            LinearLayout r = new LinearLayout(act);
            r.setOrientation(LinearLayout.HORIZONTAL);
            r.setGravity(Gravity.CENTER_VERTICAL);
            r.setPadding(dp(10), dp(4), dp(10), dp(6));
            hs.addView(r, new ViewGroup.LayoutParams(-2, -2));

            View pb = profileBadge(sel, 44);
            pb.setClickable(true);
            pb.setFocusable(true);
            pb.setContentDescription("Профиль для закладок: " + profileName(sel) + ". Нажмите, чтобы выбрать другой");
            pb.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    chooseProfile("Открывать закладки в профиле", new Pick() {
                        @Override public void on(int idx) {
                            bmProfile = idx;
                            showTabs();
                        }
                    });
                }
            });
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(dp(44), dp(44));
            plp.setMargins(0, 0, dp(12), 0);
            r.addView(pb, plp);

            for (final Bookmark b : new ArrayList<Bookmark>(bookmarks)) {
                View ic = bookmarkIcon(b, 44);
                ic.setClickable(true);
                ic.setFocusable(true);
                ic.setContentDescription("Закладка: " + b.title + ", " + hostOf(b.url) + ", профиль " + profileName(bookmarkProfile(b)));
                ic.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { openBookmark(b, bookmarkProfile(b), true); }
                });
                ic.setOnLongClickListener(new View.OnLongClickListener() {
                    @Override public boolean onLongClick(View v) {
                        showBookmarkMenu(b);
                        return true;
                    }
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(44), dp(44));
                lp.setMargins(0, 0, dp(10), 0);
                r.addView(ic, lp);
            }

            TextView plus = glyph("⭐", C_TEXT);
            plus.setBackground(round(C_SURFACE2, 22, 0, 0));
            plus.setClickable(true);
            plus.setFocusable(true);
            plus.setContentDescription("Добавить текущую страницу в закладки");
            plus.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    addBookmark(cur);
                    showTabs();
                }
            });
            r.addView(plus, new LinearLayout.LayoutParams(dp(44), dp(44)));
            return hs;
        }

        /** Долгое нажатие на закладку. */
        private void showBookmarkMenu(final Bookmark b) {
            List<View> icons = new ArrayList<View>();
            List<String> labels = new ArrayList<String>();
            List<Runnable> actions = new ArrayList<Runnable>();
            add(icons, labels, actions, "↗", "Открыть в профиле…", new Runnable() { @Override public void run() {
                chooseProfile("Открыть в профиле", new Pick() {
                    @Override public void on(int idx) { openBookmark(b, idx, true); }
                });
            } });
            add(icons, labels, actions, "⧉", "Открыть в фоне", new Runnable() { @Override public void run() {
                openBookmark(b, bookmarkProfile(b), false);
            } });
            add(icons, labels, actions, "👤", b.pp >= 0 ? "Профиль закладки: " + profileName(b.pp) : "Профиль закладки: не задан", new Runnable() { @Override public void run() {
                chooseBookmarkProfile(b);
            } });
            add(icons, labels, actions, "✎", "Переименовать", new Runnable() { @Override public void run() {
                showPrompt("Название закладки", null, b.title, new PromptDone() {
                    @Override public void done(String value) {
                        if (value != null && value.trim().length() > 0) {
                            b.title = value.trim();
                            b.mod = System.currentTimeMillis();
                            saveBookmarks();
                        }
                        afterBookmarkChange();
                    }
                });
            } });
            if (b.parent != 0) {
                add(icons, labels, actions, "⇧", "Вынуть из папки", new Runnable() { @Override public void run() {
                    b.parent = 0;
                    b.mod = System.currentTimeMillis();
                    bmOrderStamp = b.mod;
                    saveBookmarks();
                    afterBookmarkChange();
                } });
            }
            add(icons, labels, actions, "⇤", "Переместить в начало", new Runnable() { @Override public void run() {
                bookmarks.remove(b);
                bookmarks.add(0, b);
                bmOrderStamp = System.currentTimeMillis();
                saveBookmarks();
                afterBookmarkChange();
            } });
            add(icons, labels, actions, "🖼", "Своя картинка…", new Runnable() { @Override public void run() {
                pendingBm = b.id;
                try {
                    act.startActivityForResult(new Intent(Intent.ACTION_GET_CONTENT).setType("image/*")
                            .addCategory(Intent.CATEGORY_OPENABLE), REQ_BM_IMG);
                } catch (Throwable e) {
                    pendingBm = -1;
                    toast("Нет приложения для выбора картинки");
                }
            } });
            add(icons, labels, actions, "↺", "Вернуть значок сайта", new Runnable() { @Override public void run() {
                try { bookmarkIconFile(b).delete(); } catch (Throwable ignored) { }
                b.icon = null;
                b.iconTried = false;
                afterBookmarkChange();
            } });
            add(icons, labels, actions, "✕", "Удалить закладку", new Runnable() { @Override public void run() {
                removeBookmark(b);
                saveBookmarks();
                afterBookmarkChange();
            } });
            showList(b.title.length() > 0 ? b.title : hostOf(b.url), icons, labels, actions);
        }

        /** Выбор профиля, в котором закладка открывается всегда (или «не задан»). */
        private void chooseBookmarkProfile(final Bookmark b) {
            List<View> icons = new ArrayList<View>();
            List<String> labels = new ArrayList<String>();
            List<Runnable> actions = new ArrayList<Runnable>();
            add(icons, labels, actions, "∅", "Не задан: как выбрано в ряду", new Runnable() { @Override public void run() {
                b.pp = -1;
                b.mod = System.currentTimeMillis();
                saveBookmarks();
                afterBookmarkChange();
            } });
            add(icons, labels, actions, "👤", "Выбрать профиль…", new Runnable() { @Override public void run() {
                chooseProfile("Профиль закладки", new Pick() {
                    @Override public void on(int idx) {
                        b.pp = idx;
                        b.mod = System.currentTimeMillis();
                        saveBookmarks();
                        toast("Закладка открывается в профиле: " + profileName(idx));
                        afterBookmarkChange();
                    }
                });
            } });
            showList("Профиль закладки", icons, labels, actions);
        }

        /** Группа вкладок, в которой открываются закладки папки. */
        private void chooseFolderGroup(final Bookmark f) {
            List<View> icons = new ArrayList<View>();
            List<String> labels = new ArrayList<String>();
            List<Runnable> actions = new ArrayList<Runnable>();
            add(icons, labels, actions, "∅", "Не задана: в группе текущей вкладки", new Runnable() { @Override public void run() {
                f.gid = 0;
                f.mod = System.currentTimeMillis();
                saveBookmarks();
                afterBookmarkChange();
            } });
            for (final Group g : new ArrayList<Group>(groups)) {
                String ic = g.icon != null && g.icon.length() > 0 ? g.icon : "📁";
                add(icons, labels, actions, ic, (g.id == f.gid ? "✔ " : "") + g.name, new Runnable() { @Override public void run() {
                    f.gid = g.id;
                    f.mod = System.currentTimeMillis();
                    saveBookmarks();
                    afterBookmarkChange();
                } });
            }
            add(icons, labels, actions, "＋", "Новая группа для папки", new Runnable() { @Override public void run() {
                Group g = newGroup(0);
                saveGroups();
                f.gid = g.id;
                f.mod = System.currentTimeMillis();
                saveBookmarks();
                afterBookmarkChange();
            } });
            showList("Группа открытия", icons, labels, actions);
        }

        /** Долгое нажатие на папку без перетаскивания: картинка, группа открытия и ярлык первыми, название в конце. */
        private void showFolderMenu(final Bookmark f) {
            List<View> icons = new ArrayList<View>();
            List<String> labels = new ArrayList<String>();
            List<Runnable> actions = new ArrayList<Runnable>();
            add(icons, labels, actions, "📂", "Открыть папку", new Runnable() { @Override public void run() {
                bmOpenFolder = f.id;
                afterBookmarkChange();
            } });
            add(icons, labels, actions, "🖼", "Сменить картинку…", new Runnable() { @Override public void run() {
                pendingBm = f.id;
                try {
                    act.startActivityForResult(new Intent(Intent.ACTION_GET_CONTENT).setType("image/*")
                            .addCategory(Intent.CATEGORY_OPENABLE), REQ_BM_IMG);
                } catch (Throwable e) {
                    pendingBm = -1;
                    toast("Нет приложения для выбора картинки");
                }
            } });
            if (bookmarkIconFile(f).exists()) {
                add(icons, labels, actions, "↺", "Вернуть значок первой закладки", new Runnable() { @Override public void run() {
                    try { bookmarkIconFile(f).delete(); } catch (Throwable ignored) { }
                    f.icon = null;
                    f.iconTried = false;
                    afterBookmarkChange();
                } });
            }
            add(icons, labels, actions, "🗂", "Группа открытия…", new Runnable() { @Override public void run() {
                chooseFolderGroup(f);
            } });
            add(icons, labels, actions, "📌", "Ярлык на рабочий стол: следующая закладка по кругу", new Runnable() { @Override public void run() {
                pinFolderShortcut(f);
            } });
            add(icons, labels, actions, "⤢", "Расформировать папку", new Runnable() { @Override public void run() {
                long now = System.currentTimeMillis();
                for (Bookmark b : new ArrayList<Bookmark>(bookmarks)) {
                    if (b.parent == f.id) { b.parent = f.parent; b.mod = now; }
                }
                removeBookmark(f);
                if (bmOpenFolder == f.id) bmOpenFolder = 0;
                bmOrderStamp = now;
                saveBookmarks();
                afterBookmarkChange();
            } });
            add(icons, labels, actions, "✕", "Удалить папку и закладки в ней", new Runnable() { @Override public void run() {
                for (Bookmark b : new ArrayList<Bookmark>(bookmarks)) if (b.parent == f.id) removeBookmark(b);
                removeBookmark(f);
                if (bmOpenFolder == f.id) bmOpenFolder = 0;
                saveBookmarks();
                afterBookmarkChange();
            } });
            add(icons, labels, actions, "✎", "Переименовать", new Runnable() { @Override public void run() {
                showPrompt("Название папки", null, f.title, new PromptDone() {
                    @Override public void done(String value) {
                        if (value != null && value.trim().length() > 0) {
                            f.title = value.trim();
                            f.mod = System.currentTimeMillis();
                            saveBookmarks();
                        }
                        afterBookmarkChange();
                    }
                });
            } });
            showList(f.title.length() > 0 ? f.title : "Папка", icons, labels, actions);
        }

        /** Значок ярлыка папки: круг с её картинкой (или значком первой закладки), без картинки общий значок браузера. */
        private Bitmap folderShortcutIcon(Bookmark f) {
            Bitmap src = bookmarkIconOf(f);
            if (src == null) return makeIcon(192);
            int px = 192;
            Bitmap out = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
            android.graphics.Canvas c = new android.graphics.Canvas(out);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(0xFFFFFFFF);
            c.drawCircle(px / 2f, px / 2f, px / 2f, p);
            int pad = px / 6;
            c.drawBitmap(Bitmap.createScaledBitmap(src, px - 2 * pad, px - 2 * pad, true), pad, pad, null);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(px / 24f);
            p.setColor(0xFF000000);
            c.drawCircle(px / 2f, px / 2f, px / 2f - px / 48f, p);
            return out;
        }

        /** Ярлык папки на рабочем столе: каждое нажатие открывает следующую закладку папки по кругу. */
        private void pinFolderShortcut(Bookmark f) {
            try {
                if (Build.VERSION.SDK_INT < 26) {
                    toast("Ярлыки на рабочем столе требуют Android 8 или новее");
                    return;
                }
                android.content.pm.ShortcutManager sm = (android.content.pm.ShortcutManager) act.getSystemService(Context.SHORTCUT_SERVICE);
                if (sm == null || !sm.isRequestPinShortcutSupported()) {
                    toast("Лаунчер не поддерживает закрепление ярлыков");
                    return;
                }
                Intent i = new Intent(Intent.ACTION_VIEW).setClassName(act.getPackageName(), BROWSER_ACTIVITY)
                        .putExtra("module", getName())
                        .putExtra("bmcycle", f.id)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                String label = f.title.length() > 0 ? f.title : "Папка";
                android.content.pm.ShortcutInfo info = new android.content.pm.ShortcutInfo.Builder(act, "bmfolder_" + f.id)
                        .setShortLabel(label)
                        .setLongLabel(label)
                        .setIcon(android.graphics.drawable.Icon.createWithBitmap(folderShortcutIcon(f)))
                        .setIntent(i)
                        .build();
                sm.requestPinShortcut(info, null);
                toast("Подтвердите добавление ярлыка на рабочий стол");
            } catch (Throwable t) {
                toast("Не удалось создать ярлык: " + t);
            }
        }

        /** Следующая по порядку закладка папки (после последней снова первая); null: открыть нечего, причина уже показана. */
        private Bookmark nextInFolder(Bookmark f) {
            List<Bookmark> kids = new ArrayList<Bookmark>();
            for (Bookmark b : bookmarks) if (b.parent == f.id && !b.folder && b.url.length() > 0) kids.add(b);
            if (kids.isEmpty()) { toast("В папке нет закладок"); return null; }
            long last = sp.getLong("bm_cycle_" + f.id, 0);
            int idx = 0;
            for (int i = 0; i < kids.size(); i++) if (kids.get(i).id == last) idx = (i + 1) % kids.size();
            Bookmark b = kids.get(idx);
            if (bookmarkProfile(b) != 0 && !Profiles.supported()) { toast(Profiles.status()); return null; }
            sp.edit().putLong("bm_cycle_" + f.id, b.id).apply();
            return b;
        }

        /** Нажатие на ярлык папки, кнопку пульта или 🔁 в папке: открывает следующую закладку в новой вкладке. */
        private Tab cycleFolder(long folderId) {
            loadBookmarks();
            Bookmark f = findBookmark(folderId);
            if (f == null || !f.folder) { toast("Папка закладок не найдена"); return null; }
            Bookmark b = nextInFolder(f);
            if (b == null) return null;
            int pr = bookmarkProfile(b);
            wantPanel = false;
            closeLayer(false);
            newTabGroupHint = -1;
            int g = f.gid != 0 && groupById(f.gid) != null ? f.gid : newTabGroup(cur);
            return newTab(b.url, pr, null, true, g);
        }

        // ------------------------------------------------------------ голосовой чат по кнопке пульта (скрипт voice-chat)

        private android.speech.SpeechRecognizer voiceRec;
        private Tab voiceTab;                   // вкладка, для которой идёт диктовка
        private Tab voiceLast;                  // вкладка, открытая последним нажатием
        private final StringBuilder voiceText = new StringBuilder();
        private String voicePartial = "";
        private boolean voiceStopping;
        private int voiceEngine, voiceQuick, voiceBusy, voiceRun;
        private long voiceHeardAt, voiceAskedAt;
        private boolean voiceSpoke;
        private final ArrayList<String> voiceEngines = new ArrayList<String>();  // "device", служба или "" (системная)
        private final StringBuilder voiceErrors = new StringBuilder();
        private final StringBuilder voiceLog = new StringBuilder();     // отладка: при неудаче копируется в буфер обмена
        private long voiceBegan;
        private float voiceLoud;
        private int voiceMissed;
        private boolean voiceMuted;
        private Object voiceHook;               // через него Joysticks нажимает кнопку, не поднимая окно браузера
        private boolean voiceServiceOn, voiceCovered, voiceBeeped;

        /** Чёткий двойной сигнал «можно диктовать»: один раз за диктовку, когда микрофон уже слушает. */
        private void voiceBeep() {
            if (voiceBeeped) return;
            voiceBeeped = true;
            try {
                // вибрация слышна всегда; звук длиннее прежнего: короткий писк терялся, пока просыпался динамик или наушники
                ((android.os.Vibrator) act.getSystemService(Context.VIBRATOR_SERVICE)).vibrate(new long[]{0, 150, 100, 150}, -1);
                final android.media.ToneGenerator tone = new android.media.ToneGenerator(android.media.AudioManager.STREAM_MUSIC, 100);
                final Handler later = new Handler(android.os.Looper.getMainLooper());
                tone.startTone(android.media.ToneGenerator.TONE_DTMF_D, 250);
                later.postDelayed(new Runnable() { @Override public void run() { tone.startTone(android.media.ToneGenerator.TONE_DTMF_D, 250); } }, 350);
                later.postDelayed(new Runnable() { @Override public void run() { tone.release(); } }, 900);
            } catch (Throwable e) { voiceNote("сигнал не проигрался: " + e); }
        }
        private final Runnable voiceUncoverLater = new Runnable() { @Override public void run() { voiceUncover(); } };

        private boolean onScreen() {
            String u = cur.wv.getUrl();
            return u != null && u.startsWith("http") && screenOn() && act.hasWindowFocus()
                    && !((android.app.KeyguardManager) act.getSystemService(Context.KEYGUARD_SERVICE)).isKeyguardLocked();
        }

        private boolean coverCall(int what) {
            Object hook = System.getProperties().get("ua.screencover");
            if (!(hook instanceof Handler.Callback)) return false;
            android.os.Message m = android.os.Message.obtain();
            m.what = what;
            return ((Handler.Callback) hook).handleMessage(m);
        }

        /** Экран выключен: модуль заставки включает его и блокирует касания, пока запускается диктовка. */
        private void voiceCover() {
            if (screenOn()) return;
            if (!coverCall(1)) { voiceNote("модуль заставки не отвечает"); return; }
            voiceCovered = true;
            if (Build.VERSION.SDK_INT >= 27) { act.setShowWhenLocked(true); act.setTurnScreenOn(true); }
        }

        private void voiceUncover() {
            h.removeCallbacks(voiceUncoverLater);
            if (!voiceCovered) return;
            voiceCovered = false;
            if (Build.VERSION.SDK_INT >= 27) { act.setShowWhenLocked(false); act.setTurnScreenOn(false); }
            coverCall(2);                   // гасит экран
        }

        /** Служба хоста с типом «микрофон»: без неё Android не даёт слушать из фона и при выключенном экране. */
        private void voiceService(boolean on) {
            if (on) voiceServiceOn = true;
            try {
                Context c = act.getApplicationContext();
                Intent i = new Intent("im.manus.universalhost.voice." + (on ? "ACTIVE" : "IDLE"))
                        .setClassName(c.getPackageName(), "im.manus.universalhost.VoiceForegroundService");
                if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
            } catch (Throwable e) { voiceNote("служба микрофона не запустилась: " + e); }
        }

        private void voiceHookOn() {
            if (voiceHook != null) return;
            voiceHook = new Handler.Callback() {
                @Override public boolean handleMessage(android.os.Message m) {
                    if ((Long) m.obj < 0) {                 // голос в активной вкладке, любой сайт
                        if (closed || cur == null || cur.wv == null) return false;
                        voicePress(-1, false);
                        return true;
                    }
                    // только для открытого чата; иначе пульт поднимает браузер обычным запуском
                    if (closed || cur == null || cur.wv == null) return false;
                    boolean chat = cur.voiceStage == 1
                            || (cur.voiceStage >= 2 && (cur.voiceHost == null || cur.voiceHost.equals(voiceHostOf(cur))));
                    if (!chat) {
                        // не чат, но страница открыта на экране: говорим в неё. Иначе обычный запуск по кругу закладок
                        if (m.arg1 == 1 || !onScreen()) return false;
                        voiceHere();
                        return true;
                    }
                    voicePress((Long) m.obj, m.arg1 == 1);
                    return true;
                }
            };
            System.getProperties().put("ua.voicechat", voiceHook);
        }

        private void voiceHookOff() {
            if (voiceHook == null) return;
            System.getProperties().remove("ua.voicechat", voiceHook);
            voiceHook = null;
            voiceUncover();
            if (voiceServiceOn) voiceService(false);
            voiceServiceOn = false;
        }

        private boolean screenOn() {
            return ((android.os.PowerManager) act.getSystemService(Context.POWER_SERVICE)).isInteractive();
        }
        private final Runnable voiceUnmute = new Runnable() { @Override public void run() { voiceSetMute(false); } };

        /** Распознаватель пищит при каждом перезапуске: после первого сигнала глушим медиазвук до конца диктовки. */
        private void voiceSetMute(boolean on) {
            if (on == voiceMuted) return;
            try {
                android.media.AudioManager am = (android.media.AudioManager) act.getSystemService(Context.AUDIO_SERVICE);
                if (on && am.isStreamMute(android.media.AudioManager.STREAM_MUSIC)) return;     // уже выключен пользователем
                am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC,
                        on ? android.media.AudioManager.ADJUST_MUTE : android.media.AudioManager.ADJUST_UNMUTE, 0);
                voiceMuted = on;
            } catch (Throwable ignored) { }
        }

        /** next=false: в открытом голосовом чате это очередной шаг разговора; next=true: всегда следующая закладка. */
        private void voicePress(long folderId, boolean next) {
            if (folderId < 0) { voiceHere(); return; }
            if (!next && cur != null && cur.wv != null) {
                if (cur.voiceStage >= 2) {
                    if (cur.voiceHost == null || cur.voiceHost.equals(voiceHostOf(cur))) { voiceSend(cur, "press", ""); return; }
                    cur.voiceStage = 0;         // во вкладке уже другой сайт: чат закрыт, идём по кругу
                }
                if (cur.voiceStage == 1) { toast("Чат ещё загружается"); return; }
            }
            voiceAbort();
            if (voiceLast != null) {
                voiceLast.voiceStage = voiceLast.voiceStage >= 2 ? 3 : 0;     // к старому чату можно вернуться и продолжить
                voiceSend(voiceLast, "abort", "");
            }
            if (act.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                act.requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, 7301);
                toast("Разрешите микрофон и нажмите кнопку ещё раз");
                return;
            }
            voiceHookOn();
            voiceCover();
            voiceService(true);
            final Tab t = cycleFolder(folderId);
            voiceLast = t;
            if (t == null) return;
            t.voiceStage = 1;
            h.postDelayed(new Runnable() {
                @Override public void run() {
                    if (!closed && t == voiceLast && t.voiceStage == 1) {
                        t.voiceStage = 0;
                        voiceUncover();
                        toast("Скрипт voice-chat не запустился на этой странице");
                        voiceLog.setLength(0);
                        voiceBegan = android.os.SystemClock.elapsedRealtime() - 35000;
                        voiceReport("диктовка не началась за 35 с, экран " + (screenOn() ? "включён" : "выключен")
                                + ", сайт " + voiceHostOf(t));
                    }
                }
            }, 35000);
        }

        /** Кнопка «Голос в активной вкладке»: тот же разговор в том, что открыто сейчас. */
        private void voiceHere() {
            final Tab t = cur;
            if (t == null) { toast("Нет открытой вкладки"); return; }
            if (t.voiceStage >= 2 && (t.voiceHost == null || t.voiceHost.equals(voiceHostOf(t)))) { voiceSend(t, "press", ""); return; }
            if (act.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                act.requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, 7301);
                toast("Разрешите микрофон и нажмите кнопку ещё раз");
                return;
            }
            voiceAbort();
            if (voiceLast != null && voiceLast != t) {
                voiceLast.voiceStage = voiceLast.voiceStage >= 2 ? 3 : 0;
                voiceSend(voiceLast, "abort", "");
            }
            voiceLast = t;
            voiceHookOn();
            voiceCover();
            voiceService(true);
            final boolean waiting = t.wv == null || t.loading;
            t.voiceStage = waiting ? 1 : 2;          // 1: скрипт начнёт сам после загрузки
            t.voiceHost = voiceHostOf(t);
            if (!waiting) voiceSend(t, "press", "");
            final int run = voiceRun;
            h.postDelayed(new Runnable() {
                @Override public void run() {
                    if (closed || t != voiceLast || run != voiceRun || t.voiceStage == 3) return;     // диктовка началась или набранное отправлено
                    t.voiceStage = 0;
                    voiceUncover();
                    toast("Скрипт voice-chat не отвечает на этой странице");
                }
            }, waiting ? 35000 : 5000);
        }

        private void voiceSend(Tab t, String type, String text) {
            if (closed || t == null || t.wv == null) return;
            t.wv.evaluateJavascript("try{window.dispatchEvent(new CustomEvent('ua-voice',{detail:{type:" + q(type)
                    + ",text:" + q(text) + "}}))}catch(e){}", null);
        }

        private String voiceHostOf(Tab t) {
            String u = t.wv == null ? null : t.wv.getUrl();
            String host = u == null ? null : Uri.parse(u).getHost();
            return host == null ? "" : host;
        }

        private void voiceStart(Tab t) {
            voiceAbort();
            h.removeCallbacks(voiceUnmute);
            voiceSetMute(false);        // чтобы сигнал начала был слышен
            voiceBeeped = false;
            voiceTab = t;
            t.voiceStage = 2;
            t.voiceHost = voiceHostOf(t);
            voiceText.setLength(0);
            voiceErrors.setLength(0);
            voicePartial = "";
            voiceStopping = false;
            voiceEngine = 0;
            voiceQuick = 0;
            voiceBusy = 0;
            voiceHeardAt = android.os.SystemClock.elapsedRealtime();
            voiceFindEngines();
            voiceMissed = 0;
            voiceBegan = android.os.SystemClock.elapsedRealtime();
            voiceLog.setLength(0);
            voiceNote("Android " + Build.VERSION.SDK_INT + ", " + Build.MANUFACTURER + " " + Build.MODEL
                    + ", язык телефона " + Locale.getDefault().toLanguageTag() + ", диктовка " + voiceLang());
            voiceNote("сайт " + t.voiceHost + ", распознаватели " + voiceEngines);
            voiceNote("экран " + (screenOn() ? "включён" : "выключен"));
            voiceHookOn();
            voiceService(true);
            voiceListen(voiceRun);
        }

        /** Все распознаватели телефона: прошлый удачный, офлайн Android, службы Google, остальные, системный. */
        private void voiceFindEngines() {
            voiceEngines.clear();
            if (Build.VERSION.SDK_INT >= 31 && android.speech.SpeechRecognizer.isOnDeviceRecognitionAvailable(act)) voiceEngines.add("device");
            int google = voiceEngines.size();
            for (android.content.pm.ResolveInfo ri : act.getPackageManager()
                    .queryIntentServices(new Intent("android.speech.RecognitionService"), 0)) {
                String c = ri.serviceInfo.packageName + "/" + ri.serviceInfo.name;
                if (c.startsWith("com.google.")) voiceEngines.add(google++, c); else voiceEngines.add(c);
            }
            voiceEngines.add("");
            String good = sp.getString("voice_engine", null);
            if (good != null && voiceEngines.remove(good)) voiceEngines.add(0, good);
        }

        private void voiceNote(String line) {
            if (voiceLog.length() > 12000) return;
            voiceLog.append((android.os.SystemClock.elapsedRealtime() - voiceBegan) / 100 / 10f).append("с ").append(line).append('\n');
        }

        private void voiceReport(String why) {
            voiceNote(why);
            try {
                android.content.ClipboardManager cm = (android.content.ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(android.content.ClipData.newPlainText("voice-chat", "Отладка голосового чата\n" + voiceLog));
                toast("Отладка диктовки скопирована в буфер обмена");
            } catch (Throwable ignored) { }
        }

        private String voiceLang() {
            String l = Locale.getDefault().getLanguage();
            return "ru".equals(l) || "uk".equals(l) ? Locale.getDefault().toLanguageTag() : "ru-RU";
        }

        private void voiceDestroy() {
            android.speech.SpeechRecognizer r = voiceRec;
            voiceRec = null;
            if (r != null) {
                try { r.cancel(); } catch (Throwable ignored) { }
                try { r.destroy(); } catch (Throwable ignored) { }
            }
        }

        private void voiceAbort() {
            voiceRun++;                 // отменяет отложенные перезапуски
            voiceTab = null;
            voiceDestroy();
            if (closed) voiceSetMute(false);
            else h.postDelayed(voiceUnmute, 700);       // после сигнала окончания
        }

        private void voiceListen(final int run) {
            if (closed || run != voiceRun || voiceTab == null) return;
            voiceDestroy();
            if (voiceEngine >= voiceEngines.size()) { voiceFail(); return; }
            final String engine = voiceEngines.get(voiceEngine);
            voiceSpoke = false;
            voiceAskedAt = android.os.SystemClock.elapsedRealtime();
            voiceLoud = -100;
            voiceNote("запуск " + (engine.length() == 0 ? "системный" : engine));
            try {
                final android.speech.SpeechRecognizer mine = "device".equals(engine)
                        ? android.speech.SpeechRecognizer.createOnDeviceSpeechRecognizer(act)
                        : engine.length() == 0 ? android.speech.SpeechRecognizer.createSpeechRecognizer(act)
                        : android.speech.SpeechRecognizer.createSpeechRecognizer(act, android.content.ComponentName.unflattenFromString(engine));
                final Intent ask = new Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                        .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, voiceLang())
                        .putExtra(android.speech.RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                        .putExtra(android.speech.RecognizerIntent.EXTRA_CALLING_PACKAGE, act.getPackageName());
                voiceRec = mine;
                mine.setRecognitionListener(new android.speech.RecognitionListener() {
                    @Override public void onResults(Bundle b) {
                        if (mine != voiceRec) return;
                        String s = first(b);
                        if (s.length() == 0) s = voicePartial;
                        voiceNote("результат, букв " + s.length() + ", громкость до " + voiceLoud);
                        if (s.length() > 0) {
                            voiceHeardAt = android.os.SystemClock.elapsedRealtime();
                            sp.edit().putString("voice_engine", engine).apply();
                        }
                        voiceAdd(s);
                        voiceShow("");
                        voiceNext(run);
                    }
                    @Override public void onError(int error) {
                        if (mine != voiceRec) return;
                        voiceNote("ошибка " + error + ", речь " + (voiceSpoke ? "была" : "не замечена") + ", громкость до " + voiceLoud
                                + ", черновик букв " + voicePartial.length());
                        if (voicePartial.length() > 0) voiceHeardAt = android.os.SystemClock.elapsedRealtime();
                        voiceAdd(voicePartial);
                        if (voiceStopping) { voiceDeliver(); return; }
                        long now = android.os.SystemClock.elapsedRealtime();
                        boolean silent = error == android.speech.SpeechRecognizer.ERROR_NO_MATCH
                                || error == android.speech.SpeechRecognizer.ERROR_SPEECH_TIMEOUT;
                        // мгновенное «не расслышал» без единого звука: распознаватель не работает, берём следующий
                        boolean broken = silent && !voiceSpoke && now - voiceAskedAt < 1500 && ++voiceQuick >= 3;
                        // речь слышно, а слов нет: этот распознаватель не понимает, берём следующий
                        if (silent && voiceSpoke && voiceText.length() == 0 && ++voiceMissed >= 2) broken = true;
                        if (silent && !broken) {
                            if (now - voiceHeardAt < (voiceText.length() > 0 ? 90000 : 45000)) voiceNext(run); else voiceDeliver();
                            return;
                        }
                        if (error == android.speech.SpeechRecognizer.ERROR_RECOGNIZER_BUSY && ++voiceBusy <= 5) { voiceNext(run); return; }
                        voiceErrors.append(' ').append("device".equals(engine) ? "офлайн" : engine.length() == 0 ? "системный" : engine.split("/")[0])
                                .append(": код ").append(error).append(';');
                        if (error == 13 && Build.VERSION.SDK_INT >= 33) {      // язык не скачан
                            mine.triggerModelDownload(ask);
                            voiceRec = null;                                    // не уничтожаем, чтобы запрос дошёл
                        }
                        voiceEngine++;
                        voiceQuick = 0;
                        voiceMissed = 0;
                        voiceNext(run);
                    }
                    @Override public void onPartialResults(Bundle b) {
                        if (mine != voiceRec || first(b).length() == 0) return;
                        voicePartial = first(b);
                        voiceShow(voicePartial);
                    }
                    @Override public void onReadyForSpeech(Bundle p) { if (mine == voiceRec) { voiceNote("микрофон готов"); voiceSend(voiceTab, "ready", "");
                        voiceBeep();
                        if (voiceCovered) h.postDelayed(voiceUncoverLater, 2000);      // микрофон работает: гасим экран
                    } }
                    @Override public void onBeginningOfSpeech() { voiceSpoke = true; }
                    @Override public void onRmsChanged(float v) { if (v > voiceLoud) voiceLoud = v; }
                    @Override public void onBufferReceived(byte[] b) { }
                    @Override public void onEndOfSpeech() { }
                    @Override public void onEvent(int type, Bundle p) { }
                    private String first(Bundle b) {
                        ArrayList<String> l = b == null ? null : b.getStringArrayList(android.speech.SpeechRecognizer.RESULTS_RECOGNITION);
                        return l == null || l.isEmpty() || l.get(0) == null ? "" : l.get(0).trim();
                    }
                });
                mine.startListening(ask);
            } catch (Throwable e) {
                voiceErrors.append(' ').append(e.getClass().getSimpleName()).append(';');
                voiceNote("не запустился: " + e);
                voiceEngine++;
                voiceNext(run);
            }
        }

        private void voiceFail() {
            if (voiceText.length() > 0) { voiceDeliver(); return; }
            Tab t = voiceTab;
            String why = voiceErrors.toString().trim();
            voiceReport("все распознаватели не сработали: " + why);
            voiceUncover();
            voiceAbort();
            toast("Диктовка не работает. " + why);
            voiceSend(t, "error", why);
        }

        /** Уже распознанное вместе с черновиком последней фразы — сразу в поле ввода страницы. */
        private void voiceShow(String partial) {
            String s = voiceText.length() > 0 && partial.length() > 0 ? voiceText + " " + partial : voiceText + partial;
            if (s.length() > 0) voiceSend(voiceTab, "partial", s);
        }

        private void voiceAdd(String s) {
            voicePartial = "";
            if (s.length() == 0) return;
            if (voiceText.length() > 0) voiceText.append(' ');
            voiceText.append(s);
        }

        /** Распознаватель сам замолкает на паузах: пока кнопку не нажали, запускаем снова. */
        private void voiceNext(final int run) {
            if (voiceStopping) { voiceDeliver(); return; }
            voiceDestroy();
            h.postDelayed(new Runnable() { @Override public void run() { voiceListen(run); } }, 150);
        }

        private void voiceStop() {
            if (voiceTab == null) return;
            voiceStopping = true;
            if (voiceRec == null) { voiceDeliver(); return; }
            try { voiceRec.stopListening(); } catch (Throwable ignored) { }
            final int run = voiceRun;
            h.postDelayed(new Runnable() {          // если распознаватель не ответил
                @Override public void run() {
                    if (run == voiceRun && voiceTab != null) { voiceAdd(voicePartial); voiceDeliver(); }
                }
            }, 2500);
        }

        private void voiceDeliver() {
            Tab t = voiceTab;
            String s = voiceText.toString();
            if (s.length() == 0) voiceReport("ничего не распознано" + (voiceStopping ? " (остановлено кнопкой)" : ""));
            voiceAbort();
            voiceSend(t, "text", s);
        }

        /** 🔁 на экране новой вкладки: следующая закладка открывается в этой же пустой вкладке. */
        private void cycleFolderHere(long folderId) {
            Bookmark f = findBookmark(folderId);
            if (f == null || cur == null) return;
            Bookmark b = nextInFolder(f);
            if (b == null) return;
            closeLayer(false);
            applyStartProfile();
            if (b.pp >= 0) switchProfile(cur, b.pp);
            if (f.gid != 0 && groupById(f.gid) != null) cur.group = f.gid;
            navigate(cur, b.url);
        }

        // ------------------------------------------------------------ закладки: перетаскивание значков и папки

        /**
         * Перетаскивание значков на экране «поиск и закладки». Долгое нажатие поднимает значок.
         * Отпустили на середине другого значка: в папку (на обычной закладке получится новая папка из двух).
         * На левой или правой четверти: перед ним или после него. На «‹»: вынуть из открытой папки наверх.
         * Значок не сдвинули: открывается меню закладки или папки.
         */
        private final class BmDrag {
            private final List<View> views = new ArrayList<View>();
            private final List<Bookmark> items = new ArrayList<Bookmark>();      // null: ячейка «наверх»
            private final List<Runnable> menus = new ArrayList<Runnable>();
            private final Runnable refresh;
            private View curView;
            private Bookmark curItem;
            private View ghost;
            private float startX, startY, lastX, lastY, ghostX, ghostY;
            private boolean moved;
            private int hot = -1, hotZone;
            private boolean hotGroup;

            BmDrag(Runnable refresh) { this.refresh = refresh; }

            /** Ячейка, на которую можно бросить значок, но которую саму не перетащить. */
            void addTarget(View v, Bookmark b) {
                views.add(v);
                items.add(b);
                menus.add(null);
            }

            void bind(final View v, final Bookmark b, final Runnable onTap, final Runnable onMenu) {
                views.add(v);
                items.add(b);
                menus.add(onMenu);
                v.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View x) { onTap.run(); }
                });
                v.setOnLongClickListener(new View.OnLongClickListener() {
                    @Override public boolean onLongClick(View x) {
                        begin(x, b);
                        return true;
                    }
                });
                v.setOnTouchListener(new View.OnTouchListener() {
                    @Override public boolean onTouch(View x, MotionEvent e) {
                        lastX = e.getRawX();
                        lastY = e.getRawY();
                        if (curView != x) return false;
                        int a = e.getActionMasked();
                        if (a == MotionEvent.ACTION_MOVE) move();
                        else if (a == MotionEvent.ACTION_UP) end(true);
                        else if (a == MotionEvent.ACTION_CANCEL) end(false);
                        return true;
                    }
                });
            }

            private void begin(View v, Bookmark b) {
                if (curView != null) return;
                curView = v;
                curItem = b;
                moved = false;
                hot = -1;
                startX = lastX;
                startY = lastY;
                bmDragging = true;
                try { v.getParent().requestDisallowInterceptTouchEvent(true); } catch (Throwable ignored) { }
                try { v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS); } catch (Throwable ignored) { }
                ViewGroup decor = (ViewGroup) act.getWindow().getDecorView();
                int px = v.getWidth() > 0 ? v.getWidth() : dp(56);
                int sizeDp = Math.max(24, Math.round(px / act.getResources().getDisplayMetrics().density));
                ghost = bookmarkIcon(b, sizeDp);
                int spec = View.MeasureSpec.makeMeasureSpec(px, View.MeasureSpec.EXACTLY);
                ghost.measure(spec, spec);
                ghost.layout(0, 0, px, px);
                int[] vl = new int[2];
                int[] dl = new int[2];
                v.getLocationOnScreen(vl);
                decor.getLocationOnScreen(dl);
                ghostX = vl[0] - dl[0];
                ghostY = vl[1] - dl[1];
                ghost.setTranslationX(ghostX);
                ghost.setTranslationY(ghostY);
                ghost.setAlpha(0.92f);
                ghost.setScaleX(1.12f);
                ghost.setScaleY(1.12f);
                decor.getOverlay().add(ghost);
                v.setAlpha(0.25f);
            }

            private void move() {
                if (ghost == null) return;
                float dx = lastX - startX, dy = lastY - startY;
                ghost.setTranslationX(ghostX + dx);
                ghost.setTranslationY(ghostY + dy);
                if (!moved && Math.abs(dx) + Math.abs(dy) > dp(10)) moved = true;
                if (!moved) return;
                int idx = -1, zone = 1;
                boolean group = false;
                int[] loc = new int[2];
                for (int i = 0; i < views.size(); i++) {
                    View t = views.get(i);
                    if (t == curView) continue;
                    View box = t.getParent() instanceof View ? (View) t.getParent() : t;      // попадание считается по всей ячейке, а не только по значку
                    box.getLocationOnScreen(loc);
                    if (lastX < loc[0] || lastX > loc[0] + box.getWidth() || lastY < loc[1] || lastY > loc[1] + box.getHeight()) continue;
                    idx = i;
                    float fx = (lastX - loc[0]) / Math.max(1f, box.getWidth());
                    zone = fx < 0.25f ? 0 : (fx > 0.75f ? 2 : 1);
                    Bookmark it = items.get(i);
                    group = zone == 1 && (it == null || (!curItem.folder && (it.folder || bmOpenFolder == 0)));
                    if (zone == 1 && !group) zone = fx < 0.5f ? 0 : 2;
                    break;
                }
                if (idx == hot && zone == hotZone && group == hotGroup) return;
                clearHot();
                hot = idx;
                hotZone = zone;
                hotGroup = group;
                if (idx >= 0) {
                    View t = views.get(idx);
                    if (group) {
                        t.setScaleX(1.2f);
                        t.setScaleY(1.2f);
                    } else {
                        t.setTranslationX(zone == 0 ? -dp(10) : dp(10));       // сдвиг в сторону вставки
                    }
                    try { t.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK); } catch (Throwable ignored) { }
                }
            }

            private void clearHot() {
                if (hot >= 0 && hot < views.size()) {
                    View t = views.get(hot);
                    t.setScaleX(1f);
                    t.setScaleY(1f);
                    t.setTranslationX(0f);
                }
                hot = -1;
            }

            private void end(boolean commit) {
                View v = curView;
                Bookmark d = curItem;
                boolean was = moved;
                int idx = hot, zone = hotZone;
                boolean group = hotGroup;
                clearHot();
                try { ((ViewGroup) act.getWindow().getDecorView()).getOverlay().remove(ghost); } catch (Throwable ignored) { }
                ghost = null;
                curView = null;
                curItem = null;
                moved = false;
                bmDragging = false;
                if (v != null) {
                    v.setAlpha(1f);
                    v.setPressed(false);
                }
                if (!commit || d == null) return;
                if (!was) {                         // значок не сдвинули: меню
                    int me = views.indexOf(v);
                    Runnable m = me >= 0 ? menus.get(me) : null;
                    if (m != null) m.run();
                    return;
                }
                if (idx < 0) return;                // бросили мимо значков: ничего не меняется
                long now = System.currentTimeMillis();
                Bookmark t = items.get(idx);
                if (t == null) {                    // «наверх»: вынуть из папки, значок встаёт сразу за ней
                    if (d.parent == 0) return;
                    Bookmark folder = findBookmark(d.parent);
                    d.parent = 0;
                    d.mod = now;
                    if (folder != null) {
                        bookmarks.remove(d);
                        bookmarks.add(Math.min(bookmarks.indexOf(folder) + 1, bookmarks.size()), d);
                    }
                } else if (group && t.folder) {
                    d.parent = t.id;
                    d.mod = now;
                } else if (group) {
                    Bookmark f = new Bookmark(now, "", "Папка", 0);
                    f.folder = true;
                    f.parent = t.parent;
                    f.mod = now;
                    bookmarks.add(Math.max(0, bookmarks.indexOf(t)), f);
                    t.parent = f.id;
                    t.mod = now;
                    d.parent = f.id;
                    d.mod = now;
                } else {
                    bookmarks.remove(d);
                    int ti = bookmarks.indexOf(t);
                    if (zone == 2) ti++;
                    bookmarks.add(Math.max(0, Math.min(ti, bookmarks.size())), d);
                    d.parent = t.parent;
                    d.mod = now;
                }
                bmOrderStamp = now;
                saveBookmarks();
                refresh.run();
            }
        }

        // ------------------------------------------------------------ закладки: синхронизация через GitHub

        private boolean ghConfigured() {
            return sp.getString("gh_repo", "").trim().contains("/") && sp.getString("gh_token", "").trim().length() > 0;
        }

        /** Синхронизация через небольшую паузу после правки и при первом открытии закладок. */
        private void scheduleBookmarkSync(long delayMs) {
            if (closed || !ghConfigured()) return;
            if (bmSyncJob != null) h.removeCallbacks(bmSyncJob);
            bmSyncJob = new Runnable() {
                @Override public void run() {
                    bmSyncJob = null;
                    syncBookmarks(false);
                }
            };
            h.postDelayed(bmSyncJob, delayMs);
        }

        private String ghError(int code, String body) {
            String msg = "";
            try { msg = new JSONObject(body).optString("message", ""); } catch (Throwable ignored) { }
            if (code == 401) return "GitHub: токен не подходит (401)";
            if (code == 403) return "GitHub: нет доступа или лимит запросов (403) " + msg;
            if (code == 404) return "GitHub: репозиторий не найден (404). Токену нужен доступ Contents: Read and write к этому репозиторию";
            return "GitHub: HTTP " + code + (msg.length() > 0 ? " " + msg : "");
        }

        /** Один запрос к API GitHub: {код ответа, тело}. */
        private String[] ghRequest(String method, String url, String token, String body) throws IOException {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            try {
                c.setRequestMethod(method);
                c.setConnectTimeout(15000);
                c.setReadTimeout(25000);
                c.setRequestProperty("Authorization", "Bearer " + token);
                c.setRequestProperty("Accept", "application/vnd.github+json");
                c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
                c.setRequestProperty("User-Agent", "UniversalBrowser/1");
                if (body != null) {
                    c.setDoOutput(true);
                    c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    OutputStream os = c.getOutputStream();
                    try {
                        os.write(body.getBytes("UTF-8"));
                    } finally {
                        os.close();
                    }
                }
                int code = c.getResponseCode();
                InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
                String text = is == null ? "" : new String(Net.readAll(is, 2 * 1024 * 1024), "UTF-8");
                return new String[]{String.valueOf(code), text};
            } finally {
                c.disconnect();
            }
        }

        /**
         * Слить закладки из файла в GitHub с локальными: у каждой закладки и папки побеждает более поздняя правка,
         * удалённое остаётся удалённым, если после удаления её не правили. Порядок берётся с той стороны, где его меняли позже.
         * Вызывается на главном потоке. Возвращает итоговый текст файла.
         */
        private String mergeRemoteBookmarks(String remoteRaw) throws JSONException {
            loadBookmarks();
            if (remoteRaw != null && remoteRaw.trim().length() > 0) {
                List<Bookmark> ri = new ArrayList<Bookmark>();
                Map<Long, Long> rd = new HashMap<Long, Long>();
                long[] rot = new long[1];
                parseBookmarks(remoteRaw, ri, rd, rot);
                Map<Long, Bookmark> local = new HashMap<Long, Bookmark>();
                for (Bookmark b : bookmarks) local.put(b.id, b);
                Map<Long, Bookmark> remote = new HashMap<Long, Bookmark>();
                for (Bookmark b : ri) remote.put(b.id, b);
                for (Map.Entry<Long, Long> e : rd.entrySet()) {
                    Long mine = bmDead.get(e.getKey());
                    if (mine == null || mine.longValue() < e.getValue().longValue()) bmDead.put(e.getKey(), e.getValue());
                }
                Set<Long> ids = new HashSet<Long>(local.keySet());
                ids.addAll(remote.keySet());
                Map<Long, Bookmark> res = new HashMap<Long, Bookmark>();
                for (Long id : ids) {
                    Bookmark l = local.get(id);
                    Bookmark r = remote.get(id);
                    Bookmark win;
                    if (l != null && r != null) {
                        if (r.mod > l.mod) {            // поля берутся из удалённой записи, а значок остаётся у локальной
                            l.url = r.url;
                            l.title = r.title;
                            l.profile = r.profile;
                            l.folder = r.folder;
                            l.parent = r.parent;
                            l.mod = r.mod;
                        }
                        win = l;
                    } else {
                        win = l != null ? l : r;
                    }
                    Long dm = bmDead.get(id);
                    if (dm != null) {
                        if (dm.longValue() >= win.mod) continue;
                        bmDead.remove(id);
                    }
                    res.put(id, win);
                }
                List<Bookmark> first = rot[0] > bmOrderStamp ? ri : bookmarks;
                List<Bookmark> second = first == ri ? bookmarks : ri;
                Set<Long> seen = new HashSet<Long>();
                List<Bookmark> out = new ArrayList<Bookmark>();
                for (Bookmark b : first) if (res.containsKey(b.id) && seen.add(b.id)) out.add(res.get(b.id));
                for (Bookmark b : second) if (res.containsKey(b.id) && seen.add(b.id)) out.add(res.get(b.id));
                bookmarks.clear();
                bookmarks.addAll(out);
                bmOrderStamp = Math.max(bmOrderStamp, rot[0]);
                fixBookmarkParents();
            }
            saveBookmarksLocal();
            return bookmarksJson();
        }

        private void syncBookmarks(final boolean manual) {
            if (closed) return;
            if (!ghConfigured()) {
                if (manual) toast("Синхронизация не настроена");
                return;
            }
            if (bmSyncing) {
                if (manual) toast("Синхронизация уже идёт");
                return;
            }
            loadBookmarks();
            bmSyncing = true;
            final String repo = sp.getString("gh_repo", "").trim();
            final String token = sp.getString("gh_token", "").trim();
            final String path = sp.getString("gh_path", "bookmarks.json").trim();
            final String branch = sp.getString("gh_branch", "").trim();
            try {
                pool.execute(new Runnable() {
                    @Override public void run() { syncWorker(manual, repo, token, path, branch); }
                });
            } catch (Throwable e) {
                bmSyncing = false;
            }
        }

        /** Работа в фоновом потоке: прочитать файл, слить на главном потоке, записать обратно, если что-то изменилось. */
        private void syncWorker(final boolean manual, String repo, String token, String path, String branch) {
            String err = null;
            boolean pushed = false;
            try {
                String api = "https://api.github.com/repos/" + repo + "/contents/" + path;
                String q = branch.length() > 0 ? "?ref=" + URLEncoder.encode(branch, "UTF-8") : "";
                for (int attempt = 0; attempt < 2; attempt++) {
                    String[] r = ghRequest("GET", api + q, token, null);
                    int code = Integer.parseInt(r[0]);
                    String sha = null;
                    String remoteRaw = null;
                    if (code == 200) {
                        JSONObject o = new JSONObject(r[1]);
                        sha = o.optString("sha", "");
                        if (sha.length() == 0) sha = null;
                        remoteRaw = new String(Base64.decode(o.optString("content", ""), Base64.DEFAULT), "UTF-8");
                    } else if (code != 404) {
                        throw new IOException(ghError(code, r[1]));
                    }
                    final String remote = remoteRaw;
                    final String[] merged = new String[1];
                    final String[] fail = new String[1];
                    final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
                    h.post(new Runnable() {
                        @Override public void run() {
                            try {
                                merged[0] = mergeRemoteBookmarks(remote);
                            } catch (Throwable e) {
                                fail[0] = String.valueOf(e);
                            }
                            done.countDown();
                        }
                    });
                    if (!done.await(20, java.util.concurrent.TimeUnit.SECONDS)) throw new IOException("браузер не ответил");
                    if (merged[0] == null) throw new IOException("файл закладок в репозитории повреждён: " + fail[0]);
                    if (merged[0].equals(remote)) break;          // уже одинаково
                    JSONObject body = new JSONObject();
                    body.put("message", "Синхронизация закладок");
                    body.put("content", Base64.encodeToString(merged[0].getBytes("UTF-8"), Base64.NO_WRAP));
                    if (sha != null) body.put("sha", sha);
                    if (branch.length() > 0) body.put("branch", branch);
                    String[] w = ghRequest("PUT", api, token, body.toString());
                    int wc = Integer.parseInt(w[0]);
                    if (wc == 200 || wc == 201) {
                        pushed = true;
                        break;
                    }
                    if ((wc == 409 || wc == 422) && attempt == 0) continue;     // файл успели изменить: прочитать заново и слить ещё раз
                    throw new IOException(ghError(wc, w[1]));
                }
            } catch (Throwable e) {
                err = e.getMessage() != null ? e.getMessage() : String.valueOf(e);
            }
            final String fe = err;
            final boolean fp = pushed;
            h.post(new Runnable() {
                @Override public void run() {
                    bmSyncing = false;
                    if (closed) return;
                    if (fe != null) {
                        if (manual || fe.startsWith("GitHub")) toast("Синхронизация закладок: " + fe);     // сетевые сбои без ручного запуска молчат
                        return;
                    }
                    if (manual) toast(fp ? "Закладки синхронизированы" : "Закладки актуальны");
                }
            });
        }

        private void showBookmarkSync() {
            List<View> icons = new ArrayList<View>();
            List<String> labels = new ArrayList<String>();
            List<Runnable> actions = new ArrayList<Runnable>();
            final String repo = sp.getString("gh_repo", "").trim();
            boolean hasToken = sp.getString("gh_token", "").trim().length() > 0;
            if (ghConfigured()) {
                add(icons, labels, actions, "⟳", "Синхронизировать сейчас", new Runnable() { @Override public void run() {
                    closeLayer(false);
                    syncBookmarks(true);
                } });
            }
            add(icons, labels, actions, "🗂", "Репозиторий: " + (repo.length() > 0 ? repo : "не задан"), new Runnable() { @Override public void run() {
                showPrompt("Репозиторий GitHub", "Приватный репозиторий в виде логин/имя. Закладки лягут в нём в файл bookmarks.json.", repo, new PromptDone() {
                    @Override public void done(String value) {
                        if (value != null) {
                            String v = value.trim();
                            if (v.startsWith("https://github.com/")) v = v.substring("https://github.com/".length());
                            if (v.endsWith("/")) v = v.substring(0, v.length() - 1);
                            if (v.endsWith(".git")) v = v.substring(0, v.length() - 4);
                            sp.edit().putString("gh_repo", v).apply();
                        }
                        showBookmarkSync();
                    }
                });
            } });
            add(icons, labels, actions, "🔑", "Токен: " + (hasToken ? "задан" : "не задан"), new Runnable() { @Override public void run() {
                showPrompt("Токен GitHub", "Fine-grained токен только к этому репозиторию, право Contents: Read and write. Хранится только в этом приложении.", "", new PromptDone() {
                    @Override public void done(String value) {
                        if (value != null && value.trim().length() > 0) sp.edit().putString("gh_token", value.trim()).apply();
                        if (value != null && value.trim().length() > 0 && ghConfigured()) {
                            closeLayer(false);
                            syncBookmarks(true);
                        } else {
                            showBookmarkSync();
                        }
                    }
                });
            } });
            if (hasToken) {
                add(icons, labels, actions, "⏏", "Отключить синхронизацию", new Runnable() { @Override public void run() {
                    sp.edit().remove("gh_token").apply();
                    showBookmarkSync();
                } });
            }
            showList("Синхронизация закладок", icons, labels, actions);
        }

        // ------------------------------------------------------------ панель вкладок: снимок, значок сайта, значок профиля; группы

        /**
         * Кнопка вкладок. Со страницы открывает группу этой вкладки (нет группы: верх панели).
         * Когда панель уже открыта, каждое нажатие уходит на уровень выше: из вложенной группы в группу, из группы на верхний уровень.
         */
        private void openTabsRoot() {
            if (layer != null && tabsPanel) {
                if (openGroup != null) openGroup = groupById(openGroup.parent);
                showTabs();
                return;
            }
            openGroup = cur != null && cur.group != 0 ? groupById(cur.group) : null;
            if (layer != null) {
                showTabs();
                return;
            }
            captureThumbThen(cur, new Runnable() {
                @Override public void run() { showTabs(); }
            });
        }

        private void showTabs() {
            if (tabsPanel) rememberScroll();       // перерисовка после перетаскивания или закрытия не должна сбрасывать прокрутку
            loadDots.clear();
            cleanGroups();
            final Group og = openGroup;
            LinearLayout root = new LinearLayout(act);
            root.setOrientation(LinearLayout.VERTICAL);

            int shown = og != null ? tabsOf(og).size() : tabs.size();

            ScrollView sv = swipeScroll();
            tabScroll = sv;
            LinearLayout grid = new LinearLayout(act);
            grid.setOrientation(LinearLayout.VERTICAL);
            grid.setPadding(0, 0, 0, dp(16));       // карточки вплотную
            sv.addView(grid, new ViewGroup.LayoutParams(-1, -2));
            dragGrid = grid;
            fillGrid(grid, og);
            FrameLayout listBox = new FrameLayout(act);
            installGridDrag(listBox);           // слушатель на всём поле: пустое место под карточками тоже принимает перетаскиваемое
            listBox.addView(sv, new FrameLayout.LayoutParams(-1, -1));
            root.addView(listBox, new LinearLayout.LayoutParams(-1, 0, 1f));
            showLayer(root, true, null, og != null ? "Группа " + og.name + ": вкладок " + shown : "Вкладки: " + shown);
            tabsPanel = true;
            if (savedScrollAt != 0 && SystemClock.uptimeMillis() - savedScrollAt < 3000 && savedScrollGroup == og) {
                // перерисовка после перетаскивания или закрытия: прокрутка остаётся где была
                final int keepY = savedScrollY;
                final ScrollView svKeep = sv;
                if (keepY > 0) sv.post(new Runnable() {
                    @Override public void run() { svKeep.scrollTo(0, keepY); }
                });
            } else {
                scrollToCurrent(sv, grid, og);       // панель открыта заново: прокрутить к вкладке, с которой вышли
            }
            savedScrollAt = 0;
            panelGroup = og;
            updateHubRings();
            if (hub != null) {
                hub.setVisibility(View.VISIBLE);
                hub.bringToFront();             // кнопка управления остаётся над панелью вкладок
                hub.setAlpha(HUB_ALPHA);
            }
        }

        /** Прокрутить список так, чтобы карточка текущей вкладки (или содержащей её группы) была целиком на экране; если она и так видна, не трогать. */
        private void scrollToCurrent(final ScrollView sv, final LinearLayout grid, Group og) {
            if (cur == null) return;
            final Object target = childAt(cur, og == null ? 0 : og.id);
            if (target == null) return;
            final Runnable go = new Runnable() {
                @Override public void run() {
                    if (closed || tabScroll != sv || !sv.isAttachedToWindow()) return;
                    for (DropCard c : dropCards) {
                        if (c.item != target || c.box.getParent() == null) continue;
                        float[] p = relPos(c.box, grid);
                        int top = Math.round(p[1]), bottom = top + c.box.getHeight();
                        int vh = sv.getHeight(), sy = sv.getScrollY();
                        if (top >= sy && bottom <= sy + vh) return;
                        int to = top - Math.max(0, (vh - c.box.getHeight()) / 2);      // карточка примерно по центру
                        sv.scrollTo(0, Math.max(0, to));
                        return;
                    }
                }
            };
            if (sv.getHeight() > 0 && grid.getHeight() > 0) { sv.post(go); return; }
            sv.getViewTreeObserver().addOnGlobalLayoutListener(new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
                private boolean done;
                @Override public void onGlobalLayout() {
                    if (done || sv.getHeight() <= 0 || grid.getHeight() <= 0) return;
                    done = true;
                    sv.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                    go.run();
                }
            });
        }

        /** Карточки одного уровня (og: открытая группа, null: верхний уровень) в сетку по две в ряд. Можно вызывать и во время перетаскивания. */
        private void fillGrid(LinearLayout grid, Group og) {
            loadDots.clear();
            dropCards.clear();
            grid.removeAllViews();
            List<Object> items = new ArrayList<Object>();
            int level = og == null ? 0 : og.id;
            Set<Object> seenItems = new HashSet<Object>();
            for (Tab t : tabs) {
                Object it = childAt(t, level);      // вкладка или группа этого уровня; группа стоит на месте своей первой вкладки
                if (it != null && seenItems.add(it)) items.add(it);
            }
            java.util.Collections.reverse(items);       // новые сверху: порядок вкладок на панели обратный
            LinearLayout rowL = null;
            for (int i = 0; i < items.size(); i++) {
                if (i % 2 == 0) {
                    rowL = new LinearLayout(act);
                    rowL.setOrientation(LinearLayout.HORIZONTAL);
                    grid.addView(rowL, new LinearLayout.LayoutParams(-1, -2));
                }
                Object it = items.get(i);
                View card = it instanceof Group ? groupCard((Group) it) : tabCard((Tab) it, i, items.size());
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
                lp.setMargins(0, 0, 0, 0);
                rowL.addView(card, lp);
            }
            if (items.size() % 2 == 1 && rowL != null) {
                rowL.addView(new View(act), new LinearLayout.LayoutParams(0, 1, 1f));
            }
        }

        /** Обозначение группы: по контуру снимка столько чёрточек, сколько вкладок; чёрточка показанной вкладки крупнее и светлее. */
        private static final int GROUP_BAND = 9;

        /** Эмодзи, которым помечена текущая вкладка на панели. */
        private static final String CURRENT_EMOJI = "👁️";

        /** Метка текущей вкладки: полупрозрачная эмодзи по центру карточки. */
        private final class CurrentMark extends View {
            private final Paint ep = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final android.graphics.Rect eb = new android.graphics.Rect();

            CurrentMark(Context c) {
                super(c);
                ep.setAlpha(170);       // эмодзи без подложки, слегка прозрачная
                setAlpha(0.8f);       // глаз текущей вкладки чуть прозрачнее: сквозь него виден снимок вкладки
                setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                setClickable(false);
            }

            @Override protected void onDraw(Canvas c) {
                float w = getWidth(), h = getHeight();
                if (w <= 0 || h <= 0) return;
                ep.setTextSize(Math.min(w, h) * 0.76f);
                ep.getTextBounds(CURRENT_EMOJI, 0, CURRENT_EMOJI.length(), eb);
                c.drawText(CURRENT_EMOJI, w / 2f - eb.exactCenterX(), h / 2f - eb.exactCenterY(), ep);
            }
        }

        private final class TickRing extends View {
            private final int count, active;
            private final Paint under = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint tick = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Path outline = new Path();
            private final Path seg = new Path();
            private final android.graphics.RectF rect = new android.graphics.RectF();

            TickRing(Context c, int count, int active) {
                super(c);
                this.count = Math.max(1, count);
                this.active = active;
                under.setStyle(Paint.Style.STROKE);
                under.setStrokeCap(Paint.Cap.ROUND);
                under.setColor(0x66000000);
                tick.setStyle(Paint.Style.STROKE);
                tick.setStrokeCap(Paint.Cap.ROUND);
                setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            }

            @Override protected void onDraw(Canvas c) {
                float inset = dp(4);
                rect.set(inset, inset, getWidth() - inset, getHeight() - inset);
                if (rect.width() <= 0 || rect.height() <= 0) return;
                outline.reset();
                outline.addRoundRect(rect, dp(8), dp(8), Path.Direction.CW);
                android.graphics.PathMeasure pm = new android.graphics.PathMeasure(outline, true);
                float len = pm.getLength();
                float gap = count == 1 ? 0f : Math.min(dp(7), len / count * 0.4f);
                float each = len / count;
                for (int i = 0; i < count; i++) {
                    boolean on = i == active;
                    float a = i * each + gap / 2f;
                    float b = (i + 1) * each - gap / 2f;
                    if (count > 1) {
                        // концы с круглым колпачком выступают на половину толщины: сокращаем отрезок
                        float w = on ? dp(6) : (dp(7) / 2f);
                        a += w / 2f;
                        b -= w / 2f;
                        if (b < a + 1f) b = a + 1f;
                    }
                    seg.reset();
                    pm.getSegment(a, b, seg, true);
                    float w = on ? dp(6) : (dp(7) / 2f);
                    under.setStrokeWidth(w + dp(2));
                    c.drawPath(seg, under);
                    tick.setStrokeWidth(w);
                    tick.setColor(on ? 0xFFFFFFFF : 0x80FFFFFF);
                    c.drawPath(seg, tick);
                }
            }
        }

        /** Карточка: снимок страницы, поверх него крупные значки сайта (слева внизу) и профиля (справа внизу). */
        private FrameLayout cardBody(Tab t, boolean current, Group grp, int count, Runnable closer) {
            FrameLayout box = new FrameLayout(act);
            box.setTag(closer);
            box.setBackground(round(C_SURFACE, 12, 0, 0));      // без рамок: текущую вкладку показывает эмодзи
            box.setClickable(true);
            box.setFocusable(true);
            box.setClipToOutline(true);
            fillCard(box, t, grp, count, 0);
            return box;
        }

        /**
         * Поле снимка. У группы по краям полоса под чёрточки, поэтому её снимок уже обычной вкладки; при одинаковой высоте
         * CENTER_CROP у вкладки увеличивал снимок сильнее и срезал строки сверху и снизу. Высота вкладки подбирается так,
         * чтобы пропорции поля совпали с полем группы: обе карточки показывают один и тот же кусок страницы.
         */
        private final class ThumbBox extends FrameLayout {
            private final boolean plain;

            ThumbBox(Context c, boolean plain) {
                super(c);
                this.plain = plain;
            }

            @Override protected void onMeasure(int wSpec, int hSpec) {
                if (plain) {
                    int w = MeasureSpec.getSize(wSpec);
                    int inner = w - 2 * dp(GROUP_BAND);
                    if (w > 0 && inner > 0) {
                        int hh = Math.round(w * (float) dp(190) / inner);
                        super.onMeasure(wSpec, MeasureSpec.makeMeasureSpec(hh, MeasureSpec.EXACTLY));
                        return;
                    }
                }
                super.onMeasure(wSpec, hSpec);
            }
        }

        /** Содержимое карточки; у группы его можно перерисовать на другую вкладку (pos — номер показанной вкладки с единицы, 0: без номера). */
        private void fillCard(FrameLayout box, Tab t, Group grp, int count, int pos) {
            boolean isGroup = grp != null;
            box.removeAllViews();
            // у группы по краям полоса под чёрточки: снимок внутри, рамка вокруг него, поэтому группа крупнее обычной вкладки
            int band = isGroup ? dp(GROUP_BAND) : 0;
            box.setPadding(band, band, band, band);
            box.setClipToPadding(false);       // иначе полоса с чёрточками обрезается по отступу
            box.setClipChildren(false);
            FrameLayout thumbBox = new ThumbBox(act, !isGroup);
            if (isGroup) {
                thumbBox.setBackground(round(C_SURFACE2, 6, 0, 0));
                thumbBox.setClipToOutline(true);
            } else {
                thumbBox.setBackgroundColor(C_SURFACE2);
            }
            thumbBox.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            Bitmap tb = thumbOf(t);
            if (tb != null) {
                ImageView iv = new ImageView(act);
                iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                iv.setImageBitmap(tb);
                thumbBox.addView(iv, new FrameLayout.LayoutParams(-1, -1));
            } else {
                TextView ph = label(displayUrl(t), 14, C_TEXT2, false);
                ph.setGravity(Gravity.CENTER);
                thumbBox.addView(ph, new FrameLayout.LayoutParams(-1, -1));
            }
            Bitmap sk = sketchOf(t);
            if (sk != null) {          // эскиз пальцем лежит поверх снимка и не пропадает, когда снимок обновляется
                ImageView skv = new ImageView(act);
                skv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                skv.setImageBitmap(sk);
                thumbBox.addView(skv, new FrameLayout.LayoutParams(-1, -1));
            }
            box.addView(thumbBox, new FrameLayout.LayoutParams(-1, dp(190)));

            View si = siteIcon(t, BADGE_DP);
            final Runnable closer = box.getTag() instanceof Runnable ? (Runnable) box.getTag() : null;
            final int cm = closeMode();
            if (closer != null && cm >= 1) {
                // закрытие нажатием на значок сайта
                si.setClickable(true);
                si.setFocusable(true);
                si.setContentDescription("Закрыть " + (isGroup ? "группу" : "вкладку") + (cm == 3 ? ": двойное нажатие на значок" : ": нажмите на значок"));
                final long[] lastTap = new long[1];
                si.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (cm == 3) {
                            long now = SystemClock.uptimeMillis();
                            if (now - lastTap[0] < 320) closer.run(); else lastTap[0] = now;
                        } else {
                            closer.run();
                        }
                    }
                });
            }
            addBadge(box, si, Gravity.BOTTOM | Gravity.START);
            addBadge(box, profileBadge(t.profile, BADGE_DP), Gravity.BOTTOM | Gravity.END);

            if (t.id >= 0) {
                // точка в углу снимка: страница ещё грузится или работает; пропадает, когда загрузка закончилась
                List<Tab> watch = grp != null ? tabsOf(grp) : new ArrayList<Tab>(java.util.Collections.singletonList(t));
                View dot = new View(act);
                dot.setBackground(round(0xFFFFB300, 8, 0xCCFFFFFF, 2));
                dot.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(dp(16), dp(16), Gravity.TOP | Gravity.START);
                dlp.setMargins(dp(10), dp(10), 0, 0);
                box.addView(dot, dlp);
                loadDots.add(new Object[] { dot, watch });
                updateLoadDots();
            }

            if (t == cur) {
                // страница, с которой открыли панель: полупрозрачная эмодзи по центру
                FrameLayout.LayoutParams klp = new FrameLayout.LayoutParams(dp(150), dp(150), Gravity.CENTER);
                box.addView(new CurrentMark(act), klp);
            }
            if (isGroup) {
                FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(-1, -1);
                rlp.setMargins(-band, -band, -band, -band);      // кольцо занимает всю карточку, включая полосу
                box.addView(new TickRing(act, count, pos - 1), rlp);
                if (grp.icon != null && grp.icon.length() > 0) {
                    // значок темы группы: эмодзи в углу снимка, чтобы группу узнавать с первого взгляда
                    View gi;
                    FrameLayout.LayoutParams glp;
                    if (grp.icon.startsWith("p:")) {
                        gi = new PathIconView(act, grp.icon.substring(2), 0xFFFFFFFF, true);        // свой нарисованный значок: белый, с тонкой чёрной каймой (фон везде чёрный)
                        glp = new FrameLayout.LayoutParams(dp(78), dp(78), Gravity.TOP | Gravity.END);
                    } else {
                        TextView gt = new TextView(act);
                        gt.setText(grp.icon);
                        gt.setTextSize(60);
                        gt.setIncludeFontPadding(false);
                        gt.setGravity(Gravity.CENTER);
                        gi = gt;
                        glp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
                    }
                    gi.setAlpha(0.6f);        // без фона, крупный и полупрозрачный: снимок под ним остаётся виден
                    gi.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                    glp.setMargins(0, dp(6), dp(8), 0);
                    box.addView(gi, glp);
                }
            }
        }

        /**
         * Значок на снимке в выбранном виде: непрозрачный; полупрозрачный; сам значок растворяется к краям;
         * или всё вместе (полупрозрачный и растворяющийся по краям).
         */
        private void addBadge(FrameLayout box, View badge, int gravity) {
            int style = badgeStyle();
            boolean start = (gravity & Gravity.START) != 0;
            boolean fade = style == 2 || style == 3;
            if (style == 1 || style == 3) badge.setAlpha(0.5f);
            if (fade) {
                // рамка чуть больше значка: у края значок уже наполовину прозрачен и плавно сходит на нет
                int host = dp(BADGE_DP) * 118 / 100;
                FadeFrame ff = new FadeFrame(act);
                ff.addView(badge, new FrameLayout.LayoutParams(dp(BADGE_DP), dp(BADGE_DP), Gravity.CENTER));
                FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(host, host, gravity);
                int out = (host - dp(BADGE_DP)) / 2;
                flp.setMargins(start ? dp(8) - out : 0, 0, start ? 0 : dp(8) - out, dp(8) - out);
                box.addView(ff, flp);
                return;
            }
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(BADGE_DP), dp(BADGE_DP), gravity);
            lp.setMargins(start ? dp(8) : 0, 0, start ? 0 : dp(8), dp(8));
            box.addView(badge, lp);
        }

        /** Контейнер, у которого содержимое (значок) к краям круга плавно уходит в прозрачность. */
        private final class FadeFrame extends FrameLayout {
            private final Paint mask = new Paint(Paint.ANTI_ALIAS_FLAG);

            FadeFrame(Context c) {
                super(c);
                mask.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN));
                setClipChildren(false);
            }

            @Override protected void dispatchDraw(Canvas c) {
                float w = getWidth(), h = getHeight();
                if (w <= 0 || h <= 0) { super.dispatchDraw(c); return; }
                int save = c.saveLayer(0, 0, w, h, null);
                super.dispatchDraw(c);
                float r = Math.min(w, h) / 2f;
                mask.setShader(new android.graphics.RadialGradient(w / 2f, h / 2f, r,
                        new int[] { 0xFF000000, 0xFF000000, 0x00000000 }, new float[] { 0f, 0.5f, 1f },
                        android.graphics.Shader.TileMode.CLAMP));
                c.drawRect(0, 0, w, h, mask);
                c.restoreToCount(save);
            }
        }

        /** Точки загрузки на карточках: видны, пока хотя бы одна из вкладок карточки грузится. */
        private void updateLoadDots() {
            for (int i = loadDots.size() - 1; i >= 0; i--) {
                View dot = (View) loadDots.get(i)[0];
                @SuppressWarnings("unchecked") List<Tab> watch = (List<Tab>) loadDots.get(i)[1];
                if (dot.getParent() == null) { loadDots.remove(i); continue; }
                boolean any = false;
                for (Tab w : watch) if (w.loading) { any = true; break; }
                if (any) {
                    dot.setVisibility(View.VISIBLE);
                    if (dot.getAnimation() == null) {
                        android.view.animation.AlphaAnimation pulse = new android.view.animation.AlphaAnimation(1f, 0.25f);
                        pulse.setDuration(650);
                        pulse.setRepeatCount(android.view.animation.Animation.INFINITE);
                        pulse.setRepeatMode(android.view.animation.Animation.REVERSE);
                        dot.startAnimation(pulse);
                    }
                } else {
                    dot.clearAnimation();
                    dot.setVisibility(View.GONE);
                }
            }
        }

        private View tabCard(final Tab t, int index, int total) {
            boolean current = t == cur;
            final Runnable closer = new Runnable() {
                @Override public void run() {
                    closeTabKeep(t);                 // закрыть вкладку (она остаётся в истории закрытых)
                    showTabs();
                }
            };
            final FrameLayout box = cardBody(t, current, null, 0, closer);
            box.setContentDescription("Вкладка " + (index + 1) + " из " + total + ": " + tabTitle(t) + ", " + displayUrl(t)
                    + ", профиль " + profileName(t.profile) + (current ? ", текущая" : "") + ". Двойное нажатие закрывает");

            // крестика на карточке нет: вкладка закрывается смахиванием или пунктом «Закрыть вкладку» в меню долгого нажатия
            final Runnable menu = new Runnable() { @Override public void run() { showTabMenu(t); } };
            attachDrop(box, t, menu);
            cardGestures(box, new Runnable() {
                @Override public void run() {
                    closeLayer(false);
                    selectTab(t);
                }
            }, new Runnable() {
                @Override public void run() { startItemDrag(box, t, menu); }
            }, closeMode() <= 1 ? closer : null, null, closer);
            return box;
        }

        private View groupCard(final Group g) {
            final List<Tab> gt = tabsOf(g);
            // обложка: вкладка, из которой вышли в последний раз; нет такой: текущая вкладка группы, иначе первая
            int start = 0;
            for (int k = 0; k < gt.size(); k++) if (gt.get(k).id == g.lastTabId) { start = k; break; }
            if (g.lastTabId == 0 || gt.get(start).id != g.lastTabId) {
                for (int k = 0; k < gt.size(); k++) if (gt.get(k) == cur) { start = k; break; }
            }
            final int[] shown = { start };
            boolean current = cur != null && inGroup(cur, g.id);
            FrameLayout outer = new FrameLayout(act);
            final Runnable closer = new Runnable() {
                @Override public void run() {
                    for (Tab x : new ArrayList<Tab>(gt)) closeTabKeep(x);      // закрыть все вкладки группы
                    showTabs();
                }
            };
            final FrameLayout box = cardBody(gt.get(start), current, g, gt.size(), closer);
            fillCard(box, gt.get(start), g, gt.size(), start + 1);
            box.setContentDescription("Группа " + g.name + ", вкладок " + gt.size() + (current ? ", в ней текущая вкладка" : "") + ". Двойное нажатие закрывает группу"
                    + ". Нажатие открывает показанную вкладку, долгое нажатие открывает группу"
                    + (gt.size() > 1 ? ". Смахивание вправо или влево листает вкладки группы" : ""));
            outer.addView(box, new FrameLayout.LayoutParams(-1, -2));
            // долгое нажатие поднимает группу для перетаскивания; если отпустить на месте, откроется сама группа
            final Runnable menu = new Runnable() {
                @Override public void run() {
                    openGroup = g;
                    showTabs();
                }
            };
            attachDrop(box, g, menu);
            IntAction page = gt.size() < 2 ? null : new IntAction() {
                @Override void run(int dir) {
                    int n = gt.size();
                    shown[0] = ((shown[0] + dir) % n + n) % n;       // по кругу
                    Tab t = gt.get(shown[0]);
                    fillCard(box, t, g, n, shown[0] + 1);
                    box.announceForAccessibility("Вкладка " + (shown[0] + 1) + " из " + n + ": " + tabTitle(t));
                    // новый снимок въезжает с той стороны, куда смахнули
                    View inner = box.getChildCount() > 0 ? box.getChildAt(0) : null;
                    if (inner != null) {
                        inner.setTranslationX(dir > 0 ? box.getWidth() * 0.35f : -box.getWidth() * 0.35f);
                        inner.setAlpha(0.2f);
                        inner.animate().translationX(0).alpha(1f).setDuration(160).start();
                    }
                }
            };
            cardGestures(box, new Runnable() {
                @Override public void run() {
                    Tab pick = gt.get(Math.max(0, Math.min(gt.size() - 1, shown[0])));
                    closeLayer(false);
                    selectTab(pick);                 // нажатие открывает вкладку, показанную на обложке
                }
            }, new Runnable() {
                @Override public void run() { startItemDrag(box, g, menu); }
            }, closeMode() <= 1 ? closer : null, page);
            return outer;
        }

        private abstract class IntAction { abstract void run(int v); }

        /**
         * Нажатие, долгое нажатие, двойное нажатие и смахивание вбок.
         * onDouble: двойное нажатие (если задано, одиночное выполняется с небольшой задержкой, чтобы отличить его от двойного).
         * onPage: смахивание вправо или влево; получает +1 (к следующей) или -1 (к предыдущей).
         */
        private void cardGestures(final View box, final Runnable onClick, final Runnable onLong, final Runnable onDouble, final IntAction onPage) {
            cardGestures(box, onClick, onLong, onDouble, onPage, null);
        }

        // swipeClose: смахивание карточки влево или вправо закрывает её (для вкладок; у групп смахивание листает вкладки группы)
        private void cardGestures(final View box, final Runnable onClick, final Runnable onLong, final Runnable onDouble, final IntAction onPage, final Runnable swipeClose) {
            final float slop = ViewConfiguration.get(act).getScaledTouchSlop();
            final float flingV = ViewConfiguration.get(act).getScaledMinimumFlingVelocity() * 6f;
            final long dtTimeout = Math.min(ViewConfiguration.getDoubleTapTimeout(), 280);
            box.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { onClick.run(); }
            });
            box.setOnTouchListener(new View.OnTouchListener() {
                private float downX, downY;
                private boolean side, longFired, tapPending;
                private long lastUp;
                private android.view.VelocityTracker vt;
                private final Runnable longRun = new Runnable() {
                    @Override public void run() {
                        longFired = true;
                        box.setPressed(false);
                        if (onLong != null) onLong.run();
                    }
                };
                private final Runnable clickRun = new Runnable() {
                    @Override public void run() {
                        tapPending = false;
                        box.performClick();
                    }
                };
                private void recycle() {
                    if (vt != null) { vt.recycle(); vt = null; }
                }
                @Override public boolean onTouch(View v, MotionEvent e) {
                    if (vt == null) vt = android.view.VelocityTracker.obtain();
                    vt.addMovement(e);
                    switch (e.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            downX = e.getRawX();
                            downY = e.getRawY();
                            side = false;
                            longFired = false;
                            if (onLong != null) v.postDelayed(longRun, ViewConfiguration.getLongPressTimeout());
                            return true;
                        case MotionEvent.ACTION_MOVE: {
                            float dx = e.getRawX() - downX;
                            float dy = e.getRawY() - downY;
                            if (Math.abs(dx) > slop || Math.abs(dy) > slop) v.removeCallbacks(longRun);
                            if (longFired) return true;
                            if ((onPage != null || swipeClose != null) && !side && Math.abs(dx) > slop && Math.abs(dx) > Math.abs(dy)) {
                                side = true;
                                v.getParent().requestDisallowInterceptTouchEvent(true);
                            }
                            if (side && onPage == null) {         // смахивание вкладки: карточка идёт за пальцем и выцветает
                                v.setTranslationX(dx);
                                v.setAlpha(1f - 0.75f * Math.min(1f, Math.abs(dx) / (v.getWidth() * 0.9f)));
                            }
                            return true;
                        }
                        case MotionEvent.ACTION_UP: {
                            v.removeCallbacks(longRun);
                            if (longFired) { recycle(); return true; }
                            float dx = e.getRawX() - downX;
                            float dy = e.getRawY() - downY;
                            if (side) {
                                vt.computeCurrentVelocity(1000);
                                boolean far = Math.abs(dx) > v.getWidth() * 0.18f;
                                boolean fast = Math.abs(vt.getXVelocity()) > flingV;
                                recycle();
                                if (onPage == null) {         // смахивание вкладки: закрыть, если увели далеко или смахнули быстро, иначе вернуть на место
                                    if (Math.abs(dx) > v.getWidth() * 0.35f || (fast && Math.abs(dx) > v.getWidth() * 0.12f)) {
                                        float dir = dx < 0 ? -1f : 1f;
                                        v.animate().translationX(dir * v.getWidth()).alpha(0f).setDuration(140).withEndAction(swipeClose);
                                    } else {
                                        v.animate().translationX(0f).alpha(1f).setDuration(120).start();
                                    }
                                    return true;
                                }
                                if (far || fast) onPage.run(dx < 0 ? 1 : -1);      // влево: следующая вкладка, вправо: предыдущая
                                return true;
                            }
                            recycle();
                            if (Math.abs(dx) > slop * 3 || Math.abs(dy) > slop * 3) return true;     // это не нажатие
                            if (onDouble == null) {
                                v.performClick();
                            } else {
                                long now = e.getEventTime();
                                if (tapPending && now - lastUp <= dtTimeout) {
                                    v.removeCallbacks(clickRun);
                                    tapPending = false;
                                    onDouble.run();
                                } else {
                                    tapPending = true;
                                    lastUp = now;
                                    v.postDelayed(clickRun, dtTimeout);
                                }
                            }
                            return true;
                        }
                        case MotionEvent.ACTION_CANCEL:
                            v.removeCallbacks(longRun);
                            recycle();
                            if (side && onPage == null) v.animate().translationX(0f).alpha(1f).setDuration(120).start();
                            return true;
                        default:
                            return true;
                    }
                }
            });
        }

        // ------------------------------------------------------------ перетаскивание: группы и обложка группы

        /** Долгое нажатие поднимает карточку. Если отпустить её на ней же, откроется меню. */
        private void startItemDrag(View v, Object item, Runnable menu) {
            dragItem = item;
            boolean ok = false;
            try {
                v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                ok = v.startDragAndDrop(ClipData.newPlainText("item", "item"), liftShadow(v), item, 0);
            } catch (Throwable ignored) { }
            if (!ok) {
                dragItem = null;
                menu.run();
            }
        }

        // середина карточки-цели: яркая заливка, рамка и плашка с подписью, куда упадёт перетаскиваемое (в группу или в новую группу)
        private android.graphics.drawable.Drawable dropHint(final boolean group) {
            final String label = group ? "В группу" : "Новая группа";
            final android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            return new android.graphics.drawable.Drawable() {
                @Override public void draw(android.graphics.Canvas c) {
                    android.graphics.Rect b = getBounds();
                    float inset = dp(3);
                    android.graphics.RectF area = new android.graphics.RectF(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset);
                    float rad = dp(12);
                    p.setStyle(android.graphics.Paint.Style.FILL);
                    p.setColor(0x884FC3F7);
                    c.drawRoundRect(area, rad, rad, p);
                    p.setStyle(android.graphics.Paint.Style.STROKE);
                    p.setStrokeWidth(dp(5));
                    p.setColor(C_ACCENT);
                    c.drawRoundRect(area, rad, rad, p);
                    p.setStyle(android.graphics.Paint.Style.FILL);
                    p.setTextSize(dp(15));
                    p.setFakeBoldText(true);
                    float tw = p.measureText(label);
                    float pw = Math.min(area.width() - dp(8), tw + dp(30));
                    float ph = dp(38);
                    float cx = b.exactCenterX();
                    float cy = b.exactCenterY();
                    android.graphics.RectF pill = new android.graphics.RectF(cx - pw / 2, cy - ph / 2, cx + pw / 2, cy + ph / 2);
                    p.setColor(0xF2101820);
                    c.drawRoundRect(pill, ph / 2, ph / 2, p);
                    p.setStyle(android.graphics.Paint.Style.STROKE);
                    p.setStrokeWidth(dp(2));
                    p.setColor(C_ACCENT);
                    c.drawRoundRect(pill, ph / 2, ph / 2, p);
                    p.setStyle(android.graphics.Paint.Style.FILL);
                    p.setColor(0xFFFFFFFF);
                    p.setTextAlign(android.graphics.Paint.Align.CENTER);
                    c.drawText(label, cx, cy + dp(5), p);
                }
                @Override public void setAlpha(int a) { }
                @Override public void setColorFilter(android.graphics.ColorFilter f) { }
                @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
            };
        }

        // тень перетаскиваемой карточки: уменьшенная, полупрозрачная и выше пальца, чтобы не закрывать цель под пальцем
        private View.DragShadowBuilder liftShadow(final View v) {
            final float k = 0.62f;
            return new View.DragShadowBuilder(v) {
                @Override public void onProvideShadowMetrics(android.graphics.Point size, android.graphics.Point touch) {
                    size.set(Math.max(1, Math.round(v.getWidth() * k)), Math.max(1, Math.round(v.getHeight() * k)));
                    touch.set(size.x / 2, size.y + dp(28));
                }
                @Override public void onDrawShadow(android.graphics.Canvas c) {
                    c.saveLayerAlpha(new android.graphics.RectF(0, 0, Math.round(v.getWidth() * k), Math.round(v.getHeight() * k)), 190, android.graphics.Canvas.ALL_SAVE_FLAG);
                    c.scale(k, k);
                    v.draw(c);
                    c.restore();
                }
            };
        }

        private GradientDrawable dropHint() { return round(0x334FC3F7, 12, C_ACCENT, 4); }

        /** Подсветка вставки у левого/правого края карточки: «встанет сюда». */
        private GradientDrawable edgeHint(boolean left) {
            GradientDrawable g = new GradientDrawable(left ? GradientDrawable.Orientation.LEFT_RIGHT : GradientDrawable.Orientation.RIGHT_LEFT,
                    new int[] { 0xCC4FC3F7, 0x004FC3F7 });
            g.setCornerRadius(dp(12));
            return g;
        }

        /** Карточка уровня, принимающая перетаскиваемое: события разбирает один слушатель сетки, чтобы сетку можно было перерисовать на лету. */
        private final class DropCard {
            final FrameLayout box;
            final Object item;
            final Runnable menu;

            DropCard(FrameLayout box, Object item, Runnable menu) {
                this.box = box;
                this.item = item;
                this.menu = menu;
            }
        }

        private final List<DropCard> dropCards = new ArrayList<DropCard>();
        private LinearLayout dragGrid;
        private boolean dropHandled;
        private Group dragStartGroup;
        private final Runnable upHover = new Runnable() {
            @Override public void run() {
                if (closed || openGroup == null) return;
                dragLevelUp();
                if (openGroup != null) h.postDelayed(this, 900);      // пока держат над значком, поднимаемся дальше
            }
        };

        private Object downTarget;
        private final Runnable downHover = new Runnable() {
            @Override public void run() {
                Object t = downTarget;
                downTarget = null;
                if (closed || !(t instanceof Group)) return;
                dragLevelDown((Group) t);
            }
        };

        /** Положение вида внутри предка (без учёта прокрутки предка: сетка сама лежит в прокрутке). */
        private float[] relPos(View v, View ancestor) {
            float x = 0, y = 0;
            View c = v;
            for (int i = 0; c != null && c != ancestor && i < 20; i++) {
                x += c.getLeft() + c.getTranslationX();
                y += c.getTop() + c.getTranslationY();
                android.view.ViewParent p = c.getParent();
                c = p instanceof View ? (View) p : null;
            }
            return new float[] { x, y };
        }

        private DropCard cardAt(float gx, float gy) {
            if (dragGrid == null) return null;
            if (tabScroll != null) gy += tabScroll.getScrollY();       // координаты поля -> координаты сетки внутри прокрутки
            for (DropCard c : dropCards) {
                if (c.box.getParent() == null) continue;
                float[] p = relPos(c.box, dragGrid);
                if (gx >= p[0] && gx <= p[0] + c.box.getWidth() && gy >= p[1] && gy <= p[1] + c.box.getHeight()) return c;
            }
            return null;
        }

        /** -1: левый край (поставить перед), 1: правый (после), 0: середина (в группу). */
        private int zoneOf(DropCard c, float gx) {
            float w = c.box.getWidth();
            if (w <= 0) return 0;
            float f = (gx - relPos(c.box, dragGrid)[0]) / w;
            return f < 0.28f ? -1 : (f > 0.72f ? 1 : 0);
        }

        private void clearHints() {
            for (DropCard c : dropCards) c.box.setForeground(null);
        }

        private void attachDrop(final FrameLayout box, final Object item, final Runnable menu) {
            dropCards.add(new DropCard(box, item, menu));
        }

        /** Один слушатель на всю сетку: карточки определяются по координатам, поэтому при смене уровня во время перетаскивания всё продолжает работать. */
        private void installGridDrag(final ViewGroup grid) {
            grid.setOnDragListener(new View.OnDragListener() {
                @Override public boolean onDrag(View v, DragEvent e) {
                    Object d = e.getLocalState();
                    switch (e.getAction()) {
                        case DragEvent.ACTION_DRAG_STARTED:
                            if (d == null) return false;
                            dropHandled = false;
                            dragStartGroup = openGroup;
                            for (DropCard c : dropCards) if (c.item == d) c.box.setAlpha(0.35f);
                            return true;
                        case DragEvent.ACTION_DRAG_ENTERED:
                        case DragEvent.ACTION_DRAG_LOCATION: {
                            clearHints();
                            DropCard c = cardAt(e.getX(), e.getY());
                            Object want = null;
                            if (c != null && c.item != d) {
                                int z = zoneOf(c, e.getX());
                                c.box.setForeground(z == 0 ? dropHint(c.item instanceof Group) : edgeHint(z < 0));
                                if (z == 0 && c.item instanceof Group) {
                                    Group tg = (Group) c.item;
                                    boolean bad = d instanceof Group && (tg == d || groupInside(tg, (Group) d));
                                    if (!bad) want = tg;
                                }
                            }
                            if (want != downTarget) {       // держат над серединой группы: через паузу откроем её, не прерывая перетаскивания
                                h.removeCallbacks(downHover);
                                downTarget = want;
                                if (want != null) h.postDelayed(downHover, 650);
                            }
                            if (e.getAction() == DragEvent.ACTION_DRAG_LOCATION) dragAutoScroll(grid, e);
                            return true;
                        }
                        case DragEvent.ACTION_DRAG_EXITED:
                            clearHints();
                            h.removeCallbacks(downHover);
                            downTarget = null;
                            return true;
                        case DragEvent.ACTION_DROP: {
                            clearHints();
                            h.removeCallbacks(downHover);
                            downTarget = null;
                            final Object dropped = d;
                            final DropCard c = cardAt(e.getX(), e.getY());
                            final int zone = c == null ? 0 : zoneOf(c, e.getX());
                            dropHandled = true;
                            h.post(new Runnable() {
                                @Override public void run() {
                                    if (c != null) handleDrop(dropped, c.item, zone, c.menu);
                                    else moveToLevelEnd(dropped, openGroup == null ? 0 : openGroup.id);      // пустое место: в конец этого уровня
                                }
                            });
                            return true;
                        }
                        case DragEvent.ACTION_DRAG_ENDED: {
                            h.removeCallbacks(upHover);
                            h.removeCallbacks(downHover);
                            downTarget = null;
                            clearHints();
                            for (DropCard c : dropCards) c.box.setAlpha(1f);
                            stopDragScroll();
                            dragItem = null;
                            if (!dropHandled && openGroup != dragStartGroup) {
                                // отпустили мимо: возвращаемся на уровень, откуда начали
                                openGroup = dragStartGroup != null && groups.contains(dragStartGroup) ? dragStartGroup : null;
                                h.post(new Runnable() { @Override public void run() { if (!closed && tabsPanel) showTabs(); } });
                            }
                            return true;
                        }
                        default:
                            return true;
                    }
                }
            });
        }

        // ------------------------------------------------------------ главная кнопка принимает перетаскиваемое: на уровень выше

        private void hubHot(boolean hot) {
            if (hub == null) return;
            hub.animate().cancel();
            hub.animate().scaleX(hot ? 1.2f : 1f).scaleY(hot ? 1.2f : 1f).alpha(hot ? 1f : HUB_ALPHA).setDuration(120).start();
            if (hot) { try { hub.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK); } catch (Throwable ignored) { } }
        }

        /**
         * Карточку, которую тянут по панели вкладок, можно положить на главную кнопку: она выходит из открытой группы на уровень выше
         * и встаёт сразу за группой. Подержать карточку над кнопкой: панель переходит на уровень выше, а перетаскивание продолжается
         * (так можно подняться на несколько уровней и положить карточку там). Группу кнопка не расформировывает.
         */
        private void installHubDrop() {
            hub.setOnDragListener(new View.OnDragListener() {
                @Override public boolean onDrag(View v, DragEvent e) {
                    Object d = e.getLocalState();
                    switch (e.getAction()) {
                        case DragEvent.ACTION_DRAG_STARTED:
                            return tabsPanel && (d instanceof Tab || d instanceof Group);
                        case DragEvent.ACTION_DRAG_ENTERED:
                            hubHot(true);
                            h.removeCallbacks(upHover);
                            if (openGroup != null) h.postDelayed(upHover, 600);
                            return true;
                        case DragEvent.ACTION_DRAG_EXITED:
                            hubHot(false);
                            h.removeCallbacks(upHover);
                            return true;
                        case DragEvent.ACTION_DROP: {
                            h.removeCallbacks(upHover);
                            dropHandled = true;
                            final Object dropped = d;
                            h.post(new Runnable() { @Override public void run() { dropUp(dropped); } });
                            return true;
                        }
                        case DragEvent.ACTION_DRAG_ENDED:
                            h.removeCallbacks(upHover);
                            hubHot(false);
                            return true;
                        default:
                            return true;
                    }
                }
            });
        }

        /** Во время перетаскивания перейти на уровень выше: сетка перерисовывается на месте, перетаскивание не прерывается. */
        private void dragLevelUp() {
            if (openGroup == null || dragGrid == null || !dragGrid.isAttachedToWindow()) return;
            openGroup = groupById(openGroup.parent);
            panelGroup = openGroup;
            fillGrid(dragGrid, openGroup);
            for (DropCard c : dropCards) if (c.item == dragItem) c.box.setAlpha(0.35f);
            if (tabScroll != null) tabScroll.scrollTo(0, 0);
            updateHubRings();
            try { dragGrid.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK); } catch (Throwable ignored) { }
            dragGrid.announceForAccessibility(openGroup == null ? "Верхний уровень" : "Группа " + openGroup.name);
        }

        /** Во время перетаскивания войти в группу: сетка перерисовывается на месте, перетаскивание не прерывается, карточку можно положить внутри. */
        private void dragLevelDown(Group g) {
            if (g == null || dragGrid == null || !dragGrid.isAttachedToWindow() || !groups.contains(g)) return;
            openGroup = g;
            panelGroup = g;
            clearHints();
            fillGrid(dragGrid, g);
            for (DropCard c : dropCards) if (c.item == dragItem) c.box.setAlpha(0.35f);
            if (tabScroll != null) tabScroll.scrollTo(0, 0);
            updateHubRings();
            try { dragGrid.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK); } catch (Throwable ignored) { }
            dragGrid.announceForAccessibility("Группа " + g.name);
        }

        /** Отпустили на главной кнопке: вкладка или группа выходит из показанной группы на уровень выше и встаёт сразу за ней. */
        private void dropUp(Object d) {
            Group og = openGroup;
            if (og != null) {
                if (d instanceof Tab) {
                    Tab dt = (Tab) d;
                    Tab anchor = lastOfGroup(og.id, dt);
                    dt.group = og.parent;
                    if (anchor != null) moveAfter(dt, anchor);
                } else if (d instanceof Group) {
                    Group dg = (Group) d;
                    if (dg != og && !groupInside(og, dg)) {
                        List<Tab> moving = tabsOf(dg);
                        Tab anchor = lastOfGroup(og.id, moving);
                        dg.parent = og.parent;
                        if (anchor != null) moveBlockAfter(moving, anchor);
                    }
                }
            }
            finishDrop();
        }

        /** Поставить вкладку или группу в конец уровня level (0: верхний). */
        private void moveToLevelEnd(Object d, int level) {
            if (d instanceof Tab) {
                Tab dt = (Tab) d;
                Tab anchor;
                if (level == 0) {
                    anchor = null;
                    for (Tab t : tabs) if (t != dt) anchor = t;
                } else {
                    anchor = lastOfGroup(level, dt);
                }
                dt.group = level;
                if (anchor != null) moveAfter(dt, anchor);
            } else if (d instanceof Group) {
                Group dg = (Group) d;
                Group lg = groupById(level);
                if (dg.id == level || (lg != null && groupInside(lg, dg))) { finishDrop(); return; }
                List<Tab> moving = tabsOf(dg);
                Tab anchor;
                if (level == 0) {
                    anchor = null;
                    for (Tab t : tabs) if (!moving.contains(t)) anchor = t;
                } else {
                    anchor = lastOfGroup(level, moving);
                }
                dg.parent = level;
                if (anchor != null) moveBlockAfter(moving, anchor);
            }
            finishDrop();
        }

        private final Runnable dragScroller = new Runnable() {
            @Override public void run() {
                if (dragScrollDir == 0 || tabScroll == null || closed) return;
                tabScroll.scrollBy(0, dragScrollDir * dp(14));
                h.postDelayed(this, 16);
            }
        };

        private void dragAutoScroll(View card, DragEvent e) {
            if (tabScroll == null) return;
            int[] a = new int[2];
            int[] s = new int[2];
            card.getLocationOnScreen(a);
            tabScroll.getLocationOnScreen(s);
            float y = a[1] + e.getY();
            int dir = 0;
            if (y < s[1] + dp(90)) dir = -1;
            else if (y > s[1] + tabScroll.getHeight() - dp(90)) dir = 1;
            if (dir != dragScrollDir) {
                dragScrollDir = dir;
                h.removeCallbacks(dragScroller);
                if (dir != 0) h.post(dragScroller);
            }
        }

        private void stopDragScroll() {
            dragScrollDir = 0;
            h.removeCallbacks(dragScroller);
        }

        /** Вкладки каждой группы идут подряд на месте своей первой вкладки — так их и рисует панель. */
        private void compactGroups() {
            cleanGroups();
            List<Tab> out = new ArrayList<Tab>();
            Set<Integer> done = new HashSet<Integer>();
            for (Tab t : tabs) {
                Object it = childAt(t, 0);
                if (it instanceof Tab) out.add((Tab) it);
                else if (it instanceof Group) appendGroup((Group) it, out, done);
            }
            for (Tab t : tabs) if (!out.contains(t)) out.add(t);      // на случай вкладки с непонятной цепочкой групп
            tabs.clear();
            tabs.addAll(out);
        }

        /** Вкладки группы подряд, вложенные группы тоже подряд, каждая на месте своей первой вкладки. */
        private void appendGroup(Group g, List<Tab> out, Set<Integer> done) {
            if (!done.add(Integer.valueOf(g.id))) return;
            for (Tab t : tabs) {
                Object it = childAt(t, g.id);
                if (it instanceof Tab) { if (!out.contains(it)) out.add((Tab) it); }
                else if (it instanceof Group) appendGroup((Group) it, out, done);
            }
        }

        private List<Tab> unitTabs(Object o) {
            if (o instanceof Group) return tabsOf((Group) o);
            List<Tab> l = new ArrayList<Tab>();
            if (o instanceof Tab) l.add((Tab) o);
            return l;
        }

        /** Переставить вкладку или группу целиком перед/после другой вкладки или группы. */
        private void moveUnit(Object d, Object target, boolean after) {
            List<Tab> moving = unitTabs(d);
            List<Tab> tt = unitTabs(target);
            if (moving.isEmpty() || tt.isEmpty()) return;
            tabs.removeAll(moving);
            int idx = after ? tabs.indexOf(tt.get(tt.size() - 1)) + 1 : tabs.indexOf(tt.get(0));
            if (idx < 0) idx = tabs.size();
            tabs.addAll(idx, moving);
        }

        private Tab lastOfGroup(int gid, Tab exclude) {
            List<Tab> ex = new ArrayList<Tab>();
            if (exclude != null) ex.add(exclude);
            return lastOfGroup(gid, ex);
        }

        /** Последняя вкладка группы (с вложенными группами), кроме перечисленных. */
        private Tab lastOfGroup(int gid, List<Tab> exclude) {
            Tab last = null;
            for (Tab t : tabs) if (inGroup(t, gid) && !exclude.contains(t)) last = t;
            return last;
        }

        /** Поставить блок вкладок сразу после вкладки anchor, порядок внутри блока сохраняется. */
        private void moveBlockAfter(List<Tab> block, Tab anchor) {
            tabs.removeAll(block);
            int i = tabs.indexOf(anchor);
            tabs.addAll(i < 0 ? tabs.size() : i + 1, block);
        }

        private void moveAfter(Tab t, Tab anchor) {
            tabs.remove(t);
            int i = tabs.indexOf(anchor);
            tabs.add(i < 0 ? tabs.size() : i + 1, t);
        }

        private void finishDrop() {
            dragItem = null;
            cleanGroups();
            saveTabs();
            showTabs();
        }

        /**
         * Бросили [d] на [target] (на любом уровне: в общем списке или в открытой группе). У левого и правого края карточки:
         * вкладка или группа встаёт рядом. В середине: вкладка на вкладку создаёт группу (на этом же уровне), вкладка на группу
         * добавляется в неё, группа на вкладку забирает её к себе, группа на группу вкладывается в неё (на любую глубину,
         * но не в саму себя и не в свою вложенную). Обложкой группы становится вкладка, показанная на её карточке.
         */
        private void handleDrop(Object d, Object target, int zone, Runnable menu) {
            if (closed || d == null) return;
            if (d == target) { menu.run(); return; }
            final int level = openGroup == null ? 0 : openGroup.id;
            if (zone != 0) {            // край карточки: поменять местами / переставить вкладку или группу целиком
                // уровень цели: перетаскивание могло начаться на другом уровне (карточку внесли в открытую на лету группу)
                int tl = target instanceof Tab ? ((Tab) target).group : ((Group) target).parent;
                if (d instanceof Tab) {
                    ((Tab) d).group = tl;
                } else if (d instanceof Group) {
                    Group dgE = (Group) d;
                    Group lgE = groupById(tl);
                    if (dgE.id == tl || (lgE != null && groupInside(lgE, dgE))) { finishDrop(); return; }
                    dgE.parent = tl;
                }
                compactGroups();
                moveUnit(d, target, zone < 0);       // порядок на панели обратный: левый край карточки в списке значит «после»
                finishDrop();
                return;
            }
            if (d instanceof Tab) {
                Tab dt = (Tab) d;
                if (target instanceof Tab) {
                    Tab tt = (Tab) target;
                    Group g = newGroup(level);
                    tt.group = g.id;
                    Tab anchor = lastOfGroup(g.id, dt);
                    dt.group = g.id;
                    if (anchor != null) moveAfter(dt, anchor);
                    openGroup = g;          // группа открывается, вкладка лежит в её конце: оттуда её можно перетащить на нужное место
                } else if (target instanceof Group) {
                    Group g = (Group) target;
                    Tab anchor = lastOfGroup(g.id, dt);
                    dt.group = g.id;
                    if (anchor != null) moveAfter(dt, anchor);
                    openGroup = g;
                }
            } else if (d instanceof Group) {
                Group dg = (Group) d;
                if (target instanceof Tab) {
                    Tab tt = (Tab) target;
                    Tab anchor = lastOfGroup(dg.id, tt);
                    tt.group = dg.id;
                    if (anchor != null) moveAfter(tt, anchor);
                    openGroup = dg;
                } else if (target instanceof Group) {
                    Group tg = (Group) target;
                    if (tg == dg || groupInside(tg, dg)) return;
                    List<Tab> moving = tabsOf(dg);
                    Tab anchor = lastOfGroup(tg.id, moving);
                    dg.parent = tg.id;
                    if (anchor != null) moveBlockAfter(moving, anchor);
                    openGroup = tg;
                }
            }
            panelGroup = openGroup;
            finishDrop();
        }

        /** Долгое нажатие на вкладку: группы и закрытие. */
        private void showTabMenu(final Tab t) {
            List<GridItem> items = new ArrayList<GridItem>();
            if (t.group != 0) {
                addG(items, "ungroup", "↩", "Убрать из группы", new Runnable() { @Override public void run() {
                    Group og0 = groupById(t.group);
                    if (og0 != null) {      // вынуть на уровень выше и поставить сразу после группы
                        Tab anchor = lastOfGroup(og0.id, t);
                        t.group = og0.parent;
                        if (anchor != null) moveAfter(t, anchor);
                    } else {
                        t.group = 0;
                    }
                    cleanGroups();
                    saveTabs();
                    showTabs();
                } });
            }
            if (t.group != 0 && groupById(t.group) != null) {
                final Group ig = groupById(t.group);
                addG(items, "groupicon", ig.icon != null && ig.icon.length() > 0 ? ig.icon : "🏷", "Значок группы", new Runnable() { @Override public void run() {
                    showGroupIconPicker(ig);
                } });
            }
            addG(items, "sketch", "✎", "Нарисовать эскиз на снимке", new Runnable() { @Override public void run() {
                startSketch(t, new Runnable() { @Override public void run() {
                    savedScrollAt = SystemClock.uptimeMillis();      // рисование долгое: прокрутка панели должна вернуться на место
                    showTabs();
                } });
            } });
            addG(items, "badges", "◐", "Значки на карточках: " + BADGE_NAMES[badgeStyle()] + ". Нажмите, чтобы сменить", new Runnable() { @Override public void run() {
                int n = (badgeStyle() + 1) % BADGE_NAMES.length;
                sp.edit().putInt("badge_style", n).apply();
                toast("Значки: " + BADGE_NAMES[n]);
                showTabs();
            } });
            loadClosed();
            addG(items, "closed", "🕘", "Закрытые вкладки: " + closedList.size(), new Runnable() { @Override public void run() { showClosed(); } });
            if (t.wv != null && t != cur) {
                addG(items, "unload", "⏏", "Выгрузить из памяти", new Runnable() { @Override public void run() {
                    unloadTab(t);
                    showTabs();
                } });
            }
            addG(items, "share", "↗", "Поделиться ссылкой", new Runnable() { @Override public void run() {
                String u = t.url == null ? "" : t.url;
                if (!(u.startsWith("http://") || u.startsWith("https://"))) { toast("У этой вкладки нет ссылки"); showTabs(); return; }
                Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, u).putExtra(Intent.EXTRA_SUBJECT, tabTitle(t));
                try { act.startActivity(Intent.createChooser(send, "Поделиться ссылкой").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
                catch (Throwable ignored) { }
                showTabs();
            } });
            addG(items, "close", "✕", "Закрыть вкладку", new Runnable() { @Override public void run() {
                closeTabKeep(t);
                showTabs();
            } });
            showIconGrid("tab", displayUrl(t), items, true);
        }

        /** Долгое нажатие на группу. */
        private void showGroupMenu(final Group g) {
            List<View> icons = new ArrayList<View>();
            List<String> labels = new ArrayList<String>();
            List<Runnable> actions = new ArrayList<Runnable>();
            add(icons, labels, actions, "✎", "Переименовать группу", new Runnable() { @Override public void run() {
                showPrompt("Название группы", null, g.name, new PromptDone() {
                    @Override public void done(String value) {
                        if (value != null && value.trim().length() > 0) g.name = value.trim();
                        saveTabs();
                        showTabs();
                    }
                });
            } });
            add(icons, labels, actions, "⊟", "Разгруппировать", new Runnable() { @Override public void run() {
                dissolve(g);
                cleanGroups();
                saveTabs();
                showTabs();
            } });
            add(icons, labels, actions, "✕", "Закрыть всю группу", new Runnable() { @Override public void run() {
                for (Tab x : tabsOf(g)) closeTabKeep(x);
                showTabs();
            } });
            add(icons, labels, actions, g.icon != null && g.icon.length() > 0 ? g.icon : "🏷", "Значок группы", new Runnable() { @Override public void run() {
                showGroupIconPicker(g);
            } });
            showList(g.name, icons, labels, actions);
        }

        private final String[] GROUP_ICONS = {
            "📰", "🎬", "🎵", "📚", "💼", "🛒", "💻", "🎮", "🏠", "✈️", "💰", "❤️",
            "🍳", "🗺️", "💬", "🔧", "🤖", "📷", "⭐", "🔬", "🎓", "⚽", "🚗", "🌍"
        };
        private final String[] GROUP_ICON_NAMES = {
            "Новости", "Видео", "Музыка", "Чтение и книги", "Работа", "Покупки", "Программирование", "Игры", "Дом", "Путешествия", "Финансы", "Здоровье",
            "Еда", "Карты", "Общение", "Инструменты", "ИИ", "Фото", "Избранное", "Наука", "Учёба", "Спорт", "Транспорт", "Мир"
        };

        /** Каталог для поиска новых значков: эмодзи|название (название только для экранного диктора). */
        private final String[] ICON_CATALOG = {
            "🎧|Аудио", "🎙️|Подкасты", "📺|Телевидение", "🎞️|Кино", "🎭|Театр", "🎨|Искусство", "📝|Заметки", "📋|Списки",
            "📅|Планы", "⏰|Время", "📧|Почта", "📞|Звонки", "🌐|Сайты", "🔒|Безопасность", "🔑|Доступ", "⚙️|Настройки",
            "🧩|Расширения", "📱|Телефон", "🖥️|Компьютер", "⌨️|Клавиатура", "🕹️|Приставки", "🧠|Разум", "💡|Идеи", "📈|Рынки",
            "🏦|Банки", "💳|Платежи", "🧾|Счета", "🏥|Врачи", "💊|Лекарства", "🏃|Бег", "🧘|Йога", "🥗|Питание",
            "☕|Кофе", "🍕|Рестораны", "🛍️|Магазины", "🎁|Подарки", "👗|Одежда", "🏡|Недвижимость", "🛠️|Ремонт", "🌱|Сад",
            "🐾|Животные", "👶|Дети", "👪|Семья", "🎂|Праздники", "⛪|Религия", "⚖️|Право", "🏛️|Власть", "🪖|Война",
            "🌦️|Погода", "🚆|Поезда", "🚌|Автобусы", "🛫|Авиа", "🏨|Отели", "🏖️|Отдых", "⛰️|Горы", "🚲|Велосипед",
            "🏋️|Тренировки", "🎣|Рыбалка", "🔭|Космос", "🧪|Химия", "🧬|Биология", "📐|Математика", "🗣️|Языки", "🔤|Слова",
            "📓|Дневник", "🎼|Ноты", "🎸|Гитара", "🎤|Вокал", "📻|Радио", "🧰|Мастерская", "📦|Посылки", "🔖|Закладки",
            "📌|Закреплено", "🔥|Горячее", "🌙|Ночь", "☀️|День", "💎|Ценное"
        };

        /** Данные контура (path d из SVG): M L H V C S Q T Z, большие и малые буквы; дуги не поддерживаются (null). */
        private Path parsePathData(String d) {
            if (d == null || !d.matches("[MmLlHhVvCcSsQqTtZz0-9eE+\\-., \\t\\r\\n]+")) return null;
            try {
                List<String> tk = new ArrayList<String>();
                Matcher m = Pattern.compile("[MmLlHhVvCcSsQqTtZz]|[-+]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][-+]?\\d+)?").matcher(d);
                while (m.find()) tk.add(m.group());
                Path p = new Path();
                float cx = 0f, cy = 0f, sx = 0f, sy = 0f, lcx = 0f, lcy = 0f;
                char cmd = 0, prev = 0;
                int i = 0, n = tk.size();
                while (i < n) {
                    String t = tk.get(i);
                    if (Character.isLetter(t.charAt(0))) {
                        cmd = t.charAt(0);
                        i++;
                        if (cmd == 'Z' || cmd == 'z') {
                            p.close();
                            cx = sx;
                            cy = sy;
                            prev = 'Z';
                        }
                        continue;
                    }
                    if (cmd == 0 || cmd == 'Z' || cmd == 'z') return null;
                    boolean rel = Character.isLowerCase(cmd);
                    char up = Character.toUpperCase(cmd);
                    int need = up == 'H' || up == 'V' ? 1 : (up == 'L' || up == 'M' || up == 'T' ? 2 : (up == 'Q' || up == 'S' ? 4 : 6));
                    if (i + need > n) return null;
                    float[] a = new float[need];
                    for (int k = 0; k < need; k++) {
                        String x = tk.get(i + k);
                        if (Character.isLetter(x.charAt(0))) return null;
                        a[k] = Float.parseFloat(x);
                    }
                    i += need;
                    float ox = rel ? cx : 0f, oy = rel ? cy : 0f;
                    switch (up) {
                        case 'M':
                            cx = a[0] + ox; cy = a[1] + oy;
                            p.moveTo(cx, cy);
                            sx = cx; sy = cy;
                            cmd = rel ? 'l' : 'L';         // дальнейшие пары после M: линии
                            prev = 'M';
                            break;
                        case 'L':
                            cx = a[0] + ox; cy = a[1] + oy;
                            p.lineTo(cx, cy);
                            prev = 'L';
                            break;
                        case 'H':
                            cx = a[0] + ox;
                            p.lineTo(cx, cy);
                            prev = 'H';
                            break;
                        case 'V':
                            cy = a[0] + oy;
                            p.lineTo(cx, cy);
                            prev = 'V';
                            break;
                        case 'C':
                            p.cubicTo(a[0] + ox, a[1] + oy, a[2] + ox, a[3] + oy, a[4] + ox, a[5] + oy);
                            lcx = a[2] + ox; lcy = a[3] + oy;
                            cx = a[4] + ox; cy = a[5] + oy;
                            prev = 'C';
                            break;
                        case 'S': {
                            float x1 = prev == 'C' || prev == 'S' ? 2f * cx - lcx : cx;
                            float y1 = prev == 'C' || prev == 'S' ? 2f * cy - lcy : cy;
                            p.cubicTo(x1, y1, a[0] + ox, a[1] + oy, a[2] + ox, a[3] + oy);
                            lcx = a[0] + ox; lcy = a[1] + oy;
                            cx = a[2] + ox; cy = a[3] + oy;
                            prev = 'S';
                            break;
                        }
                        case 'Q':
                            p.quadTo(a[0] + ox, a[1] + oy, a[2] + ox, a[3] + oy);
                            lcx = a[0] + ox; lcy = a[1] + oy;
                            cx = a[2] + ox; cy = a[3] + oy;
                            prev = 'Q';
                            break;
                        default: {          // T
                            float x1 = prev == 'Q' || prev == 'T' ? 2f * cx - lcx : cx;
                            float y1 = prev == 'Q' || prev == 'T' ? 2f * cy - lcy : cy;
                            p.quadTo(x1, y1, a[0] + ox, a[1] + oy);
                            lcx = x1; lcy = y1;
                            cx = a[0] + ox; cy = a[1] + oy;
                            prev = 'T';
                            break;
                        }
                    }
                }
                return p;
            } catch (RuntimeException e) {
                return null;
            }
        }

        /** Свой значок из текста: SVG или одна строка path d. Возвращает «p:» и очищенные данные контура, null: не похоже на значок. */
        private String normalizeIconPath(String raw) {
            if (raw == null) return null;
            String t = raw.replace("`", " ");
            StringBuilder ds = new StringBuilder();
            Matcher dm = Pattern.compile("\\sd\\s*=\\s*\"([^\"]+)\"").matcher(" " + t);
            while (dm.find()) ds.append(' ').append(dm.group(1));
            String d = ds.length() > 0 ? ds.toString() : t;
            d = d.replace(',', ' ').replaceAll("\\s+", " ").trim();
            if (d.length() < 5 || d.length() > 3000) return null;
            Path p = parsePathData(d);
            if (p == null) return null;
            RectF b = new RectF();
            p.computeBounds(b, true);
            if (b.width() <= 0f || b.height() <= 0f) return null;
            return "p:" + d;
        }

        private String clipboardIcon() {
            try {
                ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
                ClipData cd = cm == null ? null : cm.getPrimaryClip();
                if (cd == null || cd.getItemCount() == 0) return null;
                CharSequence cs = cd.getItemAt(0).coerceToText(act);
                return cs == null ? null : normalizeIconPath(cs.toString());
            } catch (Throwable e) {
                return null;
            }
        }

        /** Нарисованный значок: контур вписывается в область по центру; белый, с тонкой чёрной каймой читается на любом снимке. */
        private final class PathIconView extends View {
            private final Path path;
            private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint halo = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final RectF bb = new RectF();
            private final boolean withHalo;

            PathIconView(Context c, String d, int color, boolean withHalo) {
                super(c);
                Path p = parsePathData(d);
                path = p == null ? new Path() : p;
                path.setFillType(Path.FillType.EVEN_ODD);
                path.computeBounds(bb, true);
                this.withHalo = withHalo;
                fill.setStyle(Paint.Style.FILL);
                fill.setColor(color);
                halo.setStyle(Paint.Style.FILL_AND_STROKE);
                halo.setStrokeJoin(Paint.Join.ROUND);
                halo.setColor(0xFF000000);
                setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            }

            @Override protected void onDraw(Canvas c) {
                float w = getWidth() - getPaddingLeft() - getPaddingRight();
                float h = getHeight() - getPaddingTop() - getPaddingBottom();
                if (w <= 0f || h <= 0f || bb.width() <= 0f || bb.height() <= 0f) return;
                float s = Math.min(w / bb.width(), h / bb.height()) * 0.92f;
                c.save();
                c.translate(getPaddingLeft() + (w - bb.width() * s) / 2f - bb.left * s, getPaddingTop() + (h - bb.height() * s) / 2f - bb.top * s);
                c.scale(s, s);
                if (withHalo) {
                    halo.setStrokeWidth(Math.max(bb.width(), bb.height()) * 0.07f);
                    c.drawPath(path, halo);
                }
                c.drawPath(path, fill);
                c.restore();
            }
        }

        private List<String> iconList() {
            List<String> l = new ArrayList<String>();
            String raw = sp.getString("group_icon_list", null);
            if (raw == null) {
                for (String e : GROUP_ICONS) l.add(e);
            } else {
                for (String e : raw.split(",")) if (e.length() > 0 && !l.contains(e)) l.add(e);
            }
            return l;
        }

        private void saveIconList(List<String> l) {
            sp.edit().putString("group_icon_list", joinKeys(l)).apply();
        }

        private JSONObject iconUses() {
            try { return new JSONObject(sp.getString("group_icon_uses", "{}")); }
            catch (JSONException e) { return new JSONObject(); }
        }

        private String iconName(String e) {
            for (int i = 0; i < GROUP_ICONS.length; i++) if (GROUP_ICONS[i].equals(e)) return GROUP_ICON_NAMES[i];
            for (String c : ICON_CATALOG) if (c.startsWith(e + "|")) return c.substring(e.length() + 1);
            return "Значок";
        }

        /** Поставить значок группе и запомнить выбор: чаще выбираемые значки в списке идут первыми. */
        private void pickGroupIcon(Group g, String em) {
            try {
                JSONObject u = iconUses();
                u.put(em, u.optInt(em, 0) + 1);
                sp.edit().putString("group_icon_uses", u.toString()).apply();
            } catch (JSONException ignored) { }
            g.icon = em;
            saveGroups();
            showTabs();
        }

        /** Выбор значка темы для группы: только значки, сортировка по частоте выбора; ⚙ скрывает лишние, 🔍 ищет новые. */
        private void showGroupIconPicker(final Group g) {
            sp.edit().remove("grid_order_groupicon").apply();       // порядок всегда автоматический
            final JSONObject uses = iconUses();
            List<String> sorted = iconList();
            java.util.Collections.sort(sorted, new java.util.Comparator<String>() {       // сортировка устойчивая: при равенстве прежний порядок
                @Override public int compare(String x, String y) { return uses.optInt(y, 0) - uses.optInt(x, 0); }
            });
            List<GridItem> items = new ArrayList<GridItem>();
            for (final String em : sorted) {
                addG(items, "gi_" + em, em, iconName(em), new Runnable() { @Override public void run() { pickGroupIcon(g, em); } });
            }
            addG(items, "gi_find", "🔍", "Найти новые значки", new Runnable() { @Override public void run() { showGroupIconFinder(g); } });
            addG(items, "gi_ask", "💬", "Попросить Claude нарисовать значки для этой группы", new Runnable() { @Override public void run() {
                String q = "Нарисуй 4 чёрно-белых значка для группы вкладок «" + g.name + "». Сначала покажи их картинкой, затем под каждым отдельный блок кода "
                        + "с одной строкой path d (холст 24x24, одна простая заливка, только команды M L H V C Q Z заглавными, без дуг). Больше ничего не пиши.";
                newTab("https://claude.ai/new?q=" + Uri.encode(q), cur != null ? cur.profile : 0, null, true, 0);
            } });
            addG(items, "gi_paste", "📋", "Вставить значок из буфера обмена", new Runnable() { @Override public void run() {
                String v = clipboardIcon();
                if (v == null) {
                    toast("⚠");
                    showGroupIconPicker(g);
                    return;
                }
                List<String> l = iconList();
                if (!l.contains(v)) l.add(v);
                saveIconList(l);
                pickGroupIcon(g, v);
            } });
            addG(items, "gi_none", "∅", "Убрать значок", new Runnable() { @Override public void run() {
                g.icon = "";
                saveGroups();
                showTabs();
            } });
            showIconGrid("groupicon", "🏷", items, true);
        }

        /** Поиск новых значков: каталог без уже имеющихся; выбранный добавляется в список. ⌨: вставить свой эмодзи. */
        private void showGroupIconFinder(final Group g) {
            final List<String> have = iconList();
            List<GridItem> items = new ArrayList<GridItem>();
            for (String c : ICON_CATALOG) {
                int bar = c.indexOf('|');
                final String em = c.substring(0, bar);
                if (have.contains(em)) continue;
                addG(items, "gf_" + em, em, c.substring(bar + 1), new Runnable() { @Override public void run() {
                    List<String> l = iconList();
                    if (!l.contains(em)) l.add(em);
                    saveIconList(l);
                    pickGroupIcon(g, em);
                } });
            }
            addG(items, "gf_own", "⌨", "Свой значок: вставьте эмодзи", new Runnable() { @Override public void run() {
                showPrompt("🏷", null, "", new PromptDone() {
                    @Override public void done(String value) {
                        String v = value == null ? "" : value.trim();
                        String pv = normalizeIconPath(v);
                        if (pv != null) v = pv;
                        if (v.length() > 0 && (pv != null || (v.length() <= 16 && v.indexOf(',') < 0))) {
                            List<String> l = iconList();
                            if (!l.contains(v)) l.add(v);
                            saveIconList(l);
                            pickGroupIcon(g, v);
                        } else {
                            showTabs();
                        }
                    }
                });
            } });
            showIconGrid("groupicon_find", "🔍", items, true);
        }
    }

    /** Бросается из потока запроса GM_xmlhttpRequest, когда скрипт вызвал abort(). */
    private static final class InterruptedIOException2 extends IOException {
        InterruptedIOException2() { super("aborted"); }
    }
}
