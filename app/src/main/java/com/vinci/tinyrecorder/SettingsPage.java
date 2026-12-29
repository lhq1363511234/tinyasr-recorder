package com.vinci.tinyrecorder;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.widget.*;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 「记得」设置 + 备份恢复页（模块6）。
 * 每个设置项都是真实功能：主题写偏好并重建界面、录音开关被录音流程读取、
 * 权限状态实时检测并引导、MCP 入口复用现有服务与审计、备份走 BackupManager。
 */
public final class SettingsPage {
    public interface Actions {
        void onBack();
        void onThemeChanged();
        void onRequestMic();
        void onRequestNotifications();
        void onOpenExactAlarmSettings();
        void onOpenAppSettings();
        void onMcp();
        boolean isMcpRunning();
        void onCreateBackup();
        void onRestoreBackup(File f);
        void onShareBackup(File f);
        void onPickRestoreFile();
        void onImport();
        void onExport(boolean json);
        void toast(String s);
    }

    private final Activity ctx;
    private final SQLiteDatabase db;
    private final Design.Palette p;
    private final Actions actions;
    private final File recDir;
    private final LinearLayout content;
    public final ScrollView root;

    public SettingsPage(Activity ctx, SQLiteDatabase db, Design.Palette p, File recDir, Actions actions) {
        this.ctx = ctx; this.db = db; this.p = p; this.recDir = recDir; this.actions = actions;
        root = new ScrollView(ctx);
        root.setBackgroundColor(p.bg);
        root.setFillViewport(true);
        content = new LinearLayout(ctx);
        content.setOrientation(LinearLayout.VERTICAL);
        int pad = Design.dp(ctx, Design.PAGE_PAD);
        content.setPadding(pad, pad, pad, Design.dp(ctx, Design.GAP_L));
        root.addView(content);
    }

    private SharedPreferences prefs() { return ctx.getSharedPreferences("settings", Context.MODE_PRIVATE); }

    public void refresh() {
        content.removeAllViews();
        int idx = 0;
        // 顶栏
        LinearLayout top = new LinearLayout(ctx);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = Design.text(ctx, p, "‹ 返回", 16, p.brand, true);
        back.setContentDescription("返回首页");
        Design.pressable(back, p);
        back.setOnClickListener(v -> actions.onBack());
        top.addView(back);
        TextView title = Design.title(ctx, p, "设置");
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, -2, 1);
        tlp.leftMargin = Design.dp(ctx, Design.GAP_M);
        title.setLayoutParams(tlp);
        top.addView(title);
        content.addView(top);
        content.addView(spacer(Design.GAP_M));

        idx = section(idx, "外观", themeCard());
        idx = section(idx, "录音", recordingCard());
        idx = section(idx, "AI 整理（本地规则）", aiCard());
        idx = section(idx, "数据与模型", dataCard());
        idx = section(idx, "通知与权限", permissionCard());
        idx = section(idx, "Muse / MCP 授权", mcpCard());
        idx = section(idx, "备份与恢复", backupCard());
        idx = section(idx, "关于", aboutCard());
    }

    private int section(int idx, String name, View card) {
        TextView h = Design.caption(ctx, p, name);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(-1, -2);
        hlp.topMargin = Design.dp(ctx, Design.GAP_L);
        hlp.bottomMargin = Design.dp(ctx, Design.GAP_S);
        h.setLayoutParams(hlp);
        content.addView(h);
        content.addView(card);
        Design.cardIn(card, idx);
        return idx + 1;
    }

    private View spacer(int dpv) {
        View v = new View(ctx);
        v.setLayoutParams(new LinearLayout.LayoutParams(-1, Design.dp(ctx, dpv)));
        return v;
    }

    private LinearLayout row(String label, String value) {
        LinearLayout r = new LinearLayout(ctx);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, Design.dp(ctx, 8), 0, Design.dp(ctx, 8));
        TextView l = Design.body(ctx, p, label);
        l.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        r.addView(l);
        if (value != null) r.addView(Design.text(ctx, p, value, 14, p.text2, false));
        return r;
    }

    // ---------- 外观 ----------
    private View themeCard() {
        LinearLayout card = Design.card(ctx, p);
        card.addView(Design.text(ctx, p, "主题", 16, p.text, true));
        card.addView(Design.caption(ctx, p, "立即生效，全部页面跟随。"));
        LinearLayout btns = new LinearLayout(ctx);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setPadding(0, Design.dp(ctx, Design.GAP_M), 0, 0);
        String cur = prefs().getString("theme_mode", "system");
        String[][] modes = {{"system", "跟随系统"}, {"light", "浅色"}, {"dark", "深色"}};
        for (String[] m : modes) {
            boolean sel = m[0].equals(cur);
            Button b = sel ? Design.primaryButton(ctx, p, m[1] + " ✓")
                    : Design.ghostButton(ctx, p, m[1]);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
            lp.setMargins(Design.dp(ctx, 4), 0, Design.dp(ctx, 4), 0);
            b.setLayoutParams(lp);
            b.setContentDescription("主题：" + m[1]);
            final String mode = m[0];
            b.setOnClickListener(v -> {
                if (mode.equals(prefs().getString("theme_mode", "system"))) return;
                prefs().edit().putString("theme_mode", mode).apply();
                actions.onThemeChanged();
            });
            btns.addView(b);
        }
        card.addView(btns);
        return card;
    }

    // ---------- 录音 ----------
    private View recordingCard() {
        LinearLayout card = Design.card(ctx, p);
        card.addView(toggleRow("录音后自动离线转写", "关掉则只保存音频，可稍后在录音列表手动转写",
                "auto_transcribe", true));
        card.addView(Design.divider(ctx, p));
        card.addView(toggleRow("转写完成后询问发给 Muse", "关掉则静默入库，不弹窗打扰",
                "prompt_send_claude", true));
        return card;
    }

    private View toggleRow(String label, String desc, String key, boolean def) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, Design.dp(ctx, 8), 0, Design.dp(ctx, 8));
        LinearLayout r = new LinearLayout(ctx);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        TextView l = Design.body(ctx, p, label);
        l.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        r.addView(l);
        Switch sw = new Switch(ctx);
        sw.setChecked(prefs().getBoolean(key, def));
        sw.setContentDescription(label);
        sw.setOnCheckedChangeListener((v, checked) -> {
            prefs().edit().putBoolean(key, checked).apply();
            actions.toast(label + (checked ? "：已开" : "：已关"));
        });
        r.addView(sw);
        box.addView(r);
        box.addView(Design.caption(ctx, p, desc));
        return box;
    }

    // ---------- AI 整理（模块7：本地规则，无云无大模型） ----------
    private View aiCard() {
        LinearLayout card = Design.card(ctx, p);
        card.addView(row("整理引擎", "本地规则 · 不联网"));
        card.addView(Design.caption(ctx, p,
                "摘要/要点/待办/标签由本机规则提取，不是大模型，正文不上传。"
                + "将来接 Muse 时须经你授权才会发送。结果可改、确认后才保存，原文不动。"));
        card.addView(Design.divider(ctx, p));
        card.addView(toggleRow("启用本地规则整理", "关掉后详情页「本地整理」与首页今日总结/待办提取不可用",
                "local_organize_enabled", true));
        card.addView(Design.divider(ctx, p));
        card.addView(toggleRow("保存时默认合并推荐标签", "整理页勾选框的默认值，保存前仍可改",
                "organize_merge_tags", true));
        return card;
    }

    // ---------- 数据与模型 ----------
    private View dataCard() {
        LinearLayout card = Design.card(ctx, p);
        long entries = count("SELECT COUNT(*) FROM entries");
        long reminders = count("SELECT COUNT(*) FROM reminders WHERE done=0");
        File[] recs = recDir == null ? null : recDir.listFiles((d, n) -> n.endsWith(".wav"));
        long recBytes = 0; int recCount = 0;
        if (recs != null) for (File f : recs) { recBytes += f.length(); recCount++; }
        File dbFile = new File(ctx.getFilesDir(), "kb.db");
        card.addView(row("记忆条目", entries + " 条"));
        card.addView(Design.divider(ctx, p));
        card.addView(row("待提醒", reminders + " 条"));
        card.addView(Design.divider(ctx, p));
        card.addView(row("录音文件", recCount + " 个 · " + BackupManager.humanSize(recBytes)));
        card.addView(Design.divider(ctx, p));
        card.addView(row("数据库", BackupManager.humanSize(dbFile.length()) + " · schema v" + MemoryDb.SCHEMA_VERSION));
        card.addView(Design.divider(ctx, p));
        // 模型状态：三件套是否已解压就绪
        StringBuilder model = new StringBuilder();
        boolean allReady = true;
        for (String name : new String[]{"zh.tzf", "silero_vad.onnx", "tinypar.tpar"}) {
            File f = new File(ctx.getFilesDir(), name);
            boolean ok = f.exists() && f.length() > 1000;
            allReady = allReady && ok;
            model.append(name).append(ok ? " ✓ " : " ✗ ");
        }
        card.addView(row("离线模型 TinyASR 中文", allReady ? "已就绪" : "未就绪（首次打开自动解压）"));
        card.addView(Design.caption(ctx, p, model.toString().trim()));
        card.addView(Design.divider(ctx, p));
        long free = recDir == null ? 0 : recDir.getUsableSpace();
        card.addView(row("可用存储", BackupManager.humanSize(free)));
        return card;
    }

    private long count(String sql) {
        try {
            Cursor c = db.rawQuery(sql, null);
            long n = c.moveToFirst() ? c.getLong(0) : 0;
            c.close();
            return n;
        } catch (Exception e) { return 0; }
    }

    // ---------- 通知与权限 ----------
    private View permissionCard() {
        LinearLayout card = Design.card(ctx, p);
        boolean mic = ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
        card.addView(permRow("麦克风", mic, mic ? null : actions::onRequestMic));
        card.addView(Design.divider(ctx, p));
        boolean notif = Build.VERSION.SDK_INT < 33
                || ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        == PackageManager.PERMISSION_GRANTED;
        card.addView(permRow("通知", notif, notif ? null : actions::onRequestNotifications));
        card.addView(Design.divider(ctx, p));
        boolean exact = Reminders.canExact(ctx);
        card.addView(permRow("精确闹钟（提醒准时响）", exact,
                exact ? null : actions::onOpenExactAlarmSettings));
        card.addView(Design.caption(ctx, p,
                "精确闹钟未开时提醒走非精确兜底，可能延迟几分钟。"));
        Button appSettings = Design.ghostButton(ctx, p, "打开系统应用设置");
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = Design.dp(ctx, Design.GAP_M);
        appSettings.setLayoutParams(lp);
        appSettings.setOnClickListener(v -> actions.onOpenAppSettings());
        card.addView(appSettings);
        return card;
    }

    private View permRow(String label, boolean granted, Runnable onFix) {
        LinearLayout r = new LinearLayout(ctx);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, Design.dp(ctx, 8), 0, Design.dp(ctx, 8));
        TextView l = Design.body(ctx, p, label);
        l.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        r.addView(l);
        TextView st = Design.text(ctx, p, granted ? "已允许 ✓" : "未允许", 14,
                granted ? p.success : p.warning, true);
        r.addView(st);
        if (!granted && onFix != null) {
            Button b = Design.ghostButton(ctx, p, "去开启");
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.leftMargin = Design.dp(ctx, Design.GAP_S);
            b.setLayoutParams(lp);
            b.setOnClickListener(v -> onFix.run());
            r.addView(b);
        }
        return r;
    }

    // ---------- MCP ----------
    private View mcpCard() {
        LinearLayout card = Design.card(ctx, p);
        boolean running = actions.isMcpRunning();
        card.addView(row("MCP 服务", running ? "运行中" : "已关闭（默认关）"));
        card.addView(Design.caption(ctx, p,
                "开启后 Muse 可经局域网/Tailscale 用令牌直连：管理分类、搜记忆、设提醒。"
                        + "仅 App 前台运行期间可用；切勿把端口映射到公网。"));
        Button b = running ? Design.ghostButton(ctx, p, "查看地址 / 令牌 / 关闭")
                : Design.primaryButton(ctx, p, "开启 MCP 服务");
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = Design.dp(ctx, Design.GAP_M);
        b.setLayoutParams(lp);
        b.setOnClickListener(v -> actions.onMcp());
        card.addView(b);
        // 审计：最近操作（只记动作与结果，不记令牌正文）
        card.addView(spacer(Design.GAP_M));
        card.addView(Design.text(ctx, p, "最近操作审计", 14, p.text, true));
        try {
            Cursor c = db.rawQuery("SELECT actor,action,result,created FROM audit_log ORDER BY id DESC LIMIT 8", null);
            int n = 0;
            SimpleDateFormat df = new SimpleDateFormat("MM-dd HH:mm", Locale.US);
            while (c.moveToNext()) {
                n++;
                card.addView(Design.caption(ctx, p, df.format(new Date(c.getLong(3))) + " · "
                        + c.getString(0) + " · " + c.getString(1) + " · " + c.getString(2)));
            }
            c.close();
            if (n == 0) card.addView(Design.caption(ctx, p, "暂无记录。MCP 调用与备份/导入会在这里留痕。"));
        } catch (Exception e) {
            card.addView(Design.caption(ctx, p, "审计表尚未就绪。"));
        }
        return card;
    }

    // ---------- 备份与恢复 ----------
    private View backupCard() {
        LinearLayout card = Design.card(ctx, p);
        long last = prefs().getLong("last_backup_at", 0);
        List<File> backups = BackupManager.listBackups(ctx);
        card.addView(row("上次备份", last <= 0 ? "从未备份"
                : new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date(last))));
        card.addView(Design.caption(ctx, p,
                "备份包含数据库、全部录音与开放格式导出，带 SHA-256 校验清单。"
                        + "恢复前会全量校验并留回滚副本，失败不破坏现有数据。"));
        Button create = Design.primaryButton(ctx, p, "立即创建备份");
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = Design.dp(ctx, Design.GAP_M);
        create.setLayoutParams(lp);
        create.setOnClickListener(v -> actions.onCreateBackup());
        card.addView(create);

        LinearLayout exportRow = new LinearLayout(ctx);
        exportRow.setOrientation(LinearLayout.HORIZONTAL);
        exportRow.setPadding(0, Design.dp(ctx, Design.GAP_S), 0, 0);
        Button expJson = Design.ghostButton(ctx, p, "导出 JSON");
        Button expMd = Design.ghostButton(ctx, p, "导出 Markdown");
        Button imp = Design.ghostButton(ctx, p, "导入");
        for (Button b : new Button[]{expJson, expMd, imp}) {
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, -2, 1);
            blp.setMargins(Design.dp(ctx, 4), 0, Design.dp(ctx, 4), 0);
            b.setLayoutParams(blp);
            exportRow.addView(b);
        }
        expJson.setOnClickListener(v -> actions.onExport(true));
        expMd.setOnClickListener(v -> actions.onExport(false));
        imp.setOnClickListener(v -> actions.onImport());
        card.addView(exportRow);
        card.addView(Design.caption(ctx, p,
                "导出 JSON 带 schema_version，含原始转写与整理稿；导入自动去重，冲突另存不覆盖。"));

        card.addView(spacer(Design.GAP_M));
        card.addView(Design.text(ctx, p, "已有备份（" + backups.size() + "）", 14, p.text, true));
        if (backups.isEmpty()) {
            card.addView(Design.caption(ctx, p, "还没有备份。点上方「立即创建备份」。"));
        }
        for (File f : backups) {
            card.addView(Design.divider(ctx, p));
            LinearLayout r = new LinearLayout(ctx);
            r.setOrientation(LinearLayout.VERTICAL);
            r.setPadding(0, Design.dp(ctx, 8), 0, Design.dp(ctx, 8));
            r.addView(Design.text(ctx, p, f.getName(), 14, p.text, false));
            r.addView(Design.caption(ctx, p,
                    new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date(f.lastModified()))
                            + " · " + BackupManager.humanSize(f.length())));
            LinearLayout btns = new LinearLayout(ctx);
            btns.setOrientation(LinearLayout.HORIZONTAL);
            btns.setPadding(0, Design.dp(ctx, Design.GAP_S), 0, 0);
            Button restore = Design.ghostButton(ctx, p, "恢复");
            Button share = Design.ghostButton(ctx, p, "分享");
            Button del = Design.ghostButton(ctx, p, "删除");
            for (Button b : new Button[]{restore, share, del}) {
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, -2, 1);
                blp.setMargins(Design.dp(ctx, 4), 0, Design.dp(ctx, 4), 0);
                b.setLayoutParams(blp);
                btns.addView(b);
            }
            restore.setOnClickListener(v -> actions.onRestoreBackup(f));
            share.setOnClickListener(v -> actions.onShareBackup(f));
            del.setOnClickListener(v -> new android.app.AlertDialog.Builder(ctx)
                    .setTitle("删除这个备份？")
                    .setMessage(f.getName() + "\n删除后无法恢复（现有数据不受影响）。")
                    .setPositiveButton("删除", (d, w) -> {
                        if (f.delete()) { actions.toast("备份已删除"); refresh(); }
                        else actions.toast("删除失败");
                    })
                    .setNegativeButton("取消", null).show());
            r.addView(btns);
            card.addView(r);
        }
        Button pick = Design.ghostButton(ctx, p, "从文件恢复（选备份 zip）");
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-1, -2);
        plp.topMargin = Design.dp(ctx, Design.GAP_M);
        pick.setLayoutParams(plp);
        pick.setOnClickListener(v -> actions.onPickRestoreFile());
        card.addView(pick);
        return card;
    }

    // ---------- 关于 ----------
    private View aboutCard() {
        LinearLayout card = Design.card(ctx, p);
        String version = "1.0";
        try {
            version = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Exception ignored) {}
        card.addView(row("记得", "版本 " + version));
        card.addView(Design.divider(ctx, p));
        card.addView(row("数据", "本地优先 · 不上云"));
        card.addView(Design.caption(ctx, p,
                "录音、转写、知识库、提醒全部存在本机。原始转写不可改，整理稿独立保存。"
                        + "导出与备份均为开放格式，数据随时带走。"));
        card.addView(Design.divider(ctx, p));
        card.addView(row("语音识别", "TinyASR 中文（离线）"));
        card.addView(Design.caption(ctx, p, "上游 dkaraush/tinyasr 与模型 TelegramMessenger/TinyASR，Apache-2.0。"));
        return card;
    }
}
