package com.vinci.tinyrecorder;

import android.app.DatePickerDialog;
import android.app.TimePickerDialog;
import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;

/**
 * 行程确认页（定版方案 §三.E）：候选事项逐条显示标题/时间/地点/备注/原文 evidence，
 * 允许勾选、修改、删除；低置信度默认不勾选、过去时间标红、±30 分钟冲突标黄、
 * 重复事项提示；无时间事项是待办，补上时间前不能确认入日历。
 * 用户确认后才 insert reminders 并调用 Reminders.schedule（OrganizeStore.confirmCandidate）。
 * 没有、也永远不提供绕过确认的「自动入日历」开关。
 */
public final class EventConfirmPage {
    public interface Actions {
        void onBack();
        void onChanged();
        void toast(String s);
    }

    private final Context ctx;
    private final SQLiteDatabase db;
    private final Design.Palette pal;
    private final Actions act;
    public final ScrollView root;
    private final LinearLayout content;
    private long entryId = -1;

    public EventConfirmPage(Context ctx, SQLiteDatabase db, Design.Palette pal, Actions act) {
        this.ctx = ctx; this.db = db; this.pal = pal; this.act = act;
        root = new ScrollView(ctx);
        root.setBackgroundColor(pal.bg);
        root.setFillViewport(true);
        content = new LinearLayout(ctx);
        content.setOrientation(LinearLayout.VERTICAL);
        int pad = Design.dp(ctx, Design.PAGE_PAD);
        content.setPadding(pad, Design.dp(ctx, 16), pad, Design.dp(ctx, 32));
        root.addView(content);
    }

    public void show(long entryId) {
        this.entryId = entryId;
        content.removeAllViews();
        content.addView(backRow("行程确认"));
        List<OrganizeTypes.Event> candidates = OrganizeStore.pendingCandidates(db, entryId);
        content.addView(Design.caption(ctx, pal,
                "以下事项由本地整理从原文抽取，尚未写入提醒。逐条核对原文证据，"
                + "勾选确认后才会设提醒；无时间的待办需先点「修改」补时间。"));
        if (candidates.isEmpty()) {
            content.addView(spaced(Design.emptyState(ctx, pal,
                    "没有待确认的行程。整理后抽取到的事项会出现在这里。", "返回", act::onBack), 16));
            Design.pageIn(root);
            return;
        }
        List<CheckBox> checks = new ArrayList<>();
        for (OrganizeTypes.Event e : candidates) {
            content.addView(spaced(candidateCard(e, checks), 12));
        }
        Button confirm = Design.primaryButton(ctx, pal, "确认所选，写入提醒");
        confirm.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        confirm.setOnClickListener(v -> {
            int done = 0, skippedNoTime = 0;
            for (int i = 0; i < candidates.size(); i++) {
                if (!checks.get(i).isChecked()) continue;
                OrganizeTypes.Event e = candidates.get(i);
                if (!e.hasTime()) { skippedNoTime++; continue; }
                if (OrganizeStore.confirmCandidate(ctx, db, e, "user") > 0) done++;
            }
            if (done > 0) act.toast("已写入 " + done + " 条提醒");
            if (skippedNoTime > 0)
                act.toast(skippedNoTime + " 条无时间待办未入日历，先补时间再确认");
            if (done == 0 && skippedNoTime == 0) act.toast("没有勾选可确认的事项");
            act.onChanged();
            show(entryId);
        });
        content.addView(spaced(confirm, 20));
        Design.pageIn(root);
    }

    private View candidateCard(OrganizeTypes.Event e, List<CheckBox> checks) {
        LinearLayout card = Design.card(ctx, pal);
        LinearLayout head = new LinearLayout(ctx);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        CheckBox cb = new CheckBox(ctx);
        cb.setChecked(e.defaultChecked);
        cb.setContentDescription("确认事项：" + e.title);
        checks.add(cb);
        head.addView(cb);
        TextView title = Design.text(ctx, pal, e.title, 16, pal.text, true);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        head.addView(title);
        card.addView(head);

        if (e.hasTime()) {
            String time = Reminders.fmt(e.startAt)
                    + (e.endAt > e.startAt ? " – " + Reminders.fmt(e.endAt) : "");
            TextView tv = Design.text(ctx, pal, "🕐 " + time, 14,
                    e.past ? pal.error : pal.text, e.past);
            card.addView(spaced(tv, 6));
        } else {
            card.addView(spaced(Design.text(ctx, pal, "📌 无明确时间（待办，不入日历）",
                    14, pal.warning, false), 6));
        }
        if (!e.location.isEmpty())
            card.addView(spaced(Design.caption(ctx, pal, "地点：" + e.location), 4));
        if (!e.note.isEmpty())
            card.addView(spaced(Design.caption(ctx, pal, "备注：" + e.note), 4));

        // 风险标记：低置信 / 冲突 / 重复 / 已过去
        List<String> flags = new ArrayList<>();
        if (e.confidence < OutputValidator.MIN_CONFIDENCE_CHECKED)
            flags.add("低置信度 " + String.format(Locale.US, "%.2f", e.confidence) + "（默认不勾选）");
        if (e.conflict) flags.add("⚠ 与已有提醒相差 30 分钟内，可能冲突");
        if (e.duplicate) flags.add("⚠ 与已有提醒同名同刻，疑似重复（默认不勾选）");
        if (e.past) flags.add("时间已过去（默认不勾选）");
        for (String f : flags)
            card.addView(spaced(Design.text(ctx, pal, f, 13, pal.warning, false), 4));

        if (!e.evidence.isEmpty())
            card.addView(spaced(Design.caption(ctx, pal, "原文证据：「" + e.evidence + "」"), 8));

        LinearLayout ops = new LinearLayout(ctx);
        ops.setOrientation(LinearLayout.HORIZONTAL);
        Button edit = Design.ghostButton(ctx, pal, "修改");
        edit.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        edit.setOnClickListener(v -> editCandidate(e));
        ops.addView(edit);
        Button del = Design.ghostButton(ctx, pal, "删除");
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(0, -2, 1);
        dlp.leftMargin = Design.dp(ctx, 8);
        del.setLayoutParams(dlp);
        del.setOnClickListener(v -> {
            OrganizeStore.dismissCandidate(db, e.id, "user");
            act.toast("已删除这条候选");
            act.onChanged();
            show(entryId);
        });
        ops.addView(del);
        card.addView(spaced(ops, 12));
        return card;
    }

    /** 修改候选：标题/地点/备注/日期/时间；保存后仍为待确认。 */
    private void editCandidate(OrganizeTypes.Event e) {
        LinearLayout form = new LinearLayout(ctx);
        form.setOrientation(LinearLayout.VERTICAL);
        int pad = Design.dp(ctx, 20);
        form.setPadding(pad, pad, pad, pad);
        EditText titleEt = field("标题", e.title);
        EditText locEt = field("地点（可空）", e.location);
        EditText noteEt = field("备注（可空）", e.note);
        final Calendar when = Calendar.getInstance();
        if (e.hasTime()) when.setTimeInMillis(e.startAt);
        else {
            when.add(Calendar.DAY_OF_MONTH, 1);
            when.set(Calendar.HOUR_OF_DAY, 9);
            when.set(Calendar.MINUTE, 0);
        }
        when.set(Calendar.SECOND, 0);
        when.set(Calendar.MILLISECOND, 0);
        final boolean[] hasTime = {e.hasTime()};
        Button dateBtn = new Button(ctx), timeBtn = new Button(ctx);
        Runnable upd = () -> {
            dateBtn.setText(hasTime[0]
                    ? "日期：" + new java.text.SimpleDateFormat("yyyy-MM-dd E", Locale.CHINA)
                            .format(when.getTime())
                    : "日期：未设置（点选设置）");
            timeBtn.setText(hasTime[0]
                    ? "时间：" + new java.text.SimpleDateFormat("HH:mm", Locale.US)
                            .format(when.getTime())
                    : "时间：未设置（点选设置）");
        };
        upd.run();
        dateBtn.setOnClickListener(v -> new DatePickerDialog(ctx, Design.dialogTheme(ctx),
                (p, y, m, d) -> { when.set(y, m, d); hasTime[0] = true; upd.run(); },
                when.get(Calendar.YEAR), when.get(Calendar.MONTH),
                when.get(Calendar.DAY_OF_MONTH)).show());
        timeBtn.setOnClickListener(v -> new TimePickerDialog(ctx, Design.dialogTheme(ctx),
                (p, h, mi) -> {
                    when.set(Calendar.HOUR_OF_DAY, h);
                    when.set(Calendar.MINUTE, mi);
                    hasTime[0] = true; upd.run();
                }, when.get(Calendar.HOUR_OF_DAY), when.get(Calendar.MINUTE), true).show());
        form.addView(titleEt);
        form.addView(locEt);
        form.addView(noteEt);
        form.addView(dateBtn);
        form.addView(timeBtn);
        ScrollView sv = new ScrollView(ctx);
        sv.addView(form);
        Design.dialog(ctx).setTitle("修改事项").setView(sv)
                .setPositiveButton("保存", (d, w) -> {
                    String t = titleEt.getText().toString().trim();
                    if (t.isEmpty()) { act.toast("标题不能为空"); return; }
                    e.title = t;
                    e.location = locEt.getText().toString().trim();
                    e.note = noteEt.getText().toString().trim();
                    e.startAt = hasTime[0] ? when.getTimeInMillis() : -1;
                    if (e.endAt > 0 && e.endAt <= e.startAt) e.endAt = -1;
                    OrganizeStore.updateCandidate(db, e);
                    act.onChanged();
                    show(entryId);
                })
                .setNegativeButton("取消", null).show();
    }

    private EditText field(String hint, String value) {
        EditText et = new EditText(ctx);
        et.setHint(hint);
        et.setText(value == null ? "" : value);
        et.setContentDescription(hint);
        return et;
    }

    private View backRow(String title) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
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

    private View spaced(View v, int topDp) {
        LinearLayout.LayoutParams lp = v.getLayoutParams() instanceof LinearLayout.LayoutParams
                ? (LinearLayout.LayoutParams) v.getLayoutParams()
                : new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = Design.dp(ctx, topDp);
        v.setLayoutParams(lp);
        return v;
    }
}
