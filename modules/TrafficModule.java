package im.manus.plugins;

import android.accessibilityservice.AccessibilityService;
import android.app.usage.NetworkStats;
import android.app.usage.NetworkStatsManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.TrafficStats;
import android.os.BatteryManager;
import android.os.Build;
import android.os.SystemClock;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import im.manus.universalhost.IPlugin;
import im.manus.universalhost.ISettingsProvider;
import im.manus.universalhost.SettingItem;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Traffic: индикация сети отдельным модулем (раньше цифры были частью AnTTS).
 *
 * - цифры месячного мобильного трафика (ГБ): одно окно-наложение, не перехватывает касания, тёмный контур;
 * - если подключён Wi-Fi, вместо мобильных цифр показываются значок Wi-Fi и объём по Wi-Fi за тот же период;
 * - пока идёт приём данных, цифры (по мобильной сети) или значок Wi-Fi (по Wi-Fi) плавно пульсируют так же,
 *   как полоса заряда и становятся жирнее (настройка): пульсирует только белая заливка, контур остаётся;
 * - полоса заряда внизу экрана (копия полосы из RecentAppsPanel; там она тоже остаётся).
 * Старые значения (угол, размер, день начала периода) берутся из настроек AnTTS, пока не заданы здесь.
 */
public class TrafficModule implements IPlugin, ISettingsProvider {

    private static final String PREFS = "module_Traffic";
    private static final String OLD_PREFS = "module_AnTTS";
    private static final String BATTERY_OLD_PREFS = "module_RecentAppsPanel";
    private static final long REFRESH_MS = 2000L;
    private static final long RAISE_DELAY_MS = 3000L;      // после AnTTS (2 с) и других модулей: цифры сверху
    private static final long PULSE_TICK_MS = 250L;        // как у полосы заряда: редкая перерисовка (удобно для e-ink)
    private static final long PULSE_PERIOD_MS = 2400L;

    private SharedPreferences cfg;
    private SharedPreferences oldCfg;
    private SharedPreferences batteryOldCfg;
    private int corner;
    private int sizeSp = 27;
    private int startDay = 1;
    private int weight;            // 0 тонкие, 1 лёгкие, 2 обычные
    private int outlinePercent = 8;
    private boolean blinkOnDownload = true;   // пульсация при приёме данных
    private boolean showWifi = true;          // значок Wi-Fi
    private boolean showWifiDigits = true;    // объём по Wi-Fi рядом со значком
    private int pulseWeight = 2;              // толщина при пульсации: 0 как обычно, 1 жирнее, 2 очень жирные
    private boolean batteryEnabled = true;    // полоса заряда
    private boolean chargeDots;               // при зарядке статичные точки вместо пульсации

    // определение загрузки: скорость приёма между двумя опросами
    private static final long DOWNLOAD_BYTES_PER_SEC = 30L * 1024L;   // ниже: считаем, что загрузки нет
    private static final int QUIET_TICKS_TO_STOP = 2;                 // сколько тихих опросов подряд до остановки пульсации
    private long lastMobileRx = -1L;
    private long lastTotalRx = -1L;
    private long lastRxTime;
    private int mobileQuiet;
    private int wifiQuiet;
    private boolean mobilePulse;
    private boolean wifiPulse;

    private AccessibilityService svc;
    private Handler main;
    private WindowManager wm;
    private Digits digits;
    private BatteryBar battery;
    private WindowManager.LayoutParams batteryLp;
    private boolean receiverRegistered;
    private String text = "";
    private String wifiText = "";
    private boolean wifiOn;
    private volatile boolean active;

    @Override public String getName() { return "Traffic"; }
    @Override public int getVersion() { return 2; }
    @Override public String getDescription() { return "Цифры мобильного трафика, значок Wi-Fi, полоса заряда"; }
    @Override public String getIconName() { return "ic_launcher"; }

    @Override
    public void init(Context context) {
        stop();
        if (!(context instanceof AccessibilityService)) return;
        svc = (AccessibilityService) context;
        main = new Handler(Looper.getMainLooper());
        wm = (WindowManager) svc.getSystemService(Context.WINDOW_SERVICE);
        cfg = svc.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        oldCfg = svc.getSharedPreferences(OLD_PREFS, Context.MODE_PRIVATE);
        batteryOldCfg = svc.getSharedPreferences(BATTERY_OLD_PREFS, Context.MODE_PRIVATE);
        loadConfig();
        active = true;
        lastMobileRx = -1L;
        lastTotalRx = -1L;
        mobileQuiet = 0;
        wifiQuiet = 0;
        mobilePulse = false;
        wifiPulse = false;
        try {
            digits = new Digits();
            wifiOn = (showWifi || showWifiDigits) && isWifiActive();
            digits.setWifiIcon(showWifi);
            digits.setWifi(wifiOn);
            wifiText = wifiOn && showWifiDigits ? wifiMonthlyText() : "";
            digits.setWifiText(wifiText);
            digits.show();
            text = monthlyText();
            digits.setText(text);
            main.postDelayed(refreshTask, REFRESH_MS);
            main.postDelayed(raiseTask, RAISE_DELAY_MS);
        } catch (Throwable t) {
            stop();
            return;
        }
        if (batteryEnabled) {
            try {
                buildBattery();
                registerBatteryReceiver();
            } catch (Throwable ignored) { }
        }
    }

    @Override
    public void stop() {
        active = false;
        if (main != null) main.removeCallbacksAndMessages(null);
        if (svc != null && receiverRegistered) {
            try { svc.unregisterReceiver(batteryReceiver); } catch (Throwable ignored) { }
        }
        receiverRegistered = false;
        if (battery != null) {
            try { if (wm != null) wm.removeView(battery); } catch (Throwable ignored) { }
            battery = null;
        }
        if (digits != null) { digits.hide(); digits = null; }
        svc = null;
    }

    @Override
    public Object execute(Map<String, ?> data) {
        if (active && digits != null) {
            text = monthlyText();
            digits.setText(text);
        }
        return null;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event, AccessibilityService service) { }

    private final Runnable refreshTask = new Runnable() {
        @Override public void run() {
            if (!active || digits == null) return;
            String t = monthlyText();
            if (!t.equals(text)) {
                text = t;
                digits.setText(t);
            }
            boolean w = (showWifi || showWifiDigits) && isWifiActive();
            if (w != wifiOn) {
                wifiOn = w;
                digits.setWifi(w);
            }
            String wt = wifiOn && showWifiDigits ? wifiMonthlyText() : "";
            if (!wt.equals(wifiText)) {
                wifiText = wt;
                digits.setWifiText(wt);
            }
            if (blinkOnDownload) updatePulse(); else digits.setPulse(false, false);
            main.postDelayed(this, REFRESH_MS);
        }
    };

    private final Runnable raiseTask = new Runnable() {
        @Override public void run() {
            if (!active) return;
            if (digits != null) digits.raise();
            if (battery != null && batteryLp != null) {
                try {
                    wm.removeView(battery);
                    wm.addView(battery, batteryLp);
                } catch (Throwable ignored) { }
            }
        }
    };

    // ---------------------------------------------------------------- настройки

    private static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }

    private int intPref(String key, int def) {
        if (cfg.contains(key)) return cfg.getInt(key, def);
        return oldCfg.getInt(key, def);
    }

    /** Настройки полосы заряда: пока не заданы здесь, берутся из RecentAppsPanel. */
    private boolean batteryPref(String key, boolean def) {
        if (cfg.contains(key)) return cfg.getBoolean(key, def);
        return batteryOldCfg.getBoolean(key, def);
    }

    private void loadConfig() {
        corner = clamp(intPref("digits_corner", 0), 0, 5);
        sizeSp = clamp(intPref("digits_size", 27), 12, 48);
        startDay = clamp(intPref("traffic_start_day", 1), 1, 31);
        weight = clamp(cfg.getInt("digits_weight", 0), 0, 2);
        outlinePercent = clamp(cfg.getInt("digits_outline", 8), 2, 20);
        blinkOnDownload = cfg.getBoolean("traffic_blink", true);
        showWifi = cfg.getBoolean("traffic_wifi", true);
        showWifiDigits = cfg.getBoolean("traffic_wifi_digits", true);
        pulseWeight = clamp(cfg.getInt("digits_pulse_weight", 2), 0, 2);
        batteryEnabled = batteryPref("battery_bar", true);
        chargeDots = batteryPref("battery_charge_dots", false);
    }

    @Override
    public List<SettingItem> getSettingsSchema() {
        List<SettingItem> l = new ArrayList<SettingItem>();
        l.add(SettingItem.section("📶 Цифры мобильного трафика"));
        l.add(SettingItem.choice("digits_corner", "📍 Где показывать", "",
                Arrays.asList("Сверху по центру", "Сверху слева", "Сверху справа",
                        "Снизу по центру", "Снизу слева", "Снизу справа"), 0));
        l.add(SettingItem.slider("digits_size", "🔠 Размер цифр", "sp", 12, 48, 2, 27));
        l.add(SettingItem.choice("digits_weight", "💪 Толщина цифр", "",
                Arrays.asList("Тонкие", "Лёгкие", "Обычные"), 0));
        l.add(SettingItem.choice("digits_pulse_weight", "🔤 Толщина при пульсации", "Во время загрузки цифры становятся жирнее",
                Arrays.asList("Как обычно", "Жирнее", "Очень жирные"), 2));
        l.add(SettingItem.slider("digits_outline", "🖍 Толщина контура", "%", 2, 20, 1, 8));
        l.add(SettingItem.slider("traffic_start_day", "📅 День начала учётного периода", "", 1, 31, 1, 1));
        l.add(SettingItem.toggle("traffic_blink", "💡 Пульсировать при загрузке",
                "Пока идёт приём данных, цифры (мобильная сеть) или значок Wi-Fi плавно пульсируют, как полоса заряда", true));
        l.add(SettingItem.toggle("traffic_wifi", "📡 Значок Wi-Fi",
                "Когда подключён Wi-Fi, показывается значок (цифры Wi-Fi включаются отдельно)", true));
        l.add(SettingItem.toggle("traffic_wifi_digits", "📡 Объём по Wi-Fi",
                "На Wi-Fi вместо мобильных цифр: сколько принято и передано по Wi-Fi за учётный период, ГБ (можно без значка)", true));
        l.add(SettingItem.section("🔋 Полоса заряда"));
        l.add(SettingItem.toggle("battery_bar", "🔋 Полоса заряда", "Тонкая полоса внизу экрана", true));
        l.add(SettingItem.toggle("battery_charge_dots", "⚫ Точки при зарядке",
                "Во время зарядки полоса не мигает, а показывается статичными точками", false));
        return l;
    }

    @Override
    public void onSettingChanged(String key) {
        if (svc == null || !active) return;
        Context c = svc;
        stop();
        init(c);
    }

    @Override
    public Bitmap createIcon(int size) {
        Bitmap b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        float s = size / 96f;
        p.setColor(Color.WHITE);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(4f * s);
        p.setStrokeJoin(Paint.Join.ROUND);
        p.setStrokeCap(Paint.Cap.ROUND);
        Path up = new Path();                                   // стрелка вверх
        up.moveTo(34 * s, 70 * s); up.lineTo(34 * s, 26 * s);
        up.moveTo(22 * s, 38 * s); up.lineTo(34 * s, 26 * s); up.lineTo(46 * s, 38 * s);
        c.drawPath(up, p);
        Path down = new Path();                                 // стрелка вниз
        down.moveTo(62 * s, 26 * s); down.lineTo(62 * s, 70 * s);
        down.moveTo(50 * s, 58 * s); down.lineTo(62 * s, 70 * s); down.lineTo(74 * s, 58 * s);
        c.drawPath(down, p);
        return b;
    }

    // ---------------------------------------------------------------- сеть

    /** Wi-Fi: активная сеть устройства идёт через Wi-Fi (в том числе VPN поверх Wi-Fi). */
    private boolean isWifiActive() {
        try {
            ConnectivityManager cm = (ConnectivityManager) svc.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            if (Build.VERSION.SDK_INT >= 23) {
                Network n = cm.getActiveNetwork();
                if (n == null) return false;
                NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                return nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
            }
            NetworkInfo ni = cm.getActiveNetworkInfo();
            return ni != null && ni.isConnected() && ni.getType() == ConnectivityManager.TYPE_WIFI;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Скорость приёма между опросами отдельно по мобильной сети и по Wi-Fi (вся минус мобильная). */
    private void updatePulse() {
        long mobile = TrafficStats.getMobileRxBytes();
        long total = TrafficStats.getTotalRxBytes();
        long now = SystemClock.elapsedRealtime();
        boolean mobileUnsupported = mobile == TrafficStats.UNSUPPORTED;
        boolean totalUnsupported = total == TrafficStats.UNSUPPORTED;
        if (mobileUnsupported && totalUnsupported) { digits.setPulse(false, false); return; }
        if (lastMobileRx >= 0L || lastTotalRx >= 0L) {
            long dt = now - lastRxTime;
            if (dt > 0L) {
                long mobileRate = mobileUnsupported ? 0L : Math.max(0L, mobile - lastMobileRx) * 1000L / dt;
                long totalRate = totalUnsupported ? mobileRate : Math.max(0L, total - lastTotalRx) * 1000L / dt;
                long wifiRate;
                if (mobileUnsupported) {            // мобильную сеть отдельно не считает: весь приём относим к активной сети
                    wifiRate = wifiOn ? totalRate : 0L;
                    mobileRate = wifiOn ? 0L : totalRate;
                } else {
                    wifiRate = Math.max(0L, totalRate - mobileRate);
                }
                if (mobileRate >= DOWNLOAD_BYTES_PER_SEC) { mobileQuiet = 0; mobilePulse = true; }
                else if (++mobileQuiet >= QUIET_TICKS_TO_STOP) mobilePulse = false;
                if (wifiRate >= DOWNLOAD_BYTES_PER_SEC) { wifiQuiet = 0; wifiPulse = true; }
                else if (++wifiQuiet >= QUIET_TICKS_TO_STOP) wifiPulse = false;
                digits.setPulse(mobilePulse, wifiPulse && wifiOn);
            }
        }
        lastMobileRx = mobile;
        lastTotalRx = total;
        lastRxTime = now;
    }

    // ---------------------------------------------------------------- трафик

    private int dp(int v) { return (int) (v * svc.getResources().getDisplayMetrics().density); }

    private long periodStartMillis() {
        long now = System.currentTimeMillis();
        Calendar cycle = Calendar.getInstance();
        cycle.setTimeInMillis(now);
        cycle.set(Calendar.DAY_OF_MONTH, Math.min(startDay, cycle.getActualMaximum(Calendar.DAY_OF_MONTH)));
        cycle.set(Calendar.HOUR_OF_DAY, 0);
        cycle.set(Calendar.MINUTE, 0);
        cycle.set(Calendar.SECOND, 0);
        cycle.set(Calendar.MILLISECOND, 0);
        if (now < cycle.getTimeInMillis()) cycle.add(Calendar.MONTH, -1);
        return cycle.getTimeInMillis();
    }

    /** Мобильный трафик (приём + передача) за учётный период, ГБ; «—», если нет доступа к статистике. */
    private String monthlyText() { return statsText(ConnectivityManager.TYPE_MOBILE, null); }

    /** Объём по Wi-Fi за тот же период, ГБ. */
    private String wifiMonthlyText() { return statsText(ConnectivityManager.TYPE_WIFI, ""); }

    private String statsText(int type, String subscriber) {
        try {
            NetworkStatsManager m = (NetworkStatsManager) svc.getSystemService(Context.NETWORK_STATS_SERVICE);
            NetworkStats.Bucket b = m.querySummaryForDevice(
                    type, subscriber, periodStartMillis(), System.currentTimeMillis());
            long bytes = Math.max(0L, b.getRxBytes()) + Math.max(0L, b.getTxBytes());
            return String.format(Locale.getDefault(), "%.2f", bytes / 1e9);
        } catch (Throwable t) {
            return "\u2014";
        }
    }

    /** Общая плавная кривая пульсации (как у полосы заряда): 1 → 0.12 → 1 за период. */
    static float pulseValue() {
        float t = (SystemClock.uptimeMillis() % PULSE_PERIOD_MS) / (float) PULSE_PERIOD_MS;
        float p = t < 0.5f ? t * 2f : (1f - t) * 2f;
        return 1f - 0.88f * (p * p * (3f - 2f * p));
    }

    // ---------------------------------------------------------------- полоса заряда

    private void buildBattery() {
        battery = new BatteryBar(svc, chargeDots);
        batteryLp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, dp(4), WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        batteryLp.gravity = Gravity.BOTTOM;
        wm.addView(battery, batteryLp);
    }

    private final BroadcastReceiver batteryReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            if (intent == null || battery == null) return;
            int level = intent.getIntExtra("level", -1);
            int scale = intent.getIntExtra("scale", -1);
            int status = intent.getIntExtra("status", BatteryManager.BATTERY_STATUS_UNKNOWN);
            boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL;
            battery.setCharging(charging);
            if (level >= 0 && scale > 0) battery.setLevel(level / (float) scale);
        }
    };

    private void registerBatteryReceiver() {
        IntentFilter bf = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        Intent sticky;
        if (Build.VERSION.SDK_INT >= 33) {
            sticky = svc.registerReceiver(batteryReceiver, bf, Context.RECEIVER_NOT_EXPORTED);
        } else {
            sticky = svc.registerReceiver(batteryReceiver, bf);
        }
        receiverRegistered = true;
        if (sticky != null) batteryReceiver.onReceive(svc, sticky);
    }

    private static final class BatteryBar extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final boolean dotsWhileCharging;   // при зарядке рисовать статичные точки вместо пульсации
        private final float dotRadius;
        private final float dotStep;
        private float level;
        private boolean charging;
        private boolean pulsing;
        private final Runnable tick = new Runnable() {
            @Override public void run() { if (pulsing) { invalidate(); postDelayed(this, PULSE_TICK_MS); } }
        };

        BatteryBar(Context c, boolean dotsWhileCharging) {
            super(c);
            this.dotsWhileCharging = dotsWhileCharging;
            float d = c.getResources().getDisplayMetrics().density;
            this.dotRadius = 1.5f * d;
            this.dotStep = 6f * d;
        }

        void setLevel(float v) { level = Math.max(0f, Math.min(1f, v)); invalidate(); }

        void setCharging(boolean v) {
            charging = v;
            boolean pulse = v && !dotsWhileCharging;
            if (pulse != pulsing) {
                pulsing = pulse;
                removeCallbacks(tick);
                if (pulse) postDelayed(tick, PULSE_TICK_MS);
            }
            invalidate();
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (pulsing) {
                removeCallbacks(tick);
                postDelayed(tick, PULSE_TICK_MS);
            }
        }

        @Override protected void onDetachedFromWindow() {
            removeCallbacks(tick);
            super.onDetachedFromWindow();
        }

        @Override protected void onDraw(Canvas canvas) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.BLACK);
            paint.setAlpha(255);
            canvas.drawRect(0f, 0f, getWidth(), getHeight(), paint);
            paint.setColor(Color.WHITE);
            float filled = getWidth() * level;
            if (charging && dotsWhileCharging) {
                float cy = getHeight() / 2f;
                float r = Math.min(dotRadius, getHeight() / 2f);
                for (float x = dotStep / 2f; x <= filled; x += dotStep) canvas.drawCircle(x, cy, r, paint);
                return;
            }
            paint.setAlpha((int) ((pulsing ? pulseValue() : 1f) * 255f));
            canvas.drawRect(0f, 0f, filled, getHeight(), paint);
            paint.setAlpha(255);
        }
    }

    // ---------------------------------------------------------------- окно

    private final class Digits {
        private final OutlinedText view = new OutlinedText(svc, sizeSp, weight, outlinePercent, pulseWeight);
        private WindowManager.LayoutParams lp;
        private boolean shown;

        void setWifi(boolean on) { view.setWifi(on); }

        void setWifiIcon(boolean on) { view.setWifiIcon(on); }

        void setWifiText(String t) { view.setWifiText(t); }

        /** Пульсация цифр и значка Wi-Fi; вызывается только из главного потока. */
        void setPulse(boolean digitsPulse, boolean wifiPulseOn) { view.setPulse(digitsPulse, wifiPulseOn); }

        void show() {
            if (shown) return;
            lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            int vertical = corner >= 3 ? Gravity.BOTTOM : Gravity.TOP;
            int horizontal;
            switch (corner % 3) {
                case 1: horizontal = Gravity.START; break;
                case 2: horizontal = Gravity.END; break;
                default: horizontal = Gravity.CENTER_HORIZONTAL; break;
            }
            lp.gravity = vertical | horizontal;
            lp.x = (corner % 3 == 0) ? 0 : dp(8);
            lp.y = dp(2);
            wm.addView(view, lp);
            shown = true;
        }

        void setText(String t) { view.setText(t); }

        /** Окно убирается и добавляется заново: в своём слое последнее добавленное лежит выше остальных. */
        void raise() {
            if (!shown || lp == null) return;
            try {
                wm.removeView(view);
                wm.addView(view, lp);
            } catch (Throwable ignored) { }
        }

        void hide() {
            view.setPulse(false, false);
            if (!shown) return;
            shown = false;
            try { wm.removeView(view); } catch (Throwable ignored) { }
        }
    }

    /** Белые цифры и значок Wi-Fi с тонким тёмным контуром; при пульсации меняется только белая заливка. */
    private static final class OutlinedText extends View {
        private final Paint fill;          // обычная толщина
        private final Paint stroke;
        private final Paint fillBold;      // толщина при пульсации (если не «как обычно», то другой шрифт)
        private final Paint strokeBold;
        private final Paint glyph = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF arc = new RectF();
        private final float pad;
        private final float strokeW;
        private final float thick;         // толщина дуг значка Wi-Fi
        private final float thickBold;     // то же при пульсации
        private final float dotR;
        private final float radius;        // радиус внешней дуги
        private final float glyphW;
        private final float gap;           // между значком и цифрами Wi-Fi
        private final float segGap;        // между мобильными цифрами и значком
        private String text = "";
        private String wifiText = "";
        private boolean wifi;
        private boolean wifiIcon = true;   // значок можно скрыть, оставив цифры Wi-Fi
        private boolean pulseText;
        private boolean pulseWifi;
        private boolean ticking;
        private final Runnable tick = new Runnable() {
            @Override public void run() {
                if (!(pulseText || pulseWifi)) { ticking = false; return; }
                invalidate();
                postDelayed(this, PULSE_TICK_MS);
            }
        };

        OutlinedText(Context c, float sizeSp, int weight, int outlinePercent, int pulseWeight) {
            super(c);
            float px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sizeSp, c.getResources().getDisplayMetrics());
            float outline = Math.max(1.5f, px * outlinePercent / 100f);
            Typeface tf = typeface(weight);
            Typeface tfBold = pulseWeight == 0 ? tf : boldTypeface(pulseWeight);
            fill = textPaint(tf, px);
            stroke = strokePaint(tf, px, outline);
            fillBold = textPaint(tfBold, px);
            strokeBold = strokePaint(tfBold, px, outline);
            strokeW = outline;
            pad = strokeW;
            float[] thickness = {0.055f, 0.075f, 0.10f};
            thick = Math.max(1.5f, px * thickness[Math.max(0, Math.min(2, weight))]);
            float boldK = pulseWeight == 0 ? 0f : (pulseWeight == 1 ? 0.11f : 0.14f);
            thickBold = Math.max(thick, px * boldK);
            dotR = Math.max(thickBold * 0.9f, px * 0.05f);
            radius = px * 0.72f * 0.92f;
            glyphW = radius * 1.4143f + thickBold;
            gap = px * 0.18f;
            segGap = px * 0.5f;
            glyph.setStrokeCap(Paint.Cap.ROUND);
        }

        private static Paint textPaint(Typeface tf, float px) {
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setTypeface(tf);
            p.setTextSize(px);
            p.setColor(Color.WHITE);
            return p;
        }

        private static Paint strokePaint(Typeface tf, float px, float width) {
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setTypeface(tf);
            p.setTextSize(px);
            p.setColor(Color.BLACK);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(width);
            p.setStrokeJoin(Paint.Join.ROUND);
            return p;
        }

        private static Typeface typeface(int weight) {
            if (Build.VERSION.SDK_INT >= 28) {
                int w = weight == 0 ? 100 : (weight == 1 ? 300 : 500);
                return Typeface.create(Typeface.create("sans-serif", Typeface.NORMAL), w, false);
            }
            String family = weight == 0 ? "sans-serif-thin" : (weight == 1 ? "sans-serif-light" : "sans-serif-medium");
            return Typeface.create(family, Typeface.NORMAL);
        }

        /** Шрифт для пульсации: 1 жирнее, 2 очень жирный. */
        private static Typeface boldTypeface(int level) {
            if (Build.VERSION.SDK_INT >= 28) {
                return Typeface.create(Typeface.create("sans-serif", Typeface.NORMAL), level == 1 ? 600 : 800, false);
            }
            return level == 1 ? Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    : Typeface.create("sans-serif", Typeface.BOLD);
        }

        void setText(String t) {
            if (t == null) t = "";
            if (t.equals(text)) return;
            text = t;
            requestLayout();
            invalidate();
        }

        void setWifiText(String t) {
            if (t == null) t = "";
            if (t.equals(wifiText)) return;
            wifiText = t;
            requestLayout();
            invalidate();
        }

        void setWifiIcon(boolean on) {
            if (on == wifiIcon) return;
            wifiIcon = on;
            requestLayout();
            invalidate();
        }

        void setWifi(boolean on) {
            if (on == wifi) return;
            wifi = on;
            requestLayout();
            invalidate();
        }

        void setPulse(boolean digitsPulse, boolean wifiPulseOn) {
            if (digitsPulse == pulseText && wifiPulseOn == pulseWifi) return;
            pulseText = digitsPulse;
            pulseWifi = wifiPulseOn;
            removeCallbacks(tick);
            ticking = false;
            if (pulseText || pulseWifi) {
                ticking = true;
                postDelayed(tick, PULSE_TICK_MS);
            }
            requestLayout();      // при пульсации шрифт жирнее: ширина текста меняется
            invalidate();
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if ((pulseText || pulseWifi) && !ticking) {
                ticking = true;
                postDelayed(tick, PULSE_TICK_MS);
            }
        }

        @Override protected void onDetachedFromWindow() {
            removeCallbacks(tick);
            ticking = false;
            super.onDetachedFromWindow();
        }

        /** На Wi-Fi с цифрами Wi-Fi мобильные цифры не показываются: место на экране занимают только цифры Wi-Fi. */
        private boolean showMobile() { return !(wifi && !wifiText.isEmpty()); }

        private float textWidth() { return showMobile() ? (pulseText ? fillBold : fill).measureText(text) : 0f; }

        private float wifiTextWidth() {
            return wifiText.isEmpty() ? 0f : (wifiIcon ? gap : 0f) + (pulseWifi ? fillBold : fill).measureText(wifiText);
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            Paint.FontMetrics fm = fill.getFontMetrics();
            float w = 2 * pad + textWidth()
                    + (wifi ? (showMobile() ? segGap : 0f) + (wifiIcon ? glyphW : 0f) + wifiTextWidth() : 0f);
            int h = (int) Math.ceil(fm.descent - fm.ascent + 2 * pad);
            setMeasuredDimension(Math.max((int) Math.ceil(w), 1), Math.max(h, 1));
        }

        private void drawLabel(Canvas c, String t, float x, float y, boolean bold, float alpha) {
            c.drawText(t, x, y, bold ? strokeBold : stroke);
            Paint f = bold ? fillBold : fill;
            f.setAlpha((int) (alpha * 255f));
            c.drawText(t, x, y, f);
            f.setAlpha(255);
        }

        @Override protected void onDraw(Canvas canvas) {
            float a = (pulseText || pulseWifi) ? pulseValue() : 1f;
            Paint.FontMetrics fm = fill.getFontMetrics();
            float y = pad - fm.ascent;
            float x = pad;
            if (showMobile()) {
                drawLabel(canvas, text, x, y, pulseText, pulseText ? a : 1f);
                x += textWidth();
            }
            if (wifi) {
                if (showMobile()) x += segGap;
                if (wifiIcon) {
                    drawWifi(canvas, x, y, pulseWifi ? a : 1f, pulseWifi ? thickBold : thick);
                    x += glyphW;
                }
                if (!wifiText.isEmpty()) {
                    if (wifiIcon) x += gap;
                    drawLabel(canvas, wifiText, x, y, pulseWifi, pulseWifi ? a : 1f);
                }
            }
        }

        /** Значок Wi-Fi: точка и три дуги над ней; сначала тёмный контур, затем белая заливка. */
        private void drawWifi(Canvas c, float left, float baseline, float alpha, float t) {
            float cx = left + glyphW / 2f;
            float cy = baseline - dotR - strokeW / 2f;
            float[] radii = {radius * 0.38f, radius * 0.69f, radius};
            for (int pass = 0; pass < 2; pass++) {
                boolean outline = pass == 0;
                glyph.setColor(outline ? Color.BLACK : Color.WHITE);
                glyph.setAlpha(outline ? 255 : (int) (alpha * 255f));
                glyph.setStyle(Paint.Style.STROKE);
                glyph.setStrokeWidth(outline ? t + strokeW : t);
                for (float r : radii) {
                    arc.set(cx - r, cy - r, cx + r, cy + r);
                    c.drawArc(arc, 225f, 90f, false, glyph);
                }
                glyph.setStyle(Paint.Style.FILL);
                c.drawCircle(cx, cy, outline ? dotR + strokeW / 2f : dotR, glyph);
            }
        }
    }
}
