package com.vinci.tinyrecorder;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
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
        Button back = Design.backButton(ctx, p);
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
        idx = section(idx, "整理大脑（cir）", brainCard());
        idx = section(idx, "本地 AI 整理", aiCard());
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


    // ---------- 整理大脑（cir 远程 14B，OpenAI 兼容） ----------
    private EditText brainUrlEt, brainTokenEt, brainModelEt;
    private TextView brainStatusTv;

    private View brainCard() {
        LinearLayout card = Design.card(ctx, p);
        RemoteOrganizer.Config cfg = RemoteOrganizer.config(ctx);
        String state = !cfg.configured() ? "未配置（填令牌后可用）"
                : cfg.enabled ? "已启用 · " + cfg.model : "已配置 · 未启用";
        card.addView(row("引擎状态", state));
        long lastTest = prefs().getLong(RemoteOrganizer.KEY_LAST_TEST, 0);
        if (lastTest > 0) {
            boolean ok = prefs().getBoolean(RemoteOrganizer.KEY_LAST_TEST_OK, false);
            card.addView(Design.caption(ctx, p, "最近测试连接："
                    + new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date(lastTest))
                    + (ok ? " · 成功 ✓" : " · 失败")));
        }
        card.addView(Design.caption(ctx, p,
                "转写后把文字（不发音频）发给 cir 上的大模型整理：起标题并改名、摘要、"
                + "要点、标签、行程/待办抽取。行程仍须逐条确认才入日历，原文不动。"
                + "cir 关机或连不上时自动回退本地小模型/本地规则并如实标注。"
                + "令牌只存本机，不进备份与导出。"));
        card.addView(Design.divider(ctx, p));
        card.addView(toggleRow("启用整理大脑",
                "关掉则只用本地小模型/规则，不发送任何文字",
                RemoteOrganizer.KEY_ENABLED, false));
        card.addView(Design.divider(ctx, p));
        brainUrlEt = brainField(card, "服务地址", cfg.baseUrl.isEmpty()
                ? RemoteOrganizer.DEFAULT_BASE_URL : cfg.baseUrl, false,
                "https://llm.opctoai.xyz");
        brainTokenEt = brainField(card, "令牌（api-key）", cfg.token, true,
                "填 cir 上 api-key.txt 的内容");
        brainModelEt = brainField(card, "模型名", cfg.model, false,
                RemoteOrganizer.DEFAULT_MODEL);
        brainStatusTv = Design.caption(ctx, p, "");
        brainStatusTv.setVisibility(View.GONE);
        card.addView(brainStatusTv);
        LinearLayout btns = new LinearLayout(ctx);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setPadding(0, Design.dp(ctx, Design.GAP_M), 0, 0);
        Button save = Design.primaryButton(ctx, p, "保存配置");
        save.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        save.setOnClickListener(v -> saveBrainConfig(true));
        btns.addView(save);
        Button test = Design.ghostButton(ctx, p, "测试连接");
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, -2, 1);
        tlp.leftMargin = Design.dp(ctx, Design.GAP_S);
        test.setLayoutParams(tlp);
        test.setOnClickListener(v -> testBrain(test));
        btns.addView(test);
        card.addView(btns);
        if (cfg.configured()) {
            Button clear = Design.ghostButton(ctx, p, "清除令牌");
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-1, -2);
            clp.topMargin = Design.dp(ctx, Design.GAP_S);
            clear.setLayoutParams(clp);
            clear.setOnClickListener(v -> Design.dialog(ctx)
                    .setTitle("清除令牌？")
                    .setMessage("清除后整理大脑不可用，自动回退本地整理。地址与模型名保留。")
                    .setPositiveButton("清除", (d, w) -> {
                        prefs().edit().remove(RemoteOrganizer.KEY_TOKEN)
                                .putBoolean(RemoteOrganizer.KEY_ENABLED, false).apply();
                        actions.toast("令牌已清除");
                        refresh();
                    })
                    .setNegativeButton("取消", null).show());
            card.addView(clear);
        }
        return card;
    }

    private EditText brainField(LinearLayout card, String label, String value,
                                boolean password, String hint) {
        TextView l = Design.text(ctx, p, label, 14, p.text, true);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(-1, -2);
        llp.topMargin = Design.dp(ctx, Design.GAP_M);
        llp.bottomMargin = Design.dp(ctx, 4);
        l.setLayoutParams(llp);
        card.addView(l);
        EditText et = new EditText(ctx);
        et.setText(value == null ? "" : value);
        et.setHint(hint);
        et.setSingleLine(true);
        et.setTextSize(15);
        et.setTextColor(p.text);
        et.setHintTextColor(p.text2);
        et.setBackground(Design.rounded(p.surface, Design.RADIUS_INPUT, ctx));
        int pad = Design.dp(ctx, 12);
        et.setPadding(pad, pad, pad, pad);
        et.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        et.setContentDescription(label);
        if (password)
            et.setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        else
            et.setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_VARIATION_URI);
        card.addView(et);
        return et;
    }

    /** 保存三项配置；返回是否配置完整（地址合法且令牌非空）。 */
    private boolean saveBrainConfig(boolean toastIt) {
        String url = RemoteOrganizer.normalizeBaseUrl(brainUrlEt.getText().toString());
        String token = brainTokenEt.getText().toString().trim();
        String model = brainModelEt.getText().toString().trim();
        if (url.isEmpty()) {
            actions.toast("地址不合法，应以 https:// 开头");
            return false;
        }
        prefs().edit()
                .putString(RemoteOrganizer.KEY_URL, url)
                .putString(RemoteOrganizer.KEY_TOKEN, token)
                .putString(RemoteOrganizer.KEY_MODEL,
                        model.isEmpty() ? RemoteOrganizer.DEFAULT_MODEL : model)
                .apply();
        if (toastIt)
            actions.toast(token.isEmpty() ? "已保存（还没填令牌）" : "整理大脑配置已保存");
        return !token.isEmpty();
    }

    private void testBrain(Button testBtn) {
        if (!saveBrainConfig(false)) {
            actions.toast("先填令牌再测试");
            return;
        }
        testBtn.setEnabled(false);
        brainStatusTv.setVisibility(View.VISIBLE);
        brainStatusTv.setText("正在连接整理大脑…");
        final RemoteOrganizer.Config cfg = RemoteOrganizer.config(ctx);
        new Thread(() -> {
            String msg; boolean ok;
            try {
                String models = new RemoteOrganizer(cfg).testConnection();
                msg = "连接成功 ✓ 可用模型：" + models;
                ok = true;
            } catch (OrganizeTypes.OrganizeException e) {
                msg = "连接失败：" + e.getMessage();
                ok = false;
            }
            prefs().edit().putLong(RemoteOrganizer.KEY_LAST_TEST, System.currentTimeMillis())
                    .putBoolean(RemoteOrganizer.KEY_LAST_TEST_OK, ok).apply();
            final String fMsg = msg;
            ui.post(() -> {
                testBtn.setEnabled(true);
                if (brainStatusTv != null) brainStatusTv.setText(fMsg);
                actions.toast(fMsg);
            });
        }, "brain-test").start();
    }

    // ---------- 本地 AI 整理（Qwen3 小模型 + 规则回退） ----------
    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView downloadProgressTv;

    private View aiCard() {
        LinearLayout card = Design.card(ctx, p);
        ModelManager.Tier selected = ModelManager.selectedTier(ctx);
        boolean ready = ModelManager.isInstalled(ctx, selected);
        card.addView(row("当前整理引擎", AutoOrganizer.activeEngineLabel(ctx)));
        card.addView(row("本地小模型", ready
                ? selected.displayName + " · 已就绪"
                : "未下载（整理大脑/规则兜底）"));
        card.addView(Design.caption(ctx, p,
                "TinyASR 转写后，本地小模型在本机生成标题/摘要/要点/标签并抽取行程，"
                + "不上传录音与文字。模型独立下载、不打包进 APK、不进备份包；"
                + "未下载或整理失败时自动回退本地规则整理并如实标注。"
                + "行程必须在确认页逐条确认后才设提醒，没有自动入日历开关。"));
        card.addView(Design.divider(ctx, p));
        card.addView(toggleRow("转写后自动整理",
                "原文先保存，再后台整理（大脑→本地小模型→规则）；关掉则只在详情页手动整理",
                "llm_auto_organize", true));
        card.addView(Design.divider(ctx, p));
        card.addView(toggleRow("启用本地整理",
                "关掉后详情页整理与首页今日总结/待办提取不可用",
                "local_organize_enabled", true));
        card.addView(Design.divider(ctx, p));
        card.addView(toggleRow("保存时默认合并推荐标签", "整理页勾选框的默认值，保存前仍可改",
                "organize_merge_tags", true));
        card.addView(Design.divider(ctx, p));
        card.addView(row("可用存储", BackupManager.humanSize(ModelManager.freeBytes(ctx))));
        downloadProgressTv = Design.caption(ctx, p, "");
        downloadProgressTv.setVisibility(View.GONE);
        card.addView(downloadProgressTv);
        for (ModelManager.Tier tier : ModelManager.TIERS) {
            card.addView(Design.divider(ctx, p));
            card.addView(tierRow(tier, selected));
        }
        card.addView(spacedCaption("模型来源：bartowski imatrix 量化（基于 Qwen/Qwen3，"
                + "Apache-2.0），下载锁定版本并做 SHA-256 校验，校验通过才落盘。"
                + "1.7B 档占用内存明显更高，设备内存不足时请用默认 0.6B 档。"));
        return card;
    }

    private View spacedCaption(String text) {
        TextView tv = Design.caption(ctx, p, text);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = Design.dp(ctx, Design.GAP_S);
        tv.setLayoutParams(lp);
        return tv;
    }

    private View tierRow(ModelManager.Tier tier, ModelManager.Tier selected) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, Design.dp(ctx, 8), 0, Design.dp(ctx, 8));
        boolean installed = ModelManager.isInstalled(ctx, tier);
        long have = ModelManager.downloadedBytes(ctx, tier);
        boolean downloading = ModelManager.isDownloading(tier.id);
        String status = installed
                ? (tier.id.equals(selected.id) ? "已下载 · 使用中" : "已下载")
                : downloading ? "下载中…"
                : have > 0 ? "已下载 " + (have * 100 / tier.sizeBytes) + "%（可续传）"
                : "未下载";
        box.addView(row(tier.displayName, status));
        box.addView(Design.caption(ctx, p, tier.version + " · "
                + BackupManager.humanSize(tier.sizeBytes) + " · " + tier.license
                + (tier.isDefault ? " · 默认档，不强制下载" : " · 主动选择才下载")));
        LinearLayout btns = new LinearLayout(ctx);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setPadding(0, Design.dp(ctx, Design.GAP_S), 0, 0);
        if (downloading) {
            Button cancel = Design.ghostButton(ctx, p, "取消下载（保留断点）");
            cancel.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
            cancel.setOnClickListener(v -> {
                ModelManager.cancelDownload();
                actions.toast("已取消下载，断点保留");
                ui.postDelayed(this::refresh, 600);
            });
            btns.addView(cancel);
        } else if (!installed) {
            Button dl = Design.primaryButton(ctx, p,
                    have > 0 ? "继续下载" : "下载模型");
            dl.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
            dl.setOnClickListener(v -> startDownload(tier));
            btns.addView(dl);
            if (have > 0) btns.addView(deleteButton(tier, "删除断点"));
        } else {
            if (!tier.id.equals(selected.id)) {
                Button use = Design.primaryButton(ctx, p, "选用此档");
                use.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
                use.setOnClickListener(v -> {
                    AutoOrganizer.releaseEngine();
                    ModelManager.selectTier(ctx, tier);
                    actions.toast("已切换到 " + tier.displayName);
                    refresh();
                });
                btns.addView(use);
            }
            btns.addView(deleteButton(tier, "卸载模型"));
        }
        box.addView(btns);
        return box;
    }

    private Button deleteButton(ModelManager.Tier tier, String label) {
        Button del = Design.ghostButton(ctx, p, label);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        lp.leftMargin = Design.dp(ctx, Design.GAP_S);
        del.setLayoutParams(lp);
        del.setOnClickListener(v -> Design.dialog(ctx)
                .setTitle(label + "？")
                .setMessage(tier.displayName + "\n只删模型文件，录音、转写与整理数据不受影响；"
                        + "之后整理回退本地规则。")
                .setPositiveButton("删除", (d, w) -> {
                    AutoOrganizer.releaseEngine();
                    boolean ok = ModelManager.uninstall(ctx, tier);
                    actions.toast(ok ? "模型已卸载" : "卸载失败，文件可能被占用");
                    refresh();
                })
                .setNegativeButton("取消", null).show());
        return del;
    }

    private void startDownload(ModelManager.Tier tier) {
        actions.toast("开始下载 " + tier.displayName + "（"
                + BackupManager.humanSize(tier.sizeBytes) + "）");
        ModelManager.download(ctx, tier, new ModelManager.Progress() {
            @Override public void onProgress(ModelManager.Tier t, long done, long total) {
                ui.post(() -> {
                    if (downloadProgressTv != null) {
                        downloadProgressTv.setVisibility(View.VISIBLE);
                        downloadProgressTv.setText("下载 " + t.displayName + "："
                                + BackupManager.humanSize(done) + " / "
                                + BackupManager.humanSize(total)
                                + "（" + (done * 100 / total) + "%）");
                    }
                });
            }
            @Override public void onDone(ModelManager.Tier t) {
                ui.post(() -> {
                    ModelManager.selectTier(ctx, t);
                    actions.toast(t.displayName + " 下载完成，SHA-256 校验通过");
                    refresh();
                });
            }
            @Override public void onError(ModelManager.Tier t, String message) {
                ui.post(() -> {
                    actions.toast(message);
                    refresh();
                });
            }
        });
        ui.postDelayed(this::refresh, 400);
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
            del.setOnClickListener(v -> Design.dialog(ctx)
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
