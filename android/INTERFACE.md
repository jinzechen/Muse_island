# Android 接口契约

这份是代码实际实现的契约，接口分析报告请对着它写。代码位置都在
`app/src/io/github/jinzechen/museisland/`，包名 `io.github.jinzechen.museisland`。

## 1. 配置项

两层，别混：**构建配置**是编 APK 的人填的，**运行时开关**是手机上使用者的选择。

### 构建配置 `android/config.json`

`config.example.json` 复制一份改名再填，`build.sh` 才把它打进 `assets/config.json`。
`config.json` 在 `.gitignore` 里。文件缺失或写坏时 `AppConfig` 当空配置，不崩，
也**不回退到任何写死的服务器**。读取入口只有 `AppConfig.kt` 一个。

| 键 | 类型 | 空着的时候 | 用在哪 |
|---|---|---|---|
| `web_home_url` | string | `https://muse.ai/` | `WebCapsule`、`WebCapsuleActivity` |
| `assistant_name` | string | `Muse` | 页面扫描找名字节点；设置里的值优先 |
| `upload_url` | string | 不上传，分段用完直接删 | `Uploader` |
| `upload_token` | string | 不发鉴权头的值为空串 | `Uploader`，头 `X-MuseIsland-Token` |
| `tts_engine_package` | string | 系统默认 TTS | `VoiceSession` |

上传请求：裸 AAC 的 `POST` 到 `upload_url`，头 `X-MuseIsland-Token`、
`X-MuseIsland-Name`（分段文件名）、`Content-Type: audio/aac`。这个仓库不附服务端。

### 运行时开关（SharedPreferences `museisland`）

| 键 | 值 | 默认 |
|---|---|---|
| `avatar_source` | `capture` / `local` / `default`，没这个键就是没选过 | 无（未选） |
| `avatar_local_file` | `files/avatar-local/` 里的文件名 | 无 |
| `recording_enabled` | boolean | `false` |
| `assistant_name` | string | 无，退回 config 再退回 `Muse` |
| `guard_enabled` | boolean（`KeepAlive`） | `false`，没亲手开过守护就不自启 |

## 2. 图案来源三选一

必选项，设置第一行（`AvatarSourcePicker`）。没选过时主页一打开就递到面前，
可以关掉——关掉之后 `avatar_source` 还是不存在，岛和主页都留着提示。

状态类别统一五槽 `AvatarClip`：`idle` / `work` / `think` / `connect` / `call`。
`AvatarAssets.clipOf(status)` 按状态词选槽（中英文词表），未知忙碌词归 `work`，
空状态返回 null 让岛停在原样。`clipBySha(ctx, sha)` 只在抓包来源下有效：
页面对当前视频字节算 SHA-256 报上来，和抓包索引对上才认。

### a) 图案抓包 `capture`

- 触发：`AvatarCapture.observe()` 第一行查来源，不是 `capture` 就直接返回，
  所以选本地图或默认图形的人，页面里根本不会有这段脚本。
- 抓法：注入 JS 扫 `img,canvas,svg,video` 元素和 Resource Timing，素材由**页面自己
  fetch**，完整地址不出页面，Kotlin 只收到脱敏路径、类型、位置分和素材字节
  （`AvatarCapture.Bridge.asset(metaJson, b64)`，JS 桥名 `IslandAnim`）。
- 边界：不读 `CookieManager`、不导出会话、不碰 WebView 存储、不代输密码；
  登录是使用者自己在 `WebCapsuleActivity` 里完成的。通话中只抓一次通话视频元素，
  不扫资源表。
- 认领：只有元素上真挂着的素材有资格上岛。`AvatarSource.registerCaptured()`
  比一比再认领槽位——视频赢图片，同类比位置分（越像胶囊形象越低，透明副本
  在 JS 里就出局，暂停的视频大罚分）。
- 存储：`files/avatar-captured/<clip>.<ext>` 加 `index.json`
  （每槽 `file/sha256/format/video/score/atMs`）；盘点缓存另放
  `files/avatar-cache/`。素材不出这台手机，没有任何上传路径。
- 清除：设置里「清掉已抓到的素材」删两个目录并重置已抓标记。

### b) 本地选图 `local`

`ACTION_OPEN_DOCUMENT` + `image/*`，只读使用者亲手选的那一张 Uri，
不申请相册权限。`AvatarSource.importLocal()` 先解尺寸验证（坏文件、不是图、
超过 16MB 都拒掉且旧图留着），再复制到 `files/avatar-local/artwork.<ext>`
并记 `avatar_local_file`。所有状态共用这一张。取消选图不改来源。

### c) 内置默认 `default`

`DefaultArtwork` 用 Canvas 现画：深色圆、浅色胶囊、三根声波条、黄色轨道点、
岛下水纹。不引用任何角色、商标或现成素材，状态只改节奏
（空闲呼吸、干活快跳、思考转圈、通话像人声）。

### 显示和兜底

一个槽一个视图 `IslandAvatarView`，岛左右两槽、长按页、主页共用。
默认图形永远垫底，视频首帧没到、图片没解出来时槽里也有一座岛。
`refreshSource()` 拿「来源|槽位|文件@修改时间」拼签名对账，没变就不动播放器，
循环相位连续。抓包某个状态还没抓到先借最接近的槽；全部没有、本地图坏了、
视频播不了，都退回默认图形。

`AvatarSource.hint(ctx)` 决定岛上挂不挂引导行：未选是「还没选图案 · 点这里选」，
抓包没抓到是「等抓包 · 打开网页登录」，选了本地却没图是「还没选图 · 点这里选」，
素材齐了返回 null。提示在场时点岛上的图案会打开 App，而不是开任务面板。

## 3. 和官方页面的接口

内置 WebView 常驻跑 `web_home_url`，使用者自己登录一次，cookie 由系统
`CookieManager` 持久化，App 不读它的值。

| 方向 | 机制 | 内容 |
|---|---|---|
| 页面 → App | JS 桥 `IslandBridge` | 状态文字、通话在不在、头像元素几何和视频 SHA、音频电平、字幕 |
| 页面 → App | JS 桥 `IslandAnim` | 抓包素材（仅 capture 来源，见上） |
| App → 页面 | `evaluateJavascript` | 扫描脚本、通话控制、发送队列、深色主题、`window.__miAssistantName` |

状态文字原样上岛不改写。`assistant_name` 经 `JSONObject.quote` 编码后注入
`window.__miAssistantName`，扫描脚本靠它定位名字节点，改过名的人才找得到状态。
发送只用页面里给人用的输入框机制，password 框永远不碰（`SendJs`）。

### 两条可选路径

这两样都不是主线必需的，留着是因为实测有用，写在这里免得像藏着：

- **`OfficialSync`**（`OfficialSync.kt`，由 `IslandAccessibilityService` 拉起）：
  用无障碍节点树定位官方 App 或浏览器里胶囊的名字节点和它下方那行状态，
  状态文字原样送上岛；`takeScreenshot` 只裁头像圆形区域的真实帧，整屏图用完即弃，
  不保存、不上传。Muse 不在前台时保留最后的真实状态，本地词不覆盖。
  主线靠的是上面内嵌页面的 JS 桥，删掉这个类和无障碍服务里三处引用，通话和岛照常。
- **移动版 Chrome UA**：`WebCapsule.configure()` 把 `userAgentString` 写死成
  `Mozilla/5.0 (Linux; Android 14; Mobile) … Chrome/126.0 Mobile Safari/537.36`，
  目的是让官方页面按移动布局渲染。删掉那两行就回系统默认 UA，
  代价是页面可能给宽布局、胶囊几何要重新对一遍。

## 4. 系统接口

- **默认数字助理**：`IslandVoiceInteractionService` + `AssistantSessionService`，
  长按电源键由系统分发，不硬拦截按键，也不会把自己写回默认助理。
- **岛**：无障碍 `TYPE_ACCESSIBILITY_OVERLAY` 三个窗（显示穿透、状态栏触摸带、
  文字触摸窗）。没有厂商焦点通知、没有系统超级岛白名单那条路。
- **悬浮窗权限**：网页壳的屏外窗和网页态悬浮窗要 `SYSTEM_ALERT_WINDOW`。
- **无障碍**：窗口感知、截图、屏幕文字。密码框只数个数，文字一眼不看。
- **保活**：前台服务 + 精确闹钟看门狗 + 开机自启，全在 `guard_enabled` 开着时才生效。

**root 桥不在这个仓库里。** 上游私人版有一套 root 模块做反向隧道和 priv-app
安装，带私人密钥和机型专属逻辑，开源版整套删了，思路只留一句：想要系统级
保活的人可以自己做一个模块把 APK 装成系统应用，但 App 本体不依赖它，
普通安装就是完整功能。Xposed Hook（改系统 UI、读别的 App 进程）同样没进来。

## 5. 验证状态

代码来自上游在一台 HyperOS 机器上迭代的私人版本。注释里的「真机」说的是
那台机器上的观察，不是这个开源版的保证；开源版只做过编译和离机检查，
**没在任何真机上装过**。上游装机时还有这些没拿到真机证据：图标居中、
设置各行点击、网页布局和能量条、岛同帧同步、划掉后台存活、挂断真断开加
立刻重拨、看窗口截图含岛和面板、模块看门狗层、官方小窗。图案三选一、
默认图形、录音默认关这几样是开源版新写的，同样没上过真机。
