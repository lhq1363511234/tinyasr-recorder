# 离线录音 · 我的知识库

安卓录音转文字 + 个人知识库 App，代替系统录音软件。

- 录音（开始/暂停/停止、电平时长显示）、录音列表、播放、删除、分享
- 离线转写：Telegram 开源 TinyASR 简体中文模型打包在 APK 内，不上传、不需要 API key
- 知识库：转写自动入库；可手动新建/编辑条目（标题、正文、标签）；全文搜索（SQLite 子串匹配，中英文都可搜）；条目可复制/分享/删除
- 导出全部条目为 Markdown + JSON；可导入 JSON/文本
- 连接 Muse：条目详情、转写完成弹窗、录音菜单里都有「发给 Muse」（系统分享面板，选 Muse App 发送文字）和「发邮件给 Muse」（发到 vinci-muse@muse.ai，主题带时间，正文为转写全文，超长截断并注明）；知识库导出分享面板也可直接选 Muse / 邮件
- 数据全本地（SQLite + 应用私有目录）

连接 Muse 的方式与限制：分享和邮件都是单向发送，App 内不做账号登录、不收回复；Muse 的回复在 Muse App 里看。发之前内容只在手机本地，点了发送才经所选应用（Muse / 邮件）出去。

技术：原生 Java + JNI 调用 TinyASR Rust 静态库（arm64-v8a），GitHub Actions 云端构建。

来源与许可证：TinyASR https://github.com/dkaraush/tinyasr ，模型 https://huggingface.co/TelegramMessenger/TinyASR （仓库标注 Apache-2.0，HuggingFace 模型卡标注 GPL-3.0+；本 App 为个人自用，保留来源注明）。Silero VAD 为 MIT。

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
