#!/system/bin/sh
# 奶龙看门狗（六问题修复第 2 问，专用模块，不带 APK 不带 priv-app）。
#
# 锁屏清理是 FORCE STOP：进程、无障碍绑定、闹钟在同一次清理里全没，
# 进程里写多少事件保活都等不到事件。这个脚本是那个进程外的东西，
# 45 秒一轮做三件事，顺序有讲究：
#   1. 你亲手停了守护（guard_enabled=false）就什么都不做。
#   2. 修无障碍名单：合并补回自己，别家条目一个字节不动；名单有但
#      进程不在时只动自己那条摘下再挂上，10 分钟内只跳一次。
#   3. 进程不在才拉守护。每轮干了什么追加一行日志，只追加不清理。
# 名单规矩跟 App 里的 AccessibilityList 一份：两种形态都认、写回
# 全名只留一条、认不出的条目也保留。Maple 那条冲掉过一次，不再犯。
#
# 2026-12-21 23:16 实锤后对照过一遍：HyperOS 不给第三方应用读
# enabled_accessibility_services，App 读到假空差点写成只有奶龙
# 一条，那边现在读空一律不写。这边是 root，settings get 读得到
# 原文，所以不用照抄硬闸——名单真只剩别家时合并本来就安全，
# 真空了也得能把奶龙写回去。但旧版有两个同款坑，这版堵上：
#   1. settings get 失败时 cur 是空，旧版直接写只有奶龙一条。
#      现在看退出码，读失败这轮跳过名单；读到空或 null 也要连着
#      两轮（45 秒 apart）都空才敢信，一轮的空不当真。
#   2. 重绑第二跳旧版复读一次再合并，复读失败就会写成只有奶龙
#      一条。现在两跳都从这一轮验过的原文算，挂回的就是原文。

MODDIR=${0%/*}
LOG="$MODDIR/watchdog.log"
ME="com.nailong.shell/com.nailong.shell.NailongAccessibilityService"
ME_SHORT="com.nailong.shell/.NailongAccessibilityService"
REBIND_AT="$MODDIR/.last-rebind"

log() { echo "$(date '+%Y-%m-%d %H:%M:%S') $1" >> "$LOG"; }

# 名单合并：读 stdin 的名单原文，输出该写什么；已经对了就原样输出。
# 纯文本处理，离机桩测直接喂字符串真跑这段。
ensure_present() {
  cur="$1"
  if [ -z "$cur" ] || [ "$cur" = "null" ]; then echo "$ME"; return; fi
  out=""; placed=0; found=0
  oldifs=$IFS; IFS=:
  for p in $cur; do
    if [ "$p" = "$ME" ] || [ "$p" = "$ME_SHORT" ]; then
      found=1
      if [ $placed -eq 0 ]; then
        [ -n "$out" ] && out="$out:"
        out="$out$ME"; placed=1
      fi
    else
      [ -n "$out" ] && out="$out:"
      out="$out$p"
    fi
  done
  IFS=$oldifs
  if [ $found -eq 0 ]; then echo "$cur:$ME"; else echo "$out"; fi
}

without_me() {
  cur="$1"; out=""
  oldifs=$IFS; IFS=:
  for p in $cur; do
    if [ "$p" != "$ME" ] && [ "$p" != "$ME_SHORT" ]; then
      [ -n "$out" ] && out="$out:"
      out="$out$p"
    fi
  done
  IFS=$oldifs
  echo "$out"
}

contains_me() {
  case ":$1:" in
    *":$ME:"*|*":$ME_SHORT:"*) return 0 ;;
    *) return 1 ;;
  esac
}

# 离机桩测入口：NL_WATCHDOG_TEST=1 时只定义函数不跑循环
[ -n "$NL_WATCHDOG_TEST" ] && return 0 2>/dev/null

while [ "$(getprop sys.boot_completed)" != "1" ]; do sleep 5; done
sleep 20

# s212 root录屏IPC:App域exec su被FINASU拒(EACCES),改root守护代录零弹窗。
# App写 $IPC/req.txt("start <base>"),本脚本screenrecord分段写回同目录,
# status.txt报 recording/done;App写 stop.txt 本脚本kill -INT收尾。
record_loop() {
  IPC="/sdcard/Android/data/com.nailong.shell/files/record-ipc"
  while true; do
    if [ -f "$IPC/req.txt" ]; then
      base=$(sed -n 's/^start //p' "$IPC/req.txt" | head -n1 | tr -cd 'A-Za-z0-9-')
      rm -f "$IPC/req.txt" "$IPC/stop.txt"
      if [ -n "$base" ]; then
        echo "recording $base" > "$IPC/status.txt"
        log "root录屏开始 $base"
        idx=0
        while [ ! -f "$IPC/stop.txt" ]; do
          seg="$IPC/$base-seg$idx.mp4"
          screenrecord --size 720x1560 --bit-rate 4000000 --time-limit 170 "$seg" &
          pid=$!
          echo "$pid" > "$IPC/pid.txt"
          while kill -0 "$pid" 2>/dev/null; do
            if [ -f "$IPC/stop.txt" ]; then kill -INT "$pid" 2>/dev/null; break; fi
            sleep 1
          done
          wait "$pid" 2>/dev/null
          chmod 644 "$seg" 2>/dev/null
          idx=$((idx+1))
          [ -f "$IPC/stop.txt" ] && break
        done
        rm -f "$IPC/stop.txt" "$IPC/pid.txt"
        echo "done $base $idx" > "$IPC/status.txt"
        log "root录屏停止 $base 段=$idx"
      fi
    fi
    sleep 1
  done
}
record_loop &
log "看门狗起来了，45 秒一轮"
empty_rounds=0
while true; do
  if grep -q 'guard_enabled" value="false"' \
      /data/data/com.nailong.shell/shared_prefs/nailong.xml 2>/dev/null; then
    sleep 45; continue
  fi
  did=""
  cur=$(settings get --user 0 secure enabled_accessibility_services); rc=$?
  skip_list=0
  if [ $rc -ne 0 ]; then
    # 读失败不是名单空了，这轮名单一个字都不写，守护照常拉
    log "settings get 失败 rc=$rc，这轮跳过名单"
    skip_list=1; empty_rounds=0
  elif [ -z "$cur" ] || [ "$cur" = "null" ]; then
    empty_rounds=$((empty_rounds + 1))
    if [ $empty_rounds -lt 2 ]; then
      log "名单读到空（第 $empty_rounds 轮），先不写，等下一轮复读还是空才算真空"
      skip_list=1
    fi
  else
    empty_rounds=0
  fi
  if [ $skip_list -eq 0 ]; then
  enabled=$(settings get --user 0 secure accessibility_enabled)
  if [ "$enabled" != "1" ]; then
    settings put --user 0 secure accessibility_enabled 1
    did="$did 开了accessibility_enabled"
  fi
  if ! contains_me "$cur"; then
    log "名单里没有奶龙，原文=[$cur]"
    settings put --user 0 secure enabled_accessibility_services "$(ensure_present "$cur")"
    back=$(settings get --user 0 secure enabled_accessibility_services)
    if contains_me "$back"; then did="$did 名单补回(别家没动)"
    else did="$did 名单写了系统没认=[$back]"; fi
  elif ! pidof com.nailong.shell >/dev/null 2>&1; then
    # 名单有、进程没了：多半强停后没绑回来。重绑只跳自己那条，
    # 10 分钟内一次，系统真不给绑时不每分钟摘挂一遍
    now=$(date +%s); last=$(cat "$REBIND_AT" 2>/dev/null || echo 0)
    if [ $((now - last)) -ge 600 ]; then
      echo "$now" > "$REBIND_AT"
      settings put --user 0 secure enabled_accessibility_services "$(without_me "$cur")"
      sleep 1
      # 挂回这一轮验过的原文，一字不改，不复读
      settings put --user 0 secure enabled_accessibility_services "$cur"
      back=$(settings get --user 0 secure enabled_accessibility_services)
      if [ "$back" = "$cur" ]; then did="$did 重绑了自己那条"
      else did="$did 重绑挂回回读不一致=[$back]"; fi
    fi
  fi
  fi
  if ! pidof com.nailong.shell >/dev/null 2>&1; then
    out=$(am start-foreground-service --user 0 -n com.nailong.shell/.ShellService \
      -a com.nailong.shell.START 2>&1)
    did="$did 拉守护=[$out]"
  fi
  [ -n "$did" ] && log "这一轮:$did"
  sleep 45
done
