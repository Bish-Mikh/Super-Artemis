package com.limelight.usb;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.widget.Toast;

import com.limelight.LimeLog;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lightweight embedded streaming HTTP receiver (port 47997) for PC -> Client file transfers.
 * Saves received files directly into the device's public Downloads folder (no subfolder)
 * with 64-bit streaming (unlimited file size, full Wi-Fi speed).
 */
public final class ClientFileReceiverServer {

    public static final int DEFAULT_PORT = 47997;
    private static final int BUFFER_SIZE = 256 * 1024;

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean running = new AtomicBoolean(false);
    private ServerSocket serverSocket;
    private ExecutorService workerPool;

    public ClientFileReceiverServer(Context context) {
        this.appContext = context.getApplicationContext();
    }

    public void start() {
        if (!running.compareAndSet(false, true)) return;
        workerPool = Executors.newCachedThreadPool();
        Thread acceptThread = new Thread(() -> {
            try {
                serverSocket = new ServerSocket(DEFAULT_PORT);
                serverSocket.setReceiveBufferSize(512 * 1024);
                LimeLog.info("ClientFileReceiverServer listening on port " + DEFAULT_PORT);
                while (running.get()) {
                    try {
                        Socket client = serverSocket.accept();
                        client.setTcpNoDelay(true);
                        client.setReceiveBufferSize(512 * 1024);
                        workerPool.execute(() -> handleClient(client));
                    } catch (IOException e) {
                        if (running.get()) {
                            LimeLog.warning("ClientFileReceiver accept error: " + e.getMessage());
                        }
                        break;
                    }
                }
            } catch (IOException e) {
                LimeLog.warning("ClientFileReceiver bind failed: " + e.getMessage());
                running.set(false);
            }
        }, "SuperArtemis-FileReceiver");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    public void stop() {
        if (!running.compareAndSet(true, false)) return;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {}
        if (workerPool != null) workerPool.shutdownNow();
    }

    public static String getLocalIpv4Address() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            String fallback = null;
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String ip = addr.getHostAddress();
                        if (nif.getName().startsWith("wlan") || nif.getName().startsWith("eth")) {
                            return ip;
                        }
                        if (fallback == null) fallback = ip;
                    }
                }
            }
            return fallback;
        } catch (Exception e) {
            return null;
        }
    }

    private void handleClient(Socket socket) {
        try (Socket s = socket;
             BufferedInputStream in = new BufferedInputStream(s.getInputStream(), BUFFER_SIZE);
             OutputStream out = s.getOutputStream()) {

            String reqLine = readLine(in);
            if (reqLine == null || reqLine.isEmpty()) return;
            String[] parts = reqLine.split(" ");
            if (parts.length < 2) return;

            String method = parts[0].toUpperCase(Locale.US);
            String target = parts[1];

            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int idx = line.indexOf(':');
                if (idx > 0) {
                    headers.put(line.substring(0, idx).trim().toLowerCase(Locale.US),
                            line.substring(idx + 1).trim());
                }
            }

            String path = target;
            Map<String, String> query = new HashMap<>();
            int q = target.indexOf('?');
            if (q >= 0) {
                path = target.substring(0, q);
                parseQuery(target.substring(q + 1), query);
            }

            if ("GET".equals(method) && "/health".equals(path)) {
                sendJson(out, 200, "{\"ok\":true,\"device\":\"" + Build.MODEL.replace("\"", "") + "\"}");
                return;
            }

            if (("PUT".equals(method) || "POST".equals(method)) && "/receive-file".equals(path)) {
                String name = query.getOrDefault("name", "received_" + System.currentTimeMillis() + ".bin");
                long contentLength = -1;
                try {
                    if (headers.containsKey("content-length")) {
                        contentLength = Long.parseLong(headers.get("content-length"));
                    }
                } catch (Exception ignored) {}

                boolean chunked = "chunked".equalsIgnoreCase(headers.get("transfer-encoding"));
                long t0 = System.nanoTime();
                long written = saveToDownloads(in, name, contentLength, chunked);
                if (written >= 0) {
                    double sec = Math.max((System.nanoTime() - t0) / 1e9, 0.001);
                    double mbps = (written / 1048576.0) / sec;
                    sendJson(out, 200, String.format(Locale.US,
                            "{\"ok\":true,\"name\":\"%s\",\"bytes\":%d,\"mbps\":%.1f}",
                            name.replace("\"", "_"), written, mbps));
                    final String msg = (written >= 50L * 1024L * 1024L)
                            ? String.format(Locale.US, "Saved %s to Downloads (%.1f MB/s)", name, mbps)
                            : String.format(Locale.US, "Saved %s to Downloads", name);
                    mainHandler.post(() -> Toast.makeText(appContext, msg, Toast.LENGTH_LONG).show());
                } else {
                    sendJson(out, 500, "{\"ok\":false,\"error\":\"Failed to save file\"}");
                }
                return;
            }

            sendJson(out, 404, "{\"error\":\"not found\"}");
        } catch (Exception e) {
            LimeLog.warning("ClientFileReceiver error: " + e.getMessage());
        }
    }

    private long saveToDownloads(InputStream in, String filename, long contentLength, boolean chunked) {
        String cleanName = new File(filename.replace("\\", "/")).getName().trim();
        if (cleanName.isEmpty()) cleanName = "file_" + System.currentTimeMillis() + ".bin";

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentResolver cr = appContext.getContentResolver();
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, cleanName);
                cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                cv.put(MediaStore.Downloads.IS_PENDING, 1);

                Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) return -1;

                long written;
                try (OutputStream os = cr.openOutputStream(uri, "w")) {
                    if (os == null) return -1;
                    written = copyStream(in, os, contentLength, chunked);
                }
                cv.clear();
                cv.put(MediaStore.Downloads.IS_PENDING, 0);
                cr.update(uri, cv, null, null);
                return written;
            } else {
                File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                if (!dir.exists()) dir.mkdirs();
                File outFile = new File(dir, cleanName);
                try (OutputStream os = new FileOutputStream(outFile)) {
                    return copyStream(in, os, contentLength, chunked);
                }
            }
        } catch (Exception e) {
            LimeLog.warning("saveToDownloads failed: " + e.getMessage());
            return -1;
        }
    }

    private static long copyStream(InputStream in, OutputStream os, long contentLength, boolean chunked) throws IOException {
        byte[] buf = new byte[BUFFER_SIZE];
        long total = 0;
        if (chunked) {
            while (true) {
                String szLine = readLine(in);
                if (szLine == null) break;
                int semi = szLine.indexOf(';');
                if (semi >= 0) szLine = szLine.substring(0, semi);
                int chunkSize = Integer.parseInt(szLine.trim(), 16);
                if (chunkSize == 0) {
                    readLine(in);
                    break;
                }
                int rem = chunkSize;
                while (rem > 0) {
                    int n = in.read(buf, 0, Math.min(buf.length, rem));
                    if (n < 0) break;
                    os.write(buf, 0, n);
                    total += n;
                    rem -= n;
                }
                readLine(in);
            }
        } else if (contentLength >= 0) {
            long rem = contentLength;
            while (rem > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, rem));
                if (n < 0) break;
                os.write(buf, 0, n);
                total += n;
                rem -= n;
            }
        }
        os.flush();
        return total;
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int prev = -1, cur;
        while ((cur = in.read()) != -1) {
            if (cur == '\n') {
                if (prev == '\r' && sb.length() > 0) sb.setLength(sb.length() - 1);
                return sb.toString();
            }
            sb.append((char) cur);
            prev = cur;
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static void parseQuery(String qs, Map<String, String> out) {
        if (qs == null || qs.isEmpty()) return;
        for (String pair : qs.split("&")) {
            int eq = pair.indexOf('=');
            if (eq >= 0) {
                try {
                    out.put(URLDecoder.decode(pair.substring(0, eq), "UTF-8"),
                            URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
                } catch (Exception ignored) {}
            }
        }
    }

    private static void sendJson(OutputStream out, int code, String json) throws IOException {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        String hdr = "HTTP/1.1 " + code + " OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: "
                + b.length + "\r\nConnection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.UTF_8));
        out.write(b);
        out.flush();
    }
}
