package im.manus.universalhost;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.NetworkRequest;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Список ссылок YouTube для модуля «YouTube аудио» и цепочка кнопки 🎧. Список хранится в настройках модуля и переживает
 * перезапуск. Что закончилось и попало в плеер, из списка уходит; остаётся то, что ещё в работе или не вышло.
 *
 * Цепочка для каждой ссылки:
 *  1. ⬇ оригинальная русская дорожка (с YouTube, до max_dl роликов одновременно) → 🧹 очистка от «эээ»;
 *  2. 🗣 дорожки нет → перевод Яндекса (VOT): слота загрузки не занимает, роликов может быть сколько угодно;
 *  3. 🤖 VOT не справился → русская дорожка, переведённая самим YouTube (снова слот загрузки);
 *  4. 🚫 больше вариантов нет → ссылка остаётся в списке.
 * Очистка от «эээ» идёт по одной, потом и без интернета (слабый телефон): файл уже скачан и воспроизводится,
 * в списке он стоит с значком 🧹 и уходит, когда очистка закончилась.
 */
public final class YtAudioQueue {

    // Хост хранит настройки модуля под именем module_ + ModuleStorage.safe(имя): всё, кроме латиницы, цифр и _.-, становится «_».
    /** Список и настройки лежат в файле плеера: модуль «YouTube аудио» влит в «Аудиоплеер». */
    public static final String PREFS = "module_" + "Аудиоплеер".replaceAll("[^A-Za-z0-9_.-]", "_");
    private static final String OLD_PREFS = "module_" + "YouTube аудио".replaceAll("[^A-Za-z0-9_.-]", "_");

    /**
     * Файл настроек с очередью. При первом обращении один раз переносит значения прежнего модуля «YouTube аудио»
     * (ключи не пересекаются с ключами плеера; уже существующие в новом файле не трогаются).
     */
    public static SharedPreferences sharedPrefs(Context c) {
        Context ctx = c.getApplicationContext();
        SharedPreferences np = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        synchronized (YtAudioQueue.class) {
            if (!np.getBoolean("yt_merged", false)) {
                try {
                    SharedPreferences old = ctx.getSharedPreferences(OLD_PREFS, Context.MODE_PRIVATE);
                    SharedPreferences.Editor e = np.edit();
                    for (java.util.Map.Entry<String, ?> en : old.getAll().entrySet()) {
                        String k = en.getKey();
                        Object v = en.getValue();
                        if (v == null || np.contains(k)) continue;
                        if (v instanceof String) e.putString(k, (String) v);
                        else if (v instanceof Boolean) e.putBoolean(k, (Boolean) v);
                        else if (v instanceof Integer) e.putInt(k, (Integer) v);
                        else if (v instanceof Long) e.putLong(k, (Long) v);
                        else if (v instanceof Float) e.putFloat(k, (Float) v);
                        else if (v instanceof Set) {
                            @SuppressWarnings("unchecked") Set<String> set = (Set<String>) v;
                            e.putStringSet(k, set);
                        }
                    }
                    e.putBoolean("yt_merged", true);
                    e.apply();
                } catch (Throwable t) {
                    np.edit().putBoolean("yt_merged", true).apply();
                }
            }
        }
        return np;
    }
    public static final String QUEUED = "q";      // ждёт загрузки
    public static final String NO_TRACK = "n";    // нет нужной дорожки (остаётся в списке)
    public static final String ERROR = "e";       // ошибка (остаётся в списке)
    public static final String VOT = "v";         // ждёт перевода Яндекса: слота загрузки не занимает
    public static final String CLEAN = "c";       // файл скачан, ждёт очистки от «эээ»
    public static final String MUX = "m";         // 🗣 с видео: перевод готов, качается видео и склеивается mp4

    public static final class Item {
        public String url = "";
        public String title = "";
        public String status = QUEUED;
        public String err = "";
        /** Шаг цепочки: o — оригинал, d — дубляж YouTube, v — перевод Яндекса, c — очистка. */
        public String step = "o";
        /** Скачанный файл (для очистки). */
        public String file = "";
        /** Кнопка 🧹: вырезать «эээ» из русского оригинала, даже если в настройках очистка выключена. */
        public boolean forceClean = false;
        /** Кнопка 🗣: не аудио, а mp4 (видео с YouTube + русский перевод Яндекса вместо оригинального звука). */
        public boolean video = false;
        /** Движок очистки «эээ» для этой ссылки (кнопки 🧹U/🧹S/🧹G в скрипте): 0 Uhm, 1 Steady, 2 GigaAM; -1 по настройке модуля. */
        public int engine = -1;
        /** Не сохраняется: для 🎬 уже проверили, русский ли ролик (после неудачи второй раз не проверяем). */
        public boolean ruChecked = false;
        /** Свой порядок сервисов озвучки: o — дорожка YouTube, v — перевод Яндекса, d — дубляж YouTube; "" — обычная цепочка. */
        public String chain = "";
    }

    private static YtAudioQueue inst;

    public static synchronized YtAudioQueue get(Context ctx) {
        if (inst == null) inst = new YtAudioQueue(ctx.getApplicationContext());
        return inst;
    }

    private final Context app;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newCachedThreadPool();
    private final List<Item> items = new ArrayList<Item>();
    private final Set<String> active = new HashSet<String>();         // качаются сейчас (занимают слот)
    private final Set<String> votRestart = new HashSet<String>();     // ждали VOT до перезапуска: отдать заново
    private final List<Runnable> listeners = new ArrayList<Runnable>();
    private ConnectivityManager.NetworkCallback netCb;
    private boolean forceAll;
    private boolean votOn, cleanerOn;
    private String cleaning = "";                                     // ссылка, у которой идёт очистка
    private final Set<String> muxing = new HashSet<String>();         // ссылки, у которых идёт склейка видео

    private YtAudioQueue(Context app) {
        this.app = app;
        load();
        if (hasStatus(VOT)) startVotWatcher();
        if (hasStatus(CLEAN)) startCleaner();
        for (Item it : snapshot()) if (MUX.equals(it.status)) startMux(it);
    }

    // ---------------------------------------------------------- настройки и хранение

    private SharedPreferences prefs() {
        return sharedPrefs(app);
    }

    public boolean autoMode() { return prefs().getBoolean("auto_mode", true); }

    public boolean wifiOnly() { return prefs().getBoolean("wifi_only", false); }

    /** Сколько роликов качается с YouTube одновременно (перевод Яндекса и так без ограничения, очистка по одной). */
    private int maxDl() {
        try {
            return Math.max(1, Math.min(10, Integer.parseInt(prefs().getString("max_dl", "3").trim())));
        } catch (Throwable t) {
            return 3;
        }
    }

    /** Движок очистки «эээ»: 0 Uhm, 1 Steady (настройка clean_engine в модуле). */
    public int cleanEngine() {
        return prefs().getInt("clean_engine", 0);
    }

    private boolean cleanWanted() {
        return prefs().getBoolean("clean_fillers", true) && FillerCleaner.available();
    }

    /** Корень SD-карты (съёмного тома) или null, если её нет или она не подключена. */
    public static File sdRoot(Context app) {
        try {
            File internal = Environment.getExternalStorageDirectory();
            File[] dirs = app.getExternalFilesDirs(null);
            if (dirs == null) return null;
            for (File d : dirs) {
                if (d == null) continue;
                String path = d.getAbsolutePath();
                int i = path.indexOf("/Android/data/");
                if (i < 0) continue;
                File root = new File(path.substring(0, i));
                if (root.equals(internal)) continue;
                if (!Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState(d))) continue;
                if (!Environment.isExternalStorageRemovable(d)) continue;
                return root;
            }
        } catch (Throwable ignored) { }
        return null;
    }

    /**
     * Единая папка для всех аудио (оригинал, дубляж YouTube, перевод Яндекса): внутри памяти телефона или SD-карты
     * (настройка «Куда сохранять»). null: выбрана SD-карта, а её нет.
     */
    public static File mediaDir(Context app) {
        SharedPreferences p = sharedPrefs(app);
        String rel = p.getString("out_dir", "Music/YouTube");
        if (rel == null || rel.trim().length() == 0) rel = "Music/YouTube";
        rel = rel.trim();
        while (rel.startsWith("/")) rel = rel.substring(1);
        File root = p.getInt("storage", 0) == 1 ? sdRoot(app) : Environment.getExternalStorageDirectory();
        return root == null ? null : new File(root, rel);
    }

    private String outDir() {
        File d = mediaDir(app);
        return d == null ? null : d.getAbsolutePath();
    }

    private void load() {
        try {
            SharedPreferences p = prefs();
            String raw = p.getString("items", null);
            if (raw == null) raw = p.getString("pending", "[]");      // очередь старых версий
            JSONArray a = new JSONArray(raw);
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                Item it = new Item();
                it.url = o.getString("u");
                it.title = o.optString("t", "");
                it.status = o.optString("s", QUEUED);
                it.err = o.optString("e", "");
                it.step = o.optString("p", "o");
                it.file = o.optString("f", "");
                it.forceClean = o.optBoolean("fc", false);
                it.video = o.optBoolean("vd", false);
                it.engine = o.optInt("en", -1);
                it.chain = o.optString("ch", "");
                if (VOT.equals(it.status)) votRestart.add(it.url);
                items.add(it);
            }
        } catch (Throwable t) { }
    }

    private synchronized void save() {
        try {
            JSONArray a = new JSONArray();
            for (Item it : items) {
                a.put(new JSONObject().put("u", it.url).put("t", it.title).put("s", it.status).put("e", it.err)
                        .put("p", it.step).put("f", it.file).put("fc", it.forceClean).put("vd", it.video).put("en", it.engine).put("ch", it.chain));
            }
            prefs().edit().putString("items", a.toString()).apply();
        } catch (Throwable t) { }
    }

    // ---------------------------------------------------------- список

    public synchronized List<Item> snapshot() { return new ArrayList<Item>(items); }

    private synchronized boolean hasStatus(String s) {
        for (Item it : items) if (s.equals(it.status)) return true;
        return false;
    }

    /** В работе: качается, ждёт перевод Яндекса или стоит в очереди на очистку. */
    public synchronized boolean isActive(String url) {
        if (active.contains(url) || cleaning.equals(url) || muxing.contains(url)) return true;
        Item it = find(url);
        return it != null && (VOT.equals(it.status) || CLEAN.equals(it.status) || MUX.equals(it.status));
    }

    /** Значок шага для ролика в работе: ⬇ качается, 🤖⬇ дубляж YouTube, 🗣 перевод Яндекса, 🧹⏳ ждёт очистки, 🧹 чистится. */
    public synchronized String stage(String url) {
        Item it = find(url);
        if (it == null) return "⬇";
        if (active.contains(url)) return "d".equals(it.step) ? "🤖⬇" : "⬇";
        if (VOT.equals(it.status)) return "🗣";
        if (MUX.equals(it.status)) return "🎞";
        if (CLEAN.equals(it.status)) return cleaning.equals(url) ? "🧹" : "🧹⏳";
        return "⬇";
    }

    public void addListener(Runnable r) { synchronized (listeners) { listeners.add(r); } }

    public void removeListener(Runnable r) { synchronized (listeners) { listeners.remove(r); } }

    private void changed() {
        h.post(new Runnable() {
            @Override public void run() {
                List<Runnable> copy;
                synchronized (listeners) { copy = new ArrayList<Runnable>(listeners); }
                for (Runnable r : copy) r.run();
            }
        });
    }

    private Item find(String url) {
        for (Item it : items) if (it.url.equals(url)) return it;
        return null;
    }

    /** Заново: очистка, если файл уже скачан, иначе вся цепочка с начала. */
    private void retry(Item it) {
        it.err = "";
        it.ruChecked = false;
        if (it.video && "m".equals(it.step) && it.file.length() > 0 && new File(it.file).isFile()) {
            it.status = MUX;                    // перевод уже скачан: только видео и склейка
        } else if ("c".equals(it.step) && it.file.length() > 0 && new File(it.file).isFile()) {
            it.status = CLEAN;
        } else {
            it.status = QUEUED;
            it.step = it.chain.length() > 0 ? it.chain.substring(0, 1) : "o";
            it.file = "";
        }
    }

    /** Переходит к следующему сервису из выбранного порядка. false: сервисы кончились. */
    private boolean nextService(final Item it) {
        int i = it.chain.indexOf(it.step);
        if (i < 0 || i + 1 >= it.chain.length()) return false;
        it.step = it.chain.substring(i + 1, i + 2);
        it.status = QUEUED;
        it.err = "";
        toast("↪ Пробую следующий сервис");
        if (!forceAll && !autoMode()) {                     // при ручной загрузке очередь сама не пойдёт
            h.post(new Runnable() {
                @Override public void run() {
                    synchronized (YtAudioQueue.this) {
                        int k = netKind();
                        if (k != 0 && netFits(k) && !active.contains(it.url)) {
                            startItem(it, wifiOnly() && k == 2 ? wifiNetwork() : null);
                        }
                    }
                }
            });
        }
        return true;
    }

    /** Новая ссылка: в начало списка; в автоматическом режиме сразу идёт в загрузку, когда есть сеть. */
    public synchronized void submit(String url, String title) {
        submit(url, title, false);
    }

    /** forceClean: после загрузки русского оригинала «эээ» вырезаются независимо от настройки модуля. */
    public synchronized void submit(String url, String title, boolean forceClean) {
        submit(url, title, forceClean, false);
    }

    /** video: mp4 с переводом Яндекса вместо аудио (кнопка 🗣 в скрипте YouTube TTS). */
    public synchronized void submit(String url, String title, boolean forceClean, boolean video) {
        submit(url, title, forceClean, video, -1);
    }

    /** engine: движок очистки «эээ» только для этой ссылки (0 Uhm, 1 Steady, 2 GigaAM), -1: как в настройках. */
    public synchronized void submit(String url, String title, boolean forceClean, boolean video, int engine) {
        submit(url, title, forceClean, video, engine, "");
    }

    /** Аудио со своим порядком сервисов (см. {@link Item#chain}). clean: -1 по настройке, -2 без очистки, 3 обязательно, 0..2 движок. */
    public synchronized void submitChain(String url, String title, String chain, int clean) {
        Item old = find(url);
        if (old != null && (active.contains(url) || cleaning.equals(url) || muxing.contains(url)
                || VOT.equals(old.status) || CLEAN.equals(old.status) || MUX.equals(old.status))) {
            toast("⏳ Уже идёт, дождись конца");
            return;
        }
        submit(url, title, clean >= 0, false, clean == 3 ? -1 : clean, chain);
    }

    private void submit(String url, String title, boolean forceClean, boolean video, int engine, String chain) {
        Item it = find(url);
        if (it == null) {
            it = new Item();
            it.url = url;
            items.add(0, it);
        }
        if (title != null && title.length() > 0) it.title = title;
        if (forceClean) it.forceClean = true;
        if (engine != -1) it.engine = engine;
        boolean busy = active.contains(url) || cleaning.equals(url) || muxing.contains(url)
                || VOT.equals(it.status) || CLEAN.equals(it.status) || MUX.equals(it.status);
        if (!busy) {
            it.video = video;
            it.chain = chain;
            if (chain.length() > 0) {                       // новый порядок начинаем с чистого листа
                it.step = "";
                it.file = "";
                it.forceClean = forceClean;
                it.engine = engine;
            }
            retry(it);
        }
        save();
        changed();
        if (CLEAN.equals(it.status)) startCleaner();
        if (MUX.equals(it.status)) startMux(it);
        if (autoMode()) {
            toast("📋 В списке. Сеть сейчас: " + netLabel(netKind()));
            runNext();
        } else {
            toast("📋 Добавлено в список: загрузка вручную");
        }
    }

    /**
     * Попробовать другой способ для ссылки, которая уже в списке (не нашлась дорожка, ошибка): прежние «🧹» и движок
     * для неё сбрасываются и берутся из нового варианта, статус обнуляется и ссылка идёт в загрузку заново.
     * Если ссылка сейчас качается или чистится, ничего не меняется, пока она не закончит.
     */
    public synchronized void submitAgain(String url, boolean forceClean, boolean video, int engine) {
        Item it = find(url);
        if (it == null) { submit(url, null, forceClean, video, engine); return; }
        boolean busy = active.contains(url) || cleaning.equals(url) || muxing.contains(url)
                || VOT.equals(it.status) || CLEAN.equals(it.status) || MUX.equals(it.status);
        if (busy) { toast("⏳ Уже идёт, дождись конца"); return; }
        it.forceClean = false;
        it.engine = -1;
        submit(url, null, forceClean, video, engine);
    }

    public synchronized void remove(String url) {
        Item it = find(url);
        if (it != null && !active.contains(url) && !cleaning.equals(url) && !muxing.contains(url)) items.remove(it);
        save();
        changed();
    }

    /** Убирает всё, что сейчас не качается и не чистится. */
    public synchronized void clear() {
        List<Item> keep = new ArrayList<Item>();
        for (Item it : items) if (active.contains(it.url) || cleaning.equals(it.url) || muxing.contains(it.url)) keep.add(it);
        items.clear();
        items.addAll(keep);
        save();
        changed();
    }

    public static String statusText(Item it) {
        if (QUEUED.equals(it.status)) return "Ждёт загрузки";
        if (VOT.equals(it.status)) return "Яндекс переводит";
        if (CLEAN.equals(it.status)) return "Ждёт очистки от «эээ»";
        if (MUX.equals(it.status)) return "Склеиваю видео с переводом";
        return it.err == null ? "" : it.err;
    }

    // ---------------------------------------------------------- сеть

    /** -1: не удалось определить, 0: нет сети, 1: мобильная, 2: Wi-Fi или Ethernet. */
    public int netKind() {
        try {
            ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
            boolean wifi = false, mobile = false;
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities c = cm.getNetworkCapabilities(n);
                if (c == null || c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;
                if (!c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue;
                NetworkInfo ni = cm.getNetworkInfo(n);
                if (ni != null && !ni.isConnected()) continue;
                if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                        || c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) wifi = true;
                else if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) mobile = true;
            }
            if (!wifi && !mobile) {
                NetworkInfo ni = cm.getActiveNetworkInfo();
                if (ni != null && ni.isConnected()) {
                    int t = ni.getType();
                    if (t == ConnectivityManager.TYPE_WIFI || t == ConnectivityManager.TYPE_ETHERNET) wifi = true;
                    else mobile = true;
                }
            }
            return wifi ? 2 : (mobile ? 1 : 0);
        } catch (Throwable t) {
            return -1;
        }
    }

    public static String netLabel(int kind) {
        switch (kind) {
            case 2: return "Wi-Fi";
            case 1: return "мобильная сеть";
            case 0: return "нет сети";
            default: return "не определена";
        }
    }

    private Network wifiNetwork() {
        try {
            ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities c = cm.getNetworkCapabilities(n);
                if (c != null && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        && (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                        || c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) return n;
            }
        } catch (Throwable t) { }
        return null;
    }

    private boolean netFits(int kind) {
        if (kind < 0) return true;                      // не определили: пробуем, при сбое вернётся в список
        return wifiOnly() ? kind == 2 : kind >= 1;
    }

    private synchronized void watchNet() {
        if (netCb != null) return;
        try {
            ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkRequest rq = new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build();
            netCb = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) { later(); }
                @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) { later(); }
                private void later() {
                    h.postDelayed(new Runnable() {
                        @Override public void run() { tryDrain(); }
                    }, 1500);                           // даём сети стать основной
                }
            };
            cm.registerNetworkCallback(rq, netCb);
        } catch (Throwable t) {
            netCb = null;
        }
    }

    public synchronized void unwatchNet() {
        if (netCb == null) return;
        try {
            ((ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE)).unregisterNetworkCallback(netCb);
        } catch (Throwable t) { }
        netCb = null;
    }

    // ---------------------------------------------------------- загрузка

    /** Вызывать при старте модуля, смене режима и появлении сети. */
    public synchronized void tryDrain() {
        if (autoMode() || forceAll) runNext();
    }

    /** До max_dl роликов одновременно, пока есть ждущие ссылки и подходящая сеть. */
    private synchronized void runNext() {
        int k = netKind();
        int limit = maxDl();
        while (active.size() < limit) {
            Item next = null;
            for (Item it : items) if (QUEUED.equals(it.status) && !active.contains(it.url)) { next = it; break; }
            if (next == null) {
                forceAll = false;
                if (active.isEmpty()) unwatchNet();
                return;
            }
            if (!netFits(k)) {
                forceAll = false;
                if (autoMode()) watchNet();
                return;
            }
            startItem(next, wifiOnly() && k == 2 ? wifiNetwork() : null);
        }
    }

    /** Кнопка «качать всё»: весь список, даже в ручном режиме. */
    public synchronized void downloadAll() {
        boolean any = false;
        for (Item it : items) {
            if (!active.contains(it.url) && ERROR.equals(it.status)) retry(it);
            if (QUEUED.equals(it.status) || CLEAN.equals(it.status) || MUX.equals(it.status)) any = true;
        }
        for (Item it : items) if (MUX.equals(it.status)) startMux(it);
        if (!any) { toast("📭"); return; }
        forceAll = true;
        save();
        changed();
        startCleaner();
        runNext();
    }

    /** Нажатие на плитку: заново именно эту ссылку. */
    public synchronized void downloadOne(Item it) {
        if (active.contains(it.url) || cleaning.equals(it.url)) return;
        if (VOT.equals(it.status)) { toast("🗣"); return; }
        if (MUX.equals(it.status)) { toast("🎞"); startMux(it); return; }
        if (CLEAN.equals(it.status)) { toast("🧹"); startCleaner(); return; }
        retry(it);
        save();
        if (CLEAN.equals(it.status)) {
            changed();
            startCleaner();
            return;
        }
        if (MUX.equals(it.status)) {
            changed();
            startMux(it);
            return;
        }
        int k = netKind();
        if (k == 0) {
            toast("📵 Нет сети: ссылка ждёт в списке");
            changed();
            return;
        }
        if (!netFits(k)) {
            toast("📶 Нужен Wi-Fi, сейчас: " + netLabel(k) + ". Выключи «Только по Wi-Fi» или дождись Wi-Fi");
            changed();
            return;
        }
        startItem(it, wifiOnly() && k == 2 ? wifiNetwork() : null);
    }

    private void startItem(final Item it, Network net) {
        final String dir = outDir();
        if (dir == null) {                                   // выбрана SD-карта, а её нет: не качаем в другое место молча
            it.status = ERROR;
            it.err = "SD-карта не найдена";
            save();
            changed();
            toast("💾⚠️");
            return;
        }
        active.add(it.url);
        changed();
        if ("v".equals(it.step) || (it.video && "o".equals(it.step))) {              // 🗣 с видео: дорожку YouTube не качаем, сразу перевод Яндекса
            toast("🗣");
            goVot(it);
            return;
        }
        String lang = prefs().getString("lang", "ru");
        final boolean dub = "d".equals(it.step);
        toast(dub ? "🤖" : "🎧");
        int mode = dub ? YtAudioBridge.MODE_DUBBED : YtAudioBridge.MODE_ORIGINAL;
        YtAudioBridge.start(app, it.url, it.title, lang, dir, false, mode, net, new YtAudioBridge.Listener() {
            @Override public void onStatus(String text) { }              // проценты наружу не идут: на плитке значок шага
            @Override public void onDone(String audioPath, String error) { finish(it, audioPath, error); }
        });
    }

    /** Закончилась загрузка оригинала или дубляжа. */
    private void finish(final Item it, String path, String error) {
        if (error == null && path != null && it.video && "o".equals(it.step)) {
            // 🎬, русский ролик: оригинальный звук уже скачан, дальше видео и склейка (как после перевода Яндекса)
            synchronized (this) {
                active.remove(it.url);
                it.status = MUX;
                it.step = "m";
                it.file = path;
                it.err = "";
                save();
                changed();
                toast("🎞⏳");
            }
            startMux(it);
            if (forceAll || autoMode()) runNext();           // слот загрузки освободился
            return;
        }
        boolean toVot = false;
        synchronized (this) {
            boolean netLost = false;
            if (error == null) {
                active.remove(it.url);
                if ("o".equals(it.step) && path != null && (cleanWanted() || it.forceClean) && it.engine != -2) {
                    it.status = CLEAN;                  // файл уже в плеере; чистка потом, по одной
                    it.step = "c";
                    it.file = path;
                    it.err = "";
                    toast("🧹⏳");
                } else {
                    items.remove(it);
                    toast("✅");
                }
            } else if (error.startsWith("Нет сети")) {
                active.remove(it.url);
                it.status = QUEUED;
                it.err = "";
                netLost = true;
                toast("📵 Сеть пропала: ссылка осталась в списке");
            } else if (!it.video && it.chain.length() > 0) {
                active.remove(it.url);
                if (!nextService(it)) {
                    it.status = ERROR;
                    it.err = "Все выбранные сервисы не справились. " + error;
                    toast("⚠️");
                }
            } else if (error.startsWith("Нет дорожки")) {
                if ("o".equals(it.step)) {
                    toVot = true;                       // слот держим, пока не решим, куда дальше
                } else {
                    active.remove(it.url);
                    it.status = NO_TRACK;
                    it.err = "Нет дорожки: русской нет, перевод Яндекса не вышел, дубляжа YouTube тоже нет";
                    toast("🚫");
                }
            } else {
                active.remove(it.url);
                it.status = ERROR;
                it.err = error;
                toast("⚠️");
            }
            save();
            changed();
            if (!toVot) {
                if (CLEAN.equals(it.status)) startCleaner();
                if (netLost) {
                    forceAll = false;
                    if (autoMode()) watchNet();
                } else if (forceAll || autoMode()) {
                    runNext();
                }
            }
        }
        if (toVot) goVot(it);
    }

    // ---------------------------------------------------------- перевод Яндекса (VOT)

    /** Нет русской дорожки: ролик уходит в VOT и слот загрузки освобождается. Нет модуля VOT: сразу дубляж YouTube. */
    private void goVot(final Item it) {
        io.execute(new Runnable() {
            @Override public void run() {
                if (it.video && "o".equals(it.step) && !it.ruChecked) {
                    it.ruChecked = true;
                    if (russianVideoDirect(it)) return;         // русский ролик: перевод Яндекса не нужен
                }
                String e = YtPipeline.votSubmit(app, it.url, it.title);
                synchronized (YtAudioQueue.this) {
                    active.remove(it.url);
                    it.err = "";
                    if (e != null && !it.video && it.chain.length() > 0) {
                        if (!nextService(it)) {
                            it.status = ERROR;
                            it.err = "Перевод Яндекса не принял ссылку";
                            toast("⚠️");
                        }
                    } else if (e == null) {
                        it.status = VOT;
                        it.step = "v";
                        toast("🗣");
                    } else if (it.video) {
                        it.status = ERROR;
                        it.err = "Перевод Яндекса не принял ссылку";
                        toast("⚠️");
                    } else {
                        it.status = QUEUED;
                        it.step = "d";
                        toast("🤖");
                    }
                    save();
                    changed();
                }
                if (e == null) startVotWatcher();
                synchronized (YtAudioQueue.this) {
                    if (forceAll || autoMode()) runNext();
                }
            }
        });
    }

    /**
     * 🎬: русский ролик с русского на русский не переводим: качаем его оригинальный звук (дальше {@link #finish} клеит его с видео).
     * true: ролик русский, загрузка оригинала запущена. false: нет или не удалось определить, дальше обычный перевод Яндекса.
     */
    private boolean russianVideoDirect(final Item it) {
        String dir = outDir();
        if (dir == null) return false;
        int k = netKind();
        Network net = wifiOnly() && k == 2 ? wifiNetwork() : null;
        boolean ru = false;
        try {
            ru = YtAudioBridge.isRussianOriginal(app, it.url, net);
        } catch (Throwable t) { }
        if (!ru) return false;
        YtAudioBridge.start(app, it.url, it.title, "ru", dir, false, YtAudioBridge.MODE_ORIGINAL, net, new YtAudioBridge.Listener() {
            @Override public void onStatus(String text) { }
            @Override public void onDone(String audioPath, String error) { finish(it, audioPath, error); }
        });
        return true;
    }

    private void startVotWatcher() {
        synchronized (this) {
            if (votOn) return;
            votOn = true;
        }
        Thread t = new Thread(new Runnable() {
            @Override public void run() { votLoop(); }
        }, "YtVotWatch");
        t.start();
    }

    /** Раз в несколько секунд читает, как дела у VOT; сколько роликов ждёт перевода, не важно. */
    private void votLoop() {
        List<Item> redo = new ArrayList<Item>();
        synchronized (this) {
            for (Item it : items) if (VOT.equals(it.status) && votRestart.remove(it.url)) redo.add(it);
        }
        for (Item it : redo) YtPipeline.votSubmit(app, it.url, it.title);    // после перезапуска перевод мог оборваться
        while (true) {
            List<Item> waiting = new ArrayList<Item>();
            synchronized (this) {
                for (Item it : items) if (VOT.equals(it.status)) waiting.add(it);
                if (waiting.isEmpty()) {
                    votOn = false;
                    return;
                }
            }
            for (Item it : waiting) {
                String[] st = YtPipeline.votState(app, it.url);
                if ("done".equals(st[0]) && it.video) {
                    synchronized (this) {
                        it.status = MUX;                                      // перевод скачан: дальше видео и склейка
                        it.step = "m";
                        it.file = st[1];
                        it.err = "";
                        save();
                        changed();
                        toast("🎞⏳");
                    }
                    YtPipeline.votRemove(app, it.url);
                    startMux(it);
                } else if ("done".equals(st[0])) {
                    synchronized (this) {
                        items.remove(it);
                        save();
                        changed();
                        toast("✅");
                    }
                    YtPipeline.votRemove(app, it.url);                        // запись в списке VOT больше не нужна, файл остаётся
                } else if (it.video && ("err".equals(st[0]) || "gone".equals(st[0]))) {
                    synchronized (this) {
                        it.status = ERROR;                                    // для видео дубляж YouTube не подходит
                        it.err = "gone".equals(st[0]) ? "Перевод Яндекса пропал" : "Перевод Яндекса: " + st[1];
                        save();
                        changed();
                        toast("⚠️");
                    }
                } else if (("err".equals(st[0]) || "gone".equals(st[0])) && it.chain.length() > 0) {
                    synchronized (this) {
                        if (!nextService(it)) {
                            it.status = ERROR;
                            it.err = "Перевод Яндекса не вышел, других сервисов в списке нет";
                            toast("⚠️");
                        }
                        save();
                        changed();
                        if (forceAll || autoMode()) runNext();
                    }
                } else if ("err".equals(st[0]) || "gone".equals(st[0])) {
                    synchronized (this) {
                        it.status = QUEUED;                                   // VOT не справился: дубляж YouTube
                        it.step = "d";
                        it.err = "";
                        save();
                        changed();
                        toast("🤖");
                        if (forceAll || autoMode()) runNext();
                    }
                }
            }
            try { Thread.sleep(3000); } catch (InterruptedException e) { synchronized (this) { votOn = false; } return; }
        }
    }

    // ---------------------------------------------------------- 🗣 с видео: склейка mp4

    /** Потолок высоты видео (настройка video_height, по умолчанию 720). */
    private int videoHeight() {
        try {
            return Math.max(144, Math.min(2160, Integer.parseInt(prefs().getString("video_height", "720").trim())));
        } catch (Throwable t) {
            return 720;
        }
    }

    /** Качает видеодорожку и склеивает её с готовым переводом в mp4; идёт в фоне, по одной на ролик. */
    private void startMux(final Item it) {
        synchronized (this) {
            if (muxing.contains(it.url)) return;
            muxing.add(it.url);
        }
        changed();
        io.execute(new Runnable() {
            @Override public void run() {
                String err = null;
                File vid = null, aac = null, out = null;
                File tr = it.file.length() > 0 ? new File(it.file) : null;
                try {
                    File dir = mediaDir(app);
                    if (dir == null) throw new IOException("SD-карта не найдена");
                    if (tr == null || !tr.isFile()) throw new IOException("Файл перевода не найден");
                    File tmp = new File(dir, ".yt-tmp");            // скрытая папка: незаконченные файлы плееры не видят
                    File vdir = new File(dir, "Видео");             // готовые mp4 отдельно от аудио: свой плейлист в плеерах
                    if (!tmp.exists() && !tmp.mkdirs()) throw new IOException("Не создать папку " + tmp);
                    if (!vdir.exists() && !vdir.mkdirs()) throw new IOException("Не создать папку " + vdir);
                    int k = netKind();
                    if (k == 0) throw new IOException("Нет сети: нажмите на плитку, когда она появится");
                    Network net = wifiOnly() && k == 2 ? wifiNetwork() : null;
                    if (!netFits(k)) throw new IOException("Нужен Wi-Fi, сейчас: " + netLabel(k));
                    vid = YtAudioBridge.fetchVideo(app, it.url, tmp, videoHeight(), net);
                    aac = FillerCleaner.toAac(tr, tmp);
                    String nm = tr.getName();
                    int dot = nm.lastIndexOf('.');
                    String base = dot > 0 ? nm.substring(0, dot) : nm;
                    out = new File(vdir, base + ".mp4");
                    for (int n = 2; out.exists(); n++) out = new File(vdir, base + " (" + n + ").mp4");
                    YtMux.mux(vid, aac, out);
                    android.media.MediaScannerConnection.scanFile(app, new String[]{out.getAbsolutePath()}, null, null);
                } catch (Throwable e) {
                    String m = e.getMessage();
                    err = m != null && m.length() > 0 ? m : String.valueOf(e);
                    if (err.length() > 120) err = err.substring(0, 120);
                } finally {
                    if (vid != null) vid.delete();
                    if (aac != null && tr != null && !aac.equals(tr)) aac.delete();
                }
                synchronized (YtAudioQueue.this) {
                    muxing.remove(it.url);
                    if (err == null) {
                        items.remove(it);
                        toast("✅");
                    } else {
                        it.status = ERROR;
                        it.err = err;
                        toast("⚠️");
                    }
                    save();
                    changed();
                }
            }
        });
    }

    // ---------------------------------------------------------- очистка от «эээ»

    private void startCleaner() {
        synchronized (this) {
            if (cleanerOn) return;
            cleanerOn = true;
        }
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); } catch (Throwable ignored) { }
                cleanLoop();
            }
        }, "YtCleaner");
        t.start();
    }

    /** По одному файлу: телефон слабый. Интернет не нужен (кроме первого раза: тогда скачивается модель). */
    private void cleanLoop() {
        while (true) {
            final Item it;
            synchronized (this) {
                Item next = null;
                for (Item x : items) if (CLEAN.equals(x.status)) { next = x; break; }
                if (next == null) {
                    cleaning = "";
                    cleanerOn = false;
                    return;
                }
                it = next;
                cleaning = it.url;
            }
            changed();
            FillerCleaner.Report rep = null;
            String err = null;
            try {
                File f = new File(it.file);
                if (!f.isFile()) throw new IOException("файл не найден");
                rep = FillerCleaner.clean(app, f, it.engine);
            } catch (Throwable t) {
                err = t.getMessage() == null ? t.toString() : t.getMessage();
            }
            synchronized (this) {
                cleaning = "";
                if (err == null) {
                    items.remove(it);
                } else {
                    it.status = ERROR;
                    it.step = "c";
                    it.err = "Очистка не вышла: " + err;
                }
                save();
            }
            changed();
            toast(err != null ? "⚠️🧹" : (rep != null && rep.count > 0 ? "✂️✅" : "👌✅"));
        }
    }

    public void toast(final String s) {
        h.post(new Runnable() {
            @Override public void run() {
                // уведомления без текста: от строки остаются только эмодзи и значки
                String g = YtNotify.glyphs(s);
                try { Toast.makeText(app, g.length() == 0 ? "🔔" : g, Toast.LENGTH_SHORT).show(); } catch (Throwable t) { }
            }
        });
    }
}
