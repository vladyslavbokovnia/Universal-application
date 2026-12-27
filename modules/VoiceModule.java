package im.manus.plugins;

import android.Manifest;
import android.accessibilityservice.AccessibilityService;
import android.view.accessibility.AccessibilityEvent;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.AdapterView;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import dev.omalauncher.VoiceAttachmentActivity;
import im.manus.universalhost.Deps;
import im.manus.universalhost.IPlugin;
import im.manus.universalhost.IMainViewProvider;
import im.manus.universalhost.ISettingsProvider;
import im.manus.universalhost.SettingItem;
import im.manus.universalhost.VoiceForegroundService;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Full Voice front-end for Universal application.
 * Audio recognition/synthesis and agent protocols live in dep-voice; Linux process transport uses voice-relay.py.
 */
public class VoiceModule implements IPlugin, ISettingsProvider, IMainViewProvider {
    private static final String PREFS = "module_Voice";
    private static final int PORT = 8767;
    private static final String[] AGENTS = {
        "claude", "codex", "grok", "opencode", "copilot", "kimi", "cursor-agent", "omp", "qwen", "mcode", "kiro-cli", "kilo", "devin", "commandcode", "agy", "hermes", "pi"
    };

    private static volatile boolean crashRecorderInstalled;
    /** Сверка dep-voice с релизом делается один раз за запуск приложения. */
    private static volatile boolean depChecked;

    private Context service;
    private Activity activity;
    private Handler main;
    private SharedPreferences prefs;
    private Object engine;
    private TextView status;
    private TextView transcript;
    private EditText input;
    private Spinner agentPicker;
    private LinearLayout root;
    private StringBuilder currentReply = new StringBuilder();
    private String currentAgent = "kiro-cli";
    private String activeAgent;
    private boolean connecting;
    // Diagnostics state (see diagnosticsReport)
    private volatile String lastStatus = "";
    private volatile String lastError = "нет";
    private volatile String lastEvent = "нет";
    private volatile String lastStage = "модуль загружен, подключение не запускалось";
    private volatile String lastDepCheck = "не проводилась";

    @Override public String getName() { return "Voice"; }
    @Override public int getVersion() { return 5; }
    @Override public String getDescription() { return "Голосовой диалог с агентами omalauncher: распознавание, TTS, сессии и подтверждения"; }
    @Override public String getIconName() { return "ic_launcher"; }

    @Override public void init(Context context) {
        service = context;
        main = new Handler(Looper.getMainLooper());
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        currentAgent = prefs.getString("agent", "kiro-cli");
        installCrashRecorder(context);
    }

    /**
     * Records the stack of the last uncaught Java exception of the app into prefs (synchronously, the process dies right after),
     * so the next diagnostics report can show why the app fell. Native crashes (SIGSEGV) are not visible this way.
     */
    private void installCrashRecorder(Context c) {
        if (crashRecorderInstalled) return;
        crashRecorderInstalled = true;
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        final SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                StringBuilder sb = new StringBuilder();
                sb.append("поток ").append(thread.getName()).append(": ");
                Throwable t = error;
                int depth = 0;
                while (t != null && depth < 4) {
                    sb.append(depth == 0 ? "" : "\nПричина: ").append(t);
                    StackTraceElement[] st = t.getStackTrace();
                    for (int i = 0; i < st.length && i < 14; i++) sb.append("\n    at ").append(st[i]);
                    t = t.getCause();
                    depth++;
                }
                p.edit().putString("lastCrash", sb.toString()).putLong("lastCrashAt", System.currentTimeMillis()).commit();
            } catch (Throwable ignored) { }
            if (previous != null) previous.uncaughtException(thread, error);
        });
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event, AccessibilityService service) { }

    @Override public void stop() {
        Object e = engine;
        engine = null;
        if (e != null) invoke(e, "close", new Class<?>[0]);
        service = null;
        activity = null;
    }

    @Override public Object execute(Map<String, ?> data) {
        if (data == null) return null;
        Object action = data.get("action");
        if ("listen".equals(action)) listen();
        else if ("stop".equals(action)) stopVoice();
        else if ("connect".equals(action)) connect();
        else if ("monitor:modelStatus".equals(data.get("command"))) return modelMonitor();
        return null;
    }

    /**
     * Picked up by the host's DiagnosticsCollector through reflection (no interface needed).
     */
    public String diagnosticsReport() {
        StringBuilder sb = new StringBuilder();
        sb.append("Voice v").append(getVersion()).append('\n');
        try {
            Context pc = service != null ? service : (activity != null ? activity : Deps.app());
            if (pc != null) {
                SharedPreferences p = pc.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                String crash = p.getString("lastCrash", "");
                if (!crash.isEmpty()) {
                    String when = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                        .format(new java.util.Date(p.getLong("lastCrashAt", 0L)));
                    sb.append("ПОСЛЕДНИЙ СБОЙ ПРИЛОЖЕНИЯ (").append(when).append("):\n").append(crash).append('\n');
                } else {
                    sb.append("Сбоев Java не записано (нативный сбой этим способом не виден)\n");
                }
            }
        } catch (Throwable t) {
            sb.append("Сбой: не удалось прочитать запись: ").append(t).append('\n');
        }
        sb.append("Этап: ").append(lastStage).append('\n');
        sb.append("Статус на экране: ").append(lastStatus.isEmpty() ? "(пусто)" : lastStatus).append('\n');
        sb.append("Последняя ошибка: ").append(lastError).append('\n');
        sb.append("Последнее событие движка/relay: ").append(lastEvent).append('\n');
        sb.append("Движок: ").append(engine != null ? "загружен" : "не загружен")
            .append(", подключение идёт: ").append(connecting).append('\n');
        sb.append("Порт relay: ").append(PORT).append(", агент: ").append(currentAgent)
            .append(", активный: ").append(activeAgent).append('\n');
        sb.append("Сверка dep-voice с релизом: ").append(lastDepCheck).append('\n');
        sb.append("ABI устройства: ").append(Arrays.toString(Build.SUPPORTED_ABIS)).append('\n');
        Context c = service != null ? service : (activity != null ? activity : Deps.app());
        if (c == null) {
            sb.append("Контекст недоступен: init() не вызывался\n");
            return sb.toString();
        }
        try {
            boolean installed = Deps.installed(c, "voice");
            sb.append("dep-voice: ").append(installed ? Deps.state(c, "voice") : "не скачана").append('\n');
            java.io.File f = Deps.file(c, "voice");
            if (f.isFile()) {
                sb.append("файл ").append(f.getName()).append(": ").append(f.length()).append(" байт, ")
                    .append(f.canWrite() ? "доступен для записи (ожидается только чтение)" : "только чтение").append('\n');
            }
        } catch (Throwable t) {
            sb.append("dep-voice: ошибка проверки: ").append(t).append('\n');
        }
        try {
            boolean mic = Build.VERSION.SDK_INT < 23
                || c.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED;
            sb.append("Доступ к микрофону: ").append(mic ? "есть" : "нет").append('\n');
        } catch (Throwable t) {
            sb.append("Доступ к микрофону: не удалось проверить: ").append(t).append('\n');
        }
        try {
            if (engine != null) {
                String raw = (String) engine.getClass().getMethod("modelStatus").invoke(engine);
                sb.append("modelStatus: ").append(raw).append('\n');
            }
        } catch (Throwable t) {
            sb.append("modelStatus: ").append(describe(t)).append('\n');
        }
        return sb.toString();
    }

    private static String describe(Throwable error) {
        Throwable c = error.getCause() == null ? error : error.getCause();
        StringBuilder sb = new StringBuilder(String.valueOf(c));
        StackTraceElement[] st = c.getStackTrace();
        for (int i = 0; i < st.length && i < 8; i++) sb.append("\n    at ").append(st[i]);
        return sb.toString();
    }

    /**
     * Сверяет dep-voice.apk с релизом latest (по SHA-256) и заменяет файл, если он отличается. Один раз за запуск.
     * Вызывается до создания VoiceEngine, пока загрузчик зависимости ещё не закеширован, поэтому новый код подхватывается
     * сразу. Если движок уже загружен, замена вступит в силу только после перезапуска приложения. Сбой сети не мешает
     * подключению: остаётся прежний файл.
     */
    private void refreshDep(Context c) {
        if (depChecked || engine != null) return;
        depChecked = true;
        try {
            boolean changed = Deps.update(c, "voice", null, true);
            lastDepCheck = changed ? "файл заменён новой версией из релиза" : "версия совпадает с релизом";
        } catch (Throwable t) {
            lastDepCheck = "не удалась (используется файл на устройстве): " + t;
        }
    }

    /** Engine events arrive on the main thread; an exception here must not kill the app. */
    private void safeEvent(String raw) {
        try {
            onEvent(raw);
        } catch (Throwable error) {
            lastError = "[onEvent] " + describe(error);
            setStatus("Voice: ошибка обработки события: " + error);
        }
    }

    @Override public View createMainView(Context context) {
        activity = (Activity) context;
        if (main == null) main = new Handler(Looper.getMainLooper());
        if (service == null) service = context.getApplicationContext();
        if (prefs == null) prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        currentAgent = prefs.getString("agent", "kiro-cli");
        float d = context.getResources().getDisplayMetrics().density;
        root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(14), dp(12), dp(14), dp(12));
        root.setBackgroundColor(Color.BLACK);

        TextView heading = new TextView(context);
        heading.setText("VOICE · OMALAUNCHER");
        heading.setTextColor(Color.WHITE);
        heading.setTextSize(18);
        heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        root.addView(heading, new LinearLayout.LayoutParams(-1, -2));

        status = new TextView(context);
        status.setText("Не подключено. Нажмите «Подключить».");
        status.setTextColor(0xffcccccc);
        status.setTextSize(14);
        status.setPadding(0, dp(8), 0, dp(8));
        root.addView(status, new LinearLayout.LayoutParams(-1, -2));

        agentPicker = new Spinner(context);
        ArrayAdapter<String> adapter = new ArrayAdapter<String>(context, android.R.layout.simple_spinner_item, AGENTS);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        agentPicker.setAdapter(adapter);
        int selected = Arrays.asList(AGENTS).indexOf(currentAgent);
        agentPicker.setSelection(Math.max(0, selected));
        agentPicker.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (position < 0 || position >= AGENTS.length) return;
                String chosen = AGENTS[position];
                if (!chosen.equals(currentAgent)) {
                    currentAgent = chosen;
                    prefs.edit().putString("agent", currentAgent).putInt("agentIndex", position).putBoolean("agentUserSelected", true).apply();
                    if (activeAgent != null && !activeAgent.equals(currentAgent)) activeAgent = null;
                    if (transcript != null) transcript.setText(prefs.getString("transcript:" + currentAgent, "Диалог появится здесь."));
                }
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        root.addView(agentPicker, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout actions = new LinearLayout(context);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        Button connect = button(context, "Подключить");
        Button copy = button(context, "Команда Linux");
        actions.addView(connect, new LinearLayout.LayoutParams(0, dp(52), 1));
        actions.addView(copy, new LinearLayout.LayoutParams(0, dp(52), 1));
        root.addView(actions);

        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        transcript = new TextView(context);
        transcript.setTextColor(Color.WHITE);
        transcript.setTextSize(16);
        transcript.setPadding(dp(8), dp(8), dp(8), dp(8));
        transcript.setText(prefs.getString("transcript:" + currentAgent, "Диалог появится здесь."));
        scroll.addView(transcript);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(-1, 0, 1);
        scrollLp.topMargin = dp(8);
        root.addView(scroll, scrollLp);

        input = new EditText(context);
        input.setTextColor(Color.WHITE);
        input.setHintTextColor(0xffaaaaaa);
        input.setHint("Введите сообщение агенту");
        input.setTextSize(16);
        root.addView(input, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout attachRow = new LinearLayout(context);
        attachRow.setOrientation(LinearLayout.HORIZONTAL);
        Button photo = button(context, "Фото");
        Button paste = button(context, "Вставить текст");
        attachRow.addView(photo, new LinearLayout.LayoutParams(0, dp(46), 1));
        attachRow.addView(paste, new LinearLayout.LayoutParams(0, dp(46), 1));
        root.addView(attachRow);

        LinearLayout controls = new LinearLayout(context);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        Button mic = button(context, "ГОВОРИТЬ");
        Button send = button(context, "Отправить");
        Button stop = button(context, "Стоп");
        controls.addView(mic, new LinearLayout.LayoutParams(0, dp(68), 1.4f));
        controls.addView(send, new LinearLayout.LayoutParams(0, dp(68), 1));
        controls.addView(stop, new LinearLayout.LayoutParams(0, dp(68), 0.7f));
        root.addView(controls);

        LinearLayout sessionRow = new LinearLayout(context);
        sessionRow.setOrientation(LinearLayout.HORIZONTAL);
        Button fresh = button(context, "Новый диалог");
        Button resume = button(context, "Продолжить");
        sessionRow.addView(fresh, new LinearLayout.LayoutParams(0, dp(48), 1));
        sessionRow.addView(resume, new LinearLayout.LayoutParams(0, dp(48), 1));
        root.addView(sessionRow);

        connect.setOnClickListener(v -> connect());
        copy.setOnClickListener(v -> copyRelayCommand());
        mic.setOnClickListener(v -> listen());
        send.setOnClickListener(v -> sendText());
        photo.setOnClickListener(v -> attachPhoto());
        paste.setOnClickListener(v -> attachClipboard());
        stop.setOnClickListener(v -> stopVoice());
        fresh.setOnClickListener(v -> newSession());
        resume.setOnClickListener(v -> resumeSession());

        return root;
    }

    private int dp(int value) {
        return (int) (value * (activity == null ? 1f : activity.getResources().getDisplayMetrics().density) + 0.5f);
    }

    private Button button(Context c, String text) {
        Button b = new Button(c);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(14);
        b.setAllCaps(false);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xff202020);
        bg.setCornerRadius(dp(12));
        bg.setStroke(dp(1), 0xff777777);
        b.setBackground(bg);
        return b;
    }

    private void connect() {
        if (activity == null || connecting) return;
        currentAgent = selectedAgent();
        prefs.edit().putString("agent", currentAgent).apply();
        if (engine != null) {
            copyRelayCommand();
            startAgent(prefs.getString("session:" + currentAgent, null));
            return;
        }
        connecting = true;
        lastStage = "подключение: загрузка dep-voice";
        setStatus("Загружаю голосовой модуль…");
        new Thread(() -> {
            try {
                Deps.ensure(activity, "voice", null);
                lastStage = "подключение: сверка dep-voice с релизом";
                refreshDep(activity);
                lastStage = "подключение: dep-voice на устройстве, создаю VoiceEngine";
                Object e = Deps.create(activity, "voice", "im.manus.deps.voice.VoiceEngine", Object.class);
                lastStage = "подключение: VoiceEngine создан, открываю порт " + PORT;
                Consumer<String> events = value -> main.post(() -> safeEvent(value));
                e.getClass().getMethod("open", Context.class, int.class, Consumer.class)
                    .invoke(e, activity.getApplicationContext(), PORT, events);
                engine = e;
                lastStage = "подключение: порт открыт, применяю настройки (здесь создаются Speaker/Speech)";
                applySettings();
                lastStage = "подключение: порт открыт, жду Linux relay";
                main.post(() -> {
                    connecting = false;
                    setStatus("Порт открыт. Запустите relay в Linux omalauncher.");
                    copyRelayCommand();
                    startAgent(prefs.getString("session:" + currentAgent, null));
                });
            } catch (Throwable error) {
                connecting = false;
                Throwable cause = error.getCause() == null ? error : error.getCause();
                lastError = "[" + lastStage + "] " + describe(error);
                main.post(() -> setStatus("Ошибка Voice: " + cause));
            }
        }, "VoiceModule-start").start();
    }

    private void startAgent(String session) {
        Object e = engine;
        if (e == null) return;
        currentAgent = selectedAgent();
        activeAgent = currentAgent;
        if (agentPicker != null) agentPicker.setEnabled(false);
        invoke(e, "start", new Class<?>[]{String.class, String.class}, activeAgent, session);
        setStatus("Жду соединения с Linux relay…");
    }

    private void listen() {
        if (engine == null) { connect(); return; }
        if (Build.VERSION.SDK_INT >= 23 &&
            activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 8813);
            setStatus("Разрешите доступ к микрофону и нажмите кнопку ещё раз.");
            return;
        }
        if (activeAgent == null || !activeAgent.equals(selectedAgent())) {
            String next = selectedAgent();
            startAgent(prefs.getString("session:" + next, null));
        }
        if (activity != null) VoiceForegroundService.active(activity);
        long[] pauses = new long[]{30_000L, 1_000L, 2_000L, 4_000L};
        int pauseIndex = prefs.getInt("pause", 0);
        if (pauseIndex < 0 || pauseIndex >= pauses.length) pauseIndex = 0;
        invoke(engine, "toggleListen", new Class<?>[]{long.class}, pauses[pauseIndex]);
    }

    private int attachmentCount() {
        try { return ((Number) engine.getClass().getMethod("attachmentCount").invoke(engine)).intValue(); }
        catch (Throwable ignored) { return 0; }
    }

    private void attachPhoto() {
        if (activity == null) return;
        loadEngineForSettings(() -> {
            if (activity != null) {
                VoiceAttachmentActivity.setEngine(engine);
                activity.startActivity(new Intent(activity, VoiceAttachmentActivity.class));
            }
        });
    }

    private void attachClipboard() {
        if (engine == null) {
            loadEngineForSettings(this::attachClipboard);
            return;
        }
        Context c = activity != null ? activity : service;
        if (c == null) return;
        ClipboardManager clipboard = (ClipboardManager) c.getSystemService(Context.CLIPBOARD_SERVICE);
        ClipData clip = clipboard == null ? null : clipboard.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) {
            im.manus.universalhost.HostToast.show(c, "Буфер обмена пуст.", Toast.LENGTH_SHORT);
            return;
        }
        CharSequence value = clip.getItemAt(0).coerceToText(c);
        if (value == null || value.toString().trim().isEmpty()) {
            im.manus.universalhost.HostToast.show(c, "В буфере нет текста.", Toast.LENGTH_SHORT);
            return;
        }
        invoke(engine, "attachText", new Class<?>[]{String.class}, value.toString());
        append("\n[Текст из буфера прикреплён]\n");
    }

    private void sendText() {
        if (engine == null) { connect(); return; }
        String text = input == null ? "" : input.getText().toString().trim();
        if (text.isEmpty() && attachmentCount() == 0) return;
        if (activeAgent == null || !activeAgent.equals(selectedAgent())) {
            String next = selectedAgent();
            startAgent(prefs.getString("session:" + next, null));
        }
        append(text.isEmpty() ? "\nВы: [вложение]\n" : "\nВы: " + text + "\n");
        input.setText("");
        if (activity != null) VoiceForegroundService.active(activity);
        invoke(engine, "prompt", new Class<?>[]{String.class}, text);
        setStatus("Агент отвечает…");
    }

    private void stopVoice() {
        if (engine == null) return;
        invoke(engine, "cancelListening", new Class<?>[0]);
        invoke(engine, "stopSpeaking", new Class<?>[0]);
        invoke(engine, "cancel", new Class<?>[0]);
        if (activity != null) VoiceForegroundService.idle(activity);
        if (root != null) root.setKeepScreenOn(false);
        setStatus("Остановлено.");
    }

    private void newSession() {
        if (engine == null) { connect(); return; }
        prefs.edit().remove("session:" + selectedAgent()).apply();
        currentReply.setLength(0);
        startAgent(null);
        append("\n— Новый диалог —\n");
    }

    private void resumeSession() {
        if (engine == null) { connect(); return; }
        startAgent(prefs.getString("session:" + selectedAgent(), null));
    }

    private String selectedAgent() {
        if (agentPicker != null && agentPicker.getSelectedItem() != null) return agentPicker.getSelectedItem().toString();
        return currentAgent == null ? "kiro-cli" : currentAgent;
    }

    private void applySettings() {
        Object e = engine;
        if (e == null) return;
        String lang = prefs.getString("language", "ru");
        String voice = prefs.getString("voice", "");
        if (voice != null && voice.trim().isEmpty()) voice = null;
        float rate = prefs.getInt("rate", 100) / 100f;
        invoke(e, "useVoice", new Class<?>[]{String.class, String.class, float.class}, lang, voice, rate);
        invoke(e, "enableParakeet", new Class<?>[]{boolean.class}, prefs.getInt("speechMode", 0) == 1);
        invoke(e, "enableSupertonic", new Class<?>[]{boolean.class}, prefs.getInt("ttsMode", 0) == 1);
    }

    private Map<String, Object> modelMonitor() {
        Map<String, Object> result = new java.util.HashMap<String, Object>();
        if (engine == null) {
            result.put("values", new int[]{0});
            result.put("value", "Voice ещё не загружен");
            result.put("status", "Нажмите «Скачать Parakeet» или «Скачать Supertonic»");
            return result;
        }
        try {
            String raw = (String) engine.getClass().getMethod("modelStatus").invoke(engine);
            JSONObject m = new JSONObject(raw);
            long pDone = m.optLong("parakeetBytes"), pSize = m.optLong("parakeetSize");
            long tDone = m.optLong("supertonicBytes"), tSize = m.optLong("supertonicSize");
            int p = pSize > 0 ? (int) Math.min(100, pDone * 100 / pSize) : (m.optBoolean("parakeetDownloaded") ? 100 : 0);
            int t = tSize > 0 ? (int) Math.min(100, tDone * 100 / tSize) : (m.optBoolean("supertonicDownloaded") ? 100 : 0);
            int combined = (p + t) / 2;
            result.put("values", new int[]{p, t, combined});
            result.put("value", "Parakeet " + mb(pDone) + "/" + mb(pSize) + " МБ · Supertonic " + mb(tDone) + "/" + mb(tSize) + " МБ");
            String statusText = (m.optBoolean("parakeetDownloading") || m.optBoolean("supertonicDownloading")) ? "Загрузка…" : "Parakeet " + (m.optBoolean("parakeetDownloaded") ? "готов" : "не загружен") + "; Supertonic " + (m.optBoolean("supertonicDownloaded") ? "готов" : "не загружен");
            result.put("status", statusText);
        } catch (Throwable e) {
            result.put("values", new int[]{0});
            result.put("value", "Состояние недоступно");
            result.put("status", e.getMessage() == null ? "ошибка" : e.getMessage());
        }
        return result;
    }

    private String mb(long bytes) {
        return String.valueOf(bytes / (1024 * 1024));
    }

    private void loadEngineForSettings(Runnable after) {
        if (engine != null) { after.run(); return; }
        final Context c = service != null ? service : activity;
        if (c == null || connecting) return;
        connecting = true;
        lastStage = "загрузка движка для настроек: dep-voice";
        new Thread(() -> {
            try {
                Deps.ensure(c, "voice", null);
                lastStage = "загрузка движка для настроек: сверка dep-voice с релизом";
                refreshDep(c);
                lastStage = "загрузка движка для настроек: создаю VoiceEngine";
                Object e = Deps.create(c, "voice", "im.manus.deps.voice.VoiceEngine", Object.class);
                lastStage = "загрузка движка для настроек: открываю порт " + PORT;
                Consumer<String> events = value -> main.post(() -> safeEvent(value));
                e.getClass().getMethod("open", Context.class, int.class, Consumer.class)
                    .invoke(e, c.getApplicationContext(), PORT, events);
                engine = e;
                lastStage = "движок загружен, порт открыт";
                applySettings();
                main.post(() -> { connecting = false; after.run(); });
            } catch (Throwable error) {
                connecting = false;
                lastError = "[" + lastStage + "] " + describe(error);
                main.post(() -> setStatus("Ошибка Voice: " + (error.getCause() == null ? error : error.getCause())));
            }
        }, "VoiceModule-settings").start();
    }

    private void onEvent(String raw) {
        JSONObject o;
        try { o = new JSONObject(raw); } catch (Throwable ignored) { return; }
        String type = o.optString("t");
        if (!"text".equals(type)) {
            String detail = o.optString("message", o.optString("state", o.optString("name", "")));
            lastEvent = type + (detail.isEmpty() ? "" : ": " + detail);
        }
        if ("default_agent".equals(type)) {
            String preferred = o.optString("name");
            if (!prefs.getBoolean("agentUserSelected", false)) {
                int index = Arrays.asList(AGENTS).indexOf(preferred);
                if (index >= 0 && !preferred.equals(currentAgent)) {
                    boolean shouldRestart = activeAgent != null && !activeAgent.equals(preferred);
                    currentAgent = preferred;
                    if (shouldRestart) activeAgent = null;
                    prefs.edit().putString("agent", preferred).putInt("agentIndex", index).apply();
                    if (agentPicker != null) agentPicker.setSelection(index);
                    if (shouldRestart && engine != null) startAgent(prefs.getString("session:" + preferred, null));
                    setStatus("Выбран агент из omalauncher: " + preferred);
                }
            }
        } else if ("relay".equals(type)) {
            setStatus("Linux relay: " + o.optString("state"));
        } else if ("session".equals(type)) {
            prefs.edit().putString("session:" + (activeAgent == null ? currentAgent : activeAgent), o.optString("id")).apply();
        } else if ("ready".equals(type)) {
            if (agentPicker != null) agentPicker.setEnabled(true);
            setStatus("Готово. Можно говорить или печатать.");
        } else if ("thinking".equals(type)) {
            if (activity != null) VoiceForegroundService.active(activity);
            if (agentPicker != null) agentPicker.setEnabled(false);
            setStatus("Агент обдумывает ответ…");
        } else if ("working".equals(type)) {
            if (activity != null) VoiceForegroundService.active(activity);
            if (agentPicker != null) agentPicker.setEnabled(false);
            setStatus("Агент выполняет действие…");
        } else if ("resume_failed".equals(type)) {
            prefs.edit().remove("session:" + currentAgent).apply();
            setStatus("Не удалось продолжить старую сессию. Создайте новый диалог.");
        } else if ("waiting".equals(type)) {
            if (agentPicker != null) agentPicker.setEnabled(true);
            setStatus("Жду Linux relay для " + o.optString("agent"));
        } else if ("attachment_pending".equals(type)) {
            setStatus("Обрабатываю изображение…");
        } else if ("attachment".equals(type)) {
            if ("picture".equals(o.optString("kind"))) append("\n[Фото прикреплено]\n");
            setStatus("Вложение прикреплено. Можно отправлять.");
        } else if ("attachment_error".equals(type)) {
            setStatus("Не удалось прикрепить: " + o.optString("message"));
        } else if ("speech".equals(type)) {
            setStatus("stopping".equals(o.optString("state")) ? "Отправляю распознанную речь…" : "Слушаю…");
        } else if ("dictation".equals(type)) {
            String heard = o.optString("text");
            if (!heard.isEmpty()) append("\nВы: " + heard + "\n");
            else {
                setStatus("Речь не распознана.");
                if (activity != null) VoiceForegroundService.idle(activity);
            }
        } else if ("text".equals(type)) {
            if (agentPicker != null) agentPicker.setEnabled(false);
            String part = o.optString("text");
            currentReply.append(part);
            append(part);
        } else if ("done".equals(type)) {
            if (activity != null) VoiceForegroundService.idle(activity);
            if (agentPicker != null) agentPicker.setEnabled(true);
            append("\n");
            String error = o.isNull("error") ? "" : o.optString("error");
            setStatus(error.isEmpty() ? "Ответ завершён." : "Ошибка агента: " + error);
            currentReply.setLength(0);
        } else if ("step".equals(type)) {
            String what = o.optString("what");
            if (!what.isEmpty()) append("\n› " + what + "\n");
        } else if ("ask".equals(type)) {
            showApproval(o);
        } else if ("question".equals(type)) {
            showQuestion(o);
        } else if ("retrying".equals(type)) {
            setStatus("Повторное подключение: " + o.optString("error"));
        } else if ("failed".equals(type) || "error".equals(type)) {
            lastError = "[событие " + type + "] " + o.optString("message");
            if (activity != null) VoiceForegroundService.idle(activity);
            if (agentPicker != null) agentPicker.setEnabled(true);
            setStatus("Voice: " + o.optString("message"));
        } else if ("exit".equals(type)) {
            if (activity != null) VoiceForegroundService.idle(activity);
            if (agentPicker != null) agentPicker.setEnabled(true);
            setStatus("Агент завершился, код " + o.optString("code"));
        } else if ("stderr".equals(type)) {
            setStatus("Linux: " + o.optString("line"));
        }
    }

    private void showApproval(JSONObject o) {
        if (activity == null) return;
        String id = o.optString("id");
        String detail = o.optString("verb") + ": " + o.optString("what") + "\n" + o.optString("detail");
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(8), dp(16), dp(8));
        TextView description = new TextView(activity);
        description.setText(detail);
        description.setTextColor(Color.WHITE);
        description.setTextSize(16);
        box.addView(description, new LinearLayout.LayoutParams(-1, -2));
        EditText alternative = new EditText(activity);
        alternative.setTextColor(Color.WHITE);
        alternative.setHintTextColor(0xffaaaaaa);
        alternative.setHint("Что сделать вместо этого? (необязательно)");
        box.addView(alternative, new LinearLayout.LayoutParams(-1, -2));
        new AlertDialog.Builder(activity)
            .setTitle("Агент запрашивает разрешение")
            .setView(box)
            .setPositiveButton("Разрешить", (d, w) -> answer(id, true, false, null))
            .setNeutralButton("Всегда", (d, w) -> answer(id, true, true, null))
            .setNegativeButton("Запретить", (d, w) -> {
                String instead = alternative.getText().toString().trim();
                answer(id, false, false, instead.isEmpty() ? null : instead);
            }).show();
    }

    private void answer(String id, boolean allow, boolean always, String instead) {
        invoke(engine, "answer", new Class<?>[]{String.class, boolean.class, boolean.class, String.class}, id, allow, always, instead);
    }

    private void showQuestion(JSONObject o) {
        if (activity == null) return;
        String id = o.optString("id");
        String question = o.optString("question");
        JSONArray choices = o.optJSONArray("choices");
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(8), dp(16), dp(8));
        TextView prompt = new TextView(activity);
        prompt.setText(question);
        prompt.setTextColor(Color.WHITE);
        prompt.setTextSize(16);
        box.addView(prompt, new LinearLayout.LayoutParams(-1, -2));
        final AlertDialog[] holder = new AlertDialog[1];
        if (choices != null) {
            for (int i = 0; i < choices.length(); i++) {
                final String choice = choices.optString(i);
                Button option = button(activity, choice);
                option.setOnClickListener(v -> {
                    invoke(engine, "answerQuestion", new Class<?>[]{String.class, String.class}, id, choice);
                    if (holder[0] != null) holder[0].dismiss();
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(46));
                lp.topMargin = dp(5);
                box.addView(option, lp);
            }
        }
        EditText answer = new EditText(activity);
        answer.setTextColor(Color.WHITE);
        answer.setHintTextColor(0xffaaaaaa);
        answer.setHint("Свой ответ");
        box.addView(answer, new LinearLayout.LayoutParams(-1, -2));
        Button send = button(activity, "Ответить своим текстом");
        send.setOnClickListener(v -> {
            invoke(engine, "answerQuestion", new Class<?>[]{String.class, String.class}, id, answer.getText().toString());
            if (holder[0] != null) holder[0].dismiss();
        });
        box.addView(send, new LinearLayout.LayoutParams(-1, dp(46)));
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(box);
        holder[0] = new AlertDialog.Builder(activity)
            .setTitle("Вопрос агента")
            .setView(scroll)
            .setNegativeButton("Пропустить", (d, w) -> invoke(engine, "answerQuestion",
                new Class<?>[]{String.class, String.class}, id, null))
            .create();
        holder[0].show();
    }

    private void append(String text) {
        if (transcript == null) return;
        transcript.append(text);
        if (prefs != null) {
            String transcriptAgent = activeAgent == null ? currentAgent : activeAgent;
            String saved = prefs.getString("transcript:" + transcriptAgent, "");
            String next = saved + text;
            if (next.length() > 30000) next = next.substring(next.length() - 30000);
            prefs.edit().putString("transcript:" + transcriptAgent, next).apply();
        }
        if (transcript.getParent() instanceof ScrollView) {
            ScrollView scroll = (ScrollView) transcript.getParent();
            scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    private void setStatus(String text) {
        lastStatus = text == null ? "" : text;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (status != null) status.setText(text);
        } else if (main != null) {
            main.post(() -> { if (status != null) status.setText(text); });
        }
    }
    private void copyRelayCommand() {
        final Context copyContext = activity != null ? activity : service;
        if (copyContext == null) return;
        String command = "mkdir -p ~/.local/bin && curl -fsSL " +
            "https://raw.githubusercontent.com/vladyslavbokovnia/Universal-application/main/linux/voice-relay.py " +
            "-o ~/.local/bin/voice-relay.py && python3 ~/.local/bin/voice-relay.py";
        ClipboardManager clipboard = (ClipboardManager) copyContext.getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard != null) clipboard.setPrimaryClip(ClipData.newPlainText("voice-relay", command));
        im.manus.universalhost.HostToast.show(copyContext, "Команда скопирована. Вставьте её в терминале omalauncher.", Toast.LENGTH_LONG);
    }

    private void invoke(Object target, String name, Class<?>[] types, Object... args) {
        if (target == null) return;
        try { target.getClass().getMethod(name, types).invoke(target, args); }
        catch (Throwable error) {
            lastError = "[invoke " + name + "] " + describe(error);
            setStatus("Voice: " + error.getMessage());
        }
    }

    @Override public List<SettingItem> getSettingsSchema() {
        List<SettingItem> items = new ArrayList<SettingItem>();
        items.add(SettingItem.section("Голосовой диалог omalauncher"));
        items.add(SettingItem.choice("agentIndex", "Агент", "Агент, установленный в Linux omalauncher",
            Arrays.asList(AGENTS), Math.max(0, Math.min(AGENTS.length - 1, prefs == null ? 10 : prefs.getInt("agentIndex", 10)))));
        items.add(SettingItem.text("language", "Язык", "Язык распознавания и синтеза, например ru или en", "ru"));
        items.add(SettingItem.text("voice", "Голос Android TTS", "Необязательно: точное имя системного голоса; пусто — голос по умолчанию", ""));
        int pauseIndex = prefs == null ? 0 : prefs.getInt("pause", 0);
        if (pauseIndex < 0 || pauseIndex > 3) pauseIndex = 0;
        items.add(SettingItem.choice("pause", "Автоотправка после тишины", "0 означает 30 секунд; можно остановить запись повторным нажатием микрофона",
            Arrays.asList("30 секунд", "1 секунда", "2 секунды", "4 секунды"), pauseIndex));
        items.add(SettingItem.slider("rate", "Скорость TTS, %", "Скорость системного или офлайн-голоса", 50, 200, 5, 100));
        items.add(SettingItem.choice("speechMode", "Распознавание", "Parakeet работает локально, без интернета; модель около 670 МБ",
            Arrays.asList("Системное Android", "Parakeet офлайн"), 0));
        items.add(SettingItem.choice("ttsMode", "Озвучивание", "Supertonic работает локально; модель около 145 МБ",
            Arrays.asList("Системный TTS", "Supertonic офлайн"), 0));
        items.add(SettingItem.action("downloadParakeet", "Скачать Parakeet", "Офлайн-распознавание речи"));
        items.add(SettingItem.action("downloadSupertonic", "Скачать Supertonic", "Офлайн-озвучивание ответов"));
        items.add(SettingItem.action("deleteModels", "Удалить офлайн-модели", "Освободить память телефона"));
        items.add(SettingItem.monitor("modelStatus", "Состояние офлайн-моделей", "Показывает загрузку Parakeet и Supertonic"));
        items.add(SettingItem.action("copyRelay", "Скопировать команду Linux", "Запустить мост в терминале omalauncher"));
        items.add(SettingItem.action("updateVoiceDep", "Обновить dep-voice", "Сверить голосовой модуль с релизом и заменить; после ✅🧩 перезапустите приложение"));
        return items;
    }

    @Override public void onSettingChanged(String key) {
        if (prefs == null) return;
        if ("agentIndex".equals(key)) { currentAgent = AGENTS[Math.max(0, Math.min(AGENTS.length - 1, prefs.getInt(key, 10)))]; prefs.edit().putString("agent", currentAgent).putBoolean("agentUserSelected", true).apply(); }
        if ("copyRelay".equals(key)) copyRelayCommand();
        if ("updateVoiceDep".equals(key)) {
            Context c = service != null ? service : activity;
            if (c != null) {
                Deps.updateAsync(c, "voice");
                im.manus.universalhost.HostToast.show(c, "Обновляю dep-voice. После ✅🧩 полностью перезапустите приложение.", Toast.LENGTH_LONG);
            }
        }
        if ("downloadParakeet".equals(key)) loadEngineForSettings(() -> { Context c = service != null ? service : activity; if (c != null) im.manus.universalhost.HostToast.show(c, "Загружается офлайн-модель Parakeet.", Toast.LENGTH_LONG); invoke(engine, "downloadParakeet", new Class<?>[0]); });
        if ("downloadSupertonic".equals(key)) loadEngineForSettings(() -> { Context c = service != null ? service : activity; if (c != null) im.manus.universalhost.HostToast.show(c, "Загружается офлайн-модель Supertonic.", Toast.LENGTH_LONG); invoke(engine, "downloadSupertonic", new Class<?>[0]); });
        if ("deleteModels".equals(key)) loadEngineForSettings(() -> {
            invoke(engine, "deleteParakeet", new Class<?>[0]);
            invoke(engine, "deleteSupertonic", new Class<?>[0]);
        });
        if (engine != null) applySettings();
    }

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
        c.drawRoundRect(new android.graphics.RectF(10, 16, 86, 68), 16, 16, p);   // реплика со звуком
        c.drawLine(28, 68, 22, 84, p);
        c.drawLine(22, 84, 44, 68, p);
        c.drawLine(30, 36, 30, 48, p);
        c.drawLine(42, 28, 42, 56, p);
        c.drawLine(54, 34, 54, 50, p);
        c.drawLine(66, 30, 66, 54, p);
        return b;
    }
}
