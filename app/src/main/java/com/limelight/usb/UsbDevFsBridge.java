package com.limelight.usb;

/**
 * JNI bridge to Linux usbdevfs ioctls on Android's UsbDeviceConnection file descriptor.
 * Enables non-root asynchronous USB/IP URB submission, reaping, and cancellation.
 */
public final class UsbDevFsBridge {
    public static final int URB_TYPE_ISO = 0;
    public static final int URB_TYPE_INTERRUPT = 1;
    public static final int URB_TYPE_CONTROL = 2;
    public static final int URB_TYPE_BULK = 3;

    static {
        System.loadLibrary("usbip_android");
    }

    public interface Callback {
        void onUrbCompleted(int seqnum, int direction, int status, int actualLength,
                            int startFrame, int numPackets, int errorCount,
                            byte[] data, int[] isoDescriptors);

        void onUrbUnlinked(int unlinkCmdSeqnum, int status);

        void onFatalError(int errno);
    }

    private UsbDevFsBridge() {}

    public static native int nativeGetSpeed(int fd);

    public static native int nativeClaimInterface(int fd, int iface);

    public static native int nativeReleaseInterface(int fd, int iface);

    public static native int nativeSetConfiguration(int fd, int configVal);

    public static native int nativeSetInterface(int fd, int iface, int altSetting);

    public static native int nativeClearHalt(int fd, int epAddr);

    public static native int nativeResetDevice(int fd);

    public static native long nativeCreateSession(int fd, Callback callback);

    public static native int nativeSubmitUrb(long handle, int seqnum, int epAddr,
                                             int urbType, int usbipFlags,
                                             int transferBufLen, int direction,
                                             byte[] setupPacket, byte[] outData,
                                             int[] isoPacketLengths);

    public static native int nativeUnlinkUrb(long handle, int unlinkSeqnum, int unlinkCmdSeqnum);

    public static native void nativeDestroySession(long handle);
}
