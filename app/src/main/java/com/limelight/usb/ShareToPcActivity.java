package com.limelight.usb;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.widget.Toast;

import com.limelight.LimeLog;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Android Share Target ("Send to PC (Super-Artemis)") for ACTION_SEND and ACTION_SEND_MULTIPLE.
 * Streams files of ANY size (no 4 GB limit — supports 30+ GB files) at full Wi-Fi speed
 * directly to the Windows Companion Bridge (%USERPROFILE%\Downloads\SuperArtemis\),
 * or sends shared text directly to the Windows clipboard.
 */
public final class ShareToPcActivity extends Activity {

    public static final String PREFS_COMPANION = "super_artemis_companion";
    public static final String KEY_LAST_HOST = "last_host";
    private static final int BUFFER_SIZE = 256 * 1024;

    public static void saveLastHost(Context ctx, String host) {
        if (ctx == null || host == null || host.trim().isEmpty()) return;
        ctx.getApplicationContext()
                .getSharedPreferences(PREFS_COMPANION, MODE_PRIVATE)
                .edit()
                .putString(KEY_LAST_HOST, host.trim())
                .apply();
    }

    public static String getLastHost(Context ctx) {
        if (ctx == null) return null;
        return ctx.getApplicationContext()
                .getSharedPreferences(PREFS_COMPANION, MODE_PRIVATE)
                .getString(KEY_LAST_HOST, null);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        final Context appCtx = getApplicationContext();
        final Handler mainHandler = new Handler(Looper.getMainLooper());
        final String host = getLastHost(appCtx);
        final String receiveDir = androidx.preference.PreferenceManager.getDefaultSharedPreferences(appCtx).getString("edittext_pc_receive_folder", "Desktop");

        if (host == null || host.isEmpty()) {
            Toast.makeText(appCtx, "Connect to your PC in Super-Artemis once first.", Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        Intent intent = getIntent();
        String action = intent != null ? intent.getAction() : null;
        if (action == null) {
            finish();
            return;
        }

        final List<Uri> uris = new ArrayList<>();
        String sharedText = null;

        if (Intent.ACTION_SEND.equals(action)) {
            Uri u = getStreamExtra(intent);
            if (u != null) {
                uris.add(u);
            } else {
                CharSequence txt = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
                if (txt != null && txt.length() > 0) {
                    sharedText = txt.toString();
                }
            }
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> list = getStreamListExtra(intent);
            if (list != null) {
                uris.addAll(list);
            }
        }

        if (uris.isEmpty() && sharedText == null) {
            Toast.makeText(appCtx, "Nothing to send to PC.", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        final String finalText = sharedText;
        Toast.makeText(appCtx,
                uris.isEmpty() ? "Sending text to PC clipboard..."
                        : ("Sending " + uris.size() + " file(s) to PC..."),
                Toast.LENGTH_SHORT).show();

        new Thread(() -> {
            if (finalText != null) {
                boolean ok = ClipboardBridgeClient.sendText(host, finalText);
                mainHandler.post(() -> Toast.makeText(appCtx,
                        ok ? "Sent to PC clipboard!" : "Could not reach PC bridge (" + host + ")",
                        Toast.LENGTH_SHORT).show());
                return;
            }

            int sentCount = 0;
            double lastMbps = 0.0;
            long lastSize = 0;
            String lastError = null;

            for (Uri uri : uris) {
                try {
                    String name = queryFileName(appCtx.getContentResolver(), uri);
                    long size = queryFileSize(appCtx.getContentResolver(), uri);
                    double mbps = streamUploadFile(appCtx.getContentResolver(), host, receiveDir, uri, name, size);
                    if (mbps >= 0) {
                        sentCount++;
                        lastMbps = mbps;
                        lastSize = size;
                    } else {
                        lastError = "Upload rejected for " + name;
                    }
                } catch (Exception e) {
                    LimeLog.warning("ShareToPc upload failed: " + e.getMessage());
                    lastError = e.getMessage();
                }
            }

            final int okCount = sentCount;
            final double speed = lastMbps;
            final long finalLastSize = lastSize;
            final String err = lastError;
            mainHandler.post(() -> {
                if (okCount > 0) {
                    String msg = (okCount == 1)
                            ? ((finalLastSize >= 50L * 1024L * 1024L)
                                ? String.format(java.util.Locale.US, "Sent to PC (%s) at %.1f MB/s", receiveDir, speed)
                                : String.format(java.util.Locale.US, "Sent to PC (%s)", receiveDir))
                            : String.format(java.util.Locale.US, "Sent %d/%d files to PC (%s)", okCount, uris.size(), receiveDir);
                    Toast.makeText(appCtx, msg, Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(appCtx, "Send to PC failed: " + (err != null ? err : "PC unreachable"), Toast.LENGTH_LONG).show();
                }
            });
        }, "SuperArtemis-ShareToPc").start();

        // Finish immediately so the user stays in their current app while the transfer streams in the background
        finish();
    }

    @SuppressWarnings("deprecation")
    private static Uri getStreamExtra(Intent intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
        }
        return intent.getParcelableExtra(Intent.EXTRA_STREAM);
    }

    @SuppressWarnings("deprecation")
    private static ArrayList<Uri> getStreamListExtra(Intent intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri.class);
        }
        return intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
    }

    private static String queryFileName(ContentResolver cr, Uri uri) {
        try (Cursor c = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.trim().isEmpty()) return n.trim();
            }
        } catch (Exception ignored) {}
        String seg = uri.getLastPathSegment();
        return (seg != null && !seg.trim().isEmpty()) ? seg.trim() : ("shared_" + System.currentTimeMillis() + ".bin");
    }

    private static long queryFileSize(ContentResolver cr, Uri uri) {
        try (Cursor c = cr.query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) {
                return c.getLong(0);
            }
        } catch (Exception ignored) {}
        return -1L;
    }

    private static double streamUploadFile(ContentResolver cr, String host, String receiveDir, Uri uri, String name, long knownSize) throws Exception {
        String h = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
        String encodedName = URLEncoder.encode(name, "UTF-8").replace("+", "%20");
        String encodedDir = URLEncoder.encode(receiveDir != null && !receiveDir.trim().isEmpty() ? receiveDir.trim() : "Desktop", "UTF-8").replace("+", "%20");
        URL url = new URL("http://" + h + ":" + ClipboardBridgeClient.DEFAULT_PORT + "/upload-file?name=" + encodedName + "&dir=" + encodedDir);

        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        try {
            conn.setRequestMethod("PUT");
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(0); // Unlimited read timeout for huge multi-GB files
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/octet-stream");
            if (knownSize >= 0) {
                conn.setFixedLengthStreamingMode(knownSize); // 64-bit long — no 4 GB cap!
            } else {
                conn.setChunkedStreamingMode(BUFFER_SIZE);
            }

            long t0 = System.nanoTime();
            long totalBytes = 0;
            try (InputStream is = cr.openInputStream(uri);
                 OutputStream os = conn.getOutputStream()) {
                if (is == null) throw new Exception("Cannot open file");
                byte[] buf = new byte[BUFFER_SIZE];
                int n;
                while ((n = is.read(buf)) != -1) {
                    os.write(buf, 0, n);
                    totalBytes += n;
                }
                os.flush();
            }

            int code = conn.getResponseCode();
            if (code != 200) return -1.0;

            double sec = Math.max((System.nanoTime() - t0) / 1e9, 0.001);
            try (InputStream respIn = conn.getInputStream()) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] rb = new byte[4096];
                int rn;
                while ((rn = respIn.read(rb)) != -1) baos.write(rb, 0, rn);
                JSONObject obj = new JSONObject(new String(baos.toByteArray(), StandardCharsets.UTF_8));
                if (obj.has("mbps")) return obj.optDouble("mbps", (totalBytes / 1048576.0) / sec);
            } catch (Exception ignored) {}
            return (totalBytes / 1048576.0) / sec;
        } finally {
            conn.disconnect();
        }
    }
}
