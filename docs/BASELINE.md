# 基线盘点（阶段 0，2026-12-30 实测）

仓库：`lhq1363511234/tinyasr-recorder`，分支 `main`，HEAD `afb78b6`（补 gradle.properties 开启 AndroidX）。
共 15 个文件、1867 行。历史清单基本属实，但 MainActivity 已是 1182 行（非约 870 行），
提醒/日历与 MCP 已落地（非「开发中」）。

## 现有架构
- 原生 Java 单 Activity（`MainActivity` 1182 行）：录音、知识库、分类、日历/提醒、MCP 服务全在一个类。
- `Reminders.java`（164 行）：提醒表、闹钟调度、通知；`ReminderReceiver`/`BootReceiver` 处理到点/开机恢复。
- SQLite（`files/kb.db`，无 SQLiteOpenHelper、无 user_version）：`entries / categories / recordings / reminders`，
  靠 `CREATE TABLE IF NOT EXISTS` + `PRAGMA table_info` 原地加列升级。
- 录音：AudioRecord 16kHz 单声道 PCM，内存缓冲，停录写 WAV 到 externalFiles/recordings。
- ASR：JNI `nativeTranscribe` → TinyASR Rust 静态库（arm64），模型 zh.tzf + silero_vad.onnx + tinypar.tpar
  由 CI 从 HuggingFace 下载打进 assets，首启解压到 filesDir。每次转写重新加载模型。
- MCP：纯 Java ServerSocket，端口 8765，JSON-RPC 2.0 over HTTP，Bearer 令牌（或 ?token=），默认关闭，
  15 个工具（分类/录音/搜索/条目/提醒/日程），另有 3 个 REST GET。服务随 App 前台运行，关 App 即停。
- 搜索：SQLite `LIKE %q%` 子串（标题/正文/标签）。
- 导入导出：JSON 数组 + Markdown 导出到 externalFiles/export；导入 JSON 数组或纯文本。
- 构建：无 Gradle Wrapper；CI（GitHub Actions）装 Gradle 8.9 + SDK34 + NDK26，编译 TinyASR Rust 库、
  下载模型、assembleDebug，产物强推 `apk-output` 分支。compileSdk/targetSdk 34，minSdk 26，仅 arm64-v8a。
  唯一依赖 androidx.core 1.13.1。无任何测试。

## 许可证核查（2026-12-30 查上游原文）
- TinyASR 代码（github.com/dkaraush/tinyasr 的 LICENSE）：**Apache-2.0**。
- 模型（huggingface.co/TelegramMessenger/TinyASR 的 LICENSE 与模型卡）：**Apache-2.0**。
- 旧 README 写的「模型卡标注 GPL-3.0+」已过时，本次已更正。Silero VAD 为 MIT。
- 义务：保留版权与许可证声明、注明修改；无 copyleft 义务。本仓库自身尚无 LICENSE 文件（待用户决定）。

## 已知缺陷 / 风险清单
1. 原始转写与可编辑正文同存 `entries.body`，编辑即覆盖原话（违反「原话不可改」）→ v2 用 transcripts 冻结。
2. 无数据库版本号、无迁移前备份、无事务迁移 → v2 schema_meta + 备份 + 事务。
3. MCP 无审计、无权限分级；令牌明文存 SharedPreferences；HTTP 明文（已在 README 披露限局域网/Tailscale）。
4. CI 构建步骤 `set +e` 吞失败，红了也看不出来 → 本次改为失败可见并加单测。
5. 无 gradlew，本地构建依赖系统 Gradle；模型与原生库不在仓库内，本地 assemble 需先按 CI 步骤备齐。
6. 转写无进度/取消/重试状态机，模型每次重载；录音全内存缓冲，长录音有 OOM 风险。
7. 删除为硬删除（条目/录音），无回收站；导出不含音频文件与校验值；导入无去重/冲突处理。
8. `allowBackup=true` 且数据库含个人记忆，云备份行为需用户知情（设置页后续披露）。

## 可复现基线
CI 即基线：push main 触发 build-apk，产物在 apk-output 分支。本地无 Java/Android SDK 时无法构建，
只能做 SQL 层验证（见 TEST_PLAN.md）。
