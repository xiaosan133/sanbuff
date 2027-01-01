# 独立编译 Capstone .so 插件（不依赖引擎源码，只需 NDK；内含 capstone 头文件）
ANDROID_NDK ?= $(HOME)/android-sdk/ndk/26.1.10909125
CC := $(ANDROID_NDK)/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android29-clang
OUT := libcapstone_plugin.so

.PHONY: all clean

all: $(OUT)

S := $(abspath $(dir $(lastword $(MAKEFILE_LIST)))/../sdk)

$(OUT): capstone_plugin.c $(S)/vdesk_plugin.h $(S)/plugin_lua.h $(S)/plugin_lua.c
	$(CC) -shared -fPIC -O2 -Wl,-z,max-page-size=16384 -I$(S) -I. -Iinclude -o $@ capstone_plugin.c $(S)/plugin_lua.c -ldl

clean:
	rm -f $(OUT)
