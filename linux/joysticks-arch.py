#!/usr/bin/env python3
# -*- coding: utf-8 -*-
# Joysticks для Arch Linux: та же схема кнопок, что в приложении (вкладки «Геймпад» и «Пульт»).
#
# Установка и запуск (одна команда, она же обновляет скрипт; кнопка «Скопировать команду для Linux» в модуле Joysticks):
#   sudo pacman -S --needed python tk curl      (один раз; без sudo, если вы root; для команд: playerctl libnotify brightnessctl)
#   curl -fsSL https://raw.githubusercontent.com/vladyslavbokovnia/Universal-application/main/linux/joysticks-arch.py -o ~/.local/bin/joysticks-arch.py
#   python3 ~/.local/bin/joysticks-arch.py            окно со схемой кнопок
#   python3 ~/.local/bin/joysticks-arch.py --daemon & без окна: только выполняет команды
#
# Как это работает:
#   1. В приложении включите профиль «Режим Linux»: кнопкой с действием «Режим Linux», на вкладке 🐧 профилей модуля Joysticks
#      («Включить этот профиль сейчас») или автоматически, пока скрипт подключён (настройка «Режим Linux сам, пока скрипт подключён»).
#      Пока профиль включён, ВСЕ кнопки геймпада и пульта идут сюда, на Android не действуют (кроме кнопок, которым назначено своё в этом профиле,
#      например «Профиль: …» для выхода).
#   2. В окне нажмите кнопку на схеме (или на геймпаде) и назначьте команду на одно, двойное и долгое нажатие.
#   3. Кнопку пульта сначала нажмите на пульте, потом коснитесь её места на схеме: так она привязывается.
#   Команды лежат в ~/.config/gamepad-bridge/config:  BUTTON_A=notify-send A   BUTTON_A:double=...   BUTTON_A:long=...
import json
import os
import queue
import re
import socket
import subprocess
import sys
import threading
import time

HOST = "127.0.0.1"
PORT = int(os.environ.get("GAMEPAD_BRIDGE_PORT", "8765"))
CONF = os.environ.get("GAMEPAD_BRIDGE_CONF", os.path.expanduser("~/.config/gamepad-bridge/config"))
UI = os.path.join(os.path.dirname(CONF), "ui.json")   # привязка кнопок пульта к схеме и лишние кнопки геймпада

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
CUSTOM = "Своя команда"
NONE = "— не назначено —"
# Готовые команды: подпись, значок на схеме (без цветных эмодзи: Tk с ними может падать), команда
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
            tmp = CONF + ".tmp"
            with open(tmp, "w", encoding="utf-8") as f:
                f.write("\n".join(out) + "\n")
            os.replace(tmp, CONF)
        except OSError as e:
            print("не удалось записать", CONF, e, file=sys.stderr)


class UiState:
    """Привязка кнопок пульта к схеме и лишние кнопки геймпада (как «slot_*» и «extra_sigs» в приложении)."""

    def __init__(self):
        self.slots, self.extras = {}, []
        try:
            with open(UI, encoding="utf-8") as f:
                d = json.load(f)
            self.slots = dict(d.get("slots", {}))
            self.extras = list(d.get("extras", []))
        except (OSError, ValueError):
            pass

    def save(self):
        try:
            os.makedirs(os.path.dirname(UI), exist_ok=True)
            with open(UI, "w", encoding="utf-8") as f:
                json.dump({"slots": self.slots, "extras": self.extras}, f, ensure_ascii=False)
        except OSError:
            pass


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


def daemon():
    cfg = Config()

    def ev(name, kind):
        cfg.load()
        cmd = cfg.get(name, kind)
        if cmd:
            run_cmd(cmd)

    Bridge(ev, lambda ok: None).start()
    while True:
        time.sleep(3600)


def gui():
    import tkinter as tk
    from tkinter import ttk

    cfg, ui = Config(), UiState()
    events = queue.Queue()
    root = tk.Tk()
    root.title("Joysticks · схема кнопок")
    root.geometry("480x900")
    root.configure(bg="#121212")

    st = {"tab": 0, "current": None, "pending": None, "connected": False, "log": [], "run": tk.BooleanVar(value=False)}

    status = tk.Label(root, text="", fg="#bbbbbb", bg="#121212", justify="left", anchor="w", wraplength=460)
    status.pack(fill="x", padx=10, pady=(6, 2))

    tabs = tk.Frame(root, bg="#121212")
    tabs.pack(fill="x")
    tab_lbl = []
    for n, text in enumerate(("Геймпад", "Пульт")):
        t = tk.Label(tabs, text=text, fg="white", pady=10, font=("TkDefaultFont", 12))
        t.pack(side="left", expand=True, fill="x")
        tab_lbl.append(t)

    cv = tk.Canvas(root, bg="#121212", highlightthickness=0)
    cv.pack(fill="both", expand=True)

    panel = tk.Frame(root, bg="#1a1a1a")
    panel.pack(fill="x")
    run_chk = tk.Checkbutton(root, text="Выполнять команды при нажатии, пока окно открыто", variable=st["run"],
                             fg="#bbbbbb", bg="#121212", selectcolor="#2c2c2c", activebackground="#121212",
                             activeforeground="white", anchor="w")
    run_chk.pack(fill="x", padx=6, pady=2)

    def pad_names():
        return [s[0] for s in PAD_SLOTS]

    def field_h():
        if st["tab"] != 0:
            return 1500
        n = len(ui.extras)
        return 1250 if n == 0 else 1290 + ((n + 5) // 6) * 150

    def slots():
        """Список кнопок схемы: dict(name, glyph, x, y, r, color, id)."""
        res = []
        if st["tab"] == 0:
            for s in PAD_SLOTS:
                res.append(dict(name=s[0], glyph=s[1], x=s[2], y=s[3], r=s[4], color=s[5], id=None))
            for i, nm in enumerate(ui.extras):
                res.append(dict(name=nm, glyph=nm.replace("BTN_", "").replace("KEY_", "").replace("TRIGGER_HAPPY", "TH")[:6],
                                x=110 + (i % 6) * 156, y=1340 + (i // 6) * 150, r=56, color=0, id=None))
        else:
            for s in REMOTE_SLOTS:
                res.append(dict(name=ui.slots.get(s[0]), glyph=s[1], x=s[2], y=s[3], r=s[4], color=0, id=s[0]))
        return res

    def geom():
        w, h = max(cv.winfo_width(), 50), max(cv.winfo_height(), 50)
        fh = field_h()
        sc = min(w / 1000.0, h / float(fh))
        return sc, (w - 1000 * sc) / 2.0, (h - fh * sc) / 2.0

    def rrect(x1, y1, x2, y2, r, **kw):
        pts = [x1 + r, y1, x2 - r, y1, x2, y1, x2, y1 + r, x2, y2 - r, x2, y2, x2 - r, y2,
               x1 + r, y2, x1, y2, x1, y2 - r, x1, y1 + r, x1, y1]
        return cv.create_polygon(pts, smooth=True, **kw)

    def txt(x, y, s, size, color):
        cv.create_text(x, y, text=s, fill=color, font=("TkDefaultFont", -max(6, int(size)), "bold"))

    def mark(x, y, r, square, icon):
        if square:
            rrect(x - r, y - r, x + r, y + r, r * 0.3, fill="#101010", outline="white", width=2)
        else:
            cv.create_oval(x - r, y - r, x + r, y + r, fill="#101010", outline="white", width=2)
        txt(x, y, icon, r * 1.15, "white")

    def draw(*_):
        cv.delete("all")
        sc, ox, oy = geom()
        if st["tab"] == 1:
            rrect(ox + 60 * sc, oy + 20 * sc, ox + 940 * sc, oy + 1460 * sc, 420 * sc, fill="#222222", outline="")
        for s in slots():
            x, y, r = ox + s["x"] * sc, oy + s["y"] * sc, s["r"] * sc
            name = s["name"]
            sel = name is not None and name == st["current"]
            cmds = {k: cfg.get(name, k) if name else "" for k, _ in KINDS}
            cv.create_oval(x - r, y - r, x + r, y + r, fill="#484848" if sel else "#2c2c2c",
                           outline="white" if sel else (RING.get(s["color"], "#bebebe") if name else "#5a5a5a"),
                           width=max(2, (10 if sel else 5) * sc))
            marks = bool(cmds["double"] or cmds["long"])
            dy = r * 0.14 if marks else 0
            ic = icon_of(cmds["press"])
            if ic:
                txt(x, y - dy, ic, r * 0.9, "white")
            else:
                txt(x, y - dy, s["glyph"], r * 0.62, "#6e6e6e" if marks else "#969696")
            mr = r * 0.42
            if cmds["double"]:
                mark(x - r * 0.6, y + r * 0.74, mr, False, icon_of(cmds["double"]))
            if cmds["long"]:
                mark(x + r * 0.6, y + r * 0.74, mr, True, icon_of(cmds["long"]))

    def set_status():
        lines = ["Приложение: " + ("подключено (127.0.0.1:%d)" % PORT if st["connected"] else "не подключено, жду…")]
        if st["tab"] == 1 and st["pending"]:
            lines.append("Нажата: %s. Коснитесь на схеме, какая это кнопка." % st["pending"])
        elif st["current"] is None:
            lines.append("Нажмите кнопку на геймпаде или на схеме, и откроются её действия."
                         if st["tab"] == 0 else "Нажмите кнопку на пульте, и откроются её действия.")
        if st["log"]:
            lines.append("Журнал: " + ", ".join(st["log"][-4:]))
        status.config(text="\n".join(lines))

    def refresh():
        for n, t in enumerate(tab_lbl):
            t.config(bg="#464646" if st["tab"] == n else "#1e1e1e")
        draw()
        set_status()

    def clear_panel():
        for w in panel.winfo_children():
            w.destroy()

    def edit(name):
        st["current"] = name
        clear_panel()
        title = ("Кнопка геймпада " if st["tab"] == 0 else "Кнопка пульта ") + name
        tk.Label(panel, text=title, fg="white", bg="#1a1a1a", anchor="w").grid(row=0, column=0, columnspan=3, sticky="we", padx=8, pady=4)
        labels = [NONE] + [p[0] for p in PRESETS] + [CUSTOM]
        for i, (kind, kname) in enumerate(KINDS):
            cmd = cfg.get(name, kind)
            p = preset_by_cmd(cmd)
            var_cb = tk.StringVar(value=p[0] if p else (CUSTOM if cmd else NONE))
            var_en = tk.StringVar(value=cmd)
            tk.Label(panel, text=kname, fg="#bbbbbb", bg="#1a1a1a", anchor="w").grid(row=1 + i * 2, column=0, sticky="w", padx=8)
            cb = ttk.Combobox(panel, textvariable=var_cb, values=labels, state="readonly")
            cb.grid(row=1 + i * 2, column=1, columnspan=2, sticky="we", padx=8, pady=2)
            en = tk.Entry(panel, textvariable=var_en, bg="#2c2c2c", fg="white", insertbackground="white")
            en.grid(row=2 + i * 2, column=0, columnspan=2, sticky="we", padx=8, pady=(0, 4))
            tk.Button(panel, text="Тест", command=lambda v=var_en: v.get().strip() and run_cmd(v.get())).grid(row=2 + i * 2, column=2, padx=8, pady=(0, 4))

            def save(kind=kind, var_en=var_en, var_cb=var_cb):
                cfg.set(name, kind, var_en.get())
                p2 = preset_by_cmd(var_en.get().strip())
                var_cb.set(p2[0] if p2 else (CUSTOM if var_en.get().strip() else NONE))
                draw()

            def picked(_e=None, var_en=var_en, var_cb=var_cb, save=save):
                v = var_cb.get()
                if v == NONE:
                    var_en.set("")
                elif v != CUSTOM:
                    for p3 in PRESETS:
                        if p3[0] == v:
                            var_en.set(p3[2])
                save()

            cb.bind("<<ComboboxSelected>>", picked)
            en.bind("<Return>", lambda _e, s=save: s())
            en.bind("<FocusOut>", lambda _e, s=save: s())
            en.bind("<KeyRelease>", lambda _e, s=save: root.after(600, s))
        row = 7
        if st["tab"] == 1:
            def unbind():
                for k in [k for k, v in ui.slots.items() if v == name]:
                    del ui.slots[k]
                ui.save()
                close()
            tk.Button(panel, text="Отвязать от схемы", command=unbind).grid(row=row, column=0, columnspan=2, sticky="we", padx=8, pady=4)
        tk.Button(panel, text="Закрыть", command=lambda: close()).grid(row=row, column=2, padx=8, pady=4)
        panel.columnconfigure(1, weight=1)
        refresh()

    def close():
        st["current"] = None
        clear_panel()
        refresh()

    def on_click(e):
        sc, ox, oy = geom()
        fx, fy = (e.x - ox) / sc, (e.y - oy) / sc
        for s in slots():
            r = s["r"] * 1.15
            if (fx - s["x"]) ** 2 + (fy - s["y"]) ** 2 > r * r:
                continue
            if st["tab"] == 1:
                if st["pending"]:
                    ui.slots[s["id"]] = st["pending"]
                    ui.save()
                    nm, st["pending"] = st["pending"], None
                    edit(nm)
                elif s["name"]:
                    edit(s["name"])
                else:
                    st["current"] = None
                    clear_panel()
                    status.config(text="Эта кнопка ещё не привязана: нажмите её на пульте.")
                    return
            else:
                st["pending"] = None
                edit(s["name"])
            return

    def switch(n):
        st["tab"], st["current"], st["pending"] = n, None, None
        clear_panel()
        refresh()

    for n, t in enumerate(tab_lbl):
        t.bind("<Button-1>", lambda _e, n=n: switch(n))
    cv.bind("<Button-1>", on_click)
    cv.bind("<Configure>", draw)

    def pump():
        try:
            while True:
                name, kind = events.get_nowait()
                st["log"].append(name + " " + kind)
                if st["run"].get():
                    c = cfg.get(name, kind)
                    if c:
                        run_cmd(c)
                if name.startswith("REMOTE_"):
                    if st["tab"] != 1:
                        st["tab"] = 1
                    if name in ui.slots.values() or any(cfg.get(name, k) for k, _ in KINDS):
                        st["pending"] = None
                        edit(name)
                    else:
                        st["pending"], st["current"] = name, None
                        clear_panel()
                else:
                    if st["tab"] != 0:
                        st["tab"] = 0
                    if name not in pad_names() and name not in ui.extras and len(ui.extras) < 18:
                        ui.extras.append(name)
                        ui.save()
                    st["pending"] = None
                    edit(name)
                refresh()
        except queue.Empty:
            pass
        st["log"] = st["log"][-8:]
        root.after(150, pump)

    def on_state(ok):
        st["connected"] = ok

    Bridge(lambda n, k: events.put((n, k)), on_state).start()

    def tick():
        set_status()
        root.after(1000, tick)

    refresh()
    pump()
    tick()
    root.mainloop()


if __name__ == "__main__":
    if "--daemon" in sys.argv:
        daemon()
    else:
        gui()
