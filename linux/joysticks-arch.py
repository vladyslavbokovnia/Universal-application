#!/usr/bin/env python3
# -*- coding: utf-8 -*-
# Joysticks для Linux в Omalauncher (Arch, Wayland): та же схема кнопок, что в приложении (вкладки «Геймпад» и «Пульт»).
# Интерфейс — OWL-приложение joysticks.owl (лежит рядом), этот скрипт — мост и настройки для него. Tk и X11 не нужны.
#
# Установка и обновление (одна команда, её копирует кнопка «Скопировать команду для Linux» в модуле Joysticks):
#   curl -fsSL https://raw.githubusercontent.com/vladyslavbokovnia/Universal-application/main/linux/joysticks-arch.py -o ~/.local/bin/joysticks-arch.py
#   python3 ~/.local/bin/joysticks-arch.py            скачивает joysticks.owl в виджеты лаунчера: в списке приложений появится «joysticks»
#   python3 ~/.local/bin/joysticks-arch.py --daemon   без окна: только выполняет команды (держите этот терминал открытым)
#
# Как это работает:
#   1. В приложении включите профиль «Режим Linux»: кнопкой с действием «Режим Linux», на вкладке 🐧 профилей модуля Joysticks
#      («Включить этот профиль сейчас») или автоматически, пока скрипт подключён (настройка «Режим Linux сам, пока скрипт подключён»).
#      Пока профиль включён, ВСЕ кнопки геймпада и пульта идут сюда, на Android не действуют (кроме кнопок, которым назначено своё в этом профиле,
#      например «Профиль: …» для выхода).
#   2. В приложении joysticks нажмите кнопку на схеме (или на геймпаде) и назначьте команду на одно, двойное и долгое нажатие.
#   3. Кнопки пульта, привязанные к схеме в приложении, назначаются прямо на схеме (имена REMOTE_up, REMOTE_heart, REMOTE_cam …),
#      нажимать на пульте не нужно. Если кнопка пульта к схеме не привязана, нажмите её на пульте и коснитесь её места на схеме.
#   4. Приложение само обновляется при открытии: берёт свежие joysticks.owl и скрипт с GitHub.
#   Команды лежат в ~/.config/gamepad-bridge/config:  BUTTON_A=notify-send A   BUTTON_A:double=...   BUTTON_A:long=...
import json
import fcntl
import os
import queue
import re
import socket
import subprocess
import sys
import threading
import time
import urllib.request

HOST = "127.0.0.1"
PORT = int(os.environ.get("GAMEPAD_BRIDGE_PORT", "8765"))
CONF = os.environ.get("GAMEPAD_BRIDGE_CONF", os.path.expanduser("~/.config/gamepad-bridge/config"))
UI = os.path.join(os.path.dirname(CONF), "ui.json")   # привязка кнопок пульта к схеме, лишние кнопки геймпада, галочка «выполнять»
LOCK = os.path.join(os.path.dirname(CONF), "daemon.lock")
OWNER = os.path.join(os.path.dirname(CONF), "stream.owner")   # какой --stream сейчас главный
APP = os.path.expanduser("~/.config/omalauncher/widgets/joysticks.owl")
APP_URL = os.environ.get("JOYSTICKS_APP_URL",
                         "https://raw.githubusercontent.com/vladyslavbokovnia/Universal-application/main/linux/joysticks.owl")
SCRIPT_URL = os.environ.get("JOYSTICKS_SCRIPT_URL", APP_URL.rsplit("/", 1)[0] + "/joysticks-arch.py")
STAMP = os.path.join(os.path.dirname(CONF), "update.stamp")   # когда скрипт последний раз перезапускал себя после обновления

# Кнопки геймпада: имя, подпись, x, y, радиус, цвет (0 серый, 1 зелёный, 2 красный, 3 синий, 4 жёлтый); поле 1000 x 1250
PAD_SLOTS = [
    ("BUTTON_L2", "L2", 190, 75, 62, 0), ("BUTTON_R2", "R2", 810, 75, 62, 0),
    ("BUTTON_L1", "L1", 190, 215, 62, 0), ("BUTTON_R1", "R1", 810, 215, 62, 0),
    ("BUTTON_MODE", "\u25c9", 500, 150, 58, 0), ("BUTTON_SELECT", "\u25c1", 385, 300, 48, 0),
    ("BUTTON_START", "\u25b7", 615, 300, 48, 0),
    ("LS_UP", "\u25b2", 230, 500, 46, 0), ("LS_LEFT", "\u25c0", 90, 640, 46, 0),
    ("BUTTON_THUMBL", "LS", 230, 640, 72, 0), ("LS_RIGHT", "\u25b6", 370, 640, 46, 0),
    ("LS_DOWN", "\u25bc", 230, 780, 46, 0),
    ("BUTTON_Y", "Y", 790, 390, 62, 4), ("BUTTON_X", "X", 680, 500, 62, 3),
    ("BUTTON_B", "B", 900, 500, 62, 2), ("BUTTON_A", "A", 790, 610, 62, 1),
    ("DPAD_UP", "\u25b2", 230, 905, 50, 0), ("DPAD_LEFT", "\u25c0", 115, 1010, 50, 0),
    ("DPAD_RIGHT", "\u25b6", 345, 1010, 50, 0), ("DPAD_DOWN", "\u25bc", 230, 1115, 50, 0),
    ("RS_UP", "\u25b2", 730, 870, 46, 0), ("RS_LEFT", "\u25c0", 590, 1010, 46, 0),
    ("BUTTON_THUMBR", "RS", 730, 1010, 72, 0), ("RS_RIGHT", "\u25b6", 870, 1010, 46, 0),
    ("RS_DOWN", "\u25bc", 730, 1150, 46, 0),
]
# Кнопки пульта: id, подпись, x, y, радиус; поле 1000 x 1500
REMOTE_SLOTS = [
    ("up", "\u25b2", 500, 250, 120), ("left", "\u25c0", 290, 460, 120), ("right", "\u25b6", 710, 460, 120),
    ("down", "\u25bc", 500, 670, 120), ("heart", "\u2665", 500, 460, 105), ("cam", "CAM", 500, 1120, 150),
]
RING = {1: "#5ac86e", 2: "#e65a5a", 3: "#6496f0", 4: "#ebc846"}

KINDS = [("press", "Одно нажатие"), ("double", "Двойное нажатие"), ("long", "Долгое нажатие")]
# Готовые команды: подпись, значок на схеме, команда
PRESETS = [
    ("Плеер: пауза / пуск", "\u25b6\u2759", "playerctl play-pause"),
    ("Плеер: следующий трек", "\u00bb", "playerctl next"),
    ("Плеер: предыдущий трек", "\u00ab", "playerctl previous"),
    ("Плеер: вперёд на 10 с", "\u2192", "playerctl position 10+"),
    ("Плеер: назад на 10 с", "\u2190", "playerctl position 10-"),
    ("Громкость +5%", "+", "pactl set-sink-volume @DEFAULT_SINK@ +5%"),
    ("Громкость \u22125%", "\u2212", "pactl set-sink-volume @DEFAULT_SINK@ -5%"),
    ("Без звука (вкл/выкл)", "\u00d7", "pactl set-sink-mute @DEFAULT_SINK@ toggle"),
    ("Яркость +10%", "\u2600", "brightnessctl set +10%"),
    ("Яркость \u221210%", "\u263c", "brightnessctl set 10%-"),
    ("Заблокировать сеанс", "L", "loginctl lock-session"),
    ("Уведомление (проверка)", "!", "notify-send 'Joysticks' 'Кнопка работает'"),
]
LINE_RE = re.compile(r"^([A-Za-z0-9_]+(?::(?:double|long))?)=(.*)$")


def clean(name):
    return re.sub(r"[^A-Za-z0-9_]", "_", name)


def key_of(name, kind):
    return name if kind == "press" else name + ":" + kind


def preset_by_cmd(cmd):
    for p in PRESETS:
        if p[2] == cmd:
            return p
    return None


def icon_of(cmd):
    if not cmd:
        return None
    p = preset_by_cmd(cmd)
    return p[1] if p else "$"


class Config:
    """Файл команд в том же формате, что читает старый bash-скрипт; комментарии и чужие строки сохраняются."""

    def __init__(self):
        self.cmds = {}
        self.lines = []
        self.load()

    def load(self):
        self.cmds, self.lines = {}, []
        try:
            with open(CONF, encoding="utf-8") as f:
                self.lines = f.read().splitlines()
        except OSError:
            pass
        for ln in self.lines:
            m = LINE_RE.match(ln)
            if m and m.group(2).strip():
                self.cmds[m.group(1)] = m.group(2).strip()

    def get(self, name, kind):
        return self.cmds.get(key_of(name, kind), "")

    def set(self, name, kind, cmd):
        k = key_of(name, kind)
        cmd = " ".join(cmd.split())
        if cmd:
            self.cmds[k] = cmd
        else:
            self.cmds.pop(k, None)
        self.save()

    def save(self):
        out, done = [], set()
        for ln in self.lines:
            m = LINE_RE.match(ln)
            if not m:
                out.append(ln)
                continue
            k = m.group(1)
            if k in self.cmds and k not in done:
                out.append(k + "=" + self.cmds[k])
                done.add(k)
        for k, v in self.cmds.items():
            if k not in done:
                out.append(k + "=" + v)
        self.lines = out
        try:
            os.makedirs(os.path.dirname(CONF), exist_ok=True)
            tmp = "%s.%d.tmp" % (CONF, os.getpid())
            with open(tmp, "w", encoding="utf-8") as f:
                f.write("\n".join(out) + "\n")
            os.replace(tmp, CONF)
        except OSError as e:
            print("не удалось записать", CONF, e, file=sys.stderr)


class UiState:
    """Привязка кнопок пульта к схеме и лишние кнопки геймпада (как «slot_*» и «extra_sigs» в приложении)."""

    def __init__(self):
        self.slots, self.extras, self.run = {}, [], False
        try:
            with open(UI, encoding="utf-8") as f:
                d = json.load(f)
            self.slots = dict(d.get("slots", {}))
            self.extras = list(d.get("extras", []))
            self.run = bool(d.get("run", False))
        except (OSError, ValueError):
            pass

    def save(self):
        try:
            os.makedirs(os.path.dirname(UI), exist_ok=True)
            tmp = "%s.%d.tmp" % (UI, os.getpid())
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump({"slots": self.slots, "extras": self.extras, "run": self.run}, f, ensure_ascii=False)
            os.replace(tmp, UI)
        except OSError:
            pass


def slot_name(slot):
    return "REMOTE_" + slot


def canon(name, ui):
    """Кнопка пульта, привязанная к месту на схеме, называется по месту (REMOTE_up); прежнее имя по коду переводится в него."""
    for slot, bound in ui.slots.items():
        if bound == name:
            return slot_name(slot)
    return name


def migrate(cfg, ui):
    """Команды, назначенные по коду кнопки пульта, переносятся на место схемы, если там ещё ничего нет."""
    changed = False
    for slot, bound in ui.slots.items():
        for kind, _ in KINDS:
            old, new = cfg.get(bound, kind), cfg.get(slot_name(slot), kind)
            if old and not new:
                cfg.cmds[key_of(slot_name(slot), kind)] = old
                changed = True
    if changed:
        cfg.save()


def run_cmd(cmd):
    try:
        subprocess.Popen(["bash", "-c", cmd], stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                         stderr=subprocess.DEVNULL, start_new_session=True)
    except OSError as e:
        print("команда не запустилась:", e, file=sys.stderr)


class Bridge(threading.Thread):
    """Читает «ИМЯ press|double|long» с 127.0.0.1:8765 и переподключается, пока приложение не запущено."""

    def __init__(self, on_event, on_state):
        super().__init__(daemon=True)
        self.on_event, self.on_state = on_event, on_state

    def run(self):
        while True:
            s = None
            try:
                s = socket.create_connection((HOST, PORT), timeout=3)
                s.settimeout(None)
                self.on_state(True)
                buf = b""
                while True:
                    d = s.recv(4096)
                    if not d:
                        break
                    buf += d
                    while b"\n" in buf:
                        line, buf = buf.split(b"\n", 1)
                        parts = line.decode("utf-8", "replace").strip().split()
                        if len(parts) == 2:
                            self.on_event(parts[0], parts[1])
            except OSError:
                pass
            finally:
                if s is not None:
                    try:
                        s.close()
                    except OSError:
                        pass
            self.on_state(False)
            time.sleep(2)


def lock_daemon():
    """Файл-замок: пока он занят, команды выполняет демон, а окно их не дублирует."""
    os.makedirs(os.path.dirname(LOCK), exist_ok=True)
    f = open(LOCK, "a")
    try:
        fcntl.flock(f, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except OSError:
        f.close()
        return None
    return f


def daemon_running():
    f = lock_daemon()
    if f:
        f.close()
    return f is None


def daemon():
    lock = lock_daemon()
    for _ in range(10):   # окно на долю секунды берёт замок, проверяя, запущен ли демон
        if lock:
            break
        time.sleep(0.1)
        lock = lock_daemon()
    if not lock:
        sys.exit("демон уже запущен")
    cfg = Config()

    def ev(name, kind):
        cfg.load()
        name = canon(name, UiState())
        cmd = cfg.get(name, kind)
        print(name, kind, "->", cmd or "не назначено", flush=True)
        if cmd:
            run_cmd(cmd)

    Bridge(ev, lambda ok: print("подключено" if ok else "нет связи с приложением, жду…", flush=True)
           if ok != ev.__dict__.get("was") and not ev.__dict__.update(was=ok) else None).start()
    while True:
        time.sleep(3600)


def snapshot(cfg, ui):
    """Всё, что рисует joysticks.owl: кнопки обеих вкладок, их значки и назначенные команды."""
    def button(name, glyph, x, y, r, color=0, slot=""):
        d = dict(name=name or "", glyph=glyph, x=x, y=y, r=r, color=color, slot=slot)
        for kind, _ in KINDS:
            d[kind] = (icon_of(cfg.get(name, kind)) or "") if name else ""
        return d

    pad = [button(*s) for s in PAD_SLOTS]
    for i, nm in enumerate(ui.extras):
        glyph = nm.replace("BTN_", "").replace("KEY_", "").replace("TRIGGER_HAPPY", "TH")[:6]
        pad.append(button(nm, glyph, 110 + (i % 6) * 156, 1340 + (i // 6) * 150, 56))
    n = len(ui.extras)
    return dict(pad=pad, padH=1250 if n == 0 else 1290 + ((n + 5) // 6) * 150,
                remote=[button(slot_name(s[0]), s[1], s[2], s[3], s[4], slot=s[0]) for s in REMOTE_SLOTS],
                cmds=cfg.cmds, run=ui.run,
                presets=[dict(label=p[0], cmd=p[2]) for p in PRESETS])


def claim_stream():
    """Записывает себя главным --stream: прежний увидит это, выйдет и тем самым отключится от моста."""
    token = "%d.%d" % (os.getpid(), time.time_ns())
    os.makedirs(os.path.dirname(OWNER), exist_ok=True)
    tmp = "%s.%d.tmp" % (OWNER, os.getpid())
    with open(tmp, "w") as f:
        f.write(token)
    os.replace(tmp, OWNER)
    return token


def replaced(token):
    try:
        with open(OWNER) as f:
            return f.read() != token
    except OSError:
        return False


def fetch(url):
    with urllib.request.urlopen(url, timeout=15) as r:
        return r.read()


def write_file(path, data):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = path + ".new"
    with open(tmp, "wb") as f:
        f.write(data)
    os.replace(tmp, path)


def self_update():
    """При открытии приложения: свежие joysticks.owl и скрипт с GitHub. Новый скрипт заменяет себя и перезапускается."""
    try:
        data = fetch(APP_URL)
        if data.startswith(b'app "joysticks"'):
            try:
                with open(APP, "rb") as f:
                    old = f.read()
            except OSError:
                old = b""
            if data != old:
                write_file(APP, data)
        data = fetch(SCRIPT_URL)
        path = os.path.realpath(__file__)
        with open(path, "rb") as f:
            old = f.read()
        if data.startswith(b"#!/usr/bin/env python3") and data != old:
            compile(data, path, "exec")   # битый файл не ставим
            try:
                if time.time() - os.path.getmtime(STAMP) < 60:   # не чаще раза в минуту: защита от петли
                    return
            except OSError:
                pass
            write_file(path, data)
            os.makedirs(os.path.dirname(STAMP), exist_ok=True)
            with open(STAMP, "w") as f:
                f.write(str(time.time()))
            os.execv(sys.executable, [sys.executable, "-u", path, "--stream"])
    except Exception:
        pass


def stream():
    """Для OWL: строка JSON при каждом изменении (кнопка, связь, настройки)."""
    events = queue.Queue()
    state = dict(connected=False, seq=0, last=dict(name="", kind="", bound=False), log=[])
    cfg = Config()
    migrate(cfg, UiState())
    token = claim_stream()
    threading.Thread(target=self_update, daemon=True).start()
    Bridge(lambda n, k: events.put((n, k)), lambda ok: state.update(connected=ok)).start()
    shown = None
    while True:
        try:
            name, kind = events.get(timeout=0.3)
        except queue.Empty:
            name = None
        if replaced(token):   # до выполнения команды: одно нажатие не должно сработать дважды
            os._exit(0)
        cfg.load()
        ui = UiState()
        demon = daemon_running()
        if name:
            name = canon(name, ui)
            remote = name.startswith("REMOTE_")
            pad = [s[0] for s in PAD_SLOTS]
            if not remote and name not in pad and name not in ui.extras and len(ui.extras) < 18:
                ui.extras.append(name)
                ui.save()
            if ui.run and not demon and cfg.get(name, kind):
                run_cmd(cfg.get(name, kind))
            bound = name in [slot_name(x[0]) for x in REMOTE_SLOTS] or any(cfg.get(name, k) for k, _ in KINDS)
            state.update(seq=state["seq"] + 1, last=dict(name=name, kind=kind, bound=bound),
                         log=(state["log"] + [name + " " + kind])[-4:])
        line = json.dumps(dict(state, daemon=demon, **snapshot(cfg, ui)), ensure_ascii=False)
        if line != shown:
            shown = line
            try:
                print(line, flush=True)
            except BrokenPipeError:
                os._exit(0)


def install():
    try:
        with urllib.request.urlopen(APP_URL, timeout=30) as r:
            data = r.read()
        os.makedirs(os.path.dirname(APP), exist_ok=True)
        with open(APP, "wb") as f:
            f.write(data)
    except (OSError, ValueError) as e:
        sys.exit("не удалось скачать %s: %s" % (APP_URL, e))
    print("Готово: " + APP)
    print("Откройте «joysticks» в списке приложений лаунчера.")


def main(argv):
    if not argv:
        install()
    elif argv == ["--daemon"]:
        daemon()
    elif argv == ["--stream"]:
        stream()
    elif argv[0] == "set" and len(argv) == 4 and argv[2] in [k for k, _ in KINDS]:
        Config().set(clean(argv[1]), argv[2], argv[3])
    elif argv[0] == "bind" and len(argv) == 3 and argv[1] in [s[0] for s in REMOTE_SLOTS]:
        ui = UiState()
        ui.slots = {k: v for k, v in ui.slots.items() if v != argv[2]}
        ui.slots[argv[1]] = argv[2]
        ui.save()
        migrate(Config(), ui)
    elif argv[0] == "unbind" and len(argv) == 2:
        ui = UiState()
        ui.slots = {k: v for k, v in ui.slots.items() if v != argv[1] and slot_name(k) != argv[1]}
        ui.save()
    elif argv[0] == "run" and argv[1:] in (["on"], ["off"]):
        ui = UiState()
        ui.run = argv[1] == "on"
        ui.save()
    else:
        sys.exit("использование: joysticks-arch.py [--daemon | --stream | set КНОПКА press|double|long КОМАНДА |"
                 " bind МЕСТО КНОПКА | unbind КНОПКА | run on|off]")


if __name__ == "__main__":
    main(sys.argv[1:])
