package im.manus.universalhost;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.List;

/**
 * Варианты загрузки ролика YouTube в одном месте: и меню долгого нажатия на 🔗 в плеере, и «Поделиться» из скрипта
 * YouTube TTS (тип text/x-ytaudio или text/x-votaudio, поля clean и engine) попадают в одну и ту же очередь через
 * этот класс. Новый вариант добавляется здесь: в {@link #ALL} (меню плеера) и в {@link #submitFromIntent} (скрипт).
 */
public final class YtVariants {
    private YtVariants() { }

    public static final String MIME = "text/x-ytaudio";
    /** Тип кнопки 🎬: mp4 с видео YouTube и переводом Яндекса вместо звука. */
    public static final String MIME_VOT = "text/x-votaudio";

    public static final class Variant {
        public final String label;
        public final boolean video;
        public final boolean clean;
        /** Движок очистки «эээ» только для этого ролика: 0 Uhm, 1 Steady, 2 GigaAM; -1: как в настройках. */
        public final int engine;

        Variant(String label, boolean video, boolean clean, int engine) {
            this.label = label;
            this.video = video;
            this.clean = clean;
            this.engine = engine;
        }

        /** Первый символ-значок названия («🎧», «🧹U»). */
        public String glyph() {
            int sp = label.indexOf(' ');
            return sp > 0 ? label.substring(0, sp) : label;
        }
    }

    /** Внешние приложения для загрузки, как в меню скрипта YouTube TTS: ссылка уходит им через «Отправить» (ACTION_SEND). */
    public static final String[] APP_LABELS = {"▶ NewPipe: скачать в приложении", "⬇ Snaptube: скачать в приложении"};
    public static final String[] APP_PKGS = {"org.schabi.newpipe", "com.snaptube.premium"};

    /** Отправляет ссылку приложению с номером i из {@link #APP_PKGS}. false: приложения нет или оно не приняло ссылку. */
    public static boolean sendToApp(Context ctx, String url, int i) {
        if (ctx == null || url == null || i < 0 || i >= APP_PKGS.length) return false;
        try {
            Intent in = new Intent(Intent.ACTION_SEND);
            in.setType("text/plain");
            in.setPackage(APP_PKGS[i]);
            in.putExtra(Intent.EXTRA_TEXT, url.trim());
            in.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(in);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean isYoutube(String u) {
        if (u == null) return false;
        String s = u.toLowerCase();
        return s.startsWith("http") && (s.contains("youtu.be/") || s.contains("youtube.com/"));
    }

    /** В очередь загрузки с выбранным вариантом. false: это не ссылка YouTube. */
    public static boolean submit(Context ctx, String url, String title, Variant v) {
        YtAudioQueue q = YtAudioQueue.get(ctx);
        if (url != null) url = url.trim();
        if (!isYoutube(url)) {
            q.toast("⚠️🔗");
            return false;
        }
        q.submit(url, title, v.clean || v.engine >= 0, v.video, v.engine);
        return true;
    }

    // ---------------------------------------------------------- выбор сервиса: общий для плеера и списка загрузок

    private static final String SERVICES = "ovd";
    private static final String[] SERVICE_NAMES = {"🎧 Русская дорожка YouTube", "🗣 Перевод Яндекса", "🤖 Дубляж YouTube"};
    private static final int[] CLEAN_CODES = {-1, -2, 3, 0, 1, 2};
    private static final String[] CLEAN_NAMES = {"Очистка как в настройках", "Без очистки", "🧹 Вырезать обязательно",
            "🧹U Движок Uhm", "🧹S Движок Steady", "🧹G Движок GigaAM"};

    private interface Chosen { void at(int index); }

    private static void ask(Context ctx, String title, List<String> labels, final Chosen c) {
        boolean shown = PanelConfirm.pick(ctx, title, labels.toArray(new String[0]), -1, new PanelConfirm.OnPick() {
            @Override public void pick(int index) { c.at(index); }
        });
        if (!shown) YtAudioQueue.get(ctx).toast("⚠️");
    }

    private static String describe(String chain) {
        StringBuilder b = new StringBuilder();
        for (char ch : chain.toCharArray()) {
            int i = SERVICES.indexOf(ch);
            if (i < 0) continue;
            if (b.length() > 0) b.append(" → ");
            b.append(SERVICE_NAMES[i]);
        }
        return b.toString();
    }

    /** Один сервис, своя последовательность, видео или внешнее приложение. */
    public static void choose(final Context ctx, final String url, final String title) {
        final SharedPreferences p = ctx.getSharedPreferences("yt_choice", Context.MODE_PRIVATE);
        final String saved = p.getString("chain", "");
        final int savedClean = p.getInt("clean", -1);
        final List<String> labels = new ArrayList<String>();
        final List<Runnable> acts = new ArrayList<Runnable>();
        if (saved.length() > 0) {
            String cleanName = "";
            for (int i = 0; i < CLEAN_CODES.length; i++) if (CLEAN_CODES[i] == savedClean) cleanName = CLEAN_NAMES[i];
            labels.add("▶ Повторить: " + describe(saved) + (saved.indexOf('o') >= 0 ? "; " + cleanName : ""));
            acts.add(new Runnable() { @Override public void run() { start(ctx, url, title, saved, savedClean); } });
        }
        labels.add("🧩 Составить последовательность");
        acts.add(new Runnable() { @Override public void run() { build(ctx, url, title, ""); } });
        for (int i = 0; i < SERVICE_NAMES.length; i++) {
            final String one = SERVICES.substring(i, i + 1);
            labels.add("Только: " + SERVICE_NAMES[i]);
            acts.add(new Runnable() { @Override public void run() { askClean(ctx, url, title, one); } });
        }
        labels.add("🎬 Видео с переводом Яндекса");
        acts.add(new Runnable() { @Override public void run() {
            if (isYoutube(url)) YtAudioQueue.get(ctx).submit(url.trim(), title, false, true);
        } });
        for (int i = 0; i < APP_LABELS.length; i++) {
            final int app = i;
            labels.add(APP_LABELS[i]);
            acts.add(new Runnable() { @Override public void run() {
                if (!sendToApp(ctx, url, app)) YtAudioQueue.get(ctx).toast("⚠️");
            } });
        }
        ask(ctx, "Чем загрузить", labels, new Chosen() {
            @Override public void at(int index) { acts.get(index).run(); }
        });
    }

    /** Сервисы добавляются по одному; следующий пробуется, только если предыдущий не справился. */
    private static void build(final Context ctx, final String url, final String title, final String chain) {
        final List<String> labels = new ArrayList<String>();
        final StringBuilder rest = new StringBuilder();
        for (int i = 0; i < SERVICE_NAMES.length; i++) {
            if (chain.indexOf(SERVICES.charAt(i)) >= 0) continue;
            rest.append(SERVICES.charAt(i));
            labels.add(SERVICE_NAMES[i]);
        }
        if (chain.length() > 0) labels.add("✅ Дальше");
        String head = chain.length() == 0 ? "Первый сервис" : describe(chain) + ". Если не выйдет:";
        ask(ctx, head, labels, new Chosen() {
            @Override public void at(int index) {
                if (index >= rest.length()) { askClean(ctx, url, title, chain); return; }
                String next = chain + rest.charAt(index);
                if (next.length() == SERVICES.length()) askClean(ctx, url, title, next);
                else build(ctx, url, title, next);
            }
        });
    }

    private static void askClean(final Context ctx, final String url, final String title, final String chain) {
        if (chain.indexOf('o') < 0) { start(ctx, url, title, chain, -1); return; }   // чистится только дорожка YouTube
        ask(ctx, "Очистка «эээ» (русская дорожка)", java.util.Arrays.asList(CLEAN_NAMES), new Chosen() {
            @Override public void at(int index) { start(ctx, url, title, chain, CLEAN_CODES[index]); }
        });
    }

    private static void start(Context ctx, String url, String title, String chain, int clean) {
        YtAudioQueue q = YtAudioQueue.get(ctx);
        if (!isYoutube(url)) { q.toast("⚠️🔗"); return; }
        ctx.getSharedPreferences("yt_choice", Context.MODE_PRIVATE).edit().putString("chain", chain).putInt("clean", clean).apply();
        q.submitChain(url.trim(), title, chain, clean);
    }

    /** «Поделиться» из скрипта YouTube TTS: ссылка в тексте, название в теме, варианты в типе и полях. */
    public static boolean submitFromIntent(Context ctx, Intent intent) {
        try {
            boolean video = intent.getBooleanExtra("video", false) || MIME_VOT.equals(intent.getType());
            int engine = intent.getIntExtra("engine", -1);
            boolean clean = intent.getBooleanExtra("clean", false);
            String url = intent.getStringExtra(Intent.EXTRA_TEXT);
            String chain = intent.getStringExtra("chain");     // порядок сервисов из скрипта: буквы o, v, d
            if (!video && chain != null && chain.matches("[ovd]{1,3}") && isYoutube(url)) {
                YtAudioQueue.get(ctx).submitChain(url.trim(), intent.getStringExtra(Intent.EXTRA_SUBJECT), chain,
                        engine >= 0 || engine == -2 ? engine : clean ? 3 : -1);
                return true;
            }
            return submit(ctx, url, intent.getStringExtra(Intent.EXTRA_SUBJECT),
                    new Variant("", video, clean, engine));
        } catch (Throwable t) {
            return false;
        }
    }
}
