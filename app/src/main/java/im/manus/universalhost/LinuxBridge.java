package im.manus.universalhost;

import android.content.Context;
import android.net.Network;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;

/**
 * Linux внутри хоста без root: PRoot + Debian trixie-slim.
 *
 * PRoot (libproot.so и libproot_loader.so) лежит в jniLibs хоста и запускается из nativeLibraryDir: с targetSdk 29+
 * исполнять файлы из files/ нельзя. Образ Debian берётся из Docker Hub (library/debian:trixie-slim, слой arm64 в gzip),
 * поэтому xz-распаковщик не нужен; tar разбирается здесь же. Система лежит в files/linux/debian.
 *
 * Все методы блокирующие: звать не из главного потока.
 */
public final class LinuxBridge {

    private static final String AUTH =
            "https://auth.docker.io/token?service=registry.docker.io&scope=repository:library/debian:pull";
    private static final String REG = "https://registry-1.docker.io/v2/library/debian";
    private static final String TAG = "trixie-slim";
    private static final String ACCEPT_INDEX =
            "application/vnd.oci.image.index.v1+json, application/vnd.docker.distribution.manifest.list.v2+json, "
            + "application/vnd.oci.image.manifest.v1+json, application/vnd.docker.distribution.manifest.v2+json";
    private static final String ACCEPT_MANIFEST =
            "application/vnd.oci.image.manifest.v1+json, application/vnd.docker.distribution.manifest.v2+json";
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final String PATH =
            "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin";

    private static final Object LOCK = new Object();

    private LinuxBridge() { }

    /** Сообщения о ходе работы (короткие, из значков). */
    public interface Progress {
        void on(String text);
    }

    /** Результат команды. */
    public static final class Result {
        public int code;
        public String out;
        public boolean timedOut;
    }

    // ------------------------------------------------------------ пути и состояние

    public static File base(Context c) { return new File(c.getFilesDir(), "linux"); }

    public static File root(Context c) { return new File(base(c), "debian"); }

    public static File proot(Context c) { return new File(c.getApplicationInfo().nativeLibraryDir, "libproot.so"); }

    public static File loader(Context c) { return new File(c.getApplicationInfo().nativeLibraryDir, "libproot_loader.so"); }

    public static boolean prootAvailable(Context c) { return proot(c).isFile() && loader(c).isFile(); }

    public static boolean installed(Context c) { return new File(root(c), "usr/bin/bash").exists(); }

    public static String status(Context c) {
        return "PRoot: " + (prootAvailable(c) ? "есть" : "нет в APK")
                + "\nDebian: " + (installed(c) ? "установлен" : "не установлен");
    }

    // ------------------------------------------------------------ запуск команды

    /**
     * Выполняет команду в Debian через bash -c под фиктивным root. Вывод (stdout и stderr вместе) возвращается строкой,
     * хранится не больше последних 64 КБ. По истечении timeoutMs процесс убивается.
     */
    public static Result exec(Context c, String command, long timeoutMs) throws IOException {
        return exec(c, command, timeoutMs, null, -1);
    }

    /**
     * Как exec(), но если fdEnvName задан и inheritFd >= 0, дочерний процесс получает переменную окружения
     * fdEnvName со значением inheritFd. Сам файловый дескриптор передаётся не через эту переменную, а через
     * обычное наследование при fork()+exec() — он должен быть открыт в процессе хоста БЕЗ флага FD_CLOEXEC
     * до вызова этого метода (см. UsbModule), иначе система закроет его при запуске PRoot. Не проверено на
     * реальном устройстве: неизвестно, сохраняет ли PRoot такие дескрипторы при трассировке процесса.
     */
    public static Result exec(Context c, String command, long timeoutMs, String fdEnvName, int inheritFd) throws IOException {
        if (!prootAvailable(c)) throw new IOException("в APK нет PRoot (libproot.so)");
        if (!installed(c)) throw new IOException("Linux не установлен");
        File tmp = new File(base(c), "tmp");
        tmp.mkdirs();

        List<String> a = new ArrayList<String>();
        a.add(proot(c).getPath());
        a.add("-0");
        a.add("--link2symlink");
        a.add("--kill-on-exit");
        a.add("-r"); a.add(root(c).getPath());
        a.add("-b"); a.add("/dev");
        a.add("-b"); a.add("/proc");
        a.add("-b"); a.add("/sys");
        a.add("-b"); a.add("/storage/emulated/0:/sdcard");
        a.add("-w"); a.add("/root");
        a.add("/usr/bin/env");
        a.add("-i");
        a.add("HOME=/root");
        a.add("TERM=xterm");
        a.add("LANG=C.UTF-8");
        a.add("PATH=" + PATH);
        a.add("/usr/bin/bash");
        a.add("-c");
        a.add(command);

        ProcessBuilder pb = new ProcessBuilder(a);
        pb.redirectErrorStream(true);
        pb.directory(base(c));
        pb.environment().put("PROOT_LOADER", loader(c).getPath());
        pb.environment().put("PROOT_TMP_DIR", tmp.getPath());
        pb.environment().put("TMPDIR", tmp.getPath());
        if (fdEnvName != null && inheritFd >= 0) {
            pb.environment().put(fdEnvName, String.valueOf(inheritFd));
        }

        final Process p = pb.start();
        final boolean[] timedOut = new boolean[1];
        Thread killer = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    Thread.sleep(timeoutMs > 0 ? timeoutMs : 600000L);
                    timedOut[0] = true;
                    p.destroy();
                } catch (InterruptedException ignored) { }
            }
        }, "LinuxKill");
        killer.setDaemon(true);
        killer.start();

        StringBuilder sb = new StringBuilder();
        InputStream in = p.getInputStream();
        try {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                sb.append(new String(buf, 0, n, UTF8));
                if (sb.length() > 65536) sb.delete(0, sb.length() - 65536);
            }
        } finally {
            in.close();
        }
        int code;
        try {
            code = p.waitFor();
        } catch (InterruptedException e) {
            p.destroy();
            throw new IOException("прервано");
        } finally {
            killer.interrupt();
        }
        Result r = new Result();
        r.code = code;
        r.out = sb.toString();
        r.timedOut = timedOut[0];
        return r;
    }

    // ------------------------------------------------------------ установка Debian

    /** Скачивает и распаковывает Debian trixie-slim (arm64) из Docker Hub. net: сеть для загрузки (null: любая). */
    public static void install(Context c, Network net, Progress p) throws IOException {
        synchronized (LOCK) {
            File stage = new File(base(c), "debian.new");
            rm(stage);
            stage.mkdirs();
            try {
                say(p, "🔑");
                String token = new JSONObject(readAll(get(AUTH, net, null, null))).getString("token");
                say(p, "📋");
                JSONObject top = new JSONObject(readAll(get(REG + "/manifests/" + TAG, net, token, ACCEPT_INDEX)));
                String md = pickArm64(top);
                JSONObject man = md == null ? top
                        : new JSONObject(readAll(get(REG + "/manifests/" + md, net, token, ACCEPT_MANIFEST)));
                JSONArray layers = man.getJSONArray("layers");
                for (int i = 0; i < layers.length(); i++) {
                    JSONObject l = layers.getJSONObject(i);
                    String mt = l.optString("mediaType", "");
                    if (mt.contains("zstd")) throw new IOException("слой в zstd, такой формат не поддержан");
                    layer(stage, l.getString("digest"), l.optLong("size", 0L), token, net, p);
                }
                configure(stage);
            } catch (JSONException e) {
                rm(stage);
                throw new IOException("ответ Docker Hub не разобрать: " + e.getMessage());
            } catch (IOException e) {
                rm(stage);
                throw e;
            }
            File root = root(c);
            rm(root);
            if (!stage.renameTo(root)) {
                rm(stage);
                throw new IOException("не удалось поставить папку debian");
            }
            say(p, "✅");
        }
    }

    /** Удаляет Linux целиком (files/linux). */
    public static void uninstall(Context c) {
        synchronized (LOCK) {
            rm(base(c));
        }
    }

    private static void say(Progress p, String t) {
        if (p != null) p.on(t);
    }

    private static String pickArm64(JSONObject idx) throws JSONException {
        JSONArray m = idx.optJSONArray("manifests");
        if (m == null) return null;
        for (int i = 0; i < m.length(); i++) {
            JSONObject o = m.getJSONObject(i);
            JSONObject pl = o.optJSONObject("platform");
            if (pl != null && "arm64".equals(pl.optString("architecture")) && "linux".equals(pl.optString("os"))) {
                return o.getString("digest");
            }
        }
        throw new JSONException("в образе нет сборки arm64");
    }

    private static void layer(File stage, String digest, long size, String token, Network net, Progress p) throws IOException {
        HttpURLConnection h = get(REG + "/blobs/" + digest, net, token, null);
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e.toString());
        }
        Tap tap = new Tap(h.getInputStream(), md, p);
        try {
            GZIPInputStream gz = new GZIPInputStream(tap, 65536);
            untar(gz, stage);
            byte[] buf = new byte[65536];
            while (gz.read(buf) >= 0) { /* дочитать до конца для проверки суммы */ }
            while (tap.read(buf) >= 0) { }
        } finally {
            try { tap.close(); } catch (IOException ignored) { }
            h.disconnect();
        }
        String got = hex(md.digest());
        String want = digest.startsWith("sha256:") ? digest.substring(7) : digest;
        if (!got.equalsIgnoreCase(want)) throw new IOException("контрольная сумма слоя не совпала");
        if (size > 0 && tap.n != size) throw new IOException("размер слоя не совпал");
        say(p, "📦✔");
    }

    /** Поток с подсчётом SHA-256 и размера; раз в несколько секунд сообщает, сколько скачано. */
    private static final class Tap extends InputStream {
        final InputStream in;
        final MessageDigest md;
        final Progress p;
        long n;
        long last;

        Tap(InputStream in, MessageDigest md, Progress p) {
            this.in = in;
            this.md = md;
            this.p = p;
            this.last = System.currentTimeMillis();
        }

        @Override public int read() throws IOException {
            byte[] b = new byte[1];
            int r = read(b, 0, 1);
            return r < 0 ? -1 : (b[0] & 0xff);
        }

        @Override public int read(byte[] b, int o, int l) throws IOException {
            int r = in.read(b, o, l);
            if (r > 0) {
                md.update(b, o, r);
                n += r;
                long now = System.currentTimeMillis();
                if (p != null && now - last > 4000) {
                    last = now;
                    p.on("⬇ " + (n / 1048576) + " МБ");
                }
            }
            return r;
        }

        @Override public void close() throws IOException { in.close(); }
    }

    // ------------------------------------------------------------ сеть

    private static HttpURLConnection open(String url, Network net, String bearer, String accept) throws IOException {
        URL u = new URL(url);
        HttpURLConnection c = (HttpURLConnection) (net != null ? net.openConnection(u) : u.openConnection());
        c.setConnectTimeout(15000);
        c.setReadTimeout(60000);
        c.setInstanceFollowRedirects(false);
        c.setRequestProperty("User-Agent", "UniversalHost");
        if (bearer != null) c.setRequestProperty("Authorization", "Bearer " + bearer);
        if (accept != null) c.setRequestProperty("Accept", accept);
        return c;
    }

    /** GET с ручными перенаправлениями: после перехода на другой хост (CDN) токен не передаётся. */
    private static HttpURLConnection get(String url, Network net, String bearer, String accept) throws IOException {
        String cur = url;
        boolean auth = true;
        for (int i = 0; i < 6; i++) {
            HttpURLConnection c = open(cur, net, auth ? bearer : null, accept);
            int code = c.getResponseCode();
            if (code >= 300 && code < 400) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null) throw new IOException("перенаправление без адреса");
                cur = new URL(new URL(cur), loc).toString();
                auth = false;
                continue;
            }
            if (code != 200) {
                c.disconnect();
                throw new IOException("HTTP " + code + ": " + cur);
            }
            return c;
        }
        throw new IOException("слишком много перенаправлений");
    }

    private static String readAll(HttpURLConnection c) throws IOException {
        InputStream in = c.getInputStream();
        try {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            return b.toString("UTF-8");
        } finally {
            in.close();
            c.disconnect();
        }
    }

    private static String hex(byte[] d) {
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    // ------------------------------------------------------------ tar

    private static void untar(InputStream in, File root) throws IOException {
        byte[] h = new byte[512];
        String paxPath = null, paxLink = null, longName = null, longLink = null;
        long paxSize = -1;
        while (readBlock(in, h)) {
            if (isZero(h)) break;
            String name = str(h, 0, 100);
            if (str(h, 257, 5).equals("ustar")) {
                String prefix = str(h, 345, 155);
                if (prefix.length() > 0) name = prefix + "/" + name;
            }
            long size = octal(h, 124, 12);
            int mode = (int) octal(h, 100, 8);
            char type = (char) (h[156] & 0xff);
            if (type == 0) type = '0';
            String link = str(h, 157, 100);

            if (type == 'x') {
                String[] kv = pax(readBytes(in, size));
                if (kv[0] != null) paxPath = kv[0];
                if (kv[1] != null) paxLink = kv[1];
                if (kv[2] != null) paxSize = Long.parseLong(kv[2]);
                skip(in, pad(size));
                continue;
            }
            if (type == 'g') { skip(in, size + pad(size)); continue; }
            if (type == 'L') { longName = cstr(readBytes(in, size)); skip(in, pad(size)); continue; }
            if (type == 'K') { longLink = cstr(readBytes(in, size)); skip(in, pad(size)); continue; }

            if (paxPath != null) name = paxPath; else if (longName != null) name = longName;
            if (paxLink != null) link = paxLink; else if (longLink != null) link = longLink;
            if (paxSize >= 0) size = paxSize;
            paxPath = null; paxLink = null; longName = null; longLink = null; paxSize = -1;

            entry(root, name, type, mode, link, size, in);
        }
    }

    private static void entry(File root, String name, char type, int mode, String link, long size, InputStream in) throws IOException {
        String rel = clean(name);
        boolean data = (type == '0' || type == '7');
        if (rel.length() == 0) {
            skip(in, size + pad(size));
            return;
        }
        File dest = new File(root, rel);
        String base = dest.getName();

        // удаления слоя (whiteout)
        if (base.startsWith(".wh.")) {
            if (!base.equals(".wh..wh..opq")) rm(new File(dest.getParentFile(), base.substring(4)));
            skip(in, size + pad(size));
            return;
        }

        File parent = dest.getParentFile();
        noLinksInPath(root, parent);
        parent.mkdirs();

        if (type == '5') {
            if (!isDir(dest)) {
                rm(dest);
                dest.mkdirs();
            }
            chmod(dest, (mode & 0777) | 0700);
        } else if (data) {
            rm(dest);
            OutputStream o = new FileOutputStream(dest);
            try {
                byte[] buf = new byte[65536];
                long left = size;
                while (left > 0) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                    if (n < 0) throw new IOException("архив оборван");
                    o.write(buf, 0, n);
                    left -= n;
                }
            } finally {
                o.close();
            }
            skip(in, pad(size));
            chmod(dest, (mode & 0777) | 0600);
            return;
        } else if (type == '2') {
            rm(dest);
            try {
                Os.symlink(link, dest.getPath());
            } catch (ErrnoException e) {
                throw new IOException("symlink " + rel + ": " + e.getMessage());
            }
        } else if (type == '1') {
            File target = new File(root, clean(link));
            if (!target.isFile()) throw new IOException("жёсткая ссылка на отсутствующий файл: " + link);
            rm(dest);
            InputStream src = new FileInputStream(target);
            OutputStream o = new FileOutputStream(dest);
            try {
                byte[] buf = new byte[65536];
                int n;
                while ((n = src.read(buf)) > 0) o.write(buf, 0, n);
            } finally {
                o.close();
                src.close();
            }
            chmod(dest, (mode & 0777) | 0600);
        }
        // устройства, каналы и прочее пропускаются
        skip(in, size + pad(size));
    }

    /** Путь внутри архива без ведущих «./» и «/», без «..». Пустая строка: корень. */
    private static String clean(String name) throws IOException {
        String s = name;
        while (s.startsWith("./") || s.startsWith("/")) s = s.startsWith("./") ? s.substring(2) : s.substring(1);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (s.equals(".")) return "";
        for (String part : s.split("/")) {
            if (part.equals("..")) throw new IOException("недопустимый путь в архиве: " + name);
        }
        return s;
    }

    /** Ни один каталог на пути к файлу не должен быть ссылкой: иначе архив вывел бы запись за пределы папки системы. */
    private static void noLinksInPath(File root, File parent) throws IOException {
        String rp = root.getPath();
        String pp = parent.getPath();
        if (!pp.startsWith(rp)) throw new IOException("путь вне папки системы");
        File cur = root;
        for (String part : pp.substring(rp.length()).split("/")) {
            if (part.length() == 0) continue;
            cur = new File(cur, part);
            if (isLink(cur)) throw new IOException("ссылка в пути: " + cur.getName());
        }
    }

    private static boolean readBlock(InputStream in, byte[] b) throws IOException {
        int off = 0;
        while (off < b.length) {
            int n = in.read(b, off, b.length - off);
            if (n < 0) {
                if (off == 0) return false;
                throw new IOException("архив оборван");
            }
            off += n;
        }
        return true;
    }

    private static boolean isZero(byte[] b) {
        for (byte x : b) if (x != 0) return false;
        return true;
    }

    private static long pad(long size) { return (512 - (size % 512)) % 512; }

    private static void skip(InputStream in, long n) throws IOException {
        byte[] buf = new byte[65536];
        while (n > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, n));
            if (r < 0) throw new IOException("архив оборван");
            n -= r;
        }
    }

    private static byte[] readBytes(InputStream in, long n) throws IOException {
        if (n < 0 || n > 1048576) throw new IOException("заголовок tar слишком большой");
        byte[] b = new byte[(int) n];
        int off = 0;
        while (off < b.length) {
            int r = in.read(b, off, b.length - off);
            if (r < 0) throw new IOException("архив оборван");
            off += r;
        }
        return b;
    }

    private static String str(byte[] h, int off, int len) {
        int e = off;
        while (e < off + len && h[e] != 0) e++;
        return new String(h, off, e - off, UTF8);
    }

    private static String cstr(byte[] b) {
        int e = 0;
        while (e < b.length && b[e] != 0) e++;
        return new String(b, 0, e, UTF8);
    }

    private static long octal(byte[] h, int off, int len) {
        if ((h[off] & 0x80) != 0) {
            long v = 0;
            for (int i = 1; i < len; i++) v = (v << 8) | (h[off + i] & 0xff);
            return v;
        }
        long v = 0;
        int i = off;
        while (i < off + len && h[i] == ' ') i++;
        for (; i < off + len; i++) {
            int ch = h[i];
            if (ch < '0' || ch > '7') break;
            v = v * 8 + (ch - '0');
        }
        return v;
    }

    /** Расширенный заголовок PAX: записи «длина ключ=значение». Возвращает {path, linkpath, size}. */
    private static String[] pax(byte[] b) {
        String[] r = new String[3];
        int pos = 0;
        while (pos < b.length) {
            int sp = pos;
            while (sp < b.length && b[sp] != ' ') sp++;
            int len;
            try {
                len = Integer.parseInt(new String(b, pos, sp - pos, UTF8));
            } catch (NumberFormatException e) {
                break;
            }
            if (len <= 0 || pos + len > b.length) break;
            String rec = new String(b, sp + 1, pos + len - sp - 2, UTF8);
            int eq = rec.indexOf('=');
            if (eq > 0) {
                String k = rec.substring(0, eq);
                String v = rec.substring(eq + 1);
                if (k.equals("path")) r[0] = v;
                else if (k.equals("linkpath")) r[1] = v;
                else if (k.equals("size")) r[2] = v;
            }
            pos += len;
        }
        return r;
    }

    // ------------------------------------------------------------ файлы

    private static void configure(File root) throws IOException {
        new File(root, "tmp").mkdirs();
        chmod(new File(root, "tmp"), 0777);
        for (String d : new String[] {"dev", "proc", "sys", "sdcard", "root", "opt"}) new File(root, d).mkdirs();
        write(new File(root, "etc/resolv.conf"), "nameserver 1.1.1.1\nnameserver 8.8.8.8\n");
        // apt под PRoot не может сменить пользователя на _apt
        write(new File(root, "etc/apt/apt.conf.d/99proot"), "APT::Sandbox::User \"root\";\n");
    }

    private static void write(File f, String text) throws IOException {
        f.getParentFile().mkdirs();
        rm(f);
        OutputStream o = new FileOutputStream(f);
        try {
            o.write(text.getBytes(UTF8));
        } finally {
            o.close();
        }
        chmod(f, 0644);
    }

    private static void chmod(File f, int mode) {
        try {
            Os.chmod(f.getPath(), mode);
        } catch (ErrnoException ignored) { }
    }

    private static boolean isLink(File f) {
        try {
            StructStat st = Os.lstat(f.getPath());
            return OsConstants.S_ISLNK(st.st_mode);
        } catch (ErrnoException e) {
            return false;
        }
    }

    private static boolean isDir(File f) {
        try {
            StructStat st = Os.lstat(f.getPath());
            return OsConstants.S_ISDIR(st.st_mode);
        } catch (ErrnoException e) {
            return false;
        }
    }

    /** Удаление без перехода по ссылкам: ссылка внутри системы может указывать на настоящие пути телефона. */
    private static void rm(File f) {
        if (f == null) return;
        if (isDir(f)) {
            chmod(f, 0700);
            File[] a = f.listFiles();
            if (a != null) for (File x : a) rm(x);
        }
        f.delete();
    }
}
