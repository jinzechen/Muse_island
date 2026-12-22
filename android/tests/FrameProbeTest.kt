package io.github.jinzechen.museisland

/** 黑屏像素判据+底两带桩测。跑法见 android/BUILDING.md */
private var checks = 0; private var failures = 0
private fun check(name: String, ok: Boolean, detail: String = "") {
    checks++; if (!ok) { failures++; println("FAIL $name $detail") }
}

fun main() {
    val bg = FrameProbePolicy.BG
    val white = 0xFFFFFFFF.toInt()
    // 黑帧形态：整块背景色
    check("纯背景判黑", FrameProbePolicy.analyze(IntArray(6144) { bg }).black)
    check("空数组判黑", FrameProbePolicy.analyze(IntArray(0)).black)
    // 正常深色页：1% 白字
    val text = IntArray(6144) { if (it % 100 == 0) white else bg }
    check("1%白字不黑", !FrameProbePolicy.analyze(text).black,
        FrameProbePolicy.analyze(text).describe())
    // 半屏亮图
    val half = IntArray(6144) { if (it < 3072) 0xFF808080.toInt() else bg }
    check("半屏亮图不黑", !FrameProbePolicy.analyze(half).black)
    // 近背景噪点（通道差<=24）不误判成内容
    val noise = IntArray(6144) { 0xFF1A1A22.toInt() }
    check("近背景噪点仍判黑", FrameProbePolicy.analyze(noise).black,
        FrameProbePolicy.analyze(noise).describe())
    // 骨架：极少量灰块 0.1%
    val skeleton = IntArray(6144) { if (it % 1000 == 0) 0xFF404040.toInt() else bg }
    check("骨架0.1%判黑", FrameProbePolicy.analyze(skeleton).black,
        FrameProbePolicy.analyze(skeleton).describe())
    // 通话大图：大面积彩色
    val call = IntArray(6144) { 0xFFC08040.toInt() }
    check("通话大图不黑", !FrameProbePolicy.analyze(call).black)
    // 底两带：中间永不覆盖（旧整屏底盖网页的回归钉）
    run {
        val bands = BackdropBandPolicy.bands(2772, 273, 2252)
        check("两带上带", bands.size == 2 && bands[0] == (0 until 273), "$bands")
        check("两带下带", bands.size == 2 && bands[1] == (2252 until 2772), "$bands")
        check("两带中间透明", bands.none { 1000 in it })
        val unset = BackdropBandPolicy.bands(2772, 273, Int.MAX_VALUE)
        check("几何未喂下带空", unset.size == 1 && unset[0] == (0 until 273), "$unset")
        check("top=0上带空", BackdropBandPolicy.bands(2772, 0, 2252)
            .let { it.size == 1 && it[0] == (2252 until 2772) })
        check("越界钳制不盖中间", BackdropBandPolicy.bands(100, -5, 500).isEmpty())
        check("高度0无带", BackdropBandPolicy.bands(0, 10, 20).isEmpty())
    }
    println("FrameProbeTest checks=$checks failures=$failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}
