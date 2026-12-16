package com.limelight.usb;

import org.json.JSONObject;

import java.util.regex.Pattern;

/**
 * Capability response from ApolloVibe's GET /api/v1/usb-forwarding endpoint.
 * Token is kept only in memory and never logged or persisted.
 */
public final class UsbForwardingCapability {
    private static final int MAX_HANDSHAKE_BYTES = 4096;
    private static final Pattern HEX_64 = Pattern.compile("^[0-9a-fA-F]{64}$");

    public final boolean available;
    public final String reason;
    public final int port;
    public final String token;

    private UsbForwardingCapability(boolean available, String reason, int port, String token) {
        this.available = available;
        this.reason = reason != null ? reason : "";
        this.port = port;
        this.token = token != null ? token : "";
    }

    public static UsbForwardingCapability parse(String jsonText) {
        if (jsonText == null || jsonText.length() > MAX_HANDSHAKE_BYTES) {
            return null;
        }
        try {
            JSONObject obj = new JSONObject(jsonText);
            if (obj.optInt("version", -1) != 1 || !obj.has("enabled") || !obj.has("available")) {
                return null;
            }
            boolean enabled = obj.getBoolean("enabled");
            boolean avail = obj.getBoolean("available");
            boolean ready = enabled && avail;
            String reason = obj.optString("reason", "");
            int port = 0;
            String token = "";
            if (ready) {
                port = obj.optInt("port", -1);
                token = obj.optString("token", "");
                if (port < 1 || port > 65535 || !HEX_64.matcher(token).matches()) {
                    return null;
                }
            }
            return new UsbForwardingCapability(ready, reason, port, token);
        } catch (Exception e) {
            return null;
        }
    }

    public String describeUnavailableReason() {
        String code = reason.trim().toLowerCase();
        switch (code) {
            case "disabled":
                return "USB forwarding is disabled on the host.";
            case "forbidden":
            case "unauthorized":
                return "This device does not have USB forwarding permission on the host.";
            case "unavailable":
                return "USB forwarding is unavailable on the host (ensure usbip-win2 is installed and a stream is active).";
            default:
                return "USB forwarding is not available on this host.";
        }
    }
}
