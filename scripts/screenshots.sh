#!/usr/bin/env bash
# 「记得」模拟器逐屏截图验收（CI 用）。
# 原则：切页靠 uiautomator dump 解析文字/content-desc 的 bounds 点按，不写死坐标；
# 某一页点不到只记录到 missing.log 并继续，不整体失败；每页同时回传截图 + UI dump。
set -u
PKG="com.vinci.tinyrecorder"
OUT="${1:-screenshots}"
mkdir -p "$OUT"
: > "$OUT/missing.log"
: > "$OUT/steps.log"

log() { echo "[screenshots] $*" | tee -a "$OUT/steps.log"; }
miss() { echo "$*" >> "$OUT/missing.log"; log "MISS: $*"; }

dump_ui() { # $1=输出 xml 路径
  adb shell uiautomator dump /sdcard/window_dump.xml >/dev/null 2>&1
  adb pull /sdcard/window_dump.xml "$1" >/dev/null 2>&1
  [ -s "$1" ]
}

# 在 dump 里按 text 精确匹配（$2=exact）或包含匹配（$2=contains），或 content-desc 精确匹配（$2=desc），
# 输出中心坐标 "x y"；找不到返回非零。优先选 clickable 的祖先/自身节点。
find_xy() { # $1=xml $2=mode $3=needle
  python3 - "$1" "$2" "$3" <<'PY'
import re, sys
import xml.etree.ElementTree as ET
path, mode, needle = sys.argv[1], sys.argv[2], sys.argv[3]
try:
    root = ET.parse(path).getroot()
except Exception:
    sys.exit(1)
parent = {c: p for p in root.iter() for c in p}
def bounds(el):
    m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", el.get("bounds", ""))
    if not m: return None
    x1, y1, x2, y2 = map(int, m.groups())
    return (x1 + x2) // 2, (y1 + y2) // 2
best = None
for el in root.iter("node"):
    text = el.get("text", "") or ""
    desc = el.get("content-desc", "") or ""
    hit = (mode == "exact" and text == needle) or \
          (mode == "contains" and needle in text) or \
          (mode == "desc" and desc == needle) or \
          (mode == "desc-contains" and needle in desc)
    if not hit:
        continue
    # 向上找 clickable 节点，点它更可靠；找不到就点文字自身
    node, hops = el, 0
    while node is not None and node.get("clickable") != "true" and hops < 6:
        node = parent.get(node); hops += 1
    xy = bounds(node if node is not None and node.get("clickable") == "true" else el)
    if xy:
        if node is not None and node.get("clickable") == "true":
            best = xy; break
        best = best or xy
if best:
    print(best[0], best[1])
else:
    sys.exit(1)
PY
}

tap_needle() { # $1=mode $2=needle $3=说明
  local xml="$OUT/.current.xml" xy
  for i in 1 2 3; do
    if dump_ui "$xml" && xy="$(find_xy "$xml" "$1" "$2")"; then
      log "tap $3 ($1:$2) @ $xy"
      adb shell input tap $xy >/dev/null 2>&1
      sleep 2
      return 0
    fi
    sleep 2
  done
  miss "点不到：$3 ($1:$2)"
  return 1
}

shot() { # $1=文件名（不含扩展名） $2=说明
  sleep 1
  if adb shell screencap -p "/sdcard/$1.png" >/dev/null 2>&1 && adb pull "/sdcard/$1.png" "$OUT/$1.png" >/dev/null 2>&1; then
    log "shot $1.png ($2)"
  else
    miss "截图失败：$1 ($2)"
  fi
  dump_ui "$OUT/$1.xml" || miss "dump 失败：$1 ($2)"
}

back() { adb shell input keyevent 4 >/dev/null 2>&1; sleep 2; }

# ---------- 启动 ----------
adb shell pm clear "$PKG" >/dev/null 2>&1 || true
adb logcat -c >/dev/null 2>&1 || true
adb shell am start -n "$PKG/.MainActivity" >/dev/null 2>&1
sleep 6
# 首次启动可能弹权限框：预授已在 workflow 用 install -g + pm grant 做过，这里兜底点掉系统弹窗
tap_needle contains "允许" "权限弹窗允许" >/dev/null 2>&1 || true
tap_needle contains "Allow" "permission allow" >/dev/null 2>&1 || true

shot 01-home "首页"

# ---------- 造一条种子条目（详情/整理页要有内容；失败则拍空状态） ----------
seed_ok=0
if tap_needle exact "知识库" "底栏知识库"; then
  shot 02-knowledge "知识库（空状态）"
  if tap_needle contains "新建条目" "新建条目按钮"; then
    # 编辑页第一个 EditText 是标题；用英文种子避免 adb input 中文问题
    if dump_ui "$OUT/.current.xml"; then
      xy="$(python3 - "$OUT/.current.xml" <<'PY'
import re, sys
import xml.etree.ElementTree as ET
root = ET.parse(sys.argv[1]).getroot()
for el in root.iter("node"):
    if el.get("class", "").endswith("EditText"):
        m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", el.get("bounds", ""))
        if m:
            x1, y1, x2, y2 = map(int, m.groups())
            print((x1 + x2) // 2, (y1 + y2) // 2)
            break
PY
)"
      if [ -n "${xy:-}" ]; then
        adb shell input tap $xy >/dev/null 2>&1; sleep 1
        adb shell input text "ScreenshotSeed" >/dev/null 2>&1; sleep 1
        adb shell input keyevent 66 >/dev/null 2>&1; sleep 1
        adb shell input text "SeedBodyForScreenshotCheckTomorrow" >/dev/null 2>&1; sleep 1
        adb shell input keyevent 4 >/dev/null 2>&1; sleep 1  # 收键盘（可能退一页，下面会校验）
      fi
    fi
    # 保存按钮可能在屏外：先上滑再找
    adb shell input swipe 540 1800 540 600 400 >/dev/null 2>&1; sleep 1
    if tap_needle exact "保存" "保存条目"; then
      seed_ok=1
      shot 03-detail "详情（种子条目）"
      # 整理页：详情里「本地整理」入口
      if tap_needle contains "本地整理" "本地整理入口"; then
        sleep 3
        shot 04-organize "本地整理页"
        back
      else
        miss "整理页未拍到（详情无本地整理入口）"
      fi
      back
    else
      miss "种子条目保存失败，详情/整理页改拍空状态"
      back; back
    fi
  fi
fi
[ "$seed_ok" = 1 ] || log "种子条目未建成，后续页面按空状态验收"

# ---------- 逐页 ----------
tap_needle exact "首页" "底栏首页" || true
shot 05-home-after-seed "首页（有数据后）"

# 搜索：首页搜索条 content-desc=搜索记忆；点不到就退回知识库搜索框
if tap_needle desc "搜索记忆" "首页搜索入口"; then
  sleep 2; shot 06-search "搜索页"; back
else
  miss "搜索页未拍到"
fi

# 录音页：底栏「录音」标签进列表页（不点中央圆钮，避免真启动录音占麦克风）
if tap_needle exact "录音" "底栏录音"; then
  shot 07-record "录音页"
else
  miss "录音页未拍到"
fi

# 日历待办：底栏「日历」进待办页，再切日历视图各拍一张
if tap_needle exact "日历" "底栏日历"; then
  shot 08-todo "待办页"
  if tap_needle exact "日历" "待办页内日历切换"; then
    shot 09-calendar "日历视图"
  fi
else
  miss "待办/日历页未拍到"
fi

# 设置：回首页点 ⚙ 设置（content-desc=打开设置）
tap_needle exact "首页" "底栏首页" || true
if tap_needle desc "打开设置" "首页设置入口" || tap_needle contains "设置" "设置入口"; then
  shot 10-settings "设置页"
  adb shell input swipe 540 1800 540 600 400 >/dev/null 2>&1; sleep 1
  shot 11-settings-scroll "设置页（下半，备份区）"
  back
else
  miss "设置页未拍到"
fi

# ---------- 收尾：logcat + 崩溃检查 ----------
adb logcat -d > "$OUT/logcat.txt" 2>/dev/null || true
if grep -E "FATAL EXCEPTION|AndroidRuntime.*$PKG|UnsatisfiedLinkError|dlopen failed" "$OUT/logcat.txt" >/dev/null 2>&1; then
  log "WARNING: logcat 里有崩溃/原生库加载失败痕迹，见 logcat.txt"
  grep -E "FATAL EXCEPTION|UnsatisfiedLinkError|dlopen failed" "$OUT/logcat.txt" | head -20 >> "$OUT/missing.log" || true
else
  log "logcat 未见 FATAL/UnsatisfiedLinkError"
fi
log "完成。截图清单："
ls -1 "$OUT" | tee -a "$OUT/steps.log"
if [ -s "$OUT/missing.log" ]; then
  log "缺失/警告见 missing.log（不整体失败）"
fi
exit 0
