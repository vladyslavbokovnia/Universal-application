package im.manus.plugins;

import android.Manifest;
import android.accessibilityservice.AccessibilityService;
import android.app.Activity;
import android.app.KeyguardManager;
import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentUris;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.database.Cursor;
import android.hardware.input.InputManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.MediaScannerConnection;
import android.media.PlaybackParams;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.graphics.PixelFormat;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.util.LruCache;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import im.manus.universalhost.Deps;
import im.manus.universalhost.IMainBarProvider;
import im.manus.universalhost.IMainViewProvider;
import im.manus.universalhost.IPlugin;
import im.manus.universalhost.ISettingsProvider;
import im.manus.universalhost.IShareHandler;
import im.manus.universalhost.PanelConfirm;
import im.manus.universalhost.SettingItem;
import im.manus.universalhost.YtAudioQueue;
import im.manus.universalhost.YtPipeline;
import im.manus.universalhost.YtVariants;
import im.manus.universalhost.YtQueueView;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Аудиоплеер и пульт в одном модуле.
 *
 * Свой плеер: песни с устройства (список, удаление), своя медиа-сессия — гарнитура и системные клавиши работают
 * с ним. Пульт: если свой плеер не играет, кнопки геймпада управляют другим играющим плеером (через его
 * медиасессию; нужен доступ к уведомлениям для хоста). Кнопки назначаются на картинке геймпада: нажатие,
 * двойное и долгое. Стик-циферблат: стик отклонён — играет место трека, на которое он указывает, вернул в
 * центр — остаёшься там; какой стик работает циферблатом, включается на картинке геймпада (нажать стик на
 * картинке), нажатие самого правого стика по умолчанию озвучивает процент трека. Shizuku не нужен: кнопки идут
 * через службу специальных возможностей (работает при выключенном экране), стики — через неё на Android 14+,
 * а на более старых (Android 11) — через открытое окно плеера (на e-ink экран можно не гасить).
 *
 * Списки: «Все песни» (без тех, что перенесены в плейлисты), «Послушать позже» и «Избранное». Трек, добавленный в
 * плейлист, из общего списка пропадает; вернуть его можно кнопкой «↩» в плейлисте. Следующий и предыдущий идут по
 * тому списку, с которого начали играть; кнопкой геймпада «Сменить список» можно перейти на следующий список.
 */
public class AudioPlayer implements IPlugin, ISettingsProvider, IMainViewProvider, IMainBarProvider, IShareHandler {

    /** Имя файла настроек, как его называет хост (ModuleStorage.prefsName): всё, кроме латиницы и цифр, он заменяет на «_». */
    private static final String PREFS = "module_" + "Аудиоплеер".replaceAll("[^A-Za-z0-9_.-]", "_");
    /** Прежнее имя файла: модуль писал в него, а настройки с экрана хоста попадали в другой файл. */
    private static final String OLD_PREFS = "module_Аудиоплеер";
    private static final String CHANNEL = "audioplayer";
    private static final int NOTIF_ID = 4101;

    private static final String A_TOGGLE = "im.manus.plugins.audioplayer.TOGGLE";
    private static final String A_NEXT = "im.manus.plugins.audioplayer.NEXT";
    private static final String A_PREV = "im.manus.plugins.audioplayer.PREV";

    /** Действия плеера: id, подпись (кнопки панели плеера; эмодзи в начале подписи рисуется значком). */
    private static final String[][] ACTIONS = {
            {"play_pause", "⏯ Пауза / пуск"},
            {"prev", "⏮ Назад"},
            {"next", "⏭ Вперёд"},
            {"seek_back", "⏪ Назад на шаг"},
            {"seek_fwd", "⏩ Вперёд на шаг"},
            {"seek_step_down", "⏬ Шаг перемотки меньше"},
            {"seek_step_up", "⏫ Шаг перемотки больше"},
            {"vol_down", "🔉 Тише"},
            {"vol_up", "🔊 Громче"},
            {"later", "🕓 Послушать позже"},
            {"fav", "⭐ Избранное"},
            {"pl_switch", "🔀 Сменить список (все / позже / избранное)"},
            {"delete", "🗑 Удалить (нажать дважды)"},
            {"say", "🗣 Название и сколько осталось"},
            {"say_pct", "📊 Сколько процентов трека"},
            {"lock", "🔒 Блок касаний до выключения экрана"},
            {"stop_after", "⏹ Стоп после каждой песни/ролика вкл/выкл"},
            {"auto_delete", "🗑 Автоудаление прослушанного вкл/выкл"},
            {"speed_up", "🐇 Быстрее"},
            {"speed_down", "🐢 Медленнее"},
            {"speed_reset", "1× Обычная скорость"},
            {"reverse", "🔃 Обратный порядок вкл/выкл"},
            {"undelete", "↩ Отменить удаление"},
            {"bookmark", "🔖 Закладка: поставить / перейти"},
            {"yt_like", "👍 Лайк на YouTube"},
            {"yt_sub", "🔔 Подписаться на канал"},
    };

    private static final String PL_LATER = "pl_later";
    private static final String PL_FAV = "pl_fav";

    static class Track {
        long id;
        String title;
        String artist;
        long dur;
        Uri uri;
        /** Путь к файлу из медиатеки (по нему ищется превью .jpg рядом); у песен из «Поделиться» его нет. */
        String path;
        /** Готовое видео (mp4 из папки «Видео»): в списках играет звуком, значок 🎬 и список «Видео» играют картинку. */
        boolean video;
        /** Когда файл попал в медиатеку (DATE_ADDED, секунды): по нему строится порядок списка. */
        long added;
    }

    private Context appCtx;
    private Handler h;
    private AccessibilityService svc;
    private MediaPlayer mp;
    private boolean prepared = false;
    private int failStreak;
    private final List<Track> tracks = new ArrayList<Track>();
    private int cur = -1;
    /** Очередь из плейлиста (индексы в tracks); null: играем общий список (без треков из плейлистов) по порядку. */
    private int[] queue;
    /** С какого списка начали играть: 0 все песни, 1 «Послушать позже», 2 «Избранное». */
    private int listSrc = 0;
    private int resumeTo;
    private MediaSession session;
    private BroadcastReceiver cmdReceiver;
    private PlayerView boundView;
    private ContentObserver mediaObs;
    private volatile boolean scanning;
    private final Runnable reloadR = new Runnable() {
        @Override public void run() {
            if (reloadIfChanged()) refreshUiAll();
        }
    };

    @Override public String getName() { return "Аудиоплеер"; }
    @Override public int getVersion() { return 36; }
    @Override public String getDescription() {
        return "Аудиоплеер и пульт: песни с устройства, управление другим плеером, геймпад, гарнитура, стик-циферблат по треку; "
                + "загрузка звука и видео с переводом по ссылкам YouTube (бывший модуль «YouTube аудио»).";
    }
    @Override public String getIconName() { return "ic_launcher"; }

    /** Общий для всех загрузчиков классов признак «этот экземпляр модуля живой»: после обновления .dex старый мог остаться и перехватывать кнопки гарнитуры. */
    private static final String LIVE_KEY = "manus.audioplayer.live";
    private boolean dead;

    @Override public void init(Context context) {
        try {
            Object prev = System.getProperties().get(LIVE_KEY);
            if (prev != null && prev != this) {
                int pv = 0;
                try { pv = ((Integer) prev.getClass().getMethod("getVersion").invoke(prev)).intValue(); } catch (Throwable t) { }
                if (pv > getVersion()) { dead = true; return; }          // уже работает более новый экземпляр: этот молчит
                try {
                    prev.getClass().getMethod("stop").invoke(prev);      // прежний экземпляр: его сессия, плеер и приёмники сняты
                    hsNote("остановлен прежний экземпляр модуля v" + pv);
                } catch (Throwable t) { }
            }
            System.getProperties().put(LIVE_KEY, this);
        } catch (Throwable t) { }
        dead = false;
        appCtx = context.getApplicationContext();
        h = new Handler(Looper.getMainLooper());
        svc = (context instanceof AccessibilityService) ? (AccessibilityService) context : null;
        h.postDelayed(fbTick, FB_STEP * 1000L);
        if (!remoteAny()) ensureSession();   // свой плеер всегда главный: гарнитура и системные клавиши идут сюда сразу
        loadTracks();
        ensureObserver();
        try {
            YtPipeline.prepare(appCtx);               // перенос настроек бывшего модуля «VOT перевод»
            YtAudioQueue.get(appCtx).tryDrain();      // ссылки, дожидавшиеся сети до перезапуска
        } catch (Throwable t) { }
    }

    @Override public void stop() {
        if (h != null) h.removeCallbacks(fbTick);
        try { if (appCtx != null) YtAudioQueue.get(appCtx).unwatchNet(); } catch (Throwable t) { }
        try { if (System.getProperties().get(LIVE_KEY) == this) System.getProperties().remove(LIVE_KEY); } catch (Throwable t) { }
        try { if (coverPool != null) coverPool.shutdownNow(); } catch (Throwable t) { }
        coverPool = null;
        coverCache.evictAll();
        try {
            if (mediaObs != null && appCtx != null) appCtx.getContentResolver().unregisterContentObserver(mediaObs);
        } catch (Throwable t) { }
        mediaObs = null;
        if (h != null) h.removeCallbacks(reloadR);
        clearPendingDelete();
        rememberPos();
        releaseHeadset();
        abandonFocus();
        unlockTouch();
        try { if (tts != null) { tts.shutdown(); } } catch (Throwable t) { }
        tts = null;
        ttsReady = false;
        boundView = null;
        try {
            if (cmdReceiver != null && appCtx != null) appCtx.unregisterReceiver(cmdReceiver);
        } catch (Throwable t) { }
        cmdReceiver = null;
        try {
            if (session != null) session.release();
        } catch (Throwable t) { }
        session = null;
        try {
            if (mp != null) {
                try { mp.stop(); } catch (Throwable t) { }
                mp.release();
            }
        } catch (Throwable t) { }
        mp = null;
        prepared = false;
        cancelNotif();
    }

    @Override public Object execute(Map<String, ?> data) { return null; }
    @Override public void onAccessibilityEvent(AccessibilityEvent event, AccessibilityService service) { }

    @Override public Bitmap createIcon(int size) {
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
        c.drawArc(new android.graphics.RectF(16, 14, 80, 78), 180, 180, false, p);   // наушники
        c.drawLine(16, 46, 16, 58, p);
        c.drawLine(80, 46, 80, 58, p);
        p.setStyle(android.graphics.Paint.Style.FILL);
        c.drawRoundRect(new android.graphics.RectF(12, 52, 30, 82), 8, 8, p);
        c.drawRoundRect(new android.graphics.RectF(66, 52, 84, 82), 8, 8, p);
        return b;
    }

    private SharedPreferences prefs() {
        Context c = appCtx;
        if (c == null) return null;
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        movePrefs(c, p);
        return p;
    }

    private static boolean prefsMoved;

    /** Фон кнопки: плотный в центре, к краям плавно исчезает (эллиптический градиент). */
    private static class FadeBg extends android.graphics.drawable.Drawable {
        private final android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final int color;

        FadeBg(int color) { this.color = color; }

        @Override protected void onBoundsChange(android.graphics.Rect b) {
            if (b.width() <= 0 || b.height() <= 0) return;
            android.graphics.RadialGradient g = new android.graphics.RadialGradient(0f, 0f, 1f,
                    new int[]{color, color, color & 0x00FFFFFF}, new float[]{0f, 0.6f, 1f}, android.graphics.Shader.TileMode.CLAMP);
            android.graphics.Matrix m = new android.graphics.Matrix();
            m.setScale(b.width() / 2f, b.height() / 2f);
            m.postTranslate(b.exactCenterX(), b.exactCenterY());
            g.setLocalMatrix(m);
            paint.setShader(g);
        }

        @Override public void draw(android.graphics.Canvas c) { c.drawRect(getBounds(), paint); }
        @Override public void setAlpha(int a) { paint.setAlpha(a); }
        @Override public void setColorFilter(android.graphics.ColorFilter f) { paint.setColorFilter(f); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    /** Тонкая полоска прогресса на нижнем краю плитки; перерисовывается, только когда сместилась хотя бы на пиксель (e-ink). */
    private static class PBar extends View {
        private final android.graphics.Paint bgPaint = new android.graphics.Paint();
        private final android.graphics.Paint fgPaint = new android.graphics.Paint();
        private float frac = -1f;
        private int shownPx = -1;
        private boolean drag;

        PBar(Context c) {
            super(c);
            bgPaint.setColor(0xB0000000);
            fgPaint.setColor(0xFFFFFFFF);
            setVisibility(View.GONE);
        }

        /** 0..1: показать полоску с этой долей; отрицательное число: спрятать. */
        void setFraction(float f) {
            if (drag && f >= 0f) return;            // палец ведёт полоску: секундный опрос её не двигает
            if (f < 0f) {
                frac = -1f;
                shownPx = -1;
                if (getVisibility() != View.GONE) setVisibility(View.GONE);
                return;
            }
            frac = Math.min(1f, f);
            if (getVisibility() != View.VISIBLE) setVisibility(View.VISIBLE);
            int px = Math.round(frac * getWidth());
            if (px != shownPx) {
                shownPx = px;
                invalidate();
            }
        }

        /** Палец на полоске: показываем долю под пальцем, пока он не отпущен. */
        void dragTo(float f) {
            drag = true;
            frac = Math.max(0f, Math.min(1f, f));
            shownPx = -1;
            invalidate();
        }

        void endDrag() { drag = false; }

        @Override protected void onDraw(android.graphics.Canvas c) {
            int w = getWidth();
            int hgt = getHeight();
            c.drawRect(0f, 0f, w, hgt, bgPaint);
            if (frac > 0f) c.drawRect(0f, 0f, w * frac, hgt, fgPaint);
        }
    }

    /** Играет ли то, что сейчас открыто: видео в окне, иначе свой аудиоплеер. */
    private boolean ownPlaying() {
        try {
            android.widget.VideoView vv = videoVv;
            if (vv != null) return vv.isPlaying();
        } catch (Throwable t) { }
        return isPlaying();
    }

    /** Доля прослушанного именно своего текущего трека (видео или аудио) для полоски на плитке; -1: неизвестно. */
    private float ownFraction() {
        try {
            android.widget.VideoView vv = videoVv;
            if (vv != null) {
                int dur = vv.getDuration();
                return dur > 0 ? Math.max(0f, Math.min(1f, vv.getCurrentPosition() / (float) dur)) : -1f;
            }
            if (mp != null && prepared) {
                int dur = mp.getDuration();
                if (dur > 0) return Math.max(0f, Math.min(1f, mp.getCurrentPosition() / (float) dur));
            }
        } catch (Throwable t) { }
        return -1f;
    }

    // ---------------------------------------------------------- отметка «просмотрено» на YouTube

    private static final int FB_STEP = 5, FB_MIN = 30;
    private final java.util.HashMap<String, Integer> fbSec = new java.util.HashMap<String, Integer>();
    private boolean fbBusy;
    private long fbNextTry;

    private final Runnable fbTick = new Runnable() {
        @Override public void run() {
            if (dead || h == null) return;
            try { fbCount(); fbFlush(false); } catch (Throwable t) { }
            h.postDelayed(this, FB_STEP * 1000L);
        }
    };

    /** Считает, сколько секунд реально играл ролик со ссылкой; с FB_MIN секунд он встаёт в очередь отправки. */
    private void fbCount() {
        SharedPreferences p = prefs();
        if (p == null || !p.getBoolean("yt_fb", true)) return;
        Track t = null;
        if (videoVv != null && videoVv.isPlaying()) t = videoTr;
        else if (mp != null && prepared && mp.isPlaying() && cur >= 0 && cur < tracks.size()) t = tracks.get(cur);
        if (t == null || t.path == null) return;
        String url = readLinkFile(t.path);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?:v=|youtu\\.be/|/shorts/|/live/)([A-Za-z0-9_-]{11})").matcher(url);
        if (!url.contains("youtu") || !m.find()) return;
        String id = m.group(1);
        Integer old = fbSec.get(id);
        int sec = (old == null ? 0 : old.intValue()) + FB_STEP;
        fbSec.put(id, sec);
        if (sec < FB_MIN) return;
        java.util.LinkedHashMap<String, Integer> q = fbLoad();
        Integer was = q.get(id);
        q.put(id, Math.max(sec, was == null ? 0 : was.intValue()));
        fbSave(q);
    }

    private java.util.LinkedHashMap<String, Integer> fbLoad() {
        java.util.LinkedHashMap<String, Integer> q = new java.util.LinkedHashMap<String, Integer>();
        SharedPreferences p = prefs();
        if (p == null) return q;
        for (String line : p.getString("yt_fb_q", "").split("\n")) {
            String[] e = line.split(" ");
            if (e.length == 2) try { q.put(e[0], Integer.valueOf(e[1])); } catch (Throwable t) { }
        }
        return q;
    }

    private void fbSave(java.util.Map<String, Integer> q) {
        SharedPreferences p = prefs();
        if (p == null) return;
        StringBuilder b = new StringBuilder();
        int skip = q.size() - 300;
        for (Map.Entry<String, Integer> e : q.entrySet()) {
            if (skip-- > 0) continue;
            b.append(e.getKey()).append(' ').append(e.getValue()).append('\n');
        }
        p.edit().putString("yt_fb_q", b.toString()).apply();
    }

    private int fbProfile() {
        SharedPreferences p = prefs();
        return p == null ? 1 : Math.max(1, Math.min(6, p.getInt("yt_fb_profile", 1)));
    }

    /** Cookies профиля браузера (профиль 1 — обычные, 2–6 — отдельные «ub_accN»). */
    private String fbCookies(int profile) throws Exception {
        Object cm = android.webkit.CookieManager.getInstance();
        if (profile > 1) {
            Class<?> c = Class.forName("androidx.webkit.ProfileStore", true, appCtx.getClassLoader());
            Object store = c.getMethod("getInstance").invoke(null);
            Object pr = c.getMethod("getOrCreateProfile", String.class).invoke(store, "ub_acc" + (profile - 1));
            cm = Class.forName("androidx.webkit.Profile", true, appCtx.getClassLoader()).getMethod("getCookieManager").invoke(pr);
        }
        return ((android.webkit.CookieManager) cm).getCookie("https://www.youtube.com");
    }

    /** Id ролика YouTube из файла-ссылки рядом с треком или null. */
    private String fbVideoId(Track t) {
        if (t == null || t.path == null) return null;
        String url = readLinkFile(t.path);
        String old = t.path.replace("/" + TRASH_DIR + "/", "/");             // у удалённого .url остался в прежней папке
        if (url.length() == 0) url = readLinkFile(old);
        if (t.video) {
            for (Track o : tracks) {
                if (url.length() == 0 && o != t && !o.video && o.path != null && o.title != null && o.title.equalsIgnoreCase(t.title))
                    url = readLinkFile(o.path.replace("/" + TRASH_DIR + "/", "/"));
            }
            if (url.length() == 0) url = similarLink(old);
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?:v=|youtu\\.be/|/shorts/|/live/)([A-Za-z0-9_-]{11})").matcher(url);
        return url.contains("youtu") && m.find() ? m.group(1) : null;
    }

    private java.util.LinkedHashSet<String> fbActs() {
        java.util.LinkedHashSet<String> r = new java.util.LinkedHashSet<String>();
        SharedPreferences p = prefs();
        if (p != null) for (String line : p.getString("yt_act_q", "").split("\n")) if (line.length() > 0) r.add(line);
        return r;
    }

    private void fbActsSave(java.util.Set<String> a) {
        SharedPreferences p = prefs();
        if (p != null) p.edit().putString("yt_act_q", TextUtils.join("\n", a)).apply();
    }

    private String fbAsked = "";
    private long fbAskedAt;
    private boolean fbChecking;

    /** Кнопка пульта: ставит лайк или подписку; если уже стоит — переспрашивает, повторное нажатие снимает. */
    private void fbPress(final String kind) {
        Track t = videoVv != null ? videoTr : (cur >= 0 && cur < tracks.size() ? tracks.get(cur) : null);
        final String id = fbVideoId(t);
        if (id == null) { speak("У этого трека нет ссылки на ютуб"); return; }
        final String key = kind + " " + id;
        if (key.equals(fbAsked) && SystemClock.elapsedRealtime() - fbAskedAt < 10000L) {
            fbAsked = "";
            java.util.LinkedHashSet<String> a = fbActs();
            if (!a.remove(key) || fbDone().contains(key)) a.add("un" + key);
            fbActsSave(a);
            speak(kind.equals("like") ? "Лайк убираю" : "Отписываюсь");
            fbNextTry = 0;
            fbFlush(false);
            return;
        }
        java.util.LinkedHashSet<String> a = fbActs();
        final boolean local = a.contains(key) || (!a.contains("un" + key) && fbDone().contains(key));
        android.net.ConnectivityManager net = (android.net.ConnectivityManager) appCtx.getSystemService(Context.CONNECTIVITY_SERVICE);
        android.net.NetworkInfo ni = net == null ? null : net.getActiveNetworkInfo();
        String c = null;
        try { c = fbCookies(fbProfile()); } catch (Throwable e) { }
        if (a.contains(key) || a.contains("un" + key) || ni == null || !ni.isConnected() || c == null) { fbApply(kind, key, local); return; }
        if (fbChecking) return;
        fbChecking = true;
        final String cookies = c;
        new Thread(new Runnable() {
            @Override public void run() {
                boolean on = local;
                try {
                    String page = fbGet("https://www.youtube.com/watch?v=" + id, cookies);
                    Boolean v = fbState(page, kind.equals("like"));
                    if (v != null) on = v.booleanValue();
                } catch (Throwable e) { }
                final boolean state = on;
                h.post(new Runnable() {
                    @Override public void run() {
                        fbChecking = false;
                        if (!dead) fbApply(kind, key, state);
                    }
                });
            }
        }).start();
    }

    private void fbApply(String kind, String key, boolean on) {
        if (on) {
            fbAsked = key;
            fbAskedAt = SystemClock.elapsedRealtime();
            speak(kind.equals("like") ? "Лайк уже есть. Нажмите ещё раз, чтобы убрать" : "Подписка уже есть. Нажмите ещё раз, чтобы отписаться");
            return;
        }
        java.util.LinkedHashSet<String> a = fbActs();
        a.remove("un" + key);
        a.add(key);
        fbActsSave(a);
        speak(kind.equals("like") ? "Лайк в очереди" : "Подписка в очереди");
        fbNextTry = 0;
        fbFlush(false);
    }

    /** Уже отправленные с этого телефона лайки и подписки. */
    private java.util.Set<String> fbDone() {
        SharedPreferences p = prefs();
        return new java.util.HashSet<String>(java.util.Arrays.asList((p == null ? "" : p.getString("yt_done", "")).split("\n")));
    }

    private java.util.LinkedHashSet<String> fbAsks() {
        java.util.LinkedHashSet<String> r = new java.util.LinkedHashSet<String>();
        SharedPreferences p = prefs();
        if (p != null) for (String line : p.getString("yt_confirm", "").split("\n")) if (line.indexOf('\t') > 0) r.add(line);
        return r;
    }

    private void fbAsksSave(java.util.Set<String> c) {
        SharedPreferences p = prefs();
        if (p != null) p.edit().putString("yt_confirm", TextUtils.join("\n", c)).apply();
    }

    /** Строки «уже стоит — убрать или оставить?» в начале списка «Загрузка». */
    private void fbRows(Context ctx, android.view.ViewGroup box, android.content.res.ColorStateList color) {
        for (final String line : fbAsks()) {
            final String key = line.substring(0, line.indexOf('\t'));
            final android.widget.LinearLayout row = new android.widget.LinearLayout(ctx);
            row.setOrientation(android.widget.LinearLayout.VERTICAL);
            android.widget.TextView text = new android.widget.TextView(ctx);
            text.setTextColor(color);
            text.setText((key.startsWith("like ") ? "👍 Лайк уже стоит: " : "🔔 Подписка уже есть: ") + line.substring(line.indexOf('\t') + 1));
            row.addView(text);
            android.widget.LinearLayout buttons = new android.widget.LinearLayout(ctx);
            for (final boolean undo : new boolean[]{false, true}) {
                android.widget.Button b = new android.widget.Button(ctx);
                b.setText(!undo ? "Оставить" : key.startsWith("like ") ? "Убрать лайк" : "Отписаться");
                b.setOnClickListener(new android.view.View.OnClickListener() {
                    @Override public void onClick(android.view.View v) {
                        java.util.LinkedHashSet<String> c = fbAsks();
                        c.remove(line);
                        fbAsksSave(c);
                        row.setVisibility(android.view.View.GONE);
                        if (!undo) return;
                        java.util.LinkedHashSet<String> a = fbActs();
                        a.add("un" + key);
                        fbActsSave(a);
                        fbNextTry = 0;
                        fbFlush(false);
                    }
                });
                buttons.addView(b);
            }
            row.addView(buttons);
            box.addView(row);
        }
    }

    private void fbFlush(final boolean manual) {
        if (fbBusy || (!manual && SystemClock.elapsedRealtime() < fbNextTry)) return;
        final java.util.LinkedHashMap<String, Integer> q = fbLoad();
        final java.util.LinkedHashSet<String> acts = fbActs();
        if (q.isEmpty() && acts.isEmpty()) { if (manual) toast("Отправлять нечего"); return; }
        android.net.ConnectivityManager net = (android.net.ConnectivityManager) appCtx.getSystemService(Context.CONNECTIVITY_SERVICE);
        android.net.NetworkInfo ni = net == null ? null : net.getActiveNetworkInfo();
        SharedPreferences p = prefs();
        boolean wifiOnly = p != null && p.getBoolean("wifi_only", false);
        if (ni == null || !ni.isConnected() || (wifiOnly && net.isActiveNetworkMetered())) {
            if (manual) toast("Нет подходящей сети, в очереди: " + (q.size() + acts.size()));
            return;
        }
        fbNextTry = SystemClock.elapsedRealtime() + 60000L;
        final String cookies;
        try { cookies = fbCookies(fbProfile()); }
        catch (Throwable t) { if (manual) toast("Профиль недоступен: " + t); return; }
        if (cookies == null || !cookies.contains("SAPISID")) {
            if (manual) toast("В этом профиле нет входа в YouTube");
            return;
        }
        fbBusy = true;
        new Thread(new Runnable() {
            @Override public void run() {
                final ArrayList<String> done = new ArrayList<String>();
                String err = "";
                for (Map.Entry<String, Integer> e : q.entrySet()) {
                    try { fbSend(e.getKey(), e.getValue().intValue(), cookies); done.add(e.getKey()); }
                    catch (Throwable t) { err = String.valueOf(t.getMessage()); }
                }
                final ArrayList<String> sent = new ArrayList<String>();
                final ArrayList<String> ask = new ArrayList<String>();
                for (String a : acts) {
                    try {
                        String title = fbAct(a.substring(0, a.indexOf(' ')), a.substring(a.indexOf(' ') + 1), cookies);
                        sent.add(a);
                        if (title != null) ask.add(a + "\t" + title);
                    }
                    catch (Throwable t) { err = String.valueOf(t.getMessage()); }
                }
                final String error = err;
                h.post(new Runnable() {
                    @Override public void run() {
                        java.util.LinkedHashMap<String, Integer> now = fbLoad();
                        for (String id : done) if (q.get(id).equals(now.get(id))) now.remove(id);
                        fbSave(now);
                        fbBusy = false;
                        java.util.LinkedHashSet<String> left = fbActs();
                        left.removeAll(sent);
                        fbActsSave(left);
                        java.util.Set<String> was = fbDone();
                        for (String a : sent) {
                            boolean undo = a.startsWith("un");
                            if (undo) was.remove(a.substring(2)); else was.add(a);
                            boolean waits = false;
                            for (String line : ask) if (line.startsWith(a + "\t")) waits = true;
                            if (waits) continue;
                            if (a.contains("like ")) speak(undo ? "Лайк убран" : "Лайк отправлен");
                            else speak(undo ? "Отписка отправлена" : "Подписка отправлена");
                        }
                        if (!ask.isEmpty()) {
                            java.util.LinkedHashSet<String> c = fbAsks();
                            c.addAll(ask);
                            fbAsksSave(c);
                            speak("Уже стоит: " + ask.size() + ". Подтвердите в списке Загрузка");
                        }
                        SharedPreferences sp = prefs();
                        if (sp != null && !sent.isEmpty()) sp.edit().putString("yt_done", TextUtils.join("\n", was)).apply();
                        if (manual) toast("Отправлено: " + (done.size() + sent.size()) + (error.length() > 0 ? ", ошибка: " + error : ""));
                    }
                });
            }
        }).start();
    }

    private static String fbFind(String page, String re, String def) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(re).matcher(page);
        return m.find() ? m.group(1) : def;
    }

    /** Лайк или подписка тем же внутренним запросом, что и сайт: подпись SAPISIDHASH из cookies профиля. */
    /** Стоит ли уже лайк или подписка по странице ролика; null — определить не удалось. */
    private static Boolean fbState(String page, boolean like) {
        String v = fbFind(page, like
                ? "\"likeStatusEntity\":\\{[^}]*?\"likeStatus\":\"([A-Z]+)\""
                : "\"subscriptionStateEntity\":\\{[^}]*?\"subscribed\":(true|false)", null);
        return v == null ? null : Boolean.valueOf(v.equals("LIKE") || v.equals("true"));
    }

    /** Возвращает null, когда действие отправлено, и название ролика, когда оно уже стоит и нужно подтверждение. */
    private static String fbAct(String kind, String id, String cookies) throws Exception {
        boolean like = kind.endsWith("like"), undo = kind.startsWith("un");
        String page = fbGet("https://www.youtube.com/watch?v=" + id, cookies);
        if (!undo && Boolean.TRUE.equals(fbState(page, like)))
            return fbFind(page, "<title>(.*?)(?: - YouTube)?</title>", id).replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'");
        String ver = fbFind(page, "\"INNERTUBE_CLIENT_VERSION\":\"([^\"]+)\"", null);
        String sid = fbFind(cookies, "(?:^|; )(?:SAPISID|__Secure-3PAPISID)=([^;]+)", null);
        if (ver == null || sid == null) throw new Exception("нет данных для входа");
        String origin = "https://www.youtube.com";
        long ts = System.currentTimeMillis() / 1000L;
        StringBuilder hash = new StringBuilder();
        for (byte b : java.security.MessageDigest.getInstance("SHA-1").digest((ts + " " + sid + " " + origin).getBytes("UTF-8")))
            hash.append(String.format(Locale.US, "%02x", b & 255));
        String target;
        if (like) target = "\"target\":{\"videoId\":\"" + id + "\"}";
        else {
            String ch = fbFind(page, "\"videoDetails\":\\{.*?\"channelId\":\"(UC[A-Za-z0-9_-]{22})\"", null);
            if (ch == null) throw new Exception("канал не найден");
            target = "\"channelIds\":[\"" + ch + "\"]";
        }
        String body = "{\"context\":{\"client\":{\"clientName\":\"WEB\",\"clientVersion\":\"" + ver + "\"}}," + target + "}";
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(origin + "/youtubei/v1/"
                + (like ? (undo ? "like/removelike" : "like/like") : (undo ? "subscription/unsubscribe" : "subscription/subscribe")) + "?prettyPrint=false").openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(20000);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Cookie", cookies);
        c.setRequestProperty("Origin", origin);
        c.setRequestProperty("X-Origin", origin);
        c.setRequestProperty("Authorization", "SAPISIDHASH " + ts + "_" + hash);
        c.setRequestProperty("X-Goog-AuthUser", fbFind(page, "\"SESSION_INDEX\":\"?(\\d+)", "0"));
        String brand = fbFind(page, "\"DELEGATED_SESSION_ID\":\"([^\"]+)\"", null);
        if (brand != null) c.setRequestProperty("X-Goog-PageId", brand);
        try {
            java.io.OutputStream out = c.getOutputStream();
            out.write(body.getBytes("UTF-8"));
            out.close();
            int code = c.getResponseCode();
            if (code != 200) throw new Exception("ответ " + code);
        } finally { c.disconnect(); }
        return null;
    }

    private static String fbGet(String url, String cookies) throws Exception {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(20000);
        c.setRequestProperty("Cookie", cookies);
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0 Safari/537.36");
        try {
            int code = c.getResponseCode();
            if (code >= 300) throw new Exception("ответ " + code);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            java.io.InputStream in = c.getInputStream();
            byte[] buf = new byte[16384];
            for (int n; (n = in.read(buf)) > 0 && out.size() < 4000000; ) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } finally { c.disconnect(); }
    }

    /** Тот же приём, что yt-dlp --mark-watched: два служебных запроса статистики со страницы ролика. */
    private static void fbSend(String id, int sec, String cookies) throws Exception {
        String page = fbGet("https://www.youtube.com/watch?v=" + id, cookies);
        String abc = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
        java.util.Random r = new java.util.Random();
        StringBuilder cpn = new StringBuilder();
        for (int i = 0; i < 16; i++) cpn.append(abc.charAt(r.nextInt(64)));
        java.util.regex.Matcher lm = java.util.regex.Pattern.compile("\"lengthSeconds\":\"(\\d+)\"").matcher(page);
        if (lm.find()) sec = Math.min(sec, Integer.parseInt(lm.group(1)));
        for (String key : new String[]{"videostatsPlaybackUrl", "videostatsWatchtimeUrl"}) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"" + key + "\":\\{\"baseUrl\":\"([^\"]+)\"").matcher(page);
            if (!m.find()) throw new Exception("нет адреса статистики");
            String u = m.group(1).replace("\\u0026", "&").replace("//s.youtube.com", "//www.youtube.com")
                    + "&ver=2&cpn=" + cpn + "&cmt=" + sec;
            if (key.equals("videostatsWatchtimeUrl")) u += "&st=0&et=" + sec;
            fbGet(u, cookies);
        }
    }

    // ---------------------------------------------------------- автоудаление прослушанного

    /** Настройка «Удалять прослушанное»: трек доигран сам, началось следующее, через несколько секунд доигранный удаляется. */
    private boolean autoDeleteOn() {
        SharedPreferences p = prefs();
        return p != null && p.getBoolean("auto_delete", false);
    }

    private int keepWindowSec() {
        SharedPreferences p = prefs();
        int v = p == null ? 20 : p.getInt("auto_delete_sec", 20);
        return Math.max(5, Math.min(120, v));
    }

    /** id доигранного трека, который будет удалён, если не нажать play/пауза на наушнике; MIN_VALUE: ничего не ждёт. */
    private long pendDelId = Long.MIN_VALUE;
    /** Когда кончается окно «оставить» (elapsedRealtime: идёт и пока телефон спит, в отличие от таймера Handler). */
    private long pendDelDeadline;

    /**
     * Окно «оставить» ещё открыто. Таймер Handler считает время бодрствования телефона, а с погашенным экраном и
     * на паузе телефон спит: окно «20 с» растягивалось на часы, и всё это время нажатия play/пауза на наушнике
     * съедались отменой удаления. Здесь срок проверяется по настоящему времени; истёкшее удаление выполняется сразу.
     */
    private boolean pendActive() {
        if (pendDelId == Long.MIN_VALUE) return false;
        if (SystemClock.elapsedRealtime() < pendDelDeadline) return true;
        if (h != null) h.removeCallbacks(pendDelR);
        runAutoDelete();
        return false;
    }
    private final Runnable pendDelR = new Runnable() {
        @Override public void run() { runAutoDelete(); }
    };

    /** Взвести удаление доигранного трека. Песни из «Поделиться» и избранное не трогаем. */
    private void armAutoDelete(Track t) {
        if (pendDelId != Long.MIN_VALUE) {               // предыдущий ещё ждал (трек короче окна): его срок вышел
            if (h != null) h.removeCallbacks(pendDelR);
            runAutoDelete();
        }
        if (!autoDeleteOn() || t == null || t.id < 0 || t.uri == null || h == null) return;
        String[] me = new String[]{t.uri.toString(), t.title, t.artist};
        for (String[] e : plLoad(PL_FAV)) if (sameEntry(e, me)) return;
        pendDelId = t.id;
        pendDelDeadline = SystemClock.elapsedRealtime() + keepWindowSec() * 1000L;
        h.postDelayed(pendDelR, keepWindowSec() * 1000L);
    }

    private void runAutoDelete() {
        long id = pendDelId;
        pendDelId = Long.MIN_VALUE;
        if (id == Long.MIN_VALUE) return;
        int idx = -1;
        for (int i = 0; i < tracks.size(); i++) if (tracks.get(i).id == id) { idx = i; break; }
        if (idx < 0 || idx == cur) return;               // уже нет или он же играет снова (в списке один трек)
        deleteTrack(idx);
    }

    /** Нажатие play/пауза в окне «оставить»: удаление отменяется. */
    private void keepPending() {
        if (pendDelId == Long.MIN_VALUE) return;
        clearPendingDelete();
        speak("Оставлено");
    }

    /** Пропуск трека с гарнитуры: удаление работает вместе с основной настройкой автоудаления. */
    private void headsetSkip(int dir) {
        int target = stepIdx(reverseOn() ? -dir : dir);
        if (target >= 0 && target < tracks.size() && tracks.get(target).id == pendDelId) {
            clearPendingDelete();                            // вернулись к треку, который ждал удаления: он остаётся, а не удаляется под ногами
        }
        if (autoDeleteOn() && mp != null && prepared && cur >= 0 && cur < tracks.size()) armAutoDelete(tracks.get(cur));
        if (dir > 0) next(); else prev();
    }

    private void clearPendingDelete() {
        pendDelId = Long.MIN_VALUE;
        if (h != null) h.removeCallbacks(pendDelR);
    }

    /** Один раз переносит значения из прежнего файла настроек (плейлисты, места в треках, кнопки геймпада и др.); то, что уже записал хост, не затирается. */
    private static synchronized void movePrefs(Context c, SharedPreferences p) {
        if (prefsMoved) return;
        prefsMoved = true;
        try {
            if (p.getBoolean("_moved_prefs", false)) return;
            SharedPreferences.Editor e = p.edit();
            for (Map.Entry<String, ?> en : c.getSharedPreferences(OLD_PREFS, Context.MODE_PRIVATE).getAll().entrySet()) {
                String k = en.getKey();
                Object v = en.getValue();
                if (v == null || p.contains(k)) continue;
                if (v instanceof String) e.putString(k, (String) v);
                else if (v instanceof Boolean) e.putBoolean(k, (Boolean) v);
                else if (v instanceof Integer) e.putInt(k, (Integer) v);
                else if (v instanceof Long) e.putLong(k, (Long) v);
                else if (v instanceof Float) e.putFloat(k, (Float) v);
            }
            e.putBoolean("_moved_prefs", true);
            e.apply();
        } catch (Throwable t) { }
    }

    private void toast(final String s) {
        if (h == null || appCtx == null) return;
        h.post(new Runnable() {
            @Override public void run() {
                try { im.manus.universalhost.HostToast.show(appCtx, s, Toast.LENGTH_SHORT); } catch (Throwable t) { }
            }
        });
    }

    // ---------------------------------------------------------- разрешения

    boolean hasPermission() {
        if (appCtx == null) return false;
        String perm = Build.VERSION.SDK_INT >= 33
                ? Manifest.permission.READ_MEDIA_AUDIO
                : Manifest.permission.READ_EXTERNAL_STORAGE;
        return appCtx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
    }

    void requestPermission(Activity act) {
        String audio = Build.VERSION.SDK_INT >= 33
                ? Manifest.permission.READ_MEDIA_AUDIO
                : Manifest.permission.READ_EXTERNAL_STORAGE;
        String[] req = Build.VERSION.SDK_INT >= 33
                ? new String[]{audio, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.POST_NOTIFICATIONS}
                : new String[]{audio};
        try { act.requestPermissions(req, NOTIF_ID); } catch (Throwable t) { }
    }

    private boolean notifAllowed() {
        if (appCtx == null) return false;
        if (Build.VERSION.SDK_INT < 33) return true;
        return appCtx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
    }

    // ---------------------------------------------------------- список песен

    /** Плитки треков по одной в ряд (крупные) вместо двух. */
    private boolean tilesOne() {
        SharedPreferences p = prefs();
        return p != null && p.getBoolean("tiles_one", false);
    }

    /** Порядок списка: по времени добавления на устройство (DATE_ADDED); «новые сверху» включается в настройках. */
    private boolean newestFirst() {
        SharedPreferences p = prefs();
        return p != null && p.getBoolean("newest_first", false);
    }

    /**
     * Перечитывает песни из медиатеки. Текущий трек и очередь плейлиста находятся заново по id (порядок мог
     * поменяться, появились новые песни); песни из «Поделиться» остаются в начале списка.
     */
    void loadTracks() {
        long curId = (cur >= 0 && cur < tracks.size()) ? tracks.get(cur).id : Long.MIN_VALUE;
        int[] q0 = queue;
        long[] qIds = null;
        if (q0 != null) {
            qIds = new long[q0.length];
            for (int k = 0; k < q0.length; k++) {
                qIds[k] = (q0[k] >= 0 && q0[k] < tracks.size()) ? tracks.get(q0[k]).id : Long.MIN_VALUE;
            }
        }
        List<Track> shared = new ArrayList<Track>();
        for (Track t : tracks) if (t.id < 0) shared.add(t);
        tracks.clear();
        noCover.clear();
        linkCache.clear();
        queue = null;
        tracks.addAll(shared);
        if (appCtx != null && hasPermission()) {
            Uri uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
            String[] proj = {
                    MediaStore.Audio.Media._ID,
                    MediaStore.Audio.Media.TITLE,
                    MediaStore.Audio.Media.ARTIST,
                    MediaStore.Audio.Media.DURATION,
                    MediaStore.Audio.Media.DATA,
                    MediaStore.Audio.Media.DATE_ADDED
            };
            String dir = newestFirst() ? " DESC" : " ASC";
            String order = MediaStore.Audio.Media.DATE_ADDED + dir + ", " + MediaStore.Audio.Media._ID + dir;
            Cursor c = null;
            try {
                c = appCtx.getContentResolver().query(uri, proj,
                        MediaStore.Audio.Media.IS_MUSIC + " != 0", null, order);
                while (c != null && c.moveToNext()) {
                    Track t = new Track();
                    t.id = c.getLong(0);
                    t.title = c.getString(1);
                    if (t.title == null || t.title.length() == 0) t.title = "Без названия";
                    t.artist = c.getString(2);
                    if (t.artist == null || t.artist.length() == 0) t.artist = "Неизвестный исполнитель";
                    t.dur = c.getLong(3);
                    t.path = c.getString(4);
                    t.added = c.getLong(5);
                    t.video = isVideoName(t.path);
                    t.uri = ContentUris.withAppendedId(uri, t.id);
                    tracks.add(t);
                }
            } catch (Throwable t) {
                // нет доступа — список останется пустым
            } finally {
                if (c != null) try { c.close(); } catch (Throwable t) { }
            }
            loadVideos(order);
            HashSet<String> have = new HashSet<String>();
            for (Track t : tracks) if (t.path != null) have.add(t.path);
            scanVideoDirs(have);
            sortByAdded();
        }
        if (curId != Long.MIN_VALUE) {
            cur = -1;
            for (int i = 0; i < tracks.size(); i++) {
                if (tracks.get(i).id == curId) { cur = i; break; }
            }
        }
        if (cur >= tracks.size()) cur = -1;
        if (qIds != null) {
            List<Integer> nq = new ArrayList<Integer>();
            for (int k = 0; k < qIds.length; k++) {
                if (qIds[k] == Long.MIN_VALUE) continue;
                for (int i = 0; i < tracks.size(); i++) {
                    if (tracks.get(i).id == qIds[k]) { nq.add(Integer.valueOf(i)); break; }
                }
            }
            if (!nq.isEmpty()) {
                int[] arr = new int[nq.size()];
                for (int k = 0; k < arr.length; k++) arr[k] = nq.get(k).intValue();
                queue = arr;
            }
        }
    }

    private static boolean isVideoName(String p) {
        if (p == null) return false;
        String s = p.toLowerCase(Locale.ROOT);
        return s.endsWith(".mp4") || s.endsWith(".mkv") || s.endsWith(".webm") || s.endsWith(".m4v") || s.endsWith(".mov");
    }

    /**
     * Готовые видео с переводом лежат в папке «Видео» рядом с аудио и попадают в медиатеку как видео, а не как музыка.
     * Добавляем их в общий список (они играют звуком, как остальные песни); по значку 🎬 и в списке «Видео»
     * они играют картинкой. Видео из других папок (камера и т.п.) не берём.
     */
    private void loadVideos(String order) {
        HashSet<String> have = new HashSet<String>();
        for (Track t : tracks) if (t.path != null) have.add(t.path);
        Uri vuri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
        String[] proj = {
                MediaStore.Video.Media._ID,
                MediaStore.Video.Media.TITLE,
                MediaStore.Video.Media.DURATION,
                MediaStore.Video.Media.DATA,
                MediaStore.Video.Media.DATE_ADDED
        };
        Cursor c = null;
        try {
            c = appCtx.getContentResolver().query(vuri, proj, MediaStore.Video.Media.DATA + " LIKE ?",
                    new String[]{"%/Видео/%"}, order.replace(MediaStore.Audio.Media.DATE_ADDED, MediaStore.Video.Media.DATE_ADDED)
                            .replace(MediaStore.Audio.Media._ID, MediaStore.Video.Media._ID));
            while (c != null && c.moveToNext()) {
                String path = c.getString(3);
                if (path == null || have.contains(path) || !isVideoName(path)) continue;
                have.add(path);
                Track t = new Track();
                t.id = VIDEO_ID_BASE + c.getLong(0);          // чтобы номера не совпали с номерами музыки
                t.title = c.getString(1);
                if (t.title == null || t.title.length() == 0) t.title = "Без названия";
                t.artist = "Видео";
                t.dur = c.getLong(2);
                t.path = path;
                t.added = c.getLong(4);
                t.video = true;
                t.uri = ContentUris.withAppendedId(vuri, c.getLong(0));
                tracks.add(t);
            }
        } catch (Throwable th) {
            // нет доступа к видео — останутся только песни
        } finally {
            if (c != null) try { c.close(); } catch (Throwable th) { }
        }
    }

    private static final long VIDEO_ID_BASE = 1000000000000L;

    /** Папки «Видео» читаются и напрямую, в телефоне и на SD-карте: медиатека отдаёт их не всегда. */
    private void scanVideoDirs(HashSet<String> have) {
        String rel = YtAudioQueue.sharedPrefs(appCtx).getString("out_dir", "Music/YouTube");
        if (rel == null || rel.trim().length() == 0) rel = "Music/YouTube";
        HashSet<File> dirs = new HashSet<File>();
        for (File root : new File[]{Environment.getExternalStorageDirectory(), YtAudioQueue.sdRoot(appCtx)}) {
            if (root == null) continue;
            for (String r : new String[]{rel.trim(), "Music/YouTube"}) {
                File d = new File(new File(root, r), "Видео");
                dirs.add(d);
                dirs.add(new File(d, TRASH_DIR));
            }
        }
        for (File d : dirs) {
            File[] list = d.listFiles();
            if (list == null) continue;
            for (File f : list) {
                String path = f.getAbsolutePath();
                String n = f.getName();
                if (n.startsWith(".") || !f.isFile() || !isVideoName(n) || have.contains(path)) continue;
                have.add(path);
                Track t = new Track();
                t.id = 2 * VIDEO_ID_BASE + (path.hashCode() & 0xffffffffL);
                t.title = n.substring(0, n.lastIndexOf('.'));
                t.artist = "Видео";
                t.path = path;
                t.added = f.lastModified() / 1000;
                t.video = true;
                t.uri = Uri.fromFile(f);
                tracks.add(t);
            }
        }
    }

    /** Стереть файл: прочитанный из папки напрямую или через медиатеку. */
    private boolean removeFile(Track t) {
        if (!"file".equals(t.uri.getScheme())) return appCtx.getContentResolver().delete(t.uri, null, null) > 0;
        boolean ok = new File(t.path).delete();
        if (ok) rescan(t.path);
        return ok;
    }

    private void rescan(String... paths) {
        android.media.MediaScannerConnection.scanFile(appCtx, paths, null, null);
    }

    /** SD-карта и файлы вне медиатеки: перенос переименованием, иначе удаление стирало бы файл насовсем. */
    private boolean fileMove(Track t, boolean back) {
        File from = new File(t.path);
        File dir = from.getParentFile();
        if (dir == null || (back && !TRASH_DIR.equals(dir.getName()))) return false;
        File to = new File(back ? dir.getParentFile() : new File(dir, TRASH_DIR), from.getName());
        File toDir = to.getParentFile();
        if (to.exists() || (!toDir.isDirectory() && !toDir.mkdirs()) || !from.renameTo(to)) return false;
        rescan(from.getAbsolutePath(), to.getAbsolutePath());
        t.path = to.getAbsolutePath();
        t.uri = Uri.fromFile(to);
        return true;
    }

    /** Порядок списка по времени добавления: песни и готовые видео вместе (иначе видео всегда шли бы после всех песен). Песни из «Поделиться» остаются в начале. */
    private void sortByAdded() {
        int first = 0;
        while (first < tracks.size() && tracks.get(first).id < 0) first++;
        if (tracks.size() - first < 2) return;
        final boolean desc = newestFirst();
        List<Track> rest = new ArrayList<Track>(tracks.subList(first, tracks.size()));
        java.util.Collections.sort(rest, new java.util.Comparator<Track>() {
            @Override public int compare(Track a, Track b) {
                int r = a.added < b.added ? -1 : (a.added > b.added ? 1 : 0);
                if (r == 0) r = a.id < b.id ? -1 : (a.id > b.id ? 1 : 0);
                return desc ? -r : r;
            }
        });
        for (int i = 0; i < rest.size(); i++) tracks.set(first + i, rest.get(i));
    }

    private long sigOf() {
        long s = tracks.size();
        for (Track t : tracks) s = s * 1000003L + t.id;
        return s;
    }

    /** Перечитать песни; true, если список изменился (появились или пропали песни, поменялся порядок). */
    boolean reloadIfChanged() {
        long before = sigOf();
        purgeTrash();
        loadTracks();
        return sigOf() != before;
    }

    /** Следим за медиатекой: новая песня появляется в списке сама, без перезапуска окна. */
    private void ensureObserver() {
        if (mediaObs != null || appCtx == null || h == null) return;
        try {
            mediaObs = new ContentObserver(h) {
                @Override public void onChange(boolean selfChange) {
                    h.removeCallbacks(reloadR);
                    h.postDelayed(reloadR, 1000);
                }
            };
            appCtx.getContentResolver().registerContentObserver(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true, mediaObs);
            appCtx.getContentResolver().registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, mediaObs);
        } catch (Throwable t) {
            mediaObs = null;
        }
    }

    private static boolean isAudioName(String n) {
        String s = n.toLowerCase(Locale.ROOT);
        return s.endsWith(".mp3") || s.endsWith(".m4a") || s.endsWith(".flac") || s.endsWith(".ogg")
                || s.endsWith(".opus") || s.endsWith(".wav") || s.endsWith(".aac") || s.endsWith(".wma");
    }

    private void collectAudio(File dir, int depth, HashSet<String> known, List<String> out) {
        if (dir == null || depth > 4 || out.size() >= 500) return;
        File[] list = dir.listFiles();
        if (list == null) return;
        for (File f : list) {
            String n = f.getName();
            if (n.startsWith(".")) continue;
            if (f.isDirectory()) collectAudio(f, depth + 1, known, out);
            else if (isAudioName(n) && !known.contains(f.getAbsolutePath())) out.add(f.getAbsolutePath());
        }
    }

    /**
     * Кнопка «🔄»: песни, которых система ещё не внесла в медиатеку (скачали или скопировали файлом), ищем в
     * папках Music, Download и Podcasts и просим систему добавить; потом список перечитывается.
     */
    void scanNewFiles() {
        final Context c = appCtx;
        if (c == null || scanning) return;
        scanning = true;
        toast("Ищу новые песни…");
        new Thread(new Runnable() {
            @Override public void run() {
                final List<String> fresh = new ArrayList<String>();
                try {
                    HashSet<String> known = new HashSet<String>();
                    Cursor cu = null;
                    try {
                        cu = c.getContentResolver().query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                                new String[]{MediaStore.Audio.Media.DATA}, null, null, null);
                        while (cu != null && cu.moveToNext()) {
                            String d = cu.getString(0);
                            if (d != null) known.add(d);
                        }
                    } catch (Throwable t) {
                    } finally {
                        if (cu != null) try { cu.close(); } catch (Throwable t) { }
                    }
                    String[] dirs = {Environment.DIRECTORY_MUSIC, Environment.DIRECTORY_DOWNLOADS, Environment.DIRECTORY_PODCASTS};
                    for (String d : dirs) collectAudio(Environment.getExternalStoragePublicDirectory(d), 0, known, fresh);
                } catch (Throwable t) { }
                final Handler hh = h;
                if (fresh.isEmpty()) {
                    scanning = false;
                    toast("Новых песен нет");
                    if (hh != null) hh.post(reloadR);
                    return;
                }
                toast("Добавляю песен: " + fresh.size());
                final AtomicInteger left = new AtomicInteger(fresh.size());
                try {
                    MediaScannerConnection.scanFile(c, fresh.toArray(new String[0]), null,
                            new MediaScannerConnection.OnScanCompletedListener() {
                                @Override public void onScanCompleted(String path, Uri uri) {
                                    if (left.decrementAndGet() <= 0) {
                                        scanning = false;
                                        if (hh != null) hh.post(reloadR);
                                    }
                                }
                            });
                } catch (Throwable t) {
                    scanning = false;
                }
            }
        }).start();
    }

    static String fmtDur(long ms) {
        if (ms <= 0) return "";
        long s = ms / 1000;
        return (s / 60) + ":" + String.format("%02d", s % 60);
    }

    // ---------------------------------------------------------- общий список и очередь

    /** Для каждой песни: лежит ли она в «Послушать позже» или «Избранном» (такие в общем списке не показываются). */
    private boolean[] hiddenFlags() {
        boolean[] hid = new boolean[tracks.size()];
        HashSet<String> uris = new HashSet<String>();
        HashSet<String> names = new HashSet<String>();
        String[] keys = {PL_LATER, PL_FAV};
        for (int k = 0; k < keys.length; k++) {
            for (String[] e : plLoad(keys[k])) {
                if (!e[0].equals("-")) uris.add(e[0]);
                else names.add((e[1] + "\t" + e[2]).toLowerCase(Locale.ROOT));
            }
        }
        for (int i = 0; i < hid.length; i++) {
            Track t = tracks.get(i);
            if (isTrashed(t)) hid[i] = true;                         // удалённые видны только в списке «🗑 Удалённые»
            else if (t.uri != null && uris.contains(t.uri.toString())) hid[i] = true;
            else if (names.contains((t.title + "\t" + t.artist).toLowerCase(Locale.ROOT))) hid[i] = true;
        }
        return hid;
    }

    /** Номера песен общего списка: все, кроме перенесённых в плейлисты, в порядке списка. */
    private int[] generalArray() {
        boolean[] hid = hiddenFlags();
        int n = 0;
        for (int i = 0; i < hid.length; i++) if (!hid[i]) n++;
        int[] r = new int[n];
        int k = 0;
        for (int i = 0; i < hid.length; i++) if (!hid[i]) r[k++] = i;
        return r;
    }

    /** Очередь, по которой идут «следующий» и «предыдущий»: плейлист, иначе общий список, иначе вся медиатека. */
    private int[] effectiveQueue() {
        int[] q = queue;
        if (q != null && q.length > 0) return q;
        int[] g = generalArray();
        if (g.length > 0) return g;
        int[] all = new int[tracks.size()];
        for (int i = 0; i < all.length; i++) all[i] = i;
        return all;
    }

    // ---------------------------------------------------------- воспроизведение

    private void ensurePlayer() {
        if (mp != null) return;
        mp = new MediaPlayer();
        mp.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build());
        try { mp.setWakeMode(appCtx, PowerManager.PARTIAL_WAKE_LOCK); } catch (Throwable t) { }   // с выключенным экраном процессор не засыпает
        mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
            @Override public void onPrepared(MediaPlayer p) {
                prepared = true;
                if (resumeTo > 0) {
                    try { p.seekTo(resumeTo); } catch (Throwable t) { }
                    resumeTo = 0;
                }
                failStreak = 0;
                requestFocus();
                try { p.start(); } catch (Throwable t) { hsNote("start: " + t); }
                applySpeed();
                afterChange();
            }
        });
        mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override public void onCompletion(MediaPlayer p) {
                rememberPos();                                   // дослушали: место забываем
                SharedPreferences sp = prefs();
                if (stopAfterEach() || (sp != null && sp.getBoolean("no_auto_next", false))) {
                    afterChange();                               // остановка без перехода к следующему
                    return;
                }
                armAutoDelete((cur >= 0 && cur < tracks.size()) ? tracks.get(cur) : null);
                next();
            }
        });
        mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override public boolean onError(MediaPlayer p, int what, int extra) {
                prepared = false;
                hsNote("ошибка плеера " + what + "/" + extra);
                afterChange();
                return true;
            }
        });
    }

    /** Плеер в плохом состоянии (после ошибки, долгого простоя): выбросить и создать заново. */
    private void recreatePlayer() {
        try { if (mp != null) mp.release(); } catch (Throwable t) { }
        mp = null;
        prepared = false;
        ensurePlayer();
    }

    // ---------------------------------------------------------- аудиофокус
    // Без фокуса система не считает плеер главным: параллельно играет чужое, а гарнитура и экран-выкл ведут себя
    // непредсказуемо. Фокус берётся при пуске и держится, пока трек на паузе; отпускается, когда модуль остановлен.

    private AudioFocusRequest focusReq;
    private boolean focusHeld;
    private boolean resumeOnGain;
    private final AudioManager.OnAudioFocusChangeListener ownFocusListener = new AudioManager.OnAudioFocusChangeListener() {
        @Override public void onAudioFocusChange(int change) {
            try {
                if (change == AudioManager.AUDIOFOCUS_LOSS) {
                    focusHeld = false;
                    resumeOnGain = false;
                    hsNote("фокус потерян: другое приложение");
                    pause();
                } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                    resumeOnGain = resumeOnGain || isPlaying();   // вторая временная потеря подряд не отменяет возобновление
                    hsNote("фокус временно потерян");
                    pause();
                } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
                    if (mp != null && !ttsSpeaking()) mp.setVolume(0.3f, 0.3f);
                } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
                    if (mp != null) mp.setVolume(1f, 1f);
                    if (resumeOnGain) {
                        resumeOnGain = false;
                        playNow();
                    }
                }
            } catch (Throwable t) { }
        }
    };

    /** Идёт озвучка модуля: её приглушение музыки (duckStart) делает сам модуль. */
    private boolean ttsSpeaking() {
        try { return tts != null && tts.isSpeaking(); } catch (Throwable t) { return false; }
    }

    private boolean requestFocus() {
        Context c = appCtx;
        if (c == null) return true;
        if (focusHeld) return true;
        try {
            AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return true;
            if (focusReq == null) {
                focusReq = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                        .setOnAudioFocusChangeListener(ownFocusListener, h)
                        .build();
            }
            int r = am.requestAudioFocus(focusReq);
            focusHeld = r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
            if (!focusHeld) hsNote("фокус не выдан (" + r + ")");
            return focusHeld;
        } catch (Throwable t) {
            hsNote("фокус: " + t);
            return true;                              // не мешаем играть, если запрос не получился
        }
    }

    private void abandonFocus() {
        Context c = appCtx;
        try {
            AudioManager am = c == null ? null : (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
            if (am != null && focusReq != null) am.abandonAudioFocusRequest(focusReq);
        } catch (Throwable t) { }
        focusHeld = false;
        resumeOnGain = false;
    }

    public void playAt(int i) {
        if (i < 0 || i >= tracks.size() || appCtx == null) return;
        extPkg = null;
        try {
            ensurePlayer();
            ensureSession();
            ensureReceiver();
            ensureHeadset();
            rememberPos();
            mp.reset();
            prepared = false;
            cur = i;
            rememberLast(listSrc, tracks.get(i));   // последний трек этого списка: к нему вернёмся при «Сменить список»
            resumeTo = savedPos(tracks.get(i));
            setSource(tracks.get(i));
            mp.prepareAsync();
            afterChange();
        } catch (Throwable t) {
            hsNote("playAt: " + t);
            try {                                              // один повтор на свежем плеере
                recreatePlayer();
                prepared = false;
                cur = i;
                resumeTo = savedPos(tracks.get(i));
                setSource(tracks.get(i));
                mp.prepareAsync();
                afterChange();
            } catch (Throwable t2) {
                hsNote("повтор не удался: " + t2);
                toast("Не играется: " + tracks.get(i).title + "\n" + t2.getMessage());
                if (t2 instanceof java.io.FileNotFoundException && failStreak++ < 3 && tracks.size() > 1 && h != null) {
                    h.postDelayed(new Runnable() {          // файла нет (удалён): к следующему треку, а не тишина
                        @Override public void run() { next(); }
                    }, 700);
                }
            }
        }
    }

    /**
     * Открывает файл трека: сначала по адресу из медиатеки, потом через дескриптор файла, потом по пути.
     * «setDataSource failed 0x80000000» чаще всего значит, что запись в медиатеке устарела (файл перенесён
     * или удалён) или систему не устроил именно адрес; путь по файлу в этих случаях помогает.
     */
    private void setSource(Track t) throws Exception {
        Exception first = null;
        try { mp.setDataSource(appCtx, t.uri); return; } catch (Exception e) { first = e; }
        try {
            mp.reset();
            android.content.res.AssetFileDescriptor afd = appCtx.getContentResolver().openAssetFileDescriptor(t.uri, "r");
            if (afd != null) {
                try { mp.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength()); return; }
                finally { try { afd.close(); } catch (Throwable x) { } }
            }
        } catch (Exception e) { hsNote("дескриптор: " + e); }
        if (t.path != null) {
            File f = new File(t.path);
            hsNote("файл " + (f.isFile() ? "есть, " + f.length() + " байт" : "НЕ НАЙДЕН") + ": " + t.path);
            if (!f.isFile()) {
                if (h != null) h.post(reloadR);                  // запись в медиатеке устарела: список перечитается
                throw new java.io.FileNotFoundException("файл не найден");
            }
            mp.reset();
            mp.setDataSource(t.path);
            return;
        }
        throw first;
    }

    /** Пуск без переключения: кнопка «играть» с гарнитуры не должна ставить на паузу. */
    private void playNow() {
        extPkg = null;
        if (mp != null && prepared) {
            try {
                requestFocus();
                if (!mp.isPlaying()) mp.start();
                afterChange();
            } catch (Throwable t) {
                hsNote("пуск не удался: " + t);
                prepared = false;                              // плеер испорчен: ниже трек запускается заново
                if (cur >= 0 && cur < tracks.size()) playAt(cur);
            }
            return;
        }
        toggle();
    }

    private final ArrayList<String> hsLog = new ArrayList<String>();

    /** Журнал нажатий на гарнитуре (последние 8): показывается в строке состояния, его можно скопировать. */
    private void hsNote(String s) {
        synchronized (hsLog) {
            hsLog.add(new java.text.SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new java.util.Date()) + " " + s);
            while (hsLog.size() > 8) hsLog.remove(0);
        }
    }

    /** Для общей диагностики хоста (значок в верхней панели). */
    public String diagnosticsReport() {
        String r = hsReport();
        return (r == null || r.isEmpty()) ? "журнал пуст" : r;
    }

    String hsReport() {
        synchronized (hsLog) {
            if (hsLog.isEmpty()) return "";
            StringBuilder b = new StringBuilder("\n\n🎧 Кнопки гарнитуры (модуль v" + getVersion() + "):");
            for (String l : hsLog) b.append('\n').append(l);
            return b.toString();
        }
    }

    public void toggle() {
        extPkg = null;
        if (mp == null || !prepared) {
            if (!tracks.isEmpty()) playAt(cur >= 0 ? cur : firstIndex());
            return;
        }
        try {
            if (mp.isPlaying()) { mp.pause(); rememberPos(); } else { requestFocus(); mp.start(); }
            afterChange();
        } catch (Throwable t) {
            hsNote("toggle: " + t);
            prepared = false;
            if (cur >= 0 && cur < tracks.size()) playAt(cur);
        }
    }

    /** С чего начинать, если ничего не выбрано: первая песня общего списка. */
    private int firstIndex() {
        int[] q = effectiveQueue();
        return q.length > 0 ? q[0] : 0;
    }

    public void pause() {
        try {
            if (mp != null && prepared && mp.isPlaying()) {
                mp.pause();
                rememberPos();
                afterChange();
            }
        } catch (Throwable t) { }
    }

    /**
     * Номер следующей (dir = 1) или предыдущей (dir = -1) песни в текущей очереди. Если текущей песни в очереди нет
     * (её только что перенесли в плейлист), берём ближайшую по порядку списка.
     */
    private int stepIdx(int dir) {
        boolean byIdx = queue == null || queue.length == 0;
        int[] q = effectiveQueue();
        if (q.length == 0) return -1;
        int p = queuePos(q);
        if (p >= 0) return q[(p + dir + q.length) % q.length];
        if (byIdx) {
            if (dir > 0) {
                for (int k = 0; k < q.length; k++) if (q[k] > cur) return q[k];
                return q[0];
            }
            for (int k = q.length - 1; k >= 0; k--) if (q[k] < cur) return q[k];
            return q[q.length - 1];
        }
        return dir > 0 ? q[0] : q[q.length - 1];
    }

    public void next() {
        int i = stepIdx(reverseOn() ? -1 : 1);
        if (i >= 0) playAt(i);
    }

    public void prev() {
        int i = stepIdx(reverseOn() ? 1 : -1);
        if (i >= 0) playAt(i);
    }

    private int queuePos(int[] q) {
        for (int i = 0; i < q.length; i++) if (q[i] == cur) return i;
        return -1;
    }

    public void seekBy(int ms) {
        try {
            if (mp != null && prepared) {
                int pos = mp.getCurrentPosition() + ms;
                int dur = mp.getDuration();
                if (pos < 0) pos = 0;
                if (dur > 0 && pos > dur) pos = dur;
                mp.seekTo(pos);
                afterChange();
            }
        } catch (Throwable t) { }
    }

    public boolean isPlaying() {
        try { return mp != null && prepared && mp.isPlaying(); }
        catch (Throwable t) { return false; }
    }

    /** Всё обновить после смены состояния: сессия, уведомление, экран. */
    private void afterChange() {
        updateSession();
        updateNotif();
        refreshUiHead();
    }

    private void refreshUiHead() {
        final PlayerView v = boundView;
        if (v == null || h == null) return;
        h.post(new Runnable() {
            @Override public void run() { v.refreshHead(); }
        });
    }

    private void refreshUiAll() {
        final PlayerView v = boundView;
        if (v == null || h == null) return;
        h.post(new Runnable() {
            @Override public void run() { v.refresh(); }
        });
    }

    private void setViewMode(final int mode) {
        final PlayerView v = boundView;
        if (v == null || h == null) return;
        h.post(new Runnable() {
            @Override public void run() { v.setMode(mode); }
        });
    }

    // ---------------------------------------------------------- медиа-сессия
    // Своя сессия — поэтому гарнитура, системные медиаклавиши и «Пульт»
    // управляют этим плеером, а не чем-то ещё.

    private void ensureSession() {
        if (session != null || appCtx == null) return;
        try {
            session = new MediaSession(appCtx, "AudioPlayer");
            session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                    | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
            session.setCallback(new MediaSession.Callback() {
                @Override public void onPlay() {
                    hsNote("onPlay: играет=" + isPlaying() + ", трек готов=" + prepared);
                    if (pendActive()) keepPending();
                    playNow();
                }
                @Override public void onPause() {
                    hsNote("onPause: играет=" + isPlaying());
                    if (pendActive()) {
                        keepPending();
                        if (isPlaying()) return;     // кнопка только оставляет трек
                    }
                    pause();
                }
                @Override public void onSkipToNext() { headsetSkip(1); }
                @Override public void onSkipToPrevious() { headsetSkip(-1); }
                @Override public void onSeekTo(long pos) {
                    try {
                        if (mp != null && prepared) {
                            mp.seekTo((int) pos);
                            afterChange();
                        }
                    } catch (Throwable t) { }
                }
                @Override public boolean onMediaButtonEvent(Intent intent) {
                    // Перемотка медиаклавишами (например, из «Пульта»): FF/RW на шаг перемотки.
                    KeyEvent e = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                    if (e != null && e.getAction() == KeyEvent.ACTION_DOWN) {
                        int kc = e.getKeyCode();
                        boolean waiting = pendActive();
                        hsNote("кнопка " + KeyEvent.keyCodeToString(kc) + (waiting ? ", ждёт удаление" : "")
                                + ", играет=" + isPlaying());
                        if (waiting && (kc == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || kc == KeyEvent.KEYCODE_HEADSETHOOK
                                || kc == KeyEvent.KEYCODE_MEDIA_PLAY || kc == KeyEvent.KEYCODE_MEDIA_PAUSE)) {
                            keepPending();               // нажатие play/пауза в окне «оставить»: трек не удаляется
                            if (isPlaying()) return true;    // играет: кнопка только оставляет трек, воспроизведение не трогаем
                            // на паузе то же нажатие ещё и запускает воспроизведение (идёт дальше, как обычный play)
                        }
                        if (kc == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) { seekBy(seekStepMs()); return true; }
                        if (kc == KeyEvent.KEYCODE_MEDIA_REWIND) { seekBy(-seekStepMs()); return true; }
                    }
                    return super.onMediaButtonEvent(intent);
                }
            });
            session.setActive(true);
        } catch (Throwable t) {
            session = null;
        }
    }

    private void updateSession() {
        if (session == null) return;
        try {
            int state = isPlaying() ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED;
            long pos = 0;
            try { if (mp != null && prepared) pos = mp.getCurrentPosition(); } catch (Throwable t) { }
            PlaybackState ps = new PlaybackState.Builder()
                    .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                            | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                            | PlaybackState.ACTION_SEEK_TO)
                    .setState(state, pos, 1f, SystemClock.elapsedRealtime())
                    .build();
            session.setPlaybackState(ps);
            if (!session.isActive()) session.setActive(true);          // кнопки гарнитуры идут в активную сессию
            Track t = (cur >= 0 && cur < tracks.size()) ? tracks.get(cur) : null;
            MediaMetadata md = new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, t == null ? "Аудиоплеер" : t.title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, t == null ? "" : t.artist)
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, t == null ? 0 : t.dur)
                    .build();
            session.setMetadata(md);
        } catch (Throwable t) { }
    }

    // ---------------------------------------------------------- уведомление

    private void ensureReceiver() {
        if (cmdReceiver != null || appCtx == null) return;
        cmdReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent intent) {
                String a = intent.getAction();
                if (A_TOGGLE.equals(a)) toggle();
                else if (A_NEXT.equals(a)) next();
                else if (A_PREV.equals(a)) prev();
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(A_TOGGLE);
        f.addAction(A_NEXT);
        f.addAction(A_PREV);
        try { appCtx.registerReceiver(cmdReceiver, f); }
        catch (Throwable t) { cmdReceiver = null; }
    }

    private PendingIntent pi(String action) {
        Intent i = new Intent(action);
        i.setPackage(appCtx.getPackageName());
        return PendingIntent.getBroadcast(appCtx, action.hashCode(), i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private void updateNotif() {
        if (appCtx == null) return;
        NotificationManager nm =
                (NotificationManager) appCtx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        try {
            if (!notifAllowed() || (cur < 0 && !isPlaying())) {
                nm.cancel(NOTIF_ID);
                return;
            }
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(new NotificationChannel(
                        CHANNEL, "Аудиоплеер", NotificationManager.IMPORTANCE_LOW));
            }
            Track t = (cur >= 0 && cur < tracks.size()) ? tracks.get(cur) : null;
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(appCtx, CHANNEL)
                    : new Notification.Builder(appCtx);
            b.setSmallIcon(android.R.drawable.ic_media_play)
                    .setContentTitle(t == null ? "Аудиоплеер" : t.title)
                    .setContentText(t == null ? "" : t.artist)
                    .setOngoing(isPlaying())
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .addAction(android.R.drawable.ic_media_previous, "Назад", pi(A_PREV))
                    .addAction(isPlaying() ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                            "Пауза/Играть", pi(A_TOGGLE))
                    .addAction(android.R.drawable.ic_media_next, "Вперёд", pi(A_NEXT));
            if (session != null) {
                b.setStyle(new Notification.MediaStyle()
                        .setMediaSession(session.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2));
            }
            nm.notify(NOTIF_ID, b.build());
        } catch (Throwable t) { }
    }

    private void cancelNotif() {
        if (appCtx == null) return;
        try {
            NotificationManager nm =
                    (NotificationManager) appCtx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (Throwable t) { }
    }

    // ---------------------------------------------------------- превью песен
    //
    // Превью лежит рядом с песней: то же имя, расширение .jpg (его кладёт модуль «YouTube аудио»). Картинки читаются
    // в фоне, уменьшенными, и кэшируются; песни без превью показываются плиткой с названием.

    private final LruCache<String, Bitmap> coverCache = new LruCache<String, Bitmap>(48);
    private final HashSet<String> noCover = new HashSet<String>();
    private java.util.concurrent.ExecutorService coverPool;

    // Ссылка на видео лежит рядом с песней: то же имя, расширение .url (кладёт модуль «YouTube аудио»).
    private final java.util.HashMap<String, String> linkCache = new java.util.HashMap<String, String>();   // путь -> ссылка, "" = нет

    /** Читает ссылку из файла .url рядом с песней; "" — файла нет. Вызывать можно из любого потока. */
    private static String readLinkFile(String path) {
        String u = "";
        if (path == null) return u;
        try {
            int dot = path.lastIndexOf('.');
            File f = dot < 0 ? null : new File(path.substring(0, dot) + ".url");
            if (f != null && f.isFile() && f.length() < 4096) {
                java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"));
                try {
                    // голый URL («YouTube аудио») или ярлык [InternetShortcut] с URL=... (перевод Яндекса)
                    String line;
                    while ((line = r.readLine()) != null) {
                        line = line.trim();
                        if (line.regionMatches(true, 0, "URL=", 0, 4)) line = line.substring(4).trim();
                        if (line.startsWith("http")) { u = line; break; }
                    }
                } finally { r.close(); }
            }
        } catch (Throwable t) { }
        return u;
    }

    /**
     * Играет готовое видео из файла, без интернета: полноэкранное окно с видеоплеером. Аудио плеера ставится на паузу.
     * Если окна показать нельзя (контекст не окно), видео открывает системный видеоплеер.
     */
    void playVideo(final Context c, Track tr) {
        if (tr == null || tr.uri == null || c == null) return;
        pause();
        if (c instanceof Activity) {
            try {
                final android.app.Dialog d = new android.app.Dialog(c, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
                FrameLayout root = new FrameLayout(c);
                root.setBackgroundColor(0xFF000000);
                final android.widget.VideoView vv = new android.widget.VideoView(c);
                root.addView(vv, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
                android.widget.MediaController mc = new android.widget.MediaController(c);
                mc.setAnchorView(vv);
                vv.setMediaController(mc);
                vv.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                    @Override public void onPrepared(MediaPlayer p) { vv.start(); }
                });
                vv.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                    @Override public boolean onError(MediaPlayer p, int what, int extra) {
                        toast("Видео не играется");
                        d.dismiss();
                        return true;
                    }
                });
                TextView close = new TextView(c);
                close.setText("✕");
                close.setTextSize(24);
                close.setTextColor(0xFFFFFFFF);
                close.setBackgroundColor(0x99000000);
                close.setGravity(Gravity.CENTER);
                close.setPadding(dp(c, 16), dp(c, 8), dp(c, 16), dp(c, 8));
                close.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { d.dismiss(); }
                });
                root.addView(close, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END));
                d.setContentView(root);
                d.setOnDismissListener(new DialogInterface.OnDismissListener() {
                    @Override public void onDismiss(DialogInterface di) {
                        try { vv.stopPlayback(); } catch (Throwable t) { }
                        if (videoDlg == d) { videoDlg = null; videoVv = null; videoTr = null; videoCtx = null; }
                    }
                });
                videoDlg = d;
                videoVv = vv;
                videoTr = tr;
                videoCtx = c;
                vv.setVideoURI(tr.uri);
                d.show();
                return;
            } catch (Throwable t) { }
        }
        try {
            Intent i = new Intent(Intent.ACTION_VIEW).setDataAndType(tr.uri, "video/*");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            c.startActivity(i);
        } catch (Throwable t) {
            toast("Нет видеоплеера");
        }
    }

    private static int dp(Context c, int v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    // Видео из файла: его окно принимает геймпад само, а действия плеера идут в видео, а не в аудио.
    private android.app.Dialog videoDlg;
    private android.widget.VideoView videoVv;
    private Track videoTr;
    private Context videoCtx;

    /** Действие геймпада для играющего видео; false: видео это действие не касается (громкость, озвучка и т. д.). */
    private boolean videoControl(String a) {
        final android.widget.VideoView v = videoVv;
        if (v == null) return false;
        try {
            if (a.equals("play_pause")) {
                if (v.isPlaying()) v.pause(); else v.start();
                return true;
            }
            if (a.equals("seek_back") || a.equals("seek_fwd")) {
                int pos = v.getCurrentPosition() + (a.equals("seek_fwd") ? seekStepMs() : -seekStepMs());
                int dur = v.getDuration();
                if (pos < 0) pos = 0;
                if (dur > 0 && pos > dur) pos = dur;
                v.seekTo(pos);
                return true;
            }
            if (a.equals("next") || a.equals("prev")) {
                stepVideo(a.equals("next") == !reverseOn() ? 1 : -1);
                return true;
            }
            if (a.equals("delete")) { deleteVideoConfirm(); return true; }
            if (a.equals("later") || a.equals("fav")) {          // эти действия про песню, а в окне видео играет ролик
                speak("Для видео это не работает");
                return true;
            }
        } catch (Throwable t) { }
        return false;
    }

    /** Удаление играющего видео: нажать дважды (как у песни), файл удаляется, окно закрывается. */
    private void deleteVideoConfirm() {
        Track t = videoTr;
        if (t == null) return;
        long now = SystemClock.uptimeMillis();
        if (delArmedAt != 0 && now - delArmedAt <= 4000) {
            delArmedAt = 0;
            int idx = -1;
            for (int i = 0; i < tracks.size(); i++) if (tracks.get(i).id == t.id) { idx = i; break; }
            android.app.Dialog d = videoDlg;
            if (d != null) { try { d.dismiss(); } catch (Throwable th) { } }
            if (idx >= 0) deleteTrack(idx);
            return;
        }
        delArmedAt = now;
        speak("Удалить видео? Нажми ещё раз");
    }

    /** Предыдущее или следующее видео списка «🎬»; на краю остаёмся на месте. */
    private void stepVideo(int dir) {
        Track now = videoTr;
        Context c = videoCtx;
        if (now == null || c == null) return;
        List<Track> vids = new ArrayList<Track>();
        for (Track t : tracks) if (t.video) vids.add(t);
        int i = -1;
        for (int k = 0; k < vids.size(); k++) {
            if (vids.get(k).id == now.id) { i = k; break; }
        }
        int j = i + dir;
        if (i < 0 || j < 0 || j >= vids.size()) {
            speak(dir > 0 ? "Это последнее видео" : "Это первое видео");
            return;
        }
        android.app.Dialog d = videoDlg;
        if (d != null) { try { d.dismiss(); } catch (Throwable t) { } }
        playVideo(c, vids.get(j));
    }

    /**
     * Показывает значок 🔗 у песни, для которой сохранена ссылка; файл читается в фоне. У готового видео ссылку ищем и рядом
     * с песней того же названия, и среди файлов .url в той же папке с похожим именем.
     */
    void loadLink(final Track tr, final View badge) {
        if (tr == null || tr.path == null || h == null) return;
        final String path = tr.path;
        final boolean video = tr.video;
        final List<String> alts = new ArrayList<String>();
        if (video) {
            for (Track o : tracks) {
                if (o != tr && !o.video && o.path != null && o.title != null && o.title.equalsIgnoreCase(tr.title)) alts.add(o.path);
            }
        }
        if (isTrashed(tr)) alts.add(path.replace("/" + TRASH_DIR + "/", "/"));   // .url остался в прежней папке
        String c = linkCache.get(path);
        if (c != null) {
            if (c.length() > 0) { badge.setTag(c); badge.setVisibility(View.VISIBLE); }
            return;
        }
        if (coverPool == null) coverPool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            coverPool.execute(new Runnable() {
                @Override public void run() {
                    String found = readLinkFile(path);
                    for (int k = 0; found.length() == 0 && k < alts.size(); k++) found = readLinkFile(alts.get(k));
                    if (found.length() == 0 && video) found = similarLink(path);
                    final String fu = found;
                    h.post(new Runnable() {
                        @Override public void run() {
                            linkCache.put(path, fu);
                            if (fu.length() > 0) { badge.setTag(fu); badge.setVisibility(View.VISIBLE); }
                        }
                    });
                }
            });
        } catch (Throwable t) { }
    }

    private static String letters(String s) {
        StringBuilder b = new StringBuilder();
        String low = s.toLowerCase(Locale.ROOT);
        for (int i = 0; i < low.length(); i++) if (Character.isLetterOrDigit(low.charAt(i))) b.append(low.charAt(i));
        return b.toString();
    }

    /** Файл .url в той же папке с похожим именем (при сохранении имя могло чуть измениться); "" — нет. */
    private static String similarLink(String path) {
        try {
            File f = new File(path);
            File dir = f.getParentFile();
            String name = f.getName();
            int dot = name.lastIndexOf('.');
            String want = letters(dot < 0 ? name : name.substring(0, dot));
            File[] fs = dir == null ? null : dir.listFiles();
            if (fs == null || want.length() < 6) return "";
            for (File u : fs) {
                String n = u.getName();
                if (!n.toLowerCase(Locale.ROOT).endsWith(".url")) continue;
                String have = letters(n.substring(0, n.length() - 4));
                if (have.equals(want) || (have.length() >= 12 && (want.startsWith(have) || have.startsWith(want)))) {
                    String r = readLinkFile(u.getPath().substring(0, u.getPath().length() - 4) + ".x");
                    if (r.length() > 0) return r;
                }
            }
        } catch (Throwable t) { }
        return "";
    }

    /**
     * Долгое нажатие на 🔗: выбор, что загрузить по ссылке (звук, видео с переводом, другой движок очистки).
     * Варианты лежат в хосте (YtVariants), там же разбор «Поделиться» из скрипта: список один на всех.
     */
    void askDownload(final Context ctx, final String url, final String title) {
        String[] labels = {"⬇ Загрузить: выбрать сервис", "↗ Открыть в браузере (профиль вкладки)",
                "↗ Открыть в профиле… (выбрать)"};
        boolean shown = PanelConfirm.pick(ctx, "Ролик", labels, -1, new PanelConfirm.OnPick() {
            @Override public void pick(int index) {
                if (index == 0) YtVariants.choose(ctx, url, title);
                else openInBrowser(ctx, url, index == 1 ? -1 : -3);
            }
        });
        if (!shown) toast("Не удалось показать выбор");
    }

    /** Открывает ссылку в браузере этого приложения (мини-приложение «Браузер»). */
    void openInBrowser(Context c, String url) {
        SharedPreferences lp = prefs();
        openInBrowser(c, url, lp != null && lp.getBoolean("link_last_profile", false) ? -2 : -1);
    }

    /** profile: -1 профиль активной вкладки, -2 профиль, выбранный в браузере последним, -3 браузер сам спросит профиль. */
    void openInBrowser(Context c, String url, int profile) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            i.putExtra("url", url).putExtra("profile", profile);
            i.setClassName(c.getPackageName(), c.getPackageName() + ".BrowserApp");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
        } catch (Throwable t) {
            toast("Не открыть ссылку: " + t.getMessage());
        }
    }

    private File coverFile(String path) {
        if (path == null) return null;
        int dot = path.lastIndexOf('.');
        if (dot < 0) return null;
        File f = new File(path.substring(0, dot) + ".jpg");
        if (f.isFile()) return f;
        // трек в «Удалённых»: переезжает только сам файл, превью остаётся в прежней папке
        File dir = f.getParentFile();
        if (dir == null || !TRASH_DIR.equals(dir.getName()) || dir.getParentFile() == null) return null;
        File old = new File(dir.getParentFile(), f.getName());
        return old.isFile() ? old : null;
    }

    /** Файла .jpg нет (SnapTube и др.): обложка из тегов самого файла, у видео без неё берётся кадр; null — нет. */
    private static Bitmap embeddedCover(String path, int targetW) {
        android.media.MediaMetadataRetriever r = new android.media.MediaMetadataRetriever();
        try {
            r.setDataSource(path);
            byte[] art = r.getEmbeddedPicture();
            if (art != null) {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(art, 0, art.length, o);
                int s = 1;
                while (o.outWidth / (s * 2) >= targetW) s *= 2;
                BitmapFactory.Options o2 = new BitmapFactory.Options();
                o2.inSampleSize = s;
                o2.inPreferredConfig = Bitmap.Config.RGB_565;
                return BitmapFactory.decodeByteArray(art, 0, art.length, o2);
            }
            if (!isVideoName(path)) return null;
            Bitmap frame = r.getFrameAtTime(5000000L);
            if (frame == null || frame.getWidth() <= targetW) return frame;
            return Bitmap.createScaledBitmap(frame, targetW, Math.max(1, frame.getHeight() * targetW / frame.getWidth()), true);
        } catch (Throwable t) {
            return null;
        } finally {
            try { r.release(); } catch (Throwable t) { }
        }
    }

    private static Bitmap decodeCover(File f, int targetW) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getAbsolutePath(), o);
        int s = 1;
        while (o.outWidth / (s * 2) >= targetW) s *= 2;
        BitmapFactory.Options o2 = new BitmapFactory.Options();
        o2.inSampleSize = s;
        o2.inPreferredConfig = Bitmap.Config.RGB_565;
        return BitmapFactory.decodeFile(f.getAbsolutePath(), o2);
    }

    /** Выставляет превью в картинку; пока оно грузится (или его нет), поверх лежит placeholder с названием. */
    void loadCover(final String path, final ImageView img, final View placeholder, final int targetW) {
        if (path == null || h == null) return;
        img.setTag(path);
        Bitmap cached = coverCache.get(path);
        if (cached != null) {
            img.setImageBitmap(cached);
            placeholder.setVisibility(View.GONE);
            return;
        }
        if (noCover.contains(path)) return;
        if (coverPool == null) coverPool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            coverPool.execute(new Runnable() {
                @Override public void run() {
                    Bitmap bm = null;
                    try {
                        File f = coverFile(path);
                        if (f != null) bm = decodeCover(f, targetW);
                        if (bm == null) bm = embeddedCover(path, targetW);
                    } catch (Throwable t) { }
                    final Bitmap fb = bm;
                    h.post(new Runnable() {
                        @Override public void run() {
                            if (fb == null) { noCover.add(path); return; }
                            coverCache.put(path, fb);
                            if (path.equals(img.getTag())) {
                                img.setImageBitmap(fb);
                                placeholder.setVisibility(View.GONE);
                            }
                        }
                    });
                }
            });
        } catch (Throwable t) { }
    }

    // ---------------------------------------------------------- удаление песен

    /** Без подтверждения: файл уходит в «Удалённые», оттуда его возвращает «↩»; уже из «Удалённых» удаляется насовсем. */
    public void askDelete(final Context actCtx, final int i) {
        deleteTrack(i);
    }

    /** Удалить трек: файл переезжает в видимую подпапку «Удалённые» рядом с ним (список «🗑 Удалённые»); уже удалённый удаляется насовсем. */
    private void deleteTrack(final int i) {
        if (i < 0 || i >= tracks.size() || appCtx == null) return;
        Track t = tracks.get(i);
        deleteTrackNow(i, !isTrashed(t) && trashMove(t, false));
    }

    /** moved: файл уже перемещён в «Удалённые»; иначе файл удаляется насовсем. */
    private void deleteTrackNow(int i, boolean moved) {
        if (i < 0 || i >= tracks.size() || appCtx == null) return;
        Track t = tracks.get(i);
        boolean wasCur = (i == cur);
        int[] q0 = queue;
        int qp = (q0 != null && wasCur) ? queuePos(q0) : -1;
        if (moved) {
            StringBuilder lists = new StringBuilder();
            String u = t.uri.toString();
            for (String[] e : plLoad(PL_LATER)) if (e[0].equals(u)) { lists.append('L'); break; }
            for (String[] e : plLoad(PL_FAV)) if (e[0].equals(u)) { lists.append('F'); break; }
            File f = new File(t.path);                // после переноса через медиатеку t.path ещё старый
            trashLogAdd(u, lists.toString(), isTrashed(t) ? t.path : new File(new File(f.getParentFile(), TRASH_DIR), f.getName()).getPath());
        } else {
            try {
                if (!removeFile(t)) throw new Exception("система отказала");
            } catch (Throwable th) {
                toast("Не удалось удалить");
                speak("Не удалось удалить");
                return;
            }
        }
        tracks.remove(i);
        plPurge(t);
        if (q0 != null) {                            // очередь плейлиста: убираем трек и сдвигаем номера
            int[] nq = new int[q0.length];
            int c = 0;
            for (int k = 0; k < q0.length; k++) {
                if (q0[k] == i) continue;
                nq[c++] = q0[k] > i ? q0[k] - 1 : q0[k];
            }
            if (c > 0) {
                int[] cut = new int[c];
                for (int k = 0; k < c; k++) cut[k] = nq[k];
                queue = cut;
            } else {
                queue = null;
            }
        }
        if (wasCur) {
            try {
                if (mp != null) { mp.reset(); prepared = false; }
            } catch (Throwable th) { }
            cur = -1;
            int[] q = queue;
            if (q != null) {
                playAt(q[Math.max(0, qp) % q.length]);
            } else {
                int[] g = generalArray();             // после удаления номера сдвинулись: следующая песня теперь на месте i
                if (g.length > 0) {
                    int pick = g[g.length - 1];
                    for (int k = 0; k < g.length; k++) {
                        if (g[k] >= i) { pick = g[k]; break; }
                    }
                    playAt(pick);
                } else if (!tracks.isEmpty()) {
                    playAt(Math.min(i, tracks.size() - 1));
                } else {
                    afterChange();
                }
            }
        } else {
            if (i < cur) cur--;
        }
        if (moved) loadTracks();                      // файл остался в медиатеке, уже в папке «Удалённые»
        toast(moved ? "Удалено: список «🗑 Удалённые»" : "Удалено насовсем");
        speak("Удалено");
        refreshUiAll();
        if (bottomBar != null) bottomBar.refresh();
    }

    // ---------------------------------------------------------- «Удалённые»: видимая папка и список, без скрытых копий
    //
    // Удаление не стирает файл, а переносит его в подпапку «Удалённые» той же папки (Music/…/Удалённые/): копий нет,
    // места не занимается ни байта сверх файла, папку видно в файловом менеджере. Все файлы из таких папок плеер
    // показывает отдельным списком «🗑 Удалённые», а не в общем списке и не в «Видео». Там же: «↩» возвращает файл на
    // место, «🗑» удаляет насовсем. «↩ Отменить удаление» (кнопка панели, команда пульта) возвращает последний
    // удалённый. Вернувшийся трек получает обратно «Послушать позже» / «Избранное» (место в треке не терялось).

    private static final String TRASH_DIR = "Удалённые";

    private static boolean isTrashed(Track t) {
        return t != null && t.path != null && t.path.contains("/" + TRASH_DIR + "/");
    }

    private int trashCount() {
        int n = 0;
        for (Track t : tracks) if (isTrashed(t)) n++;
        return n;
    }

    /** Запись журнала об этом треке: по адресу или по пути (после пересканирования адрес может смениться). */
    private static boolean sameTrash(String[] e, Track t) {
        return (t.uri != null && e[0].equals(t.uri.toString())) || (e.length > 3 && e[3].equals(t.path));
    }

    /** Номера удалённых треков в tracks: последние удалённые первыми, без записи в журнале в конце. */
    private List<Integer> trashIdx() {
        List<Integer> r = new ArrayList<Integer>();
        for (int i = 0; i < tracks.size(); i++) if (isTrashed(tracks.get(i))) r.add(Integer.valueOf(i));
        final List<String[]> log = trashLog();
        final java.util.HashMap<Integer, Integer> at = new java.util.HashMap<Integer, Integer>();
        for (Integer i : r) {
            int k = log.size() - 1;
            while (k >= 0 && !sameTrash(log.get(k), tracks.get(i.intValue()))) k--;
            at.put(i, Integer.valueOf(k));
        }
        java.util.Collections.sort(r, new java.util.Comparator<Integer>() {
            @Override public int compare(Integer a, Integer b) { return at.get(b).intValue() - at.get(a).intValue(); }
        });
        return r;
    }

    private static String relativeDir(String path) {
        try {
            String root = Environment.getExternalStorageDirectory().getAbsolutePath();
            if (path == null || !path.startsWith(root + "/")) return null;
            String rel = path.substring(root.length() + 1);
            int sl = rel.lastIndexOf('/');
            return sl <= 0 ? null : rel.substring(0, sl + 1);
        } catch (Throwable th) {
            return null;
        }
    }

    /** Перенос файла средствами медиатеки (номер и адрес трека не меняются): в «Удалённые» или обратно. */
    private boolean trashMove(Track t, boolean back) {
        if (t == null || t.uri == null || t.id < 0 || t.path == null || appCtx == null) return false;
        String rel = relativeDir(t.path);
        if (rel == null || "file".equals(t.uri.getScheme()) || Build.VERSION.SDK_INT < 29) return fileMove(t, back);
        String target;
        if (back) {
            String tail = TRASH_DIR + "/";
            if (!rel.endsWith(tail) || rel.length() == tail.length()) return false;
            target = rel.substring(0, rel.length() - tail.length());
        } else {
            target = rel + TRASH_DIR + "/";
        }
        try {
            android.content.ContentValues cv = new android.content.ContentValues();
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, target);
            return appCtx.getContentResolver().update(t.uri, cv, null, null) > 0;
        } catch (Throwable th) {
            return false;
        }
    }

    /** Журнал удалений (старые первыми): строки «адрес трека, списки L/F, в которых он был, время удаления в мс». */
    private List<String[]> trashLog() {
        List<String[]> r = new ArrayList<String[]>();
        SharedPreferences p = prefs();
        if (p == null) return r;
        for (String line : p.getString("trash_log", "").split("\n")) {
            if (line.length() == 0) continue;
            String[] f = line.split("\t", -1);
            if (f.length >= 2) r.add(f);
        }
        return r;
    }

    private void trashLogSave(List<String[]> l) {
        SharedPreferences p = prefs();
        if (p == null) return;
        StringBuilder sb = new StringBuilder();
        int from = Math.max(0, l.size() - 2000);
        for (int i = from; i < l.size(); i++) {
            String[] e = l.get(i);
            sb.append(clean(e[0])).append('\t').append(clean(e[1])).append('\t').append(e.length > 2 ? clean(e[2]) : "0")
                    .append('\t').append(e.length > 3 ? clean(e[3]) : "").append('\n');
        }
        p.edit().putString("trash_log", sb.toString()).apply();
    }

    private void trashLogAdd(String uri, String lists, String path) {
        List<String[]> l = trashLog();
        for (int i = l.size() - 1; i >= 0; i--) if (l.get(i)[0].equals(uri)) l.remove(i);
        l.add(new String[]{uri, lists, String.valueOf(System.currentTimeMillis()), path});
        trashLogSave(l);
    }

    /** Достаёт из журнала и возвращает списки трека (пусто, если записи нет). */
    private String trashLogTake(Track t) {
        List<String[]> l = trashLog();
        String lists = "";
        for (int i = l.size() - 1; i >= 0; i--) {
            if (sameTrash(l.get(i), t)) { lists = l.get(i)[1]; l.remove(i); }
        }
        trashLogSave(l);
        return lists;
    }

    /**
     * Срок хранения: удалённые старше N дней (настройка «Хранить удалённые», от 1 до 7) удаляются насовсем.
     * Срок идёт от времени удаления из журнала; у записей без времени (удалено старой версией) он начинается сейчас.
     */
    private void purgeTrash() {
        if (appCtx == null || tracks.isEmpty()) return;
        List<String[]> l = trashLog();
        if (l.isEmpty()) return;
        SharedPreferences p = prefs();
        int days = p == null ? 7 : Math.max(1, Math.min(7, p.getInt("trash_days", 7)));
        long now = System.currentTimeMillis();
        long limit = now - days * 86400000L;
        boolean changed = false;
        for (int k = l.size() - 1; k >= 0; k--) {
            String[] e = l.get(k);
            long at = 0;
            try { at = e.length > 2 ? Long.parseLong(e[2]) : 0; } catch (Throwable th) { at = 0; }
            if (at <= 0) {
                l.set(k, new String[]{e[0], e[1], String.valueOf(now)});
                changed = true;
                continue;
            }
            if (at > limit) continue;
            Track t = null;
            for (Track x : tracks) {
                if (isTrashed(x) && x.uri != null && sameTrash(e, x)) { t = x; break; }
            }
            if (t != null) {
                try { removeFile(t); } catch (Throwable th) { continue; }
                plPurge(t);
            }
            l.remove(k);
            changed = true;
        }
        if (changed) trashLogSave(l);
    }

    /** Вернуть удалённый трек на прежнее место. */
    private void restoreTrashed(Track t) {
        if (t == null || t.uri == null) return;
        String title = t.title;
        String[] was = {t.uri.toString(), "", "", t.path};   // до переноса: потом путь и адрес могут смениться
        if (!trashMove(t, true)) {
            toast("Не удалось вернуть");
            speak("Не удалось вернуть");
            return;
        }
        Track before = new Track();
        before.uri = Uri.parse(was[0]);
        before.path = was[3];
        String lists = trashLogTake(before);
        String u = t.uri.toString();                       // у файла, перенесённого переименованием, адрес сменился
        loadTracks();
        int ti = -1;
        for (int i = 0; i < tracks.size(); i++) {
            Track x = tracks.get(i);
            if (x.uri != null && x.uri.toString().equals(u)) { ti = i; break; }
        }
        if (ti >= 0) {
            Track r = tracks.get(ti);
            String[] en = new String[]{u, r.title, r.artist};
            for (int k = 0; k < lists.length(); k++) {
                String key = lists.charAt(k) == 'L' ? PL_LATER : PL_FAV;
                List<String[]> pl = plLoad(key);
                boolean has = false;
                for (String[] x : pl) if (sameEntry(x, en)) { has = true; break; }
                if (!has) { pl.add(en); plSave(key, pl); }
            }
        }
        refreshUiAll();
        if (bottomBar != null) bottomBar.refresh();
        toast("↩ Возвращено: " + title);
        speak("Возвращено");
    }

    /** «Отменить удаление»: возвращается последний удалённый трек, который ещё лежит в «Удалённых». */
    private void undoDelete() {
        List<String[]> l = trashLog();
        for (int k = l.size() - 1; k >= 0; k--) {
            for (Track t : tracks) {
                if (isTrashed(t) && t.uri != null && sameTrash(l.get(k), t)) {
                    restoreTrashed(t);
                    return;
                }
            }
        }
        List<Integer> ti = trashIdx();                    // журнала нет (файлы положили в «Удалённые» сами): берём первый в списке
        if (!ti.isEmpty()) { restoreTrashed(tracks.get(ti.get(0).intValue())); return; }
        toast("Нечего возвращать");
        speak("Нечего возвращать");
    }

    /** Играть удалённые, начиная с выбранной (список «🗑 Удалённые»). */
    void playFromTrash(int idx) {
        List<Integer> ti = trashIdx();
        int[] arr = new int[ti.size()];
        for (int i = 0; i < arr.length; i++) arr[i] = ti.get(i).intValue();
        if (idx == cur && listSrc == 2 && mp != null && prepared) { toggle(); return; }
        queue = arr;
        listSrc = 2;
        playAt(idx);
    }

    // ---------------------------------------------------------- закладка: нажатие ставит, следующее переходит

    private boolean bookmarkSet() {
        SharedPreferences p = prefs();
        return p != null && p.getString("bm_uri", "").length() > 0;
    }

    /** Закладки нет: запоминает трек и место в нём. Закладка есть: переходит к ней (трек и место) и снимает её. */
    private void bookmarkPress() {
        SharedPreferences p = prefs();
        if (p == null) return;
        if (bookmarkSet()) {
            String[] e = new String[]{p.getString("bm_uri", ""), p.getString("bm_title", ""), p.getString("bm_artist", "")};
            int ms = p.getInt("bm_pos", 0);
            p.edit().remove("bm_uri").remove("bm_title").remove("bm_artist").remove("bm_pos").apply();
            int idx = findTrack(e);
            if (idx < 0) {
                speak("Трека закладки нет на устройстве");
            } else {
                int[] q = queue;
                if (q != null) {                             // трека нет в текущем плейлисте: дальше идём по общему списку
                    boolean in = false;
                    for (int x : q) if (x == idx) { in = true; break; }
                    if (!in) { queue = null; listSrc = 0; }
                }
                if (idx == cur && mp != null && prepared) {
                    try {
                        mp.seekTo(ms);
                        if (!mp.isPlaying()) playNow();
                    } catch (Throwable t) { }
                    afterChange();
                } else {
                    playAt(idx);
                    if (ms > 0) resumeTo = ms;
                }
                speak("К закладке");
            }
        } else {
            if (mp == null || !prepared || cur < 0 || cur >= tracks.size() || tracks.get(cur).uri == null) {
                speak("Нечего запоминать");
                return;
            }
            int pos;
            try { pos = mp.getCurrentPosition(); } catch (Throwable t) { speak("Нечего запоминать"); return; }
            Track t = tracks.get(cur);
            p.edit().putString("bm_uri", t.uri.toString()).putString("bm_title", clean(t.title))
                    .putString("bm_artist", clean(t.artist)).putInt("bm_pos", pos).apply();
            speak("Закладка");
        }
        final BottomBar bb = bottomBar;
        if (bb != null && h != null) {
            h.post(new Runnable() {
                @Override public void run() { bb.refresh(); }
            });
        }
    }

    // ---------------------------------------------------------- «Поделиться» (PWA-стиль)

    @Override public List<String> shareMimeTypes() {
        List<String> r = new ArrayList<String>();
        r.add("audio/*");
        r.add(YtVariants.MIME);
        r.add(YtVariants.MIME_VOT);
        return r;
    }

    /**
     * Входящий файл из меню «Поделиться»: добавляем первым в список и сразу играем.
     * Работает, даже если модуль ещё не был проинициализирован службой.
     */
    @Override public boolean onShare(Context ctx, Intent intent) {
        String type = intent.getType();
        if (YtVariants.MIME.equals(type) || YtVariants.MIME_VOT.equals(type)) return YtVariants.submitFromIntent(ctx, intent);
        try {
            if (appCtx == null) {
                appCtx = ctx.getApplicationContext();
                h = new Handler(Looper.getMainLooper());
            }
            Uri stream = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (stream == null || appCtx == null) return false;
            String title = null;
            Cursor c = null;
            try {
                c = ctx.getContentResolver().query(stream,
                        new String[]{MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null);
                if (c != null && c.moveToFirst()) title = c.getString(0);
            } catch (Throwable t) { }
            finally { if (c != null) try { c.close(); } catch (Throwable t) { } }
            if (title == null || title.length() == 0) title = "Из «Поделиться»";
            Track tr = new Track();
            tr.id = -System.currentTimeMillis();
            tr.title = title;
            tr.artist = "Поделиться";
            tr.dur = 0;
            tr.uri = stream;
            tracks.add(0, tr);
            queue = null;
            listSrc = 0;
            ensureSession();
            ensureReceiver();
            playAt(0);
            toast("Играет: " + title);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // ---------------------------------------------------------- место в треке, скорость, наушники

    private boolean resumeOn() {
        SharedPreferences p = prefs();
        return p == null || p.getBoolean("resume", true);
    }

    private LinkedHashMap<String, Integer> posLoad() {
        LinkedHashMap<String, Integer> m = new LinkedHashMap<String, Integer>();
        SharedPreferences p = prefs();
        if (p == null) return m;
        for (String line : p.getString("pos_map", "").split("\n")) {
            int k = line.lastIndexOf('\t');
            if (k <= 0) continue;
            try { m.put(line.substring(0, k), Integer.valueOf(line.substring(k + 1))); } catch (Throwable t) { }
        }
        return m;
    }

    private void posStore(LinkedHashMap<String, Integer> m) {
        SharedPreferences p = prefs();
        if (p == null) return;
        while (m.size() > 300) m.remove(m.keySet().iterator().next());
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Integer> e : m.entrySet()) {
            sb.append(e.getKey()).append('\t').append(e.getValue()).append('\n');
        }
        p.edit().putString("pos_map", sb.toString()).apply();
    }

    /** Запомнить, где остановились в текущем треке; если почти дослушали или только начали, место забывается. */
    private void rememberPos() {
        if (!resumeOn() || mp == null || !prepared || cur < 0 || cur >= tracks.size()) return;
        Uri u = tracks.get(cur).uri;
        if (u == null) return;
        try {
            int pos = mp.getCurrentPosition();
            int dur = mp.getDuration();
            LinkedHashMap<String, Integer> m = posLoad();
            String key = u.toString();
            m.remove(key);
            if (dur > 0 && pos > 5000 && pos < dur - 8000) m.put(key, Integer.valueOf(pos));
            posStore(m);
        } catch (Throwable t) { }
    }

    private int savedPos(Track t) {
        if (!resumeOn() || t == null || t.uri == null) return 0;
        Integer v = posLoad().get(t.uri.toString());
        return v == null ? 0 : v.intValue();
    }

    // ---------------------------------------------------------- последний трек каждого списка

    private static String lastKey(int src) { return "last_uri_" + src; }

    /** Запомнить, какой трек играл в списке src (0 все, 1 позже, 2 избранное). */
    private void rememberLast(int src, Track t) {
        SharedPreferences p = prefs();
        if (p == null || t == null || t.uri == null || t.id < 0) return;   // песни из «Поделиться» пропускаем
        p.edit().putString(lastKey(src), t.uri.toString()).apply();
    }

    /** Номер в tracks последнего трека списка src или -1. */
    private int lastIndexFor(int src) {
        SharedPreferences p = prefs();
        String u = p == null ? null : p.getString(lastKey(src), null);
        if (u == null) return -1;
        for (int i = 0; i < tracks.size(); i++) {
            Uri tu = tracks.get(i).uri;
            if (tu != null && tu.toString().equals(u)) return i;
        }
        return -1;
    }

    /** Позиция записи в плейлисте key, которая соответствует последнему треку списка src, или -1. */
    private int lastPosInList(String key, int src) {
        int li = lastIndexFor(src);
        if (li < 0) return -1;
        List<String[]> pl = plLoad(key);
        for (int i = 0; i < pl.size(); i++) if (findTrack(pl.get(i)) == li) return i;
        return -1;
    }

    private float speed() {
        SharedPreferences p = prefs();
        return p == null ? 1f : p.getFloat("speed", 1f);
    }

    private void applySpeed() {
        try {
            if (mp != null && prepared) {
                boolean was = mp.isPlaying();
                PlaybackParams pp = mp.getPlaybackParams();
                pp.setSpeed(speed());
                mp.setPlaybackParams(pp);
                if (!was) mp.pause();               // смена скорости на паузе не должна запускать воспроизведение
            }
        } catch (Throwable t) { }
    }

    /** Скорость меняется шагом 0,1 от 0,5 до 2,5, запоминается и озвучивается числом. */
    private void setSpeed(float v) {
        v = Math.max(0.5f, Math.min(2.5f, Math.round(v * 10f) / 10f));
        SharedPreferences p = prefs();
        if (p != null) p.edit().putFloat("speed", v).apply();
        applySpeed();
        speak(String.format(Locale.getDefault(), "%.1f", v));
    }

    /** Постоянный режим: после каждого завершённого трека остановиться, не переходя к следующему. */
    private boolean stopAfterEach() {
        SharedPreferences p = prefs();
        return p != null && p.getBoolean("stop_after_each", false);
    }

    private void toggleAutoDelete() {
        SharedPreferences p = prefs();
        if (p == null) return;
        boolean enabled = !p.getBoolean("auto_delete", false);
        p.edit().putBoolean("auto_delete", enabled).apply();
        if (!enabled) clearPendingDelete();
        speak(enabled ? "Автоудаление включено" : "Автоудаление выключено");
        refreshUiHead();
    }

    private void toggleStopAfter() {
        SharedPreferences p = prefs();
        if (p == null) return;
        boolean enabled = !p.getBoolean("stop_after_each", false);
        p.edit().putBoolean("stop_after_each", enabled).apply();
        speak(enabled ? "Остановка после каждой песни включена" : "Автопереход включён");
        refreshUiHead();
    }

    /** Обратный порядок: «вперёд» идёт к предыдущей песне списка, а доиграв трек, плеер берёт предыдущую. */
    private boolean reverseOn() {
        SharedPreferences p = prefs();
        return p != null && p.getBoolean("reverse", false);
    }

    /** Переключатель «обратный порядок»: кнопка на экране, настройка или кнопка геймпада; результат озвучивается. */
    private void toggleReverse() {
        SharedPreferences p = prefs();
        if (p == null) return;
        boolean now = !p.getBoolean("reverse", false);
        p.edit().putBoolean("reverse", now).apply();
        refreshUiHead();
        speak(now ? "Обратный порядок включён" : "Обычный порядок");
    }

    private static final int[] SEEK_STEPS = {5, 10, 15, 20, 30, 45, 60, 90, 120};

    /** Шаг перемотки в секундах (настройка seek_step, по умолчанию 10). */
    private int seekStepSec() {
        SharedPreferences p = prefs();
        int v = p == null ? 10 : p.getInt("seek_step", 10);
        return Math.max(1, Math.min(600, v));
    }

    private int seekStepMs() {
        return seekStepSec() * 1000;
    }

    private static String ruSeconds(int n) {
        int m100 = n % 100;
        int m10 = n % 10;
        if (m100 >= 11 && m100 <= 14) return "секунд";
        if (m10 == 1) return "секунда";
        if (m10 >= 2 && m10 <= 4) return "секунды";
        return "секунд";
    }

    /** Кнопка геймпада: шаг перемотки на ступень больше (dir = 1) или меньше (dir = -1); ступени 5-120 с, значение озвучивается. */
    private void changeSeekStep(int dir) {
        int cur = seekStepSec();
        int next = cur;
        if (dir > 0) {
            for (int i = 0; i < SEEK_STEPS.length; i++) {
                if (SEEK_STEPS[i] > cur) { next = SEEK_STEPS[i]; break; }
            }
        } else {
            for (int i = SEEK_STEPS.length - 1; i >= 0; i--) {
                if (SEEK_STEPS[i] < cur) { next = SEEK_STEPS[i]; break; }
            }
        }
        SharedPreferences p = prefs();
        if (p != null) p.edit().putInt("seek_step", next).apply();
        speak(next + " " + ruSeconds(next));
    }

    private BroadcastReceiver noisyRx;
    private AudioDeviceCallback devCb;
    private long devCbSince;

    /** Пауза при отключении наушников и пуск при подключении (оба пункта включаются в настройках). */
    private void ensureHeadset() {
        Context c = appCtx;
        if (c == null) return;
        if (noisyRx == null) {
            noisyRx = new BroadcastReceiver() {
                @Override public void onReceive(Context ctx, Intent intent) {
                    SharedPreferences p = prefs();
                    if (p == null || p.getBoolean("unplug_pause", true)) pause();
                }
            };
            try { c.registerReceiver(noisyRx, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)); }
            catch (Throwable t) { noisyRx = null; }
        }
        if (devCb == null) {
            try {
                AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
                devCb = new AudioDeviceCallback() {
                    @Override public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
                        if (SystemClock.uptimeMillis() - devCbSince < 1500) return;   // первый вызов сразу после подписки: уже подключённые
                        SharedPreferences p = prefs();
                        if (p == null || !p.getBoolean("plug_play", false)) return;
                        boolean headset = false;
                        for (AudioDeviceInfo d : added) {
                            int t = d.getType();
                            if (d.isSink() && (t == AudioDeviceInfo.TYPE_WIRED_HEADSET || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                                    || t == AudioDeviceInfo.TYPE_USB_HEADSET || t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)) {
                                headset = true;
                            }
                        }
                        try {
                            if (headset && mp != null && prepared && !mp.isPlaying()) toggle();
                        } catch (Throwable t) { }
                    }
                };
                devCbSince = SystemClock.uptimeMillis();
                if (am != null) am.registerAudioDeviceCallback(devCb, h);
            } catch (Throwable t) { devCb = null; }
        }
    }

    private void releaseHeadset() {
        Context c = appCtx;
        if (c == null) return;
        try { if (noisyRx != null) c.unregisterReceiver(noisyRx); } catch (Throwable t) { }
        noisyRx = null;
        try {
            AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
            if (am != null && devCb != null) am.unregisterAudioDeviceCallback(devCb);
        } catch (Throwable t) { }
        devCb = null;
    }

    // ---------------------------------------------------------- плейлисты: «Послушать позже» и «Избранное»

    private static String clean(String s) {
        return s == null ? "" : s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }

    /** Записи плейлиста: {uri или "-", название, исполнитель}. */
    private List<String[]> plLoad(String key) {
        List<String[]> r = new ArrayList<String[]>();
        SharedPreferences p = prefs();
        if (p == null) return r;
        for (String line : p.getString(key, "").split("\n")) {
            if (line.length() == 0) continue;
            String[] f = line.split("\t", -1);
            if (f.length >= 3) r.add(new String[]{f[0], f[1], f[2]});
        }
        return r;
    }

    private void plSave(String key, List<String[]> l) {
        SharedPreferences p = prefs();
        if (p == null) return;
        StringBuilder sb = new StringBuilder();
        for (String[] e : l) {
            sb.append(clean(e[0])).append('\t').append(clean(e[1])).append('\t').append(clean(e[2])).append('\n');
        }
        p.edit().putString(key, sb.toString()).apply();
    }

    private static boolean sameEntry(String[] a, String[] b) {
        if (!a[0].equals("-") && a[0].equals(b[0])) return true;
        return a[1].equalsIgnoreCase(b[1]) && a[2].equalsIgnoreCase(b[2]);
    }

    /** Убрать запись из плейлиста: трек, если он больше ни в одном плейлисте, снова виден в общем списке. */
    void plRemove(String key, int pos) {
        List<String[]> l = plLoad(key);
        if (pos >= 0 && pos < l.size()) {
            l.remove(pos);
            plSave(key, l);
        }
    }

    int plCount(String key) {
        return plLoad(key).size();
    }

    /** Что сейчас слушаем: свой трек, а если свой не играет, то трек чужого плеера (по названию и исполнителю). */
    private String[] currentEntry() {
        if (isPlaying()) return ownEntry();
        if (remoteAny()) {
            MediaController ext = externalTarget();
            if (ext != null) {
                PlaybackState ps = ext.getPlaybackState();
                MediaMetadata md = ext.getMetadata();
                if (md != null && ps != null && ps.getState() == PlaybackState.STATE_PLAYING) {
                    String title = md.getString(MediaMetadata.METADATA_KEY_TITLE);
                    String artist = md.getString(MediaMetadata.METADATA_KEY_ARTIST);
                    if (artist == null) artist = md.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
                    if (title != null && title.length() > 0) {
                        return new String[]{"-", title, artist == null ? "" : artist};
                    }
                }
            }
        }
        if (mp != null && prepared) return ownEntry();
        return null;
    }

    private String[] ownEntry() {
        if (cur < 0 || cur >= tracks.size()) return null;
        Track t = tracks.get(cur);
        return new String[]{t.uri == null ? "-" : t.uri.toString(), t.title, t.artist};
    }

    /**
     * Кнопка геймпада: текущий трек переносится в плейлист (из общего списка он пропадает). Отклик: «позже» и
     * «избранное» звучат по-разному, повтор и «нечего добавлять» тоже.
     */
    private void addCurrentTo(String key) {
        String[] e = currentEntry();
        if (e == null) { speak("Сейчас ничего не играет"); return; }
        List<String[]> l = plLoad(key);
        for (String[] x : l) {
            if (sameEntry(x, e)) { speak(key.equals(PL_FAV) ? "Уже в избранном" : "Уже в списке «Послушать позже»"); return; }
        }
        l.add(e);
        plSave(key, l);
        speak(key.equals(PL_FAV) ? "Добавлено в избранное" : "Добавлено в «Послушать позже»");
        refreshUiAll();
    }

    /** Номер трека в библиотеке для записи плейлиста (по адресу, затем по названию и исполнителю) или -1. */
    private int findTrack(String[] e) {
        if (!e[0].equals("-")) {
            for (int i = 0; i < tracks.size(); i++) {
                Uri u = tracks.get(i).uri;
                if (u != null && u.toString().equals(e[0])) return i;
            }
        }
        for (int i = 0; i < tracks.size(); i++) {
            Track t = tracks.get(i);
            if (t.title.equalsIgnoreCase(e[1]) && (e[2].length() == 0 || t.artist.equalsIgnoreCase(e[2]))) return i;
        }
        return -1;
    }

    /** Играть плейлист с выбранной записи; дальше «следующий» и «предыдущий» идут по плейлисту. */
    void playFromList(String key, int pos) {
        List<String[]> pl = plLoad(key);
        List<Integer> q = new ArrayList<Integer>();
        int start = -1;
        for (int i = 0; i < pl.size(); i++) {
            int idx = findTrack(pl.get(i));
            if (idx < 0) continue;
            if (i == pos) start = q.size();
            q.add(Integer.valueOf(idx));
        }
        if (start < 0) {
            toast("Этого трека нет на устройстве");
            return;
        }
        int[] arr = new int[q.size()];
        for (int i = 0; i < arr.length; i++) arr[i] = q.get(i).intValue();
        int src = key.equals(PL_FAV) ? 2 : 1;
        if (arr[start] == cur && listSrc == src && mp != null && prepared) { toggle(); return; }   // тап по играющей: пауза/продолжить
        queue = arr;
        listSrc = src;
        playAt(arr[start]);
    }

    /** Играть общий список с выбранной песни. */
    void playFromGeneral(int idx) {
        if (idx == cur && listSrc == 0 && mp != null && prepared) { toggle(); return; }   // тап по играющей: пауза/продолжить
        queue = null;
        listSrc = 0;
        playAt(idx);
    }

    private int firstPlayable(String key) {
        List<String[]> pl = plLoad(key);
        for (int i = 0; i < pl.size(); i++) {
            if (findTrack(pl.get(i)) >= 0) return i;
        }
        return -1;
    }

    private static String listName(int s) {
        return s == 1 ? "Послушать позже" : (s == 2 ? "Избранное" : "Все песни");
    }

    /**
     * Кнопка геймпада: перейти на следующий непустой список (все, позже, избранное) и назвать его. Играет тот трек,
     * на котором остановились в этом списке в прошлый раз (с запомненного места); если его уже нет, то первая песня.
     */
    private void switchList() {
        for (int step = 1; step <= 2; step++) {
            int s = (listSrc + step) % 3;
            if (s == 0) {
                int[] g = generalArray();
                if (g.length == 0) continue;
                int pick = g[0];
                int li = lastIndexFor(0);
                for (int x : g) if (x == li) { pick = x; break; }
                playFromGeneral(pick);
            } else {
                String key = s == 1 ? PL_LATER : PL_FAV;
                int pos = lastPosInList(key, s);
                if (pos < 0) pos = firstPlayable(key);
                if (pos < 0) continue;
                playFromList(key, pos);
            }
            setViewMode(listSrc);
            speak(listName(listSrc));
            return;
        }
        speak("Других списков нет");
    }

    /** Удалённый с устройства трек убираем из обоих плейлистов (по адресу). */
    private void plPurge(Track t) {
        if (t == null || t.uri == null) return;
        String u = t.uri.toString();
        String[] keys = {PL_LATER, PL_FAV};
        for (int k = 0; k < keys.length; k++) {
            List<String[]> l = plLoad(keys[k]);
            boolean changed = false;
            for (int i = l.size() - 1; i >= 0; i--) {
                if (l.get(i)[0].equals(u)) {
                    l.remove(i);
                    changed = true;
                }
            }
            if (changed) plSave(keys[k], l);
        }
    }

    // ---------------------------------------------------------- удалить текущий, озвучить, заблокировать касания

    private long delArmedAt;

    /** Удаление с геймпада: первое нажатие даёт сигнал «подтверди», второе в течение 4 секунд удаляет файл. */
    private void deleteCurrentConfirm() {
        if (cur < 0 || cur >= tracks.size() || mp == null || !prepared) {
            speak("Нечего удалять");
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (delArmedAt != 0 && now - delArmedAt <= 4000) {
            delArmedAt = 0;
            deleteTrack(cur);
            return;
        }
        delArmedAt = now;
        speak("Удалить? Нажми ещё раз");
    }

    private TextToSpeech tts;
    private boolean ttsReady;
    private String ttsPending;
    private final AudioManager.OnAudioFocusChangeListener focusListener = new AudioManager.OnAudioFocusChangeListener() {
        @Override public void onAudioFocusChange(int change) { }
    };

    /** Название трека и после него только число: сколько треков осталось до конца текущего списка. */
    private void sayCurrent() {
        String[] e = currentEntry();
        if (e == null || e[1] == null || e[1].length() == 0) {
            speak("Сейчас ничего не играет");
            return;
        }
        String text = e[1];
        boolean own = !e[0].equals("-") && cur >= 0 && cur < tracks.size();
        if (own) {
            boolean byIdx = queue == null || queue.length == 0;
            int[] q = effectiveQueue();
            int p = queuePos(q);
            boolean rev = reverseOn();
            int left;
            if (p >= 0) {
                left = rev ? p : q.length - 1 - p;
            } else if (byIdx) {
                left = 0;
                for (int k = 0; k < q.length; k++) if (rev ? q[k] < cur : q[k] > cur) left++;
            } else {
                left = q.length;
            }
            text = text + ". " + Math.max(0, left);
        }
        speak(text);
    }

    /** Доля прослушанного текущего трека 0..1: своего, а если свой не играет, то чужого плеера; -1, если узнать нельзя. */
    private float currentFraction() {
        try {
            android.widget.VideoView vv = videoVv;
            if (vv != null) {
                int dur = vv.getDuration();
                if (dur > 0) return Math.max(0f, Math.min(1f, vv.getCurrentPosition() / (float) dur));
                return -1f;
            }
            if (!isPlaying() && remoteAny()) {
                MediaController ext = externalTarget();
                if (ext != null) {
                    MediaMetadata md = ext.getMetadata();
                    PlaybackState ps = ext.getPlaybackState();
                    long dur = md == null ? 0 : md.getLong(MediaMetadata.METADATA_KEY_DURATION);
                    if (dur > 0 && ps != null) {
                        long pos = ps.getPosition();
                        if (ps.getState() == PlaybackState.STATE_PLAYING) {
                            pos += (long) ((SystemClock.elapsedRealtime() - ps.getLastPositionUpdateTime()) * ps.getPlaybackSpeed());
                        }
                        return Math.max(0f, Math.min(1f, pos / (float) dur));
                    }
                    return -1f;
                }
            }
            if (mp != null && prepared) {
                int dur = mp.getDuration();
                if (dur > 0) return Math.max(0f, Math.min(1f, mp.getCurrentPosition() / (float) dur));
            }
        } catch (Throwable t) { }
        return -1f;
    }

    private static String ruPercent(int n) {
        int m100 = n % 100;
        int m10 = n % 10;
        if (m100 >= 11 && m100 <= 14) return "процентов";
        if (m10 == 1) return "процент";
        if (m10 >= 2 && m10 <= 4) return "процента";
        return "процентов";
    }

    /** Нажатие на стик-циферблат: сказать, сколько процентов трека прослушано. */
    private void sayPercent() {
        float f = currentFraction();
        if (f < 0f) {
            speak("Нет данных о треке");
            return;
        }
        int pct = Math.max(0, Math.min(100, Math.round(f * 100f)));
        speak(pct + " " + ruPercent(pct));
    }

    private void speak(String text) {
        Context c = appCtx;
        if (c == null) return;
        ttsPending = text;
        if (tts == null) {
            tts = new TextToSpeech(c, new TextToSpeech.OnInitListener() {
                @Override public void onInit(int status) {
                    ttsReady = status == TextToSpeech.SUCCESS;
                    if (ttsReady && tts != null) {
                        tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                            @Override public void onStart(String id) { }
                            @Override public void onDone(String id) { duckEnd(); }
                            @Override public void onError(String id) { duckEnd(); }
                        });
                    }
                    flushSpeech();
                }
            });
            return;
        }
        if (ttsReady) flushSpeech();
    }

    private void flushSpeech() {
        String text = ttsPending;
        ttsPending = null;
        if (text == null || tts == null || !ttsReady) {
            return;
        }
        boolean cyr = false;
        for (int i = 0; i < text.length(); i++) {
            if (Character.UnicodeBlock.of(text.charAt(i)) == Character.UnicodeBlock.CYRILLIC) {
                cyr = true;
                break;
            }
        }
        try { tts.setLanguage(cyr ? new Locale("ru", "RU") : Locale.getDefault()); } catch (Throwable t) { }
        duckStart();
        try {
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "say");
        } catch (Throwable t) {
            duckEnd();
        }
    }

    /** На время речи приглушаем музыку: свою и чужую. */
    private void duckStart() {
        try {
            AudioManager am = (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                am.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK);
            }
            if (mp != null) mp.setVolume(0.25f, 0.25f);
        } catch (Throwable t) { }
    }

    private void duckEnd() {
        Handler hh = h;
        Runnable r = new Runnable() {
            @Override public void run() {
                try {
                    AudioManager am = (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE);
                    if (am != null) am.abandonAudioFocus(focusListener);
                    if (mp != null) mp.setVolume(1f, 1f);
                } catch (Throwable t) { }
            }
        };
        if (hh != null) hh.post(r); else r.run();
    }

    private View touchShield;
    private ViewGroup shieldParent;
    private WindowManager shieldWm;
    private BroadcastReceiver screenOffRx;

    /**
     * Блокировка касаний до выключения экрана. Поверх всего ставится прозрачный слой, который съедает касания
     * (кнопки геймпада и стики идут как раньше). Снимается сама, когда экран гаснет, поэтому застрять нельзя;
     * повторное нажатие той же кнопки тоже снимает.
     */
    private void toggleTouchLock() {
        if (touchShield != null) {
            unlockTouch();
            speak("Касания разблокированы");
            return;
        }
        Context c = appCtx;
        if (c == null) return;
        try {
            View shield = new View(c);
            shield.setClickable(true);
            shield.setOnTouchListener(new View.OnTouchListener() {
                @Override public boolean onTouch(View v, MotionEvent ev) { return true; }
            });
            if (svc != null) {
                WindowManager wm = (WindowManager) svc.getSystemService(Context.WINDOW_SERVICE);
                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                        WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                        PixelFormat.TRANSLUCENT);
                wm.addView(shield, lp);
                shieldWm = wm;
            } else {
                PlayerView v = boundView;
                if (v == null || !(v.getRootView() instanceof ViewGroup)) {
                    speak("Не удалось заблокировать касания");
                    return;
                }
                ViewGroup root = (ViewGroup) v.getRootView();
                root.addView(shield, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT));
                shieldParent = root;
            }
            touchShield = shield;
            screenOffRx = new BroadcastReceiver() {
                @Override public void onReceive(Context ctx, Intent intent) { unlockTouch(); }
            };
            c.registerReceiver(screenOffRx, new IntentFilter(Intent.ACTION_SCREEN_OFF));
            speak("Касания заблокированы");
        } catch (Throwable t) {
            unlockTouch();
            speak("Не удалось заблокировать касания");
        }
    }

    private void unlockTouch() {
        View shield = touchShield;
        touchShield = null;
        try {
            if (shield != null) {
                if (shieldWm != null) shieldWm.removeView(shield);
                else if (shieldParent != null) shieldParent.removeView(shield);
            }
        } catch (Throwable t) { }
        shieldWm = null;
        shieldParent = null;
        try {
            if (screenOffRx != null && appCtx != null) appCtx.unregisterReceiver(screenOffRx);
        } catch (Throwable t) { }
        screenOffRx = null;
    }

    // ---------------------------------------------------------- пульт: другой плеер

    private String extPkg;
    private long extSeekTarget;
    private long extSeekAt;

    private boolean remoteAny() {
        SharedPreferences p = prefs();
        return p == null || p.getBoolean("remote_any", true);
    }

    private List<MediaController> activeSessions() {
        Context c = appCtx;
        if (c == null) return null;
        try {
            MediaSessionManager msm = (MediaSessionManager) c.getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (msm == null) return null;
            return msm.getActiveSessions(new ComponentName(c, "im.manus.universalhost.CoreNotificationListener"));
        } catch (Throwable t) {
            return null;
        }
    }

    /** Играющий чужой плеер; если никто не играет, тот, которым мы управляли последним (чтобы его можно было продолжить). */
    private MediaController externalTarget() {
        Context c = appCtx;
        List<MediaController> list = activeSessions();
        if (c == null || list == null) return null;
        MediaController remembered = null;
        for (MediaController mc : list) {
            if (c.getPackageName().equals(mc.getPackageName())) continue;
            PlaybackState ps = mc.getPlaybackState();
            if (ps != null && ps.getState() == PlaybackState.STATE_PLAYING) return mc;
            if (extPkg != null && extPkg.equals(mc.getPackageName())) remembered = mc;
        }
        return remembered;
    }

    private boolean routeExternal(String a) {
        if (!remoteAny() || isPlaying()) return false;
        MediaController ext = externalTarget();
        return ext != null && controlExternal(ext, a);
    }

    private boolean controlExternal(MediaController mc, String a) {
        MediaController.TransportControls tc = mc.getTransportControls();
        PlaybackState ps = mc.getPlaybackState();
        boolean playing = ps != null && ps.getState() == PlaybackState.STATE_PLAYING;
        if (a.equals("play_pause")) {
            if (playing) tc.pause(); else tc.play();
        } else if (a.equals("play")) tc.play();
        else if (a.equals("pause")) tc.pause();
        else if (a.equals("next")) tc.skipToNext();
        else if (a.equals("prev")) tc.skipToPrevious();
        else if (a.equals("stop")) tc.stop();
        else if (a.equals("seek_fwd") || a.equals("seek_back")) {
            if (ps != null && (ps.getActions() & PlaybackState.ACTION_SEEK_TO) != 0) {
                long now = SystemClock.elapsedRealtime();
                long pos;
                if (now - extSeekAt < 600) {
                    pos = extSeekTarget;   // при удержании плеер не успевает обновить позицию
                } else {
                    pos = ps.getPosition();
                    if (playing) pos += (long) ((now - ps.getLastPositionUpdateTime()) * ps.getPlaybackSpeed());
                }
                extSeekTarget = Math.max(0, pos + (a.equals("seek_fwd") ? seekStepMs() : -seekStepMs()));
                extSeekAt = now;
                tc.seekTo(extSeekTarget);
            }
        } else return false;
        extPkg = mc.getPackageName();
        return true;
    }

    /** Перемотка на долю трека: своего, а если свой не играет — чужого играющего плеера. */
    private void seekFractionAny(float f) {
        f = Math.max(0f, Math.min(1f, f));
        android.widget.VideoView vv = videoVv;
        if (vv != null) {
            try {
                int dur = vv.getDuration();
                if (dur > 0) vv.seekTo((int) (dur * f));
            } catch (Throwable t) { }
            return;
        }
        if (!isPlaying() && remoteAny()) {
            MediaController ext = externalTarget();
            if (ext != null) {
                try {
                    MediaMetadata md = ext.getMetadata();
                    long dur = md == null ? 0 : md.getLong(MediaMetadata.METADATA_KEY_DURATION);
                    PlaybackState ps = ext.getPlaybackState();
                    if (dur > 0 && ps != null && (ps.getActions() & PlaybackState.ACTION_SEEK_TO) != 0) {
                        ext.getTransportControls().seekTo((long) (dur * f));
                    }
                } catch (Throwable t) { }
                return;
            }
        }
        try {
            if (mp != null && prepared) {
                int dur = mp.getDuration();
                if (dur > 0) {
                    mp.seekTo((int) (dur * f));
                    updateSession();
                }
            }
        } catch (Throwable t) { }
    }

    private void doPerform(String a) {
        if (a == null) return;
        // окно «оставить»: play/пауза и «отменить удаление» с пульта оставляют трек, как кнопка гарнитуры
        if ((a.equals("play_pause") || a.equals("undelete")) && pendActive()) {
            keepPending();
            if (a.equals("undelete") || isPlaying()) return;   // на паузе play/пауза идёт дальше и запускает воспроизведение
        }
        if (a.equals("undelete")) { undoDelete(); return; }
        if (a.equals("bookmark")) { bookmarkPress(); return; }
        if (a.equals("yt_like") || a.equals("yt_sub")) { fbPress(a.equals("yt_like") ? "like" : "sub"); return; }
        if (!a.startsWith("vol_") && videoControl(a)) return;
        if (!a.startsWith("vol_") && routeExternal(a)) return;
        if (a.equals("later")) { addCurrentTo(PL_LATER); return; }
        if (a.equals("fav")) { addCurrentTo(PL_FAV); return; }
        if (a.equals("pl_switch")) { switchList(); return; }
        if (a.equals("reverse")) { toggleReverse(); return; }
        if (a.equals("seek_step_up")) { changeSeekStep(1); return; }
        if (a.equals("seek_step_down")) { changeSeekStep(-1); return; }
        if (a.equals("delete")) { deleteCurrentConfirm(); return; }
        if (a.equals("say")) { sayCurrent(); return; }
        if (a.equals("say_pct")) { sayPercent(); return; }
        if (a.equals("lock")) { toggleTouchLock(); return; }
        if (a.equals("stop_after")) { toggleStopAfter(); return; }
        if (a.equals("auto_delete")) { toggleAutoDelete(); return; }
        if (a.equals("speed_up")) { setSpeed(speed() + 0.1f); return; }
        if (a.equals("speed_down")) { setSpeed(speed() - 0.1f); return; }
        if (a.equals("speed_reset")) { setSpeed(1f); return; }
        if (a.equals("play_pause")) toggle();
        else if (a.equals("prev")) prev();
        else if (a.equals("next")) next();
        else if (a.equals("seek_back")) seekBy(-seekStepMs());
        else if (a.equals("seek_fwd")) seekBy(seekStepMs());
        else if (a.equals("vol_up")) volume(AudioManager.ADJUST_RAISE);
        else if (a.equals("vol_down")) volume(AudioManager.ADJUST_LOWER);
    }

    /** Стоп: пауза и возврат в начало трека. */
    private void stopPlayback() {
        try {
            if (mp != null && prepared) {
                if (mp.isPlaying()) mp.pause();
                mp.seekTo(0);
                afterChange();
            }
        } catch (Throwable t) { }
    }

    private void volume(int direction) {
        Context c = appCtx;
        if (c == null) return;
        AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        if (am != null) am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI);
    }

    // ---------------------------------------------------------- настройки

    @Override public List<SettingItem> getSettingsSchema() {
        List<SettingItem> r = new ArrayList<SettingItem>();
        r.add(SettingItem.section("🎵 Плеер"));
        r.add(SettingItem.slider("seek_step", "⏩ Шаг перемотки, с",
                "Кнопки перемотки и клавиши гарнитуры; с геймпада шаг меняется кнопками «Шаг перемотки»", 5, 120, 5, 10));
        r.add(SettingItem.toggle("newest_first", "🆕 Новые песни сверху",
                "Список по порядку загрузки на устройство; выключено: старые сверху, новые внизу", false));
        r.add(SettingItem.toggle("resume", "📍 Помнить место в треке",
                "Ушёл на другой трек или поставил на паузу: вернёшься туда же", true));
        r.add(SettingItem.toggle("no_auto_next", "⏹ Не переходить к следующему",
                "Трек доиграл: тишина, без перехода дальше", false));
        r.add(SettingItem.toggle("auto_delete", "🗑 Удалять прослушанное",
                "Трек доигран сам, началось следующее: через несколько секунд доигранный удаляется. Нажми play/пауза на наушнике в эти секунды, и трек останется (воспроизведение не прервётся). Избранное не удаляется", false));
        r.add(SettingItem.slider("auto_delete_sec", "⏳ Окно «оставить», с",
                "Сколько секунд после начала следующего трека можно нажать play/пауза, чтобы оставить предыдущий", 5, 60, 5, 20));
        r.add(SettingItem.toggle("unplug_pause", "🎧✕ Пауза, если наушники отключили", "", true));
        r.add(SettingItem.toggle("plug_play", "🎧▶ Играть, когда наушники подключили", "", false));
        r.add(SettingItem.toggle("remote_any", "🔀 Управлять и чужим плеером",
                "Свой плеер не играет: кнопки идут в другой играющий (нужен доступ к уведомлениям)", true));
        r.add(SettingItem.toggle("keep_screen", "💡 Не гасить экран (e-ink)",
                "Пока открыто окно плеера: стики и кнопки приходят в него", true));
        r.add(SettingItem.toggle("tiles_one", "🖼 Плитки в один ряд (крупные)",
                "Выключено: по две плитки в ряд", false));
        r.add(SettingItem.toggle("hide_status", "📵 Скрыть строку состояния",
                "Пока открыто окно плеера; смахнуть от верхнего края, чтобы показать на секунду", true));
        r.add(SettingItem.toggle("link_last_profile", "🔗 Ссылки: в последнем выбранном профиле",
                "Нажатие на 🔗 открывает страницу в профиле, который был выбран в браузере последним; выключено: в профиле активной вкладки", false));
        r.add(SettingItem.slider("trash_days", "🗑 Хранить удалённые (дней)",
                "Файлы из списка «Удалённые» через столько дней удаляются насовсем (от 1 до 7). Очистка идёт при открытии плеера", 1, 7, 1, 7));
        r.add(SettingItem.toggle("yt_fb", "📤 YouTube: отмечать просмотренное",
                "Ролик слушали или смотрели от 30 секунд: при сети он попадает в историю YouTube", true));
        r.add(SettingItem.slider("yt_fb_profile", "👤 Профиль браузера для отметок",
                "Номер профиля (1 — основной), в котором выполнен вход в YouTube", 1, 6, 1, 1));
        r.add(SettingItem.action("yt_fb_send", "📤 Отправить сейчас, в очереди: " + (fbLoad().size() + fbActs().size()), ""));
        r.add(SettingItem.section("🎧 Загрузка YouTube"));
        r.add(SettingItem.toggle("auto_mode", "🤖 Загружать автоматически",
                "Включено: ссылки качаются сами, как только есть подходящая сеть. Выключено: ссылки ждут в списке «Загрузка», пока не нажмёшь на плитку.", true));
        r.add(SettingItem.toggle("wifi_only", "📶 Только по Wi-Fi",
                "Мобильная сеть не используется: ссылки ждут Wi-Fi.", false));
        r.add(SettingItem.text("max_dl", "⬇ Одновременных загрузок",
                "Сколько роликов качается с YouTube сразу (1–10). Перевод Яндекса идёт без ограничения, очистка «эээ» всегда по одной.", "3"));
        r.add(SettingItem.text("video_height", "🎞 Высота видео для кнопки 🎬",
                "Видео с переводом качается не выше этой высоты, пикселей (144–2160, обычно 720). Нужен формат H.264: другие в mp4 без перекодирования не кладутся.", "720"));
        r.add(SettingItem.text("lang", "🌐 Язык дорожки", "Код языка: ru, en, uk.", "ru"));
        r.add(SettingItem.choice("storage", "💾 Куда сохранять",
                "Память телефона или SD-карта (карта должна быть подключена, приложению нужен доступ ко всем файлам). Если выбрана карта, а её нет, ссылки остаются в списке.",
                Arrays.asList("📱 Память телефона", "💾 SD-карта"), 0));
        r.add(SettingItem.text("out_dir", "📁 Папка", "Одна папка для оригинала, дубляжа и перевода, внутри выбранного места. Рядом с аудио кладутся превью и ссылка.", "Music/YouTube"));
        r.add(SettingItem.section("🧩 Зависимости"));
        r.add(SettingItem.action("dep_newpipe", "🧩 NewPipe (YouTube): " + depState(Deps.NEWPIPE),
                "Скачать или обновить библиотеку из релиза. Нужна для загрузки дорожек: без неё ссылки ждут в списке. Новая версия вступает сразу."));
        addDepDelete(r, "del_newpipe", "NewPipe", Deps.NEWPIPE);
        r.add(SettingItem.toggle("clean_fillers", "🧹 Вырезать «эээ» из русского оригинала",
                "Включено: после загрузки русского оригинала «эээ» вырезаются выбранным ниже движком. Вариант 🧹 в меню долгого нажатия на 🔗 вырезает «эээ» в любом случае. Если движок не скачался или нашёл слишком много, файл остаётся как есть.", true));
        r.add(SettingItem.choice("clean_engine", "🧪 Движок очистки «эээ»",
                "Работает только выбранный: остальные в память не загружаются, их можно удалить кнопками ниже. Uhm: модель на английском, для русской речи перенос. Steady: без модели, ищет долгие ровные гласные, от языка не зависит; ошибается на протянутых словах. GigaAM: русское распознавание речи (модель около 230 МБ, нужна память и время), ищет провалы между словами, где есть голос.",
                Arrays.asList("Uhm (модель)", "Steady (ровные гласные)", "GigaAM (русская речь)"), 0));
        r.add(SettingItem.action("dep_uhm", "🧩 Uhm («эээ»): " + depState(Deps.UHM),
                "Скачать или обновить библиотеку из релиза (большой файл, лучше по Wi-Fi). Обновление вступает после перезапуска приложения."));
        addDepDelete(r, "del_uhm", "Uhm", Deps.UHM);
        r.add(SettingItem.action("dep_steady", "🧩 Steady («эээ»): " + depState(Deps.STEADY),
                "Скачать или обновить лёгкую библиотеку из релиза (без модели, меньше мегабайта)."));
        addDepDelete(r, "del_steady", "Steady", Deps.STEADY);
        r.add(SettingItem.action("dep_gigaam", "🧩 GigaAM («эээ»): " + depState(Deps.GIGAAM),
                "Скачать или обновить библиотеку из релиза. Саму модель русской речи (около 230 МБ) программа скачает при первой очистке, лучше по Wi-Fi. Обновление вступает после перезапуска приложения."));
        addDepDelete(r, "del_gigaam", "GigaAM и модель", Deps.GIGAAM);
        r.add(SettingItem.section("🗣 Перевод Яндекса"));
        if (appCtx != null) r.addAll(YtPipeline.votSettings(appCtx));
        r.add(SettingItem.section("⚙"));
        r.add(SettingItem.action("pin", "📌 Ярлык на рабочий стол", ""));
        return r;
    }

    private String depState(String name) {
        return appCtx == null ? "" : Deps.state(appCtx, name);
    }

    /** Кнопка «удалить зависимость» показывается, только пока она скачана. */
    private void addDepDelete(List<SettingItem> r, String key, String title, String dep) {
        if (appCtx == null || !Deps.installed(appCtx, dep)) return;
        r.add(SettingItem.action(key, "🗑 Удалить " + title + " (" + depState(dep) + ")",
                "Стирает файлы с телефона. Скачать снова можно кнопкой выше. Нативный код Uhm, уже загруженный в этом запуске, освободится после перезапуска приложения."));
    }

    /** Настройки загрузки YouTube: то, что раньше делал модуль «YouTube аудио». true: ключ разобран. */
    private boolean ytSettingChanged(String key) {
        if (appCtx == null || key == null) return false;
        if ("dep_newpipe".equals(key)) { Deps.updateAsync(appCtx, Deps.NEWPIPE); return true; }
        if ("dep_uhm".equals(key)) { Deps.updateAsync(appCtx, Deps.UHM); return true; }
        if ("dep_steady".equals(key)) { Deps.updateAsync(appCtx, Deps.STEADY); return true; }
        if ("dep_gigaam".equals(key)) { Deps.updateAsync(appCtx, Deps.GIGAAM); return true; }
        if ("del_gigaam".equals(key)) { Deps.deleteAsync(appCtx, Deps.GIGAAM); return true; }
        if ("del_newpipe".equals(key)) { Deps.deleteAsync(appCtx, Deps.NEWPIPE); return true; }
        if ("del_uhm".equals(key)) { Deps.deleteAsync(appCtx, Deps.UHM); return true; }
        if ("del_steady".equals(key)) { Deps.deleteAsync(appCtx, Deps.STEADY); return true; }
        if (key.startsWith("vot_")) { YtPipeline.votSettingChanged(appCtx, key); return true; }
        if ("auto_mode".equals(key) || "wifi_only".equals(key)) { YtAudioQueue.get(appCtx).tryDrain(); return true; }
        return false;
    }

    @Override public void onSettingChanged(String key) {
        if (ytSettingChanged(key)) return;
        if ("yt_fb_send".equals(key)) { fbFlush(true); return; }
        if ("pin".equals(key)) {
            try { im.manus.universalhost.ModuleShortcuts.pin(appCtx, this); }
            catch (Throwable t) { }
        } else if ("remote_any".equals(key)) {
            if (!remoteAny()) ensureSession();
        } else if ("auto_delete".equals(key)) {
            if (!autoDeleteOn()) clearPendingDelete();
        } else if ("newest_first".equals(key)) {
            loadTracks();                            // новый порядок списка; текущий трек находится по id
            refreshUiAll();
        } else if ("keep_screen".equals(key)) {
            final PlayerView v = boundView;          // применяем к открытому окну сразу, а не при следующем открытии
            if (v != null && h != null) {
                h.post(new Runnable() {
                    @Override public void run() { v.applyKeepScreen(); }
                });
            }
        } else if ("hide_status".equals(key)) {
            final PlayerView sv = boundView;
            if (sv != null && h != null) {
                h.post(new Runnable() {
                    @Override public void run() { sv.applyStatusBar(); }
                });
            }
        } else if ("tiles_one".equals(key)) {
            coverCache.evictAll();                   // превью перечитаются в другом размере
            noCover.clear();
            refreshUiAll();
        }
    }

    /** Главное окно плеера (отдельная карточка в недавних): сетка треков и плейлисты сверху; настройки остаются в хосте. */
    @Override public View createMainView(Context context) {
        if (appCtx == null) {
            appCtx = context.getApplicationContext();
            h = new Handler(Looper.getMainLooper());
        }
        PlayerView pv = new PlayerView(context);
        mainView = pv;
        return pv;
    }

    private PlayerView mainView;
    private BottomBar bottomBar;

    @Override public View createBottomBar(Context context) {
        BottomBar b = new BottomBar(context);
        bottomBar = b;
        return b;
    }

    // ---------------------------------------------------------- нижняя панель главного окна
    //
    // Сколько кнопок поместится по ширине, столько их и будет. Каждая назначается долгим нажатием: список песен,
    // «найти новые», переключатель настройки или любое действие геймпада. Пустая кнопка («＋») открывает выбор
    // по нажатию. Назначения лежат в настройках модуля (bar_0, bar_1, ...).

    /** Переключатели настроек для кнопок панели: ключ, название, значение по умолчанию. */
    private static final String[][] BAR_TOGGLES = {
            {"newest_first", "🆕 Новые песни сверху", "0"},
            {"resume", "📍 Помнить место в треке", "1"},
            {"unplug_pause", "🎧✕ Пауза, если наушники отключили", "1"},
            {"plug_play", "🎧▶ Играть, когда наушники подключили", "0"},
            {"keep_screen", "💡 Не гасить экран", "1"},
            {"tiles_one", "🖼 Плитки в один ряд", "0"},
            {"hide_status", "📵 Скрыть строку состояния", "1"},
            {"link_last_profile", "🔗 Ссылки: в последнем выбранном профиле", "0"},
    };
    private static final String[] BAR_DEFAULTS = {"list:0", "list:1", "list:2", "list:3", "scan", "list:4"};
    private static final String[] BAR_LISTS = {"♫ Все песни", "🕓 Послушать позже", "⭐ Избранное", "🎬 Видео", "⬇ Загрузка", "🗑 Удалённые"};

    /** Все варианты назначения: {id, название}. Первый пункт делает кнопку пустой. */
    private List<String[]> barOptions() {
        List<String[]> o = new ArrayList<String[]>();
        o.add(new String[]{"", "＋ Пусто"});
        for (int i = 0; i < BAR_LISTS.length; i++) o.add(new String[]{"list:" + i, BAR_LISTS[i]});
        o.add(new String[]{"scan", "🔄 Найти новые песни"});
        for (String[] t : BAR_TOGGLES) o.add(new String[]{"tog:" + t[0], t[1]});
        for (String[] a : ACTIONS) o.add(new String[]{a[0], a[1]});
        return o;
    }

    private String barLabel(String id) {
        for (String[] o : barOptions()) if (o[0].equals(id)) return o[1];
        return id;
    }

    private String barSlotId(int i) {
        SharedPreferences p = prefs();
        String v = p == null ? null : p.getString("bar_" + i, null);
        if (v != null) return v;
        return i < BAR_DEFAULTS.length ? BAR_DEFAULTS[i] : "";
    }

    private static String firstToken(String label) {
        int sp = label.indexOf(' ');
        return sp > 0 ? label.substring(0, sp) : label;
    }

    private boolean barToggleOn(String key) {
        SharedPreferences p = prefs();
        for (String[] t : BAR_TOGGLES) {
            if (t[0].equals(key)) return p != null ? p.getBoolean(key, "1".equals(t[2])) : "1".equals(t[2]);
        }
        return false;
    }

    private void barTap(Context ctx, int slot) {
        String id = barSlotId(slot);
        if (id.length() == 0) { barAssign(ctx, slot); return; }
        if (id.startsWith("list:")) {
            PlayerView v = mainView;
            if (v != null) v.setMode(id.charAt(5) - '0');
        } else if (id.equals("scan")) {
            scanNewFiles();
        } else if (id.startsWith("tog:")) {
            String key = id.substring(4);
            SharedPreferences p = prefs();
            if (p != null) {
                boolean now = !barToggleOn(key);
                p.edit().putBoolean(key, now).apply();
                onSettingChanged(key);
                toast(firstToken(barLabel(id)) + (now ? " вкл" : " выкл"));
            }
        } else {
            doPerform(id);
        }
        if (bottomBar != null) bottomBar.refresh();
    }

    private int barCount() {
        SharedPreferences p = prefs();
        int v = p == null ? -1 : p.getInt("bar_count", -1);
        return v >= 0 ? Math.min(v, 80) : BAR_DEFAULTS.length;
    }

    private void barPut(int slot, String id) {
        SharedPreferences p = prefs();
        if (p != null) p.edit().putString("bar_" + slot, id).apply();
    }

    /** Убрать кнопку: следующие сдвигаются влево. */
    private void barRemove(int slot) {
        SharedPreferences p = prefs();
        int n = barCount();
        if (p == null || slot < 0 || slot >= n) return;
        SharedPreferences.Editor ed = p.edit();
        for (int i = slot; i < n - 1; i++) ed.putString("bar_" + i, barSlotId(i + 1));
        ed.putString("bar_" + (n - 1), "");
        ed.putInt("bar_count", n - 1);
        ed.apply();
        if (bottomBar != null) bottomBar.rebuild();
    }

    /** Новая кнопка в конце панели (панель прокручивается, кнопок можно сколько угодно); сразу открывается выбор. */
    private void barAdd(Context ctx) {
        SharedPreferences p = prefs();
        if (p == null) return;
        int n = barCount();
        p.edit().putString("bar_" + n, "").putInt("bar_count", n + 1).apply();
        if (bottomBar != null) bottomBar.rebuild();
        barAssign(ctx, n);
        final BottomBar bb = bottomBar;
        if (bb != null) {
            bb.post(new Runnable() {
                @Override public void run() { bb.fullScroll(View.FOCUS_RIGHT); }
            });
        }
    }

    private void barAssign(final Context ctx, final int slot) {
        final List<String[]> opts = barOptions();
        String[] labels = new String[opts.size() + 1];
        labels[0] = "✕ Убрать кнопку";
        String now = barSlotId(slot);
        int sel = 1;
        for (int i = 0; i < opts.size(); i++) {
            labels[i + 1] = opts.get(i)[1];
            if (opts.get(i)[0].equals(now)) sel = i + 1;
        }
        boolean shown = PanelConfirm.pick(ctx, "Кнопка " + (slot + 1), labels, sel, new PanelConfirm.OnPick() {
            @Override public void pick(int index) {
                if (index == 0) { barRemove(slot); return; }
                barPut(slot, opts.get(index - 1)[0]);
                if (bottomBar != null) bottomBar.refresh();
            }
        });
        if (!shown) toast("Не удалось показать выбор");
    }

    /** Тонкая рамка без заливки: светлая линия с тёмной окантовкой, видна и на светлом, и на тёмном фоне. */
    private static android.graphics.drawable.Drawable frame(Context ctx, int color, int widthDp) {
        android.graphics.drawable.GradientDrawable halo = new android.graphics.drawable.GradientDrawable();
        halo.setColor(0x00000000);
        halo.setStroke(dp(ctx, widthDp + 2), 0xFF000000);
        halo.setCornerRadius(dp(ctx, 8));
        android.graphics.drawable.GradientDrawable line = new android.graphics.drawable.GradientDrawable();
        line.setColor(0x00000000);
        line.setStroke(dp(ctx, widthDp), color);
        line.setCornerRadius(dp(ctx, 8));
        return new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{halo, line});
    }

    /** Подпись с тёмным ореолом: кнопки без фона читаются и на светлом, и на тёмном. */
    static class GlowText extends TextView {
        GlowText(Context c) { super(c); }
        @Override protected void onDraw(android.graphics.Canvas canvas) {
            super.onDraw(canvas);
            super.onDraw(canvas);
            super.onDraw(canvas);
        }
    }

    /** Нижняя панель: прозрачная, кнопки без фона, прокручивается по горизонтали. */
    class BottomBar extends android.widget.HorizontalScrollView {
        private final LinearLayout row;
        private final List<TextView> slots = new ArrayList<TextView>();

        BottomBar(final Context ctx) {
            super(ctx);
            setHorizontalScrollBarEnabled(false);
            setOverScrollMode(View.OVER_SCROLL_NEVER);
            setBackgroundColor(0x00000000);
            float d = ctx.getResources().getDisplayMetrics().density;
            row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            setTag("own_gear");                                  // шестерёнка внутри панели: хост свою не ставит
            addView(row, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            SharedPreferences p = prefs();
            if (p != null && p.getInt("bar_count", -1) < 0) {         // первый запуск: столько кнопок, сколько раньше помещалось
                int screen = ctx.getResources().getDisplayMetrics().widthPixels;
                p.edit().putInt("bar_count", Math.max(1, (int) ((screen - 64 * d) / (54 * d)))).apply();
            }
            rebuild();
        }

        private GlowText button(Context ctx) {
            GlowText t = new GlowText(ctx);
            t.setGravity(Gravity.CENTER);
            t.setBackground(null);
            t.setShadowLayer(dp(ctx, 3), 0, 0, 0xFF000000);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(ctx, 54), dp(ctx, 52));
            lp.setMargins(dp(ctx, 2), dp(ctx, 4), dp(ctx, 2), dp(ctx, 4));
            row.addView(t, lp);
            return t;
        }

        void rebuild() {
            row.removeAllViews();
            slots.clear();
            final Context ctx = getContext();
            int n = barCount();
            for (int i = 0; i < n; i++) {
                final int slot = i;
                GlowText t = button(ctx);
                t.setOnClickListener(new OnClickListener() {
                    @Override public void onClick(View v) { barTap(ctx, slot); }
                });
                t.setOnLongClickListener(new OnLongClickListener() {
                    @Override public boolean onLongClick(View v) {
                        barAssign(ctx, slot);
                        return true;
                    }
                });
                slots.add(t);
            }
            GlowText add = button(ctx);                               // «⊕» в конце: новая кнопка
            add.setText("⊕");
            add.setTextSize(22);
            add.setTextColor(0xFFCCCCCC);
            add.setBackground(frame(ctx, 0xFF888888, 1));
            add.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) { barAdd(ctx); }
            });
            GlowText gear = button(ctx);                             // настройки: самая последняя в прокрутке
            gear.setText("⚙");
            gear.setTextSize(22);
            gear.setTextColor(0xFFFFFFFF);
            gear.setBackground(frame(ctx, 0xFF888888, 1));
            gear.setContentDescription("Настройки модуля");
            gear.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) {
                    Intent i = new Intent().setClassName(ctx, "im.manus.universalhost.ModuleSettingsActivity")
                            .putExtra("target", getName());
                    if (!(ctx instanceof Activity)) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    try { ctx.startActivity(i); } catch (Throwable t) { toast("⚠️"); }
                }
            });
            refresh();
        }

        void refresh() {
            PlayerView v = mainView;
            int mode = v == null ? -1 : v.listMode;
            Context ctx = getContext();
            for (int i = 0; i < slots.size(); i++) {
                String id = barSlotId(i);
                TextView t = slots.get(i);
                boolean on = false;
                CharSequence text;
                if (id.length() == 0) {
                    text = "＋";
                } else if (id.startsWith("list:")) {
                    int m = id.charAt(5) - '0';
                    int count = 0;
                    try {
                        if (m == 0) count = generalArray().length;
                        else if (m == 1) count = plCount(PL_LATER);
                        else if (m == 2) count = plCount(PL_FAV);
                        else if (m == 4) count = YtAudioQueue.get(ctx).snapshot().size();
                        else if (m == 5) count = trashCount();
                        else if (v != null) count = v.videoIdx().size();
                    } catch (Throwable e) { }
                    String g = firstToken(BAR_LISTS[Math.max(0, Math.min(BAR_LISTS.length - 1, m))]);
                    android.text.SpannableString sp = new android.text.SpannableString(g + "\n" + count);
                    sp.setSpan(new android.text.style.RelativeSizeSpan(0.55f), g.length(), sp.length(),
                            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    text = sp;
                    on = m == mode;
                } else {
                    text = firstToken(barLabel(id));
                    if (id.startsWith("tog:")) on = barToggleOn(id.substring(4));
                    else if (id.equals("bookmark")) on = bookmarkSet();
                }
                t.setText(text);
                t.setTextSize(id.length() == 0 ? 20 : 22);
                t.setTextColor(id.length() == 0 ? 0xFFCCCCCC : 0xFFFFFFFF);
                t.setBackground(frame(ctx, id.length() == 0 ? 0xFF888888 : 0xFFFFFFFF, on ? 2 : 1));   // тонкая рамка без заливки; включённое: рамка толще, жирный и подчёркнутый
                t.setTypeface(null, on ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
                t.setPaintFlags(on ? (t.getPaintFlags() | android.graphics.Paint.UNDERLINE_TEXT_FLAG)
                        : (t.getPaintFlags() & ~android.graphics.Paint.UNDERLINE_TEXT_FLAG));
            }
        }
    }

    // ---------------------------------------------------------- экран плеера

    class PlayerView extends ScrollView {
        private final LinearLayout body;
        private final LinearLayout permBox;
        private final TextView nowTitle;
        private final Button bPlay;
        private final TextView trackHead;
        private final LinearLayout trackRows;
        private final TextView status;
        private Button bRev;
        private int listMode = 0;                  // 0 все песни, 1 «Послушать позже», 2 «Избранное»
        private Button bAll;
        private Button bLater;
        private Button bFav;
        private Button bVideo;
        // строки общего списка: чтобы менять пометку «▶» только у двух строк и не перерисовывать весь список
        private final List<TextView> rowMarks = new ArrayList<TextView>();   // значок «▶» на плитке
        private final List<View> rowViews = new ArrayList<View>();
        private final List<Integer> rowIdx = new ArrayList<Integer>();   // номер песни в tracks для каждой строки
        private int markedCur = -2;

        /** Плитка, на которой может появиться значок ▶/⏸ и полоска прогресса (если её трек сейчас текущий). */
        private final class Live {
            final Track tr;
            final TextView mark;
            final PBar bar;
            Live(Track tr, TextView mark, PBar bar) { this.tr = tr; this.mark = mark; this.bar = bar; }
        }
        private final List<Live> live = new ArrayList<Live>();
        private final Runnable liveTick = new Runnable() {
            @Override public void run() {
                syncLive();
                if (isAttachedToWindow()) postDelayed(this, 1000);
            }
        };

        /**
         * У плитки текущего трека: значок ▶ (играет) или ⏸ (пауза) и полоска прогресса поверх картинки.
         * У остальных плиток оба скрыты. Вызывается раз в секунду и после смены состояния; перерисовывается
         * только то, что изменилось.
         */
        void syncLive() {
            Track ct = (cur >= 0 && cur < tracks.size()) ? tracks.get(cur) : null;
            boolean playing = ct != null && ownPlaying();
            float f = ct != null ? ownFraction() : -1f;
            String glyph = playing ? "▶" : "⏸";
            for (int k = 0; k < live.size(); k++) {
                Live l = live.get(k);
                boolean mine = ct != null && l.tr != null && (l.tr == ct || (l.tr.id >= 0 && l.tr.id == ct.id));
                int vis = mine ? View.VISIBLE : View.GONE;
                if (l.mark.getVisibility() != vis) l.mark.setVisibility(vis);
                if (mine && !glyph.contentEquals(l.mark.getText())) l.mark.setText(glyph);
                l.bar.setFraction(mine ? f : -1f);
            }
        }

        PlayerView(Context ctx) {
            super(ctx);
            body = new LinearLayout(ctx);
            body.setOrientation(LinearLayout.VERTICAL);
            int p = dp(12);
            body.setPadding(p, 0, p, p);
            body.setClipToPadding(false);                    // схема геймпада выходит в поля до краёв экрана
            addView(body, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
            setFocusable(true);
            setFocusableInTouchMode(true);

            // доступ к музыке
            permBox = new LinearLayout(ctx);
            permBox.setOrientation(LinearLayout.VERTICAL);
            TextView pt = new TextView(ctx);
            pt.setText("Нужен доступ к музыке на устройстве.");
            pt.setTextSize(14);
            permBox.addView(pt);
            Button pb = new Button(ctx);
            pb.setText("Разрешить доступ к музыке");
            pb.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) {
                    Context c = getContext();
                    if (c instanceof Activity) requestPermission((Activity) c);
                }
            });
            permBox.addView(pb);
            body.addView(permBox);

            // сейчас играет
            nowTitle = new TextView(ctx);
            nowTitle.setTextSize(16);

            LinearLayout ctrls = new LinearLayout(ctx);
            ctrls.setOrientation(LinearLayout.HORIZONTAL);
            ctrls.setGravity(Gravity.CENTER);
            Button bPrev = new Button(ctx);
            bPrev.setText("⏮");
            bPrev.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) { prev(); }
            });
            bPlay = new Button(ctx);
            bPlay.setText("▶");
            bPlay.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) { toggle(); }
            });
            Button bNext = new Button(ctx);
            bNext.setText("⏭");
            bNext.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) { next(); }
            });
            ctrls.addView(bPrev);
            ctrls.addView(bPlay);
            ctrls.addView(bNext);
            bRev = new Button(ctx);
            bRev.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) { toggleReverse(); }
            });
            ctrls.addView(bRev);

            // списки: все песни / «Послушать позже» / «Избранное», справа «🔄» (найти новые песни)
            LinearLayout lists = new LinearLayout(ctx);
            lists.setOrientation(LinearLayout.HORIZONTAL);
            bAll = listButton(ctx, 0);
            bLater = listButton(ctx, 1);
            bFav = listButton(ctx, 2);
            bVideo = listButton(ctx, 3);
            Button bScan = new Button(ctx);
            bScan.setText("🔄");
            bScan.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) { scanNewFiles(); }
            });
            lists.addView(bAll, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
            lists.addView(bLater, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
            lists.addView(bFav, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
            lists.addView(bVideo, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
            lists.addView(bScan, new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));

            // песни
            trackHead = new TextView(ctx);
            trackHead.setTextSize(16);
            trackHead.setPadding(0, dp(8), 0, 0);
            trackRows = new LinearLayout(ctx);
            trackRows.setOrientation(LinearLayout.VERTICAL);
            // все списки вплотную к краям экрана: боковые поля плеера (12 dp) снимаем отрицательными отступами
            LinearLayout.LayoutParams trlp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
            trlp.setMargins(-p, 0, -p, 0);
            body.addView(trackRows, trlp);

            status = new TextView(ctx);
            status.setTextSize(13);
            status.setPadding(0, dp(8), 0, 0);

            Button bCopy = new Button(ctx);
            bCopy.setText("📋 Скопировать");
            bCopy.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) {
                    try {
                        refreshHead();
                        android.content.ClipboardManager cm = (android.content.ClipboardManager)
                                getContext().getSystemService(Context.CLIPBOARD_SERVICE);
                        if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("Аудиоплеер", status.getText()));
                        toast("Скопировано");
                    } catch (Throwable t) { }
                }
            });

            refresh();
        }

        private int dp(int v) {
            return Math.round(v * getResources().getDisplayMetrics().density);
        }

        /** «Не гасить экран» из настройки; вызывается при открытии окна и сразу при смене настройки. */
        void applyKeepScreen() {
            SharedPreferences kp = prefs();
            setKeepScreenOn(kp == null || kp.getBoolean("keep_screen", true));
            applyStatusBar();
        }

        private Activity hostActivity() {
            Context c = getContext();
            for (int k = 0; k < 8 && c != null; k++) {
                if (c instanceof Activity) return (Activity) c;
                if (c instanceof android.content.ContextWrapper) c = ((android.content.ContextWrapper) c).getBaseContext();
                else break;
            }
            return null;
        }

        /** Строка состояния скрыта, пока открыто окно плеера (настройка «Скрыть строку состояния»). */
        void applyStatusBar() {
            SharedPreferences sp = prefs();
            setStatusHidden(sp == null || sp.getBoolean("hide_status", true));
        }

        private void setStatusHidden(boolean hide) {
            try {
                Activity a = hostActivity();
                if (a == null) return;
                android.view.Window w = a.getWindow();
                if (Build.VERSION.SDK_INT >= 30) {
                    WindowInsetsController ic = w.getInsetsController();
                    if (ic == null) return;
                    if (hide) {
                        ic.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                        ic.hide(WindowInsets.Type.statusBars());
                    } else {
                        ic.show(WindowInsets.Type.statusBars());
                    }
                } else {
                    View dv = w.getDecorView();
                    int f = dv.getSystemUiVisibility();
                    dv.setSystemUiVisibility(hide ? (f | View.SYSTEM_UI_FLAG_FULLSCREEN) : (f & ~View.SYSTEM_UI_FLAG_FULLSCREEN));
                }
            } catch (Throwable t) { }
        }

        /** Переключить показанный список (например, после «Сменить список» с геймпада). */
        void setMode(int mode) {
            listMode = mode;
            buildTrackRows();
            if (bottomBar != null) bottomBar.refresh();
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            boundView = this;
            applyKeepScreen();
            requestFocus();
            ensureObserver();
            reloadIfChanged();                       // песни могли появиться, пока окно было закрыто
            refresh();
            removeCallbacks(liveTick);
            post(liveTick);
            // при открытии активная песня выводится в окно (один раз, без перерисовок потом)
            postDelayed(new Runnable() {
                @Override public void run() {
                    int pos = rowIdx.indexOf(Integer.valueOf(cur));
                    if (listMode == 0 && pos >= 0 && pos < rowViews.size()) focusRow(rowViews.get(pos));
                }
            }, 250);
        }

        @Override protected void onDetachedFromWindow() {
            removeCallbacks(liveTick);
            if (boundView == this) boundView = null;
            if (shieldParent != null) unlockTouch();
            setStatusHidden(false);                  // другие окна хоста рисуют строку состояния как обычно
            setKeepScreenOn(false);
            super.onDetachedFromWindow();
        }

        @Override public void onWindowFocusChanged(boolean hasFocus) {
            super.onWindowFocusChanged(hasFocus);
            if (hasFocus) {
                applyStatusBar();
                reloadIfChanged();
                refresh();
            }
        }

        private Button listButton(Context ctx, final int mode) {
            Button b = new Button(ctx);
            b.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) {
                    listMode = mode;
                    buildTrackRows();
                }
            });
            return b;
        }

        private void updateListButtons() {
            bAll.setText((listMode == 0 ? "● " : "") + "♫ " + generalArray().length);
            bLater.setText((listMode == 1 ? "● " : "") + "🕓 " + plCount(PL_LATER));
            bFav.setText((listMode == 2 ? "● " : "") + "⭐ " + plCount(PL_FAV));
            bVideo.setText((listMode == 3 ? "● " : "") + "🎬 " + videoIdx().size());
            if (bottomBar != null) bottomBar.refresh();
        }

        /**
         * Сменился текущий трек: значок «▶» переносится только между двумя плитками (остальной список не
         * перерисовывается, e-ink не мигает), а новая плитка выводится в окно.
         */
        private void markCurrent(boolean focus) {
            if (listMode != 0) return;
            int po = markedCur >= 0 ? rowIdx.indexOf(Integer.valueOf(markedCur)) : -1;
            if (po >= 0 && po < rowMarks.size()) rowMarks.get(po).setVisibility(View.GONE);
            int pn = cur >= 0 ? rowIdx.indexOf(Integer.valueOf(cur)) : -1;
            if (pn >= 0 && pn < rowMarks.size()) rowMarks.get(pn).setVisibility(View.VISIBLE);
            markedCur = cur;
            if (focus && pn >= 0 && pn < rowViews.size()) focusRow(rowViews.get(pn));
        }

        /**
         * Прокрутить так, чтобы строка оказалась в верхней трети окна. Список лежит внутри прокрутки экрана
         * настроек хоста, поэтому ищем ближайшую внешнюю прокрутку. Если строка и так почти там, ничего не двигаем.
         */
        private void focusRow(final View row) {
            post(new Runnable() {
                @Override public void run() {
                    try {
                        ScrollView outer = PlayerView.this;
                        ViewParent pp = getParent();
                        while (pp instanceof View) {
                            if (pp instanceof ScrollView) { outer = (ScrollView) pp; break; }
                            pp = pp.getParent();
                        }
                        int y = 0;
                        View x = row;
                        while (x != outer) {
                            y += x.getTop();
                            ViewParent par = x.getParent();
                            if (!(par instanceof View)) return;
                            x = (View) par;
                        }
                        int target = Math.max(0, y - outer.getHeight() / 3);
                        if (Math.abs(target - outer.getScrollY()) > dp(24)) outer.scrollTo(0, target);
                    } catch (Throwable t) { }
                }
            });
        }

        /** Дешёвое обновление: шапка, кнопка, статус. */
        void refreshHead() {
            boolean perm = hasPermission();
            permBox.setVisibility(perm ? GONE : VISIBLE);
            if (perm && tracks.isEmpty()) {
                loadTracks();
                buildTrackRows();
            }
            Track t = (cur >= 0 && cur < tracks.size()) ? tracks.get(cur) : null;
            nowTitle.setText(t == null ? "Не играет" : "▶ " + t.title + "\n" + t.artist);
            bPlay.setText(isPlaying() ? "⏸" : "▶");
            status.setText(hsReport());
            if (bAll != null) updateListButtons();
            if (bRev != null) bRev.setText(reverseOn() ? "🔃 ●" : "🔃");
            if (cur != markedCur) markCurrent(true);
            syncLive();
        }

        /** Полное обновление: шапка + список песен. */
        void refresh() {
            refreshHead();
            buildTrackRows();
        }

        /** Плитка 16:9: высота считается от ширины. */
        private class Tile extends FrameLayout {
            Tile(Context c) { super(c); }

            @Override protected void onMeasure(int wSpec, int hSpec) {
                int w = MeasureSpec.getSize(wSpec);
                super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(w * 9 / 16, MeasureSpec.EXACTLY));
            }
        }

        /** Кнопка на плитке: крупная (в режиме «в один ряд» вдвое), не квадратная, фон плавно исчезает к краям. */
        private TextView btn(Context ctx, String text) {
            float k = tilesOne() ? 2f : 1.5f;
            TextView b = new TextView(ctx);
            b.setText(text);
            b.setTextSize(16 * k);
            b.setTextColor(0xFFFFFFFF);
            b.setGravity(Gravity.CENTER);
            b.setMinWidth(dp(Math.round(44 * k)));
            b.setMinHeight(dp(Math.round(26 * k)));
            b.setPadding(dp(Math.round(10 * k)), dp(Math.round(4 * k)), dp(Math.round(10 * k)), dp(Math.round(4 * k)));
            b.setBackground(new FadeBg(0xCC000000));
            return b;
        }

        private TextView badge(Context ctx, String text) {
            TextView b = new TextView(ctx);
            b.setText(text);
            b.setTextSize(16);
            b.setTextColor(0xFFFFFFFF);
            b.setBackgroundColor(0xAA000000);
            b.setGravity(Gravity.CENTER);
            b.setPadding(dp(8), dp(4), dp(8), dp(4));
            return b;
        }

        /**
         * Плитка песни: превью на всю плитку, названия на ней нет. Один тап играет, двойной показывает название
         * поверх картинки и озвучивает его. Песни без превью показывают название на плитке. Угловые значки
         * (🗑, ↩) вызывают свои действия; markOut[0] получает значок «▶» (виден у играющей песни).
         */
        private View buildTile(Context ctx, Track tr, final String title, final Runnable onPlay,
                               String[] badgeText, final Runnable[] badgeAct, TextView[] markOut) {
            final Tile tile = new Tile(ctx);
            tile.setContentDescription(title);
            final ImageView img = new ImageView(ctx);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            img.setBackgroundColor(0xFFE0E0E0);
            tile.addView(img, new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

            final TextView ph = new TextView(ctx);
            ph.setText(title);
            ph.setTextSize(14);
            ph.setTextColor(0xFF000000);
            ph.setGravity(Gravity.CENTER);
            ph.setPadding(dp(10), dp(10), dp(10), dp(10));
            ph.setMaxLines(4);
            ph.setEllipsize(TextUtils.TruncateAt.END);
            tile.addView(ph, new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
            boolean one = tilesOne();
            int targetW = Math.max(160, getResources().getDisplayMetrics().widthPixels / (one ? 1 : 2));
            ph.setTextSize(one ? 20 : 14);   // подпись на плитке без превью
            if (tr != null) loadCover(tr.path, img, ph, targetW);

            final TextView over = badge(ctx, title);
            over.setTextSize(15);
            over.setBackgroundColor(0xCC000000);
            over.setPadding(dp(10), dp(10), dp(10), dp(10));
            over.setVisibility(View.GONE);
            tile.addView(over, new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

            TextView mark = btn(ctx, "▶");
            mark.setVisibility(View.GONE);
            // значок ▶/⏸ на плитке не показывается: состояние видно по полоске прогресса; сам TextView остаётся
            // для учёта текущей плитки, но в плитку не добавляется
            if (markOut != null) markOut[0] = mark;

            // полоска прогресса поверх картинки у нижнего края; видна только у текущего трека
            final PBar pbar = new PBar(ctx);
            live.add(new Live(tr, mark, pbar));

            LinearLayout bar = new LinearLayout(ctx);
            bar.setOrientation(LinearLayout.HORIZONTAL);
            final TextView link = btn(ctx, "\uD83D\uDD17");
            link.setVisibility(View.GONE);
            link.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) {
                    Object u = v.getTag();
                    if (u != null) openInBrowser(getContext(), u.toString());
                }
            });
            final String linkTitle = tr == null ? "" : tr.title;
            link.setOnLongClickListener(new View.OnLongClickListener() {
                @Override public boolean onLongClick(View v) {
                    Object u = v.getTag();
                    if (u != null) askDownload(getContext(), u.toString(), linkTitle);
                    return true;
                }
            });
            bar.addView(link);
            if (tr != null) loadLink(tr, link);
            if (tr != null && tr.video) {                         // готовое видео: значок 🎬 играет его из файла
                final Track vt = tr;
                TextView vb = btn(ctx, "\uD83C\uDFAC");
                vb.setOnClickListener(new OnClickListener() {
                    @Override public void onClick(View v) { playVideo(getContext(), vt); }
                });
                bar.addView(vb);
            }
            for (int i = 0; i < badgeText.length; i++) {
                final Runnable act = badgeAct[i];
                TextView b = btn(ctx, badgeText[i]);
                b.setOnClickListener(new OnClickListener() {
                    @Override public void onClick(View v) { act.run(); }
                });
                bar.addView(b);
            }
            tile.addView(bar, new FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.END));

            final Runnable hide = new Runnable() {
                @Override public void run() { over.setVisibility(View.GONE); }
            };
            final GestureDetector gd = new GestureDetector(ctx, new GestureDetector.SimpleOnGestureListener() {
                @Override public boolean onDown(MotionEvent e) { return true; }

                @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                    onPlay.run();
                    return true;
                }

                @Override public boolean onDoubleTap(MotionEvent e) {
                    over.setText(title);
                    over.setVisibility(View.VISIBLE);
                    over.removeCallbacks(hide);
                    over.postDelayed(hide, 6000);
                    speak(title);
                    return true;
                }
            });
            tile.setOnTouchListener(new View.OnTouchListener() {
                @Override public boolean onTouch(View v, MotionEvent e) { return gd.onTouchEvent(e); }
            });

            // промежуток под плиткой: у текущего трека в нём полоска прогресса; её можно тянуть пальцем,
            // перемотка делается при отпускании
            final FrameLayout strip = new FrameLayout(ctx);
            strip.addView(pbar, new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(8), Gravity.CENTER_VERTICAL));
            strip.setOnTouchListener(new View.OnTouchListener() {
                private boolean seeking;

                @Override public boolean onTouch(View v, MotionEvent e) {
                    int a = e.getActionMasked();
                    if (a == MotionEvent.ACTION_DOWN) {
                        if (pbar.getVisibility() != View.VISIBLE) return false;
                        seeking = true;
                        if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(true);
                    }
                    if (!seeking) return false;
                    float f = Math.max(0f, Math.min(1f, e.getX() / Math.max(1, v.getWidth())));
                    if (a == MotionEvent.ACTION_UP) {
                        pbar.endDrag();
                        seekFractionAny(f);
                        pbar.setFraction(f);
                        seeking = false;
                    } else if (a == MotionEvent.ACTION_CANCEL) {
                        pbar.endDrag();
                        seeking = false;
                    } else {
                        pbar.dragTo(f);
                    }
                    return true;
                }
            });
            LinearLayout cell = new LinearLayout(ctx);
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.addView(tile, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
            cell.addView(strip, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(18)));
            return cell;
        }

        /** Плитки по две в ряд; настройка «tiles_one»: по одной, крупно. */
        private void fillTiles(Context ctx, List<View> tiles) {
            int cols = tilesOne() ? 1 : 2;
            for (int i = 0; i < tiles.size(); i += cols) {
                LinearLayout row = new LinearLayout(ctx);
                row.setOrientation(LinearLayout.HORIZONTAL);
                for (int k = 0; k < cols; k++) {
                    View v = i + k < tiles.size() ? tiles.get(i + k) : new View(ctx);
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
                    lp.setMargins(k == 0 ? 0 : dp(3), 0, k == cols - 1 ? 0 : dp(3), 0);   // у краёв экрана без отступов
                    row.addView(v, lp);
                }
                trackRows.addView(row);
            }
            syncLive();
        }

        /**
         * Плитки плейлиста: тап играет его с этой записи, «↩» убирает запись из плейлиста (песня снова
         * появляется в общем списке), «🗑» удаляет песню с устройства.
         */
        private void buildPlaylistRows(final Context ctx) {
            final String key = listMode == 1 ? PL_LATER : PL_FAV;
            final List<String[]> pl = plLoad(key);
            trackHead.setText((listMode == 1 ? "🕓 " : "⭐ ") + pl.size());
            List<View> tiles = new ArrayList<View>();
            for (int i = 0; i < pl.size(); i++) {
                final int pos = i;
                final String[] en = pl.get(i);
                int ti = findTrack(en);
                Track tr = ti >= 0 ? tracks.get(ti) : null;
                tiles.add(buildTile(ctx, tr, en[1], new Runnable() {
                    @Override public void run() { playFromList(key, pos); }
                }, new String[]{"↩", "🗑"}, new Runnable[]{
                        new Runnable() {
                            @Override public void run() {
                                plRemove(key, pos);
                                buildTrackRows();
                            }
                        },
                        new Runnable() {
                            @Override public void run() {
                                int idx = findTrack(en);
                                if (idx >= 0) {
                                    askDelete(getContext(), idx);      // файл удаляется, запись уходит из плейлистов
                                } else {
                                    plRemove(key, pos);                // трека нет на устройстве: убираем запись
                                    buildTrackRows();
                                }
                            }
                        }}, null));
            }
            fillTiles(ctx, tiles);
        }

        /** Номера готовых видео в tracks (в порядке списка); они же остаются и в общем списке. */
        private List<Integer> videoIdx() {
            List<Integer> r = new ArrayList<Integer>();
            for (int i = 0; i < tracks.size(); i++) if (tracks.get(i).video && !isTrashed(tracks.get(i))) r.add(Integer.valueOf(i));
            return r;
        }

        /** Список «🗑 Удалённые»: тап играет, «↩» возвращает файл на место, «🗑» удаляет насовсем. */
        private void buildTrashRows(final Context ctx) {
            List<Integer> ti = trashIdx();
            trackHead.setText("🗑 " + ti.size());
            List<View> tiles = new ArrayList<View>();
            for (int k = 0; k < ti.size(); k++) {
                final int idx = ti.get(k).intValue();
                final Track tr = tracks.get(idx);
                tiles.add(buildTile(ctx, tr, tr.title, new Runnable() {
                    @Override public void run() {
                        if (tr.video) playVideo(getContext(), tr); else playFromTrash(idx);
                    }
                }, new String[]{"↩", "🗑"}, new Runnable[]{
                        new Runnable() {
                            @Override public void run() {
                                restoreTrashed(tr);
                                buildTrackRows();
                            }
                        },
                        new Runnable() {
                            @Override public void run() { askDelete(getContext(), idx); }
                        }}, null));
            }
            fillTiles(ctx, tiles);
        }

        /** Список «🎬 Видео»: тап по плитке играет видео из файла (аудио ставится на паузу), «🗑» удаляет файл. */
        private void buildVideoRows(final Context ctx) {
            List<Integer> vi = videoIdx();
            trackHead.setText("🎬 " + vi.size());
            List<View> tiles = new ArrayList<View>();
            for (int k = 0; k < vi.size(); k++) {
                final int idx = vi.get(k).intValue();
                final Track tr = tracks.get(idx);
                tiles.add(buildTile(ctx, tr, tr.title, new Runnable() {
                    @Override public void run() { playVideo(getContext(), tr); }
                }, new String[]{"🗑"}, new Runnable[]{new Runnable() {
                    @Override public void run() { askDelete(getContext(), idx); }
                }}, null));
            }
            fillTiles(ctx, tiles);
        }

        private void buildTrackRows() {
            trackRows.removeAllViews();
            live.clear();
            rowMarks.clear();
            rowViews.clear();
            rowIdx.clear();
            final Context ctx = getContext();
            updateListButtons();
            if (listMode == 4) {                      // «Загрузка»: очередь модуля «YouTube аудио» прямо в плеере
                markedCur = -2;
                fbRows(ctx, trackRows, trackHead.getTextColors());
                trackRows.addView(YtQueueView.create(ctx));
                return;
            }
            if (listMode == 3) {
                markedCur = -2;
                buildVideoRows(ctx);
                return;
            }
            if (listMode == 5) {
                markedCur = -2;
                buildTrashRows(ctx);
                return;
            }
            if (listMode != 0) {
                markedCur = -2;
                buildPlaylistRows(ctx);
                return;
            }
            int[] gen = generalArray();               // песни из плейлистов в общем списке не показываем
            trackHead.setText("♫ " + gen.length);
            List<View> tiles = new ArrayList<View>();
            for (int g = 0; g < gen.length; g++) {
                final int idx = gen[g];
                Track tr = tracks.get(idx);
                TextView[] mk = new TextView[1];
                View tile = buildTile(ctx, tr, tr.title, new Runnable() {
                    @Override public void run() { playFromGeneral(idx); }
                }, new String[]{"🗑"}, new Runnable[]{new Runnable() {
                    @Override public void run() { askDelete(getContext(), idx); }
                }}, mk);
                if (idx == cur) mk[0].setVisibility(View.VISIBLE);
                tiles.add(tile);
                rowMarks.add(mk[0]);
                rowViews.add(tile);
                rowIdx.add(Integer.valueOf(idx));
            }
            fillTiles(ctx, tiles);
            markedCur = cur;
        }
    }
}
