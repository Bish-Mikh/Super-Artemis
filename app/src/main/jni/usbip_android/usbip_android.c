#include <jni.h>
#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/usbdevice_fs.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>

#define LOG_TAG "UsbIpAndroid"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#ifndef USBDEVFS_GET_SPEED
#define USBDEVFS_GET_SPEED _IO('U', 31)
#endif

#ifndef USBDEVFS_DISCONNECT_CLAIM
struct usbdevfs_disconnect_claim_compat {
    unsigned int interface;
    unsigned int flags;
    char driver[256];
};
#define USBDEVFS_DISCONNECT_CLAIM _IOR('U', 27, struct usbdevfs_disconnect_claim_compat)
#define USBDEVFS_DISCONNECT_CLAIM_IF_DRIVER 0x01
#define USBDEVFS_DISCONNECT_CLAIM_EXCEPT_DRIVER 0x02
#endif

typedef struct ActiveUrb {
    struct usbdevfs_urb *urb;
    uint8_t *buffer;
    int seqnum;
    int direction;          /* 0 = OUT, 1 = IN */
    int is_control;
    int is_iso;
    int num_iso_packets;
    int unlinked;
    int unlink_cmd_seqnum;
    struct ActiveUrb *next;
} ActiveUrb;

typedef struct NativeSession {
    JavaVM *jvm;
    jobject callback;       /* global ref */
    jmethodID on_urb_completed;
    jmethodID on_urb_unlinked;
    jmethodID on_fatal_error;
    int fd;
    volatile int closing;
    pthread_mutex_t lock;
    pthread_t reaper_thread;
    int reaper_started;
    ActiveUrb *active_head;
} NativeSession;

static void free_active_urb(ActiveUrb *node) {
    if (!node) return;
    if (node->buffer) free(node->buffer);
    if (node->urb) free(node->urb);
    free(node);
}

static ActiveUrb *pop_active_urb_locked(NativeSession *s, struct usbdevfs_urb *target) {
    ActiveUrb **pp = &s->active_head;
    while (*pp) {
        if ((*pp)->urb == target) {
            ActiveUrb *found = *pp;
            *pp = found->next;
            found->next = NULL;
            return found;
        }
        pp = &(*pp)->next;
    }
    return NULL;
}

static void *reaper_thread_fn(void *arg) {
    NativeSession *s = (NativeSession *)arg;
    JNIEnv *env = NULL;
    if ((*s->jvm)->AttachCurrentThread(s->jvm, &env, NULL) != JNI_OK) {
        LOGE("Failed to attach reaper thread to JVM");
        return NULL;
    }

    while (1) {
        struct usbdevfs_urb *reaped = NULL;
        int rc = ioctl(s->fd, USBDEVFS_REAPURB, &reaped);
        if (rc < 0) {
            int err = errno;
            if (err == EINTR) {
                continue;
            }
            if (err == EAGAIN) {
                usleep(500);
                continue;
            }
            if (s->closing) {
                break;
            }
            if (err == ENODEV || err == EBADF || err == ESHUTDOWN) {
                LOGW("USB device disconnected during REAPURB (errno=%d)", err);
                (*env)->CallVoidMethod(env, s->callback, s->on_fatal_error, err);
                if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
                break;
            }
            LOGW("REAPURB returned errno=%d", err);
            usleep(1000);
            continue;
        }

        if (!reaped) continue;

        pthread_mutex_lock(&s->lock);
        ActiveUrb *node = pop_active_urb_locked(s, reaped);
        int closing = s->closing;
        pthread_mutex_unlock(&s->lock);

        if (!node) {
            continue;
        }

        if (closing) {
            free_active_urb(node);
            continue;
        }

        if (node->unlinked) {
            /* Report USBIP_RET_UNLINK with -ECONNRESET (-104) */
            (*env)->CallVoidMethod(env, s->callback, s->on_urb_unlinked,
                                   (jint)node->unlink_cmd_seqnum, (jint)-104);
            if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
            free_active_urb(node);
            continue;
        }

        int status = reaped->status;
        int actual_len = reaped->actual_length;
        int start_frame = reaped->start_frame;
        int num_packets = node->is_iso ? reaped->number_of_packets : 0;
        int error_count = reaped->error_count;

        jbyteArray data_arr = NULL;
        jintArray iso_desc_arr = NULL;

        if (node->direction == 1 && node->buffer != NULL) {
            if (node->is_control) {
                /* For CONTROL URBs, usbdevfs puts 8-byte setup at offset 0 and data at offset 8 */
                int copy_len = actual_len;
                int max_data = reaped->buffer_length - 8;
                if (copy_len < 0) copy_len = 0;
                if (copy_len > max_data) copy_len = max_data;
                if (copy_len > 0) {
                    data_arr = (*env)->NewByteArray(env, copy_len);
                    if (data_arr) {
                        (*env)->SetByteArrayRegion(env, data_arr, 0, copy_len,
                                                   (const jbyte *)(node->buffer + 8));
                    }
                }
            } else if (node->is_iso) {
                /* Pack ISO IN data tightly per usbip spec: sum of actual_lengths or full buffer */
                int total_len = reaped->buffer_length;
                if (total_len > 0) {
                    data_arr = (*env)->NewByteArray(env, total_len);
                    if (data_arr) {
                        (*env)->SetByteArrayRegion(env, data_arr, 0, total_len,
                                                   (const jbyte *)node->buffer);
                    }
                }
            } else {
                int copy_len = actual_len;
                if (copy_len < 0) copy_len = 0;
                if (copy_len > reaped->buffer_length) copy_len = reaped->buffer_length;
                if (copy_len > 0) {
                    data_arr = (*env)->NewByteArray(env, copy_len);
                    if (data_arr) {
                        (*env)->SetByteArrayRegion(env, data_arr, 0, copy_len,
                                                   (const jbyte *)node->buffer);
                    }
                }
            }
        }

        if (node->is_iso && num_packets > 0) {
            /* 4 ints per packet: offset, length, actual_length, status */
            iso_desc_arr = (*env)->NewIntArray(env, num_packets * 4);
            if (iso_desc_arr) {
                jint *tmp = (jint *)malloc((size_t)num_packets * 4 * sizeof(jint));
                if (tmp) {
                    int offset = 0;
                    for (int i = 0; i < num_packets; i++) {
                        tmp[i * 4 + 0] = offset;
                        tmp[i * 4 + 1] = (jint)reaped->iso_frame_desc[i].length;
                        tmp[i * 4 + 2] = (jint)reaped->iso_frame_desc[i].actual_length;
                        tmp[i * 4 + 3] = (jint)reaped->iso_frame_desc[i].status;
                        offset += (int)reaped->iso_frame_desc[i].length;
                    }
                    (*env)->SetIntArrayRegion(env, iso_desc_arr, 0, num_packets * 4, tmp);
                    free(tmp);
                }
            }
        }

        (*env)->CallVoidMethod(env, s->callback, s->on_urb_completed,
                               (jint)node->seqnum,
                               (jint)node->direction,
                               (jint)status,
                               (jint)actual_len,
                               (jint)start_frame,
                               (jint)num_packets,
                               (jint)error_count,
                               data_arr,
                               iso_desc_arr);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);

        if (data_arr) (*env)->DeleteLocalRef(env, data_arr);
        if (iso_desc_arr) (*env)->DeleteLocalRef(env, iso_desc_arr);
        free_active_urb(node);
    }

    (*s->jvm)->DetachCurrentThread(s->jvm);
    return NULL;
}

JNIEXPORT jint JNICALL
Java_com_limelight_usb_UsbDevFsBridge_nativeGetSpeed(JNIEnv *env, jclass clazz, jint fd) {
    int speed = ioctl(fd, USBDEVFS_GET_SPEED, 0);
    if (speed < 0) {
        return 2; /* USB_SPEED_FULL fallback */
    }
    return speed;
}

JNIEXPORT jint JNICALL
Java_com_limelight_usb_UsbDevFsBridge_nativeClaimInterface(JNIEnv *env, jclass clazz, jint fd, jint iface) {
    unsigned int iface_u = (unsigned int)iface;
    struct usbdevfs_ioctl cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.ifno = iface;
    cmd.ioctl_code = USBDEVFS_DISCONNECT;
    cmd.data = NULL;
    /* Best-effort detach any kernel driver bound to this interface */
    ioctl(fd, USBDEVFS_IOCTL, &cmd);

    int rc = ioctl(fd, USBDEVFS_CLAIMINTERFACE, &iface_u);
    if (rc < 0) {
        return -errno;
    }
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_limelight_usb_UsbDevFsBridge_nativeReleaseInterface(JNIEnv *env, jclass clazz, jint fd, jint iface) {
    unsigned int iface_u = (unsigned int)iface;
    int rc = ioctl(fd, USBDEVFS_RELEASEINTERFACE, &iface_u);
    if (rc < 0) {
        return -errno;
    }
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_limelight_usb_UsbDevFsBridge_nativeSetConfiguration(JNIEnv *env, jclass clazz, jint fd, jint configVal) {
    unsigned int cfg = (unsigned int)configVal;
    int rc = ioctl(fd, USBDEVFS_SETCONFIGURATION, &cfg);
    if (rc < 0) {
        return -errno;
    }
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_limelight_usb_UsbDevFsBridge_nativeSetInterface(JNIEnv *env, jclass clazz, jint fd, jint iface, jint altSetting) {
    struct usbdevfs_setinterface setintf;
    setintf.interface = (unsigned int)iface;
    setintf.altsetting = (unsigned int)altSetting;
    int rc = ioctl(fd, USBDEVFS_SETINTERFACE, &setintf);
    if (rc < 0) {
        return -errno;
    }
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_limelight_usb_UsbDevFsBridge_nativeClearHalt(JNIEnv *env, jclass clazz, jint fd, jint epAddr) {
    unsigned int ep = (unsigned int)epAddr;
    int rc = ioctl(fd, USBDEVFS_CLEAR_HALT, &ep);
    if (rc < 0) {
        return -errno;
    }
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_limelight_usb_UsbDevFsBridge_nativeResetDevice(JNIEnv *env, jclass clazz, jint fd) {
    int rc = ioctl(fd, USBDEVFS_RESET, 0);
    if (rc < 0) {
        return -errno;
    }
    return 0;
}

JNIEXPORT jlong JNICALL
Java_com_limelight_usb_UsbDevFsBridge_nativeCreateSession(JNIEnv *env, jclass clazz, jint fd, jobject callback) {
    NativeSession *s = (NativeSession *)calloc(1, sizeof(NativeSession));
    if (!s) return 0;

    if ((*env)->GetJavaVM(env, &s->jvm) != JNI_OK) {
        free(s);
        return 0;
    }

    s->callback = (*env)->NewGlobalRef(env, callback);
    jclass cbClass = (*env)->GetObjectClass(env, callback);
    s->on_urb_completed = (*env)->GetMethodID(env, cbClass, "onUrbCompleted", "(IIIIIII[B[I)V");
    s->on_urb_unlinked = (*env)->GetMethodID(env, cbClass, "onUrbUnlinked", "(II)V");
    s->on_fatal_error = (*env)->GetMethodID(env, cbClass, "onFatalError", "(I)V");
    (*env)->DeleteLocalRef(env, cbClass);

    if (!s->on_urb_completed || !s->on_urb_unlinked || !s->on_fatal_error) {
        LOGE("Failed to resolve UsbDevFsBridge.Callback methods");
        (*env)->DeleteGlobalRef(env, s->callback);
        free(s);
        return 0;
    }

    s->fd = fd;
    s->closing = 0;
    pthread_mutex_init(&s->lock, NULL);

    if (pthread_create(&s->reaper_thread, NULL, reaper_thread_fn, s) != 0) {
        LOGE("Failed to start USB reaper thread");
        pthread_mutex_destroy(&s->lock);
        (*env)->DeleteGlobalRef(env, s->callback);
        free(s);
        return 0;
    }
    s->reaper_started = 1;
    return (jlong)(uintptr_t)s;
}

JNIEXPORT jint JNICALL
Java_com_limelight_usb_UsbDevFsBridge_nativeSubmitUrb(
        JNIEnv *env, jclass clazz, jlong handle,
        jint seqnum, jint epAddr, jint urbType, jint usbipFlags,
        jint transferBufLen, jint direction,
        jbyteArray setupPacket, jbyteArray outData, jintArray isoPacketLengths) {
    NativeSession *s = (NativeSession *)(uintptr_t)handle;
    if (!s || s->closing) return -ENODEV;

    int is_control = (urbType == USBDEVFS_URB_TYPE_CONTROL);
    int is_iso = (urbType == USBDEVFS_URB_TYPE_ISO);
    int num_iso = 0;
    if (is_iso && isoPacketLengths != NULL) {
        num_iso = (*env)->GetArrayLength(env, isoPacketLengths);
    }

    if (transferBufLen < 0 || transferBufLen > 8 * 1024 * 1024) {
        return -EINVAL;
    }

    size_t urb_size = sizeof(struct usbdevfs_urb) +
                      (size_t)num_iso * sizeof(struct usbdevfs_iso_packet_desc);
    struct usbdevfs_urb *urb = (struct usbdevfs_urb *)calloc(1, urb_size);
    if (!urb) return -ENOMEM;

    int total_buf_len = is_control ? (8 + transferBufLen) : transferBufLen;
    uint8_t *buf = NULL;
    if (total_buf_len > 0) {
        buf = (uint8_t *)calloc(1, (size_t)total_buf_len);
        if (!buf) {
            free(urb);
            return -ENOMEM;
        }
    }

    if (is_control) {
        if (!setupPacket || (*env)->GetArrayLength(env, setupPacket) < 8) {
            free(buf);
            free(urb);
            return -EINVAL;
        }
        (*env)->GetByteArrayRegion(env, setupPacket, 0, 8, (jbyte *)buf);
        if (direction == 0 && transferBufLen > 0 && outData != NULL) {
            int copy_len = (*env)->GetArrayLength(env, outData);
            if (copy_len > transferBufLen) copy_len = transferBufLen;
            if (copy_len > 0) {
                (*env)->GetByteArrayRegion(env, outData, 0, copy_len, (jbyte *)(buf + 8));
            }
        }
    } else if (direction == 0 && transferBufLen > 0 && outData != NULL) {
        int copy_len = (*env)->GetArrayLength(env, outData);
        if (copy_len > transferBufLen) copy_len = transferBufLen;
        if (copy_len > 0) {
            (*env)->GetByteArrayRegion(env, outData, 0, copy_len, (jbyte *)buf);
        }
    }

    urb->type = (unsigned char)urbType;
    urb->endpoint = (unsigned char)epAddr;
    urb->buffer = buf;
    urb->buffer_length = total_buf_len;

    /* Translate standard USB/IP transfer flags to usbdevfs flags */
    unsigned int flags = 0;
    if (usbipFlags & 0x0001) flags |= USBDEVFS_URB_SHORT_NOT_OK;
    if (usbipFlags & 0x0002) flags |= USBDEVFS_URB_ISO_ASAP;
    if (usbipFlags & 0x0040) flags |= USBDEVFS_URB_ZERO_PACKET;
    urb->flags = flags;

    if (is_iso && num_iso > 0) {
        urb->number_of_packets = num_iso;
        jint *lens = (*env)->GetIntArrayElements(env, isoPacketLengths, NULL);
        if (lens) {
            for (int i = 0; i < num_iso; i++) {
                urb->iso_frame_desc[i].length = (unsigned int)lens[i];
            }
            (*env)->ReleaseIntArrayElements(env, isoPacketLengths, lens, JNI_ABORT);
        }
    }

    ActiveUrb *node = (ActiveUrb *)calloc(1, sizeof(ActiveUrb));
    if (!node) {
        free(buf);
        free(urb);
        return -ENOMEM;
    }
    node->urb = urb;
    node->buffer = buf;
    node->seqnum = seqnum;
    node->direction = direction;
    node->is_control = is_control;
    node->is_iso = is_iso;
    node->num_iso_packets = num_iso;

    pthread_mutex_lock(&s->lock);
    node->next = s->active_head;
    s->active_head = node;
    pthread_mutex_unlock(&s->lock);

    int rc = ioctl(s->fd, USBDEVFS_SUBMITURB, urb);
    if (rc < 0) {
        int err = errno;
        pthread_mutex_lock(&s->lock);
        ActiveUrb *removed = pop_active_urb_locked(s, urb);
        pthread_mutex_unlock(&s->lock);
        if (removed) free_active_urb(removed);
        return -err;
    }

    return 0;
}

JNIEXPORT jint JNICALL
Java_com_limelight_usb_UsbDevFsBridge_nativeUnlinkUrb(
        JNIEnv *env, jclass clazz, jlong handle, jint unlinkSeqnum, jint unlinkCmdSeqnum) {
    NativeSession *s = (NativeSession *)(uintptr_t)handle;
    if (!s || s->closing) return 0;

    struct usbdevfs_urb *target_urb = NULL;
    pthread_mutex_lock(&s->lock);
    ActiveUrb *cur = s->active_head;
    while (cur) {
        if (cur->seqnum == unlinkSeqnum) {
            cur->unlinked = 1;
            cur->unlink_cmd_seqnum = unlinkCmdSeqnum;
            target_urb = cur->urb;
            break;
        }
        cur = cur->next;
    }
    pthread_mutex_unlock(&s->lock);

    if (target_urb) {
        int rc = ioctl(s->fd, USBDEVFS_DISCARDURB, target_urb);
        if (rc == 0) {
            return 1; /* Reaper will send USBIP_RET_UNLINK */
        }
    }
    return 0; /* Already completed or not found */
}

JNIEXPORT void JNICALL
Java_com_limelight_usb_UsbDevFsBridge_nativeDestroySession(JNIEnv *env, jclass clazz, jlong handle) {
    NativeSession *s = (NativeSession *)(uintptr_t)handle;
    if (!s) return;

    s->closing = 1;

    /* Discard all active URBs so the reaper wakes up */
    pthread_mutex_lock(&s->lock);
    ActiveUrb *cur = s->active_head;
    while (cur) {
        ioctl(s->fd, USBDEVFS_DISCARDURB, cur->urb);
        cur = cur->next;
    }
    pthread_mutex_unlock(&s->lock);

    /* Close/shutdown happens from Java UsbDeviceConnection.close() or thread detach.
     * Wait briefly for reaper if it exits naturally; if fd is still open with no URBs,
     * detach so we never deadlock on destroy. */
    if (s->reaper_started) {
        pthread_detach(s->reaper_thread);
        s->reaper_started = 0;
    }
    /* Note: reaper exits as soon as Java closes UsbDeviceConnection (fd becomes EBADF) */
}
