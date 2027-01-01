#!/usr/bin/env python3
"""Camera -> OpenRouter -> phone.

Run on the Mac, open http://<mac-ip>:8000 on the phone (same Wi-Fi).
Trigger a capture with the button on the page or: curl -X POST http://<mac-ip>:8000/capture
"""
import atexit, base64, ctypes, glob, json, os, queue, shutil, subprocess, tempfile, threading, time, urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HERE = os.path.dirname(os.path.abspath(__file__))

# Minimal .env loader so the API key stays out of shell history.
env_path = os.path.join(HERE, ".env")
if os.path.exists(env_path):
    for line in open(env_path):
        line = line.strip()
        if line and not line.startswith("#") and "=" in line:
            k, v = line.split("=", 1)
            os.environ.setdefault(k.strip(), v.strip().strip("\"'"))

PORT = int(os.environ.get("PORT", "8000"))
MODEL = os.environ.get("OPENROUTER_MODEL", "openai/gpt-4o-mini")
PROMPT = os.environ.get("PROMPT", "Describe what you see in this image.")
# Every captured photo is kept here, named by date and time.
SAVE_DIR = os.path.expanduser(os.environ.get("SAVE_DIR", os.path.join(HERE, "captures")))

clients = []  # one queue per connected phone
clients_lock = threading.Lock()
last = {"type": "status", "text": "Waiting for first capture."}
busy = threading.Lock()


def push(message):
    with clients_lock:
        for q in clients:
            q.put(message)


def broadcast(kind, text):
    global last
    last = {"type": kind, "text": text}  # remembered for phones that connect later
    push(last)


# The camera runs continuously: imagesnap's time-lapse mode drops numbered JPEGs into
# FRAME_DIR. The page shows them as a live view and a capture just takes the newest one.
STREAM_FPS = float(os.environ.get("STREAM_FPS", "5"))
FRAME_DIR = tempfile.mkdtemp(prefix="ccc_frames_")


def frame_files():
    # imagesnap names them snapshot-00001.jpg, ...; sort by (length, name) so 100000 follows 99999.
    return sorted(glob.glob(os.path.join(FRAME_DIR, "*.jpg")), key=lambda p: (len(p), p))


def latest_frame():
    """Newest finished frame, or None if the camera isn't delivering."""
    files = frame_files()
    if len(files) < 2:
        return None
    path = files[-2]  # the very newest file may still be mid-write
    try:
        # A stale frame means imagesnap died or lost the camera: better no image than an old one.
        if time.time() - os.path.getmtime(path) > 3:
            return None
        with open(path, "rb") as f:
            return f.read()
    except OSError:
        return None


def start_camera_stream():
    # -w 1: let the camera warm up for a second so the first frames aren't dark.
    cmd = ["imagesnap", "-q", "-w", "1", "-t", "%.2f" % (1 / STREAM_FPS)]
    if os.environ.get("CAMERA"):  # name from `imagesnap -l`; unset = system default camera
        cmd += ["-d", os.environ["CAMERA"]]
    proc = subprocess.Popen(cmd, cwd=FRAME_DIR)
    atexit.register(shutil.rmtree, FRAME_DIR, True)
    atexit.register(proc.terminate)

    def prune():  # keep only the last few frames, or the folder grows by ~1 GB an hour
        while True:
            for path in frame_files()[:-3]:
                try:
                    os.remove(path)
                except OSError:
                    pass
            time.sleep(1)
    threading.Thread(target=prune, daemon=True).start()


def take_photo():
    frame = latest_frame()
    if frame is None:
        raise RuntimeError("No camera frame. Check the camera is plugged in and this terminal has camera access.")
    return frame


def ask_model(jpeg):
    key = os.environ.get("OPENROUTER_API_KEY")
    if not key:
        raise RuntimeError("OPENROUTER_API_KEY is not set (put it in .env)")
    body = {
        "model": MODEL,
        "messages": [{"role": "user", "content": [
            {"type": "text", "text": PROMPT},
            {"type": "image_url", "image_url": {
                "url": "data:image/jpeg;base64," + base64.b64encode(jpeg).decode()}},
        ]}],
    }
    req = urllib.request.Request(
        "https://openrouter.ai/api/v1/chat/completions",
        data=json.dumps(body).encode(),
        headers={"Authorization": "Bearer " + key, "Content-Type": "application/json"},
    )
    with urllib.request.urlopen(req, timeout=120) as r:
        return json.load(r)["choices"][0]["message"]["content"]


def capture_and_process():
    if not busy.acquire(blocking=False):
        return  # a capture is already running
    try:
        broadcast("status", "Taking photo...")
        jpeg = take_photo()
        os.makedirs(SAVE_DIR, exist_ok=True)
        with open(os.path.join(SAVE_DIR, time.strftime("%Y%m%d-%H%M%S.jpg")), "wb") as f:
            f.write(jpeg)
        broadcast("status", "Asking %s..." % MODEL)
        broadcast("result", ask_model(jpeg))
    except urllib.error.HTTPError as e:
        broadcast("error", "OpenRouter %s: %s" % (e.code, e.read().decode(errors="replace")[:500]))
    except Exception as e:
        broadcast("error", "%s: %s" % (type(e).__name__, e))
    finally:
        busy.release()


def watch_middle_button():
    # ponytail: polls the global button state via CoreGraphics instead of an event tap:
    # no pyobjc, no Accessibility permission. A press shorter than the 30 ms poll can be
    # missed; switch to a CGEventTap if that ever happens.
    cg = ctypes.CDLL("/System/Library/Frameworks/CoreGraphics.framework/CoreGraphics")
    cg.CGEventSourceButtonState.restype = ctypes.c_bool
    cg.CGEventSourceButtonState.argtypes = [ctypes.c_int32, ctypes.c_uint32]
    was_down = False
    while True:
        down = cg.CGEventSourceButtonState(1, 2)  # 1 = hardware state, 2 = middle button
        if down and not was_down:
            threading.Thread(target=capture_and_process, daemon=True).start()
        was_down = down
        time.sleep(0.03)


PAGE = """<!doctype html><meta charset=utf-8>
<meta name=viewport content="width=device-width,initial-scale=1">
<title>Camera AI</title>
<style>
body{font:18px/1.5 -apple-system,sans-serif;margin:0;padding:16px;background:#111;color:#eee}
button{width:100%;padding:16px;font-size:18px;border:0;border-radius:12px;background:#2d6cdf;color:#fff}
#out{white-space:pre-wrap;margin-top:16px}
#cam{width:100%;border-radius:12px;margin-bottom:16px;background:#222;min-height:120px}
.status{color:#999}.error{color:#f66}
</style>
<img id=cam alt="Live camera view">
<button onclick="fetch('/capture',{method:'POST'})">Capture</button>
<div id=out class=status>Connecting...</div>
<script>
const out = document.getElementById('out');
const es = new EventSource('/events');  // auto-reconnects on its own
es.onmessage = e => {
  const m = JSON.parse(e.data);
  if (m.type === 'scroll') { window.scrollBy(0, m.dy); return; }  // Mac mouse wheel, relayed
  out.textContent = m.text; out.className = m.type;
};
es.onerror = () => { out.textContent = 'Disconnected, retrying...'; out.className = 'error'; };
// Live view: fetch the next frame only after the previous one arrived, so a slow phone never queues up.
const cam = document.getElementById('cam');
const next = wait => setTimeout(() => { cam.src = '/frame.jpg?' + Date.now(); }, wait);
cam.onload = () => next(FRAME_MS);
cam.onerror = () => next(1000);  // no frame yet (camera starting or unavailable)
next(0);
</script>"""


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path == "/":
            data = PAGE.replace("FRAME_MS", str(int(1000 / STREAM_FPS))).encode()
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
        elif self.path.startswith("/frame.jpg"):
            data = latest_frame()
            if data is None:
                self.send_error(503, "No camera frame")
                return
            self.send_response(200)
            self.send_header("Content-Type", "image/jpeg")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
        elif self.path == "/events":
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Cache-Control", "no-cache")
            self.end_headers()
            q = queue.Queue()
            q.put(last)  # a phone that connects late still sees the latest answer
            with clients_lock:
                clients.append(q)
            try:
                while True:
                    try:
                        self.wfile.write(("data: %s\n\n" % json.dumps(q.get(timeout=15))).encode())
                    except queue.Empty:
                        self.wfile.write(b": keepalive\n\n")
                    self.wfile.flush()
            except (BrokenPipeError, ConnectionResetError):
                pass
            finally:
                with clients_lock:
                    clients.remove(q)
        else:
            self.send_error(404)

    def do_POST(self):
        if self.path == "/capture":
            threading.Thread(target=capture_and_process, daemon=True).start()
            self.send_response(202)
            self.send_header("Content-Length", "0")
            self.end_headers()
        elif self.path.startswith("/scroll?dy="):
            # Sent by the Swift helper when the Mac's mouse wheel turns: scroll every open page.
            try:
                dy = max(-2000, min(2000, int(self.path.split("=", 1)[1])))
            except ValueError:
                self.send_error(400)
                return
            push({"type": "scroll", "dy": dy})
            self.send_response(204)
            self.end_headers()
        else:
            self.send_error(404)

    def log_message(self, *a):
        pass


if __name__ == "__main__":
    # Ask for the Wi-Fi (en0) address directly: with a VPN up, the usual
    # "connect a UDP socket and read its address" trick returns the tunnel address.
    ip = subprocess.run(["ipconfig", "getifaddr", "en0"],
                        capture_output=True, text=True).stdout.strip() or "localhost"
    threading.Thread(target=watch_middle_button, daemon=True).start()
    try:
        start_camera_stream()
    except FileNotFoundError:
        raise SystemExit("imagesnap not found. Install it: brew install imagesnap")
    # Swift helper for inputs Python can't see: the mouse wheel (scrolls the phone page) and,
    # only with HEADPHONES=1 in .env, the headphone play/pause button (triggers a capture).
    try:
        helper = subprocess.Popen(["swift", os.path.join(HERE, "headphone_trigger.swift")],
                                  env=dict(os.environ, PORT=str(PORT)))
        atexit.register(helper.terminate)
    except FileNotFoundError:
        print("swift not found: mouse-wheel scrolling and headphone trigger disabled")
    print("Open on your phone: http://%s:%d" % (ip, PORT))
    ThreadingHTTPServer(("0.0.0.0", PORT), Handler).serve_forever()
