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
