package com.ccc.cam;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Tiny web server so another phone on the same Wi-Fi can watch the answers and trigger a capture.
 * Same three routes as ../server.py: GET / (page), GET /events (live updates), POST /capture.
 * ponytail: hand-rolled on ServerSocket, no auth, no keepalive pings. Dead viewers are only
 * dropped on the next update. Swap in NanoHTTPD if this ever needs more than three routes.
 */
class WebServer {
    private static final String PAGE = """
            <!doctype html><meta charset=utf-8>
            <meta name=viewport content="width=device-width,initial-scale=1">
            <title>Camera AI</title>
            <style>
            body{font:18px/1.5 -apple-system,sans-serif;margin:0;padding:16px;background:#111;color:#eee}
            button{width:100%;padding:16px;font-size:18px;border:0;border-radius:12px;background:#2d6cdf;color:#fff}
            #out{white-space:pre-wrap;margin-top:16px}
            .status{color:#999}.error{color:#f66}
            </style>
            <button onclick="fetch('/capture',{method:'POST'})">Capture</button>
            <div id=out class=status>Connecting...</div>
            <script>
            const out = document.getElementById('out');
            const es = new EventSource('/events');
            es.onmessage = e => { const m = JSON.parse(e.data); out.textContent = m.text; out.className = m.type; };
            es.onerror = () => { out.textContent = 'Disconnected, retrying...'; out.className = 'error'; };
            </script>
            """;

    private final Runnable onCapture;
    private final List<OutputStream> viewers = new CopyOnWriteArrayList<>();
    private volatile String last = event("status", "Waiting for first capture.");
    private ServerSocket server;

    WebServer(Runnable onCapture) {
        this.onCapture = onCapture;
    }

    void start(int port) throws IOException {
        server = new ServerSocket(port);
        new Thread(() -> {
            while (true) {
                try {
                    Socket s = server.accept();
                    new Thread(() -> handle(s)).start();
                } catch (IOException closed) {
                    return;
                }
            }
        }).start();
    }

    void stop() {
        try {
            if (server != null) server.close();
        } catch (IOException ignored) {
        }
    }

    /** type is "status", "result" or "error"; it becomes the CSS class on the page. */
    synchronized void broadcast(String type, String text) {
        last = event(type, text);
        for (OutputStream v : viewers) {
            try {
                v.write(last.getBytes(StandardCharsets.UTF_8));
                v.flush();
            } catch (IOException gone) {
                viewers.remove(v);
            }
        }
    }

    private static String event(String type, String text) {
        try {
            // JSONObject escapes newlines, so the event stays on one "data:" line.
            return "data: " + new JSONObject().put("type", type).put("text", text) + "\n\n";
        } catch (Exception e) {
            return "data: {}\n\n";
        }
    }

    private void handle(Socket s) {
        try {
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream()));
            String request = in.readLine();
            if (request == null) {
                s.close();
                return;
            }
            for (String h; (h = in.readLine()) != null && !h.isEmpty(); ) ;  // skip headers
            OutputStream out = s.getOutputStream();
            if (request.startsWith("GET /events")) {
                synchronized (this) {  // so a broadcast can't interleave with the first event
                    out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n"
                            + "Cache-Control: no-cache\r\n\r\n" + last).getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    viewers.add(out);
                }
                return;  // socket stays open for later broadcasts
            }
            if (request.startsWith("POST /capture")) {
                onCapture.run();
                respond(out, "202 Accepted", "");
            } else if (request.startsWith("GET / ")) {
                respond(out, "200 OK", PAGE);
            } else {
                respond(out, "404 Not Found", "");
            }
            s.close();
        } catch (IOException ignored) {
        }
    }

    private static void respond(OutputStream out, String status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        out.write(("HTTP/1.1 " + status + "\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: "
                + bytes.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(bytes);
        out.flush();
    }
}
