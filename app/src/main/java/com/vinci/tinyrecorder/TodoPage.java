package com.vinci.tinyrecorder;

import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 「记得」待办与提醒页（模块5）。
 *
 * 对照 UI 要求§六.7、GPT 提示词提醒层（本地提醒/通知渠道/精确闹钟/重启恢复/
 * 重复规则/时区）与设计调研（时间线行、单强调色收敛、细分割线、无卡片堆叠）：
 * - 待办视图：逾期 / 今日 / 即将到期 / 已完成分组，真实查 reminders 表；
 * - 日历视图：保留原月视图与当天列表（点日看当天、标记数量），不回退已有能力；
 * - 行内：完成圆圈、标题、时间（相对说法）、优先级、重复、来源记忆；
 * - 交互：滑动完成（右滑）/滑动删除确认（左滑）、点击编辑、长按菜单
 *   （编辑/完成或恢复/延后10分钟/看来源记忆/删除）、完成动画 + 撤销条；
 * - 条目待办打通：详情页 edited_notes(kind=todos) 每行可一键转成关联提醒，
 *   已转过的标「已设提醒」不重复建；
 * - 调度真触发：完成/删除取消闹钟，恢复/延后经 Reminders.schedule 重排，
 *   精确闹钟权限与开机恢复沿用 Reminders/BootReceiver，不在此另起一套。
 */
public final class TodoPage {
    public interface Actions {
        void onEdit(long id);                    // 点击编辑（MainActivity 表单，含优先级）
        void onNew(int y, int m, int d);         // 新建（预填选中日）
        void onTodoLine(long entryId, String title); // 条目待办行转提醒
        void onOpenEntry(long id);
        void onChanged();                        // 数据变化（刷首页横条等）
        void toast(String s);
    }

    private final Context ctx;
    private final Design.Palette p;
    private final SQLiteDatabase db;
    private final Actions actions;
    private final Handler ui = new Handler(Looper.getMainLooper());

    public final FrameLayout root;
    private final LinearLayout content;
    private final TextView undoBar;
    private Runnable undoAction;
    private boolean calendarMode = false;
    private int calYear, calMonth, calSelDay;
    private int rowIndex;

    public TodoPage(Context ctx, SQLiteDatabase db, Design.Palette pal, Actions actions) {
        this.ctx = ctx; this.db = db; this.p = pal; this.actions = actions;
        Calendar now = Calendar.getInstance();
        calYear = now.get(Calendar.YEAR); calMonth = now.get(Calendar.MONTH);
        calSelDay = now.get(Calendar.DAY_OF_MONTH);

        root = new FrameLayout(ctx);
        root.setBackgroundColor(p.bg);
        ScrollView scroll = new ScrollView(ctx);
        content = new LinearLayout(ctx);
        content.setOrientation(LinearLayout.VERTICAL);
        int pad = Design.dp(ctx, Design.PAGE_PAD);
        content.setPadding(pad, pad, pad, Design.dp(ctx, 96));
        scroll.addView(content);
        root.addView(scroll, new FrameLayout.LayoutParams(-1, -1));

        undoBar = Design.text(ctx, p, "", 14, p.onBrand, false);
        undoBar.setBackground(Design.rounded(p.text, Design.RADIUS_PILL, ctx));
        undoBar.setTextColor(p.bg);
        undoBar.setPadding(Design.dp(ctx, 18), Design.dp(ctx, 12), Design.dp(ctx, 18), Design.dp(ctx, 12));
        undoBar.setGravity(Gravity.CENTER);
        undoBar.setVisibility(View.GONE);
        FrameLayout.LayoutParams ulp = new FrameLayout.LayoutParams(-2, -2);
        ulp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        ulp.bottomMargin = Design.dp(ctx, 24);
        root.addView(undoBar, ulp);
        undoBar.setOnClickListener(v -> {
            if (undoAction != null) undoAction.run();
            hideUndo();
        });
    }

    public void showCalendar() { calendarMode = true; refresh(); }
    public void showTodos() { calendarMode = false; refresh(); }

    public void refresh() {
        content.removeAllViews();
        rowIndex = 0;
        header();
        if (calendarMode) calendarSection(); else todoSection();
    }

    // ---------- 头部：标题 + 待办/日历切换 + 新建 ----------
    private void header() {
        LinearLayout top = new LinearLayout(ctx);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = Design.title(ctx, p, "待办与提醒");
        title.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        Button add = Design.primaryButton(ctx, p, "＋ 新建");
        add.setContentDescription("新建提醒或日程");
        add.setOnClickListener(v -> actions.onNew(calYear, calMonth, calSelDay));
        top.addView(title); top.addView(add);
        content.addView(top);

        LinearLayout seg = new LinearLayout(ctx);
        seg.setBackground(Design.rounded(p.surface2, Design.RADIUS_PILL, ctx));
        seg.setPadding(Design.dp(ctx, 4), Design.dp(ctx, 4), Design.dp(ctx, 4), Design.dp(ctx, 4));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-1, -2);
        slp.topMargin = Design.dp(ctx, Design.GAP_M); slp.bottomMargin = Design.dp(ctx, Design.GAP_M);
        seg.setLayoutParams(slp);
        seg.addView(segBtn("待办", !calendarMode, () -> { calendarMode = false; refresh(); }));
        seg.addView(segBtn("日历", calendarMode, () -> { calendarMode = true; refresh(); }));
        content.addView(seg);
    }
    private TextView segBtn(String s, boolean sel, Runnable r) {
        TextView tv = Design.text(ctx, p, s, 15, sel ? p.onBrand : p.text2, sel);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(0, Design.dp(ctx, 10), 0, Design.dp(ctx, 10));
        tv.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        if (sel) tv.setBackground(Design.rounded(p.brand, Design.RADIUS_PILL, ctx));
        tv.setContentDescription(s + (sel ? "（当前）" : ""));
        tv.setOnClickListener(v -> r.run());
        return tv;
    }

    // ---------- 待办分组 ----------
    private static final class Item {
        long id, triggerAt, entryId; String title, note, entryTitle;
        int repeat, priority; boolean remind, done;
    }
    private List<Item> query(String where, String order, int limit) {
        List<Item> out = new ArrayList<>();
        Cursor c = db.rawQuery(
            "SELECT r.id,r.title,r.note,r.trigger_at,r.repeat_type,r.remind,r.done,r.entry_id,"
            + "COALESCE(r.priority,1),e.title FROM reminders r LEFT JOIN entries e ON e.id=r.entry_id "
            + where + " ORDER BY " + order + (limit > 0 ? " LIMIT " + limit : ""), null);
        while (c.moveToNext()) {
            Item it = new Item();
            it.id = c.getLong(0); it.title = c.getString(1); it.note = c.getString(2);
            it.triggerAt = c.getLong(3); it.repeat = c.getInt(4);
            it.remind = c.getInt(5) == 1; it.done = c.getInt(6) == 1;
            it.entryId = c.getLong(7); it.priority = c.getInt(8); it.entryTitle = c.getString(9);
            out.add(it);
        }
        c.close();
        return out;
    }

    private void todoSection() {
        long now = System.currentTimeMillis();
        long ds = TodoLogic.startOfDay(now);
        Calendar e = Calendar.getInstance(); e.setTimeInMillis(ds); e.add(Calendar.DAY_OF_MONTH, 1);
        long de = e.getTimeInMillis();
        List<Item> all = query("", "r.done ASC, r.trigger_at ASC, r.priority DESC", 0);
        String[] names = {"逾期", "今日待办", "即将到期", "已完成"};
        int[] colors = {p.error, p.brand, p.text2, p.text2};
        boolean any = false;
        for (int g = 0; g < 4; g++) {
            List<Item> group = new ArrayList<>();
            for (Item it : all) if (TodoLogic.groupOf(it.triggerAt, it.done, ds, de) == g) group.add(it);
            if (group.isEmpty()) continue;
            any = true;
            if (g == 3 && group.size() > 50) group = group.subList(0, 50);
            sectionHead(names[g] + " · " + group.size(), colors[g]);
            for (Item it : group) content.addView(row(it, now));
        }
        if (!any) {
            content.addView(Design.emptyState(ctx, p,
                    "还没有待办。说一句、记一条，或点新建加提醒。",
                    "＋ 新建提醒", () -> actions.onNew(calYear, calMonth, calSelDay)));
        }
        entryTodosSection();
        if (any) { // 空状态没有可滑的条目，手势提示不显示
            TextView hint = Design.caption(ctx, p, "右滑完成 · 左滑删除 · 长按更多操作 · 点条目编辑");
            hint.setGravity(Gravity.CENTER);
            hint.setPadding(0, Design.dp(ctx, Design.GAP_L), 0, 0);
            content.addView(hint);
        }
    }

    /** 条目待办（edited_notes kind=todos）打通：逐行可转关联提醒，已转不重复。 */
    private void entryTodosSection() {
        Cursor c;
        try {
            c = db.rawQuery("SELECT n.entry_id,e.title,n.content FROM edited_notes n "
                    + "JOIN entries e ON e.id=n.entry_id WHERE n.kind='todos' AND TRIM(n.content)<>'' "
                    + "ORDER BY n.updated DESC LIMIT 20", null);
        } catch (Exception ex) { return; } // 旧库无表时静默（迁移后有）
        List<View> rows = new ArrayList<>();
        while (c.moveToNext()) {
            long entryId = c.getLong(0); String eTitle = c.getString(1), body = c.getString(2);
            if (body == null) continue;
            for (String raw : body.split("\n")) {
                String line = raw.trim().replaceFirst("^[-•·\\d.、\\s]+", "").trim();
                if (line.isEmpty()) continue;
                boolean linked = false;
                Cursor lc = db.rawQuery("SELECT COUNT(*) FROM reminders WHERE entry_id=? AND title=? AND done=0",
                        new String[]{String.valueOf(entryId), line});
                if (lc.moveToFirst()) linked = lc.getLong(0) > 0;
                lc.close();
                rows.add(entryTodoRow(entryId, eTitle, line, linked));
                if (rows.size() >= 30) break;
            }
            if (rows.size() >= 30) break;
        }
        c.close();
        if (rows.isEmpty()) return;
        sectionHead("来自记忆的待办", p.text2);
        TextView sub = Design.caption(ctx, p, "点一行，把它变成到点响铃的提醒（自动关联来源记忆）");
        sub.setPadding(0, 0, 0, Design.dp(ctx, Design.GAP_S));
        content.addView(sub);
        for (View v : rows) content.addView(v);
    }
    private View entryTodoRow(long entryId, String eTitle, String line, boolean linked) {
        LinearLayout row = new LinearLayout(ctx);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Design.dp(ctx, 12), 0, Design.dp(ctx, 12));
        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        col.addView(Design.body(ctx, p, line));
        col.addView(Design.caption(ctx, p, "来源：" + (eTitle == null ? "未命名记忆" : eTitle)));
        row.addView(col);
        TextView act = Design.text(ctx, p, linked ? "已设提醒" : "设提醒", 14,
                linked ? p.text2 : p.brand, !linked);
        act.setPadding(Design.dp(ctx, 12), Design.dp(ctx, 8), 0, Design.dp(ctx, 8));
        row.addView(act);
        row.setContentDescription(line + (linked ? "，已设提醒" : "，点按设提醒"));
        if (!linked) {
            Design.pressable(row, p);
            row.setOnClickListener(v -> actions.onTodoLine(entryId, line));
        }
        LinearLayout wrap = new LinearLayout(ctx);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.addView(row); wrap.addView(Design.divider(ctx, p));
        Design.cardIn(wrap, rowIndex++);
        return wrap;
    }

    // ---------- 日历视图（保留原月视图能力） ----------
    private GradientDrawable oval(int fill) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(fill);
        return g;
    }

    private void calendarSection() {
        LinearLayout head = new LinearLayout(ctx);
        head.setGravity(Gravity.CENTER_VERTICAL);
        Button prev = Design.chipButton(ctx, p, "◀", false);
        Button next = Design.chipButton(ctx, p, "▶", false);
        Button today = Design.chipButton(ctx, p, "今天", false);
        for (Button b : new Button[]{prev, next}) {
            b.setPadding(Design.dp(ctx, 10), Design.dp(ctx, 6), Design.dp(ctx, 10), Design.dp(ctx, 6));
        }
        prev.setContentDescription("上个月"); next.setContentDescription("下个月");
        TextView t = Design.text(ctx, p, calYear + " 年 " + (calMonth + 1) + " 月", 17, p.text, true);
        t.setGravity(Gravity.CENTER);
        t.setSingleLine(true);
        t.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        prev.setOnClickListener(v -> { if (--calMonth < 0) { calMonth = 11; calYear--; } refresh(); });
        next.setOnClickListener(v -> { if (++calMonth > 11) { calMonth = 0; calYear++; } refresh(); });
        today.setOnClickListener(v -> { Calendar c = Calendar.getInstance();
            calYear = c.get(Calendar.YEAR); calMonth = c.get(Calendar.MONTH);
            calSelDay = c.get(Calendar.DAY_OF_MONTH); refresh(); });
        head.addView(prev); head.addView(t); head.addView(next); head.addView(today);
        content.addView(head);

        long mStart = dayMs(calYear, calMonth, 1);
        long mEnd = calMonth == 11 ? dayMs(calYear + 1, 0, 1) : dayMs(calYear, calMonth + 1, 1);
        Map<Integer, Integer> marks = new HashMap<>();
        Cursor mc = db.rawQuery("SELECT trigger_at FROM reminders WHERE done=0 AND trigger_at>=? AND trigger_at<?",
                new String[]{String.valueOf(mStart), String.valueOf(mEnd)});
        while (mc.moveToNext()) {
            Calendar c = Calendar.getInstance(); c.setTimeInMillis(mc.getLong(0));
            int d = c.get(Calendar.DAY_OF_MONTH);
            marks.put(d, marks.containsKey(d) ? marks.get(d) + 1 : 1);
        }
        mc.close();

        LinearLayout week = new LinearLayout(ctx);
        for (String w : new String[]{"日","一","二","三","四","五","六"}) {
            TextView tv = Design.caption(ctx, p, w);
            tv.setGravity(Gravity.CENTER);
            tv.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
            week.addView(tv);
        }
        week.setPadding(0, Design.dp(ctx, Design.GAP_S), 0, Design.dp(ctx, 4));
        content.addView(week);

        Calendar first = Calendar.getInstance(); first.clear(); first.set(calYear, calMonth, 1);
        int lead = first.get(Calendar.DAY_OF_WEEK) - 1;
        int days = first.getActualMaximum(Calendar.DAY_OF_MONTH);
        Calendar todayC = Calendar.getInstance();
        LinearLayout row = null;
        for (int i = 0; i < lead + days; i++) {
            if (i % 7 == 0) { row = new LinearLayout(ctx); content.addView(row); }
            LinearLayout cell = new LinearLayout(ctx);
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.setGravity(Gravity.CENTER);
            cell.setLayoutParams(new LinearLayout.LayoutParams(0, Design.dp(ctx, 44), 1));
            if (i >= lead) {
                int d = i - lead + 1;
                boolean isToday = todayC.get(Calendar.YEAR) == calYear
                        && todayC.get(Calendar.MONTH) == calMonth
                        && todayC.get(Calendar.DAY_OF_MONTH) == d;
                boolean sel = d == calSelDay;
                // 选中/今天高亮是居中圆形，不再整格宽矩形
                LinearLayout disc = new LinearLayout(ctx);
                disc.setOrientation(LinearLayout.VERTICAL);
                disc.setGravity(Gravity.CENTER);
                disc.setLayoutParams(new LinearLayout.LayoutParams(
                        Design.dp(ctx, 40), Design.dp(ctx, 40)));
                if (sel) disc.setBackground(oval(p.brand));
                else if (isToday) disc.setBackground(oval(p.brandSoft));
                TextView num = Design.text(ctx, p, String.valueOf(d), 16,
                        sel ? p.onBrand : p.text, isToday || sel);
                num.setGravity(Gravity.CENTER);
                disc.addView(num);
                int n = marks.containsKey(d) ? marks.get(d) : 0;
                TextView dot = Design.text(ctx, p, n > 0 ? "●" + (n > 1 ? n : "") : " ", 10,
                        sel ? p.onBrand : p.brand, false);
                dot.setGravity(Gravity.CENTER);
                disc.addView(dot);
                cell.addView(disc);
                cell.setContentDescription((calMonth + 1) + "月" + d + "日"
                        + (isToday ? "，今天" : "") + (n > 0 ? "，" + n + " 条安排" : ""));
                final int fd = d;
                cell.setOnClickListener(v -> { calSelDay = fd; refresh(); });
            }
            row.addView(cell);
        }

        long ds = dayMs(calYear, calMonth, calSelDay);
        Calendar e = Calendar.getInstance(); e.setTimeInMillis(ds); e.add(Calendar.DAY_OF_MONTH, 1);
        sectionHead((calMonth + 1) + "月" + calSelDay + "日", p.text);
        List<Item> day = new ArrayList<>();
        for (Item it : query("", "r.trigger_at ASC, r.priority DESC", 0))
            if (it.triggerAt >= ds && it.triggerAt < e.getTimeInMillis()) day.add(it);
        if (day.isEmpty()) {
            content.addView(Design.emptyState(ctx, p, "这天没有安排", "＋ 加一个",
                    () -> actions.onNew(calYear, calMonth, calSelDay)));
        } else {
            long now = System.currentTimeMillis();
            for (Item it : day) content.addView(row(it, now));
        }
    }
    private long dayMs(int y, int m, int d) {
        Calendar c = Calendar.getInstance(); c.clear(); c.set(y, m, d);
        return c.getTimeInMillis();
    }

    private void sectionHead(String s, int color) {
        TextView tv = Design.text(ctx, p, s, 15, color, true);
        tv.setPadding(0, Design.dp(ctx, Design.GAP_L), 0, Design.dp(ctx, Design.GAP_S));
        content.addView(tv);
    }

    // ---------- 提醒行：滑动完成/删除、点击编辑、长按菜单、完成动画 ----------
    private View row(final Item it, long now) {
        FrameLayout wrap = new FrameLayout(ctx);
        // 滑动底色层：右滑完成（品牌绿）/ 左滑删除（错误红），文案随方向显隐
        TextView under = Design.text(ctx, p, "", 14, p.onBrand, true);
        under.setGravity(Gravity.CENTER_VERTICAL);
        under.setPadding(Design.dp(ctx, 20), 0, Design.dp(ctx, 20), 0);
        wrap.addView(under, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout row = new LinearLayout(ctx);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackgroundColor(p.bg);
        row.setPadding(0, Design.dp(ctx, 14), 0, Design.dp(ctx, 14));

        // 完成圆圈
        TextView circle = Design.text(ctx, p, it.done ? "✓" : "", 15, p.onBrand, true);
        circle.setGravity(Gravity.CENTER);
        GradientDrawable cg = new GradientDrawable();
        cg.setShape(GradientDrawable.OVAL);
        if (it.done) cg.setColor(p.brand);
        else { cg.setColor(p.bg); cg.setStroke(Math.max(2, Design.dp(ctx, 2)),
                it.priority == Reminders.PRI_HIGH ? p.error : p.text2); }
        circle.setBackground(cg);
        int cs = Design.dp(ctx, 26);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(cs, cs);
        clp.rightMargin = Design.dp(ctx, 14);
        circle.setLayoutParams(clp);
        circle.setContentDescription(it.done ? "已完成，点按恢复" : "点按标记完成");
        circle.setOnClickListener(v -> toggleDone(it, wrap, circle));
        row.addView(circle);

        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        TextView title = Design.body(ctx, p, it.title == null ? "" : it.title);
        if (it.done) {
            title.setTextColor(p.text2);
            title.setPaintFlags(title.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
        }
        col.addView(title);
        StringBuilder meta = new StringBuilder();
        meta.append(it.remind ? "⏰ " : "📌 ").append(TodoLogic.whenLabel(it.triggerAt, now));
        if (it.repeat != 0) meta.append(" · ").append(Reminders.repeatName(it.repeat));
        if (!it.remind) meta.append(" · 日程不响铃");
        if (it.entryId > 0) meta.append(" · 来源：").append(it.entryTitle == null ? "记忆" : it.entryTitle);
        if (it.note != null && !it.note.isEmpty()) meta.append("\n").append(it.note);
        TextView metaTv = Design.caption(ctx, p, meta.toString());
        if (!it.done && it.triggerAt < TodoLogic.startOfDay(now)) metaTv.setTextColor(p.error);
        col.addView(metaTv);
        row.addView(col);

        if (it.priority == Reminders.PRI_HIGH) row.addView(priChip("高", p.error));
        else if (it.priority == Reminders.PRI_LOW) row.addView(priChip("低", p.text2));

        wrap.addView(row, new FrameLayout.LayoutParams(-1, -2));
        View div = Design.divider(ctx, p);
        FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(-1, Math.max(1, Design.dp(ctx, 1) / 2));
        dlp.gravity = Gravity.BOTTOM;
        dlp.leftMargin = Design.dp(ctx, 40);
        wrap.addView(div, dlp);

        row.setContentDescription((it.done ? "已完成：" : "") + it.title + "，" + TodoLogic.whenLabel(it.triggerAt, now));
        row.setOnClickListener(v -> actions.onEdit(it.id));
        row.setOnLongClickListener(v -> { menu(it); return true; });
        attachSwipe(wrap, row, under, it);
        Design.cardIn(wrap, rowIndex++);
        return wrap;
    }
    private TextView priChip(String s, int color) {
        TextView tv = Design.text(ctx, p, s, 12, color, true);
        GradientDrawable g = Design.rounded(p.surface2, Design.RADIUS_PILL, ctx);
        tv.setBackground(g);
        tv.setPadding(Design.dp(ctx, 10), Design.dp(ctx, 4), Design.dp(ctx, 10), Design.dp(ctx, 4));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.leftMargin = Design.dp(ctx, Design.GAP_S);
        tv.setLayoutParams(lp);
        tv.setContentDescription("优先级" + s);
        return tv;
    }

    private void attachSwipe(final FrameLayout wrap, final View row, final TextView under, final Item it) {
        final int slop = ViewConfiguration.get(ctx).getScaledTouchSlop();
        final float[] start = new float[2];
        final boolean[] dragging = {false};
        row.setOnTouchListener((v, ev) -> {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    start[0] = ev.getX(); start[1] = ev.getY(); dragging[0] = false;
                    return false;
                case MotionEvent.ACTION_MOVE: {
                    float dx = ev.getX() - start[0], dy = ev.getY() - start[1];
                    if (!dragging[0] && Math.abs(dx) > slop && Math.abs(dx) > Math.abs(dy) * 1.5f) {
                        dragging[0] = true;
                        v.getParent().requestDisallowInterceptTouchEvent(true);
                    }
                    if (dragging[0]) {
                        float max = Design.dp(ctx, 120);
                        float tx = Math.max(-max, Math.min(max, dx));
                        row.setTranslationX(tx);
                        if (tx > 0) {
                            under.setText(it.done ? "恢复" : "✓ 完成");
                            under.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
                            under.setBackgroundColor(p.brand);
                        } else if (tx < 0) {
                            under.setText("删除");
                            under.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
                            under.setBackgroundColor(p.error);
                        }
                        return true;
                    }
                    return false;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    if (!dragging[0]) return false;
                    float tx = row.getTranslationX();
                    float threshold = Design.dp(ctx, 72);
                    if (tx > threshold) {
                        Design.slideOut(row, 1, () -> toggleDone(it, wrap, null));
                    } else if (tx < -threshold) {
                        row.animate().translationX(0).setDuration(Design.dur(ctx, Design.DUR_MICRO)).start();
                        confirmDelete(it);
                    } else {
                        row.animate().translationX(0).setDuration(Design.dur(ctx, Design.DUR_MICRO)).start();
                    }
                    dragging[0] = false;
                    return true;
                }
            }
            return false;
        });
    }

    private void toggleDone(final Item it, final View wrap, final View circle) {
        boolean toDone = !it.done;
        ContentValues cv = new ContentValues();
        cv.put("done", toDone ? 1 : 0);
        cv.put("updated", System.currentTimeMillis());
        db.update("reminders", cv, "id=?", new String[]{String.valueOf(it.id)});
        if (toDone) Reminders.cancel(ctx, it.id);
        else reschedule(it.id);
        actions.onChanged();
        Runnable finish = () -> {
            refresh();
            showUndo(toDone ? "已完成 · 点此撤销" : "已恢复 · 点此撤销", () -> {
                ContentValues back = new ContentValues();
                back.put("done", toDone ? 0 : 1);
                back.put("updated", System.currentTimeMillis());
                db.update("reminders", back, "id=?", new String[]{String.valueOf(it.id)});
                if (toDone) reschedule(it.id); else Reminders.cancel(ctx, it.id);
                actions.onChanged();
                refresh();
            });
        };
        if (circle != null) { // 完成动画：圆圈弹跳 + 行淡出
            Design.completePop(circle, null);
            Design.fadeOut(wrap, finish);
        } else finish.run();
    }

    private void reschedule(long id) {
        Cursor c = db.rawQuery("SELECT trigger_at,repeat_type,remind,done FROM reminders WHERE id=?",
                new String[]{String.valueOf(id)});
        if (c.moveToFirst()) {
            long t = Reminders.nextTrigger(c.getLong(0), c.getInt(1));
            if (t != c.getLong(0)) {
                ContentValues cv = new ContentValues(); cv.put("trigger_at", t);
                db.update("reminders", cv, "id=?", new String[]{String.valueOf(id)});
            }
            Reminders.schedule(ctx, id, t, c.getInt(2) == 1, c.getInt(3) == 1);
        }
        c.close();
    }

    private void snooze(Item it) {
        long t = System.currentTimeMillis() + 10 * 60000L;
        ContentValues cv = new ContentValues();
        cv.put("trigger_at", t); cv.put("done", 0); cv.put("remind", 1);
        cv.put("updated", System.currentTimeMillis());
        db.update("reminders", cv, "id=?", new String[]{String.valueOf(it.id)});
        Reminders.cancel(ctx, it.id);
        Reminders.schedule(ctx, it.id, t, true, false);
        actions.toast("已延后到 " + Reminders.fmt(t));
        actions.onChanged();
        refresh();
    }

    private void confirmDelete(final Item it) {
        new AlertDialog.Builder(ctx).setTitle("删除这条" + (it.remind ? "提醒" : "日程") + "？")
                .setMessage(it.title == null ? "" : it.title)
                .setPositiveButton("删除", (d, w) -> {
                    // 先留快照，撤销可完整恢复（含闹钟重排）
                    final ContentValues snap = new ContentValues();
                    snap.put("title", it.title); snap.put("note", it.note);
                    snap.put("trigger_at", it.triggerAt); snap.put("repeat_type", it.repeat);
                    snap.put("remind", it.remind ? 1 : 0); snap.put("done", it.done ? 1 : 0);
                    snap.put("entry_id", it.entryId); snap.put("priority", it.priority);
                    snap.put("created", System.currentTimeMillis());
                    snap.put("updated", System.currentTimeMillis());
                    Reminders.cancel(ctx, it.id);
                    db.delete("reminders", "id=?", new String[]{String.valueOf(it.id)});
                    actions.onChanged();
                    refresh();
                    showUndo("已删除 · 点此撤销", () -> {
                        long nid = db.insert("reminders", null, snap);
                        if (nid > 0) reschedule(nid);
                        actions.onChanged();
                        refresh();
                    });
                })
                .setNegativeButton("取消", null).show();
    }

    private void menu(final Item it) {
        List<String> items = new ArrayList<>();
        items.add("编辑（时间/优先级/重复）");
        items.add(it.done ? "恢复为待办" : "标记完成");
        items.add("延后10分钟");
        if (it.entryId > 0) items.add("看来源记忆");
        items.add("删除");
        new AlertDialog.Builder(ctx).setTitle(it.title)
                .setItems(items.toArray(new String[0]), (d, w) -> {
                    String pick = items.get(w);
                    if (pick.startsWith("编辑")) actions.onEdit(it.id);
                    else if (pick.equals("标记完成") || pick.equals("恢复为待办")) toggleDone(it, root, null);
                    else if (pick.equals("延后10分钟")) snooze(it);
                    else if (pick.equals("看来源记忆")) actions.onOpenEntry(it.entryId);
                    else confirmDelete(it);
                }).show();
    }

    private void showUndo(String text, Runnable action) {
        undoAction = action;
        undoBar.setText(text);
        undoBar.setVisibility(View.VISIBLE);
        undoBar.setAlpha(0f);
        undoBar.setTranslationY(Design.dp(ctx, 16));
        undoBar.animate().alpha(1f).translationY(0).setDuration(Design.dur(ctx, Design.DUR_MICRO)).start();
        ui.removeCallbacksAndMessages("undo");
        ui.postAtTime(this::hideUndo, "undo", android.os.SystemClock.uptimeMillis() + 4500);
    }
    private void hideUndo() {
        undoAction = null;
        Design.fadeOut(undoBar, () -> undoBar.setVisibility(View.GONE));
    }
}
