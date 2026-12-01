#!/usr/bin/env python3
# CC GUI Tweaks: локальный источник данных для модуля Spotify (Linux).
# Трек и позицию берёт из MPRIS2 (D-Bus, сессия org.mpris.MediaPlayer2.spotify) через gdbus/dbus-send,
# громкость — из PulseAudio/PipeWire-pulse через pactl (sink-input с application.name=Spotify).
#   GET  /now              -> JSON с треком и громкостью
#   GET  /cover?k=<key>    -> обложка
#   POST /cmd?c=toggle|next|prev
#   POST /seek?ms=<позиция>   -> перемотка (абсолютная, пересчитывается в Seek относительно текущей позиции)
#   POST /vol?v=0..100     -> громкость Spotify в микшере (заодно снимает «без звука»)
#   POST /mute?m=0|1
#   POST /quit             -> выход (модуль выключили)
# Слушает только localhost. Второй экземпляр сразу выходит (порт занят). Без запросов дольше IDLE_EXIT с — выходит сам.
import base64
import json
import re
import subprocess
import sys
import threading
import time
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlparse, parse_qs

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 43117
IDLE_EXIT = 90
VERSION = 3
BUS_NAME = "org.mpris.MediaPlayer2.spotify"
OBJ_PATH = "/org/mpris/MediaPlayer2"
LOG_FILE = Path(__file__).with_name("helper.log")

_last_request = time.monotonic()
_cover = {"key": None, "bytes": None, "type": "image/jpeg"}
_quit = threading.Event()


def log(msg):
    try:
        if LOG_FILE.exists() and LOG_FILE.stat().st_size > 256 * 1024:
            LOG_FILE.unlink()
        with LOG_FILE.open("a", encoding="utf-8") as f:
            f.write(time.strftime("%Y-%m-%d %H:%M:%S ") + msg + "\n")
    except OSError:
        pass


def run(args, timeout=3):
    try:
        return subprocess.run(args, capture_output=True, text=True, timeout=timeout)
    except (OSError, subprocess.SubprocessError) as e:
        log("subprocess " + " ".join(args) + ": " + str(e))
        return None


def dbus_call(method, signature="", *args, timeout=3):
    """gdbus call --session --dest ... --object-path ... --method ...; парсит один variant-результат."""
    cmd = ["gdbus", "call", "--session", "--dest", BUS_NAME, "--object-path", OBJ_PATH,
           "--method", method]
    cmd.extend(str(a) for a in args)
    r = run(cmd, timeout=timeout)
    if r is None or r.returncode != 0:
        return None
    return r.stdout.strip()


def dbus_get(iface, prop):
    r = run(["gdbus", "call", "--session", "--dest", BUS_NAME, "--object-path", OBJ_PATH,
             "--method", "org.freedesktop.DBus.Properties.Get", iface, prop])
    if r is None or r.returncode != 0:
        return None
    return r.stdout.strip()


def has_spotify_session():
    r = run(["gdbus", "call", "--session", "--dest", "org.freedesktop.DBus", "--object-path", "/org/freedesktop/DBus",
             "--method", "org.freedesktop.DBus.ListNames"], timeout=2)
    return bool(r and r.returncode == 0 and BUS_NAME in r.stdout)


_STR = re.compile(r"'((?:[^'\\]|\\.)*)'")
_NUM = re.compile(r"[-+]?\d+(?:\.\d+)?")


def _unescape(s):
    return s.replace("\\'", "'").replace("\\\\", "\\")


def parse_metadata(raw):
    """Грубый парсер вывода gdbus для a{sv} Metadata — без полноценного D-Bus биндинга."""
    if not raw:
        return {}
    out = {}
    m = re.search(r"'mpris:trackid':\s*<[^>]*'([^']*)'", raw)
    if m:
        out["trackid"] = m.group(1)
    m = re.search(r"'xesam:title':\s*<'((?:[^'\\]|\\.)*)'>", raw)
    if m:
        out["title"] = _unescape(m.group(1))
    m = re.search(r"'xesam:album':\s*<'((?:[^'\\]|\\.)*)'>", raw)
    if m:
        out["album"] = _unescape(m.group(1))
    m = re.search(r"'xesam:artist':\s*<\s*\[\s*'((?:[^'\\]|\\.)*)'", raw)
    if m:
        out["artist"] = _unescape(m.group(1))
    m = re.search(r"'mpris:length':\s*<(?:uint64|int64)?\s*([0-9]+)", raw)
    if m:
        out["length_us"] = int(m.group(1))
    m = re.search(r"'mpris:artUrl':\s*<'((?:[^'\\]|\\.)*)'>", raw)
    if m:
        out["artUrl"] = _unescape(m.group(1))
    return out


def get_playback_status():
    raw = dbus_get("org.mpris.MediaPlayer2.Player", "PlaybackStatus")
    if not raw:
        return None
    m = _STR.search(raw)
    return m.group(1) if m else None


def get_position_us():
    raw = dbus_get("org.mpris.MediaPlayer2.Player", "Position")
    if not raw:
        return None
    m = _NUM.search(raw)
    return int(float(m.group(0))) if m else None


def get_volume_mpris():
    """0..1 или None, если плеер не отдаёт MPRIS Volume (обычно так и есть у Spotify — громкость берём из pactl)."""
    raw = dbus_get("org.mpris.MediaPlayer2.Player", "Volume")
    if not raw:
        return None
    m = _NUM.search(raw)
    return float(m.group(0)) if m else None


def fetch_cover(url, key):
    if _cover["key"] == key:
        return
    _cover.update(key=key, bytes=None, type="image/jpeg")
    if not url:
        return
    try:
        if url.startswith("file://"):
            path = urllib.request.url2pathname(urlparse(url).path)
            data = Path(path).read_bytes()
        else:
            with urllib.request.urlopen(url, timeout=3) as r:
                data = r.read()
                ctype = r.headers.get("Content-Type")
                if ctype:
                    _cover["type"] = ctype
        _cover["bytes"] = data
        if len(data) > 3 and data[0:2] == b"\x89P":
            _cover["type"] = "image/png"
    except Exception as e:
        log("cover: " + str(e))


def get_volume():
    r = run(["pactl", "list", "sink-inputs"])
    if r is None or r.returncode != 0:
        return {"vol": -1, "muted": False}
    blocks = r.stdout.split("Sink Input #")
    for b in blocks:
        if "application.name = \"Spotify\"" not in b:
            continue
        mv = re.search(r"Volume:.*?(\d+)%", b)
        mm = re.search(r"Mute:\s*(yes|no)", b)
        if mv:
            return {"vol": int(mv.group(1)), "muted": mm is not None and mm.group(1) == "yes"}
    return {"vol": -1, "muted": False}


def spotify_sink_input_ids():
    r = run(["pactl", "list", "sink-inputs"])
    if r is None or r.returncode != 0:
        return []
    ids = []
    cur = None
    for line in r.stdout.splitlines():
        m = re.match(r"Sink Input #(\d+)", line)
        if m:
            cur = m.group(1)
        elif "application.name = \"Spotify\"" in line and cur is not None:
            ids.append(cur)
    return ids


def set_volume(level_pct):
    ids = spotify_sink_input_ids()
    ok = False
    for i in ids:
        r = run(["pactl", "set-sink-input-volume", i, f"{level_pct}%"])
        if r is not None and r.returncode == 0:
            ok = True
        run(["pactl", "set-sink-input-mute", i, "0"])
    return ok


def set_mute(mute):
    ids = spotify_sink_input_ids()
    ok = False
    for i in ids:
        r = run(["pactl", "set-sink-input-mute", i, "1" if mute else "0"])
        if r is not None and r.returncode == 0:
            ok = True
    return ok


def get_now():
    if not has_spotify_session():
        return {"v": VERSION, "ok": True, "active": False}
    raw = dbus_get("org.mpris.MediaPlayer2.Player", "Metadata")
    meta = parse_metadata(raw)
    if not meta.get("title"):
        return {"v": VERSION, "ok": True, "active": False}
    status = get_playback_status() or "Stopped"
    pos_us = get_position_us() or 0
    dur_us = meta.get("length_us", 0)
    key = base64.urlsafe_b64encode(
        f"{meta.get('title','')}|{meta.get('artist','')}|{meta.get('album','')}".encode("utf-8")
    ).decode("ascii").rstrip("=")
    fetch_cover(meta.get("artUrl"), key)
    vol = get_volume()
    now_ms = int(time.time() * 1000)
    return {
        "v": VERSION,
        "ok": True,
        "active": True,
        "title": meta.get("title", ""),
        "artist": meta.get("artist", ""),
        "album": meta.get("album", ""),
        "status": status,
        "pos": round(pos_us / 1_000_000, 3),
        "dur": round(dur_us / 1_000_000, 3),
        "at": now_ms,
        "now": now_ms,
        "cover": key if _cover["bytes"] else None,
        "vol": vol["vol"],
        "muted": vol["muted"],
    }


def invoke_cmd(c):
    method = {"toggle": "PlayPause", "next": "Next", "prev": "Previous"}.get(c)
    if not method:
        return False
    r = run(["gdbus", "call", "--session", "--dest", BUS_NAME, "--object-path", OBJ_PATH,
             "--method", f"org.mpris.MediaPlayer2.Player.{method}"])
    return bool(r and r.returncode == 0)


def seek_to(ms):
    raw = dbus_get("org.mpris.MediaPlayer2.Player", "Metadata")
    meta = parse_metadata(raw)
    trackid = meta.get("trackid")
    if not trackid:
        return False
    r = run(["gdbus", "call", "--session", "--dest", BUS_NAME, "--object-path", OBJ_PATH,
             "--method", "org.mpris.MediaPlayer2.Player.SetPosition",
             f"objpath:{trackid}", str(int(ms) * 1000)])
    return bool(r and r.returncode == 0)


# Страницу CC GUI JCEF открывает через loadHTML (file://, origin "null"). Чужим сайтам не отвечаем.
def allowed_origin(origin):
    return (not origin or origin == "null" or origin.startswith("file://")
            or origin == "https://cc-gui-webview.local")


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        pass

    def _origin(self):
        return self.headers.get("Origin")

    def _send(self, code, body=b"", ctype=None):
        self.send_response(code)
        origin = self._origin()
        if origin and allowed_origin(origin):
            self.send_header("Access-Control-Allow-Origin", origin)
        self.send_header("Access-Control-Allow-Private-Network", "true")
        self.send_header("Cache-Control", "no-store")
        if ctype:
            self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if body:
            self.wfile.write(body)

    def _json(self, obj, code=200):
        self._send(code, json.dumps(obj).encode("utf-8"), "application/json; charset=utf-8")

    def _touch(self):
        global _last_request
        _last_request = time.monotonic()

    def do_OPTIONS(self):
        self._touch()
        self.send_response(204)
        self.send_header("Access-Control-Allow-Methods", "GET, POST")
        origin = self._origin()
        if origin and allowed_origin(origin):
            self.send_header("Access-Control-Allow-Origin", origin)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def _dispatch(self, post):
        self._touch()
        origin = self._origin()
        if origin and not allowed_origin(origin):
            self._send(403)
            return
        url = urlparse(self.path)
        qs = parse_qs(url.query)
        path = url.path
        try:
            if path == "/now" and not post:
                try:
                    self._json(get_now())
                except Exception as e:
                    self._json({"v": VERSION, "ok": False, "error": str(e)})
            elif path == "/cover" and not post:
                k = qs.get("k", [None])[0]
                if _cover["bytes"] and k == _cover["key"]:
                    self._send(200, _cover["bytes"], _cover["type"])
                else:
                    self._send(404)
            elif path == "/cmd" and post:
                try:
                    self._json({"ok": invoke_cmd(qs.get("c", [""])[0])})
                except Exception as e:
                    self._json({"ok": False, "error": str(e)})
            elif path == "/seek" and post:
                ms_s = qs.get("ms", [None])[0]
                if ms_s is None or not ms_s.isdigit():
                    self._send(400)
                    return
                try:
                    self._json({"ok": seek_to(int(ms_s))})
                except Exception as e:
                    self._json({"ok": False, "error": str(e)})
            elif path == "/vol" and post:
                v_s = qs.get("v", [None])[0]
                if v_s is None or not v_s.lstrip("-").isdigit():
                    self._send(400)
                    return
                v = max(0, min(100, int(v_s)))
                try:
                    self._json({"ok": set_volume(v)})
                except Exception as e:
                    self._json({"ok": False, "error": str(e)})
            elif path == "/mute" and post:
                try:
                    self._json({"ok": set_mute(qs.get("m", ["0"])[0] == "1")})
                except Exception as e:
                    self._json({"ok": False, "error": str(e)})
            elif path == "/quit" and post:
                self._json({"ok": True})
                log("выход по команде")
                _quit.set()
            else:
                self._send(404)
        except (BrokenPipeError, ConnectionResetError):
            pass
        except Exception as e:
            log("запрос: " + str(e))
            try:
                self._send(500)
            except Exception:
                pass

    def do_GET(self):
        self._dispatch(False)

    def do_POST(self):
        self._dispatch(True)


def idle_watchdog(server):
    while not _quit.is_set():
        time.sleep(5)
        if time.monotonic() - _last_request > IDLE_EXIT:
            log(f"нет запросов {IDLE_EXIT} с — выход")
            _quit.set()
            break
    server.shutdown()


def main():
    try:
        server = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
    except OSError as e:
        log(f"порт {PORT} занят — уже запущен? {e}")
        return
    log(f"старт v{VERSION}, pid {__import__('os').getpid()}, порт {PORT}")
    threading.Thread(target=idle_watchdog, args=(server,), daemon=True).start()
    try:
        server.serve_forever(poll_interval=0.5)
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
