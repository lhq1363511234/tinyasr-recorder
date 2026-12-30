package com.vinci.tinyrecorder;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Typeface;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.function.LongConsumer;

/**
 * 模块3：记录详情 + 整理编辑（全屏页，替代旧弹窗）。
 *
 * 对照：UI 要求 §六.3 详情 / §六.6 编辑；GPT 提示词「原话不可改、原文与整理稿并列、
 * 摘要要点待办独立字段」；调研 Otter（打点/段落点按跳音频、底部固定播放条）、
 * Bear（正文即界面：22dp 边距、1.55 行高、单强调色）。
 *
 * 数据：原始转写读 transcripts.raw_text（触发器冻结，只读展示，永不写）；
 * 整理稿/摘要/要点/待办存 edited_notes（kind=edited/summary/keypoints/todos，带版本）；
 * 手记条目无转写时正文即 entries.body，可编辑。关联记录存 entry_links（只增表）。
 */
public final class DetailPage {
    public interface Actions {
        void onBack();
        void onShare(String title, long created, String body);
        void onEmail(String title, long created, String body);
        void onReminder(long entryId, String title);
        void onOrganize(long entryId); // 本地整理（小模型优先，规则回退）
        void onConfirmEvents(long entryId); // 行程确认页
        void onOpenEntry(long id);
        void onChanged();               // 保存/删除后刷新列表与首页
        String categoryName(long id);
        void pickCategory(long current, LongConsumer cb);
        void toast(String s);
        void onRetranscribe(long entryId, String audioPath);
    }

    private final Context ctx;
    private final SQLiteDatabase db;
    private final Design.Palette pal;
    private final Actions act;
    public final LinearLayout root;
    private final LinearLayout content;   // 详情或编辑，二选一填充
    private final LinearLayout playerBar; // 底部固定播放条（详情且有音频时显示）
    private long entryId = -1;
    public long currentEntryId() { return entryId; }
    private MediaPlayer player;
    private int durationMs; // 进详情页就预读总时长，不等点播放才显示
    private SeekBar seek;
    private TextView timeTv;
    private Button playBtn;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean seekTracking;

    public DetailPage(Context ctx, SQLiteDatabase db, Design.Palette pal, Actions act) {
        this.ctx = ctx; this.db = db; this.pal = pal; this.act = act;
        db.execSQL("CREATE TABLE IF NOT EXISTS entry_links("
                + "entry_id INTEGER NOT NULL, linked_id INTEGER NOT NULL, created INTEGER,"
                + "PRIMARY KEY(entry_id, linked_id))");
        root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(pal.bg);
        ScrollView sv = new ScrollView(ctx);
        sv.setLayoutParams(new LinearLayout.LayoutParams(-1, 0, 1));
        sv.setFillViewport(true);
        content = new LinearLayout(ctx);
        content.setOrientation(LinearLayout.VERTICAL);
        int pad = Design.dp(ctx, 22); // Bear 式阅读边距
        content.setPadding(pad, Design.dp(ctx, 16), pad, Design.dp(ctx, 32));
        sv.addView(content);
        root.addView(sv);
        playerBar = new LinearLayout(ctx);
        playerBar.setOrientation(LinearLayout.VERTICAL);
        playerBar.setBackgroundColor(pal.surface);
        playerBar.setPadding(Design.dp(ctx, 16), Design.dp(ctx, 8), Design.dp(ctx, 16), Design.dp(ctx, 12));
        playerBar.setVisibility(View.GONE);
        root.addView(Design.divider(ctx, pal));
        root.addView(playerBar);
    }

    // ---------- 数据读取 ----------
    private static final class Entry {
        long id, created, updated, catId;
        String title, body, tags, audio, marks, raw; // raw=原始转写（可为 null）
    }

    private Entry load(long id) {
        Cursor c = db.rawQuery("SELECT title,body,tags,created,updated,audio,IFNULL(category_id,0),marks"
                + " FROM entries WHERE id=?", new String[]{String.valueOf(id)});
        if (!c.moveToFirst()) { c.close(); return null; }
        Entry e = new Entry();
        e.id = id; e.title = nz(c.getString(0)); e.body = nz(c.getString(1));
        e.tags = nz(c.getString(2)); e.created = c.getLong(3); e.updated = c.getLong(4);
        e.audio = c.getString(5); e.catId = c.getLong(6); e.marks = c.getString(7);
        c.close();
        Cursor t = db.rawQuery("SELECT raw_text FROM transcripts WHERE entry_id=?",
                new String[]{String.valueOf(id)});
        if (t.moveToFirst()) e.raw = t.getString(0);
        t.close();
        return e;
    }

    private String note(long id, String kind) {
        Cursor c = db.rawQuery("SELECT content FROM edited_notes WHERE entry_id=? AND kind=?"
                + " ORDER BY version DESC LIMIT 1", new String[]{String.valueOf(id), kind});
        String s = c.moveToFirst() ? nz(c.getString(0)) : "";
        c.close(); return s;
    }

    /** 某整理字段最新版本的来源（引擎标注）。 */
    private String noteOrigin(long id, String kind) {
        Cursor c = db.rawQuery("SELECT origin FROM edited_notes WHERE entry_id=? AND kind=?"
                + " ORDER BY version DESC LIMIT 1", new String[]{String.valueOf(id), kind});
        String s = c.moveToFirst() ? nz(c.getString(0)) : "";
        c.close(); return s;
    }

    private void saveNote(long id, String kind, String content) {
        if (content == null) content = "";
        if (content.equals(note(id, kind))) return; // 没改不升版本
        Cursor c = db.rawQuery("SELECT IFNULL(MAX(version),0) FROM edited_notes WHERE entry_id=? AND kind=?",
                new String[]{String.valueOf(id), kind});
        int v = c.moveToFirst() ? c.getInt(0) + 1 : 1; c.close();
        long now = System.currentTimeMillis();
        ContentValues cv = new ContentValues();
        cv.put("entry_id", id); cv.put("kind", kind); cv.put("content", content);
        cv.put("version", v); cv.put("origin", "manual"); cv.put("created", now); cv.put("updated", now);
        db.insert("edited_notes", null, cv);
    }

    private static String nz(String s) { return s == null ? "" : s; }
    private String stamp(long ms) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date(ms));
    }
    private static String mmss(int ms) {
        int s = Math.max(0, ms / 1000);
        return String.format(Locale.US, "%02d:%02d", s / 60, s % 60);
    }

    // ---------- 详情页 ----------
    public void show(long id) {
        stopPlayer();
        entryId = id;
        Entry e = load(id);
        content.removeAllViews();
        if (e == null) {
            content.addView(backRow("记录"));
            content.addView(Design.emptyState(ctx, pal, "这条记录不存在或已被删除", "返回", act::onBack));
            playerBar.setVisibility(View.GONE);
            return;
        }
        boolean isRec = e.raw != null || (e.audio != null && !e.audio.isEmpty());
        content.addView(backRow(isRec ? "录音记录" : "手记"));
        // 标题 + 元数据（Bear/Day One：字重与灰字分层，不靠装饰）
        TextView title = Design.text(ctx, pal, e.title.isEmpty() ? "无题" : e.title, 24, pal.text, true);
        title.setLineSpacing(0, 1.3f);
        content.addView(title);
        String meta = stamp(e.created)
                + (e.updated > e.created ? " · 改于 " + stamp(e.updated) : "")
                + " · " + act.categoryName(e.catId)
                + " · " + (isRec ? "来源：录音转写" : "来源：手记");
        content.addView(spaced(Design.caption(ctx, pal, meta), 6));
        if (!e.tags.trim().isEmpty()) content.addView(spaced(tagRow(e.tags), 10));

        addOrganizeStatus(id);
        // 摘要 / 要点 / 待办（独立字段，有才显示，标注引擎来源）
        addNoteSection("摘要", note(id, "summary"), noteOrigin(id, "summary"));
        addNoteSection("核心要点", note(id, "keypoints"), noteOrigin(id, "keypoints"));
        addNoteSection("待办", note(id, "todos"), noteOrigin(id, "todos"));
        addNoteSection("重要信息", note(id, "important"), noteOrigin(id, "important"));
        String kw = note(id, "keywords");
        if (!kw.trim().isEmpty()) addNoteSection("关键词", kw.trim(), noteOrigin(id, "keywords"));

        // 整理稿（独立编辑，绝不覆盖原文）
        String edited = note(id, "edited");
        if (!edited.isEmpty()) {
            content.addView(sectionHead("整理稿"));
            content.addView(readingText(edited));
        } else if (!isRec && !e.body.isEmpty()) {
            content.addView(sectionHead("正文"));
            content.addView(readingText(e.body));
        }

        // 原始转写（只读；段落点按按字数比例跳音频，打点为精确时间）
        String rawText = e.raw != null && !e.raw.trim().isEmpty() ? e.raw
                : (isRec && !e.body.trim().isEmpty() ? e.body : null);
        if (rawText != null) {
            content.addView(sectionHead(e.raw != null && !e.raw.trim().isEmpty() ? "原始转写（只读）" : "转写"));
            Entry shown = e; String keep = e.raw; e.raw = rawText; addRawParagraphs(shown); e.raw = keep;
        } else if (isRec) {
            content.addView(sectionHead("转写"));
            content.addView(Design.emptyState(ctx, pal,
                    "未识别到文字。这段录音还没有转写文本，可重新转写；说话靠近一点、环境安静些更容易识别。",
                    "重新转写", () -> act.onRetranscribe(e.id, e.audio)));
        }

        // 打点标记：点标记跳到音频对应位置播放
        List<Integer> marks = parseMarks(e.marks);
        if (!marks.isEmpty()) {
            content.addView(sectionHead("打点标记"));
            LinearLayout row = new LinearLayout(ctx);
            for (int sec : marks) {
                TextView chip = Design.chip(ctx, pal, "⚑ " + mmss(sec * 1000));
                chip.setTextColor(pal.brand);
                chip.setContentDescription("跳到 " + mmss(sec * 1000) + " 播放");
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
                lp.rightMargin = Design.dp(ctx, 8);
                chip.setLayoutParams(lp);
                Design.pressable(chip, pal);
                chip.setOnClickListener(v -> seekAndPlay(sec * 1000));
                row.addView(chip);
            }
            android.widget.HorizontalScrollView hs = new android.widget.HorizontalScrollView(ctx);
            hs.addView(row);
            content.addView(hs);
        }

        addNoteHistory(id);
        // 关联记录：手动关联 + 同分类/同标签建议
        addRelated(e);

        // 待确认行程入口：候选确认前不写 reminders
        int pending = OrganizeStore.pendingCount(db, id);
        if (pending > 0) {
            Button confirmBtn = Design.primaryButton(ctx, pal,
                    "🗓 " + pending + " 条行程待确认（确认后才设提醒）");
            confirmBtn.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
            confirmBtn.setOnClickListener(v -> act.onConfirmEvents(id));
            content.addView(spaced(confirmBtn, 20));
        }

        // 操作区：主次分明——编辑整理为主按钮，本地整理次之，其余收「更多」菜单
        content.addView(spaced(Design.divider(ctx, pal), 24));
        LinearLayout ops = btnRow();
        Button editBtn = Design.primaryButton(ctx, pal, "编辑整理");
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(0, -2, 1);
        elp.rightMargin = Design.dp(ctx, 8); editBtn.setLayoutParams(elp);
        editBtn.setOnClickListener(v -> showEdit(id));
        ops.addView(editBtn);
        boolean hasNotes = !note(id, "summary").isEmpty() || !note(id, "edited").isEmpty();
        ops.addView(opBtn(hasNotes ? "重新整理"
                        : AutoOrganizer.structuredEngineReady(ctx) ? "AI 整理" : "本地整理",
                () -> act.onOrganize(id)));
        ops.addView(opBtn("更多", () -> showMoreMenu(e)));
        content.addView(spaced(ops, 12));

        setupPlayer(e);
        Design.pageIn(root);
    }

    /** 次要操作收进菜单：复制/分享/发给 Muse/邮件/设提醒/改分类/关联/删除。 */
    private void showMoreMenu(Entry e) {
        String[] items = {"复制", "分享", "发给 Muse", "邮件给 Muse", "设提醒", "改分类", "关联记录", "删除"};
        Design.dialog(ctx).setTitle(e.title.isEmpty() ? "无题" : e.title)
                .setItems(items, (d, w) -> {
                    switch (w) {
                        case 0: copy(e); break;
                        case 1: case 2: act.onShare(e.title, e.created, shareBody(e)); break;
                        case 3: act.onEmail(e.title, e.created, shareBody(e)); break;
                        case 4: act.onReminder(e.id, e.title); break;
                        case 5: act.pickCategory(e.catId, cat -> {
                            ContentValues cv = new ContentValues();
                            cv.put("category_id", cat); cv.put("updated", System.currentTimeMillis());
                            db.update("entries", cv, "id=?", new String[]{String.valueOf(e.id)});
                            act.onChanged(); show(e.id);
                        }); break;
                        case 6: pickLink(e); break;
                        case 7: confirmDelete(e); break;
                    }
                }).show();
    }

    private String shareBody(Entry e) {
        String edited = note(e.id, "edited");
        if (!edited.isEmpty()) return edited;
        return e.raw != null && !e.raw.trim().isEmpty() ? e.raw : e.body;
    }

    private void copy(Entry e) {
        ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("jide", shareBody(e)));
        act.toast("已复制");
    }

    private void confirmDelete(Entry e) {
        Design.dialog(ctx).setTitle("删除这条记录？")
                .setMessage("条目、整理稿与关联会被删除；原始录音文件保留在录音列表。")
                .setPositiveButton("删除", (d, w) -> {
                    stopPlayer();
                    db.delete("entry_links", "entry_id=? OR linked_id=?",
                            new String[]{String.valueOf(e.id), String.valueOf(e.id)});
                    db.delete("edited_notes", "entry_id=?", new String[]{String.valueOf(e.id)});
                    db.delete("entry_tags", "entry_id=?", new String[]{String.valueOf(e.id)});
                    // transcripts 有防删触发器（原话不可改）：先摘除外键关联再删条目，
                    // 原始转写行保留为孤儿存档，不被销毁。
                    try { db.execSQL("PRAGMA foreign_keys=OFF"); } catch (Exception ignored) {}
                    db.delete("entries", "id=?", new String[]{String.valueOf(e.id)});
                    act.toast("已删除");
                    act.onChanged();
                    act.onBack();
                })
                .setNegativeButton("取消", null).show();
    }

    // ---------- 原始转写段落（点按跳音频） ----------
    private void addRawParagraphs(Entry e) {
        String raw = e.raw;
        boolean hasAudio = e.audio != null && new File(e.audio).exists();
        String[] paras = raw.split("\n+");
        int offset = 0;
        for (String para : paras) {
            String p = para.trim();
            int start = raw.indexOf(para, offset);
            offset = Math.max(offset, start + para.length());
            if (p.isEmpty()) continue;
            TextView tv = readingText(p);
            if (hasAudio && raw.length() > 0) {
                final float frac = Math.max(0f, Math.min(1f, (float) Math.max(0, start) / raw.length()));
                tv.setContentDescription("点按跳到音频对应位置（按段落位置估算）");
                Design.pressable(tv, pal);
                tv.setOnClickListener(v -> {
                    ensurePlayer(e);
                    if (player != null) seekAndPlay((int) (player.getDuration() * frac));
                });
            }
            content.addView(spaced(tv, 8));
        }
        if (hasAudio) content.addView(spaced(
                Design.caption(ctx, pal, "点段落跳到音频对应位置（按位置估算）；打点标记为精确时间"), 4));
    }

    // ---------- 关联记录 ----------
    private void addRelated(Entry e) {
        List<long[]> linked = new ArrayList<>(); // [id]
        List<String> titles = new ArrayList<>();
        Cursor c = db.rawQuery("SELECT e.id, e.title FROM entry_links l JOIN entries e"
                + " ON e.id = CASE WHEN l.entry_id=? THEN l.linked_id ELSE l.entry_id END"
                + " WHERE l.entry_id=? OR l.linked_id=?",
                new String[]{String.valueOf(e.id), String.valueOf(e.id), String.valueOf(e.id)});
        while (c.moveToNext()) { linked.add(new long[]{c.getLong(0)}); titles.add(nz(c.getString(1))); }
        c.close();
        // 建议：同分类或同标签、未关联、最近 3 条
        List<Long> sugIds = new ArrayList<>(); List<String> sugTitles = new ArrayList<>();
        Cursor s = db.rawQuery("SELECT id, title FROM entries WHERE id<>? AND ("
                + "(category_id=? AND category_id>0) OR (tags<>'' AND tags=?))"
                + " ORDER BY updated DESC LIMIT 6",
                new String[]{String.valueOf(e.id), String.valueOf(e.catId), e.tags});
        while (s.moveToNext() && sugIds.size() < 3) {
            long sid = s.getLong(0); boolean dup = false;
            for (long[] l : linked) if (l[0] == sid) dup = true;
            if (!dup) { sugIds.add(sid); sugTitles.add(nz(s.getString(1))); }
        }
        s.close();
        if (linked.isEmpty() && sugIds.isEmpty()) return;
        content.addView(sectionHead("关联记录"));
        for (int i = 0; i < linked.size(); i++)
            content.addView(relatedRow(linked.get(i)[0], titles.get(i), false));
        for (int i = 0; i < sugIds.size(); i++)
            content.addView(relatedRow(sugIds.get(i), sugTitles.get(i), true));
    }

    private View relatedRow(long id, String title, boolean suggestion) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Design.dp(ctx, 10), 0, Design.dp(ctx, 10));
        TextView tv = Design.text(ctx, pal, (suggestion ? "可能相关 · " : "↗ ") + (title.isEmpty() ? "无题" : title),
                15, suggestion ? pal.text2 : pal.text, false);
        tv.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        tv.setMaxLines(1); tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        row.addView(tv);
        Design.pressable(row, pal);
        row.setContentDescription("打开关联记录 " + title);
        row.setOnClickListener(v -> act.onOpenEntry(id));
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.addView(row);
        box.addView(Design.divider(ctx, pal));
        return box;
    }

    private void pickLink(Entry e) {
        List<Long> ids = new ArrayList<>(); List<String> names = new ArrayList<>();
        Cursor c = db.rawQuery("SELECT id, title FROM entries WHERE id<>? ORDER BY updated DESC LIMIT 50",
                new String[]{String.valueOf(e.id)});
        while (c.moveToNext()) { ids.add(c.getLong(0)); names.add(nz(c.getString(1))); }
        c.close();
        if (ids.isEmpty()) { act.toast("还没有其他记录可关联"); return; }
        Design.dialog(ctx).setTitle("关联一条记录")
                .setItems(names.toArray(new String[0]), (d, w) -> {
                    ContentValues cv = new ContentValues();
                    cv.put("entry_id", e.id); cv.put("linked_id", ids.get(w));
                    cv.put("created", System.currentTimeMillis());
                    db.insertWithOnConflict("entry_links", null, cv, SQLiteDatabase.CONFLICT_IGNORE);
                    act.toast("已关联");
                    show(e.id);
                }).show();
    }

    // ---------- 底部播放条 ----------
    private Entry playerEntry;
    private void setupPlayer(Entry e) {
        playerEntry = e;
        playerBar.removeAllViews();
        boolean hasAudio = e.audio != null && new File(e.audio).exists();
        playerBar.setVisibility(hasAudio ? View.VISIBLE : View.GONE);
        if (!hasAudio) return;
        LinearLayout row = new LinearLayout(ctx);
        row.setGravity(Gravity.CENTER_VERTICAL);
        playBtn = Design.primaryButton(ctx, pal, "▶ 播放");
        playBtn.setContentDescription("播放或暂停录音");
        playBtn.setOnClickListener(v -> togglePlay());
        row.addView(playBtn);
        durationMs = probeDuration(e.audio);
        timeTv = Design.caption(ctx, pal, "00:00 / " + (durationMs > 0 ? mmss(durationMs) : "--:--"));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(-2, -2);
        tlp.leftMargin = Design.dp(ctx, 12);
        timeTv.setLayoutParams(tlp);
        row.addView(timeTv);
        playerBar.addView(row);
        seek = new SeekBar(ctx);
        seek.setMax(1000);
        seek.setContentDescription("播放进度，可拖动跳转");
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                int dur = player != null ? player.getDuration() : durationMs;
                if (fromUser && dur > 0)
                    timeTv.setText(mmss(dur * p / 1000) + " / " + mmss(dur));
            }
            public void onStartTrackingTouch(SeekBar sb) { seekTracking = true; ensurePlayer(playerEntry); }
            public void onStopTrackingTouch(SeekBar sb) {
                seekTracking = false;
                if (player != null) seekAndPlay(player.getDuration() * sb.getProgress() / 1000);
            }
        });
        playerBar.addView(seek);
    }


    /** 预读音频总时长（毫秒）：先问系统元数据，WAV 再按文件大小兜底（16kHz 单声道 16bit=32000B/s）。 */
    private static int probeDuration(String path) {
        if (path == null) return 0;
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(path);
            String d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (d != null) {
                int ms = Integer.parseInt(d);
                if (ms > 0) return ms;
            }
        } catch (Exception ignored) {
        } finally {
            try { r.release(); } catch (Exception ignored) {}
        }
        File f = new File(path);
        if (path.toLowerCase(Locale.US).endsWith(".wav") && f.length() > 44)
            return (int) ((f.length() - 44) / 32);
        return 0;
    }

    private void ensurePlayer(Entry e) {
        if (player != null || e == null || e.audio == null) return;
        try {
            player = new MediaPlayer();
            player.setDataSource(e.audio);
            player.prepare();
            player.setOnCompletionListener(mp -> {
                if (playBtn != null) playBtn.setText("▶ 播放");
                if (seek != null) seek.setProgress(0);
                if (timeTv != null) timeTv.setText("00:00 / " + mmss(mp.getDuration()));
            });
            durationMs = player.getDuration();
            if (timeTv != null) timeTv.setText("00:00 / " + mmss(durationMs));
        } catch (Exception ex) {
            player = null;
            act.toast("音频打不开");
        }
    }

    private void togglePlay() {
        ensurePlayer(playerEntry);
        if (player == null) return;
        if (player.isPlaying()) {
            player.pause();
            playBtn.setText("▶ 播放");
        } else {
            player.start();
            playBtn.setText("⏸ 暂停");
            tick();
        }
    }

    private void seekAndPlay(int ms) {
        ensurePlayer(playerEntry);
        if (player == null) { act.toast("没有可播放的音频"); return; }
        player.seekTo(Math.max(0, Math.min(ms, player.getDuration())));
        if (!player.isPlaying()) player.start();
        if (playBtn != null) playBtn.setText("⏸ 暂停");
        tick();
    }

    private void tick() {
        ui.removeCallbacks(tickRun);
        ui.post(tickRun);
    }
    private final Runnable tickRun = new Runnable() {
        public void run() {
            if (player == null) return;
            try {
                int dur = player.getDuration(), pos = player.getCurrentPosition();
                if (!seekTracking && seek != null && dur > 0) seek.setProgress(pos * 1000 / dur);
                if (timeTv != null) timeTv.setText(mmss(pos) + " / " + mmss(dur));
                if (player.isPlaying()) ui.postDelayed(this, 250);
            } catch (Exception ignored) {}
        }
    };

    public void stopPlayer() {
        ui.removeCallbacks(tickRun);
        if (player != null) {
            try { player.stop(); } catch (Exception ignored) {}
            player.release();
            player = null;
        }
    }

    // ---------- 整理编辑页 ----------
    public void showEdit(long id) {
        stopPlayer();
        playerBar.setVisibility(View.GONE);
        entryId = id;
        Entry e = id >= 0 ? load(id) : null;
        boolean isRec = e != null && (e.raw != null || (e.audio != null && !e.audio.isEmpty()));
        content.removeAllViews();
        content.addView(backRow(id >= 0 ? "编辑整理" : "新建条目"));

        EditText titleEt = field("标题", e == null ? "" : e.title, 1);
        content.addView(label("标题")); content.addView(titleEt);

        final long[] selCat = { e == null ? 0 : e.catId };
        Button catBtn = Design.ghostButton(ctx, pal, "分类：" + act.categoryName(selCat[0]) + "（点选）");
        catBtn.setOnClickListener(v -> act.pickCategory(selCat[0], cat -> {
            selCat[0] = cat;
            catBtn.setText("分类：" + act.categoryName(cat) + "（点选）");
        }));
        content.addView(label("分类")); content.addView(catBtn);

        EditText tagsEt = field("标签（空格分隔，如：茶 创业）", e == null ? "" : e.tags, 1);
        content.addView(label("标签")); content.addView(tagsEt);

        EditText summaryEt = field("一句话摘要（可手动填，AI 自动属后续模块）",
                e == null ? "" : note(id, "summary"), 2);
        content.addView(label("摘要")); content.addView(summaryEt);
        EditText keysEt = field("核心要点（一行一条）", e == null ? "" : note(id, "keypoints"), 3);
        content.addView(label("核心要点")); content.addView(keysEt);
        EditText todosEt = field("待办（一行一条）", e == null ? "" : note(id, "todos"), 3);
        content.addView(label("待办")); content.addView(todosEt);

        EditText bodyEt;
        if (isRec) {
            // 原文只读展示，整理稿独立编辑，绝不覆盖原文
            content.addView(label("原始转写（只读，不可改）"));
            TextView rawTv = readingText(e.raw != null ? e.raw : e.body);
            rawTv.setBackground(Design.rounded(pal.surface2, Design.RADIUS_INPUT, ctx));
            int p = Design.dp(ctx, 14);
            rawTv.setPadding(p, p, p, p);
            rawTv.setTextIsSelectable(true);
            content.addView(rawTv);
            bodyEt = field("整理稿（在原文之外独立保存）", note(id, "edited"), 8);
            content.addView(label("整理稿")); content.addView(bodyEt);
        } else {
            bodyEt = field("正文", e == null ? "" : e.body, 10);
            content.addView(label("正文")); content.addView(bodyEt);
        }

        if (e != null) {
            Button linkBtn = Design.ghostButton(ctx, pal, "关联记录…");
            linkBtn.setOnClickListener(v -> pickLink(e));
            content.addView(spaced(linkBtn, 16));
        }

        LinearLayout ops = btnRow();
        Button save = Design.primaryButton(ctx, pal, "保存");
        save.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        save.setOnClickListener(v -> {
            long now = System.currentTimeMillis();
            String title = titleEt.getText().toString().trim();
            if (title.isEmpty()) title = "无题";
            ContentValues cv = new ContentValues();
            cv.put("title", title);
            // 手动改过的标题打标记，自动改名永不覆盖（新建条目同样视为手动）
            if (e == null || !title.equals(e.title)) cv.put("title_manual", 1);
            cv.put("tags", tagsEt.getText().toString().trim());
            cv.put("category_id", selCat[0]);
            cv.put("updated", now);
            long savedId = id;
            if (!isRec) cv.put("body", bodyEt.getText().toString());
            // 录音条目不写 body：entries.body 是转写副本，原文以 transcripts 为准
            if (id >= 0) db.update("entries", cv, "id=?", new String[]{String.valueOf(id)});
            else { cv.put("created", now); savedId = db.insert("entries", null, cv); }
            syncTags(savedId, tagsEt.getText().toString());
            saveNote(savedId, "summary", summaryEt.getText().toString().trim());
            saveNote(savedId, "keypoints", keysEt.getText().toString().trim());
            saveNote(savedId, "todos", todosEt.getText().toString().trim());
            if (isRec) saveNote(savedId, "edited", bodyEt.getText().toString());
            hideKeyboard();
            act.toast("已保存");
            act.onChanged();
            show(savedId);
        });
        ops.addView(save);
        Button cancel = Design.ghostButton(ctx, pal, "取消");
        cancel.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        cancel.setOnClickListener(v -> { hideKeyboard(); if (id >= 0) show(id); else act.onBack(); });
        ops.addView(cancel);
        content.addView(spaced(ops, 24));
        Design.pageIn(root);
    }

    private void syncTags(long entryId, String tags) {
        db.delete("entry_tags", "entry_id=?", new String[]{String.valueOf(entryId)});
        long now = System.currentTimeMillis();
        for (String name : MemoryDb.splitTags(tags)) {
            long tagId = MemoryDb.ensureTag(db, name, now);
            ContentValues cv = new ContentValues();
            cv.put("entry_id", entryId); cv.put("tag_id", tagId);
            db.insertWithOnConflict("entry_tags", null, cv, SQLiteDatabase.CONFLICT_IGNORE);
        }
    }

    private void hideKeyboard() {
        try {
            InputMethodManager imm = (InputMethodManager) ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
            View f = root.findFocus();
            if (f != null) imm.hideSoftInputFromWindow(f.getWindowToken(), 0);
        } catch (Exception ignored) {}
    }

    // ---------- 小组件 ----------
    private View backRow(String title) {
        LinearLayout row = new LinearLayout(ctx);
        row.setGravity(Gravity.CENTER_VERTICAL);
        Button back = Design.backButton(ctx, pal);
        back.setOnClickListener(v -> { stopPlayer(); act.onBack(); });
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

    private void addNoteSection(String head, String body) { addNoteSection(head, body, ""); }

    private void addNoteSection(String head, String body, String origin) {
        if (body == null || body.trim().isEmpty()) return;
        content.addView(sectionHead(head
                + (origin == null || origin.isEmpty() ? ""
                        : " · " + RemoteOrganizer.engineLabel(origin))));
        content.addView(readingText(body.trim()));
    }

    /** 整理状态卡：进行中/完成/回退失败可见（内存状态 + 审计兜底）。 */
    private void addOrganizeStatus(long id) {
        AutoOrganizer.Status st = AutoOrganizer.statusFor(id);
        String text = null;
        int color = pal.text2;
        if (st != null && st.active()) {
            long sec = Math.max(0, (System.currentTimeMillis() - st.startedAt) / 1000);
            text = "⏳ " + st.engine + " 整理"
                    + (st.phase == AutoOrganizer.Phase.QUEUED ? "排队中" : "进行中")
                    + "（已 " + sec + " 秒），完成后这里自动更新。";
            color = pal.brand;
            // 进行中时定时刷新详情（用户停留本页也能看到完成）
            final long fid = id;
            ui.postDelayed(() -> { if (entryId == fid) show(fid); }, 5000);
        } else if (st != null && st.phase == AutoOrganizer.Phase.FALLBACK) {
            text = "⚠ AI 整理失败已回退本地规则：" + nz(st.message)
                    + "。可点下方「重新整理」重试。";
            color = pal.warning;
        } else if (st != null && st.phase == AutoOrganizer.Phase.DONE && st.message != null) {
            text = "整理完成（" + st.engine + "）。" + st.message;
        }
        if (text == null) return;
        LinearLayout card = Design.card(ctx, pal);
        card.addView(Design.text(ctx, pal, text, 14, color, false));
        content.addView(spaced(card, 16));
    }

    /** 历史整理稿版本：全部 edited_notes 版本可点开查看（只读，不回滚覆盖）。 */
    private void addNoteHistory(long id) {
        Cursor c = db.rawQuery("SELECT kind,version,origin,created,content FROM edited_notes"
                + " WHERE entry_id=? ORDER BY created DESC, version DESC LIMIT 60",
                new String[]{String.valueOf(id)});
        List<String[]> rows = new ArrayList<>();
        while (c.moveToNext())
            rows.add(new String[]{nz(c.getString(0)), String.valueOf(c.getInt(1)),
                    nz(c.getString(2)), stamp(c.getLong(3)), nz(c.getString(4))});
        c.close();
        if (rows.size() <= 1) return;
        content.addView(sectionHead("整理稿历史（" + rows.size() + " 个版本，点开查看）"));
        java.util.Map<String, String> kindName = new java.util.HashMap<>();
        kindName.put("summary", "摘要"); kindName.put("keypoints", "要点");
        kindName.put("todos", "待办"); kindName.put("keywords", "关键词");
        kindName.put("important", "重要信息"); kindName.put("edited", "整理稿");
        for (String[] r : rows) {
            String label = kindName.getOrDefault(r[0], r[0]) + " v" + r[1]
                    + " · " + RemoteOrganizer.engineLabel(r[2]) + " · " + r[3];
            TextView tv = Design.text(ctx, pal, "· " + label, 14, pal.text2, false);
            tv.setPadding(0, Design.dp(ctx, 8), 0, Design.dp(ctx, 8));
            tv.setContentDescription("查看历史版本 " + label);
            Design.pressable(tv, pal);
            final String fLabel = label, fContent = r[4];
            tv.setOnClickListener(v -> Design.dialog(ctx).setTitle(fLabel)
                    .setMessage(fContent.isEmpty() ? "（空）" : fContent)
                    .setPositiveButton("知道了", null).show());
            content.addView(tv);
            content.addView(Design.divider(ctx, pal));
        }
    }

    /** Bear 式正文：16sp、1.55 行高。 */
    private TextView readingText(String s) {
        TextView tv = Design.text(ctx, pal, s, 16, pal.text, false);
        tv.setLineSpacing(0, 1.55f);
        tv.setTextIsSelectable(true);
        return tv;
    }

    private View tagRow(String tags) {
        LinearLayout row = new LinearLayout(ctx);
        for (String t : MemoryDb.splitTags(tags)) {
            TextView chip = Design.chip(ctx, pal, "#" + t);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.rightMargin = Design.dp(ctx, 8);
            chip.setLayoutParams(lp);
            row.addView(chip);
        }
        android.widget.HorizontalScrollView hs = new android.widget.HorizontalScrollView(ctx);
        hs.addView(row);
        return hs;
    }

    private LinearLayout btnRow() {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        return row;
    }

    private Button opBtn(String s, Runnable r) {
        Button b = Design.ghostButton(ctx, pal, s);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        lp.rightMargin = Design.dp(ctx, 8);
        b.setLayoutParams(lp);
        b.setOnClickListener(v -> r.run());
        return b;
    }

    private TextView label(String s) {
        TextView tv = Design.text(ctx, pal, s, 13, pal.brand, true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.topMargin = Design.dp(ctx, 18); lp.bottomMargin = Design.dp(ctx, 6);
        tv.setLayoutParams(lp);
        return tv;
    }

    private EditText field(String hint, String value, int minLines) {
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
        if (minLines > 1) { et.setMinLines(minLines); et.setGravity(Gravity.TOP); }
        else et.setSingleLine(true);
        et.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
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

    private List<Integer> parseMarks(String marks) {
        List<Integer> out = new ArrayList<>();
        if (marks == null || marks.trim().isEmpty()) return out;
        for (String s : marks.split(",")) {
            try { out.add(Integer.parseInt(s.trim())); } catch (Exception ignored) {}
        }
        return out;
    }
}
