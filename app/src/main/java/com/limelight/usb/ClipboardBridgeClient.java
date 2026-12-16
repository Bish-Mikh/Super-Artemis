package com.limelight.usb;

import android.util.Base64;

import com.limelight.LimeLog;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Lightweight HTTP client for the Super-Artemis Session-1 Windows Companion Bridge
 * (default port 47998). Supports:
 * - Two-way TEXT and IMAGE clipboard sync
 * - Live multi-item history polling (GET /clipboard?since=<seq>)
 * - Auto-mounting/unmounting Fast Wi-Fi Drive Share as a real Windows Drive Letter (Z:\)
 */
public final class ClipboardBridgeClient {

    public static final int DEFAULT_PORT = 47998;
    private static final int CONNECT_TIMEOUT_MS = 900;
    private static final int READ_TIMEOUT_MS = 6000;

    public static final class ClipboardResult {
        public final String type; // "text", "image", "empty"
        public final String text;
        public final String mime;
        public final byte[] imageBytes;
        public final String hash;
        public final int seq;

        public ClipboardResult(String type, String text, String mime, byte[] imageBytes, String hash, int seq) {
            this.type = type;
            this.text = text;
            this.mime = mime;
            this.imageBytes = imageBytes;
            this.hash = hash;
            this.seq = seq;
        }
    }

    public static final class HistoryBatch {
        public final int latestSeq;
        public final List<ClipboardResult> items;

        public HistoryBatch(int latestSeq, List<ClipboardResult> items) {
            this.latestSeq = latestSeq;
            this.items = items;
        }
    }

    private ClipboardBridgeClient() {}

    private static String normalizeHost(String host) {
        if (host == null) return "";
        String h = host.trim();
        if (h.contains(":") && !h.startsWith("[")) {
            return "[" + h + "]";
        }
        return h;
    }

    private static String endpointUrl(String host, String path) {
        return "http://" + normalizeHost(host) + ":" + DEFAULT_PORT + path;
    }

    public static boolean sendText(String host, String text) {
        if (host == null || host.isEmpty() || text == null) return false;
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "text");
            obj.put("text", text);
            return postJson(endpointUrl(host, "/clipboard"), obj.toString()) != null;
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean sendImage(String host, byte[] imageBytes, String mime) {
        if (host == null || host.isEmpty() || imageBytes == null || imageBytes.length == 0) return false;
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "image");
            obj.put("mime", mime != null ? mime : "image/png");
            obj.put("base64", Base64.encodeToString(imageBytes, Base64.NO_WRAP));
            return postJson(endpointUrl(host, "/clipboard"), obj.toString()) != null;
        } catch (Exception e) {
            LimeLog.warning("ClipboardBridge sendImage failed: " + e.getMessage());
            return false;
        }
    }

    /**
     * Fetches all new clipboard items copied on Windows since `sinceSeq` (in chronological order).
     * Returns null if the companion bridge is unreachable.
     */
    public static HistoryBatch fetchSince(String host, int sinceSeq) {
        if (host == null || host.isEmpty()) return null;
        HttpURLConnection conn = null;
        try {
            URL url = new URL(endpointUrl(host, "/clipboard?since=" + sinceSeq));
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            if (conn.getResponseCode() != 200) return null;

            JSONObject json = new JSONObject(new String(readAll(conn.getInputStream()), StandardCharsets.UTF_8));
            int latestSeq = json.optInt("seq", sinceSeq);
            JSONArray arr = json.optJSONArray("items");
            List<ClipboardResult> items = new ArrayList<>();
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    ClipboardResult r = parseItem(arr.getJSONObject(i));
                    if (r != null) items.add(r);
                }
            }
            return new HistoryBatch(latestSeq, items);
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static ClipboardResult fetch(String host) {
        if (host == null || host.isEmpty()) return null;
        HttpURLConnection conn = null;
        try {
            URL url = new URL(endpointUrl(host, "/clipboard"));
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            if (conn.getResponseCode() != 200) return null;

            JSONObject json = new JSONObject(new String(readAll(conn.getInputStream()), StandardCharsets.UTF_8));
            return parseItem(json);
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * Asks the Windows Companion Bridge to mount the Android WebDAV URL as a real Drive Letter (e.g. Z:).
     * Returns the mounted drive letter (e.g. "Z:") or null if mounting failed.
     */
    public static String mountDrive(String host, String shareUrl) {
        if (host == null || host.isEmpty() || shareUrl == null) return null;
        try {
            JSONObject req = new JSONObject();
            req.put("url", shareUrl);
            String respStr = postJson(endpointUrl(host, "/mount-drive"), req.toString());
            if (respStr == null) return null;
            JSONObject resp = new JSONObject(respStr);
            if (resp.optBoolean("ok", false)) {
                return resp.optString("drive", null);
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    public static void unmountDrive(String host) {
        if (host == null || host.isEmpty()) return;
        try {
            postJson(endpointUrl(host, "/unmount-drive"), "{}");
        } catch (Exception ignored) {}
    }

    public static void registerClient(String host, String clientIp, int clientPort, String deviceName) {
        registerClient(host, clientIp, clientPort, deviceName, true);
    }

    public static void registerClient(String host, String clientIp, int clientPort, String deviceName, boolean allowFileDownload) {
        if (host == null || host.isEmpty()) return;
        try {
            JSONObject obj = new JSONObject();
            if (clientIp != null && !clientIp.isEmpty()) obj.put("ip", clientIp);
            obj.put("port", clientPort);
            obj.put("name", deviceName != null ? deviceName : "Super-Artemis");
            obj.put("allow_file_download", allowFileDownload);
            postJson(endpointUrl(host, "/register-client"), obj.toString());
        } catch (Exception ignored) {}
    }

    public static void unregisterClient(String host) {
        if (host == null || host.isEmpty()) return;
        try {
            postJson(endpointUrl(host, "/unregister-client"), "{}");
        } catch (Exception ignored) {}
    }

    private static ClipboardResult parseItem(JSONObject json) {
        String type = json.optString("type", "empty");
        String hash = json.optString("hash", "");
        int seq = json.optInt("seq", 0);
        if ("text".equals(type)) {
            String text = json.optString("text", "");
            return new ClipboardResult("text", text, "text/plain", null, hash, seq);
        } else if ("image".equals(type)) {
            String b64 = json.optString("base64", "");
            String mime = json.optString("mime", "image/png");
            if (!b64.isEmpty()) {
                byte[] imgBytes = Base64.decode(b64, Base64.DEFAULT);
                return new ClipboardResult("image", null, mime, imgBytes, hash, seq);
            }
        }
        return new ClipboardResult("empty", null, null, null, hash, seq);
    }

    private static String postJson(String urlStr, String jsonBody) {
        HttpURLConnection conn = null;
        try {
            byte[] payload = jsonBody.getBytes(StandardCharsets.UTF_8);
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(payload.length);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");

            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
                os.flush();
            }

            if (conn.getResponseCode() == 200) {
                return new String(readAll(conn.getInputStream()), StandardCharsets.UTF_8);
            }
            return null;
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static byte[] readAll(InputStream is) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = is.read(buf)) != -1) {
            baos.write(buf, 0, n);
        }
        return baos.toByteArray();
    }
}
