# FFMPEG: where build-ffmpeg.sh put FFmpeg's libraries and headers (passed by app/build.gradle.kts).
LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)
LOCAL_MODULE := avcodec
LOCAL_SRC_FILES := $(FFMPEG)/lib/libavcodec.a
include $(PREBUILT_STATIC_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := avutil
LOCAL_SRC_FILES := $(FFMPEG)/lib/libavutil.a
include $(PREBUILT_STATIC_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := ape
LOCAL_SRC_FILES := ape.c
LOCAL_C_INCLUDES := $(FFMPEG)/include
LOCAL_STATIC_LIBRARIES := avcodec avutil
LOCAL_LDLIBS := -llog -lm
include $(BUILD_SHARED_LIBRARY)
