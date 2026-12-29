# 记得 · 离线录音与个人记忆

本地优先的个人记忆系统：录音/导入→离线转写→原始记录保存→整理与结构化→标签/分类→全文检索→回顾与提醒→经授权由 Muse/MCP 查询。原话不可改、数据归用户、断网可用。升级盘点与计划见 docs/（BASELINE / FILE_INVENTORY / FILE_CHANGE_MATRIX / NEW_FILES / MIGRATION_PLAN / TEST_PLAN）。

## 记忆层 v2（本分支）

- 数据库 schema v2：迁移前自动备份到 files/backups/，只增表不删数据，事务迁移可回滚
- 原始转写冻结在 transcripts 表（触发器防改防删），整理稿/摘要走 edited_notes 独立版本
- 标签多对多、音频资产索引、MCP 操作审计日志
- 搜索升级 FTS5 全文（trigram 中文子串，1–2 字回退子串匹配）
- 导出 JSON 带 schema_version，导入兼容旧格式

安卓录音转文字 + 个人知识库 App，代替系统录音软件。

- 录音（开始/暂停/停止、电平时长显示）、录音列表、播放、删除、分享
- 离线转写：Telegram 开源 TinyASR 简体中文模型打包在 APK 内，不上传、不需要 API key
- 知识库：转写自动入库；可手动新建/编辑条目（标题、正文、标签）；全文搜索（SQLite 子串匹配，中英文都可搜）；条目可复制/分享/删除
- 导出全部条目为 Markdown + JSON；可导入 JSON/文本
- 连接 Muse：条目详情、转写完成弹窗、录音菜单里都有「发给 Muse」（系统分享面板，选 Muse App 发送文字）和「发邮件给 Muse」（发到 vinci-muse@muse.ai，主题带时间，正文为转写全文，超长截断并注明）；知识库导出分享面板也可直接选 Muse / 邮件
- 数据全本地（SQLite + 应用私有目录）

连接 Muse 的方式与限制：分享和邮件都是单向发送，App 内不做账号登录、不收回复；Muse 的回复在 Muse App 里看。发之前内容只在手机本地，点了发送才经所选应用（Muse / 邮件）出去。

技术：原生 Java + JNI 调用 TinyASR Rust 静态库（arm64-v8a），GitHub Actions 云端构建。

来源与许可证：TinyASR https://github.com/dkaraush/tinyasr 与模型 https://huggingface.co/TelegramMessenger/TinyASR 均为 Apache-2.0（2026-12-30 核查上游 LICENSE 原文；此前此处误写模型为 GPL-3.0+，已更正）。Silero VAD 为 MIT。保留来源与许可证声明，注明修改。

## 分类管理

- 预置分类：日记 / 学习 / 工作 / 想法，未分类为系统类不可删
- 知识库页「分类管理」：新建 / 重命名 / 删除分类（删分类不删内容，条目和录音变未分类）
- 录音列表点条目 →「改分类」；转写入库自动带录音的分类，改录音分类时已入库转写同步改
- 条目新建/编辑时可选分类；录音页和知识库页顶部都有分类筛选条（全部/各分类/未分类，带条目数）
- 搜索结果、条目详情显示分类；导出 Markdown/JSON 带分类字段，导入自动恢复分类（不存在的自动创建）
- 数据库原地升级：新增 categories、recordings 表和 entries.category_id 列，旧数据保留

## MCP 服务（让 Muse 直连管理）

App 内置轻量 MCP 服务（纯 Java ServerSocket，JSON-RPC 2.0 over HTTP），默认关闭。

开启：知识库页点「MCP 服务」→「开启服务」，弹窗显示本机 IP、端口 8765 和访问令牌（随机生成，可重置，重置后旧令牌失效）。开启后同一网络内凭令牌可读可写录音分类和知识库；服务随 App 前台运行，关 App 即停（后台常驻留 v2）。

Muse 侧连接：MCP 服务器地址 `http://手机IP:8765/mcp`，请求头 `Authorization: Bearer <令牌>`（或 URL 加 `?token=<令牌>`）。同一 Wi-Fi 用局域网 IP；手机装 Tailscale 后用其 100.x 地址，外网也能连。无令牌一律 401 拒绝。

工具：list_categories、create_category、rename_category、delete_category、list_recordings（可按分类筛选）、search_knowledge、get_entry、add_entry、set_entry_category、set_recording_category。另有 REST 备用（同样要令牌）：GET /api/categories、GET /api/search?q=关键词、GET /api/recordings?category=分类名。

明文 HTTP 说明：局域网/Tailscale 内直连没有域名证书，故 AndroidManifest 放行 usesCleartextTraffic；靠令牌校验 + 默认关闭 + 仅内网可达控制风险，不要把 8765 端口映射到公网。

## 日历 / 提醒（闹钟）

提醒不再连别的软件，全部在本 App 内：

- 顶部「日历/提醒」页签：上月视图（有安排的日子标 ● 数量，今天标「今」），点某天看当天提醒/日程列表，可在该日新建；「全部待提醒」看所有待触发 + 已完成
- 新建/编辑：标题、备注、日期、时间、重复（不重复/每天/每周）、提醒开关（关掉 = 只记事的日程，不响铃）、可关联一条知识库条目
- 列表点条目：编辑 / 标记完成（或恢复）/ 延后 10 分钟 / 看关联条目 / 删除
- 知识库条目详情有「⏰ 给这条设提醒」，标题和关联自动带上
- 到点：高重要性通知（heads-up）+ 闹钟铃声 + 震动 + 全屏提醒意图，通知带「完成」「延后10分钟」按钮；重复提醒触发后自动排下一次；一次性提醒触发后标记完成（点延后可再激活）
- 开机后自动恢复未触发提醒；关机期间错过的一次性提醒开机补发通知，不静默丢失

权限与降级：

- POST_NOTIFICATIONS：Android 13+ 首次打开运行时申请，不给则通知不弹（闹钟仍排，但看不到提醒，务必允许）
- SCHEDULE_EXACT_ALARM：Android 12+ 精确闹钟需用户在系统设置开启；保存提醒时若未开会弹窗引导去开启。未开时降级用非精确闹钟兜底，可能延迟几分钟
- RECEIVE_BOOT_COMPLETED：开机恢复提醒；VIBRATE：震动；USE_FULL_SCREEN_INTENT：锁屏全屏提醒（Android 14+ 部分机型需在设置里允许，未允许时降级为 heads-up 通知）
- 提醒数据存本地 SQLite reminders 表（原地升级加表，旧知识库/分类数据保留）

MCP 新增工具（Muse 可直接往本软件设提醒）：list_reminders、add_reminder（title + time「yyyy-MM-dd HH:mm」或 trigger_at 毫秒，可带 note/repeat/remind/entry_id）、complete_reminder、delete_reminder、list_events（from/to 日期范围查日程）。
