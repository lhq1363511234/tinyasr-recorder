# 逐文件变更矩阵

原则：渐进重构、只增不改数据、单人可维护。不为凑架构拆空壳；MainActivity 的大拆分排在
数据安全（阶段 2）与搜索（阶段 5）之后，逐块搬且每块可单独验收。

| 文件 | 处置 | 理由 / 依赖 / 测试 |
|---|---|---|
| MainActivity.java | 修改（小步） | 本次仅接 MemoryDb.migrate、FTS 搜索、导出 schema_version、导入兼容、MCP 审计。后续按 UI/录音/MCP 三块拆，见 NEW_FILES.md 路线 |
| Reminders.java | 保留 | 提醒已完整（精确闹钟降级、开机补发、重复推进）；后续补时区/重复单测与 reminder→memory 关联字段 |
| ReminderReceiver.java / BootReceiver.java | 保留 | 逻辑正确；后续随 Reminders 一起补测试 |
| native.cpp | 保留（后续改） | 能转写；后续加进度回调、取消、模型常驻、错误码而非错误字符串混入正文 |
| tinyasr.h | 保留 | 上游头文件，随上游版本更新并记录版本（当前 API v10） |
| CMakeLists.txt | 保留 | 导入静态库方式可用；后续加构建期校验 lib 存在性报错 |
| AndroidManifest.xml | 保留（后续改） | 权限齐全；后续评估 allowBackup、usesCleartextTraffic 收窄、录音前台服务 |
| file_paths.xml | 保留 | 分享/导出需要 |
| app/build.gradle | 修改 | 加 testImplementation junit；后续加 gradle wrapper、lint 配置、versionCode 策略 |
| build.gradle / settings.gradle / gradle.properties | 保留 | 无需改 |
| build-apk.yml | 修改 | 构建失败可见（去 set +e）、加 testDebugUnitTest；后续加缓存、APK sha256、lint |
| README.md | 修改 | 许可证更正为 Apache-2.0（代码+模型）、补「记得」v2 说明与文档索引 |
| MemoryDb.java | 新建 | 见 NEW_FILES.md |
| MemoryDbTest.java | 新建 | 纯逻辑单测，CI 执行 |
| docs/*.md（6 份） | 新建 | 与代码同步维护 |

## 后续拆分路线（未在本分支实施，避免一次性推倒）
1. `McpServer.java`：从 MainActivity 搬出 HTTP/JSON-RPC/工具注册，加权限分级与确认流。
2. `Recorder.java`：录音状态机、流式写文件（替代全内存缓冲）、异常恢复。
3. `AsrEngine.java`：模型常驻、任务队列、进度/取消/重试。
4. `MemoryRepository.java`：entries/transcripts/edited_notes/tags 的读写收口，UI 不再直连 SQL。
5. UI 分页：首页/详情/搜索/整理/设置，覆盖空/加载/错误/权限态与无障碍标签。
每步保持旧功能可用并跑 TEST_PLAN.md 对应项。
