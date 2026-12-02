LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)

LOCAL_MODULE := sovereign_kernel
LOCAL_SRC_FILES := src/unified_kernel.cpp src/jni_bridge.cpp
LOCAL_C_INCLUDES := $(LOCAL_PATH)/include $(LOCAL_PATH)/src
LOCAL_CPPFLAGS := -std=c++20 -O3 -fno-exceptions -fno-rtti -ffp-contract=fast -fstrict-aliasing -Wall -Wextra -Werror
ifeq ($(TARGET_ARCH_ABI),arm64-v8a)
    LOCAL_CPPFLAGS += -march=armv8-a+simd
endif
LOCAL_LDLIBS := -llog -lm

include $(BUILD_SHARED_LIBRARY)
