LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)
LOCAL_MODULE    := usbip_android
LOCAL_SRC_FILES := usbip_android.c
LOCAL_LDLIBS    := -llog
LOCAL_CFLAGS    := -O2 -Wall -Wextra -Wno-unused-parameter
LOCAL_BRANCH_PROTECTION := standard
include $(BUILD_SHARED_LIBRARY)
