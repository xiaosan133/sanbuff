# 独立编译 Frida .so 插件（不依赖引擎源码，只需 NDK）。
#   make -C plugins/frida
#   ANDROID_NDK=/path/to/ndk make -C plugins/frida
ANDROID_NDK ?= $(HOME)/android-sdk/ndk/26.1.10909125
CC := $(ANDROID_NDK)/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android29-clang
OUT := libfrida_plugin.so

.PHONY: all clean

all: $(OUT)

S := $(abspath $(dir $(lastword $(MAKEFILE_LIST)))/../sdk)

$(OUT): frida_plugin.c $(S)/vdesk_plugin.h
	$(CC) -shared -fPIC -O2 -Wl,-z,max-page-size=16384 -I$(S) -I. -o $@ frida_plugin.c -ldl

clean:
	rm -f $(OUT)
