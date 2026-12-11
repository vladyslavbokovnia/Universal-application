package im.manus.plugins;

import android.accessibilityservice.AccessibilityService;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.OsConstants;
import android.view.accessibility.AccessibilityEvent;
import android.widget.Toast;
import im.manus.universalhost.IPlugin;
import im.manus.universalhost.ISettingsProvider;
import im.manus.universalhost.LinuxBridge;
import im.manus.universalhost.SettingItem;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Экспериментальный мост USB-устройства в Linux (PRoot) без root. Идея взята у termux-usb: хост открывает
 * устройство через UsbManager (системный диалог разрешения), снимает с его файлового дескриптора флаг
 * FD_CLOEXEC и сразу запускает PRoot через LinuxBridge.exec(...): при fork()+exec() этот дескриптор должен
 * унаследоваться дочерним процессом под тем же номером, без участия Java-API для передачи дескрипторов.
 * Внутри Debian небольшой скрипт на ctypes вызывает libusb_wrap_sys_device напрямую из libusb-1.0.so.0, минуя pyusb
 * (в нём нет такой функции), и читает дескриптор устройства — это проверка того, что передача работает, до
 * подключения mtkclient к этому пути. Не проверено на реальном устройстве: главный риск — сохраняет ли PRoot такой
 * унаследованный дескриптор при трассировке процесса (ptrace).
 */
public class UsbModule implements IPlugin, ISettingsProvider {

    private static final String ACTION_PERM = "im.manus.universalhost.usb.USB_PERMISSION";
    private static final int MTK_VID = 0x0E8D;      // MediaTek: BROM/preloader/DA

    /** Скрипт проверки, без зависимости от mtkclient и pyusb. */
    private static final String TEST_SCRIPT =
            "export DEBIAN_FRONTEND=noninteractive\n"
            + "command -v python3 >/dev/null || { apt-get update >/tmp/apt.log 2>&1; apt-get install -y --no-install-recommends python3 libusb-1.0-0 >>/tmp/apt.log 2>&1; }\n"
            + "ldconfig -p 2>/dev/null | grep -qi libusb-1.0 || apt-get install -y --no-install-recommends libusb-1.0-0 >>/tmp/apt.log 2>&1\n"
            + "python3 - <<'PY'\n"
            + "import ctypes, os, sys\n"
            + "fd = int(os.environ.get('USB_FD', '-1'))\n"
            + "if fd < 0:\n"
            + "    print('NO_FD: переменная окружения не пришла'); sys.exit(1)\n"
            + "try:\n"
            + "    lib = ctypes.CDLL('libusb-1.0.so.0')\n"
            + "except OSError as e:\n"
            + "    print('NO_LIBUSB:', e); sys.exit(1)\n"
            + "ctx = ctypes.c_void_p()\n"
            + "r = lib.libusb_init(ctypes.byref(ctx))\n"
            + "if r != 0:\n"
            + "    print('INIT_FAIL', r); sys.exit(1)\n"
            + "handle = ctypes.c_void_p()\n"
            + "if not hasattr(lib, 'libusb_wrap_sys_device'):\n"
            + "    print('NO_WRAP_SYS_DEVICE: libusb старше 1.0.23'); sys.exit(1)\n"
            + "r = lib.libusb_wrap_sys_device(ctx, ctypes.c_int(fd), ctypes.byref(handle))\n"
            + "if r != 0:\n"
            + "    print('WRAP_FAIL', r, '(дескриптор', fd, 'не принят)'); sys.exit(1)\n"
            + "dev = lib.libusb_get_device(handle)\n"
            + "desc = (ctypes.c_ubyte * 18)()\n"
            + "r = lib.libusb_get_device_descriptor(dev, desc)\n"
            + "if r != 0:\n"
            + "    print('DESC_FAIL', r); sys.exit(1)\n"
            + "vid = desc[8] | (desc[9] << 8)\n"
            + "pid = desc[10] | (desc[11] << 8)\n"
            + "print('OK fd=%d vid=%04x pid=%04x' % (fd, vid, pid))\n"
            + "lib.libusb_close(handle)\n"
            + "lib.libusb_exit(ctx)\n"
            + "PY\n";

    private Context ctx;
    private Handler main;
    private BroadcastReceiver receiver;
    private volatile ParcelFileDescriptor heldPfd;      // держим открытым, пока идёт проверка
    private volatile String lastStatus = "ещё не пробовали";
    private volatile boolean busy;

    @Override public String getName() { return "Usb"; }
    @Override public int getVersion() { return 1; }
    @Override public String getDescription() {
        return "Экспериментально: передача разрешённого USB-устройства в Linux (PRoot) через файловый дескриптор";
    }
    @Override public String getIconName() { return "ic_launcher"; }

    @Override
    public void init(Context context) {
        ctx = context;
        main = new Handler(Looper.getMainLooper());
    }

    @Override
    public void stop() {
        unregister();
        closeHeld();
        ctx = null;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event, AccessibilityService service) { }

    @Override
    public Object execute(Map<String, ?> data) { return null; }

    public String diagnosticsReport() {
        return "Результат проверки: " + lastStatus;
    }

    // ---------------------------------------------------------------- настройки

    @Override
    public List<SettingItem> getSettingsSchema() {
        List<SettingItem> l = new ArrayList<SettingItem>();
        l.add(SettingItem.section("🔌 USB → Linux (проверка)"));
        l.add(SettingItem.action("attach", "🔌 Проверить передачу устройства",
                "Ищет подключённое по USB устройство (сначала MediaTek), запрашивает разрешение Android и пробует открыть его в Debian через libusb_wrap_sys_device"));
        l.add(SettingItem.action("status", "🩺 Результат последней проверки", ""));
        return l;
    }

    @Override
    public void onSettingChanged(final String key) {
        final Context c = ctx;
        if (c == null) return;
        if ("status".equals(key)) {
            toast(lastStatus);
            return;
        }
        if ("attach".equals(key)) {
            if (busy) {
                toast("⏳ Уже выполняется проверка");
                return;
            }
            attach(c);
        }
    }

    // ---------------------------------------------------------------- USB-разрешение и дескриптор

    private void attach(final Context c) {
        UsbManager um = (UsbManager) c.getSystemService(Context.USB_SERVICE);
        if (um == null) {
            setStatus("нет UsbManager на этом устройстве");
            return;
        }
        Map<String, UsbDevice> devs = um.getDeviceList();
        if (devs.isEmpty()) {
            setStatus("USB-устройств не видно. Подключите OTG-кабель и устройство");
            return;
        }
        UsbDevice chosen = null;
        for (UsbDevice d : devs.values()) {
            if (d.getVendorId() == MTK_VID) {
                chosen = d;
                break;
            }
        }
        if (chosen == null) chosen = devs.values().iterator().next();
        final UsbDevice dev = chosen;
        if (um.hasPermission(dev)) {
            busy = true;
            open(c, um, dev);
            return;
        }
        register(c, um, dev);
        int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
        PendingIntent pi = PendingIntent.getBroadcast(
                c, 0, new Intent(ACTION_PERM).setPackage(c.getPackageName()), flags);
        busy = true;
        um.requestPermission(dev, pi);
        setStatus("запросил разрешение на " + label(dev) + " — подтвердите системный диалог");
    }

    private void register(final Context c, final UsbManager um, final UsbDevice dev) {
        unregister();
        receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context cc, Intent i) {
                if (!ACTION_PERM.equals(i.getAction())) return;
                boolean granted = i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                unregister();
                if (granted) {
                    open(c, um, dev);
                } else {
                    busy = false;
                    setStatus("в разрешении отказано");
                }
            }
        };
        IntentFilter f = new IntentFilter(ACTION_PERM);
        if (Build.VERSION.SDK_INT >= 33) {
            c.registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            c.registerReceiver(receiver, f);
        }
    }

    private void unregister() {
        BroadcastReceiver r = receiver;
        if (r == null) return;
        receiver = null;
        try {
            ctx.unregisterReceiver(r);
        } catch (Throwable ignored) { }
    }

    /**
     * Открывает устройство, снимает FD_CLOEXEC с его дескриптора (ParcelFileDescriptor.adoptFd — единственный
     * публичный способ получить java.io.FileDescriptor из «голого» int на Android) и запускает проверочный
     * скрипт в Linux с этим же номером дескриптора в переменной окружения USB_FD.
     */
    private void open(final Context c, UsbManager um, UsbDevice dev) {
        closeHeld();
        final UsbDeviceConnection conn = um.openDevice(dev);
        if (conn == null) {
            busy = false;
            setStatus("не удалось открыть " + label(dev));
            return;
        }
        final int rawFd = conn.getFileDescriptor();
        final ParcelFileDescriptor pfd;
        try {
            pfd = ParcelFileDescriptor.adoptFd(rawFd);
            // Os.fcntlVoid / Os.fcntlInt скрыты из публичного android.jar: вызываем через отражение
            java.lang.reflect.Method getFd = Os.class.getMethod("fcntlVoid", java.io.FileDescriptor.class, int.class);
            java.lang.reflect.Method setFd = Os.class.getMethod("fcntlInt", java.io.FileDescriptor.class, int.class, int.class);
            int flags = (Integer) getFd.invoke(null, pfd.getFileDescriptor(), OsConstants.F_GETFD);
            setFd.invoke(null, pfd.getFileDescriptor(), OsConstants.F_SETFD, flags & ~OsConstants.FD_CLOEXEC);
        } catch (Throwable t) {
            busy = false;
            setStatus("не снять FD_CLOEXEC: " + t);
            return;
        }
        heldPfd = pfd;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    LinuxBridge.Result r = LinuxBridge.exec(c, TEST_SCRIPT, 120000L, "USB_FD", rawFd);
                    String out = r.out.trim();
                    String tail = out.length() > 500 ? out.substring(out.length() - 500) : out;
                    setStatus((r.code == 0 ? "" : "код " + r.code + ": ") + tail);
                } catch (IOException e) {
                    setStatus("Ошибка: " + e.getMessage());
                } finally {
                    closeHeld();
                    busy = false;
                }
            }
        }, "UsbTest").start();
    }

    private void closeHeld() {
        ParcelFileDescriptor p = heldPfd;
        heldPfd = null;
        if (p != null) {
            try {
                p.close();
            } catch (IOException ignored) { }
        }
    }

    private static String label(UsbDevice d) {
        String n = d.getProductName();
        return (n != null ? n : "устройство") + String.format(" (%04x:%04x)", d.getVendorId(), d.getProductId());
    }

    private void setStatus(String s) {
        lastStatus = s;
        toast(s);
    }

    @Override
    public Bitmap createIcon(int sizePx) {
        return null;        // хост нарисует монограмму
    }

    private void toast(final String text) {
        final Context c = ctx;
        if (c == null || main == null) return;
        main.post(new Runnable() {
            @Override public void run() { Toast.makeText(c, text, Toast.LENGTH_LONG).show(); }
        });
    }
}
