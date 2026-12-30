# 「记得」本地 Qwen3 小模型升级（2026-12-30）

定版方案实施记录：双模型分工、数据边界、文件映射、模型源核实与未验证项。

## 职责分工（固定）

- **TinyASR**：音频转文字，保留现有模型与转写链路，不替换。
- **Qwen3（llama.cpp + GGUF）**：纯文本 LLM，不能听音频、不能做 ASR；只读 TinyASR
  转写结果，生成标题、摘要、要点、标签并抽取行程候选。
- **Java 确定性代码**：证据核验、时间解析、冲突检测、文件改名事务、数据库写入、
  用户确认、提醒调度。模型不得直接操作数据库、提醒、文件系统。
- **Muse（MCP）**：复杂多天路线规划。`propose_plan` 只把候选计划写入待确认列表，
  用户在 App 内逐条确认前绝不写 `reminders`；没有外部信息时须标注未知，不得编造。

## 仓库审计与文件映射（以真实代码为准）

实施前核对的真实地基（与方案描述的差异已按真实代码映射）：

| 方案概念 | 仓库真实实现 |
|---|---|
| OrganizerEngine | `LocalOrganizer.OrganizerEngine` 嵌套接口，`LlmOrganizer` 实现之 |
| kb.db / transcripts 冻结 | `MemoryDb` schema v2：`transcripts` 防改防删触发器、`edited_notes` 版本化、`audio_assets`、`audit_log` |
| 提醒系统 | `Reminders.schedule(ctx,id,triggerAt,remind,done)` + `reminders` 表 |
| MCP 服务 | `MainActivity` 内置 HTTP MCP（令牌鉴权、审计），本次新增 `propose_plan`/`list_pending_events` |
| NDK/CMake | `app/src/main/cpp/CMakeLists.txt` + `native.cpp`（TinyASR JNI），本次新增 `llm.cpp` 同 .so 静态链接 llama/ggml |
| 整理页/设置页 | `OrganizePage` / `SettingsPage` 沿用现有 UI 架构扩展 |

新增文件：`LlmEngine.java`、`llm.cpp`、`ModelManager.java`、`PromptBuilder.java`、
`OutputParser.java`、`OutputValidator.java`、`OrganizeTypes.java`、`LlmOrganizer.java`、
`OrganizeStore.java`、`RecordingRenameService.java`、`AutoOrganizer.java`、
`EventConfirmPage.java` 及对应单测。

Schema v3（只增不改，迁移前自动备份）：`extracted_events` 候选行程表
（pending/confirmed/dismissed）、`entries.title_manual` 手动标题标记。

## 模型策略与源核实（2026-12-30 实查 Hugging Face API）

- 官方 `Qwen/Qwen3-0.6B-GGUF`、`Qwen/Qwen3-1.7B-GGUF` 仓库**只有 Q8_0**
  （0.64GB / 1.83GB），没有 Q4_K_M。
- Q4_K_M 采用 bartowski imatrix 量化（基于 Qwen/Qwen3，Apache-2.0），
  体积与定版方案一致；下载 URL 锁定 HF revision，SHA-256 取自 HF LFS 元数据：

| 档位 | 文件 | 大小 | SHA-256 |
|---|---|---|---|
| 默认 Qwen3-0.6B Q4_K_M | `Qwen_Qwen3-0.6B-Q4_K_M.gguf` | 484,220,320 B | `9acfc1e001311f34b4252001b626f2e466d592a42065f66571bff3790d4e1b14` |
| 高质量 Qwen3-1.7B Q4_K_M | `Qwen_Qwen3-1.7B-Q4_K_M.gguf` | 1,282,439,584 B | `72c5c3cb38fa32d5256e2fe30d03e7a64c6c79e668ad84057e3bd66e250b24fb` |

  revision 分别锁定 `60b85c0e…` 与 `dcb19155…`（见 `ModelManager`）。
- MiniCPM4-0.5B 不纳入首期，后续用同一盲测集评估（见 `docs/LLM_BLIND_TEST.md`）。
- llama.cpp 锁定 **v1.2.0**（commit `7b923e60af99239b876f33c192b736623ab573cf`），
  CMake FetchContent 静态链接；上下文固定 4096、贪心采样（温度 0）、
  `/no_think` + 空 think 块关闭思考、只构建 arm64-v8a、原生 Release 优化。
- 模型独立下载到 `getNoBackupFilesDir()/models`：不进 APK、不进备份包
  （备份为白名单：kb.db + recordings/*.wav + 导出文件）、不进 Auto Backup。
  断点续传（Range）、SHA-256 校验通过才原子落盘、卸载只删模型文件。

## 数据边界（执行点）

- `transcripts` 原文永久冻结（触发器）；LLM 只读，整理结果另存 `edited_notes`
  新版本，`origin=llama.cpp-v1.2.0/Qwen3-*-Q4_K_M` 如实标注。
- 每条事项必须带 `evidence` 且为原文逐字连续片段（`OutputValidator`），
  不匹配整条丢弃并计数；地点不在原文出现则清空；日期不明降级待办不进日历。
- `reminders` 只能由 `OrganizeStore.confirmCandidate` 在用户逐条确认后写入，
  并调用 `Reminders.schedule`；无「自动入日历」开关，永远不提供。
- 用户手动改过的标题（`title_manual=1`）与整理字段（最新版 `origin=manual`）
  不被自动结果覆盖；标签只增合并。
- 改名事务：先 rename 真实文件再 DB 事务同步 `entries/recordings/audio_assets`，
  DB 失败回滚文件；只改系统默认标题；文件名 `{标题}_{yyyyMMdd-HHmm}.wav`。
- 全部本地处理，不上传录音与转写文本；MCP 保持最小权限、令牌鉴权、audit_log。

## 队列、回退与审计

- 转写与 LLM 共用单线程串行队列（`AutoOrganizer.INFERENCE_QUEUE`），
  ASR 与 LLM 永不同时高负载；先保存原文刷新 UI，再后台异步整理。
- 整理可取消、120 秒超时（触发 native cancel）；进程被杀后候选在库，
  详情页可手动重触发。
- 未下载/加载失败/超时/JSON 错误/证据全丢/改名失败/用户取消分别回退
  `LocalOrganizer`，`origin=local-rules` 如实标注，失败原因记 audit_log。
- 自动整理开关在设置页（默认开；模型未下载时自动整理走规则引擎）。
  若真机实测 0.6B 造成明显卡顿/内存压力，应把默认改为关、保留手动触发——
  此项待真机验证（见下）。

## 主机端验证（x86，非真机）

2026-12-30 在开发机用同一 `llm.cpp` + llama.cpp v1.2.0 + 真实 0.6B 模型跑通
JNI 生成管线：模型文件 SHA-256 与元数据一致；三例中文转写（明确时间+待办 /
口语多事项 / 无安排闲聊）均产出可解析 JSON 并经校验。实测暴露并已修复：
长规则提示词跟随差（改短规则+一例示范）、「明天」日期差一天（Java 相对日期
校正）、给闲聊编造示例时间（evidence 无时间线索整条丢弃）、坏 JSON（带提醒
重试一次）。主机单条耗时约 15–38 秒（1.5 核共享 CPU），不代表真机性能。

## 未验证项（不得伪称通过）

- **真机测试未验证**：中端 arm64 真机的耗时、峰值内存、温升、电量（0.6B 与 1.7B
  分别测）尚未记录；模拟器截图验收待 CI 构建后跑 screenshots workflow。
- 盲测集的 JSON 合法率/召回率/摘要忠实度需在真机下载模型后按
  `docs/LLM_BLIND_TEST.md` 实测，当前只有管线单测（假生成器）覆盖校验逻辑。
- 模型下载的断点续传与 SHA-256 已在代码层实现并单测哈希函数；
  真机大文件下载未验证。
