package com.ccc.cam;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.hardware.usb.UsbDevice;
import android.os.Bundle;
import android.util.Base64;
import android.view.SurfaceHolder;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.herohan.uvcapp.CameraHelper;
import com.herohan.uvcapp.ICameraHelper;
import com.herohan.uvcapp.ImageCapture;
import com.serenegiant.usb.Size;
import com.serenegiant.widget.AspectRatioSurfaceView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;

/** USB webcam -> OpenRouter -> text on screen. Same flow as ../server.py, on the phone. */
public class MainActivity extends Activity {
    private ICameraHelper camera;
    private AspectRatioSurfaceView preview;
    private Button button;
    private TextView out;
    private TextView address;
    private static final int PORT = 8000;
    // Lets another phone on the same Wi-Fi watch the answers and trigger a capture.
    private final WebServer web = new WebServer(() -> runOnUiThread(() -> {
        if (camera == null || !camera.isCameraOpened()) show("error", "Camera not ready.");
        else if (button.isEnabled()) capture();  // disabled = a capture is already running
    }));

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setFitsSystemWindows(true);
        // Viewers lose the camera if the screen sleeps: onStop releases it.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        preview = new AspectRatioSurfaceView(this);
        preview.setAspectRatio(640, 480);
        preview.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder h) {
                if (camera != null) camera.addSurface(h.getSurface(), false);
            }
            @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int ht) {}
            @Override public void surfaceDestroyed(SurfaceHolder h) {
                if (camera != null) camera.removeSurface(h.getSurface());
            }
        });
        root.addView(preview, new LinearLayout.LayoutParams(-1, -2));

        button = new Button(this);
        button.setText("Capture");
        button.setEnabled(false);
        button.setOnClickListener(v -> capture());
        root.addView(button, new LinearLayout.LayoutParams(-1, -2));

        address = new TextView(this);
        address.setPadding(32, 16, 32, 0);
        address.setTextIsSelectable(true);
        root.addView(address, new LinearLayout.LayoutParams(-1, -2));

        out = new TextView(this);
        out.setTextSize(18);
        out.setTextIsSelectable(true);
        out.setPadding(32, 32, 32, 32);
        out.setText("Plug in the USB camera.");
        ScrollView scroll = new ScrollView(this);
        scroll.addView(out);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);

        try {
            web.start(PORT);
        } catch (Exception e) {
            address.setText("Web page unavailable: " + e);
        }

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 0);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) openCameraHelper();
        else out.setText("Camera permission is required to use a USB camera.");
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        web.stop();
    }

    /** This phone's Wi-Fi/LAN address, or null when it has none. */
    private static String lanAddress() {
        try {
            for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InetAddress a : Collections.list(nic.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) return a.getHostAddress();
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    @Override
    protected void onStart() {
        super.onStart();
        String ip = lanAddress();
        address.setText(ip == null ? "Not on Wi-Fi: other phones can't connect."
                : "Other phones: http://" + ip + ":" + PORT);
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) openCameraHelper();
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (camera != null) {
            camera.release();
            camera = null;
        }
        button.setEnabled(false);
    }

    private void openCameraHelper() {
        if (camera != null) return;
        camera = new CameraHelper();
        camera.setStateCallback(new ICameraHelper.StateCallback() {
            @Override public void onAttach(UsbDevice device) { camera.selectDevice(device); }
            @Override public void onDeviceOpen(UsbDevice device, boolean isFirstOpen) { camera.openCamera(); }
            @Override public void onCameraOpen(UsbDevice device) {
                // The library opens at the camera's largest MJPEG size by default: what we want for text.
                camera.startPreview();
                Size size = camera.getPreviewSize();
                if (size != null) preview.setAspectRatio(size.width, size.height);
                camera.addSurface(preview.getHolder().getSurface(), false);
                runOnUiThread(() -> button.setEnabled(true));
                show("status", "Ready" + (size != null ? " (" + size.width + "x" + size.height + ")." : "."));
            }
            @Override public void onCameraClose(UsbDevice device) {
                if (camera != null) camera.removeSurface(preview.getHolder().getSurface());
                runOnUiThread(() -> button.setEnabled(false));
            }
            @Override public void onDeviceClose(UsbDevice device) {}
            @Override public void onDetach(UsbDevice device) { show("error", "Camera unplugged."); }
            @Override public void onCancel(UsbDevice device) { show("error", "USB permission denied. Replug the camera and allow it."); }
        });
    }

    private void capture() {
        button.setEnabled(false);
        show("status", "Taking photo...");
        File file = new File(getCacheDir(), "capture.jpg");
        file.delete();
        camera.takePicture(new ImageCapture.OutputFileOptions.Builder(file).build(),
                new ImageCapture.OnImageCaptureCallback() {
                    @Override public void onImageSaved(ImageCapture.OutputFileResults results) {
                        show("status", "Asking " + BuildConfig.MODEL + "...");
                        new Thread(() -> {
                            try {
                                show("result", askModel(Files.readAllBytes(file.toPath())));
                            } catch (Exception e) {
                                show("error", "Error: " + e);
                            }
                        }).start();
                    }
                    @Override public void onError(int code, String message, Throwable cause) {
                        show("error", "Capture failed: " + message);
                    }
                });
    }

    /** type: "status" while working, "result" or "error" when a capture has finished. */
    private void show(String type, String text) {
        runOnUiThread(() -> {
            out.setText(text);
            if (!type.equals("status")) button.setEnabled(camera != null && camera.isCameraOpened());
        });
        new Thread(() -> web.broadcast(type, text)).start();  // network I/O must stay off the UI thread
    }

    private static String askModel(byte[] jpeg) throws Exception {
        if (BuildConfig.API_KEY.isEmpty()) throw new IllegalStateException("No API key: set OPENROUTER_API_KEY in .env and rebuild.");
        JSONObject image = new JSONObject().put("type", "image_url").put("image_url", new JSONObject()
                .put("url", "data:image/jpeg;base64," + Base64.encodeToString(jpeg, Base64.NO_WRAP)));
        JSONObject text = new JSONObject().put("type", "text").put("text", BuildConfig.PROMPT);
        JSONObject body = new JSONObject().put("model", BuildConfig.MODEL).put("messages", new JSONArray()
                .put(new JSONObject().put("role", "user").put("content", new JSONArray().put(text).put(image))));

        HttpURLConnection c = (HttpURLConnection) new URL("https://openrouter.ai/api/v1/chat/completions").openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(120000);
        c.setDoOutput(true);
        c.setRequestProperty("Authorization", "Bearer " + BuildConfig.API_KEY);
        c.setRequestProperty("Content-Type", "application/json");
        c.getOutputStream().write(body.toString().getBytes(StandardCharsets.UTF_8));

        int status = c.getResponseCode();
        InputStream in = status < 400 ? c.getInputStream() : c.getErrorStream();
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        for (int n; in != null && (n = in.read(chunk)) > 0; ) buf.write(chunk, 0, n);
        String reply = buf.toString("UTF-8");
        if (status >= 400) throw new RuntimeException("OpenRouter " + status + ": " + reply);
        return new JSONObject(reply).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content");
    }
}
