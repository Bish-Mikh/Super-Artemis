package com.limelight.usb;

import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import com.limelight.LimeLog;
import com.limelight.nvstream.http.LimelightCryptoProvider;
import com.limelight.nvstream.http.NvHTTP;

import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Coordinates Android USB device discovery, runtime USB permission prompts,
 * ApolloVibe capability queries, and active reverse-tunnel USB/IP sessions.
 */
public final class UsbForwardingManager implements UsbIpDeviceSession.Listener {
    private static final String ACTION_USB_PERMISSION = "com.limelight.usb.USB_FORWARDING_PERMISSION";

    private static UsbForwardingManager sharedInstance;

    private final Context appContext;
    private final UsbManager usbManager;
    private volatile NvHTTP nvHttp;
    private final String host;
    private volatile X509Certificate serverCert;
    private volatile LimelightCryptoProvider cryptoProvider;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newCachedThreadPool();

    private final Map<String, UsbIpDeviceSession> activeSessions = new ConcurrentHashMap<>();
    private final Map<String, UsbForwardingCapability> pendingPermissionCaps = new ConcurrentHashMap<>();

    private volatile boolean receiverRegistered = false;
    private volatile boolean shutdownCalled = false;
    private volatile AlertDialog activeDialog;

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (ACTION_USB_PERMISSION.equals(action)) {
                UsbDevice device = getDeviceExtra(intent);
                boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                if (device == null) return;
                UsbForwardingCapability cap = pendingPermissionCaps.remove(device.getDeviceName());
                if (granted && cap != null && !shutdownCalled) {
                    startForwardingDevice(device, cap);
                } else if (!granted) {
                    showToast("USB permission denied for " + friendlyName(device));
                }
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                UsbDevice device = getDeviceExtra(intent);
                if (device != null) {
                    UsbIpDeviceSession session = activeSessions.remove(device.getDeviceName());
                    if (session != null) {
                        session.stop();
                        showToast("USB detached: " + friendlyName(device));
                    }
                }
            }
        }
    };

    public static synchronized UsbForwardingManager acquire(
            Context context, NvHTTP nvHttp, String host,
            X509Certificate serverCert, LimelightCryptoProvider cryptoProvider) {
        if (sharedInstance != null && !sharedInstance.shutdownCalled) {
            if (sharedInstance.host != null && sharedInstance.host.equals(host)) {
                sharedInstance.updateConnection(nvHttp, serverCert, cryptoProvider);
                return sharedInstance;
            }
            UsbForwardingManager prev = sharedInstance;
            sharedInstance = null;
            prev.shutdown();
        }
        sharedInstance = new UsbForwardingManager(context, nvHttp, host, serverCert, cryptoProvider);
        return sharedInstance;
    }

    public static synchronized void shutdownShared() {
        if (sharedInstance != null) {
            UsbForwardingManager inst = sharedInstance;
            sharedInstance = null;
            inst.shutdown();
        }
    }

    private void updateConnection(NvHTTP nvHttp, X509Certificate serverCert, LimelightCryptoProvider cryptoProvider) {
        this.nvHttp = nvHttp;
        this.serverCert = serverCert;
        this.cryptoProvider = cryptoProvider;
    }

    public void dismissDialog() {
        mainHandler.post(() -> {
            AlertDialog d = activeDialog;
            activeDialog = null;
            if (d != null && d.isShowing()) {
                try {
                    d.dismiss();
                } catch (Exception ignored) {}
            }
        });
    }

    public UsbForwardingManager(Context context, NvHTTP nvHttp, String host,
                                X509Certificate serverCert, LimelightCryptoProvider cryptoProvider) {
        this.appContext = context.getApplicationContext();
        this.usbManager = (UsbManager) appContext.getSystemService(Context.USB_SERVICE);
        this.nvHttp = nvHttp;
        this.host = host;
        this.serverCert = serverCert;
        this.cryptoProvider = cryptoProvider;
        registerReceiver();
    }

    @SuppressWarnings("deprecation")
    private static UsbDevice getDeviceExtra(Intent intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice.class);
        }
        return intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
    }

    private void registerReceiver() {
        if (receiverRegistered) return;
        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_USB_PERMISSION);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            appContext.registerReceiver(usbReceiver, filter);
        }
        receiverRegistered = true;
    }

    public boolean hasActiveForwards() {
        return !activeSessions.isEmpty();
    }

    public void shutdown() {
        synchronized (UsbForwardingManager.class) {
            if (sharedInstance == this) {
                sharedInstance = null;
            }
        }
        if (shutdownCalled) return;
        shutdownCalled = true;

        mainHandler.post(() -> {
            AlertDialog d = activeDialog;
            activeDialog = null;
            if (d != null && d.isShowing()) {
                d.dismiss();
            }
        });

        for (UsbIpDeviceSession session : new ArrayList<>(activeSessions.values())) {
            session.stop();
        }
        activeSessions.clear();
        pendingPermissionCaps.clear();

        if (receiverRegistered) {
            try {
                appContext.unregisterReceiver(usbReceiver);
            } catch (Exception ignored) {}
            receiverRegistered = false;
        }
        executor.shutdownNow();
    }

    public void showDevicePickerDialog(Context dialogContext) {
        if (shutdownCalled || usbManager == null) return;

        showToast("Checking host USB forwarding...");
        executor.execute(() -> {
            UsbForwardingCapability cap = null;
            String fetchError = null;
            try {
                String json = nvHttp.getUsbForwardingCapability();
                cap = UsbForwardingCapability.parse(json);
                if (cap == null) {
                    fetchError = "Host did not return a valid USB forwarding response.";
                }
            } catch (Exception e) {
                LimeLog.warning("USB capability fetch failed: " + e.getMessage());
                fetchError = "Host does not support USB forwarding (requires ApolloVibe).";
            }

            final UsbForwardingCapability finalCap = cap;
            final String finalErr = fetchError;
            mainHandler.post(() -> {
                if (shutdownCalled) return;
                presentDialog(dialogContext, finalCap, finalErr);
            });
        });
    }

    private void presentDialog(Context dialogContext, UsbForwardingCapability cap, String fetchError) {
        if (activeDialog != null && activeDialog.isShowing()) {
            activeDialog.dismiss();
        }

        AlertDialog.Builder builder = new AlertDialog.Builder(dialogContext);
        builder.setTitle("USB Devices");

        if (fetchError != null || cap == null || !cap.available) {
            String msg = (fetchError != null)
                    ? fetchError
                    : (cap != null ? cap.describeUnavailableReason() : "USB forwarding unavailable.");
            builder.setMessage(msg);
            builder.setPositiveButton("Close", null);
            activeDialog = builder.show();
            return;
        }

        List<UsbDevice> devices = listCandidateDevices();
        if (devices.isEmpty()) {
            builder.setMessage("No USB devices connected to this Android device.\n\nPlug in a USB flash drive, controller, mouse, keyboard, or audio device via USB-C and tap Refresh.");
            builder.setPositiveButton("Refresh", (d, w) -> showDevicePickerDialog(dialogContext));
            builder.setNegativeButton("Close", null);
            activeDialog = builder.show();
            return;
        }

        CharSequence[] items = new CharSequence[devices.size()];
        for (int i = 0; i < devices.size(); i++) {
            UsbDevice dev = devices.get(i);
            boolean forwarded = activeSessions.containsKey(dev.getDeviceName());
            String vidPid = String.format(Locale.US, "%04X:%04X", dev.getVendorId(), dev.getProductId());
            String status = forwarded ? " [Forwarded — tap to detach]" : " [Tap to forward]";
            items[i] = friendlyName(dev) + " (" + vidPid + ")" + status;
        }

        builder.setItems(items, (dialog, which) -> {
            UsbDevice chosen = devices.get(which);
            if (activeSessions.containsKey(chosen.getDeviceName())) {
                detachDevice(chosen);
            } else {
                requestAndForwardDevice(chosen, cap);
            }
        });

        builder.setPositiveButton("Refresh", (d, w) -> showDevicePickerDialog(dialogContext));
        if (!activeSessions.isEmpty()) {
            builder.setNeutralButton("Detach All", (d, w) -> {
                for (UsbIpDeviceSession s : new ArrayList<>(activeSessions.values())) {
                    s.stop();
                }
                activeSessions.clear();
                showToast("All forwarded USB devices detached.");
            });
        }
        builder.setNegativeButton("Close", null);
        activeDialog = builder.show();
    }

    private List<UsbDevice> listCandidateDevices() {
        HashMap<String, UsbDevice> map = usbManager.getDeviceList();
        List<UsbDevice> result = new ArrayList<>();
        if (map != null) {
            for (UsbDevice dev : map.values()) {
                if (dev.getDeviceClass() == UsbConstants.USB_CLASS_HUB) {
                    continue;
                }
                result.add(dev);
            }
        }
        Collections.sort(result, Comparator.comparing(UsbForwardingManager::friendlyName));
        return result;
    }

    private void requestAndForwardDevice(UsbDevice device, UsbForwardingCapability cap) {
        if (usbManager.hasPermission(device)) {
            startForwardingDevice(device, cap);
            return;
        }
        pendingPermissionCaps.put(device.getDeviceName(), cap);
        Intent permIntent = new Intent(ACTION_USB_PERMISSION);
        permIntent.setPackage(appContext.getPackageName());
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            flags |= PendingIntent.FLAG_MUTABLE;
        }
        PendingIntent pi = PendingIntent.getBroadcast(appContext, device.getDeviceId(), permIntent, flags);
        usbManager.requestPermission(device, pi);
    }

    private void startForwardingDevice(UsbDevice device, UsbForwardingCapability cap) {
        if (activeSessions.containsKey(device.getDeviceName())) {
            return;
        }
        UsbDeviceConnection conn = usbManager.openDevice(device);
        if (conn == null) {
            showToast("Failed to open USB device: " + friendlyName(device));
            return;
        }

        int[] busDev = parseBusAndDev(device);
        String busId = busDev[0] + "-" + busDev[1];

        UsbIpDeviceSession session = new UsbIpDeviceSession(
                device, conn, host, cap.port, cap.token,
                busId, busDev[0], busDev[1],
                serverCert, cryptoProvider, this);

        activeSessions.put(device.getDeviceName(), session);
        showToast("Forwarding " + friendlyName(device) + "...");
        session.start();
    }

    private void detachDevice(UsbDevice device) {
        UsbIpDeviceSession session = activeSessions.remove(device.getDeviceName());
        if (session != null) {
            session.stop();
            showToast("Detached " + friendlyName(device));
        }
    }

    private static int[] parseBusAndDev(UsbDevice device) {
        String name = device.getDeviceName();
        if (name != null) {
            String[] parts = name.split("/");
            if (parts.length >= 2) {
                try {
                    int bus = Integer.parseInt(parts[parts.length - 2]);
                    int dev = Integer.parseInt(parts[parts.length - 1]);
                    if (bus >= 1 && dev >= 1) {
                        return new int[] { bus, dev };
                    }
                } catch (NumberFormatException ignored) {}
            }
        }
        int devNum = Math.max(1, (device.getDeviceId() & 0xFF));
        return new int[] { 1, devNum };
    }

    private static String friendlyName(UsbDevice device) {
        String product = device.getProductName();
        String mfg = device.getManufacturerName();
        if (product != null && !product.trim().isEmpty()) {
            if (mfg != null && !mfg.trim().isEmpty() && !product.toLowerCase(Locale.US).contains(mfg.trim().toLowerCase(Locale.US))) {
                return mfg.trim() + " " + product.trim();
            }
            return product.trim();
        }
        if (mfg != null && !mfg.trim().isEmpty()) {
            return mfg.trim() + " USB Device";
        }
        return "USB Device " + String.format(Locale.US, "%04X:%04X", device.getVendorId(), device.getProductId());
    }

    private void showToast(String msg) {
        mainHandler.post(() -> Toast.makeText(appContext, msg, Toast.LENGTH_SHORT).show());
    }

    @Override
    public void onForwardingStarted(UsbIpDeviceSession session) {
        showToast("USB attached on PC: " + friendlyName(session.getDevice()));
    }

    @Override
    public void onSessionEnded(UsbIpDeviceSession session, String errorMessage) {
        activeSessions.remove(session.getDevice().getDeviceName(), session);
        if (errorMessage != null && !errorMessage.isEmpty() && !shutdownCalled) {
            showToast("USB forwarding ended: " + errorMessage);
        }
    }
}
