# DEX 分析插件（进程内 DEX 插件；zip 含 plugin.json + DexEngine.dex）
# 旧 :dex 进程 Service / APK 形态已删除。
SDK ?= /home/xiaosan/android-sdk
BT := $(SDK)/build-tools/34.0.0
ANDROID_JAR := $(SDK)/platforms/android-34/android.jar
ROOT := ../..
HOST_CLASSES := $(ROOT)/classes
SMALI_DIR := ../../third_party/smali
JARS := $(SMALI_DIR)/dexlib2-2.5.2.jar $(SMALI_DIR)/baksmali-2.5.2.jar \
        $(SMALI_DIR)/guava-27.1-android.jar $(SMALI_DIR)/jsr305-3.0.2.jar
CP := $(ANDROID_JAR):$(SMALI_DIR)/dexlib2-2.5.2.jar:$(SMALI_DIR)/baksmali-2.5.2.jar:$(SMALI_DIR)/guava-27.1-android.jar:$(SMALI_DIR)/jsr305-3.0.2.jar:$(HOST_CLASSES)
DEX := DexEngine.dex
OUT := DexPlugin.zip

SRC := src/com/sanbuff/vdesk/plugin/dex/DexEngine.java

all: $(OUT)

host-classes:
	$(MAKE) -C $(ROOT) .classes_built

classes: $(SRC) host-classes
	rm -rf classes
	mkdir -p classes
	javac --release 8 -cp "$(CP)" -d classes $(SRC)

$(DEX): classes $(JARS)
	rm -rf out
	mkdir -p out
	$(BT)/d8 --release --lib $(ANDROID_JAR) --output out \
	  $$(find classes -name '*.class') $(JARS)
	mv out/classes.dex $(DEX)

$(OUT): $(DEX) plugin.json
	rm -f $@
	python3 -c "import zipfile; z=zipfile.ZipFile('$(OUT)','w',zipfile.ZIP_DEFLATED); z.write('plugin.json','plugin.json'); z.write('$(DEX)','$(DEX)'); z.close()"

clean:
	rm -rf classes out $(DEX) $(OUT)

.PHONY: all host-classes classes clean
