# 03 REA 逆向：真反编译 dynamic-island-android 发布包

> 结论三行：REA + jadx 在服务器上真跑了，对象是 ajitpal/dynamic-island-android 的公开发布包 v2.4.2（MIT），没碰任何人的手机。
> 发布包是 R8 混淆的，但窗口参数、挂窗顺序、通知对账都读到了方法体，和源码对得上——发布包没偷工，源码可信。
> 最有用的一条：触摸窗口挂不上时它不崩，降级成单窗口加触摸监听。这个降级咱们该有。

## 命令和产物

```text
source ~/workspace/rea-runtime/env.sh
rea doctor --provider jadx          # healthy: true，退出码 0
curl -L -o DynamicIsland-v2.4.2.apk https://github.com/ajitpal/dynamic-island-android/releases/download/v2.4.2/DynamicIsland-v2.4.2.apk
# 2,763,892 字节，sha256 6d74e13f…7971ef（和 GitHub API 报的资产大小一致）
jadx --no-res -d jadx-out DynamicIsland-v2.4.2.apk
# 退出码 3，ERROR - finished with errors, count: 12；844 个类，出 1506 个 Java 文件
rea inspect-android-method <apk> com.ajit.dynamicisland.service.IslandNotificationListener onListenerConnected
# 退出码 0，evidence_id ev_dfea4889…，jadx-headless-mcp 0.8.0，class_count 1506
```

jadx 那 12 处报错如实记：个别方法反编译不完整，本报告引的方法体都不在报错里。工具链是 REA 7.1.0 + jadx 1.5.7 CLI + Temurin JDK 25。产物在分析机本地，别人的代码没抄进本仓库，包里也没读凭据类文件。

为什么选它：本轮安卓榜样里形状最对口（无障碍悬浮岛、原生 View、MIT），包又小。HyperBridge（Apache-2.0）和 overlay-translator 也有发布包，留给以后针对焦点通知、截图闸门再剖。

## 方法体证据

**1. 双窗口参数，发布包和源码一致。** 岛类被混淆成 `p032t0/z.java`，构造里两组参数（`:325`、`:334`）：

```java
WindowManager.LayoutParams layoutParams  = new WindowManager.LayoutParams(1, 1, 2032, 16778008, -3);
layoutParams.layoutInDisplayCutoutMode = 3;
layoutParams.setTitle("DynamicIsland");
WindowManager.LayoutParams layoutParams2 = new WindowManager.LayoutParams(1, 1, 2032, 262952, -3);
layoutParams2.layoutInDisplayCutoutMode = 3;
layoutParams2.setTitle("DynamicIslandTouch");
```

2032 是 `TYPE_ACCESSIBILITY_OVERLAY`，-3 是半透明。16778008 = 0x1000318，拆开正好是 `NOT_FOCUSABLE | NOT_TOUCHABLE | LAYOUT_IN_SCREEN | LAYOUT_NO_LIMITS | HARDWARE_ACCELERATED`；262952 = 0x40328，是 `NOT_FOCUSABLE | NOT_TOUCH_MODAL | LAYOUT_IN_SCREEN | LAYOUT_NO_LIMITS | WATCH_OUTSIDE_TOUCH`。和源码 `IslandOverlay.kt:139-170` 逐项对得上。初始尺寸 1×1，挂上以后再按几何摆——先占位、后定尺寸，免得第一帧闪一个错位的大窗。

**2. 挂窗失败有降级，不是 try 完就算。** `z.java:1916-1936`：先挂绘制窗，触摸窗单独一个 try；触摸窗挂不上时，把触摸监听装回绘制窗，并给绘制窗参数补 `flags |= 262176`（0x40020 = `WATCH_OUTSIDE_TOUCH | NOT_TOUCH_MODAL`）。失败原因写进一个诊断字符串（"touch window FAILED: 异常类: 消息"），设置页能看见。咱们的岛触摸带出过事，这个「降级还能用 + 原因可见」的形状直接进规范。

**3. 通知监听靠事件加对账，不轮询。** REA 正式证据里 `onListenerConnected()` 的方法体：连上先排一个 15 秒后的 reconcile，注册媒体会话监听，然后 `getActiveNotifications()` 把现存通知补齐一遍，但跳过 MESSAGE 和 GENERIC 两类——重启后不把旧消息当新事弹。日常更新走 `onNotificationPosted/Removed` 回调。15 秒对账是兜底，不是主通道，这个比例对。

**4. 入口类保留、内部混淆。** `IslandAccessibilityService`、`IslandNotificationListener`、SDK 契约类名字都在，UI 和核心全混淆。`IslandAccessibilityService.applyOnOff()`（`IslandAccessibilityService.java:82` 起）能读：开关关了就拆 overlay，开了且 overlay 为空才建，建完刷新磁贴。无障碍服务本身很薄，重活在 overlay 里——和本项目的分工一致，服务被系统重绑时不容易带崩状态。

## 回答工程问题

- **它的数据从哪来？** 通知监听事件 + 15 秒对账 + 无障碍窗口事件。没有高频轮询，岛静止时基本不干活。
- **窗口怎么不挡触摸？** 绘制窗天生 `NOT_TOUCHABLE`，触摸只在一个小窗上。不是全屏透明层再算穿透。
- **发布包和源码一致吗？** 窗口参数、挂窗顺序、诊断字符串都对得上。读它的源码做决策没问题。

证据等级分开说：上面四条是反编译直接读到的；「1×1 是为了免第一帧闪烁」是根据顺序推的；它在国产 ROM 上卡不卡、划后台活不活，静态分析回答不了，没装机就不下结论。

iOS 那边没做逆向：没有对口的开源 IPA 发布包可剖，dragy-dash 源码已经把限制写清了。拿安卓的逆向顶 iOS 是糊弄，不干。
