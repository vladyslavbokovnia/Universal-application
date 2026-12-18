#!/usr/bin/env python3
"""Bridge original omalauncher AgentLink sessions to the Universal application Voice runtime."""
import base64
import os
import signal
import socket
import subprocess
import shutil
import threading
import time
import sys

HOST = "127.0.0.1"
PORT = int(os.environ.get("VOICE_RELAY_PORT", "8767"))
MAX_RECONNECT_WAIT = int(os.environ.get("VOICE_RELAY_WAIT", "600"))
TOKEN = os.environ.get("VOICE_RELAY_TOKEN", "").strip()
VOICE_AGENTS = (
    "claude", "codex", "grok", "opencode", "copilot", "kimi", "cursor-agent", "omp", "qwen", "mcode", "kiro-cli", "kilo", "devin", "commandcode", "agy", "hermes", "pi"
)

def log(message):
    print("voice-relay: " + message, flush=True)

class Relay:
    def __init__(self, sock):
        self.sock = sock
        self.lock = threading.Lock()
        self.proc = None

    def send(self, kind, data=b""):
        try:
            with self.lock:
                self.sock.sendall(kind.encode() + b" " + data.rstrip(b"\r\n") + b"\n")
        except OSError:
            pass

    def kill(self):
        proc, self.proc = self.proc, None
        if proc is None or proc.poll() is not None:
            return
        try:
            os.killpg(proc.pid, signal.SIGTERM)
        except OSError:
            return
        def hard_stop():
            time.sleep(2)
            if proc.poll() is None:
                try: os.killpg(proc.pid, signal.SIGKILL)
                except OSError: pass
        threading.Thread(target=hard_stop, daemon=True).start()

    def pump(self, stream, kind):
        for line in iter(stream.readline, b""):
            self.send(kind, line)

    def execute(self, command):
        self.kill()
        try:
            proc = subprocess.Popen(
                ["/bin/sh", "-c", command],
                stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                start_new_session=True
            )
        except OSError as error:
            self.send("E", str(error).encode())
            self.send("X", b"127")
            return
        self.proc = proc
        log("agent started: " + command[:80].replace("\n", " "))
        pumps = [
            threading.Thread(target=self.pump, args=(proc.stdout, "O"), daemon=True),
            threading.Thread(target=self.pump, args=(proc.stderr, "E"), daemon=True)
        ]
        for thread in pumps: thread.start()
        def wait():
            code = proc.wait()
            for thread in pumps: thread.join(timeout=2)
            if self.proc is proc:
                self.proc = None
                self.send("X", str(code).encode())
                log("agent exited: " + str(code))
        threading.Thread(target=wait, daemon=True).start()

    def serve(self):
        for raw in self.sock.makefile("rb"):
            line = raw.rstrip(b"\r\n")
            if line.startswith(b"EXEC "):
                try: self.execute(base64.b64decode(line[5:]).decode("utf-8"))
                except Exception as error: self.send("E", ("bad EXEC: " + str(error)).encode())
            elif line.startswith(b"FILE "):
                try:
                    _, raw_name, encoded = line.split(b" ", 2)
                    name = os.path.basename(raw_name.decode("ascii"))
                    if not name.startswith("picture-") or not name.endswith(".jpg"):
                        raise ValueError("invalid attachment name")
                    data = base64.b64decode(encoded, validate=True)
                    if len(data) > 2 * 1024 * 1024:
                        raise ValueError("attachment exceeds 2 MB")
                    folder = os.path.join(os.path.expanduser("~"), ".cache", "omalauncher", "voice-images")
                    os.makedirs(folder, exist_ok=True)
                    path = os.path.join(folder, name)
                    with open(path, "wb") as image_file:
                        image_file.write(data)
                    images = sorted(
                        (os.path.join(folder, item) for item in os.listdir(folder) if item.endswith(".jpg")),
                        key=os.path.getmtime
                    )
                    for old in images[:-30]:
                        try: os.remove(old)
                        except OSError: pass
                    self.send("F", path.encode("utf-8"))
                    log("saved image attachment: " + name)
                except Exception as error:
                    self.send("E", ("bad FILE: " + str(error)).encode())
            elif line.startswith(b"P "):
                name = line[2:].decode("utf-8", "replace").strip()
                if name in VOICE_AGENTS:
                    preferred_file = os.path.join(os.path.expanduser("~"), ".config", "omalauncher", "agent")
                    os.makedirs(os.path.dirname(preferred_file), exist_ok=True)
                    with open(preferred_file, "w", encoding="utf-8") as handle:
                        handle.write(name)
                    self.send("A", name.encode("utf-8"))
            elif line.startswith(b"I "):
                proc = self.proc
                if proc and proc.stdin:
                    try:
                        proc.stdin.write(line[2:] + b"\n")
                        proc.stdin.flush()
                    except (OSError, ValueError): pass
            elif line == b"KILL":
                self.kill()
        self.kill()

def main():
    os.chdir(os.path.expanduser("~"))
    if not TOKEN:
        log("set VOICE_RELAY_TOKEN to the token shown by the Android module")
        sys.exit(2)
    signal.signal(signal.SIGPIPE, signal.SIG_IGN)
    log("connecting to Android on %s:%d" % (HOST, PORT))
    unavailable_since = time.monotonic()
    while True:
        try:
            sock = socket.create_connection((HOST, PORT), timeout=3)
            sock.settimeout(None)
            relay = Relay(sock)
            relay.send("HELLO", TOKEN.encode())
            home = os.path.expanduser("~")
            preferred_file = os.path.join(home, ".config", "omalauncher", "agent")
            try:
                preferred_agent = open(preferred_file, "r", encoding="utf-8").read().strip()
            except OSError:
                preferred_agent = ""
            shims = os.path.join(home, ".local", "share", "mise", "shims")
            if preferred_agent in VOICE_AGENTS:
                # AgentStore only writes this preference when the user chooses an installed agent.
                relay.send("A", preferred_agent.encode("utf-8"))
            else:
                for candidate in VOICE_AGENTS:
                    shim = os.path.join(shims, candidate)
                    if os.path.lexists(shim) or shutil.which(candidate):
                        relay.send("A", candidate.encode("utf-8"))
                        break
            log("connected")
            try:
                relay.serve()
            except OSError:
                pass
            log("connection lost")
            sock.close()
            unavailable_since = time.monotonic()
        except KeyboardInterrupt:
            break
        except OSError as error:
            if time.monotonic() - unavailable_since >= MAX_RECONNECT_WAIT:
                log("Android Voice host unavailable for %d seconds; exiting." % MAX_RECONNECT_WAIT)
                break
            time.sleep(2)

if __name__ == "__main__":
    main()
