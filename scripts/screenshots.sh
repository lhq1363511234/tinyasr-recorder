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

# ---------- 系统弹窗兜底 ----------
# 模拟器抖动时会出现 Pixel Launcher ANR（"isn't responding"）弹窗，
# 叠在录音权限弹窗上，脚本点不到 Allow、底栏全 MISS（screenshots #2/#5 实测）。
# 这里在 dump 里识别 ANR/崩溃/权限/系统弹窗并点掉；只认系统文案或非本 App 包名的按钮，
# 不碰 App 自己的界面；点不到也不记 missing（兜底失败不算页面缺失）。
find_dialog_action() { # $1=xml，输出 "按钮文案 x y"；无弹窗返回非零
  python3 - "$1" "$PKG" <<'PY'
import re, sys
import xml.etree.ElementTree as ET
path, pkg = sys.argv[1], sys.argv[2]
try:
    root = ET.parse(path).getroot()
except Exception:
    sys.exit(1)
parent = {c: p for p in root.iter() for c in p}
nodes = list(root.iter("node"))
texts = [(el.get("text", "") or "") for el in nodes]
joined = "\n".join(texts)
pkgs = {(el.get("package", "") or "") for el in nodes}

def has(*phrases):
    return any(p in joined for p in phrases)

anr = has("isn't responding", "is not responding", "not responding",
          "没有响应", "无响应")
crash = has("keeps stopping", "has stopped", "已停止运行", "停止运行")
perm = any("permissioncontroller" in p for p in pkgs) or has(
    "to record audio", "to send you notifications", "录制音频", "发送通知")
# 按弹窗类型排按钮优先级（精确匹配，避免中文「允许」误点「不允许」）
if anr:
    wanted = ["Wait", "等待", "Close app", "关闭应用"]
elif crash:
    wanted = ["Close app", "关闭应用", "OK", "确定"]
elif perm:
    wanted = ["While using the app", "使用应用时允许", "使用应用时",
              "Only this time", "仅这一次", "Allow", "允许"]
else:
    # 其他系统弹窗：只点非本 App 包名的通用确认按钮
    wanted = ["Got it", "知道了", "Dismiss", "OK", "确定"]
    nodes = [el for el in nodes if (el.get("package", "") or "") not in ("", pkg)]

def bounds(el):
    m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", el.get("bounds", ""))
    if not m: return None
    x1, y1, x2, y2 = map(int, m.groups())
    return (x1 + x2) // 2, (y1 + y2) // 2

for label in wanted:
    for el in nodes:
        if (el.get("text", "") or "") != label:
            continue
        node, hops = el, 0
        while node is not None and node.get("clickable") != "true" and hops < 6:
            node = parent.get(node); hops += 1
        xy = bounds(node if node is not None and node.get("clickable") == "true" else el)
        if xy:
            print(label, xy[0], xy[1])
            sys.exit(0)
sys.exit(1)
PY
}

dismiss_dialogs() { # 循环点掉叠放的弹窗（ANR 下面常压着权限框），最多 8 轮
  local xml="$OUT/.dialog.xml" action label x y round
  for round in 1 2 3 4 5 6 7 8; do
    dump_ui "$xml" || return 0
    action="$(find_dialog_action "$xml")" || return 0
    # 输出是「按钮文案 x y」，文案可能带空格（While using the app），坐标取最后两个字段
    x="$(echo "$action" | awk '{print $(NF-1)}')"
    y="$(echo "$action" | awk '{print $NF}')"
    label="${action% $x $y}"
    case "$x$y" in *[!0-9]*) return 0 ;; esac
    log "dismiss dialog: tap '$label' @ $x $y (round $round)"
    adb shell input tap "$x" "$y" >/dev/null 2>&1
    sleep 2
  done
  log "WARNING: 弹窗点了 8 轮还没清完，继续往下跑"
  return 0
}

tap_needle() { # $1=mode $2=needle $3=说明
  local xml="$OUT/.current.xml" xy
  for i in 1 2 3; do
    dismiss_dialogs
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
  dismiss_dialogs
  sleep 1
  if adb shell screencap -p "/sdcard/$1.png" >/dev/null 2>&1 && adb pull "/sdcard/$1.png" "$OUT/$1.png" >/dev/null 2>&1; then
    log "shot $1.png ($2)"
  else
    miss "截图失败：$1 ($2)"
  fi
  dump_ui "$OUT/$1.xml" || miss "dump 失败：$1 ($2)"
}

back() { adb shell input keyevent 4 >/dev/null 2>&1; sleep 2; dismiss_dialogs; }

# 等界面出现某文案（轮询 dump，最长 $2 秒）；出现返回 0
wait_text() { # $1=文案 $2=最长秒
  local xml="$OUT/.wait.xml" waited=0
  while [ "$waited" -lt "$2" ]; do
    if dump_ui "$xml" && grep -q "$1" "$xml"; then return 0; fi
    sleep 3; waited=$((waited + 3))
  done
  return 1
}

# ---------- 启动 ----------
# 顺序定死（2026-12-31 screenshots #18 失败教训）：先清数据，再注入配置，
# 清完重新预授权限（pm clear 会撤销 workflow 里先授的权限），最后只启动一次。
# 注入前绝不先启动 App：首启会弹权限框，force-stop 后任务已死，授权完落回桌面。
adb shell pm clear "$PKG" >/dev/null 2>&1 || true
adb shell pm grant "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
adb shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
# 整理大脑真机链验证：BRAIN_TOKEN 由 workflow secret 注入（不进仓库/日志），
# 写进 App 的 settings prefs（debug 包 run-as 可写），等同用户在设置页填好保存。
BRAIN_URL="${BRAIN_URL:-https://xhh.zh.kg}"
BRAIN_MODEL="${BRAIN_MODEL:-Qwen3.8-Flash}"
if [ -n "${BRAIN_TOKEN:-}" ]; then
  log "注入整理大脑配置（地址/模型见 workflow，令牌不打印）"
  # XML 转义令牌后经 stdin 写入，避免出现在命令行/日志
  python3 -c 'import os,xml.sax.saxutils as x; print(x.escape(os.environ["BRAIN_TOKEN"]))' > "$OUT/.tok.xml"
  adb shell "run-as $PKG mkdir -p shared_prefs" >/dev/null 2>&1 || true
  { echo '<?xml version="1.0" encoding="utf-8" standalone="yes" ?>'
    echo '<map>'
    echo '    <boolean name="remote_brain_enabled" value="true" />'
    echo "    <string name=\"remote_brain_url\">$BRAIN_URL</string>"
    printf '    <string name="remote_brain_token">%s</string>\n' "$(cat "$OUT/.tok.xml")"
    echo "    <string name=\"remote_brain_model\">$BRAIN_MODEL</string>"
    echo '</map>'
  } | adb shell "run-as $PKG sh -c 'cat > shared_prefs/settings.xml'" >/dev/null 2>&1 \
    && log "整理大脑配置已注入" || miss "整理大脑配置注入失败（run-as 不可用？）"
  rm -f "$OUT/.tok.xml"
else
  log "未提供 BRAIN_TOKEN，跳过整理大脑真机链（只拍界面）"
fi
adb logcat -c >/dev/null 2>&1 || true
adb shell am start -n "$PKG/.MainActivity" >/dev/null 2>&1
sleep 6
# 模拟器抖动可能叠 Pixel Launcher ANR 框且出现有延迟，多轮兜底点掉（约 10 秒窗口）。
# 权限已在清数据后预授，正常不该再弹权限框；弹了也由 dismiss_dialogs 点掉。
for i in 1 2 3 4 5; do
  dismiss_dialogs
  sleep 2
done
# 前台校验：不在记得就再拉一次并记 missing，绝不拿启动器截图冒充首页（#18 就是这么废的）
if dump_ui "$OUT/.fg.xml" && ! grep -q "package=\"$PKG\"" "$OUT/.fg.xml"; then
  miss "启动后前台不是记得（疑落回桌面），重试启动一次"
  adb shell am start -n "$PKG/.MainActivity" >/dev/null 2>&1
  sleep 6
  dismiss_dialogs
  if dump_ui "$OUT/.fg.xml" && ! grep -q "package=\"$PKG\"" "$OUT/.fg.xml"; then
    miss "重试后前台仍不是记得，见 01-home 截图与 logcat"
  else
    log "重试启动后已进入记得前台"
  fi
else
  log "已进入记得前台"
fi

shot 01-home "首页"

# ---------- 造一条种子条目（详情/整理页要有内容；失败则拍空状态） ----------
# 2027-01-01 修：新建页有标题/标签/摘要/要点/待办/正文 6 个输入框，正文在屏外，
# 旧脚本把正文打进了别的框，种子只有标题、整理页报「还没有正文」。
# 改为直接往 kb.db 注入带正文的种子（FTS 触发器会自动同步），UI 输入只作兜底。
# 种子必须中文相对时间句：英文种子时模型把 evidence 译成中文，逐字校验整条丢弃，
# 行程/提醒链验不到（screenshots #29 实测）。中文证据逐字命中才生成行程候选。
SEED_BODY="明天下午三点提醒我给妈妈打电话，这是第一次测试整理记忆库。"
seed_ok=0
seed_db_ok=0
now_ms=$(( $(date +%s) * 1000 ))
# sqlite3 路径逐个试（run-as 的 PATH 不一定含 /system/bin）
for SQLITE in sqlite3 /system/bin/sqlite3; do
  if adb shell "run-as $PKG $SQLITE files/kb.db \"INSERT INTO entries(title,body,tags,created,updated,category_id) VALUES('ScreenshotSeed','$SEED_BODY','',$now_ms,$now_ms,0);\"" >/dev/null 2>&1; then
    body_len="$(adb shell "run-as $PKG $SQLITE files/kb.db \"SELECT length(body) FROM entries WHERE title='ScreenshotSeed';\"" 2>/dev/null | tr -d '\r ')"
    case "$body_len" in
      ''|*[!0-9]*) log "种子 DB 注入后校验失败（sqlite=$SQLITE body_len=$body_len）" ;;
      *) if [ "$body_len" -gt 10 ]; then seed_db_ok=1; log "种子已注入 DB（正文 $body_len 字，sqlite=$SQLITE）"; break; fi ;;
    esac
  fi
done
[ "$seed_db_ok" = 1 ] || log "sqlite3 不可用或注入失败，走 UI 兜底（中文输入不可靠，行程链可能验不到）"

# 点标签下方输入框（标签 TextView 在框上方）：$1=标签文案
tap_below_label() {
  local xml="$OUT/.current.xml" xy
  dump_ui "$xml" || return 1
  xy="$(python3 - "$xml" "$1" <<'PY'
import re, sys
import xml.etree.ElementTree as ET
root = ET.parse(sys.argv[1]).getroot()
for el in root.iter("node"):
    if (el.get("text", "") or "") == sys.argv[2] and not el.get("class", "").endswith("EditText"):
        m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", el.get("bounds", ""))
        if m:
            x1, y1, x2, y2 = map(int, m.groups())
            print((x1 + x2) // 2, y2 + 90)
            break
PY
)"
  [ -n "${xy:-}" ] || return 1
  adb shell input tap $xy >/dev/null 2>&1; sleep 1
}

# 静默点按（不记 missing）：导航重试用，最终失败由调用方记一次
tap_quiet() { # $1=mode $2=needle
  local xml="$OUT/.current.xml" xy
  dismiss_dialogs
  if dump_ui "$xml" && xy="$(find_xy "$xml" "$1" "$2")"; then
    adb shell input tap $xy >/dev/null 2>&1; sleep 2; return 0
  fi
  return 1
}

# 回到底栏某页：详情/整理页没有底栏，逐级 back 重试（#29 保存后底栏全 MISS 的修法）
goto_bottom() { # $1=底栏文案
  local i
  for i in 1 2 3 4; do
    if tap_quiet exact "$1"; then log "已切到底栏：$1"; return 0; fi
    back
  done
  miss "回不到底栏：$1"
  return 1
}

# 行程候选勾选确认：dump 里找 content-desc 含「确认行程」的 CheckBox，
# 未勾选就点它（低置信/过去默认不勾，验收要走确认→提醒全链，必须勾上）
ensure_event_checked() {
  local xml="$OUT/.event.xml" state
  dump_ui "$xml" || return 1
  state="$(python3 - "$xml" <<'PY'
import sys
import xml.etree.ElementTree as ET
try:
    root = ET.parse(sys.argv[1]).getroot()
except Exception:
    print("none"); sys.exit(0)
for el in root.iter("node"):
    if "确认行程" in (el.get("content-desc", "") or ""):
        print("checked" if el.get("checked") == "true" else "unchecked")
        sys.exit(0)
print("none")
PY
)"
  case "$state" in
    checked) log "行程候选已勾选（默认勾选生效）" ;;
    unchecked)
      log "行程候选未勾选，点勾选框"
      tap_quiet desc-contains "确认行程" || miss "行程勾选框点不到" ;;
    *) miss "整理结果里没有行程候选（证据被丢弃？见 04b/04c 与 logcat）" ;;
  esac
}

# 保存后验提醒真落库 + 闹钟真排上：查 reminders 表与 dumpsys alarm
verify_reminder() {
  local rows alarm
  for SQLITE in sqlite3 /system/bin/sqlite3; do
    rows="$(adb shell "run-as $PKG $SQLITE files/kb.db \"SELECT title||'|'||trigger_at||'|remind='||remind||'|done='||done FROM reminders ORDER BY id DESC LIMIT 5;\"" 2>/dev/null | tr -d '\r')"
    [ -n "$rows" ] && break
  done
  if [ -n "${rows:-}" ]; then
    log "reminders 表：$rows"
    case "$rows" in
      *妈妈*) log "提醒已落库（给妈妈打电话）" ;;
      *) miss "reminders 表里没有给妈妈打电话的提醒：$rows" ;;
    esac
  else
    miss "reminders 表为空或查不到，行程未生成提醒"
  fi
  alarm="$(adb shell dumpsys alarm 2>/dev/null | grep -i -A2 -B2 "$PKG" | head -20)"
  if [ -n "$alarm" ]; then
    log "dumpsys alarm 含本 App 闹钟：$(echo "$alarm" | head -3 | tr '\n' ' ')"
  else
    miss "dumpsys alarm 里没有本 App 的闹钟（提醒未排闹钟？）"
  fi
}

organize_chain() { # 已在种子详情页时跑整理链
  shot 03-detail "详情（种子条目）"
  if tap_needle contains "AI 整理" "AI整理入口" || tap_needle contains "本地整理" "本地整理入口"; then
    shot 04-organize-running "整理进行中"
    if wait_text "确认保存" 120; then
      shot 04b-organize-result "整理结果（确认页）"
      adb shell input swipe 540 1800 540 700 400 >/dev/null 2>&1; sleep 1
      shot 04c-organize-events "整理结果（行程候选区）"
      # 行程候选必须存在且勾选，确认保存后才写提醒+排闹钟
      if dump_ui "$OUT/.events.xml" && grep -q "行程事项" "$OUT/.events.xml"; then
        log "行程候选区已生成"
      else
        miss "整理结果没有行程候选区（见 04b 顶部丢弃提示）"
      fi
      ensure_event_checked
      shot 04c2-event-checked "行程候选已勾选"
      if tap_needle exact "确认保存" "确认保存整理"; then
        sleep 2
        shot 04d-organize-confirm-dialog "确认保存弹窗（应含行程写入提醒）"
        if dump_ui "$OUT/.confirm.xml" && grep -q "行程写入提醒" "$OUT/.confirm.xml"; then
          log "确认弹窗含行程写入提醒"
        else
          miss "确认弹窗没提行程写入提醒（勾选未生效？）"
        fi
        tap_needle exact "保存" "弹窗保存" || true
        sleep 3
        shot 04e-detail-after-organize "整理保存后详情"
        verify_reminder
        # 去待办/日历页看提醒真出现，再回首页供后续逐页
        if goto_bottom "日历"; then
          shot 04f-reminder-list "待办页（行程提醒应在此）"
          if dump_ui "$OUT/.todo.xml" && grep -q "妈妈" "$OUT/.todo.xml"; then
            log "待办页可见给妈妈打电话提醒"
          else
            log "待办页首屏未见妈妈提醒（可能在即将到期分组需下滑，见截图）"
            adb shell input swipe 540 1800 540 700 400 >/dev/null 2>&1; sleep 1
            shot 04g-reminder-list-scroll "待办页下滑（行程提醒）"
          fi
          goto_bottom "首页" || true
        fi
      else
        miss "确认保存按钮点不到"
      fi
    else
      miss "整理结果 120 秒未出现（大脑连不上/超时？见截图与 logcat）"
      shot 04b-organize-timeout "整理超时现场"
    fi
    back
  else
    miss "整理页未拍到（详情无整理入口）"
  fi
  back
}

if tap_needle exact "知识库" "底栏知识库"; then
  shot 02-knowledge "知识库"
  if [ "$seed_db_ok" = 1 ]; then
    if tap_needle contains "ScreenshotSeed" "种子条目"; then
      seed_ok=1
      organize_chain
    else
      miss "知识库列表点不到种子条目"
    fi
  elif tap_needle contains "新建条目" "新建条目按钮"; then
    # UI 兜底：按标签定位标题框与正文框（正文框在屏外，先上滑露出）
    if tap_below_label "标题"; then
      adb shell input text "ScreenshotSeed" >/dev/null 2>&1; sleep 1
    fi
    adb shell input keyevent 4 >/dev/null 2>&1; sleep 1
    for i in 1 2 3; do
      adb shell input swipe 540 1800 540 600 400 >/dev/null 2>&1; sleep 1
      if tap_below_label "正文"; then break; fi
    done
    # 中文种子（adb input text 对中文支持因镜像而异，DB 注入才是主路径）
    adb shell input text "明天下午三点提醒我给妈妈打电话" >/dev/null 2>&1; sleep 1
    adb shell input keyevent 4 >/dev/null 2>&1; sleep 1
    adb shell input swipe 540 1800 540 600 400 >/dev/null 2>&1; sleep 1
    if tap_needle exact "保存" "保存条目"; then
      seed_ok=1
      organize_chain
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
  adb shell input swipe 540 1800 540 700 400 >/dev/null 2>&1; sleep 1
  shot 11-settings-brain "设置页（整理大脑配置）"
  # 测试连接：点到为止，轮询成功/失败文案后截图（令牌框是密码框，截图不露明文）
  if [ -n "${BRAIN_TOKEN:-}" ]; then
    if tap_needle exact "测试连接" "测试连接按钮"; then
      if wait_text "连接成功" 60; then log "测试连接成功"; else log "测试连接未见成功文案，见截图"; fi
      shot 11b-settings-brain-test "整理大脑测试连接结果"
    else
      # 按钮可能在屏外，再滑一屏找
      adb shell input swipe 540 1800 540 700 400 >/dev/null 2>&1; sleep 1
      if tap_needle exact "测试连接" "测试连接按钮（下滑后）"; then
        wait_text "连接成功" 60 || true
        shot 11b-settings-brain-test "整理大脑测试连接结果"
      else
        miss "测试连接按钮点不到"
      fi
    fi
  fi
  adb shell input swipe 540 1800 540 600 400 >/dev/null 2>&1; sleep 1
  shot 12-settings-scroll "设置页（下半，备份区）"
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
