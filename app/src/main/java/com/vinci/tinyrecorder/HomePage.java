package com.vinci.tinyrecorder;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

/**
 * 「记得」首页（模块1，按设计调研返工）。
 * Day One 式分层：顶部青绿品牌带（问候+「记得」）+ 白色大圆角 sheet 承载内容，
 * 搜索条压在交界处。砍概览三格，换待提醒横条 + 今日回顾一条旧记忆。
 * 最近记忆为时间线行：左日期列、右标题+两行摘录+灰字元数据，细分割线，无卡片阴影。
 * 青绿为唯一强调色（录音按钮/选中态），其余灰阶。数据全部真实查询。
 */
public final class HomePage {
    public interface Actions {
        void onRecord();
        void onSearch();
        void onOpenEntry(long id);
        void onOpenReminders();
        void onSettings();
        void onTodaySummary();  // 模块7 首页 AI 入口（本地规则）
        void onTodoExtract();
        boolean isRecording();
        String recordingLabel();
        String categoryName(long id);
    }

    private final Context ctx;
    private final Design.Palette p;
    private final SQLiteDatabase db;
    private final Actions actions;
    private final LinearLayout content;
    public final ScrollView root;

    public HomePage(Context ctx, SQLiteDatabase db, Actions actions) {
        this.ctx = ctx;
        this.p = Design.palette(ctx);
        this.db = db;
        this.actions = actions;
        root = new ScrollView(ctx);
        root.setBackgroundColor(p.sheet); // sheet 以下同色，不露品牌带横条
        root.setFillViewport(true);
        content = new LinearLayout(ctx);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setClipChildren(false); // 搜索条负边距探入品牌带不被裁切
        root.setClipChildren(false);
        root.addView(content);
    }

    public void refresh() {
        content.removeAllViews();
        content.addView(brandBand());
        LinearLayout sheet = new LinearLayout(ctx);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setBackground(Design.sheetBg(ctx, p));
        sheet.setClipChildren(false);
        int pad = Design.dp(ctx, Design.PAGE_PAD);
        sheet.setPadding(pad, 0, pad, Design.dp(ctx, Design.GAP_L));
        // 搜索条压交界：负上边距探入品牌带
        View search = searchEntry();
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-1, -2);
        slp.topMargin = -Design.dp(ctx, 24);
        search.setLayoutParams(slp);
        sheet.addView(search);
        int idx = 0;
        sheet.addView(spacer(Design.GAP_M));
        View rec = recordButton(); sheet.addView(rec); Design.cardIn(rec, idx++);
        View strip = reminderStrip();
        if (strip != null) { sheet.addView(spacer(Design.GAP_M)); sheet.addView(strip); Design.cardIn(strip, idx++); }
        sheet.addView(spacer(Design.GAP_L));
        View ai = aiBlock(); sheet.addView(ai); Design.cardIn(ai, idx++);
        sheet.addView(spacer(Design.GAP_L));
        View review = reviewBlock(); sheet.addView(review); Design.cardIn(review, idx++);
        sheet.addView(spacer(Design.GAP_L));
        sheet.addView(Design.title(ctx, p, "最近记忆"));
        idx = recentTimeline(sheet, idx);
        content.addView(sheet);
    }

    private View spacer(int dpv) {
        View v = new View(ctx);
        v.setLayoutParams(new LinearLayout.LayoutParams(-1, Design.dp(ctx, dpv)));
        return v;
    }

    private View brandBand() {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(p.band);
        int pad = Design.dp(ctx, Design.PAGE_PAD);
        box.setPadding(pad, Design.dp(ctx, Design.GAP_L), pad, Design.dp(ctx, 40));
        Calendar now = Calendar.getInstance();
        int h = now.get(Calendar.HOUR_OF_DAY);
        String greet = h < 6 ? "夜深了" : h < 12 ? "早上好" : h < 14 ? "中午好" : h < 19 ? "下午好" : "晚上好";
        String date = new SimpleDateFormat("M月d日 EEEE", Locale.CHINA).format(now.getTime());
        LinearLayout topRow = new LinearLayout(ctx);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView d = Design.text(ctx, p, date + " · " + greet, 12, p.onBand, false);
        d.setAlpha(0.85f);
        d.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        topRow.addView(d);
        TextView gear = Design.text(ctx, p, "⚙ 设置", 14, p.onBand, true);
        gear.setContentDescription("打开设置");
        gear.setPadding(Design.dp(ctx, 12), Design.dp(ctx, 6), Design.dp(ctx, 12), Design.dp(ctx, 6));
        Design.pressable(gear, p);
        gear.setOnClickListener(v -> actions.onSettings());
        topRow.addView(gear);
        box.addView(topRow);
        TextView brand = Design.text(ctx, p, "记得", 28, p.onBand, true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.topMargin = Design.dp(ctx, 4);
        brand.setLayoutParams(lp);
        box.addView(brand);
        TextView sub = Design.text(ctx, p, "你学过的、知道的、关于你的一切，都在这里。", 14, p.onBand, false);
        sub.setAlpha(0.85f);
        box.addView(sub);
        return box;
    }

    private View searchEntry() {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setBackground(Design.rounded(p.surface, Design.RADIUS_INPUT, ctx));
        box.setElevation(Design.dp(ctx, 2));
        int pad = Design.dp(ctx, Design.GAP_M);
        box.setPadding(pad, Design.dp(ctx, 14), pad, Design.dp(ctx, 14));
        box.addView(Design.text(ctx, p, "⌕", 18, p.text2, false));
        box.addView(Design.text(ctx, p, "  搜记忆、标签、分类…", 16, p.text2, false));
        box.setContentDescription("搜索记忆");
        Design.pressable(box, p);
        box.setOnClickListener(v -> actions.onSearch());
        return box;
    }

    private View recordButton() {
        boolean recording = actions.isRecording();
        Button btn = Design.primaryButton(ctx, p, recording ? "● " + actions.recordingLabel() : "● 开始录音");
        btn.setLayoutParams(new LinearLayout.LayoutParams(-1, Design.dp(ctx, 56)));
        btn.setContentDescription(recording ? "查看录音" : "开始录音");
        btn.setOnClickListener(v -> actions.onRecord());
        return btn;
    }

    /** 待提醒横条：有才显示，一行灰字+数量，点进日历全部待提醒。 */
    private View reminderStrip() {
        long n = 0; String next = null;
        try {
            Cursor c = db.rawQuery("SELECT COUNT(*) FROM reminders WHERE done=0 AND remind=1", null);
            if (c.moveToFirst()) n = c.getLong(0);
            c.close();
            if (n > 0) {
                Cursor c2 = db.rawQuery(
                        "SELECT title,trigger_at FROM reminders WHERE done=0 AND remind=1 ORDER BY trigger_at LIMIT 1", null);
                if (c2.moveToFirst()) next = c2.getString(0) + " · "
                        + new SimpleDateFormat("M月d日 HH:mm", Locale.CHINA).format(new Date(c2.getLong(1)));
                c2.close();
            }
        } catch (Exception ignored) { return null; }
        if (n == 0) return null;
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(Design.rounded(p.surface2, Design.RADIUS_INPUT, ctx));
        int pad = Design.dp(ctx, Design.GAP_M);
        row.setPadding(pad, Design.dp(ctx, 12), pad, Design.dp(ctx, 12));
        TextView t = Design.text(ctx, p, "⏰ ", 14, p.text, false);
        TextView num = Design.text(ctx, p, "0", 14, p.text, true);
        Design.countUp(num, n); // 数字变化动效（减少动态时直接落值）
        TextView tail = Design.text(ctx, p, " 条待提醒" + (next == null ? "" : " · 最近：" + next), 14, p.text, false);
        tail.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        tail.setMaxLines(1);
        row.addView(t); row.addView(num); row.addView(tail);
        row.addView(Design.text(ctx, p, "›", 16, p.text2, false));
        row.setContentDescription("查看待提醒");
        Design.pressable(row, p);
        row.setOnClickListener(v -> actions.onOpenReminders());
        return row;
    }

    /** AI 入口（模块7，本地规则整理，如实标注）：今日总结 + 待办提取。 */
    private View aiBlock() {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.addView(Design.caption(ctx, p, "本地整理（无云、无大模型）"));
        long todayStart = TodoLogic.startOfDay(System.currentTimeMillis());
        long todayNew = 0;
        try {
            Cursor c = db.rawQuery("SELECT COUNT(*) FROM entries WHERE created>=?",
                    new String[]{String.valueOf(todayStart)});
            if (c.moveToFirst()) todayNew = c.getLong(0);
            c.close();
        } catch (Exception ignored) {}
        TextView t = Design.text(ctx, p,
                todayNew > 0 ? "今天新增 " + todayNew + " 条记忆，可生成今日总结"
                             : "今天还没有新增记忆，记一条再来总结", 15, p.text, false);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(-1, -2);
        tlp.topMargin = Design.dp(ctx, Design.GAP_S);
        t.setLayoutParams(tlp);
        box.addView(t);
        LinearLayout btns = new LinearLayout(ctx);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setPadding(0, Design.dp(ctx, Design.GAP_M), 0, 0);
        Button sum = Design.ghostButton(ctx, p, "今日总结");
        sum.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        sum.setContentDescription("生成今日总结（本地规则）");
        sum.setOnClickListener(v -> actions.onTodaySummary());
        btns.addView(sum);
        Button todo = Design.ghostButton(ctx, p, "待办提取");
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, -2, 1);
        blp.leftMargin = Design.dp(ctx, Design.GAP_S);
        todo.setLayoutParams(blp);
        todo.setContentDescription("从最近记忆提取待办（本地规则）");
        todo.setOnClickListener(v -> actions.onTodoExtract());
        btns.addView(todo);
        box.addView(btns);
        return box;
    }

    /** 今日回顾：同日往年优先，否则随机一条 7 天前的旧记忆；无旧记忆时空状态。 */
    private View reviewBlock() {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.addView(Design.caption(ctx, p, "今日回顾"));
        long now = System.currentTimeMillis();
        Cursor c = db.rawQuery(
                "SELECT id,title,body,created FROM entries WHERE created<? AND strftime('%m-%d',created/1000,'unixepoch','localtime')=strftime('%m-%d','now','localtime') ORDER BY created DESC LIMIT 1",
                new String[]{String.valueOf(now - 86400000L)});
        if (!c.moveToFirst()) {
            c.close();
            c = db.rawQuery("SELECT id,title,body,created FROM entries WHERE created<? ORDER BY RANDOM() LIMIT 1",
                    new String[]{String.valueOf(now - 7 * 86400000L)});
            if (!c.moveToFirst()) {
                c.close();
                TextView empty = Design.text(ctx, p, "还没有旧记忆可回顾。记满一周后，这里会把过去的你带回来。", 14, p.text2, false);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                lp.topMargin = Design.dp(ctx, Design.GAP_S);
                empty.setLayoutParams(lp);
                box.addView(empty);
                return box;
            }
        }
        final long id = c.getLong(0);
        String title = c.getString(1);
        String body = excerpt(c.getString(2));
        long created = c.getLong(3);
        c.close();
        long days = Math.max(1, (now - created) / 86400000L);
        String when = days >= 360 ? (days / 365) + " 年前的今天" : days + " 天前";
        TextView t = Design.text(ctx, p, title == null || title.isEmpty() ? "无题" : title, 16, p.text, true);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(-1, -2);
        tlp.topMargin = Design.dp(ctx, Design.GAP_S);
        t.setLayoutParams(tlp);
        box.addView(t);
        if (!body.isEmpty()) {
            TextView b = Design.text(ctx, p, body, 14, p.text2, false);
            b.setMaxLines(2);
            b.setLineSpacing(0, 1.5f);
            box.addView(b);
        }
        box.addView(Design.caption(ctx, p, when + " · "
                + new SimpleDateFormat("yyyy年M月d日", Locale.CHINA).format(new Date(created))));
        box.setContentDescription("今日回顾，点开详情");
        Design.pressable(box, p);
        box.setOnClickListener(v -> actions.onOpenEntry(id));
        return box;
    }

    private String excerpt(String body) {
        if (body == null) return "";
        String s = body.replace("\n", " ").trim();
        return s.length() > 90 ? s.substring(0, 90) + "…" : s;
    }

    /** 最近记忆时间线：今天/昨天/更早分组，左日期列+右标题/摘录/灰字元数据。 */
    private int recentTimeline(LinearLayout sheet, int idx) {
        Cursor c = db.rawQuery(
                "SELECT id,title,body,tags,created,IFNULL(category_id,0),audio FROM entries ORDER BY updated DESC LIMIT 12",
                null);
        int n = 0;
        String lastGroup = null;
        Calendar today = Calendar.getInstance();
        today.set(Calendar.HOUR_OF_DAY, 0); today.set(Calendar.MINUTE, 0);
        today.set(Calendar.SECOND, 0); today.set(Calendar.MILLISECOND, 0);
        long todayStart = today.getTimeInMillis();
        SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm", Locale.US);
        SimpleDateFormat weekFmt = new SimpleDateFormat("EEE", Locale.CHINA);
        while (c.moveToNext()) {
            n++;
            final long id = c.getLong(0);
            String title = c.getString(1);
            String body = excerpt(c.getString(2));
            String tags = c.getString(3) == null ? "" : c.getString(3).trim();
            long created = c.getLong(4);
            String cat = actions.categoryName(c.getLong(5));
            boolean fromAudio = c.getString(6) != null && !c.getString(6).isEmpty();

            String group = created >= todayStart ? "今天" : created >= todayStart - 86400000L ? "昨天" : "更早";
            if (!group.equals(lastGroup)) {
                lastGroup = group;
                TextView g = Design.caption(ctx, p, group);
                LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(-1, -2);
                glp.topMargin = Design.dp(ctx, Design.GAP_M);
                glp.bottomMargin = Design.dp(ctx, Design.GAP_S);
                g.setLayoutParams(glp);
                sheet.addView(g);
            } else {
                View div = Design.divider(ctx, p);
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-1, Math.max(1, Design.dp(ctx, 1) / 2));
                dlp.leftMargin = Design.dp(ctx, 56);
                div.setLayoutParams(dlp);
                sheet.addView(div);
            }

            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(0, Design.dp(ctx, 12), 0, Design.dp(ctx, 12));

            LinearLayout dateCol = new LinearLayout(ctx);
            dateCol.setOrientation(LinearLayout.VERTICAL);
            dateCol.setGravity(Gravity.CENTER_HORIZONTAL);
            dateCol.setLayoutParams(new LinearLayout.LayoutParams(Design.dp(ctx, 48), -2));
            Calendar cal = Calendar.getInstance();
            cal.setTimeInMillis(created);
            TextView day = Design.text(ctx, p, String.valueOf(cal.get(Calendar.DAY_OF_MONTH)), 20, p.text, true);
            day.setGravity(Gravity.CENTER);
            dateCol.addView(day);
            TextView week = Design.caption(ctx, p, weekFmt.format(new Date(created)));
            week.setGravity(Gravity.CENTER);
            dateCol.addView(week);
            row.addView(dateCol);

            LinearLayout main = new LinearLayout(ctx);
            main.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(0, -2, 1);
            mlp.leftMargin = Design.dp(ctx, Design.GAP_S);
            main.setLayoutParams(mlp);
            TextView t = Design.text(ctx, p, title == null || title.isEmpty() ? "无题" : title, 16, p.text, true);
            t.setMaxLines(1);
            main.addView(t);
            if (!body.isEmpty()) {
                TextView b = Design.text(ctx, p, body, 14, p.text2, false);
                b.setMaxLines(2);
                b.setLineSpacing(0, 1.5f);
                main.addView(b);
            }
            String meta = timeFmt.format(new Date(created)) + " · " + cat + " · " + (fromAudio ? "录音转写" : "手记")
                    + (tags.isEmpty() ? "" : " · " + tags);
            main.addView(Design.caption(ctx, p, meta));
            row.addView(main);

            row.setContentDescription("记忆：" + (title == null ? "无题" : title));
            Design.pressable(row, p);
            row.setOnClickListener(v -> actions.onOpenEntry(id));
            sheet.addView(row);
            Design.cardIn(row, idx++);
        }
        c.close();
        if (n == 0) {
            View empty = Design.emptyState(ctx, p,
                    "还没有记忆。点上面的开始录音，或在知识库里写下第一条。",
                    null, null); // 上方已有主录音按钮，空状态不重复
            sheet.addView(empty);
            Design.cardIn(empty, idx++);
        }
        return idx;
    }
}
