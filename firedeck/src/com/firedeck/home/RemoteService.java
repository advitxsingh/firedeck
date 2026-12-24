package com.firedeck.home;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class RemoteService extends Service {
    private static final String TAG = "FireDeckRemote";
    public static final int PORT = 8765;
    private static final String CHANNEL_ID = "firedeck_remote";

    private ServerSocket serverSocket;
    private volatile boolean running = false;
    private ExecutorService pool;
    private LocalAdbClient adbClient;
    private AppCatalog appCatalog;
    private AudioManager audioManager;
    private PowerManager powerManager;
    private UsageStatsManager usageStatsManager;
    private volatile long lastHomeRedirectMs = 0L;

    private static volatile RemoteService instance;
    private static volatile boolean adbReady = false;
    private static volatile boolean usageGuardActive = false;
    private static volatile long cachedClockOffsetMs = 0L;
    private static volatile long lastClockSyncElapsed = 0L;

    public static boolean isAdbReady() {
        return adbReady;
    }

    public static RemoteService getInstance() {
        return instance;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        adbClient = new LocalAdbClient(this);
        appCatalog = new AppCatalog(this);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        powerManager = (PowerManager) getSystemService(Context.POWER_SERVICE);
        usageStatsManager = (UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
        pool = Executors.newCachedThreadPool();

        startForegroundNotification();
        startServer();
        startUsageHomeGuard();
        refreshClockOffsetAsync();
    }

    private void refreshClockOffsetAsync() {
        long nowEl = SystemClock.elapsedRealtime();
        if (lastClockSyncElapsed > 0 && nowEl - lastClockSyncElapsed < 15 * 60 * 1000L) return;
        lastClockSyncElapsed = nowEl;
        new Thread(() -> {
            try {
                java.net.HttpURLConnection conn = (java.net.HttpURLConnection)
                        new java.net.URL("https://api.open-meteo.com/v1/forecast?latitude=12.97&longitude=77.59&current=temperature_2m").openConnection();
                conn.setRequestMethod("HEAD");
                conn.setConnectTimeout(4000);
                conn.setReadTimeout(4000);
                conn.connect();
                long serverDate = conn.getDate();
                conn.disconnect();
                if (serverDate > 1600000000000L) {
                    cachedClockOffsetMs = serverDate - System.currentTimeMillis();
                } else {
                    lastClockSyncElapsed = 0L;
                }
            } catch (Exception e) {
                lastClockSyncElapsed = 0L;
            }
        }, "FireDeck-ClockSync").start();
    }

    private void startUsageHomeGuard() {
        if (usageGuardActive) return;
        usageGuardActive = true;
        new Thread(() -> {
            String lastPkg = "";
            while (running) {
                try {
                    Thread.sleep(220);
                    if (!HomeGuardService.isGuardEnabled()) continue;
                    if (HomeGuardService.isPaused()) continue;
                    if (powerManager != null && !powerManager.isInteractive()) continue;
                    if (usageStatsManager == null) continue;

                    long end = System.currentTimeMillis();
                    long begin = end - 3000;
                    UsageEvents events = usageStatsManager.queryEvents(begin, end);
                    if (events == null) continue;

                    UsageEvents.Event ev = new UsageEvents.Event();
                    String topPkg = null;
                    long topTime = 0;
                    while (events.hasNextEvent()) {
                        events.getNextEvent(ev);
                        if (ev.getEventType() == UsageEvents.Event.MOVE_TO_FOREGROUND && ev.getTimeStamp() >= topTime) {
                            topTime = ev.getTimeStamp();
                            topPkg = ev.getPackageName();
                        }
                    }

                    if (topPkg != null && !topPkg.equals(lastPkg)) {
                        lastPkg = topPkg;
                        if ("com.amazon.tv.launcher".equals(topPkg)) {
                            long now = SystemClock.elapsedRealtime();
                            if (now - lastHomeRedirectMs > 450) {
                                lastHomeRedirectMs = now;
                                Intent i = new Intent(RemoteService.this, MainActivity.class);
                                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                                startActivity(i);
                                lastPkg = "com.firedeck.home";
                            }
                        }
                    }
                } catch (Exception ignored) {}
            }
            usageGuardActive = false;
        }, "FireDeck-HomeGuard").start();
    }

    private void startForegroundNotification() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "FireDeck Remote", NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
            Notification n = new Notification.Builder(this, CHANNEL_ID)
                    .setContentTitle("FireDeck Remote")
                    .setContentText("Running at http://" + getLocalIpAddress(this) + ":" + PORT)
                    .setSmallIcon(android.R.drawable.ic_menu_compass)
                    .build();
            startForeground(1, n);
        } else {
            Notification n = new Notification.Builder(this)
                    .setContentTitle("FireDeck Remote")
                    .setContentText("Running at http://" + getLocalIpAddress(this) + ":" + PORT)
                    .setSmallIcon(android.R.drawable.ic_menu_compass)
                    .build();
            startForeground(1, n);
        }
    }

    private void startServer() {
        if (running) return;
        running = true;
        new Thread(() -> {
            try {
                serverSocket = new ServerSocket();
                serverSocket.setReuseAddress(true);
                serverSocket.bind(new java.net.InetSocketAddress("0.0.0.0", PORT), 24);
                Log.i(TAG, "FireDeck HTTP server listening on :" + PORT);
                while (running) {
                    Socket client = serverSocket.accept();
                    pool.execute(() -> handleClient(client));
                }
            } catch (Exception e) {
                if (running) Log.e(TAG, "Server error: " + e.getMessage());
            }
        }, "FireDeck-HTTP").start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!running) startServer();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
        if (pool != null) pool.shutdownNow();
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void handleClient(Socket socket) {
        try {
            socket.setSoTimeout(12000);
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0].toUpperCase();
            String fullPath = parts[1];

            int contentLength = 0;
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int idx = line.indexOf(':');
                if (idx > 0) {
                    String k = line.substring(0, idx).trim().toLowerCase();
                    String v = line.substring(idx + 1).trim();
                    if ("content-length".equals(k)) {
                        try { contentLength = Integer.parseInt(v); } catch (Exception ignored) {}
                    }
                }
            }

            byte[] bodyBytes = new byte[0];
            if (contentLength > 0 && contentLength < 1024 * 1024) {
                bodyBytes = new byte[contentLength];
                int off = 0;
                while (off < contentLength) {
                    int r = in.read(bodyBytes, off, contentLength - off);
                    if (r < 0) break;
                    off += r;
                }
            }

            String path = fullPath;
            String query = "";
            int qIdx = fullPath.indexOf('?');
            if (qIdx >= 0) {
                path = fullPath.substring(0, qIdx);
                query = fullPath.substring(qIdx + 1);
            }
            Map<String, String> params = parseQuery(query);

            if ("OPTIONS".equals(method)) {
                sendResponse(out, 204, "text/plain", new byte[0]);
                return;
            }

            if ("/".equals(path) || "/remote".equals(path) || "/index.html".equals(path)) {
                byte[] html = readAsset("remote.html");
                sendResponse(out, 200, "text/html; charset=utf-8", html);
                return;
            }

            if ("/tv".equals(path)) {
                byte[] html = readAsset("tv.html");
                sendResponse(out, 200, "text/html; charset=utf-8", html);
                return;
            }

            if ("/icon.png".equals(path) || "/favicon.ico".equals(path)) {
                byte[] icon = readAsset("icon.png");
                sendResponse(out, 200, "image/png", icon, "public, max-age=86400");
                return;
            }

            if ("/api/status".equals(path)) {
                refreshClockOffsetAsync();
                boolean bridgeOk = isShellBridgeAlive();
                adbReady = bridgeOk;
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("model", Build.MODEL);
                o.put("ip", getLocalIpAddress(this));
                o.put("port", PORT);
                o.put("url", "http://" + getLocalIpAddress(this) + ":" + PORT);
                o.put("adbReady", bridgeOk);
                o.put("adbStatus", bridgeOk ? "shell_bridge" : adbClient.getLastStatus());
                o.put("homeGuard", HomeGuardService.isGuardEnabled());
                o.put("homeGuardActive", HomeGuardService.getInstance() != null || usageGuardActive);
                o.put("accessibilityActive", HomeGuardService.getInstance() != null || usageGuardActive);
                o.put("screenOn", powerManager != null && powerManager.isInteractive());
                o.put("clockOffsetMs", cachedClockOffsetMs);
                sendJson(out, 200, o);
                return;
            }

            if ("/api/adb/probe".equals(path)) {
                boolean ok = isShellBridgeAlive();
                if (!ok) ok = adbClient.probeConnection();
                adbReady = ok;
                JSONObject o = new JSONObject();
                o.put("ok", ok);
                o.put("status", ok ? (isShellBridgeAlive() ? "shell_bridge" : "connected") : adbClient.getLastStatus());
                sendJson(out, 200, o);
                return;
            }

            if ("/api/apps".equals(path)) {
                JSONArray apps = appCatalog.getAppsJson();
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("apps", apps);
                sendJson(out, 200, o);
                return;
            }

            if ("/api/icon".equals(path)) {
                String pkg = params.get("pkg");
                boolean banner = "1".equals(params.get("banner")) || "true".equals(params.get("banner"));
                if (pkg == null || pkg.isEmpty()) {
                    sendResponse(out, 400, "text/plain", "missing pkg".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                byte[] png = appCatalog.getAppIconPng(pkg, banner);
                if (png == null) {
                    sendResponse(out, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                sendResponse(out, 200, "image/png", png, "public, max-age=3600");
                return;
            }

            if ("/api/launch".equals(path)) {
                String pkg = params.get("pkg");
                if ((pkg == null || pkg.isEmpty()) && bodyBytes.length > 0) {
                    try { pkg = new JSONObject(new String(bodyBytes, StandardCharsets.UTF_8)).optString("pkg"); } catch (Exception ignored) {}
                }
                boolean ok = pkg != null && !pkg.isEmpty() && appCatalog.launchApp(pkg);
                JSONObject o = new JSONObject();
                o.put("ok", ok);
                o.put("pkg", pkg);
                sendJson(out, ok ? 200 : 400, o);
                return;
            }

            if ("/api/guard".equals(path)) {
                String en = params.get("enabled");
                if (en != null) {
                    HomeGuardService.setGuardEnabled("1".equals(en) || "true".equals(en));
                }
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("homeGuard", HomeGuardService.isGuardEnabled());
                sendJson(out, 200, o);
                return;
            }

            if ("/api/key".equals(path)) {
                String key = params.get("code");
                if ((key == null || key.isEmpty()) && bodyBytes.length > 0) {
                    try { key = new JSONObject(new String(bodyBytes, StandardCharsets.UTF_8)).optString("code"); } catch (Exception ignored) {}
                }
                JSONObject res = handleKeyCommand(key);
                sendJson(out, res.optBoolean("ok") ? 200 : 500, res);
                return;
            }

            if ("/api/text".equals(path)) {
                String text = params.get("q");
                if ((text == null || text.isEmpty()) && bodyBytes.length > 0) {
                    try { text = new JSONObject(new String(bodyBytes, StandardCharsets.UTF_8)).optString("text"); } catch (Exception ignored) {}
                }
                if (text == null) text = "";
                // Strip control chars/newlines so text can never inject another ShellBridge command line
                String cleanText = text.replace("\r", "").replace("\n", "");
                try {
                    if (isShellBridgeAlive()) {
                        byte[] resp = sendShellBridge("TEXT " + cleanText.replace(" ", "%s"), 6000);
                        String respStr = new String(resp, StandardCharsets.UTF_8);
                        if (!"OK".equals(respStr)) {
                            sendJson(out, 400, new JSONObject().put("ok", false).put("error", "bridge rejected text: " + respStr));
                            return;
                        }
                    } else {
                        String escaped = escapeForInputText(cleanText);
                        adbClient.execShell("input text \"" + escaped + "\"", 6000);
                    }
                    adbReady = true;
                    JSONObject o = new JSONObject().put("ok", true).put("sent", cleanText);
                    sendJson(out, 200, o);
                } catch (Exception e) {
                    adbReady = false;
                    JSONObject o = new JSONObject().put("ok", false).put("error", e.getMessage()).put("adbStatus", adbClient.getLastStatus());
                    sendJson(out, 500, o);
                }
                return;
            }

            if ("/api/screenshot".equals(path)) {
                try {
                    byte[] png = isShellBridgeAlive()
                            ? sendShellBridge("SCREENCAP", 9000)
                            : adbClient.execShellBytes("screencap -p", 9000);
                    if (png == null || png.length < 16) {
                        sendJson(out, 502, new JSONObject().put("ok", false).put("error", "empty screenshot"));
                        return;
                    }
                    adbReady = true;
                    sendResponse(out, 200, "image/png", png);
                } catch (Exception e) {
                    adbReady = false;
                    JSONObject o = new JSONObject().put("ok", false).put("error", e.getMessage()).put("adbStatus", adbClient.getLastStatus());
                    sendJson(out, 500, o);
                }
                return;
            }

            sendResponse(out, 404, "text/plain", "Not Found".getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            Log.w(TAG, "Client error: " + e.getMessage());
        } finally {
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private JSONObject handleKeyCommand(String key) {
        JSONObject res = new JSONObject();
        try {
            if (key == null || key.isEmpty()) {
                return res.put("ok", false).put("error", "missing key");
            }
            String k = key.toUpperCase();

            // Instant local paths that work even before ADB auth
            if ("HOME".equals(k) || "3".equals(k)) {
                Intent i = new Intent(this, MainActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                startActivity(i);
                return res.put("ok", true).put("method", "intent");
            }
            if ("VOL_UP".equals(k) || "24".equals(k)) {
                if (audioManager != null) audioManager.adjustVolume(AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI);
                return res.put("ok", true).put("method", "audio");
            }
            if ("VOL_DOWN".equals(k) || "25".equals(k)) {
                if (audioManager != null) audioManager.adjustVolume(AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI);
                return res.put("ok", true).put("method", "audio");
            }
            if ("MUTE".equals(k) || "164".equals(k)) {
                if (audioManager != null) {
                    if (Build.VERSION.SDK_INT >= 23) {
                        audioManager.adjustVolume(AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI);
                    }
                }
                return res.put("ok", true).put("method", "audio");
            }
            if (("BACK".equals(k) || "4".equals(k)) && HomeGuardService.getInstance() != null) {
                boolean ok = HomeGuardService.getInstance().performBack();
                if (ok) return res.put("ok", true).put("method", "accessibility");
            }

            int keyCode = mapKeyCode(k);
            if (keyCode < 0) {
                return res.put("ok", false).put("error", "unknown key: " + key);
            }
            if (isShellBridgeAlive()) {
                byte[] resp = sendShellBridge("KEY " + keyCode, 4000);
                String respStr = new String(resp, StandardCharsets.UTF_8);
                if (!"OK".equals(respStr)) {
                    return res.put("ok", false).put("error", "bridge rejected key: " + respStr);
                }
                adbReady = true;
                return res.put("ok", true).put("method", "shell_bridge").put("keyCode", keyCode);
            }
            adbClient.execShell("input keyevent " + keyCode, 5000);
            adbReady = true;
            return res.put("ok", true).put("method", "adb").put("keyCode", keyCode);
        } catch (Exception e) {
            adbReady = false;
            try {
                res.put("ok", false).put("error", e.getMessage()).put("adbStatus", adbClient.getLastStatus());
            } catch (Exception ignored) {}
            return res;
        }
    }

    private static int mapKeyCode(String k) {
        switch (k) {
            case "UP": return 19;
            case "DOWN": return 20;
            case "LEFT": return 21;
            case "RIGHT": return 22;
            case "OK":
            case "CENTER":
            case "SELECT": return 23;
            case "ENTER": return 66;
            case "BACK": return 4;
            case "HOME": return 3;
            case "MENU": return 82;
            case "PLAY_PAUSE": return 85;
            case "PLAY": return 126;
            case "PAUSE": return 127;
            case "REWIND": return 89;
            case "FF":
            case "FAST_FORWARD": return 90;
            case "SLEEP": return 223;
            case "WAKE": return 224;
            case "POWER": return 26;
            case "DEL":
            case "BACKSPACE": return 67;
            case "SEARCH": return 84;
            case "SETTINGS": return 176;
            case "VOL_UP": return 24;
            case "VOL_DOWN": return 25;
            case "MUTE": return 164;
            default:
                try { return Integer.parseInt(k); } catch (Exception e) { return -1; }
        }
    }

    private static boolean isShellBridgeAlive() {
        try {
            byte[] r = sendShellBridge("PING", 500);
            return "PONG".equals(new String(r, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return false;
        }
    }

    private static byte[] sendShellBridge(String command, int timeoutMs) throws Exception {
        try (Socket s = new Socket()) {
            s.connect(new java.net.InetSocketAddress("127.0.0.1", ShellBridge.PORT), timeoutMs);
            s.setSoTimeout(timeoutMs);
            OutputStream os = s.getOutputStream();
            os.write((command + "\n").getBytes(StandardCharsets.UTF_8));
            os.flush();
            java.io.DataInputStream dis = new java.io.DataInputStream(s.getInputStream());
            int len = dis.readInt();
            byte[] buf = new byte[len];
            if (len > 0) dis.readFully(buf);
            return buf;
        }
    }

    private static String escapeForInputText(String s) {
        // Android input text interprets %s as space
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("$", "\\$")
                .replace("`", "\\`")
                .replace(" ", "%s");
    }

    private byte[] readAsset(String name) throws Exception {
        try (InputStream is = getAssets().open(name);
             ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int r;
            while ((r = is.read(buf)) != -1) baos.write(buf, 0, r);
            return baos.toByteArray();
        }
    }

    private void sendJson(OutputStream out, int status, JSONObject obj) throws Exception {
        sendResponse(out, status, "application/json; charset=utf-8", obj.toString().getBytes(StandardCharsets.UTF_8));
    }

    private void sendResponse(OutputStream out, int status, String contentType, byte[] body) throws Exception {
        sendResponse(out, status, contentType, body, "no-store");
    }

    private void sendResponse(OutputStream out, int status, String contentType, byte[] body, String cacheControl) throws Exception {
        String reason = status == 200 ? "OK" : status == 204 ? "No Content" : status == 400 ? "Bad Request" : status == 404 ? "Not Found" : "Error";
        String hdr = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: " + cacheControl + "\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n"
                + "Access-Control-Allow-Headers: Content-Type\r\n"
                + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
        if (body.length > 0) out.write(body);
        out.flush();
    }

    private static String readLine(BufferedInputStream in) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int prev = -1;
        int cur;
        while ((cur = in.read()) != -1) {
            if (cur == '\n') {
                byte[] b = baos.toByteArray();
                int len = b.length;
                if (len > 0 && b[len - 1] == '\r') len--;
                return new String(b, 0, len, StandardCharsets.US_ASCII);
            }
            baos.write(cur);
            if (baos.size() > 8192) break;
            prev = cur;
        }
        return baos.size() == 0 && prev == -1 ? null : baos.toString("US-ASCII");
    }

    private static Map<String, String> parseQuery(String q) {
        Map<String, String> map = new HashMap<>();
        if (q == null || q.isEmpty()) return map;
        for (String pair : q.split("&")) {
            int idx = pair.indexOf('=');
            if (idx > 0) {
                try {
                    String k = URLDecoder.decode(pair.substring(0, idx), "UTF-8");
                    String v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8");
                    map.put(k, v);
                } catch (Exception ignored) {}
            }
        }
        return map;
    }

    public static String getLocalIpAddress(Context context) {
        try {
            WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                WifiInfo info = wm.getConnectionInfo();
                if (info != null) {
                    int ip = info.getIpAddress();
                    if (ip != 0) {
                        return (ip & 0xff) + "." + ((ip >> 8) & 0xff) + "." + ((ip >> 16) & 0xff) + "." + ((ip >> 24) & 0xff);
                    }
                }
            }
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (!addr.isLoopbackAddress() && addr.getHostAddress().indexOf(':') < 0) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {}
        return "192.168.1.4";
    }
}
