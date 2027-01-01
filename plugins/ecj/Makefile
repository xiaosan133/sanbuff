# ECJ Java 编译器插件（进程内 DEX 插件；zip 含 plugin.json + EcjPlugin.dex + 资源 + android-boot.jar）
SDK ?= /home/xiaosan/android-sdk
BT := $(SDK)/build-tools/34.0.0
ANDROID_JAR := $(SDK)/platforms/android-34/android.jar
ROOT := ../..
HOST_CLASSES := $(ROOT)/classes
ECJ_JAR := $(ROOT)/third_party/ecj/ecj-3.26.0.jar
DEX := EcjPlugin.dex
OUT := EcjPlugin.zip
RES_ZIP := ecj-res.zip
BOOT_JAR := android-boot.jar
SRC := src/com/sanbuff/vdesk/plugin/ecj/EcjEngine.java
STUB_SRC := stubs/java/lang/invoke/LambdaMetafactory.java \
           stubs/javax/lang/model/SourceVersion.java

all: $(OUT)

host-classes:
	$(MAKE) -C $(ROOT) .classes_built

classes: $(SRC) host-classes
	rm -rf classes
	mkdir -p classes
	javac --release 8 -cp "$(ANDROID_JAR):$(ECJ_JAR):$(HOST_CLASSES)" -d classes $(SRC)

stub-classes: $(STUB_SRC)
	rm -rf stub_classes
	mkdir -p stub_classes
	javac --release 8 -d stub_classes $(STUB_SRC)

$(DEX): classes stub-classes $(ECJ_JAR)
	rm -rf out
	mkdir -p out
	$(BT)/d8 --release --lib $(ANDROID_JAR) --output out \
	  $$(find classes -name '*.class') $$(find stub_classes -name '*.class') $(ECJ_JAR)
	@if [ -f out/classes2.dex ]; then echo "ECJ dex 超过单 dex 上限"; exit 1; fi
	mv out/classes.dex $(DEX)

$(RES_ZIP): $(ECJ_JAR)
	rm -f $@
	python3 -c "import zipfile; s=zipfile.ZipFile('$(ECJ_JAR)'); d=zipfile.ZipFile('$(RES_ZIP)','w',zipfile.ZIP_DEFLATED); [d.writestr(i.filename, s.read(i.filename)) for i in s.infolist() if not i.is_dir() and not i.filename.endswith('.class')]; d.close(); s.close()"

$(BOOT_JAR): $(ANDROID_JAR) stub-classes
	rm -f $@
	python3 -c "import zipfile; s=zipfile.ZipFile('$(ANDROID_JAR)'); d=zipfile.ZipFile('$(BOOT_JAR)','w',zipfile.ZIP_DEFLATED); [d.writestr(i.filename, s.read(i.filename)) for i in s.infolist() if not i.is_dir() and i.filename != 'java/lang/invoke/LambdaMetafactory.class']; d.write('stub_classes/java/lang/invoke/LambdaMetafactory.class','java/lang/invoke/LambdaMetafactory.class'); d.close(); s.close()"

$(OUT): $(DEX) $(RES_ZIP) $(BOOT_JAR) plugin.json
	rm -f $@
	python3 -c "import os, zipfile; z=zipfile.ZipFile('$(OUT)','w',zipfile.ZIP_DEFLATED); z.write('plugin.json','plugin.json'); z.write('$(DEX)','$(DEX)'); z.write('$(RES_ZIP)','$(RES_ZIP)'); z.write('$(BOOT_JAR)','$(BOOT_JAR)'); z.write('icon.png','icon.png') if os.path.isfile('icon.png') else None; z.close()"

clean:
	rm -rf classes stub_classes out $(DEX) $(RES_ZIP) $(BOOT_JAR) $(OUT)

.PHONY: all host-classes classes stub-classes clean
