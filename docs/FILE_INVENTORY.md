# 文件清单（2026-12-30）

## 现存（main @ afb78b6，共 15 个）
| 路径 | 行数 | 职责 |
|---|---|---|
| .github/workflows/build-apk.yml | 68 | CI：装 SDK/NDK、编译 TinyASR Rust 库、下载模型、构建 APK、推 apk-output 分支 |
| README.md | 57 | 功能/分类/MCP/提醒说明与许可证披露 |
| build.gradle | 1 | AGP 8.5.2 插件声明 |
| settings.gradle | 4 | 仓库源与模块 |
| gradle.properties | 3 | AndroidX 开关、JVM 参数 |
| app/build.gradle | 20 | SDK 版本、arm64、CMake、依赖 |
| app/src/main/AndroidManifest.xml | 28 | 权限、Activity/Receiver/FileProvider |
| app/src/main/cpp/CMakeLists.txt | 6 | 导入 libtinyasr.a、编 JNI 库 |
| app/src/main/cpp/native.cpp | 96 | JNI 转写：加载模型、喂 PCM、抽 JSON text 拼接 |
| app/src/main/cpp/tinyasr.h | 174 | TinyASR C API 头文件（上游拷贝） |
| app/src/main/java/com/vinci/tinyrecorder/MainActivity.java | 1182 | 全部 UI + 录音 + 知识库 + 分类 + 日历 + MCP |
| app/src/main/java/com/vinci/tinyrecorder/Reminders.java | 164 | 提醒表/调度/通知 |
| app/src/main/java/com/vinci/tinyrecorder/ReminderReceiver.java | 50 | 到点/完成/延后 |
| app/src/main/java/com/vinci/tinyrecorder/BootReceiver.java | 12 | 开机恢复提醒 |
| app/src/main/res/xml/file_paths.xml | 2 | FileProvider 路径 |

不在仓库内（CI 生成）：`app/libs/arm64-v8a/libtinyasr.a`、`app/src/main/assets/{zh.tzf,silero_vad.onnx,tinypar.tpar}`、Gradle Wrapper。

## 本次新增（分支 jide-memory-v2）
| 路径 | 职责 |
|---|---|
| app/src/main/java/com/vinci/tinyrecorder/MemoryDb.java | schema v2 迁移、备份、原始稿冻结、标签/音频资产/审计表、FTS5 搜索 |
| app/src/test/java/com/vinci/tinyrecorder/MemoryDbTest.java | 纯逻辑单测 |
| docs/BASELINE.md / FILE_INVENTORY.md / FILE_CHANGE_MATRIX.md / NEW_FILES.md / MIGRATION_PLAN.md / TEST_PLAN.md | 盘点与计划文档 |

## 删除 / 迁移
无文件删除、无重命名。数据库只增表（见 MIGRATION_PLAN.md），旧数据原地保留。
