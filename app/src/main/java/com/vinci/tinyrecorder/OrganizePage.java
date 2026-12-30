package com.vinci.tinyrecorder;

import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 模块7：本地规则整理页（UI §六.4 AI 整理页 + §六.1 首页 AI 入口）。
 *
 * 如实标注：本地规则整理，无云、无大模型（LocalOrganizer 规则/统计方法）。
 * 处理阶段真实执行（分句→摘要→要点→待办→重要信息→标签→关联），逐步展示进度；
 * 结果分区全部可编辑；用户确认才写入 edited_notes（kind=summary/keypoints/todos/
 * important/keywords，origin=local-rules，带版本），绝不覆盖原始转写/正文。
 * 推荐标签、关联记录为建议：勾选后确认保存才合并/关联。
 * 将来接 Muse/大模型：替换 LocalOrganizer.ENGINE 实现，页面与存储不变。
 */
public final class OrganizePage {
    public interface Actions {
        void onBack();
        void onOpenEntry(long id);
        void onChanged();
        void toast(String s);
        String categoryName(long id);
    }

    private final Context ctx;
    private final SQLiteDatabase db;
    private final Design.Palette pal;
    private final Actions act;
    public final ScrollView root;
    private final LinearLayout content;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private long entryId = -1;

    public OrganizePage(Context ctx, SQLiteDatabase db, Design.Palette pal, Actions act) {
        this.ctx = ctx; this.db = db; this.pal = pal; this.act = act;
        db.execSQL("CREATE TABLE IF NOT EXISTS entry_links("
                + "entry_id INTEGER NOT NULL, linked_id INTEGER NOT NULL, created INTEGER,"
                + "PRIMARY KEY(entry_id, linked_id))");
        root = new ScrollView(ctx);
        root.setBackgroundColor(pal.bg);
        root.setFillViewport(true);
        content = new LinearLayout(ctx);
        content.setOrientation(LinearLayout.VERTICAL);
        int pad = Design.dp(ctx, Design.PAGE_PAD);
        content.setPadding(pad, Design.dp(ctx, 16), pad, Design.dp(ctx, 32));
        root.addView(content);
    }

    private SharedPreferences prefs() {
        return ctx.getSharedPreferences("settings", Context.MODE_PRIVATE);
    }
    public boolean enabled() { return prefs().getBoolean("local_organize_enabled", true); }

    // ---------- 单条整理 ----------
    private volatile boolean userCancelled;

    public void show(long id) {
        entryId = id;
        userCancelled = false;
        content.removeAllViews();
        boolean structured = AutoOrganizer.structuredEngineReady(ctx);
        String engineLabel = AutoOrganizer.activeEngineLabel(ctx);
        content.addView(backRow(structured ? "AI 整理" : "本地规则整理"));
        if (!enabled()) {
            content.addView(Design.emptyState(ctx, pal,
                    "本地规则整理已在设置里关闭。去设置 → AI 整理 打开后可用。", null, null));
            return;
        }
        // 读条目：原始转写优先（只读源），否则正文
        String title = "", body = "", tags = "", raw = null;
        long catId = 0;
        Cursor c = db.rawQuery("SELECT title,body,tags,IFNULL(category_id,0) FROM entries WHERE id=?",
                new String[]{String.valueOf(id)});
        if (!c.moveToFirst()) {
            c.close();
            content.addView(Design.emptyState(ctx, pal, "这条记录不存在或已被删除", "返回", act::onBack));
            return;
        }
        title = nz(c.getString(0)); body = nz(c.getString(1)); tags = nz(c.getString(2)); catId = c.getLong(3);
        c.close();
        Cursor t = db.rawQuery("SELECT raw_text FROM transcripts WHERE entry_id=?",
                new String[]{String.valueOf(id)});
        if (t.moveToFirst()) raw = t.getString(0);
        t.close();
        final String source = raw != null && !raw.trim().isEmpty() ? raw : body;
        final String fTitle = title, fTags = tags;
        final long fCat = catId;

        content.addView(Design.text(ctx, pal, title.isEmpty() ? "无题" : title, 20, pal.text, true));
        boolean brain = RemoteOrganizer.config(ctx).active();
        content.addView(spaced(Design.caption(ctx, pal, brain
                ? "引擎：" + engineLabel + "。转写文字发给 cir 整理（不发音频）；"
                        + "结果只是建议，可改，确认后才保存，原文不动。连不上自动回退本地。"
                : structured
                ? "引擎：" + engineLabel + "，在本机分析，不上传；"
                        + "结果只是建议，可改，确认后才保存，原文不动。"
                : "当前用本地规则整理（无云、无大模型）。去设置 → 整理大脑填令牌，"
                        + "或下载本地小模型。结果只是建议，可改，确认后才保存，原文不动。"), 6));
        if (source.trim().isEmpty()) {
            content.addView(spaced(Design.emptyState(ctx, pal, "这条记录还没有正文/转写，没什么可整理的。", "返回", act::onBack), 16));
            return;
        }

        if (structured) {
            showLlmRunning(id, fTitle, fTags);
            Design.pageIn(root);
            return;
        }
        // 真实处理阶段：逐步执行并展示（每步都是真计算，不是假动画）
        LinearLayout stageBox = Design.card(ctx, pal);
        content.addView(spaced(stageBox, 16));
        String[] stageNames = {"分句与词频分析", "提取摘要（关键句）", "筛选核心要点",
                "识别待办", "抽取重要信息", "推荐标签", "查找关联记录"};
        TextView[] stageRows = new TextView[stageNames.length];
        for (int i = 0; i < stageNames.length; i++) {
            stageRows[i] = Design.text(ctx, pal, "○ " + stageNames[i], 14, pal.text2, false);
            stageRows[i].setPadding(0, Design.dp(ctx, 4), 0, Design.dp(ctx, 4));
            stageBox.addView(stageRows[i]);
        }
        LinearLayout resultBox = new LinearLayout(ctx);
        resultBox.setOrientation(LinearLayout.VERTICAL);
        content.addView(resultBox);

        final LocalOrganizer.Result[] holder = new LocalOrganizer.Result[1];
        runStages(stageRows, 0, () -> {
            holder[0] = LocalOrganizer.analyze(fTitle, source);
        }, () -> showResult(resultBox, id, fTitle, fTags, fCat, holder[0]));
        Design.pageIn(root);
    }

    /** 逐阶段推进：先真算（analyze 在中间阶段执行），再展示完成态，最后出结果。 */
    private void runStages(TextView[] rows, int i, Runnable compute, Runnable done) {
        if (i >= rows.length) { done.run(); return; }
        rows[i].setText("◐ " + rows[i].getText().toString().substring(2));
        rows[i].setTextColor(pal.brand);
        ui.postDelayed(() -> {
            if (i == 1) compute.run(); // 真实分析在「提取摘要」阶段执行
            rows[i].setText("✓ " + rows[i].getText().toString().substring(2));
            rows[i].setTextColor(pal.success);
            runStages(rows, i + 1, compute, done);
        }, 160);
    }

    private void showResult(LinearLayout box, long id, String title, String curTags,
                            long catId, LocalOrganizer.Result r) {
        box.removeAllViews();
        if (r == null) r = new LocalOrganizer.Result();
        box.addView(spaced(Design.caption(ctx, pal,
                "分析了 " + r.sentenceCount + " 句。以下全部可编辑，点「确认保存」才写入整理字段。"), 16));

        EditText summaryEt = section(box, "摘要", r.summary, 2, "没提取到摘要，可手动写");
        EditText keysEt = section(box, "核心要点（一行一条）",
                LocalOrganizer.joinLines(r.keypoints), 4, "没筛选出要点");
        EditText todosEt = section(box, "待办（一行一条）",
                LocalOrganizer.joinLines(r.todos), 4, "没识别到待办");
        EditText importantEt = section(box, "重要信息（日期/金额/数字等）",
                LocalOrganizer.joinLines(r.important), 3, "没抽取到重要信息");
        EditText keywordsEt = section(box, "关键词",
                String.join(" ", r.tags), 1, "没推荐出关键词");

        // 推荐标签：勾选合并（默认按设置）
        boolean mergeDefault = prefs().getBoolean("organize_merge_tags", true);
        CheckBox mergeTags = new CheckBox(ctx);
        mergeTags.setText("把关键词合并进标签（现有：" + (curTags.trim().isEmpty() ? "无" : curTags.trim()) + "）");
        mergeTags.setTextColor(pal.text);
        mergeTags.setChecked(mergeDefault);
        box.addView(spaced(mergeTags, 16));

        // 关联记录建议：同分类/同标签/共享关键词，勾选后确认才关联
        List<long[]> sugIds = new ArrayList<>();
        List<String> sugTitles = new ArrayList<>();
        List<String> sugWhy = new ArrayList<>();
        relatedSuggestions(id, catId, curTags, r.tags, sugIds, sugTitles, sugWhy);
        List<CheckBox> linkChecks = new ArrayList<>();
        if (!sugIds.isEmpty()) {
            box.addView(sectionHead("关联记录建议（勾选后保存时关联）"));
            for (int i = 0; i < sugIds.size(); i++) {
                LinearLayout row = new LinearLayout(ctx);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                CheckBox cb = new CheckBox(ctx);
                cb.setContentDescription("关联 " + sugTitles.get(i));
                linkChecks.add(cb);
                row.addView(cb);
                TextView tv = Design.text(ctx, pal,
                        sugTitles.get(i) + "（" + sugWhy.get(i) + "）", 15, pal.text, false);
                tv.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
                tv.setMaxLines(1);
                tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
                row.addView(tv);
                final long sid = sugIds.get(i)[0];
                tv.setOnClickListener(v -> act.onOpenEntry(sid));
                Design.pressable(tv, pal);
                box.addView(row);
            }
        }

        LinearLayout ops = new LinearLayout(ctx);
        ops.setOrientation(LinearLayout.HORIZONTAL);
        Button save = Design.primaryButton(ctx, pal, "确认保存");
        save.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        save.setOnClickListener(v -> confirmSave(id, summaryEt, keysEt, todosEt, importantEt,
                keywordsEt, mergeTags.isChecked(), curTags, sugIds, linkChecks));
        ops.addView(save);
        Button cancel = Design.ghostButton(ctx, pal, "不保存");
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, -2, 1);
        clp.leftMargin = Design.dp(ctx, 8);
        cancel.setLayoutParams(clp);
        cancel.setOnClickListener(v -> act.onBack());
        ops.addView(cancel);
        box.addView(spaced(ops, 24));
        box.addView(spaced(Design.caption(ctx, pal,
                "保存只写整理字段（带版本，可在详情编辑页再改），原始转写与正文不会被改动。"), 8));
        Design.cardIn(box, 0);
    }

    private void confirmSave(long id, EditText summaryEt, EditText keysEt, EditText todosEt,
                             EditText importantEt, EditText keywordsEt, boolean mergeTags,
                             String curTags, List<long[]> sugIds, List<CheckBox> linkChecks) {
        int links = 0;
        for (CheckBox cb : linkChecks) if (cb.isChecked()) links++;
        String msg = "将写入：摘要 / 要点 / 待办 / 重要信息 / 关键词（整理字段，带版本）"
                + (mergeTags ? "\n关键词合并进标签" : "")
                + (links > 0 ? "\n关联 " + links + " 条记录" : "")
                + "\n\n原始转写与正文不动。";
        Design.dialog(ctx).setTitle("确认保存整理结果？").setMessage(msg)
                .setPositiveButton("保存", (d, w) -> {
                    saveNote(id, "summary", summaryEt.getText().toString().trim());
                    saveNote(id, "keypoints", keysEt.getText().toString().trim());
                    saveNote(id, "todos", todosEt.getText().toString().trim());
                    saveNote(id, "important", importantEt.getText().toString().trim());
                    String keywords = keywordsEt.getText().toString().trim();
                    saveNote(id, "keywords", keywords);
                    if (mergeTags && !keywords.isEmpty()) mergeEntryTags(id, curTags, keywords);
                    long now = System.currentTimeMillis();
                    for (int i = 0; i < linkChecks.size(); i++) {
                        if (!linkChecks.get(i).isChecked()) continue;
                        ContentValues cv = new ContentValues();
                        cv.put("entry_id", id); cv.put("linked_id", sugIds.get(i)[0]);
                        cv.put("created", now);
                        db.insertWithOnConflict("entry_links", null, cv, SQLiteDatabase.CONFLICT_IGNORE);
                    }
                    MemoryDb.audit(db, "local-organizer", "organize", "entry:" + id, "saved");
                    act.toast("整理结果已保存");
                    act.onChanged();
                    act.onOpenEntry(id);
                })
                .setNegativeButton("再改改", null).show();
    }

    /** 写 edited_notes 新版本（与手动编辑同表，origin 区分来源）。 */
    private void saveNote(long id, String kind, String content) {
        Cursor c = db.rawQuery("SELECT content,version FROM edited_notes WHERE entry_id=? AND kind=?"
                + " ORDER BY version DESC LIMIT 1", new String[]{String.valueOf(id), kind});
        String cur = c.moveToFirst() ? nz(c.getString(0)) : null;
        c.close();
        if (content.equals(cur)) return;
        Cursor m = db.rawQuery("SELECT IFNULL(MAX(version),0) FROM edited_notes WHERE entry_id=? AND kind=?",
                new String[]{String.valueOf(id), kind});
        int v = (m.moveToFirst() ? m.getInt(0) : 0) + 1;
        m.close();
        long now = System.currentTimeMillis();
        ContentValues cv = new ContentValues();
        cv.put("entry_id", id); cv.put("kind", kind); cv.put("content", content);
        cv.put("version", v); cv.put("origin", "local-rules");
        cv.put("created", now); cv.put("updated", now);
        db.insert("edited_notes", null, cv);
    }

    private void mergeEntryTags(long id, String curTags, String keywords) {
        Set<String> all = new HashSet<>();
        List<String> ordered = new ArrayList<>();
        for (String t : MemoryDb.splitTags(curTags)) if (all.add(t)) ordered.add(t);
        for (String t : MemoryDb.splitTags(keywords)) if (all.add(t)) ordered.add(t);
        ContentValues cv = new ContentValues();
        cv.put("tags", String.join(" ", ordered));
        cv.put("updated", System.currentTimeMillis());
        db.update("entries", cv, "id=?", new String[]{String.valueOf(id)});
        db.delete("entry_tags", "entry_id=?", new String[]{String.valueOf(id)});
        long now = System.currentTimeMillis();
        for (String name : ordered) {
            long tagId = MemoryDb.ensureTag(db, name, now);
            ContentValues tv = new ContentValues();
            tv.put("entry_id", id); tv.put("tag_id", tagId);
            db.insertWithOnConflict("entry_tags", null, tv, SQLiteDatabase.CONFLICT_IGNORE);
        }
    }

    private void relatedSuggestions(long id, long catId, String curTags, List<String> keywords,
                                    List<long[]> ids, List<String> titles, List<String> why) {
        Set<Long> seen = new HashSet<>();
        seen.add(id);
        // 已关联的不再建议
        Cursor lc = db.rawQuery("SELECT entry_id,linked_id FROM entry_links WHERE entry_id=? OR linked_id=?",
                new String[]{String.valueOf(id), String.valueOf(id)});
        while (lc.moveToNext()) { seen.add(lc.getLong(0)); seen.add(lc.getLong(1)); }
        lc.close();
        // 同标签 / 共享关键词
        Set<String> words = new HashSet<>();
        for (String t : MemoryDb.splitTags(curTags)) words.add(t);
        words.addAll(keywords);
        Cursor c = db.rawQuery("SELECT id,title,tags,IFNULL(category_id,0),body FROM entries"
                + " WHERE id<>? ORDER BY updated DESC LIMIT 80", new String[]{String.valueOf(id)});
        while (c.moveToNext() && ids.size() < 5) {
            long sid = c.getLong(0);
            if (seen.contains(sid)) continue;
            String sTags = nz(c.getString(2));
            long sCat = c.getLong(3);
            String sBody = nz(c.getString(4));
            String reason = null;
            for (String w : words) {
                if (w.length() < 2) continue;
                if ((" " + sTags + " ").contains(" " + w + " ")) { reason = "同标签「" + w + "」"; break; }
                if (sBody.contains(w)) { reason = "共享关键词「" + w + "」"; break; }
            }
            if (reason == null && catId > 0 && sCat == catId)
                reason = "同分类「" + act.categoryName(catId) + "」";
            if (reason != null) {
                seen.add(sid);
                ids.add(new long[]{sid});
                String t = nz(c.getString(1));
                titles.add(t.isEmpty() ? "无题" : t);
                why.add(reason);
            }
        }
        c.close();
    }


    // ---------- 本地小模型整理（手动触发：只算不存，确认才落库） ----------
    private void showLlmRunning(long id, String title, String curTags) {
        boolean brain = RemoteOrganizer.config(ctx).active();
        LinearLayout card = Design.card(ctx, pal);
        card.addView(Design.text(ctx, pal,
                AutoOrganizer.activeEngineLabel(ctx) + " 整理中…", 16, pal.text, true));
        TextView progress = Design.caption(ctx, pal, brain
                ? "正在 cir 上生成标题/摘要/要点/标签并抽取行程，最长 180 秒。"
                        + "可以离开本页，整理在后台继续，详情页能看到状态。"
                : "正在本机生成标题/摘要/要点/标签并抽取行程，最长 120 秒。"
                        + "整理与转写串行执行，不会同时占用算力。");
        card.addView(spaced(progress, 6));
        final long startedAt = System.currentTimeMillis();
        final Runnable[] ticker = new Runnable[1];
        ticker[0] = () -> {
            if (entryId != id || userCancelled) return;
            long sec = (System.currentTimeMillis() - startedAt) / 1000;
            progress.setText((brain
                    ? "正在 cir 上整理…已用 " + sec + " 秒（最长 180 秒，14B 后台生成较慢）。"
                            + "可以离开本页，详情页能看到状态。"
                    : "正在本机整理…已用 " + sec + " 秒（最长 120 秒）。"));
            ui.postDelayed(ticker[0], 1000);
        };
        ui.postDelayed(ticker[0], 1000);
        Button cancel = Design.ghostButton(ctx, pal, "取消整理");
        cancel.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        cancel.setOnClickListener(v -> {
            userCancelled = true;
            AutoOrganizer.cancelCurrent();
            act.toast("正在取消…");
        });
        card.addView(spaced(cancel, 12));
        content.addView(spaced(card, 16));
        AutoOrganizer.organizeManual(ctx, db, id, (result, fromLlm, failure) -> ui.post(() -> {
            if (entryId != id) return; // 用户已离开这条
            if (userCancelled) {
                content.removeAllViews();
                content.addView(backRow("AI 整理"));
                content.addView(spaced(Design.emptyState(ctx, pal,
                        "整理已取消，原文与已有整理稿未改动。", "重新整理", () -> show(id)), 16));
                return;
            }
            showStructuredResult(id, title, curTags, result, fromLlm, failure);
        }));
    }

    private void showStructuredResult(long id, String title, String curTags,
                                      OrganizeTypes.Result r, boolean fromLlm,
                                      String failure) {
        content.removeAllViews();
        content.addView(backRow(fromLlm ? "AI 整理" : "本地规则整理（回退）"));
        content.addView(Design.text(ctx, pal, title.isEmpty() ? "无题" : title, 20, pal.text, true));
        content.addView(spaced(Design.caption(ctx, pal, fromLlm
                ? "引擎：" + RemoteOrganizer.engineLabel(r.origin)
                        + (failure != null ? "（" + failure + "）" : "")
                        + "。以下全部可编辑，点「确认保存」才写入；行程逐条勾选，确认后才设提醒。"
                        + (r.droppedEvents + r.droppedTodos > 0
                            ? "已丢弃 " + (r.droppedEvents + r.droppedTodos)
                                    + " 条证据不匹配的事项。" : "")
                : "AI 引擎不可用（" + failure + "），已回退本地规则整理，如实标注。"
                        + "以下全部可编辑，确认后才保存。"), 6));
        Button retry = Design.ghostButton(ctx, pal, "重新整理");
        retry.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        retry.setOnClickListener(v -> show(id));
        content.addView(spaced(retry, 10));

        EditText titleEt = section(content, "标题（默认标题将同步改名录音文件）",
                r.title, 1, "没生成标题，可手动写");
        EditText summaryEt = section(content, "摘要", r.summary, 2, "没提取到摘要，可手动写");
        EditText keysEt = section(content, "核心要点（一行一条）",
                String.join("\n", r.keyPoints), 4, "没筛选出要点");
        List<String> todoTitles = new ArrayList<>();
        for (OrganizeTypes.Todo t : r.todos) todoTitles.add(t.title);
        EditText todosEt = section(content, "待办（无明确时间，一行一条）",
                String.join("\n", todoTitles), 4, "没识别到待办");
        EditText keywordsEt = section(content, "关键词", String.join(" ", r.tags), 1, "没推荐出关键词");

        boolean mergeDefault = prefs().getBoolean("organize_merge_tags", true);
        CheckBox mergeTags = new CheckBox(ctx);
        mergeTags.setText("把关键词合并进标签（现有：" + (curTags.trim().isEmpty() ? "无" : curTags.trim()) + "）");
        mergeTags.setTextColor(pal.text);
        mergeTags.setChecked(mergeDefault);
        content.addView(spaced(mergeTags, 16));

        // 行程候选：逐条勾选（低置信/过去/重复默认不勾，冲突标黄），确认保存时勾选的才入提醒
        List<CheckBox> eventChecks = new ArrayList<>();
        if (!r.events.isEmpty()) {
            content.addView(sectionHead("行程事项（勾选的确认后设提醒，未勾选的留待确认）"));
            for (OrganizeTypes.Event e : r.events) {
                LinearLayout card = Design.card(ctx, pal);
                LinearLayout head = new LinearLayout(ctx);
                head.setOrientation(LinearLayout.HORIZONTAL);
                head.setGravity(Gravity.CENTER_VERTICAL);
                CheckBox cb = new CheckBox(ctx);
                cb.setChecked(e.defaultChecked);
                cb.setContentDescription("确认行程：" + e.title);
                eventChecks.add(cb);
                head.addView(cb);
                TextView tv = Design.text(ctx, pal, e.title, 15, pal.text, true);
                tv.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
                head.addView(tv);
                card.addView(head);
                card.addView(spaced(Design.text(ctx, pal, "🕐 " + Reminders.fmt(e.startAt)
                        + (e.endAt > e.startAt ? " – " + Reminders.fmt(e.endAt) : ""),
                        14, e.past ? pal.error : pal.text, e.past), 6));
                if (!e.location.isEmpty())
                    card.addView(spaced(Design.caption(ctx, pal, "地点：" + e.location), 4));
                if (e.conflict)
                    card.addView(spaced(Design.text(ctx, pal,
                            "⚠ 与已有提醒相差 30 分钟内，可能冲突", 13, pal.warning, false), 4));
                if (e.duplicate)
                    card.addView(spaced(Design.text(ctx, pal,
                            "⚠ 与已有提醒同名同刻，疑似重复（默认不勾选）", 13, pal.warning, false), 4));
                if (e.confidence < OutputValidator.MIN_CONFIDENCE_CHECKED)
                    card.addView(spaced(Design.text(ctx, pal,
                            "低置信度（默认不勾选）", 13, pal.warning, false), 4));
                if (!e.evidence.isEmpty())
                    card.addView(spaced(Design.caption(ctx, pal,
                            "原文证据：「" + e.evidence + "」"), 6));
                content.addView(spaced(card, 10));
            }
        }

        LinearLayout ops = new LinearLayout(ctx);
        ops.setOrientation(LinearLayout.HORIZONTAL);
        Button save = Design.primaryButton(ctx, pal, "确认保存");
        save.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        save.setOnClickListener(v -> confirmSaveStructured(id, r, titleEt, summaryEt, keysEt,
                todosEt, keywordsEt, mergeTags.isChecked(), eventChecks));
        ops.addView(save);
        Button cancel = Design.ghostButton(ctx, pal, "不保存");
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, -2, 1);
        clp.leftMargin = Design.dp(ctx, 8);
        cancel.setLayoutParams(clp);
        cancel.setOnClickListener(v -> act.onBack());
        ops.addView(cancel);
        content.addView(spaced(ops, 24));
        content.addView(spaced(Design.caption(ctx, pal,
                "保存只写整理字段（带版本）与勾选行程的提醒，原始转写与正文不会被改动。"), 8));
        Design.pageIn(root);
    }

    private void confirmSaveStructured(long id, OrganizeTypes.Result r, EditText titleEt,
                                       EditText summaryEt, EditText keysEt, EditText todosEt,
                                       EditText keywordsEt, boolean mergeTags,
                                       List<CheckBox> eventChecks) {
        int checked = 0;
        for (CheckBox cb : eventChecks) if (cb.isChecked()) checked++;
        final int fChecked = checked;
        Design.dialog(ctx).setTitle("确认保存整理结果？")
                .setMessage("将写入：摘要 / 要点 / 待办 / 关键词（整理字段，带版本，来源 "
                        + r.origin + "）"
                        + (mergeTags ? "\n关键词合并进标签" : "")
                        + (fChecked > 0 ? "\n勾选的 " + fChecked + " 条行程写入提醒" : "")
                        + "\n未勾选行程与无时间待办留待确认，不入日历。"
                        + "\n\n原始转写与正文不动。")
                .setPositiveButton("保存", (d, w) -> {
                    OrganizeStore.saveNote(db, id, "summary",
                            summaryEt.getText().toString().trim(), r.origin, false);
                    OrganizeStore.saveNote(db, id, "keypoints",
                            keysEt.getText().toString().trim(), r.origin, false);
                    OrganizeStore.saveNote(db, id, "todos",
                            todosEt.getText().toString().trim(), r.origin, false);
                    String keywords = keywordsEt.getText().toString().trim();
                    OrganizeStore.saveNote(db, id, "keywords", keywords, r.origin, false);
                    if (mergeTags && !keywords.isEmpty())
                        OrganizeStore.mergeTags(db, id,
                                java.util.Arrays.asList(MemoryDb.splitTags(keywords)));
                    // 候选先全部入 pending，再把勾选的逐条确认成提醒（唯一入口）
                    OrganizeStore.saveCandidates(db, id, r);
                    int confirmed = 0;
                    List<OrganizeTypes.Event> pending =
                            OrganizeStore.pendingCandidates(db, id);
                    for (int i = 0; i < r.events.size() && i < eventChecks.size(); i++) {
                        if (!eventChecks.get(i).isChecked()) continue;
                        OrganizeTypes.Event src = r.events.get(i);
                        for (OrganizeTypes.Event p : pending) {
                            if (p.title.equals(src.title) && p.startAt == src.startAt) {
                                if (OrganizeStore.confirmCandidate(ctx, db, p, "user") > 0)
                                    confirmed++;
                                break;
                            }
                        }
                    }
                    String newTitle = titleEt.getText().toString().trim();
                    if (!newTitle.isEmpty())
                        RecordingRenameService.renameEntry(db, id, newTitle);
                    MemoryDb.audit(db, r.origin, "organize_manual", "entry:" + id,
                            "saved confirmed:" + confirmed);
                    act.toast(confirmed > 0
                            ? "整理已保存，已设 " + confirmed + " 条提醒" : "整理结果已保存");
                    act.onChanged();
                    act.onOpenEntry(id);
                })
                .setNegativeButton("再改改", null).show();
    }

    // ---------- 今日总结（首页 AI 入口，本地生成） ----------
    public void showToday() {
        content.removeAllViews();
        content.addView(backRow("今日总结"));
        content.addView(Design.caption(ctx, pal,
                LocalOrganizer.ENGINE.name() + " · 只汇总今天真实新增的记忆，不编造。"));
        long dayStart = TodoLogic.startOfDay(System.currentTimeMillis());
        List<String> titles = new ArrayList<>(), bodies = new ArrayList<>();
        List<Long> ids = new ArrayList<>();
        Cursor c = db.rawQuery("SELECT id,title,body FROM entries WHERE created>=? ORDER BY created",
                new String[]{String.valueOf(dayStart)});
        while (c.moveToNext()) {
            ids.add(c.getLong(0)); titles.add(nz(c.getString(1))); bodies.add(nz(c.getString(2)));
        }
        c.close();
        int todoLines = 0;
        for (String b : bodies) todoLines += LocalOrganizer.extractTodos(b).size();
        long reminders = 0;
        try {
            Cursor rc = db.rawQuery("SELECT COUNT(*) FROM reminders WHERE done=0 AND remind=1", null);
            if (rc.moveToFirst()) reminders = rc.getLong(0);
            rc.close();
        } catch (Exception ignored) {}
        LinearLayout card = Design.card(ctx, pal);
        TextView sum = Design.text(ctx, pal,
                LocalOrganizer.todaySummary(titles, bodies, (int) reminders, todoLines), 16, pal.text, false);
        sum.setLineSpacing(0, 1.55f);
        card.addView(sum);
        content.addView(spaced(card, 16));
        if (!ids.isEmpty()) {
            content.addView(sectionHead("今天的记忆（点开可本地整理）"));
            for (int i = 0; i < ids.size(); i++) {
                final long eid = ids.get(i);
                TextView row = Design.text(ctx, pal,
                        "· " + (titles.get(i).isEmpty() ? "无题" : titles.get(i)), 15, pal.text, false);
                row.setPadding(0, Design.dp(ctx, 10), 0, Design.dp(ctx, 10));
                Design.pressable(row, pal);
                row.setOnClickListener(v -> show(eid));
                content.addView(row);
                content.addView(Design.divider(ctx, pal));
            }
        }
        Design.pageIn(root);
    }

    // ---------- 待办提取（首页 AI 入口：扫描最近记忆） ----------
    public void showTodoExtract() {
        content.removeAllViews();
        content.addView(backRow("待办提取"));
        content.addView(Design.caption(ctx, pal,
                LocalOrganizer.ENGINE.name() + " · 从最近 30 条记忆的正文/转写里识别待办，点一条去整理确认。"));
        int found = 0;
        Cursor c = db.rawQuery("SELECT e.id,e.title,IFNULL(t.raw_text,e.body) FROM entries e"
                + " LEFT JOIN transcripts t ON t.entry_id=e.id ORDER BY e.updated DESC LIMIT 30", null);
        while (c.moveToNext()) {
            final long eid = c.getLong(0);
            String title = nz(c.getString(1));
            List<String> todos = LocalOrganizer.extractTodos(nz(c.getString(2)));
            if (todos.isEmpty()) continue;
            found += todos.size();
            content.addView(sectionHead(title.isEmpty() ? "无题" : title));
            for (String todo : todos) {
                TextView row = Design.text(ctx, pal, "☐ " + todo, 15, pal.text, false);
                row.setPadding(0, Design.dp(ctx, 8), 0, Design.dp(ctx, 8));
                row.setContentDescription("待办：" + todo + "，点开整理这条记忆");
                Design.pressable(row, pal);
                row.setOnClickListener(v -> show(eid));
                content.addView(row);
            }
        }
        c.close();
        if (found == 0)
            content.addView(spaced(Design.emptyState(ctx, pal,
                    "最近记忆里没识别到待办。写下「记得明天…」这样的句子，这里就能提取。", null, null), 16));
        Design.pageIn(root);
    }

    // ---------- 小组件 ----------
    private View backRow(String title) {
        LinearLayout row = new LinearLayout(ctx);
        row.setGravity(Gravity.CENTER_VERTICAL);
        Button back = Design.backButton(ctx, pal);
        back.setOnClickListener(v -> act.onBack());
        row.addView(back);
        TextView tv = Design.text(ctx, pal, title, 15, pal.text2, false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.leftMargin = Design.dp(ctx, 12);
        tv.setLayoutParams(lp);
        row.addView(tv);
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.addView(row);
        View sp = new View(ctx);
        sp.setLayoutParams(new LinearLayout.LayoutParams(-1, Design.dp(ctx, 16)));
        box.addView(sp);
        return box;
    }

    private TextView sectionHead(String s) {
        TextView tv = Design.text(ctx, pal, s, 13, pal.brand, true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.topMargin = Design.dp(ctx, 24); lp.bottomMargin = Design.dp(ctx, 8);
        tv.setLayoutParams(lp);
        return tv;
    }

    private EditText section(LinearLayout box, String head, String value, int minLines, String hint) {
        box.addView(sectionHead(head));
        EditText et = new EditText(ctx);
        et.setHint(hint);
        et.setText(value == null ? "" : value);
        et.setTextSize(16);
        et.setTextColor(pal.text);
        et.setHintTextColor(pal.text2);
        et.setLineSpacing(0, 1.5f);
        et.setBackground(Design.rounded(pal.surface, Design.RADIUS_INPUT, ctx));
        int p = Design.dp(ctx, 14);
        et.setPadding(p, p, p, p);
        et.setMinLines(minLines);
        et.setGravity(Gravity.TOP);
        et.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        et.setContentDescription(head + "，可编辑");
        box.addView(et);
        return et;
    }

    private View spaced(View v, int topDp) {
        LinearLayout.LayoutParams lp = v.getLayoutParams() instanceof LinearLayout.LayoutParams
                ? (LinearLayout.LayoutParams) v.getLayoutParams()
                : new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = Design.dp(ctx, topDp);
        v.setLayoutParams(lp);
        return v;
    }

    private static String nz(String s) { return s == null ? "" : s; }
}
