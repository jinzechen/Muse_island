# Nailong（奶龙完整版）

这是作者自用私人版的完整源码，放在 Muse_island 仓库里一起发布。当前版本 **v73（versionName 0.6.0，versionCode 73）**，包名 `com.nailong.shell`。

## 两版关系

| | Muse_island（仓库根目录 `android/`） | Nailong（本目录 `nailong/`） |
|---|---|---|
| 定位 | 公开版，形象三选一，不带任何个人素材 | 完整版，带奶龙形象素材与声音 |
| 配置 | `config.example.json` 占位，自备 | `app/assets/upload.json` 占位，自备 |
| 服务器 | 不连任何默认服务器 | 占位配置下不连任何真实服务器 |
| 账号 | 用自己的 Muse 账号在 App 内登录官方页面 | 同左 |

两版同源：岛、长按唤起、通话、文件卡等修复先在奶龙版真机验证，再同步到公开版。公开版 Release（0.3.x）与奶龙版 Release（nailong-v73 起）分开发，互不覆盖。

## 隐私说明（发布前已全量扫描）

本目录不含作者的任何账号信息、邮箱、QQ、手机号、令牌、密钥、私钥、个人服务器 IP/域名或订阅链接：

- 上传配置 `app/assets/upload.json` 是占位值（`YOUR_SERVER` / `YOUR_TOKEN`），模板见 `app/assets/upload.example.json`。
- 构建脚本不注入任何个人配置；要接自己的服务器，见下「自备配置」。
- 源码里仅有的外链是官方页面 `muse.ai` 和本仓库及 Nailong Password 的 GitHub 地址。
- 形象/声音素材（`app/assets/` 下图片、mp4、wav）为作者自用素材，随完整版一同提供学习参考；奶龙形象权利归其权利方，商用或再分发前请自行取得授权。

## 自备配置

录音上传需要一台自己的服务器接收（接口：HTTPS POST 文件，请求头带令牌校验，细节见 `app/src/com/nailong/shell/Uploader.kt`）。构建前设置环境变量，脚本会把配置写进 `app/assets/upload.json`：

```bash
NAILONG_UPLOAD_URL=https://你的服务器:端口/nailong-upload \
NAILONG_UPLOAD_TOKEN=你的令牌 \
./build.sh
```

写了真值的 `upload.json` 不要提交回仓库。不设置则用占位配置，App 主体（岛、长按通话、网页、文件卡）照常工作，只是录音上传连不上。

## 构建

纯 Kotlin、手工工具链（无 Gradle）：kotlinc/ecj 编译 → d8 转 dex → aapt2 打包 → zipalign → apksigner 签名。

1. 准备工具链目录（jre、kotlinc、ecj.jar、android-34/android.jar、android-14 构建工具），路径用环境变量 `ANDROID_TOOLS` 指定，默认 `~/workspace/android-tools`。
2. 在本目录运行 `./build.sh`，产物在 `out/`：`nailong-shell-app.apk`（普通安装版）、`nailong-shell-module.apk` 与 `nailong-module.zip`（root 模块版，KernelSU/FINASU 类管理器刷入）。
3. 签名用脚本自动生成的 debug keystore；要长期覆盖升级请换自己的签名并妥善保管。

## 目录

```text
app/src/          Kotlin 源码（com.nailong.shell）
app/res/          资源
app/assets/       形象/声音素材 + upload.json 占位配置
app/AndroidManifest-app.xml      普通版清单
app/AndroidManifest-module.xml   系统模块版清单
stub/             Xposed 编译期桩（compile-only）
module/           root 模块骨架（构建时填入 APK）
module-watchdog/  看门狗模块（保活/录屏代录）
build.sh          构建脚本
```

## 状态与边界

- 在一台 Redmi/HyperOS、Android 17、FINASU root 的手机上长期自用迭代；其他机型/ROM 未测，超级岛、焦点通知、后台策略各家不同。
- v73 修复：亲手挂断后自动重拨的自激循环（挂断立即清意图、排队重拨作废、重拨上限 2 次退避）。公开版同修为 0.3.20。
- 非官方项目，和 Muse 官方团队无关；登录凭据只在官方页面输入，本软件不代输、不保存、不上传密码。
