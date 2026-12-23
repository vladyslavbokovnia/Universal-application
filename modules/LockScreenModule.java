package im.manus.plugins;

import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.accessibility.AccessibilityEvent;
import android.widget.Toast;
import im.manus.universalhost.IPlugin;
import im.manus.universalhost.ISettingsProvider;
import im.manus.universalhost.SettingItem;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * LockScreen — опыт: что можно показать на экране блокировки без включённого экрана.
 *
 * Android не даёт приложению поменять саму блокировку, но показывает на ней уведомления. Модуль держит
 * одно постоянное уведомление с видимостью «публичное»: время и дата, обновляются раз в минуту (системная
 * рассылка TIME_TICK, будильников и пробуждений экрана нет). Плеер показывается на блокировке своим
 * уведомлением «Аудиоплеер» (у него стиль MediaStyle с кнопками).
 *
 * Если на блокировке ничего нет — действие «Проверить экран блокировки» покажет почему: выключены
 * уведомления на блокировке, скрыты личные уведомления, не выдано разрешение, канал отключён.
 * Отчёт копируется в буфер обмена.
 *
 * execute({"action": "show" | "hide"}) — показать или убрать уведомление с часами.
 */
public class LockScreenModule implements IPlugin, ISettingsProvider {

    private static final String PREFS = "module_LockScreen";
    private static final String CHANNEL = "lockscreen_clock_v1";
    private static final int NOTIF_ID = 7301;

    private AccessibilityService svc;
    private Handler main;
    private SharedPreferences sp;
    private boolean active;
    private boolean registered;

    private boolean showClock;
    private boolean seconds24;
    private boolean showDate;
    private boolean onlyLocked;

    @Override public String getName() { return "LockScreen"; }
    @Override public int getVersion() { return 1; }
    @Override public String getDescription() {
        return "Часы и дата на экране блокировки уведомлением; проверка, почему блокировка ничего не показывает";
    }
    @Override public String getIconName() { return "ic_launcher"; }

    @Override
    public void init(Context context) {
        stop();
        if (!(context instanceof AccessibilityService)) return;
        svc = (AccessibilityService) context;
        main = new Handler(Looper.getMainLooper());
        sp = svc.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        loadConfig();
        active = true;
        IntentFilter f = new IntentFilter(Intent.ACTION_TIME_TICK);
        f.addAction(Intent.ACTION_TIME_CHANGED);
        f.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_USER_PRESENT);
        svc.registerReceiver(receiver, f);
        registered = true;
        refresh();
    }

    @Override
    public void stop() {
        active = false;
        Context c = svc;
        if (c != null) {
            if (registered) {
                try { c.unregisterReceiver(receiver); } catch (Throwable ignored) { }
            }
            cancel(c);
        }
        registered = false;
        svc = null;
    }

    @Override
    public Object execute(Map<String, ?> data) {
        if (!active || svc == null) return null;
        Object a = data == null ? null : data.get("action");
        if ("hide".equals(a)) { cancel(svc); return "hidden"; }
        if ("show".equals(a)) { post(svc); return "shown"; }
        return null;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event, AccessibilityService service) { }

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { refresh(); }
    };

    private void loadConfig() {
        showClock = sp.getBoolean("clock", true);
        seconds24 = sp.getBoolean("h24", true);
        showDate = sp.getBoolean("date", true);
        onlyLocked = sp.getBoolean("only_locked", false);
    }

    private void refresh() {
        Context c = svc;
        if (!active || c == null) return;
        if (!showClock) { cancel(c); return; }
        if (onlyLocked) {
            KeyguardManager km = (KeyguardManager) c.getSystemService(Context.KEYGUARD_SERVICE);
            if (km != null && !km.isKeyguardLocked()) { cancel(c); return; }
        }
        post(c);
    }

    // ---------------------------------------------------------------- уведомление

    private boolean granted(Context c) {
        return Build.VERSION.SDK_INT < 33
                || c.checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED;
    }

    private void post(Context c) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null || !granted(c)) return;
            if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "Часы на экране блокировки",
                        NotificationManager.IMPORTANCE_LOW);
                ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
                ch.setShowBadge(false);
                ch.setSound(null, null);
                ch.enableVibration(false);
                nm.createNotificationChannel(ch);
            }
            Date now = new Date();
            String time = new SimpleDateFormat(seconds24 ? "HH:mm" : "h:mm a", Locale.getDefault()).format(now);
            String date = new SimpleDateFormat("EEEE, d MMMM", Locale.getDefault()).format(now);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(c, CHANNEL) : new Notification.Builder(c);
            b.setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                    .setContentTitle(time)
                    .setContentText(showDate ? date : "")
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setShowWhen(false)
                    .setCategory(Notification.CATEGORY_STATUS)
                    .setVisibility(Notification.VISIBILITY_PUBLIC);
            nm.notify(NOTIF_ID, b.build());
        } catch (Throwable ignored) { }
    }

    private void cancel(Context c) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (Throwable ignored) { }
    }

    // ---------------------------------------------------------------- настройки

    @Override
    public List<SettingItem> getSettingsSchema() {
        List<SettingItem> l = new ArrayList<SettingItem>();
        l.add(SettingItem.section("🔒 Часы на экране блокировки"));
        l.add(SettingItem.toggle("clock", "🕒 Показывать часы", "Постоянное уведомление, обновляется раз в минуту", true));
        l.add(SettingItem.toggle("h24", "24-часовой формат", "", true));
        l.add(SettingItem.toggle("date", "📅 Показывать дату", "", true));
        l.add(SettingItem.toggle("only_locked", "Только пока телефон заблокирован", "Когда блокировки нет, уведомление убирается", false));
        l.add(SettingItem.section("🧪 Проверка"));
        l.add(SettingItem.action("diag", "🔍 Проверить экран блокировки", "Почему на блокировке ничего не видно; отчёт копируется в буфер обмена"));
        l.add(SettingItem.action("open_notif", "⚙ Настройки уведомлений хоста", "Откроет системный экран"));
        return l;
    }

    @Override
    public void onSettingChanged(String key) {
        Context c = svc;
        if (c == null || !active) return;
        if ("diag".equals(key)) { report(c, diagText(c)); return; }
        if ("open_notif".equals(key)) {
            try {
                Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, c.getPackageName())
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                c.startActivity(i);
            } catch (Throwable ignored) { }
            return;
        }
        loadConfig();
        refresh();
    }

    @Override
    public Bitmap createIcon(int size) {
        Bitmap b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        float s = size;
        p.setColor(Color.rgb(90, 110, 160));
        cv.drawRoundRect(s * 0.28f, s * 0.44f, s * 0.72f, s * 0.84f, s * 0.06f, s * 0.06f, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(s * 0.07f);
        cv.drawArc(s * 0.34f, s * 0.14f, s * 0.66f, s * 0.64f, 180, 180, false, p);
        return b;
    }

    // ---------------------------------------------------------------- отчёт

    private static String secure(Context c, String key) {
        try {
            int v = Settings.Secure.getInt(c.getContentResolver(), key);
            return String.valueOf(v);
        } catch (Throwable t) {
            return "не читается";
        }
    }

    private String diagText(Context c) {
        StringBuilder sb = new StringBuilder("LockScreen: Android ").append(Build.VERSION.RELEASE)
                .append(", ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        KeyguardManager km = (KeyguardManager) c.getSystemService(Context.KEYGUARD_SERVICE);
        sb.append("Разрешение на уведомления: ").append(granted(c) ? "есть" : "НЕТ (выдай хосту в настройках Android)").append('\n');
        if (nm != null) {
            sb.append("Уведомления хоста: ").append(nm.areNotificationsEnabled() ? "включены" : "ВЫКЛЮЧЕНЫ").append('\n');
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = nm.getNotificationChannel(CHANNEL);
                sb.append("Канал часов: ").append(ch == null ? "ещё не создан (нет разрешения или часы выключены)"
                        : "важность " + ch.getImportance() + ", на блокировке " + vis(ch.getLockscreenVisibility())).append('\n');
            }
        }
        sb.append("Системная настройка «уведомления на блокировке»: ").append(secure(c, "lock_screen_show_notifications")).append(" (1 — показывать)\n");
        sb.append("Системная настройка «личное содержимое»: ").append(secure(c, "lock_screen_allow_private_notifications")).append(" (1 — показывать)\n");
        sb.append("Блокировка сейчас: ").append(km != null && km.isKeyguardLocked() ? "включена" : "нет").append('\n');
        sb.append("Часы: ").append(showClock ? "включены" : "выключены")
                .append("\nЕсли всё выше в порядке, а на блокировке пусто, то прозрачный режим блокировки вашего производителя скрывает уведомления; посмотри его настройки.");
        return sb.toString();
    }

    private static String vis(int v) {
        if (v == Notification.VISIBILITY_PUBLIC) return "показывать";
        if (v == Notification.VISIBILITY_PRIVATE) return "скрывать содержимое";
        if (v == Notification.VISIBILITY_SECRET) return "не показывать";
        return "по умолчанию";
    }

    private void report(final Context c, String text) {
        try {
            ClipboardManager cm = (ClipboardManager) c.getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("LockScreen", text));
            text += "\n(скопировано в буфер обмена)";
        } catch (Throwable ignored) { }
        final String t = text;
        main.post(new Runnable() {
            @Override public void run() {
                try { im.manus.universalhost.HostToast.show(c, t, Toast.LENGTH_LONG); } catch (Throwable ignored) { }
            }
        });
    }
}
