# 新增文件说明

## app/src/main/java/com/vinci/tinyrecorder/MemoryDb.java
- 职责：「记得」记忆层数据库 v2——迁移、备份、原始稿保护、FTS5 搜索、审计。
- 公开接口：
  - `SCHEMA_VERSION = 2`
  - `migrate(Context, SQLiteDatabase)`：启动调用；版本不足时先备份 kb.db 到 files/backups/，
    再事务内建表+回填；幂等。线程：主线程启动期调用（回填量为个人数据规模）；FTS 自愈同理。
  - `searchIds(SQLiteDatabase, String) -> List<Long>|null`：FTS5 全文搜索；null 表示回退 LIKE
    （FTS 不可用或查询 <3 字）。中文：trigram 分词支持 ≥3 字子串，1–2 字走 LIKE 不漏检。
  - `audit(SQLiteDatabase, actor, action, target, result)`：写审计，失败静默；不记令牌/正文。
- 新表：schema_meta、transcripts（raw_text 触发器防改防删）、edited_notes（整理稿/摘要/要点/待办/关键词，
  带版本）、tags + entry_tags（多对多）、audio_assets（路径/格式/时长/大小/sha256/删除标记）、
  audit_log、entries_fts（FTS5 虚拟表 + 同步触发器）。
- 依赖：仅 Android SQLite，无新第三方依赖。安全：不硬编码密钥；备份在应用私有目录。
- 测试：SQL 层已用桌面 SQLite 实测（回填/触发器/FTS/幂等）；真机仪器测试见 TEST_PLAN.md。

## app/src/test/java/com/vinci/tinyrecorder/MemoryDbTest.java
- 纯逻辑单测（schema 版本、标签拆分），CI `testDebugUnitTest` 执行。

## docs/（6 份）
BASELINE / FILE_INVENTORY / FILE_CHANGE_MATRIX / NEW_FILES / MIGRATION_PLAN / TEST_PLAN，
与代码同步更新；最终交付报告以 TEST_PLAN.md 的实测记录为准，不声称未执行的验证。
