ANDROID_NDK ?= $(HOME)/android-sdk/ndk/26.1.10909125
CC := $(ANDROID_NDK)/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android29-clang
S := $(abspath $(dir $(lastword $(MAKEFILE_LIST)))/..)
OUT := libexample_plugin.so
all: $(OUT)
$(OUT): example_plugin.c $(S)/vdesk_plugin.h $(S)/plugin_lua.h $(S)/plugin_lua.c
	$(CC) -shared -fPIC -O2 -Wl,-z,max-page-size=16384 -I$(S) -o $@ example_plugin.c $(S)/plugin_lua.c -ldl
clean:
	rm -f $(OUT)
