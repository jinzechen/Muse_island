# 构建 Android 版

纯 Kotlin 加系统 API，没有 AndroidX，没有 Gradle。一条脚本编完：

```sh
cd android && ./build.sh
```

产物是 `out/muse-island.apk`，debug 签名（脚本第一次跑时现生成，只供本地调试；
要发布请换你自己的签名）。minSdk 26，targetSdk 34。

## 工具链

脚本默认找 `~/workspace/android-tools/`，别的位置用 `ANDROID_TOOLS=/path ./build.sh`，
单项也能覆盖（`JAVA`、`KEYTOOL`、`ANDROID_JAR`、`BUILD_TOOLS`、`KOTLINC`、`KOTLIN_STDLIB`）。
目录长这样：

```
android-tools/
  jre/bin/java, jre/bin/keytool    Temurin 17
  android-34/android.jar           Android 平台 34
  android-14/                      build-tools：aapt2、zipalign、lib/d8.jar、lib/apksigner.jar
  kotlinc/                         Kotlin 编译器（2.2.x 验过）
```

装了 Android SDK 的人把 `ANDROID_JAR` 指到 `platforms/android-34/android.jar`、
`BUILD_TOOLS` 指到 `build-tools/<版本>/` 就行，不用照抄这个布局。

## 配置（可选）

`config.example.json` 复制成 `config.json` 再填，脚本才会把它打进 APK。
不填也照常编：录音上传不启用、走系统 TTS、页面用官方地址。
`config.json` 在 `.gitignore` 里，别提交你自己的服务器和 token。
每一项干什么见 [INTERFACE.md](INTERFACE.md)。

## 装上之后

1. 打开 App，先选图案来源（必选，三选一）。不选也能用，岛上是现画的默认小岛加一句提示。
2. 齿轮里把权限逐项打开：无障碍（岛靠它）、悬浮窗（网页壳靠它）、通知、
   默认数字助理（长按电源键靠它）、电池白名单。
3. 「网页登录」里自己登录官方 Muse 页面。App 不读 cookies、不代输密码。
   在 Muse 里给助手改过名的话，设置里把「助手显示名」填上，不然岛找不到状态文字。
4. 点「开始守护」。

持续录音默认关，守护、开机自启、看门狗都不会顺手打开它。想开的人在设置里
亲手打开，先想清楚流量（16kbps 约 173MB/天）和你所在地对录音的法律。

## 已知情况

这个开源版只做过编译和离机检查，没在真机上装过。上游在一台 HyperOS 机器上
迭代过，注释里的机型观察（全屏手势、会话窗内缩、后台查杀）多半不适用于你的机器，
常量都收在 `Surface.kt`、`CaptureSendPolicy.kt` 这几处，手感不对改那里。
没验过的清单在 [INTERFACE.md](INTERFACE.md) 最后一节，别把它们当已完成。

## 桩测

黑屏像素判据和底两带几何是纯函数，有一份离机桩测（14 项）：

```sh
kotlinc -classpath <android.jar> -include-runtime -d /tmp/fp-test.jar \
  app/src/io/github/jinzechen/museisland/FrameProbePolicy.kt \
  app/src/io/github/jinzechen/museisland/WebBackdropView.kt \
  tests/FrameProbeTest.kt
java -jar /tmp/fp-test.jar   # 期望 checks=14 failures=0
```

助理对账/通话音频保护/判死闩的纯判定也有一份离机桩测（27 项）：

```sh
kotlinc -include-runtime -d /tmp/fix-test.jar \
  app/src/io/github/jinzechen/museisland/FixPolicies.kt \
  tests/FixPoliciesTest.kt
java -jar /tmp/fix-test.jar   # 期望 checks=27 failures=0
```
