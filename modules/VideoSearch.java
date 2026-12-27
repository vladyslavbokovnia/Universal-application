package im.manus.plugins;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.View;
import android.view.accessibility.AccessibilityEvent;
import android.view.inputmethod.EditorInfo;
import android.widget.*;
import im.manus.universalhost.IMainViewProvider;
import im.manus.universalhost.IPlugin;
import java.io.*;
import java.lang.reflect.*;
import java.net.*;
import java.util.*;
import org.json.*;

/** Поиск роликов по примерному описанию: список и запуск берутся у работающего «Аудиоплеера». */
public class VideoSearch implements IPlugin, IMainViewProvider {
    private static final String URL_EMB = "http://127.0.0.1:8081/v1/embeddings";
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Object> items = new ArrayList<Object>();
    private final List<String> names = new ArrayList<String>();
    private HashMap<String, float[]> cache;
    private volatile int seq;
    private Context app;

    @Override public String getName() { return "Поиск роликов"; }
    @Override public int getVersion() { return 1; }
    @Override public String getDescription() { return "Поиск по примерному описанию среди роликов аудиоплеера"; }
    @Override public String getIconName() { return "ic_launcher"; }
    @Override public void init(Context c) { app = c.getApplicationContext(); }
    @Override public void stop() { seq++; }
    @Override public void onAccessibilityEvent(AccessibilityEvent e, AccessibilityService s) { }
    @Override public Object execute(Map<String, ?> d) { return null; }
    public Bitmap createIcon(int size) { Bitmap b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888); android.graphics.Canvas c = new android.graphics.Canvas(b); c.scale(size / 96f, size / 96f); android.graphics.Paint p = new android.graphics.Paint(1); p.setColor(-1); p.setStyle(android.graphics.Paint.Style.STROKE); p.setStrokeWidth(6); p.setStrokeCap(android.graphics.Paint.Cap.ROUND); c.drawCircle(40, 40, 28, p); c.drawLine(61, 61, 84, 84, p); p.setStyle(android.graphics.Paint.Style.FILL); android.graphics.Path t = new android.graphics.Path(); t.moveTo(32, 26); t.lineTo(32, 54); t.lineTo(55, 40); t.close(); c.drawPath(t, p); return b; }

    private static Object player() { return System.getProperties().get("manus.audioplayer.live"); }

    private static Object field(Object o, String n) throws Exception {
        Field f = o.getClass().getDeclaredField(n);
        f.setAccessible(true);
        return f.get(o);
    }

    @Override public View createMainView(final Context c) {
        if (app == null) app = c.getApplicationContext();
        LinearLayout root = new LinearLayout(c);
        root.setOrientation(LinearLayout.VERTICAL);
        final EditText q = new EditText(c);
        q.setHint("Опишите ролик своими словами");
        q.setSingleLine(true);
        q.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        final TextView status = new TextView(c);
        ListView list = new ListView(c);
        final ArrayAdapter<String> ad = new ArrayAdapter<String>(c, android.R.layout.simple_list_item_1, new ArrayList<String>());
        list.setAdapter(ad);
        root.addView(q);
        root.addView(status);
        root.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        q.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int a, KeyEvent e) {
                search(q.getText().toString().trim(), ad, status);
                return true;
            }
        });
        list.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override public void onItemClick(AdapterView<?> p, View v, int pos, long id) { play(c, pos, false); }
        });
        list.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            @Override public boolean onItemLongClick(AdapterView<?> p, View v, int pos, long id) { play(c, pos, true); return true; }
        });
        search("", ad, status);
        return root;
    }

    /** Тап: играть в плеере; долгое нажатие на 🎬: открыть картинку. */
    private void play(Context c, int pos, boolean video) {
        try {
            Object pl = player(), t = items.get(pos);
            if (pl == null) { Toast.makeText(c, "Включите модуль «Аудиоплеер»", Toast.LENGTH_LONG).show(); return; }
            if (video && (Boolean) field(t, "video")) {
                Method m = pl.getClass().getDeclaredMethod("playVideo", Context.class, t.getClass());
                m.setAccessible(true);
                m.invoke(pl, c, t);
            } else {
                int i = ((List<?>) field(pl, "tracks")).indexOf(t);
                pl.getClass().getMethod("playAt", int.class).invoke(pl, i);
            }
        } catch (Exception e) { Toast.makeText(c, "Не вышло: " + e, Toast.LENGTH_LONG).show(); }
    }

    private void show(List<Object> ts, List<String> ns, ArrayAdapter<String> ad) {
        items.clear(); items.addAll(ts);
        names.clear(); names.addAll(ns);
        ad.clear(); ad.addAll(names);
    }

    private void search(final String query, final ArrayAdapter<String> ad, final TextView status) {
        final int my = ++seq;
        final List<Object> ts = new ArrayList<Object>();
        final List<String> ns = new ArrayList<String>();
        try {
            Object pl = player();
            if (pl == null) { status.setText("Включите модуль «Аудиоплеер»"); return; }
            List<?> all = (List<?>) field(pl, "tracks");
            if (all.isEmpty()) {
                Method m = pl.getClass().getDeclaredMethod("loadTracks");
                m.setAccessible(true);
                m.invoke(pl);
            }
            for (Object t : all) {
                String a = String.valueOf(field(t, "artist"));
                String n = String.valueOf(field(t, "title")).replace('_', ' ');
                if (!a.equals("null") && !a.startsWith("<")) n += " — " + a;
                ts.add(t);
                ns.add(((Boolean) field(t, "video") ? "🎬 " : "") + n);
            }
        } catch (Exception e) { status.setText("Ошибка: " + e); return; }
        if (query.length() == 0) { show(ts, ns, ad); status.setText("Роликов: " + ts.size()); return; }

        // сразу — порядок по словам, потом модель уточняет
        final float[] score = new float[ns.size()];
        for (String w : query.toLowerCase().split("\\s+")) {
            String stem = w.length() > 4 ? w.substring(0, w.length() - 2) : w;
            for (int i = 0; i < ns.size(); i++) if (ns.get(i).toLowerCase().contains(stem)) score[i]++;
        }
        sorted(ts, ns, score, ad);
        status.setText("По словам. Модель думает…");
        new Thread(new Runnable() {
            @Override public void run() {
                String msg = "По смыслу (модель)";
                final float[] s = new float[ns.size()];
                try { rank(query, ns, s, my); }
                catch (Exception e) { msg = "Модель недоступна, поиск по словам: " + e.getMessage(); s[0] = Float.NaN; }
                final String m = msg;
                main.post(new Runnable() {
                    @Override public void run() {
                        if (my != seq) return;
                        if (s.length > 0 && !Float.isNaN(s[0])) sorted(ts, ns, s, ad);
                        status.setText(m);
                    }
                });
            }
        }).start();
    }

    private void sorted(List<Object> ts, List<String> ns, final float[] score, ArrayAdapter<String> ad) {
        List<Integer> order = new ArrayList<Integer>();
        for (int i = 0; i < ns.size(); i++) order.add(i);
        Collections.sort(order, new Comparator<Integer>() {
            @Override public int compare(Integer a, Integer b) { return Float.compare(score[b], score[a]); }
        });
        List<Object> t2 = new ArrayList<Object>();
        List<String> n2 = new ArrayList<String>();
        for (int i : order) { t2.add(ts.get(i)); n2.add(ns.get(i)); }
        show(t2, n2, ad);
    }

    @SuppressWarnings("unchecked")
    private synchronized void rank(String query, List<String> ns, float[] out, int my) throws Exception {
        File file = new File(app.getFilesDir(), "videosearch.bin");
        if (cache == null) {
            try (ObjectInputStream in = new ObjectInputStream(new FileInputStream(file))) {
                cache = (HashMap<String, float[]>) in.readObject();
            } catch (Exception e) { cache = new HashMap<String, float[]>(); }
        }
        float[] q = embed(Collections.singletonList("query: " + query)).get(0);
        List<String> todo = new ArrayList<String>();
        for (String n : ns) if (!cache.containsKey(n)) todo.add(n);
        for (int i = 0; i < todo.size() && my == seq; i += 8) {
            List<String> part = todo.subList(i, Math.min(i + 8, todo.size()));
            List<String> in = new ArrayList<String>();
            for (String n : part) in.add("passage: " + (n.length() > 300 ? n.substring(0, 300) : n));
            List<float[]> v = embed(in);
            for (int k = 0; k < part.size(); k++) cache.put(part.get(k), v.get(k));
        }
        if (!todo.isEmpty()) {
            try (ObjectOutputStream o = new ObjectOutputStream(new FileOutputStream(file))) { o.writeObject(cache); }
        }
        for (int i = 0; i < ns.size(); i++) {
            float[] v = cache.get(ns.get(i));
            if (v == null) continue;
            double dot = 0, a = 0, b = 0;
            for (int k = 0; k < v.length; k++) { dot += q[k] * v[k]; a += q[k] * q[k]; b += v[k] * v[k]; }
            out[i] = (float) (dot / Math.sqrt(a * b + 1e-9));
        }
    }

    private static List<float[]> embed(List<String> input) throws Exception {
        HttpURLConnection h = (HttpURLConnection) new URL(URL_EMB).openConnection();
        h.setConnectTimeout(2000);
        h.setReadTimeout(120000);
        h.setDoOutput(true);
        h.setRequestProperty("Content-Type", "application/json");
        try (OutputStream o = h.getOutputStream()) {
            o.write(new JSONObject().put("input", new JSONArray(input)).toString().getBytes("UTF-8"));
        }
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        try (InputStream in = h.getInputStream()) {
            byte[] b = new byte[8192];
            for (int n; (n = in.read(b)) > 0; ) buf.write(b, 0, n);
        }
        JSONArray data = new JSONObject(buf.toString("UTF-8")).getJSONArray("data");
        List<float[]> res = new ArrayList<float[]>();
        for (int i = 0; i < data.length(); i++) {
            JSONArray e = data.getJSONObject(i).getJSONArray("embedding");
            float[] v = new float[e.length()];
            for (int k = 0; k < v.length; k++) v[k] = (float) e.getDouble(k);
            res.add(v);
        }
        return res;
    }
}
