#!/system/bin/sh
# 奶龙守护看门狗(模块侧,最后一层):进程真被 HyperOS 杀干净、闹钟和
# 无障碍绑定都没把人带回来时,60 秒内拉一次。只 pidof 一个包名,不
# 扫系统;用户在 App 里亲手停了守护(shared_prefs guard_enabled=false)
# 就绝不拉。装模块要用户点头+重启,没装之前这层不生效,别冒充。
while [ "$(getprop sys.boot_completed)" != "1" ]; do sleep 5; done
sleep 20
while true; do
  if ! grep -q 'guard_enabled" value="false"' \
      /data/data/com.nailong.shell/shared_prefs/nailong.xml 2>/dev/null; then
    if ! pidof com.nailong.shell >/dev/null 2>&1; then
      am start-foreground-service -n com.nailong.shell/.ShellService \
        -a com.nailong.shell.START >/dev/null 2>&1
    fi
  fi
  sleep 60
done
