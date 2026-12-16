package com.limelight.usb;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.os.Looper;

import com.limelight.LimeLog;
import com.limelight.nvstream.http.LimelightCryptoProvider;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509KeyManager;
import javax.net.ssl.X509TrustManager;

/**
 * Owns one forwarded Android USB device: establishes the mutual-TLS reverse tunnel
 * to ApolloVibe, completes the JSON handshake, answers USB/IP OP_REQ_IMPORT, and
 * pumps asynchronous URBs between ApolloVibe (usbip-win2) and Android's usbdevfs fd.
 */
public final class UsbIpDeviceSession implements UsbDevFsBridge.Callback {
    private static final int USBIP_VERSION = 0x0111;
    private static final int OP_REQ_IMPORT = 0x8003;
    private static final int OP_REP_IMPORT = 0x0003;
    private static final int OP_REQ_DEVLIST = 0x8005;
    private static final int OP_REP_DEVLIST = 0x0005;

    private static final int USBIP_CMD_SUBMIT = 0x00000001;
    private static final int USBIP_CMD_UNLINK = 0x00000002;
    private static final int USBIP_RET_SUBMIT = 0x00000003;
    private static final int USBIP_RET_UNLINK = 0x00000004;

    private static final int MAX_HANDSHAKE_BYTES = 4096;
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int HANDSHAKE_TIMEOUT_MS = 16_000;

    public interface Listener {
        void onForwardingStarted(UsbIpDeviceSession session);
        void onSessionEnded(UsbIpDeviceSession session, String errorMessage);
    }

    private final UsbDevice device;
    private final UsbDeviceConnection connection;
    private final String host;
    private final int port;
    private final String token;
    private final String busId;
    private final int busNum;
    private final int devNum;
    private final X509Certificate pinnedServerCert;
    private final LimelightCryptoProvider cryptoProvider;
    private final Listener listener;

    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private final Object writeLock = new Object();
    private final Set<Integer> claimedInterfaces = new HashSet<>();
    private final Map<Integer, Integer> endpointTypes = new HashMap<>();

    private volatile SSLSocket sslSocket;
    private volatile DataOutputStream outStream;
    private volatile long nativeHandle = 0;
    private volatile Thread workerThread;

    private int bcdDevice = 0x0100;
    private int activeConfigValue = 1;
    private int numConfigurations = 1;
    private int numInterfaces = 1;
    private int deviceSpeed = 2;

    public UsbIpDeviceSession(UsbDevice device, UsbDeviceConnection connection,
                              String host, int port, String token,
                              String busId, int busNum, int devNum,
                              X509Certificate pinnedServerCert,
                              LimelightCryptoProvider cryptoProvider,
                              Listener listener) {
        this.device = device;
        this.connection = connection;
        this.host = host;
        this.port = port;
        this.token = token;
        this.busId = busId;
        this.busNum = busNum;
        this.devNum = devNum;
        this.pinnedServerCert = pinnedServerCert;
        this.cryptoProvider = cryptoProvider;
        this.listener = listener;
    }

    public UsbDevice getDevice() {
        return device;
    }

    public String getBusId() {
        return busId;
    }

    public void start() {
        workerThread = new Thread(this::runSession, "UsbIp-" + busId);
        workerThread.setPriority(Thread.NORM_PRIORITY + 1);
        workerThread.start();
    }

    public void stop() {
        if (!stopped.compareAndSet(false, true)) {
            return;
        }
        Thread t = workerThread;
        if (t != null && t != Thread.currentThread()) {
            t.interrupt();
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Thread cleanup = new Thread(this::cleanupResources, "UsbIpCleanup-" + busId);
            cleanup.setDaemon(true);
            cleanup.start();
        } else {
            cleanupResources();
        }
    }

    private void cleanupResources() {
        long h = nativeHandle;
        nativeHandle = 0;
        if (h != 0) {
            UsbDevFsBridge.nativeDestroySession(h);
        }

        int fd = connection.getFileDescriptor();
        synchronized (claimedInterfaces) {
            if (fd >= 0) {
                for (int ifaceNum : claimedInterfaces) {
                    UsbDevFsBridge.nativeReleaseInterface(fd, ifaceNum);
                }
            }
            claimedInterfaces.clear();
        }

        SSLSocket s = sslSocket;
        sslSocket = null;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {}
        }

        try {
            connection.close();
        } catch (Exception ignored) {}
    }

    private void runSession() {
        String errorMessage = null;
        try {
            int fd = connection.getFileDescriptor();
            if (fd < 0) {
                throw new IOException("Invalid USB file descriptor.");
            }

            parseDescriptors(fd);
            claimAllInterfaces(fd);

            SSLSocket socket = connectAndAuthenticate();
            this.sslSocket = socket;
            InputStream rawIn = socket.getInputStream();
            this.outStream = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream(), 262144));

            // Send ApolloVibe reverse-tunnel handshake line
            JSONObject req = new JSONObject();
            req.put("op", "forward");
            req.put("token", token);
            req.put("busid", busId);
            byte[] reqBytes = (req.toString() + "\n").getBytes(StandardCharsets.UTF_8);
            synchronized (writeLock) {
                outStream.write(reqBytes);
                outStream.flush();
            }

            // Read exactly one handshake response line without over-buffering USB/IP bytes
            String replyLine = readLineExact(rawIn, MAX_HANDSHAKE_BYTES);
            JSONObject reply = new JSONObject(replyLine);
            String op = reply.optString("op", "");
            if (!"ready".equals(op)) {
                String reason = reply.optString("reason", "host rejected forwarding");
                throw new IOException("Host rejected USB tunnel: " + reason);
            }

            // Tunnel is ready: disable read timeout (idle USB devices are normal)
            socket.setSoTimeout(0);
            if (listener != null) {
                listener.onForwardingStarted(this);
            }

            // Handle USB/IP import handshake before entering URB PDU mode
            DataInputStream dataIn = new DataInputStream(new BufferedInputStream(rawIn, 262144));
            handleImportPhase(dataIn);

            // Start native asynchronous URB reaper thread
            long h = UsbDevFsBridge.nativeCreateSession(fd, this);
            if (h == 0) {
                throw new IOException("Failed to initialize native usbdevfs session.");
            }
            this.nativeHandle = h;

            // Pump USB/IP URB commands from host
            runUrbLoop(dataIn, fd);
        } catch (EOFException e) {
            if (!stopped.get()) {
                LimeLog.info("USB/IP tunnel closed by host for " + busId);
            }
        } catch (Exception e) {
            if (!stopped.get()) {
                LimeLog.warning("USB/IP session error for " + busId + ": " + e.getMessage());
                errorMessage = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            }
        } finally {
            stopped.set(true);
            cleanupResources();
            if (listener != null) {
                listener.onSessionEnded(this, errorMessage);
            }
        }
    }

    private SSLSocket connectAndAuthenticate() throws Exception {
        if (pinnedServerCert == null) {
            throw new IOException("Host certificate is not pinned; pair with host first.");
        }

        X509KeyManager km = new X509KeyManager() {
            @Override public String chooseClientAlias(String[] keyTypes, Principal[] issuers, Socket socket) {
                return "Limelight-RSA";
            }
            @Override public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
                return null;
            }
            @Override public X509Certificate[] getCertificateChain(String alias) {
                return new X509Certificate[] { cryptoProvider.getClientCertificate() };
            }
            @Override public String[] getClientAliases(String keyType, Principal[] issuers) {
                return null;
            }
            @Override public PrivateKey getPrivateKey(String alias) {
                return cryptoProvider.getClientPrivateKey();
            }
            @Override public String[] getServerAliases(String keyType, Principal[] issuers) {
                return null;
            }
        };

        X509TrustManager tm = new X509TrustManager() {
            @Override public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
            @Override public void checkClientTrusted(X509Certificate[] certs, String authType) {
                throw new IllegalStateException("Client trust check not supported");
            }
            @Override public void checkServerTrusted(X509Certificate[] certs, String authType) throws CertificateException {
                if (certs == null || certs.length != 1 || !certs[0].equals(pinnedServerCert)) {
                    throw new CertificateException("Host certificate mismatch");
                }
            }
        };

        SSLContext ctx = SSLContext.getInstance("TLSv1.2");
        ctx.init(new KeyManager[] { km }, new TrustManager[] { tm }, new SecureRandom());
        SSLSocketFactory factory = ctx.getSocketFactory();

        SSLSocket socket = (SSLSocket) factory.createSocket();
        socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
        socket.setTcpNoDelay(true);
        socket.setKeepAlive(true);
        try {
            socket.setSendBufferSize(512 * 1024);
            socket.setReceiveBufferSize(512 * 1024);
        } catch (Exception ignored) {}
        socket.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
        socket.startHandshake();
        return socket;
    }

    private static String readLineExact(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        while (true) {
            int b = in.read();
            if (b < 0) {
                throw new EOFException("Connection closed during USB tunnel handshake.");
            }
            if (b == '\n') {
                return baos.toString(StandardCharsets.UTF_8.name()).trim();
            }
            if (baos.size() >= maxBytes) {
                throw new IOException("Host sent oversized handshake line.");
            }
            baos.write(b);
        }
    }

    private void parseDescriptors(int fd) {
        deviceSpeed = UsbDevFsBridge.nativeGetSpeed(fd);
        numInterfaces = Math.max(1, device.getInterfaceCount());
        numConfigurations = Math.max(1, device.getConfigurationCount());
        if (device.getConfigurationCount() > 0) {
            activeConfigValue = device.getConfiguration(0).getId();
        }

        byte[] raw = connection.getRawDescriptors();
        if (raw != null && raw.length >= 18 && (raw[1] & 0xFF) == 0x01) {
            int bcdUsb = (raw[2] & 0xFF) | ((raw[3] & 0xFF) << 8);
            if (deviceSpeed <= 2) {
                if (bcdUsb >= 0x0300) {
                    deviceSpeed = 5; // USB_SPEED_SUPER
                } else if (bcdUsb >= 0x0200) {
                    deviceSpeed = 3; // USB_SPEED_HIGH
                }
            }
            bcdDevice = (raw[12] & 0xFF) | ((raw[13] & 0xFF) << 8);
            numConfigurations = Math.max(1, raw[17] & 0xFF);

            // Walk descriptors for first configuration descriptor (type 0x02)
            int off = raw[0] & 0xFF;
            while (off + 2 <= raw.length) {
                int len = raw[off] & 0xFF;
                int type = raw[off + 1] & 0xFF;
                if (len < 2 || off + len > raw.length) break;
                if (type == 0x02 && len >= 6) {
                    numInterfaces = raw[off + 4] & 0xFF;
                    activeConfigValue = raw[off + 5] & 0xFF;
                    break;
                }
                off += len;
            }
        }

        refreshEndpointMap();
    }

    private void refreshEndpointMap() {
        synchronized (endpointTypes) {
            endpointTypes.clear();
            for (int i = 0; i < device.getInterfaceCount(); i++) {
                UsbInterface iface = device.getInterface(i);
                for (int e = 0; e < iface.getEndpointCount(); e++) {
                    UsbEndpoint ep = iface.getEndpoint(e);
                    int addr = ep.getAddress();
                    int urbType;
                    switch (ep.getType()) {
                        case UsbConstants.USB_ENDPOINT_XFER_ISOC:
                            urbType = UsbDevFsBridge.URB_TYPE_ISO;
                            break;
                        case UsbConstants.USB_ENDPOINT_XFER_INT:
                            urbType = UsbDevFsBridge.URB_TYPE_INTERRUPT;
                            break;
                        case UsbConstants.USB_ENDPOINT_XFER_CONTROL:
                            urbType = UsbDevFsBridge.URB_TYPE_CONTROL;
                            break;
                        case UsbConstants.USB_ENDPOINT_XFER_BULK:
                        default:
                            urbType = UsbDevFsBridge.URB_TYPE_BULK;
                            break;
                    }
                    endpointTypes.put(addr, urbType);
                }
            }
        }
    }

    private void claimAllInterfaces(int fd) {
        synchronized (claimedInterfaces) {
            Set<Integer> uniqueIfaces = new HashSet<>();
            for (int i = 0; i < device.getInterfaceCount(); i++) {
                uniqueIfaces.add(device.getInterface(i).getId());
            }
            for (int ifaceNum : uniqueIfaces) {
                int rc = UsbDevFsBridge.nativeClaimInterface(fd, ifaceNum);
                if (rc == 0) {
                    claimedInterfaces.add(ifaceNum);
                } else {
                    LimeLog.warning("USB claimInterface(" + ifaceNum + ") returned " + rc);
                }
            }
        }
    }

    private void releaseAllInterfaces(int fd) {
        synchronized (claimedInterfaces) {
            for (int ifaceNum : claimedInterfaces) {
                UsbDevFsBridge.nativeReleaseInterface(fd, ifaceNum);
            }
            claimedInterfaces.clear();
        }
    }

    private void handleImportPhase(DataInputStream in) throws IOException {
        while (!stopped.get()) {
            int version = in.readUnsignedShort();
            int command = in.readUnsignedShort();
            int status = in.readInt();

            if (version != USBIP_VERSION) {
                throw new IOException("Unsupported USB/IP version: 0x" + Integer.toHexString(version));
            }

            if (command == OP_REQ_IMPORT) {
                byte[] reqBusIdBytes = new byte[32];
                in.readFully(reqBusIdBytes);
                String reqBusId = extractCString(reqBusIdBytes);

                boolean match = busId.equals(reqBusId);
                synchronized (writeLock) {
                    outStream.writeShort(USBIP_VERSION);
                    outStream.writeShort(OP_REP_IMPORT);
                    if (match) {
                        outStream.writeInt(0);
                        writeUsbDeviceStruct(outStream);
                    } else {
                        outStream.writeInt(1); // error
                    }
                    outStream.flush();
                }
                if (!match) {
                    throw new IOException("Host requested unexpected busid: " + reqBusId);
                }
                return; // Transition to URB PDU mode
            } else if (command == OP_REQ_DEVLIST) {
                synchronized (writeLock) {
                    outStream.writeShort(USBIP_VERSION);
                    outStream.writeShort(OP_REP_DEVLIST);
                    outStream.writeInt(0);
                    outStream.writeInt(1); // 1 exported device
                    writeUsbDeviceStruct(outStream);
                    // Append interface descriptors (4 bytes each)
                    Set<Integer> seenIfaces = new HashSet<>();
                    for (int i = 0; i < device.getInterfaceCount(); i++) {
                        UsbInterface iface = device.getInterface(i);
                        if (seenIfaces.add(iface.getId())) {
                            outStream.writeByte(iface.getInterfaceClass());
                            outStream.writeByte(iface.getInterfaceSubclass());
                            outStream.writeByte(iface.getInterfaceProtocol());
                            outStream.writeByte(0); // padding
                        }
                    }
                    outStream.flush();
                }
            } else {
                throw new IOException("Unexpected USB/IP op during import: 0x" + Integer.toHexString(command));
            }
        }
    }

    private void writeUsbDeviceStruct(DataOutputStream out) throws IOException {
        // 312 bytes total: path[256] + busid[32] + busnum(4) + devnum(4) + speed(4)
        // + idVendor(2) + idProduct(2) + bcdDevice(2) + 6 bytes
        writeFixedString(out, "/sys/devices/platform/android-usb/" + busId, 256);
        writeFixedString(out, busId, 32);
        out.writeInt(busNum);
        out.writeInt(devNum);
        out.writeInt(deviceSpeed);
        out.writeShort(device.getVendorId() & 0xFFFF);
        out.writeShort(device.getProductId() & 0xFFFF);
        out.writeShort(bcdDevice & 0xFFFF);
        out.writeByte(device.getDeviceClass() & 0xFF);
        out.writeByte(device.getDeviceSubclass() & 0xFF);
        out.writeByte(device.getDeviceProtocol() & 0xFF);
        out.writeByte(activeConfigValue & 0xFF);
        out.writeByte(numConfigurations & 0xFF);
        out.writeByte(numInterfaces & 0xFF);
    }

    private static void writeFixedString(DataOutputStream out, String s, int len) throws IOException {
        byte[] buf = new byte[len];
        byte[] src = s.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(src, 0, buf, 0, Math.min(src.length, len - 1));
        out.write(buf);
    }

    private static String extractCString(byte[] bytes) {
        int len = 0;
        while (len < bytes.length && bytes[len] != 0) len++;
        return new String(bytes, 0, len, StandardCharsets.US_ASCII);
    }

    private void runUrbLoop(DataInputStream in, int fd) throws IOException {
        byte[] setup = new byte[8];
        while (!stopped.get()) {
            int command = in.readInt();
            int seqnum = in.readInt();
            int devid = in.readInt();
            int direction = in.readInt();
            int ep = in.readInt();

            if (command == USBIP_CMD_SUBMIT) {
                int transferFlags = in.readInt();
                int transferBufferLength = in.readInt();
                int startFrame = in.readInt();
                int numberOfPackets = in.readInt();
                int interval = in.readInt();
                in.readFully(setup);

                byte[] outData = null;
                if (direction == 0 && transferBufferLength > 0) {
                    outData = new byte[transferBufferLength];
                    in.readFully(outData);
                }

                int[] isoLengths = null;
                if (numberOfPackets > 0 && numberOfPackets != -1) {
                    isoLengths = new int[numberOfPackets];
                    for (int i = 0; i < numberOfPackets; i++) {
                        in.readInt(); // offset
                        isoLengths[i] = in.readInt(); // length
                        in.readInt(); // actual_length
                        in.readInt(); // status
                    }
                }

                if (ep == 0 && handleSpecialControlRequest(fd, seqnum, setup)) {
                    continue;
                }

                int epAddr = (ep & 0x0F) | (direction == 1 ? 0x80 : 0x00);
                int urbType;
                if (ep == 0) {
                    urbType = UsbDevFsBridge.URB_TYPE_CONTROL;
                } else {
                    Integer mapped;
                    synchronized (endpointTypes) {
                        mapped = endpointTypes.get(epAddr);
                    }
                    if (mapped != null) {
                        urbType = mapped;
                    } else if (isoLengths != null && isoLengths.length > 0) {
                        urbType = UsbDevFsBridge.URB_TYPE_ISO;
                    } else {
                        urbType = UsbDevFsBridge.URB_TYPE_BULK;
                    }
                }

                long h = nativeHandle;
                if (h == 0) break;

                int rc = UsbDevFsBridge.nativeSubmitUrb(
                        h, seqnum, epAddr, urbType, transferFlags,
                        transferBufferLength, direction,
                        ep == 0 ? setup : null, outData, isoLengths);
                if (rc < 0) {
                    sendRetSubmit(seqnum, direction, rc, 0, 0, 0, 0, null, null);
                }
            } else if (command == USBIP_CMD_UNLINK) {
                int unlinkSeqnum = in.readInt();
                in.skipBytes(24);
                long h = nativeHandle;
                int discarded = (h != 0) ? UsbDevFsBridge.nativeUnlinkUrb(h, unlinkSeqnum, seqnum) : 0;
                if (discarded == 0) {
                    // Already completed or not found
                    sendRetUnlink(seqnum, 0);
                }
            } else {
                throw new IOException("Unknown USB/IP command: 0x" + Integer.toHexString(command));
            }
        }
    }

    /**
     * Handles standard USB control requests that Linux usbdevfs requires via dedicated ioctls
     * instead of raw USBDEVFS_URB_TYPE_CONTROL.
     */
    private boolean handleSpecialControlRequest(int fd, int seqnum, byte[] setup) throws IOException {
        int bmRequestType = setup[0] & 0xFF;
        int bRequest = setup[1] & 0xFF;
        int wValue = (setup[2] & 0xFF) | ((setup[3] & 0xFF) << 8);
        int wIndex = (setup[4] & 0xFF) | ((setup[5] & 0xFF) << 8);

        // SET_CONFIGURATION
        if (bmRequestType == 0x00 && bRequest == 0x09) {
            int rc = 0;
            if (wValue != activeConfigValue) {
                releaseAllInterfaces(fd);
                rc = UsbDevFsBridge.nativeSetConfiguration(fd, wValue);
                if (rc == 0) {
                    activeConfigValue = wValue;
                }
                claimAllInterfaces(fd);
            }
            sendRetSubmit(seqnum, 0, rc, 0, 0, 0, 0, null, null);
            return true;
        }

        // SET_INTERFACE
        if (bmRequestType == 0x01 && bRequest == 0x0B) {
            int rc = UsbDevFsBridge.nativeSetInterface(fd, wIndex, wValue);
            sendRetSubmit(seqnum, 0, rc, 0, 0, 0, 0, null, null);
            return true;
        }

        // CLEAR_FEATURE(ENDPOINT_HALT)
        if (bmRequestType == 0x02 && bRequest == 0x01 && wValue == 0x0000) {
            int rc = UsbDevFsBridge.nativeClearHalt(fd, wIndex);
            sendRetSubmit(seqnum, 0, rc, 0, 0, 0, 0, null, null);
            return true;
        }

        return false;
    }

    private void sendRetSubmit(int seqnum, int direction, int status, int actualLength,
                               int startFrame, int numPackets, int errorCount,
                               byte[] data, int[] isoDescriptors) {
        if (stopped.get()) return;
        DataOutputStream out = this.outStream;
        if (out == null) return;
        try {
            synchronized (writeLock) {
                out.writeInt(USBIP_RET_SUBMIT);
                out.writeInt(seqnum);
                out.writeInt(0); // devid
                out.writeInt(0); // direction (0 in RET_SUBMIT per spec)
                out.writeInt(0); // ep (0 in RET_SUBMIT per spec)
                out.writeInt(status);
                out.writeInt(actualLength);
                out.writeInt(startFrame);
                out.writeInt(numPackets);
                out.writeInt(errorCount);
                out.writeLong(0L); // 8-byte padding

                if (direction == 1 && data != null && data.length > 0) {
                    out.write(data);
                }
                if (numPackets > 0 && isoDescriptors != null && isoDescriptors.length >= numPackets * 4) {
                    for (int i = 0; i < numPackets; i++) {
                        out.writeInt(isoDescriptors[i * 4 + 0]); // offset
                        out.writeInt(isoDescriptors[i * 4 + 1]); // length
                        out.writeInt(isoDescriptors[i * 4 + 2]); // actual_length
                        out.writeInt(isoDescriptors[i * 4 + 3]); // status
                    }
                }
                out.flush();
            }
        } catch (IOException e) {
            if (!stopped.get()) {
                LimeLog.warning("USB/IP write error for " + busId + ": " + e.getMessage());
                stop();
            }
        }
    }

    private void sendRetUnlink(int unlinkCmdSeqnum, int status) {
        if (stopped.get()) return;
        DataOutputStream out = this.outStream;
        if (out == null) return;
        try {
            synchronized (writeLock) {
                out.writeInt(USBIP_RET_UNLINK);
                out.writeInt(unlinkCmdSeqnum);
                out.writeInt(0);
                out.writeInt(0);
                out.writeInt(0);
                out.writeInt(status);
                out.writeLong(0L);
                out.writeLong(0L);
                out.writeLong(0L);
                out.flush();
            }
        } catch (IOException e) {
            if (!stopped.get()) {
                stop();
            }
        }
    }

    @Override
    public void onUrbCompleted(int seqnum, int direction, int status, int actualLength,
                               int startFrame, int numPackets, int errorCount,
                               byte[] data, int[] isoDescriptors) {
        sendRetSubmit(seqnum, direction, status, actualLength, startFrame, numPackets, errorCount, data, isoDescriptors);
    }

    @Override
    public void onUrbUnlinked(int unlinkCmdSeqnum, int status) {
        sendRetUnlink(unlinkCmdSeqnum, status);
    }

    @Override
    public void onFatalError(int errno) {
        if (!stopped.get()) {
            LimeLog.warning("USB device fatal error (errno=" + errno + ") on " + busId);
            stop();
        }
    }
}
