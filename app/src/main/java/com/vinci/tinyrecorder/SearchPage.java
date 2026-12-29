package com.vinci.tinyrecorder;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 「记得」搜索页（模块4）。
 *
 * 对照 UI 要求§六.5 与 GPT 提示词搜索层：独立搜索页、搜索历史、搜索建议、热门标签、
 * 实时结果、关键词高亮、时间/分类/标签筛选、点结果进详情（模块3页）。
 * 检索真实数据：FTS5 全文（标题/正文/标签/原始转写/整理稿，trigram 中文子串），
 * 1–2 字或 FTS 不可用时回退 LIKE 子串（含原始转写与整理稿）。
 * 边界如实说明：这是全文关键词匹配，不是语义搜索；界面文案不宣传未实现能力。
 * 视觉按设计调研：时间线行（日期列+标题+摘录+灰字元数据）、单强调色、细分割线、无卡片堆叠。
 */
public final class SearchPage {
    public interface Actions {
        void onBack();
        void onOpenEntry(long id);
        String categoryName(long id);
    }

    private static final String PREFS = "search";
    private static final String KEY_HISTORY = "history";
    private static final int MAX_HISTORY = 20;
    private static final int LIMIT = 100;

    private final Context ctx;
    private final Design.Palette p;
    private final SQLiteDatabase db;
    private final Actions actions;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private Runnable pending;

    public final LinearLayout root;
    private final EditText input;
    private final TextView clearBtn;
    private final LinearLayout filterBox;
    private final LinearLayout content;

    // 筛选状态：时间 0全部1今天2本周3本月4今年；分类 -1全部 0未分类 >0 id；标签 null=不限
    private int timeFilter = 0;
    private long catFilter = -1;
    private String tagFilter = null;
    private boolean sortByTime = false; // false=相关度（无关键词时即最新）

    public SearchPage(Context ctx, SQLiteDatabase db, Design.Palette pal, Actions actions) {
        this.ctx = ctx;
        this.db = db;
        this.p = pal;
        this.actions = actions;
        root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(p.bg);
        int pad = Design.dp(ctx, Design.PAGE_PAD);
        root.setPadding(pad, pad, pad, 0);

        // 顶栏：返回 + 标题
        LinearLayout head = new LinearLayout(ctx);
        head.setGravity(Gravity.CENTER_VERTICAL);
        Button back = Design.backButton(ctx, p);
        back.setOnClickListener(v -> actions.onBack());
        head.addView(back);
        View headGap = spacer(Design.GAP_M);
        headGap.setLayoutParams(new LinearLayout.LayoutParams(Design.dp(ctx, Design.GAP_M), 1));
        head.addView(headGap);
        head.addView(Design.title(ctx, p, "搜索"));
        root.addView(head);
        root.addView(spacer(Design.GAP_M));

        // 搜索框 + 清除
        LinearLayout box = new LinearLayout(ctx);
        box.setGravity(Gravity.CENTER_VERTICAL);
        input = new EditText(ctx);
        input.setHint("搜标题、转写、整理稿、标签…");
        input.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        input.setContentDescription("搜索输入框");
        Design.styleSearch(input, p);
        input.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        box.addView(input);
        clearBtn = Design.text(ctx, p, "✕", 16, p.text2, false);
        clearBtn.setPadding(Design.dp(ctx, Design.GAP_M), Design.dp(ctx, 8), Design.dp(ctx, 4), Design.dp(ctx, 8));
        clearBtn.setContentDescription("清除搜索");
        clearBtn.setVisibility(View.GONE);
        Design.pressable(clearBtn, p);
        clearBtn.setOnClickListener(v -> { input.setText(""); input.requestFocus(); });
        box.addView(clearBtn);
        root.addView(box);

        filterBox = new LinearLayout(ctx);
        filterBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(filterBox);

        ScrollView scroll = new ScrollView(ctx);
        scroll.setFillViewport(true);
        content = new LinearLayout(ctx);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(0, Design.dp(ctx, Design.GAP_M), 0, Design.dp(ctx, Design.GAP_L));
        scroll.addView(content);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(-1, 0, 1));
        root.addView(scroll);

        input.addTextChangedListener(new TextWatcher() {
            public void afterTextChanged(Editable s) {
                clearBtn.setVisibility(s.length() > 0 ? View.VISIBLE : View.GONE);
                schedule();
            }
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
        });
        input.setOnEditorActionListener((v, actionId, ev) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                saveHistory(query());
                runSearch();
                hideKeyboard();
                return true;
            }
            return false;
        });
    }

    /** 进入页面：刷新筛选与内容并聚焦输入框（首页搜索入口直达）。 */
    public void open() {
        buildFilters();
        runSearch();
        input.requestFocus();
        ui.postDelayed(() -> {
            InputMethodManager imm = (InputMethodManager) ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
        }, 120);
    }

    /** 数据变化后（详情编辑/删除）刷新当前结果。 */
    public void refresh() {
        if (root.getVisibility() == View.VISIBLE) { buildFilters(); runSearch(); }
    }

    private String query() { return input.getText().toString().trim(); }

    private void schedule() {
        if (pending != null) ui.removeCallbacks(pending);
        pending = this::runSearch;
        ui.postDelayed(pending, 200); // 实时搜索防抖
    }

    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
    }

    // ---------- 筛选 chips ----------
    private void buildFilters() {
        filterBox.removeAllViews();
        String[] times = {"全部时间", "今天", "本周", "本月", "今年"};
        LinearLayout timeRow = chipRow();
        for (int i = 0; i < times.length; i++) {
            final int v = i;
            timeRow.addView(filterChip(times[i], timeFilter == v, () -> { timeFilter = v; buildFilters(); runSearch(); }));
        }
        timeRow.addView(filterChip(sortByTime ? "按时间" : "按相关度", false,
                () -> { sortByTime = !sortByTime; buildFilters(); runSearch(); }));
        filterBox.addView(hScroll(timeRow));

        LinearLayout catRow = chipRow();
        catRow.addView(filterChip("全部分类", catFilter == -1, () -> { catFilter = -1; buildFilters(); runSearch(); }));
        catRow.addView(filterChip("未分类", catFilter == 0, () -> { catFilter = 0; buildFilters(); runSearch(); }));
        try {
            Cursor c = db.rawQuery("SELECT id,name FROM categories ORDER BY id", null);
            while (c.moveToNext()) {
                final long id = c.getLong(0);
                catRow.addView(filterChip(c.getString(1), catFilter == id,
                        () -> { catFilter = id; buildFilters(); runSearch(); }));
            }
            c.close();
        } catch (Exception ignored) {}
        filterBox.addView(hScroll(catRow));

        List<String> hot = hotTags(12);
        if (!hot.isEmpty()) {
            LinearLayout tagRow = chipRow();
            tagRow.addView(Design.caption(ctx, p, "标签 "));
            for (String t : hot) {
                tagRow.addView(filterChip("#" + t, t.equals(tagFilter), () -> {
                    tagFilter = t.equals(tagFilter) ? null : t;
                    buildFilters(); runSearch();
                }));
            }
            filterBox.addView(hScroll(tagRow));
        }
    }

    private LinearLayout chipRow() {
        LinearLayout row = new LinearLayout(ctx);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Design.dp(ctx, Design.GAP_S), 0, 0);
        return row;
    }

    private HorizontalScrollView hScroll(View row) {
        HorizontalScrollView sv = new HorizontalScrollView(ctx);
        sv.setHorizontalScrollBarEnabled(false);
        sv.setHorizontalFadingEdgeEnabled(true); // 右端渐隐提示可横滑
        sv.setFadingEdgeLength(Design.dp(ctx, 32));
        sv.addView(row);
        return sv;
    }

    private TextView filterChip(String label, boolean selected, Runnable onTap) {
        TextView tv = Design.text(ctx, p, label, 13, selected ? p.onBrand : p.text2, selected);
        tv.setBackground(Design.rounded(selected ? p.brand : p.surface2, Design.RADIUS_PILL, ctx));
        tv.setSingleLine(true);
        tv.setPadding(Design.dp(ctx, 12), Design.dp(ctx, 7), Design.dp(ctx, 12), Design.dp(ctx, 7));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.rightMargin = Design.dp(ctx, Design.GAP_S);
        tv.setLayoutParams(lp);
        tv.setContentDescription(label + (selected ? "（已选）" : ""));
        Design.pressable(tv, p);
        tv.setOnClickListener(v -> onTap.run());
        return tv;
    }

    /** 热门标签：按 entry_tags 计数，旧 tags 文本兜底合并。 */
    private List<String> hotTags(int limit) {
        java.util.Map<String, Integer> counts = new java.util.LinkedHashMap<>();
        try {
            Cursor c = db.rawQuery("SELECT t.name, COUNT(*) n FROM entry_tags et JOIN tags t ON t.id=et.tag_id "
                    + "GROUP BY t.name ORDER BY n DESC LIMIT ?", new String[]{String.valueOf(limit)});
            while (c.moveToNext()) counts.put(c.getString(0), c.getInt(1));
            c.close();
            if (counts.size() < limit) {
                Cursor c2 = db.rawQuery("SELECT tags FROM entries WHERE tags IS NOT NULL AND tags<>''", null);
                while (c2.moveToNext())
                    for (String t : MemoryDb.splitTags(c2.getString(0)))
                        if (!counts.containsKey(t)) counts.put(t, counts.containsKey(t) ? counts.get(t) + 1 : 1);
                c2.close();
            }
        } catch (Exception ignored) {}
        List<String> out = new ArrayList<>(counts.keySet());
        return out.size() > limit ? out.subList(0, limit) : out;
    }

    // ---------- 搜索执行 ----------
    private void runSearch() {
        content.removeAllViews();
        String q = query();
        boolean filtered = timeFilter != 0 || catFilter != -1 || tagFilter != null;
        if (q.isEmpty() && !filtered) { showIdle(); return; }
        try {
            List<Row> rows = queryRows(q);
            addSuggestions(q);
            if (rows.isEmpty()) { showNoResult(q); return; }
            TextView count = Design.caption(ctx, p, "找到 " + rows.size() + " 条"
                    + (rows.size() >= LIMIT ? "（只显示前 " + LIMIT + " 条，缩小范围看更多）" : ""));
            content.addView(count);
            content.addView(spacer(Design.GAP_S));
            int idx = 0;
            for (Row r : rows) {
                View v = resultRow(r, q);
                content.addView(v);
                content.addView(Design.divider(ctx, p));
                Design.cardIn(v, idx++);
            }
        } catch (Exception e) {
            content.addView(Design.emptyState(ctx, p, "搜索出错了：" + e.getMessage(), "重试", this::runSearch));
        }
    }

    /** 搜索建议：历史与标签中包含当前输入的词，点按补全。 */
    private void addSuggestions(String q) {
        if (q.isEmpty()) return;
        java.util.LinkedHashSet<String> sug = new java.util.LinkedHashSet<>();
        for (String h : loadHistory()) if (h.contains(q) && !h.equals(q)) sug.add(h);
        for (String t : hotTags(30)) if (t.contains(q) && !t.equals(q)) sug.add(t);
        if (sug.isEmpty()) return;
        LinearLayout row = chipRow();
        row.addView(Design.caption(ctx, p, "建议 "));
        int n = 0;
        for (String s : sug) {
            if (n++ >= 8) break;
            row.addView(filterChip(s, false, () -> { input.setText(s); input.setSelection(s.length()); }));
        }
        content.addView(hScroll(row));
        content.addView(spacer(Design.GAP_S));
    }

    private static final class Row {
        long id, created, catId;
        String title, body, tags, audio, raw, notes;
    }

    private List<Row> queryRows(String q) {
        StringBuilder sql = new StringBuilder(
                "SELECT e.id, e.title, e.body, e.tags, e.created, IFNULL(e.category_id,0), e.audio, "
                + "IFNULL(t.raw_text,''), IFNULL(n.notes,'') FROM entries e "
                + "LEFT JOIN transcripts t ON t.entry_id=e.id "
                + "LEFT JOIN (SELECT entry_id, GROUP_CONCAT(content,' ') notes FROM edited_notes GROUP BY entry_id) n "
                + "ON n.entry_id=e.id WHERE 1=1");
        List<String> args = new ArrayList<>();
        if (catFilter >= 0) { sql.append(" AND IFNULL(e.category_id,0)=?"); args.add(String.valueOf(catFilter)); }
        long since = timeSince();
        if (since > 0) { sql.append(" AND e.created>=?"); args.add(String.valueOf(since)); }
        if (tagFilter != null) {
            sql.append(" AND (EXISTS (SELECT 1 FROM entry_tags et JOIN tags tg ON tg.id=et.tag_id "
                    + "WHERE et.entry_id=e.id AND tg.name=?) OR (' '||IFNULL(e.tags,'')||' ') LIKE ?)");
            args.add(tagFilter);
            args.add("% " + tagFilter + " %");
        }
        List<Long> ftsIds = q.isEmpty() ? null : MemoryDb.searchIds(db, q);
        if (!q.isEmpty()) {
            if (ftsIds != null) {
                if (ftsIds.isEmpty()) sql.append(" AND 1=0");
                else {
                    sql.append(" AND e.id IN (");
                    for (int i = 0; i < ftsIds.size(); i++) {
                        if (i > 0) sql.append(",");
                        sql.append("?");
                        args.add(String.valueOf(ftsIds.get(i)));
                    }
                    sql.append(")");
                }
            } else {
                // 1–2 字或 FTS 不可用：子串回退，覆盖标题/正文/标签/原始转写/整理稿
                String like = "%" + escapeLike(q) + "%";
                sql.append(" AND (e.title LIKE ? ESCAPE '\\' OR e.body LIKE ? ESCAPE '\\' OR e.tags LIKE ? ESCAPE '\\'"
                        + " OR t.raw_text LIKE ? ESCAPE '\\' OR n.notes LIKE ? ESCAPE '\\')");
                for (int i = 0; i < 5; i++) args.add(like);
            }
        }
        if (!sortByTime && ftsIds != null && !ftsIds.isEmpty()) {
            sql.append(" ORDER BY CASE e.id");
            for (int i = 0; i < ftsIds.size(); i++) sql.append(" WHEN ").append(ftsIds.get(i)).append(" THEN ").append(i);
            sql.append(" ELSE 9999 END");
        } else {
            sql.append(" ORDER BY e.updated DESC");
        }
        sql.append(" LIMIT ").append(LIMIT);
        List<Row> out = new ArrayList<>();
        Cursor c = db.rawQuery(sql.toString(), args.toArray(new String[0]));
        try {
            while (c.moveToNext()) {
                Row r = new Row();
                r.id = c.getLong(0); r.title = nz(c.getString(1)); r.body = nz(c.getString(2));
                r.tags = nz(c.getString(3)); r.created = c.getLong(4); r.catId = c.getLong(5);
                r.audio = c.getString(6); r.raw = nz(c.getString(7)); r.notes = nz(c.getString(8));
                out.add(r);
            }
        } finally { c.close(); }
        return out;
    }

    private static String nz(String s) { return s == null ? "" : s; }
    private static String escapeLike(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private long timeSince() {
        if (timeFilter == 0) return 0;
        Calendar c = Calendar.getInstance();
        c.set(Calendar.HOUR_OF_DAY, 0); c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0);
        switch (timeFilter) {
            case 1: break; // 今天
            case 2: // 本周（周一起）
                int dow = c.get(Calendar.DAY_OF_WEEK);
                c.add(Calendar.DAY_OF_MONTH, -((dow + 5) % 7));
                break;
            case 3: c.set(Calendar.DAY_OF_MONTH, 1); break;
            case 4: c.set(Calendar.DAY_OF_YEAR, 1); break;
        }
        return c.getTimeInMillis();
    }

    // ---------- 结果行（时间线式） ----------
    private View resultRow(Row r, String q) {
        LinearLayout row = new LinearLayout(ctx);
        row.setPadding(0, Design.dp(ctx, 14), 0, Design.dp(ctx, 14));
        // 左日期列
        LinearLayout dateCol = new LinearLayout(ctx);
        dateCol.setOrientation(LinearLayout.VERTICAL);
        dateCol.setGravity(Gravity.CENTER_HORIZONTAL);
        dateCol.setLayoutParams(new LinearLayout.LayoutParams(Design.dp(ctx, 48), -2));
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(r.created);
        dateCol.addView(Design.text(ctx, p, String.valueOf(cal.get(Calendar.DAY_OF_MONTH)), 20, p.text, true));
        TextView ym = Design.caption(ctx, p, new SimpleDateFormat("yy年M月", Locale.CHINA).format(new Date(r.created)));
        ym.setGravity(Gravity.CENTER);
        dateCol.addView(ym);
        row.addView(dateCol);
        // 右内容
        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, -2, 1);
        clp.leftMargin = Design.dp(ctx, Design.GAP_M);
        col.setLayoutParams(clp);
        TextView title = Design.text(ctx, p, "", 16, p.text, true);
        title.setText(highlight(r.title.isEmpty() ? "（无标题）" : r.title, q));
        title.setMaxLines(1);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        col.addView(title);
        String snip = snippet(r, q);
        if (!snip.isEmpty()) {
            TextView st = Design.text(ctx, p, "", 14, p.text2, false);
            st.setText(highlight(snip, q));
            st.setMaxLines(2);
            st.setEllipsize(android.text.TextUtils.TruncateAt.END);
            col.addView(st);
        }
        String meta = actions.categoryName(r.catId)
                + (r.audio != null && !r.audio.isEmpty() ? " · 录音转写" : " · 手记")
                + (r.tags.trim().isEmpty() ? "" : " · " + tagMeta(r.tags))
                + " · " + new SimpleDateFormat("HH:mm", Locale.US).format(new Date(r.created));
        col.addView(Design.caption(ctx, p, meta));
        row.addView(col);
        row.setContentDescription(r.title);
        Design.pressable(row, p);
        row.setOnClickListener(v -> { saveHistory(q); hideKeyboard(); actions.onOpenEntry(r.id); });
        return row;
    }

    private String tagMeta(String tags) {
        StringBuilder sb = new StringBuilder();
        for (String t : MemoryDb.splitTags(tags)) {
            if (sb.length() > 0) sb.append(" ");
            sb.append("#").append(t);
        }
        return sb.toString();
    }

    /** 摘录：优先取含关键词的字段（整理稿→原始转写→正文），截取命中点前后文。 */
    private String snippet(Row r, String q) {
        String[] fields = {r.notes, r.raw, r.body};
        if (!q.isEmpty()) {
            for (String f : fields) {
                int i = f.toLowerCase(Locale.ROOT).indexOf(q.toLowerCase(Locale.ROOT));
                if (i >= 0) {
                    int from = Math.max(0, i - 24);
                    int to = Math.min(f.length(), i + q.length() + 48);
                    return (from > 0 ? "…" : "") + f.substring(from, to).replace("\n", " ")
                            + (to < f.length() ? "…" : "");
                }
            }
        }
        for (String f : fields) if (!f.trim().isEmpty())
            return f.replace("\n", " ").trim();
        return "";
    }

    /** 关键词高亮：品牌浅底 + 青绿加粗，深浅色均可读。 */
    private CharSequence highlight(String text, String q) {
        if (q == null || q.isEmpty()) return text;
        SpannableString ss = new SpannableString(text);
        String low = text.toLowerCase(Locale.ROOT), needle = q.toLowerCase(Locale.ROOT);
        int from = 0;
        while (true) {
            int i = low.indexOf(needle, from);
            if (i < 0) break;
            ss.setSpan(new BackgroundColorSpan(p.brandSoft), i, i + q.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            ss.setSpan(new ForegroundColorSpan(p.brand), i, i + q.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            ss.setSpan(new StyleSpan(Typeface.BOLD), i, i + q.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            from = i + q.length();
        }
        return ss;
    }

    // ---------- 空态 / 无结果 ----------
    private void showIdle() {
        // 搜索建议：有输入但未达实时结果时由 runSearch 处理；空输入展示历史+热门标签
        List<String> history = loadHistory();
        if (!history.isEmpty()) {
            LinearLayout head = new LinearLayout(ctx);
            head.setGravity(Gravity.CENTER_VERTICAL);
            TextView t = Design.text(ctx, p, "搜索历史", 14, p.text, true);
            t.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
            head.addView(t);
            TextView clear = Design.caption(ctx, p, "清空");
            clear.setContentDescription("清空搜索历史");
            Design.pressable(clear, p);
            clear.setOnClickListener(v -> { clearHistory(); runSearch(); });
            head.addView(clear);
            content.addView(head);
            content.addView(spacer(Design.GAP_S));
            for (String h : history) {
                LinearLayout row = new LinearLayout(ctx);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(0, Design.dp(ctx, 10), 0, Design.dp(ctx, 10));
                TextView tv = Design.text(ctx, p, "◷  " + h, 15, p.text, false);
                tv.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
                row.addView(tv);
                TextView del = Design.caption(ctx, p, "✕");
                del.setPadding(Design.dp(ctx, 12), Design.dp(ctx, 6), Design.dp(ctx, 4), Design.dp(ctx, 6));
                del.setContentDescription("删除这条历史");
                del.setOnClickListener(v -> { removeHistory(h); runSearch(); });
                row.addView(del);
                row.setContentDescription("搜索 " + h);
                Design.pressable(row, p);
                row.setOnClickListener(v -> { input.setText(h); input.setSelection(h.length()); });
                content.addView(row);
                content.addView(Design.divider(ctx, p));
            }
            content.addView(spacer(Design.GAP_L));
        }
        List<String> hot = hotTags(12);
        if (!hot.isEmpty()) {
            content.addView(Design.text(ctx, p, "热门标签", 14, p.text, true));
            content.addView(spacer(Design.GAP_S));
            LinearLayout wrap = chipRow();
            for (String t : hot) {
                wrap.addView(filterChip("#" + t, t.equals(tagFilter), () -> {
                    tagFilter = t; buildFilters(); runSearch();
                }));
            }
            content.addView(hScroll(wrap));
            content.addView(spacer(Design.GAP_L));
        }
        content.addView(Design.caption(ctx, p, "在本机搜标题、正文和转写，不上传。"));
        // 空态只在真的没有条目时出现（有条目只是没历史/标签时不误报）
        if (history.isEmpty() && hot.isEmpty() && entryCount() == 0)
            content.addView(Design.emptyState(ctx, p, "还没有记忆可搜。先录一条，或写一条手记。", null, null));
    }

    private long entryCount() {
        try {
            Cursor c = db.rawQuery("SELECT COUNT(*) FROM entries", null);
            long n = c.moveToFirst() ? c.getLong(0) : 0; c.close(); return n;
        } catch (Exception e) { return 0; }
    }

    private void showNoResult(String q) {
        String msg = q.isEmpty() ? "这个筛选下没有记忆。" : "没有找到「" + q + "」。换个词，或放宽筛选试试。";
        content.addView(Design.emptyState(ctx, p, msg, "清除筛选", () -> {
            timeFilter = 0; catFilter = -1; tagFilter = null;
            buildFilters(); runSearch();
        }));
    }

    // ---------- 搜索历史（本地 SharedPreferences，可清空） ----------
    private SharedPreferences prefs() { return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    private List<String> loadHistory() {
        List<String> out = new ArrayList<>();
        String raw = prefs().getString(KEY_HISTORY, "");
        if (raw != null && !raw.isEmpty())
            for (String s : raw.split("\n")) if (!s.trim().isEmpty()) out.add(s);
        return out;
    }

    private void saveHistory(String q) {
        if (q == null || q.trim().isEmpty()) return;
        String clean = q.trim().replace("\n", " ");
        List<String> h = loadHistory();
        h.remove(clean);
        h.add(0, clean);
        while (h.size() > MAX_HISTORY) h.remove(h.size() - 1);
        prefs().edit().putString(KEY_HISTORY, String.join("\n", h)).apply();
    }

    private void removeHistory(String q) {
        List<String> h = loadHistory();
        h.remove(q);
        prefs().edit().putString(KEY_HISTORY, String.join("\n", h)).apply();
    }

    private void clearHistory() { prefs().edit().remove(KEY_HISTORY).apply(); }

    private View spacer(int dpv) {
        View v = new View(ctx);
        v.setLayoutParams(new LinearLayout.LayoutParams(-1, Design.dp(ctx, dpv)));
        return v;
    }
}
