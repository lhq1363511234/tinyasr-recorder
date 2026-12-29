# 数据库与文件迁移计划

## 版本
- v1（现状）：entries / categories / recordings / reminders，无版本号。
- v2（本分支）：新增 schema_meta（记录 schema_version=2）、transcripts、edited_notes、
  tags、entry_tags、audio_assets、audit_log、entries_fts。旧表旧列一律不动。

## 迁移步骤（MemoryDb.migrate，启动时）
1. 建 schema_meta 读版本；已是 v2 则只做 FTS 自愈后返回（幂等）。
2. 备份：`VACUUM INTO files/backups/kb-before-v2-from-v1-<时间戳>.db`（一致性快照），
   设备 SQLite 不支持时文件拷贝 kb.db。
3. 事务内建新表/索引/触发器 → 回填 → 写 schema_version=2；任一步失败整事务回滚，旧数据完好。
4. 事务外建 FTS5（trigram 优先，降级 unicode61，再降级无 FTS 回退 LIKE），模式记入 schema_meta.fts_mode。

## 回填规则
- transcripts：带音频的 entries，其 body 冻结为 raw_text（source=legacy-entry，model=tinyasr-legacy）。
  注意：若用户此前编辑过转写正文，冻结的是编辑后版本——原始音频仍在，可重新转写生成新记录。
- audio_assets：entries.audio 去重登记（format=wav，时长/大小/sha256 后续补算）。
- tags/entry_tags：拆旧 tags 文本（空格分隔）。
- 全部 INSERT OR IGNORE，重复执行不产生重复数据。

## 删除语义
- transcripts.raw_text：触发器拒绝 UPDATE/DELETE（原话不可改）；删条目时经外键级联
  （需 PRAGMA foreign_keys=ON，migrate 已开）。注：外键级联不触发 DELETE 触发器，属预期。
- edited_notes/entry_tags 随条目级联删；audio_assets.entry_id 置空保留资产记录。
- 后续：条目软删除/回收站（deleted_at）替代硬删除，音频文件删除与恢复一并设计。

## 回滚 / 兼容
- 旧版 App 打开 v2 库：新表不可见，旧功能照常（entries 等未改结构）。
- 回滚到迁移前：用 files/backups/ 备份覆盖 kb.db（需先停 App）；音频文件未被迁移触碰。
- 导出 JSON 带 schema_version（v2 起为对象格式）；导入同时兼容 v1 数组格式。
  导入去重/冲突处理、导出含音频清单与校验值为后续阶段（阶段 7）。

## 后续版本预留
- v3 候选：entries 加 deleted_at/source_type/occurred_at；reminders 加 timezone 与 memory 关联；
  transcript_segments（仅在 ASR 真正输出时间戳时启用，不伪造说话人）。
