SDK := $(HOME)/android-sdk
AAPT2 := $(SDK)/build-tools/34.0.0/aapt2
D8 := $(SDK)/build-tools/34.0.0/d8
APKSIGNER := $(SDK)/build-tools/34.0.0/apksigner
ANDROID_JAR := $(SDK)/platforms/android-34/android.jar
TARGET_SDK ?= 29
KEYSTORE := debug.keystore
KEY_ALIAS := androiddebugkey
ADD2APK := tools/add_to_apk.py

# 本仓库**不含 native 与服务端源码**：SDK 以预编译 AAR 提供（sdk/sdk.aar）。
# 宿主代码在 src/com/sanbuff/vdesk/；需要重新构建 SDK 时用 vdesk 主仓库，
# 重打 sdk.aar 后覆盖 sdk/sdk.aar 即可。
SDK_AAR := sdk/sdk.aar
SDK_AAR_UNPACK := build/sdk_aar_unpack
SDK_AAR_STAMP := $(SDK_AAR_UNPACK)/.unpacked
WEBRTC_SO := sdk/arm64-v8a/libjingle_peerconnection_so.so

PKG := com.sanbuff.vdesk
APK := vdesk.apk
SIGNED_APK := vdesk-signed.apk
CLASSES_DEX := classes.dex
SRC_FILES := $(shell find src -name '*.java')
RES_FILES := $(shell find res -type f)
ASSET_FILES := $(shell find assets -type f)
COMPILED_RES := compiled_res.zip
SDK_CLASSES_JAR := $(SDK_AAR_UNPACK)/classes.jar

PAHO_JAR := third_party/paho/org.eclipse.paho.client.mqttv3-1.2.5.jar
WEBRTC_JAR := third_party/webrtc/classes.jar
PAHO_NLS := build/paho_nls

.PHONY: all clean install run check-symbols

all: $(SIGNED_APK)

# ---------- SDK AAR 解包 ----------
$(SDK_AAR_STAMP): $(SDK_AAR)
	rm -rf $(SDK_AAR_UNPACK)
	mkdir -p $(SDK_AAR_UNPACK)
	cd $(SDK_AAR_UNPACK) && unzip -q ../../$(SDK_AAR)
	touch $@

# ---------- Paho（APK 内置 MQTT） ----------
$(PAHO_NLS): $(PAHO_JAR)
	rm -rf $(PAHO_NLS)
	mkdir -p $(PAHO_NLS)
	cd $(PAHO_NLS) && unzip -q ../../$(PAHO_JAR) \
		'org/eclipse/paho/client/mqttv3/internal/nls/*' \
		'META-INF/services/*'

# ---------- 资源（宿主 res + SDK AAR res） ----------
$(COMPILED_RES): $(RES_FILES) $(SDK_AAR_STAMP)
	rm -rf build/res_merge $@
	mkdir -p build/res_merge
	cp -a res/. build/res_merge/
	cp -a $(SDK_AAR_UNPACK)/res/. build/res_merge/
	$(AAPT2) compile --dir build/res_merge -o $@

# link 生成无 dex 的 resources.apk，同时用 --java gen 产出 R.java
resources.apk: $(COMPILED_RES) AndroidManifest.xml $(ASSET_FILES) $(SDK_AAR_STAMP) Makefile
	rm -rf gen resources.apk build/assets_merge
	mkdir -p build/assets_merge
	cp -a assets/. build/assets_merge/
	cp -a $(SDK_AAR_UNPACK)/assets/. build/assets_merge/
	$(AAPT2) link -o resources.apk -I $(ANDROID_JAR) \
		--manifest AndroidManifest.xml \
		-A build/assets_merge \
		--java gen \
		--min-sdk-version 27 \
		--target-sdk-version $(TARGET_SDK) \
		$(COMPILED_RES)

# ---------- Java → dex ----------
.classes_built: resources.apk $(SRC_FILES) $(SDK_AAR_STAMP) $(PAHO_JAR) $(WEBRTC_JAR) Makefile
	# 必须先清空：javac 只覆盖这次传入的源文件，删掉 .java 时旧 .class 会留下并被打进 dex。
	rm -rf classes
	mkdir -p classes
	javac --release 8 -sourcepath src:gen -cp "$(ANDROID_JAR):$(SDK_CLASSES_JAR):$(WEBRTC_JAR):$(PAHO_JAR)" $(SRC_FILES) -d classes/
	@touch $@

$(CLASSES_DEX): .classes_built $(SDK_AAR_STAMP) $(PAHO_JAR) $(WEBRTC_JAR)
	$(D8) --release --lib "$(ANDROID_JAR)" --output . \
		$$(find classes -name '*.class') $(SDK_CLASSES_JAR) $(WEBRTC_JAR) $(PAHO_JAR)

# ---------- 预编译 native SDK ----------
$(WEBRTC_SO):
	@echo "★ 缺少预编译 WebRTC 库：$@"; exit 1

# ---------- 打包 ----------
unsigned.apk: $(CLASSES_DEX) resources.apk $(SDK_AAR_STAMP) $(WEBRTC_SO) $(PAHO_NLS)
	cp resources.apk $@
	python3 $(ADD2APK) $@ $(CLASSES_DEX)
	for f in $(PAHO_NLS)/org/eclipse/paho/client/mqttv3/internal/nls/*.properties; do \
		python3 $(ADD2APK) $@ $$f --arcname org/eclipse/paho/client/mqttv3/internal/nls/$$(basename $$f); \
	done
	for f in $(PAHO_NLS)/META-INF/services/*; do \
		python3 $(ADD2APK) $@ $$f --arcname META-INF/services/$$(basename $$f); \
	done
	python3 $(ADD2APK) $@ $(SDK_AAR_UNPACK)/jni/arm64-v8a/libnative.so --arcname lib/arm64-v8a/libnative.so
	python3 $(ADD2APK) $@ $(SDK_AAR_UNPACK)/jni/arm64-v8a/libnative_aux.so --arcname lib/arm64-v8a/libnative_aux.so
	python3 $(ADD2APK) $@ $(SDK_AAR_UNPACK)/jni/arm64-v8a/libvhost.so --arcname lib/arm64-v8a/libvhost.so
	python3 $(ADD2APK) $@ $(SDK_AAR_UNPACK)/jni/arm64-v8a/libc++_shared.so --arcname lib/arm64-v8a/libc++_shared.so
	python3 $(ADD2APK) $@ $(WEBRTC_SO) --arcname lib/arm64-v8a/libjingle_peerconnection_so.so

# ---------- 签名 ----------
$(KEYSTORE):
	keytool -genkey -v -keystore $@ -alias $(KEY_ALIAS) \
		-keyalg RSA -keysize 2048 -validity 10000 \
		-dname "CN=Android Debug,O=Android,C=US" \
		-storepass android -keypass android

$(SIGNED_APK): unsigned.apk $(KEYSTORE)
	$(APKSIGNER) sign --ks $(KEYSTORE) --ks-pass pass:android \
		--ks-key-alias $(KEY_ALIAS) --out $@ unsigned.apk

install: $(SIGNED_APK)
	adb install -r $(SIGNED_APK)

run: install
	adb shell am start -n $(PKG)/.MainActivity

check-symbols:
	@for f in $(SDK_AAR_UNPACK)/jni/arm64-v8a/libnative.so \
	          $(SDK_AAR_UNPACK)/jni/arm64-v8a/libnative_aux.so \
	          $(SDK_AAR_UNPACK)/jni/arm64-v8a/libvhost.so \
	          $(SDK_AAR_UNPACK)/jni/arm64-v8a/libc++_shared.so \
	          $(WEBRTC_SO); do \
		test -f $$f || { echo "缺少预编译库 $$f"; exit 1; }; \
		printf "prebuilt %-48s %s B\n" $$f $$(stat -c %s $$f); \
	done

clean:
	rm -rf classes $(CLASSES_DEX) $(COMPILED_RES) gen resources.apk unsigned.apk $(SIGNED_APK) .classes_built build
