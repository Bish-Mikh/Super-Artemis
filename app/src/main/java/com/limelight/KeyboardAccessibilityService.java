package com.limelight;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.PixelFormat;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import com.limelight.usb.ClipboardBridgeClient;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class KeyboardAccessibilityService extends AccessibilityService {

    // Hardware keys not intercepted during streaming
    private final static List<Integer> BLACKLIST_KEYS = Arrays.asList(
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_POWER
    );

    // Persisted across Game onPause/onStop so background multi-copy keeps working when switching apps
    private static volatile String activeBridgeHost = null;
    private static volatile boolean activeBridgeEnabled = false;
    private static volatile boolean activePermClipSet = true;
    private static volatile boolean activePermClipImg = true;

    public static void setActiveBridgeTarget(String host, boolean enabled, boolean permSet, boolean permImg) {
        activeBridgeHost = host;
        activeBridgeEnabled = enabled && host != null && !host.isEmpty();
        activePermClipSet = permSet;
        activePermClipImg = permImg;
        LimeLog.info("SA_CLIP_BG target host=" + activeBridgeHost + " enabled=" + activeBridgeEnabled);
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService bgUploadExecutor = Executors.newSingleThreadExecutor();
    private ClipboardManager clipboardManager;
    private ClipboardManager.OnPrimaryClipChangedListener bgClipListener;
    private View activeOverlayView;
    private boolean captureInFlight = false;
    private final Runnable scheduledCaptureRunnable = this::captureBackgroundClipboard;

    private boolean isGameInForeground() {
        Game g = Game.instance;
        return g != null && g.connected && g.hasWindowFocus();
    }

    private boolean isBackgroundSyncReady() {
        return activeBridgeEnabled && activeBridgeHost != null && !activeBridgeHost.isEmpty() && !isGameInForeground();
    }

    @Override
    public boolean onKeyEvent(KeyEvent event) {
        int action = event.getAction();
        int keyCode = event.getKeyCode();

        // Only intercept physical keyboard shortcuts when Game is actively focused
        if (isGameInForeground() && !BLACKLIST_KEYS.contains(keyCode)) {
            if (action == KeyEvent.ACTION_DOWN) {
                if (event.getScanCode() == 1) {
                    Game.instance.handleKeyDown(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE));
                    return true;
                }
                Game.instance.handleKeyDown(event);
                return true;
            } else if (action == KeyEvent.ACTION_UP) {
                if (event.getScanCode() == 1) {
                    Game.instance.handleKeyUp(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE));
                    return true;
                }
                Game.instance.handleKeyUp(event);
                return true;
            }
        } else if (isBackgroundSyncReady()
                && action == KeyEvent.ACTION_UP
                && event.isCtrlPressed()
                && (keyCode == KeyEvent.KEYCODE_C || keyCode == KeyEvent.KEYCODE_X)) {
            LimeLog.info("SA_CLIP_BG trigger=Ctrl+C/X");
            scheduleBackgroundClipboardRead(140);
        }

        return super.onKeyEvent(event);
    }

    @Override
    public void onServiceConnected() {
        LimeLog.info("SA_CLIP_BG KeyboardAccessibilityService connected");
        AccessibilityServiceInfo info = new AccessibilityServiceInfo();
        // Null packageNames allows observing copy triggers in other apps
        info.packageNames = null;
        info.eventTypes = AccessibilityEvent.TYPE_VIEW_CLICKED
                | AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED
                | AccessibilityEvent.TYPE_ANNOUNCEMENT;
        info.notificationTimeout = 100;
        info.flags = AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
        // Generic feedback: spoken feedback marks the service as a screen reader (upstream #609)
        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC;
        setServiceInfo(info);

        try {
            clipboardManager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboardManager != null && bgClipListener == null) {
                bgClipListener = () -> {
                    if (isBackgroundSyncReady()) {
                        LimeLog.info("SA_CLIP_BG trigger=clipListener");
                        scheduleBackgroundClipboardRead(80);
                    }
                };
                clipboardManager.addPrimaryClipChangedListener(bgClipListener);
            }
        } catch (Exception e) {
            LimeLog.warning("SA_CLIP_BG listener init err: " + e.getMessage());
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || !isBackgroundSyncReady()) return;

        int type = event.getEventType();
        if (type == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED
                || type == AccessibilityEvent.TYPE_ANNOUNCEMENT) {
            if (eventContainsAny(event, false, "copied", "clipboard", "ØªÙ… Ø§Ù„Ù†Ø³Ø®", "Ø§Ù„Ø­Ø§ÙØ¸Ø©")) {
                LimeLog.info("SA_CLIP_BG trigger=toast/announce");
                scheduleBackgroundClipboardRead(150);
            }
        } else if (type == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            if (eventContainsAny(event, true, "copy", "cut", "Ù†Ø³Ø®", "Ù‚Øµ")) {
                LimeLog.info("SA_CLIP_BG trigger=click");
                scheduleBackgroundClipboardRead(180);
            }
        }
    }

    private boolean eventContainsAny(AccessibilityEvent event, boolean shortLabelOnly, String... needles) {
        StringBuilder sb = new StringBuilder();
        List<CharSequence> texts = event.getText();
        if (texts != null) {
            for (CharSequence cs : texts) {
                if (cs != null) sb.append(' ').append(cs);
            }
        }
        CharSequence desc = event.getContentDescription();
        if (desc != null) sb.append(' ').append(desc);

        if (sb.length() == 0) {
            try {
                AccessibilityNodeInfo src = event.getSource();
                if (src != null) {
                    if (src.getText() != null) sb.append(' ').append(src.getText());
                    if (src.getContentDescription() != null) sb.append(' ').append(src.getContentDescription());
                    src.recycle();
                }
            } catch (Exception ignored) {}
        }

        String joined = sb.toString().trim().toLowerCase(Locale.ROOT);
        if (joined.isEmpty()) return false;
        if (shortLabelOnly && joined.length() > 48) return false;
        for (String needle : needles) {
            if (joined.contains(needle)) return true;
        }
        return false;
    }

    private void scheduleBackgroundClipboardRead(long delayMs) {
        mainHandler.removeCallbacks(scheduledCaptureRunnable);
        mainHandler.postDelayed(scheduledCaptureRunnable, delayMs);
    }

    private void captureBackgroundClipboard() {
        if (captureInFlight || !isBackgroundSyncReady()) return;
        if (clipboardManager == null) {
            clipboardManager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboardManager == null) return;
        }

        // Fast path: works directly if Android < 10 or READ_CLIPBOARD_IN_BACKGROUND is allowed
        try {
            ClipData direct = clipboardManager.getPrimaryClip();
            if (direct != null && direct.getItemCount() > 0) {
                LimeLog.info("SA_CLIP_BG read=direct");
                dispatchClipToBridge(direct);
                return;
            }
        } catch (Exception ignored) {}

        // Android 10-15 background path: briefly focus a 1x1 transparent TYPE_ACCESSIBILITY_OVERLAY
        // to read the clipboard and immediately remove it (zero extra permissions required).
        WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        if (wm == null) return;

        captureInFlight = true;
        final View overlay = new View(this) {
            private boolean handled = false;

            @Override
            public void onWindowFocusChanged(boolean hasWindowFocus) {
                super.onWindowFocusChanged(hasWindowFocus);
                if (hasWindowFocus && !handled) {
                    handled = true;
                    try {
                        if (clipboardManager != null) {
                            ClipData cd = clipboardManager.getPrimaryClip();
                            LimeLog.info("SA_CLIP_BG read=overlay hasClip=" + (cd != null && cd.getItemCount() > 0));
                            if (cd != null && cd.getItemCount() > 0) {
                                dispatchClipToBridge(cd);
                            }
                        }
                    } catch (Exception e) {
                        LimeLog.warning("SA_CLIP_BG overlay read err: " + e.getMessage());
                    } finally {
                        final View self = this;
                        mainHandler.post(() -> removeOverlaySafely(self));
                    }
                }
            }
        };

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                1,
                1,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM,
                PixelFormat.TRANSLUCENT
        );
        lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED;
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.x = 0;
        lp.y = 0;

        try {
            activeOverlayView = overlay;
            wm.addView(overlay, lp);
            // Failsafe cleanup so the 1x1 overlay can never linger
            mainHandler.postDelayed(() -> removeOverlaySafely(overlay), 400);
        } catch (Exception e) {
            LimeLog.warning("SA_CLIP_BG addView err: " + e.getMessage());
            activeOverlayView = null;
            captureInFlight = false;
        }
    }

    private void removeOverlaySafely(View view) {
        if (view == null) return;
        if (activeOverlayView == view) {
            activeOverlayView = null;
        }
        try {
            WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
            if (wm != null && view.isAttachedToWindow()) {
                wm.removeView(view);
            }
        } catch (Exception ignored) {}
        captureInFlight = false;
    }

    private void dispatchClipToBridge(ClipData cd) {
        final String targetHost = activeBridgeHost;
        if (!activeBridgeEnabled || targetHost == null || targetHost.isEmpty() || !activePermClipSet) return;

        ClipDescription desc = cd.getDescription();
        if (desc != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            PersistableBundle ex = desc.getExtras();
            if (ex != null && ex.getBoolean(Game.CLIPBOARD_IDENTIFIER)) {
                return; // Skip clips pulled from PC
            }
        }

        // Check image URI first
        if (activePermClipImg) {
            for (int i = 0; i < cd.getItemCount(); i++) {
                Uri u = cd.getItemAt(i).getUri();
                if (u != null) {
                    String mime = null;
                    try {
                        mime = getContentResolver().getType(u);
                    } catch (Exception ignored) {}
                    boolean looksImg = (desc != null && (desc.hasMimeType("image/*") || desc.hasMimeType("image/png") || desc.hasMimeType("image/jpeg") || desc.hasMimeType("image/webp")))
                            || (mime != null && mime.startsWith("image/"));
                    if (looksImg) {
                        final Uri finalUri = u;
                        final String finalMime = (mime != null && mime.startsWith("image/")) ? mime : "image/png";
                        bgUploadExecutor.submit(() -> {
                            try {
                                byte[] bytes = readUriBytes(finalUri);
                                if (bytes != null && bytes.length > 0) {
                                    String h = Game.sha256Short(bytes);
                                    if (!h.equals(Game.lastSyncedImageHash)) {
                                        Game.lastSyncedImageHash = h;
                                        if (ClipboardBridgeClient.sendImage(targetHost, bytes, finalMime)) {
                                            LimeLog.info("SA_CLIP_BG uploaded img bytes=" + bytes.length);
                                            Thread.sleep(160);
                                        }
                                    }
                                }
                            } catch (Exception e) {
                                LimeLog.warning("SA_CLIP_BG img upload err: " + e.getMessage());
                            }
                        });
                        return;
                    }
                }
            }
        }

        // Otherwise plain text
        CharSequence seq = cd.getItemAt(0).getText();
        if (seq != null) {
            final String text = seq.toString();
            if (!text.isEmpty()) {
                final String h = Game.sha256Short(text.getBytes(StandardCharsets.UTF_8));
                if (!h.equals(Game.lastSyncedTextHash)) {
                    Game.lastSyncedTextHash = h;
                    bgUploadExecutor.submit(() -> {
                        try {
                            boolean ok = ClipboardBridgeClient.sendText(targetHost, text);
                            LimeLog.info("SA_CLIP_BG uploaded text len=" + text.length() + " ok=" + ok);
                            if (ok) {
                                Thread.sleep(160); // Let Windows 11 Win+V register every copied item cleanly
                            }
                        } catch (Exception e) {
                            LimeLog.warning("SA_CLIP_BG text upload err: " + e.getMessage());
                        }
                    });
                }
            }
        }
    }

    private byte[] readUriBytes(Uri uri) {
        try (InputStream is = getContentResolver().openInputStream(uri)) {
            if (is == null) return null;
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int total = 0;
            int n;
            while ((n = is.read(buf)) != -1) {
                total += n;
                if (total > 18 * 1024 * 1024) return null;
                baos.write(buf, 0, n);
            }
            return baos.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public void onInterrupt() {
        removeOverlaySafely(activeOverlayView);
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        mainHandler.removeCallbacksAndMessages(null);
        removeOverlaySafely(activeOverlayView);
        if (clipboardManager != null && bgClipListener != null) {
            try {
                clipboardManager.removePrimaryClipChangedListener(bgClipListener);
            } catch (Exception ignored) {}
            bgClipListener = null;
        }
    }
}
