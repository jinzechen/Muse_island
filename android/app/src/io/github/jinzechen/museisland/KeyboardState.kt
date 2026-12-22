package io.github.jinzechen.museisland
// s112:学Kongbai一路真值+安全区(systemBars|displayCutout),键盘起零座位;
// applyKeyboardLayout唯一落点只吃这一份状态,不再各处自己算。
data class KeyboardState(val imePx:Int,val up:Boolean,val navPx:Int=0,
    val safeLeftPx:Int=0,val safeRightPx:Int=0,val safeTopPx:Int=0)
