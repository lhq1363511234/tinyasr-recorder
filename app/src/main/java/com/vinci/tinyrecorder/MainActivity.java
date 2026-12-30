
package com.vinci.tinyrecorder;
import android.Manifest; import android.app.*; import android.content.*;
import android.content.pm.PackageManager; import android.database.Cursor;
import android.database.sqlite.*; import android.graphics.Color;
import android.media.*; import android.net.Uri; import android.os.*;
import android.text.*; import android.view.*; import android.widget.*;
import java.io.*; import java.net.*; import java.security.SecureRandom; import java.text.SimpleDateFormat; import java.util.*;
import org.json.*;

public class MainActivity extends Activity {
    static { System.loadLibrary("tinyrecorder"); }
    native String nativeTranscribe(String model, String vad, String para, float[] pcm);

    SQLiteDatabase db; File recDir;
    // recorder state
    AudioRecord recorder; Thread recThread; volatile boolean recording, paused;
    ByteArrayOutputStream pcmBuf; long recStartMs, pausedAccum, pauseStart; Handler ui = new Handler(Looper.getMainLooper());
    RecordPage recordPage; volatile boolean transcribing;
    LinearLayout pageKb; ListView recList, kbList; EditText searchEt;
    TodoPage todoPage; // 模块5：待办与提醒页（分组/滑动/日历双视图）
    int calYear, calMonth, calSelDay;
    ArrayAdapter<String> recAdapter, kbAdapter; List<File> recFiles = new ArrayList<>();
    List<Long> kbIds = new ArrayList<>(); MediaPlayer player; String playingPath;
    java.net.ServerSocket mcpServer; volatile boolean mcpRunning; static final int MCP_PORT = 8765;
    LinearLayout recCatRow, kbCatRow; long recFilterCat = -1, kbFilterCat = -1; // -1=全部 0=未分类 >0=分类id
    Design.Palette pal; HomePage homePage; DetailPage detailPage; SearchPage searchPage; SettingsPage settingsPage; OrganizePage organizePage; EventConfirmPage eventConfirmPage; int curPage = 3, prevPage = 3; // 页: 0录音 1知识库 2日历 3首页 4详情 5搜索 6设置 7本地整理 8行程确认
    LinearLayout[] navCells = new LinearLayout[4]; ImageView[] navIcons = new ImageView[4]; TextView[] navLabels = new TextView[4];
    java.util.List<Long> recMarks = new ArrayList<>(); // 录音打点（毫秒，相对录音时长）

    protected void onCreate(Bundle b) {
        super.onCreate(b);
        recDir = new File(getExternalFilesDir(null), "recordings"); recDir.mkdirs();
        db = SQLiteDatabase.openOrCreateDatabase(new File(getFilesDir(), "kb.db"), null);
        db.execSQL("CREATE TABLE IF NOT EXISTS entries(id INTEGER PRIMARY KEY AUTOINCREMENT,title TEXT,body TEXT,tags TEXT,created INTEGER,updated INTEGER,audio TEXT)");
        // 分类：categories 表 + entries.category_id + recordings(录音文件->分类)；旧库原地升级不清数据
        db.execSQL("CREATE TABLE IF NOT EXISTS categories(id INTEGER PRIMARY KEY AUTOINCREMENT,name TEXT UNIQUE,created INTEGER)");
        db.execSQL("CREATE TABLE IF NOT EXISTS recordings(path TEXT PRIMARY KEY,category_id INTEGER DEFAULT 0)");
        boolean hasCatCol = false;
        Cursor pc = db.rawQuery("PRAGMA table_info(entries)", null);
        while (pc.moveToNext()) if ("category_id".equals(pc.getString(1))) hasCatCol = true;
        pc.close();
        if (!hasCatCol) db.execSQL("ALTER TABLE entries ADD COLUMN category_id INTEGER DEFAULT 0");
        boolean hasMarksCol = false;
        Cursor mp = db.rawQuery("PRAGMA table_info(entries)", null);
        while (mp.moveToNext()) if ("marks".equals(mp.getString(1))) hasMarksCol = true;
        mp.close();
        if (!hasMarksCol) db.execSQL("ALTER TABLE entries ADD COLUMN marks TEXT"); // 打点标记（秒，逗号分隔）
        Cursor cc = db.rawQuery("SELECT COUNT(*) FROM categories", null);
        if (cc.moveToFirst() && cc.getLong(0) == 0)
            for (String n : new String[]{"日记","学习","工作","想法"}) ensureCategory(n);
        cc.close();
        Reminders.ensureTable(db); // 提醒/日程表，原地升级不清旧数据
        MemoryDb.migrate(this, db); // 「记得」v2：迁移前备份、只增不改、原始稿冻结、FTS5 索引
        Reminders.ensureChannel(this);
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 2);
        buildUi(); refreshRecs(); refreshKb("");
        new Thread(() -> { Reminders.rescheduleAll(this); }).start(); // 恢复未触发提醒
        int openPage = getIntent().getIntExtra("open_page", -1);
        showPage(openPage >= 0 ? openPage
                : "calendar".equals(getIntent().getStringExtra("open_tab")) ? 2 : 3); // 默认首页
        long openEntry = getIntent().getLongExtra("open_entry", 0);
        if (openEntry > 0) showEntry(openEntry);
        new Thread(this::extractModels).start();
    }

    void buildUi() {
        pal = Design.palette(this); // 设计系统：深浅跟随系统，颜色只走 token
        setTheme(Design.activityTheme(this)); // 默认控件/弹窗跟 App 深浅色走，不跟系统串色
        if (getWindow() != null) {
            getWindow().setStatusBarColor(pal.bg);
            getWindow().setNavigationBarColor(pal.surface);
            if (Build.VERSION.SDK_INT >= 23 && !pal.dark)
                getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        }
        LinearLayout root = new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(pal.bg);
        FrameLayout frame = new FrameLayout(this);
        frame.setLayoutParams(new LinearLayout.LayoutParams(-1, 0, 1)); root.addView(frame);
        // 首页 Dashboard（模块1）；动作复用现有录音/知识库/提醒能力
        homePage = new HomePage(this, db, new HomePage.Actions() {
            public void onRecord() { showPage(0); if (!recording) startRec(); }
            public void onSearch() { showPageForce(5); searchPage.open(); } // 首页搜索入口直达独立搜索页（模块4）
            public void onOpenEntry(long id) { showEntry(id); }
            public void onOpenReminders() { showPage(2); if (todoPage != null) todoPage.showTodos(); }
            public void onSettings() { showPageForce(6); }
            public void onTodaySummary() { prevPage = 3; organizePage.showToday(); showPageForce(7); }
            public void onTodoExtract() { prevPage = 3; organizePage.showTodoExtract(); showPageForce(7); }
            public boolean isRecording() { return recording; }
            public String recordingLabel() {
                long el = System.currentTimeMillis() - recStartMs - pausedAccum
                        - (paused ? System.currentTimeMillis() - pauseStart : 0);
                return "正在录音 " + String.format(Locale.US, "%02d:%02d", el/60000, el/1000%60) + (paused ? "（已暂停）" : "");
            }
            public String categoryName(long id) { return MainActivity.this.categoryName(id); }
        });
        frame.addView(homePage.root);
        // 详情/整理编辑页（模块3）：全屏页，原文只读、整理稿独立
        detailPage = new DetailPage(this, db, pal, new DetailPage.Actions() {
            public void onBack() { showPageForce(prevPage); }
            public void onShare(String t, long c, String b) { shareToMuse(t, c, b); }
            public void onEmail(String t, long c, String b) { emailToMuse(t, c, b); }
            public void onReminder(long id, String t) { editReminder(-1, id, t); }
            public void onOrganize(long id) { prevPage = 4; organizePage.show(id); showPageForce(7); }
            public void onConfirmEvents(long id) { prevPage = 4; eventConfirmPage.show(id); showPageForce(8); }
            public void onOpenEntry(long id) { showEntry(id); }
            public void onChanged() { refreshKb(searchEt.getText().toString().trim()); if (homePage != null) homePage.refresh(); if (searchPage != null) searchPage.refresh(); }
            public String categoryName(long id) { return MainActivity.this.categoryName(id); }
            public void pickCategory(long cur, java.util.function.LongConsumer cb) {
                MainActivity.this.pickCategory(cur, cat -> cb.accept(cat)); }
            public void toast(String t) { MainActivity.this.toast(t); }
            public void onRetranscribe(long id, String audio) {
                if (audio == null || audio.isEmpty()) { toast("这条没有录音文件，无法重新转写"); return; }
                retranscribe(new File(audio), id);
            }
        });
        detailPage.root.setVisibility(View.GONE);
        frame.addView(detailPage.root);
        // 搜索页（模块4）：独立页，FTS5 全文+历史/热门标签/筛选/高亮
        searchPage = new SearchPage(this, db, pal, new SearchPage.Actions() {
            public void onBack() { showPageForce(3); }
            public void onOpenEntry(long id) { showEntry(id); }
            public String categoryName(long id) { return MainActivity.this.categoryName(id); }
        });
        searchPage.root.setVisibility(View.GONE);
        frame.addView(searchPage.root);
        // --- recording page（模块2：沉浸式录音页，真实波形/计时/状态） ---
        recordPage = new RecordPage(this, new RecordPage.Actions() {
            public void onToggleRecord() { if (!recording && !transcribing) startRec(); else if (recording) stopRec(); }
            public void onTogglePause() { togglePause(); }
            public void onDiscard() { confirmDiscard(); }
            public void onMark() { addMark(); }
        });
        recList = new ListView(this);
        recList.setLayoutParams(new LinearLayout.LayoutParams(-1, Design.dp(this, 320)));
        recCatRow = new LinearLayout(this);
        HorizontalScrollView recCatScroll = new HorizontalScrollView(this); recCatScroll.addView(recCatRow);
        recCatScroll.setHorizontalFadingEdgeEnabled(true); recCatScroll.setFadingEdgeLength(Design.dp(this, 24));
        recordPage.listBox().addView(recCatScroll); recordPage.listBox().addView(recList);
        View recEmpty = Design.emptyState(this, pal, "还没有录音。点下方大按钮，说出来就会离线转成文字入库。", null, null);
        recordPage.listBox().addView(recEmpty); recList.setEmptyView(recEmpty);
        recordPage.root.setVisibility(View.GONE);
        frame.addView(recordPage.root);
        // --- knowledge base page ---
        pageKb = new LinearLayout(this); pageKb.setOrientation(LinearLayout.VERTICAL); pageKb.setPadding(Design.dp(this,Design.PAGE_PAD),Design.dp(this,Design.PAGE_PAD),Design.dp(this,Design.PAGE_PAD),Design.dp(this,Design.PAGE_PAD)); pageKb.setBackgroundColor(pal.bg);
        searchEt = new EditText(this); searchEt.setHint("搜我学过的、知道的、关于我的一切…"); Design.styleSearch(searchEt, pal);
        searchEt.addTextChangedListener(new TextWatcher(){ public void afterTextChanged(Editable s){ refreshKb(s.toString().trim()); }
            public void beforeTextChanged(CharSequence s,int a,int b,int c){} public void onTextChanged(CharSequence s,int a,int b,int c){} });
        // 知识库操作分两行等宽，不挤一行
        LinearLayout kbBtns = new LinearLayout(this); kbBtns.setOrientation(LinearLayout.VERTICAL);
        Button addBtn = Design.primaryButton(this, pal, "＋ 新建条目");
        Button expBtn = Design.ghostButton(this, pal, "导出");
        Button impBtn = Design.ghostButton(this, pal, "导入");
        Button catBtn = Design.ghostButton(this, pal, "分类管理");
        Button mcpBtn = Design.ghostButton(this, pal, "MCP 服务");
        LinearLayout kbRow1 = new LinearLayout(this), kbRow2 = new LinearLayout(this);
        kbRow2.setPadding(0, Design.dp(this, Design.GAP_S), 0, 0);
        for (Button b : new Button[]{addBtn, catBtn, mcpBtn}) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
            lp.rightMargin = Design.dp(this, Design.GAP_S); b.setLayoutParams(lp); kbRow1.addView(b);
        }
        for (Button b : new Button[]{expBtn, impBtn}) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
            lp.rightMargin = Design.dp(this, Design.GAP_S); b.setLayoutParams(lp); kbRow2.addView(b);
        }
        kbBtns.addView(kbRow1); kbBtns.addView(kbRow2);
        kbList = new ListView(this);
        kbCatRow = new LinearLayout(this);
        HorizontalScrollView kbCatScroll = new HorizontalScrollView(this); kbCatScroll.addView(kbCatRow);
        kbCatScroll.setHorizontalFadingEdgeEnabled(true); kbCatScroll.setFadingEdgeLength(Design.dp(this, 24));
        pageKb.addView(searchEt); pageKb.addView(kbCatScroll); pageKb.addView(kbBtns); pageKb.addView(kbList);
        View kbEmpty = Design.emptyState(this, pal, "知识库还是空的。录一段话，或点「＋ 新建条目」写下第一条记忆。", null, null);
        pageKb.addView(kbEmpty); kbList.setEmptyView(kbEmpty);
        catBtn.setOnClickListener(v -> manageCategories());
        mcpBtn.setOnClickListener(v -> mcpDialog());
        pageKb.setVisibility(View.GONE); frame.addView(pageKb);
        // --- 待办与提醒页（模块5）：逾期/今日/即将/已完成分组 + 日历双视图 ---
        Calendar nowCal = Calendar.getInstance();
        calYear = nowCal.get(Calendar.YEAR); calMonth = nowCal.get(Calendar.MONTH);
        calSelDay = nowCal.get(Calendar.DAY_OF_MONTH);
        todoPage = new TodoPage(this, db, pal, new TodoPage.Actions() {
            public void onEdit(long id) { editReminder(id, 0, null); }
            public void onNew(int y, int m, int d) { calYear = y; calMonth = m; calSelDay = d; editReminder(-1, 0, null); }
            public void onTodoLine(long entryId, String title) { editReminder(-1, entryId, title); }
            public void onOpenEntry(long id) { showEntry(id); }
            public void onChanged() { if (homePage != null) homePage.refresh(); }
            public void toast(String t) { MainActivity.this.toast(t); }
        });
        todoPage.root.setVisibility(View.GONE);
        frame.addView(todoPage.root);

        // --- 设置 + 备份恢复页（模块6） ---
        settingsPage = new SettingsPage(this, db, pal, recDir, new SettingsPage.Actions() {
            public void onBack() { showPageForce(3); }
            public void onThemeChanged() { recreateToPage(6); }
            public void onRequestMic() { requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1); }
            public void onRequestNotifications() {
                if (Build.VERSION.SDK_INT >= 33)
                    requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 2); }
            public void onOpenExactAlarmSettings() {
                try { startActivity(new Intent("android.settings.REQUEST_SCHEDULE_EXACT_ALARM",
                        Uri.parse("package:" + getPackageName()))); }
                catch (Exception e) { toast("请在系统设置里手动开启"); } }
            public void onOpenAppSettings() {
                try { startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName()))); }
                catch (Exception e) { toast("打开系统设置失败"); } }
            public void onMcp() { mcpDialog(); }
            public boolean isMcpRunning() { return mcpRunning; }
            public void onCreateBackup() { createBackupUi(); }
            public void onRestoreBackup(File f) { confirmRestore(f); }
            public void onShareBackup(File f) { shareFile(f, "application/zip", "分享备份包"); }
            public void onPickRestoreFile() {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.setType("application/zip"); startActivityForResult(i, 8); }
            public void onImport() {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.setType("*/*"); startActivityForResult(i, 7); }
            public void onExport(boolean json) { exportData(json); }
            public void toast(String t) { MainActivity.this.toast(t); }
        });
        settingsPage.root.setVisibility(View.GONE);
        frame.addView(settingsPage.root);
        // --- 本地规则整理页（模块7）：摘要/要点/待办/重要信息/标签/关联，确认才写入 ---
        organizePage = new OrganizePage(this, db, pal, new OrganizePage.Actions() {
            public void onBack() { showPageForce(prevPage); }
            public void onOpenEntry(long id) { prevPage = 3; detailPage.show(id); showPageForce(4); }
            public void onChanged() { refreshKb(searchEt.getText().toString().trim()); if (homePage != null) homePage.refresh(); }
            public void toast(String t) { MainActivity.this.toast(t); }
            public String categoryName(long id) { return MainActivity.this.categoryName(id); }
        });
        organizePage.root.setVisibility(View.GONE);
        frame.addView(organizePage.root);
        // --- 行程确认页：候选逐条确认后才写 reminders ---
        eventConfirmPage = new EventConfirmPage(this, db, pal, new EventConfirmPage.Actions() {
            public void onBack() { showPageForce(prevPage); if (prevPage == 4) detailPage.show(detailPage.currentEntryId()); }
            public void onChanged() { refreshCalendar(); if (homePage != null) homePage.refresh(); }
            public void toast(String t) { MainActivity.this.toast(t); }
        });
        eventConfirmPage.root.setVisibility(View.GONE);
        frame.addView(eventConfirmPage.root);

        addBtn.setOnClickListener(v -> editEntry(-1));
        expBtn.setOnClickListener(v -> exportKb());
        impBtn.setOnClickListener(v -> { Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT); i.setType("*/*"); startActivityForResult(i, 7); });
        recList.setOnItemClickListener((p,v,pos,id) -> recMenu(recFiles.get(pos)));
        kbList.setOnItemClickListener((p,v,pos,id) -> showEntry(kbIds.get(pos)));
        // 底部导航：图标+标签，中央突出圆钮一键开录（调研优先级5）
        root.addView(Design.divider(this, pal));
        LinearLayout nav = new LinearLayout(this);
        nav.setBackgroundColor(pal.surface);
        nav.setGravity(Gravity.CENTER_VERTICAL);
        nav.setPadding(Design.dp(this,8), Design.dp(this,8), Design.dp(this,8), Design.dp(this,12));
        String[] navLabelsTxt = {"首页","知识库","日历","录音"};
        int[] navPages = {3,1,2,0};
        int[] navIconRes = {R.drawable.ic_home, R.drawable.ic_book, R.drawable.ic_calendar, R.drawable.ic_list};
        for (int i = 0; i < 4; i++) {
            if (i == 2) { // 中央录音圆钮
                ImageButton mic = new ImageButton(this);
                mic.setImageResource(R.drawable.ic_mic);
                mic.setColorFilter(pal.onBrand);
                android.graphics.drawable.GradientDrawable circ = new android.graphics.drawable.GradientDrawable();
                circ.setShape(android.graphics.drawable.GradientDrawable.OVAL);
                circ.setColor(pal.brand);
                mic.setBackground(circ);
                mic.setPadding(Design.dp(this,16), Design.dp(this,16), Design.dp(this,16), Design.dp(this,16));
                LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(Design.dp(this,64), Design.dp(this,64));
                mlp.setMargins(Design.dp(this,8), 0, Design.dp(this,8), 0);
                mic.setLayoutParams(mlp);
                mic.setContentDescription("一键开始录音");
                Design.pressable(mic, pal);
                mic.setOnClickListener(v -> { showPage(0); if (!recording && !transcribing) startRec(); });
                nav.addView(mic);
            }
            LinearLayout cell = new LinearLayout(this);
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.setGravity(Gravity.CENTER);
            cell.setPadding(0, Design.dp(this,6), 0, Design.dp(this,6));
            cell.setLayoutParams(new LinearLayout.LayoutParams(0,-2,1));
            ImageView icon = new ImageView(this);
            icon.setImageResource(navIconRes[i]);
            icon.setLayoutParams(new LinearLayout.LayoutParams(Design.dp(this,24), Design.dp(this,24)));
            cell.addView(icon);
            TextView lab = Design.text(this, pal, navLabelsTxt[i], 12, pal.text2, false);
            lab.setGravity(Gravity.CENTER);
            cell.addView(lab);
            final int pg = navPages[i];
            cell.setContentDescription(navLabelsTxt[i]);
            Design.pressable(cell, pal);
            cell.setOnClickListener(v -> showPage(pg));
            navCells[i] = cell; navIcons[i] = icon; navLabels[i] = lab;
            nav.addView(cell);
        }
        root.addView(nav);
        setContentView(root);
    }

    // ---------- models ----------
    File modelFile(String name) { return new File(getFilesDir(), name); }
    void extractModels() {
        for (String name : new String[]{"zh.tzf","silero_vad.onnx","tinypar.tpar"}) {
            File f = modelFile(name);
            if (f.exists() && f.length() > 1000) continue;
            try (InputStream in = getAssets().open(name); FileOutputStream out = new FileOutputStream(f)) {
                byte[] buf = new byte[65536]; int n; while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            } catch (IOException e) { ui.post(() -> recordPage.showError("模型解压失败: " + name)); }
        }
    }

    // ---------- recording ----------
    void startRec() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            recordPage.showError("没有麦克风权限，无法录音。请在系统设置里允许「记得」使用麦克风。");
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
            return;
        }
        if (recDir.getUsableSpace() < 50L * 1024 * 1024) {
            recordPage.showError("存储空间不足（剩余不到 50MB），先清理空间再录音。");
            return;
        }
        int sr = 16000, min = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) { recordPage.showError("麦克风初始化失败（设备不支持 16kHz 录音）"); return; }
        recorder = new AudioRecord(MediaRecorder.AudioSource.MIC, sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, 64000));
        if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
            recorder.release(); recorder = null;
            recordPage.showError("麦克风初始化失败，可能被其他应用占用。");
            return;
        }
        pcmBuf = new ByteArrayOutputStream(); recording = true; paused = false; pausedAccum = 0; recMarks.clear(); recordPage.showMarks(recMarks);
        recStartMs = System.currentTimeMillis();
        recorder.startRecording();
        recordPage.clearWave(); recordPage.setTimer(0); recordPage.showRecording(false);
        recThread = new Thread(() -> {
            byte[] buf = new byte[3200];
            while (recording) {
                int n = recorder.read(buf, 0, buf.length);
                if (n < 0) { // 异常中断：如实报错并停录，已录部分保留转写
                    ui.post(() -> { recordPage.showError("录音被中断（错误码 " + n + "），已录部分将保存转写。"); if (recording) stopRec(); });
                    break;
                }
                if (n > 0 && !paused) {
                    synchronized (pcmBuf) { pcmBuf.write(buf, 0, n); }
                    int peak = 0; for (int i = 0; i + 1 < n; i += 2) { int s = Math.abs((short)(buf[i] | (buf[i+1] << 8))); if (s > peak) peak = s; }
                    float level = peak / 32768f; // 真实采样峰值，波形据此绘制
                    ui.post(() -> recordPage.pushLevel(level));
                }
            }
        }); recThread.start();
        ui.postDelayed(this::tick, 200);
    }
    void tick() {
        if (!recording) return;
        long el = System.currentTimeMillis() - recStartMs - pausedAccum - (paused ? System.currentTimeMillis() - pauseStart : 0);
        recordPage.setTimer(el);
        ui.postDelayed(this::tick, 200);
    }
    void addMark() {
        if (!recording || paused) return;
        long el = System.currentTimeMillis() - recStartMs - pausedAccum;
        recMarks.add(el);
        recordPage.showMarks(recMarks);
        toast("已打点 " + String.format(Locale.US, "%02d:%02d", el/60000, el/1000%60));
    }
    void togglePause() {
        if (!recording) return;
        if (!paused) { paused = true; pauseStart = System.currentTimeMillis(); }
        else { paused = false; pausedAccum += System.currentTimeMillis() - pauseStart; }
        recordPage.showRecording(paused);
    }
    void confirmDiscard() {
        if (!recording) return;
        Design.dialog(this).setTitle("放弃这次录音？")
            .setMessage("已录内容不会保存、不会转写。")
            .setPositiveButton("放弃", (d, w) -> discardRec())
            .setNegativeButton("继续录音", null).show();
    }
    void discardRec() {
        recording = false; paused = false;
        try { recThread.join(1000); } catch (Exception ignored) {}
        if (recorder != null) { try { recorder.stop(); } catch (Exception ignored) {} recorder.release(); recorder = null; }
        synchronized (pcmBuf) { pcmBuf.reset(); }
        recordPage.setTimer(0); recordPage.clearWave();
        recordPage.showIdle("已放弃这次录音");
    }
    void stopRec() {
        recording = false; paused = false;
        try { recThread.join(1000); } catch (Exception ignored) {}
        recorder.stop(); recorder.release(); recorder = null;
        byte[] pcm; synchronized (pcmBuf) { pcm = pcmBuf.toByteArray(); }
        if (pcm.length < 16000) { recordPage.showIdle("准备好了"); recordPage.showError("录音太短（不到 0.5 秒），没有保存。"); return; }
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        File wav = new File(recDir, stamp + ".wav");
        try { writeWav(wav, pcm); } catch (IOException e) { recordPage.showIdle("准备好了"); recordPage.showError("保存录音失败，可能是存储空间不足。"); return; }
        refreshRecs();
        if (!getSharedPreferences("settings", MODE_PRIVATE).getBoolean("auto_transcribe", true)) {
            recordPage.showIdle("已保存录音（自动转写已关，可在列表手动转写）");
            toast("录音已保存，未自动转写");
            return;
        }
        transcribing = true; recordPage.showTranscribing();
        // 转写与 LLM 共用串行队列：永不同时高负载推理
        AutoOrganizer.submitInference(() -> {
            float[] floats = new float[pcm.length / 2];
            for (int i = 0; i < floats.length; i++) floats[i] = (short)(pcm[2*i] | (pcm[2*i+1] << 8)) / 32768f;
            String text = transcribePcm(floats);
            long now = System.currentTimeMillis();
            String title = "录音 " + new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date(now));
            String marks = null;
            if (!recMarks.isEmpty()) { StringBuilder mb = new StringBuilder();
                for (int i = 0; i < recMarks.size(); i++) { if (i > 0) mb.append(","); mb.append(recMarks.get(i) / 1000); }
                marks = mb.toString(); }
            long entryId = saveTranscription(wav, title, text, marks);
            ui.post(() -> afterTranscribe(title, now, text, wav, entryId));
        });
    }

    // ---------- 转写全链：诊断 / 空结果重试 / 原文冻结入库 ----------
    volatile String lastTranscribeDiag = "";
    static boolean transcribeFailed(String text) {
        return text == null || text.trim().isEmpty()
                || text.startsWith("模型加载失败") || text.startsWith("转写初始化失败");
    }
    String transcribePcm(float[] floats) {
        float peak = 0; double sq = 0;
        for (float v : floats) { peak = Math.max(peak, Math.abs(v)); sq += (double) v * v; }
        double rms = floats.length == 0 ? 0 : Math.sqrt(sq / floats.length);
        String text = nativeTranscribe(modelFile("zh.tzf").getAbsolutePath(),
                modelFile("silero_vad.onnx").getAbsolutePath(),
                modelFile("tinypar.tpar").getAbsolutePath(), floats);
        String diag = String.format(Locale.US, "时长 %.1f 秒 · 峰值 %.2f · RMS %.3f · 识别 %d 字",
                floats.length / 16000.0, peak, rms, text == null ? 0 : text.trim().length());
        if (transcribeFailed(text) && peak > 0.001f && peak < 0.9f) {
            // 空结果且音量偏低：归一化增益再试一次（VAD/识别对低音量不敏感时兜底）
            float gain = Math.min(0.95f / peak, 12f);
            float[] loud = new float[floats.length];
            for (int i = 0; i < floats.length; i++) loud[i] = Math.max(-1f, Math.min(1f, floats[i] * gain));
            String retry = nativeTranscribe(modelFile("zh.tzf").getAbsolutePath(),
                    modelFile("silero_vad.onnx").getAbsolutePath(),
                    modelFile("tinypar.tpar").getAbsolutePath(), loud);
            diag += String.format(Locale.US, " · 增益 x%.1f 重试识别 %d 字", gain,
                    retry == null ? 0 : retry.trim().length());
            if (!transcribeFailed(retry)) text = retry;
        }
        lastTranscribeDiag = diag;
        android.util.Log.i("JideASR", diag + " text=" + (text == null ? "null" : text.trim()));
        return text == null ? "" : text;
    }
    /** 条目 + 原始转写冻结同事务入库；同音频已有条目则更新正文（重新转写不堆重复条目）。 */
    long saveTranscription(File wav, String title, String text, String marks) {
        long now = System.currentTimeMillis();
        long entryId = -1;
        db.beginTransaction();
        try {
            Cursor c = db.rawQuery("SELECT id FROM entries WHERE audio=? ORDER BY created DESC LIMIT 1",
                    new String[]{wav.getAbsolutePath()});
            if (c.moveToFirst()) entryId = c.getLong(0);
            c.close();
            ContentValues cv = new ContentValues();
            cv.put("body", text); cv.put("updated", now);
            if (marks != null && !marks.isEmpty()) cv.put("marks", marks);
            if (entryId > 0) {
                db.update("entries", cv, "id=?", new String[]{String.valueOf(entryId)});
            } else {
                cv.put("title", title); cv.put("tags", "录音"); cv.put("created", now);
                cv.put("audio", wav.getAbsolutePath()); cv.put("category_id", recCategory(wav.getAbsolutePath()));
                entryId = db.insert("entries", null, cv);
            }
            if (entryId > 0 && !text.trim().isEmpty()) {
                Cursor t = db.rawQuery("SELECT raw_text FROM transcripts WHERE entry_id=?",
                        new String[]{String.valueOf(entryId)});
                boolean hasRaw = t.moveToFirst() && t.getString(0) != null && !t.getString(0).trim().isEmpty();
                boolean hasRow = t.getCount() > 0; t.close();
                if (!hasRow) { // 原文冻结：transcripts 触发器保护，永不改
                    ContentValues tv = new ContentValues();
                    tv.put("entry_id", entryId); tv.put("raw_text", text);
                    tv.put("language", "zh-Hans"); tv.put("model", "tinyasr-zh");
                    tv.put("source", "recording"); tv.put("created", now);
                    db.insert("transcripts", null, tv);
                } else if (!hasRaw) {
                    android.util.Log.w("JideASR", "transcripts 已有空行，正文以 entries.body 显示 entry=" + entryId);
                }
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        return entryId;
    }
    void afterTranscribe(String title, long createdMs, String text, File wav, long entryId) {
        transcribing = false; recordPage.showIdle("准备好了"); recordPage.showResult(text);
        refreshKb(""); if (curPage == 3) homePage.refresh();
        if (curPage == 4 && entryId > 0) detailPage.show(entryId);
        if (transcribeFailed(text)) {
            toast("未识别到文字，录音已保存");
            Design.dialog(this).setTitle("未识别到文字")
                .setMessage("这段录音没有转出文字（" + lastTranscribeDiag + "）。录音已保存，可重新转写；说话靠近一点、环境安静些更容易识别。")
                .setPositiveButton("重新转写", (d, w) -> retranscribe(wav, entryId))
                .setNegativeButton("知道了", null).show();
        } else {
            toast("已转写并入库");
            promptSendToMuse(title, createdMs, text);
            // 原文已保存、UI 已刷新，再后台异步整理（串行队列，失败回退规则引擎）
            if (entryId > 0 && AutoOrganizer.autoEnabled(this)) {
                toast(AutoOrganizer.activeEngineLabel(this) + " 整理中…");
                AutoOrganizer.organizeAndSave(this, db, entryId, (result, fromLlm, failure) ->
                    ui.post(() -> {
                        int pending = OrganizeStore.pendingCount(db, entryId);
                        toast("已整理（" + RemoteOrganizer.engineLabel(result.origin) + "）"
                                + (pending > 0 ? "，" + pending + " 条行程待确认" : "")
                                + (failure != null ? "；" + failure : ""));
                        refreshKb(""); if (homePage != null) homePage.refresh();
                        if (curPage == 4) detailPage.show(entryId);
                    }));
            }
        }
    }
    void writeWav(File f, byte[] pcm) throws IOException {
        try (FileOutputStream o = new FileOutputStream(f)) {
            int sr = 16000; byte[] h = new byte[44];
            System.arraycopy("RIFF".getBytes(),0,h,0,4); putInt(h,4,36+pcm.length);
            System.arraycopy("WAVEfmt ".getBytes(),0,h,8,8); putInt(h,16,16); putShort(h,20,1); putShort(h,22,1);
            putInt(h,24,sr); putInt(h,28,sr*2); putShort(h,32,2); putShort(h,34,16);
            System.arraycopy("data".getBytes(),0,h,36,4); putInt(h,40,pcm.length);
            o.write(h); o.write(pcm);
        }
    }
    void putInt(byte[] b,int o,int v){ b[o]=(byte)v;b[o+1]=(byte)(v>>8);b[o+2]=(byte)(v>>16);b[o+3]=(byte)(v>>24); }
    void putShort(byte[] b,int o,int v){ b[o]=(byte)v;b[o+1]=(byte)(v>>8); }

    void refreshRecs() {
        recFiles.clear(); List<String> labels = new ArrayList<>();
        File[] fs = recDir.listFiles((d,n) -> n.endsWith(".wav"));
        if (fs != null) { Arrays.sort(fs, (a,b) -> Long.compare(b.lastModified(), a.lastModified()));
            for (File f : fs) { long cat = recCategory(f.getAbsolutePath());
                if (recFilterCat >= 0 && cat != recFilterCat) continue;
                recFiles.add(f); long sec = Math.max(0,(f.length()-44)/32000);
                labels.add(f.getName().replace(".wav","") + "  ·  " + sec/60 + ":" + String.format(Locale.US,"%02d",sec%60)
                        + "  [" + categoryName(cat) + "]"); } }
        recAdapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, labels); recList.setAdapter(recAdapter);
        buildCatRow(recCatRow, true);
    }
    void recMenu(File f) {
        Design.dialog(this).setTitle(f.getName())
            .setItems(new String[]{"播放/停止","改分类","重新转写","发转写给 Muse","发邮件给 Muse","分享音频","删除"}, (d,w) -> {
                if (w == 0) playToggle(f);
                else if (w == 1) pickCategory(recCategory(f.getAbsolutePath()), cat -> {
                        setRecCategory(f.getAbsolutePath(), cat); refreshRecs(); refreshKb(searchEt.getText().toString().trim());
                        toast("已归到「" + categoryName(cat) + "」"); });
                else if (w == 2) retranscribe(f);
                else if (w == 3) sendRecToMuse(f, false);
                else if (w == 4) sendRecToMuse(f, true);
                else if (w == 5) shareFile(f, "audio/wav");
                else Design.dialog(this).setMessage("删除这条录音？（知识库条目保留）")
                    .setPositiveButton("删除",(x,y)->{ f.delete(); db.delete("recordings","path=?",new String[]{f.getAbsolutePath()}); refreshRecs(); }).setNegativeButton("取消",null).show();
            }).show();
    }
    void playToggle(File f) {
        if (player != null && f.getAbsolutePath().equals(playingPath)) { player.stop(); player.release(); player=null; return; }
        if (player != null) { player.release(); }
        player = new MediaPlayer();
        try { player.setDataSource(f.getAbsolutePath()); player.prepare(); player.start(); playingPath = f.getAbsolutePath();
            player.setOnCompletionListener(mp -> { mp.release(); player = null; }); } catch (IOException e) { toast("播放失败"); }
    }
    void retranscribe(File f) { retranscribe(f, -1); }
    void retranscribe(File f, long refreshEntryId) {
        if (transcribing) { toast("正在转写，稍等"); return; }
        transcribing = true; recordPage.showTranscribing();
        AutoOrganizer.submitInference(() -> {
            try {
                byte[] all = readAll(new FileInputStream(f)); int off = 44;
                float[] floats = new float[Math.max(0,(all.length-off)/2)];
                for (int i=0;i<floats.length;i++) floats[i] = (short)((all[off+2*i] & 0xff) | (all[off+2*i+1]<<8))/32768f;
                String text = transcribePcm(floats);
                long now = System.currentTimeMillis();
                String title = "录音 " + f.getName().replace(".wav","");
                long entryId = saveTranscription(f, title, text, null);
                ui.post(() -> afterTranscribe(title, now, text, f, entryId > 0 ? entryId : refreshEntryId));
            } catch (IOException e) { ui.post(() -> { transcribing = false; recordPage.showIdle("准备好了"); recordPage.showError("读取录音失败"); }); }
        });
    }

    // ---------- knowledge base ----------
    void refreshKb(String q) {
        kbIds.clear(); List<String> labels = new ArrayList<>();
        StringBuilder sql = new StringBuilder("SELECT id,title,tags,created,body,IFNULL(category_id,0) FROM entries WHERE 1=1");
        List<String> args = new ArrayList<>();
        if (kbFilterCat >= 0) { sql.append(" AND IFNULL(category_id,0)=?"); args.add(String.valueOf(kbFilterCat)); }
        if (!q.isEmpty()) {
            List<Long> ftsIds = MemoryDb.searchIds(db, q); // FTS5 全文；null=回退子串
            if (ftsIds != null) {
                if (ftsIds.isEmpty()) sql.append(" AND 1=0");
                else { sql.append(" AND id IN (");
                    for (int i = 0; i < ftsIds.size(); i++) { if (i > 0) sql.append(","); sql.append("?"); args.add(String.valueOf(ftsIds.get(i))); }
                    sql.append(")"); }
            } else { String like = "%" + q + "%";
                sql.append(" AND (title LIKE ? OR body LIKE ? OR tags LIKE ?"
                        + " OR EXISTS (SELECT 1 FROM transcripts t WHERE t.entry_id=entries.id AND t.raw_text LIKE ?)"
                        + " OR EXISTS (SELECT 1 FROM edited_notes n WHERE n.entry_id=entries.id AND n.content LIKE ?))");
                for (int i = 0; i < 5; i++) args.add(like); } }
        sql.append(" ORDER BY updated DESC");
        Cursor c = db.rawQuery(sql.toString(), args.toArray(new String[0]));
        SimpleDateFormat df = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
        while (c.moveToNext()) { kbIds.add(c.getLong(0));
            String body = c.getString(4); if (body == null) body = "";
            String snip = body.replace("\n"," "); if (snip.length() > 60) snip = snip.substring(0,60) + "…";
            labels.add(c.getString(1) + "  [" + categoryName(c.getLong(5)) + " · " + c.getString(2) + "]\n"
                    + df.format(new Date(c.getLong(3))) + "  " + snip); }
        c.close();
        kbAdapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, labels); kbList.setAdapter(kbAdapter);
        if (kbCatRow != null) buildCatRow(kbCatRow, false);
    }
    void showEntry(long id) {
        if (curPage != 4) prevPage = curPage;
        detailPage.show(id);
        showPageForce(4);
    }
    void editEntry(long id) {
        if (curPage != 4) prevPage = curPage;
        detailPage.showEdit(id);
        showPageForce(4);
    }
    void exportKb() { exportData(false); }
    /** 导出开放格式（模块6）：JSON 带 schema_version 全量，或 Markdown 阅读版。 */
    void exportData(boolean json) {
        new Thread(() -> {
            try {
                File dir = new File(getExternalFilesDir(null), "export"); dir.mkdirs();
                File f;
                if (json) {
                    f = new File(dir, "knowledge.json");
                    writeFile(f, BackupManager.buildExportJson(db).toString(2));
                } else {
                    f = new File(dir, "knowledge.md");
                    writeFile(f, BackupManager.buildMarkdown(db));
                }
                MemoryDb.audit(db, "user", json ? "export_json" : "export_markdown", f.getName(), "ok");
                ui.post(() -> { toast("已导出，可在分享面板选 Muse 或邮件");
                    shareFile(f, json ? "application/json" : "text/markdown", "导出记忆库（可选 Muse / 邮件）"); });
            } catch (Exception e) { ui.post(() -> toast("导出失败: " + e.getMessage())); }
        }).start();
    }
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null || data.getData() == null) return;
        if (req == 8) { // 从文件恢复：先拷到缓存再走校验/确认流程
            Uri uri = data.getData();
            new Thread(() -> {
                try {
                    File tmp = new File(getCacheDir(), "restore-pick-" + System.currentTimeMillis() + ".zip");
                    try (InputStream in = getContentResolver().openInputStream(uri);
                         FileOutputStream out = new FileOutputStream(tmp)) {
                        byte[] buf = new byte[65536]; int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    }
                    ui.post(() -> confirmRestore(tmp));
                } catch (Exception e) { ui.post(() -> toast("读取备份文件失败: " + e.getMessage())); }
            }).start();
            return;
        }
        if (req != 7) return;
        Uri uri = data.getData();
        ProgressDialog pd = progressDialog("正在导入…");
        new Thread(() -> {
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                String text = new String(readAll(in), "UTF-8");
                BackupManager.ImportResult r = BackupManager.importData(db, text, recDir);
                Reminders.rescheduleAll(this);
                ui.post(() -> { pd.dismiss(); toast("导入完成：" + r.summary());
                    refreshKb(""); if (homePage != null) homePage.refresh();
                    if (settingsPage != null && curPage == 6) settingsPage.refresh(); });
            } catch (Exception e) {
                ui.post(() -> { pd.dismiss(); toast("导入失败（已回滚，旧数据未动）: " + e.getMessage()); });
            }
        }).start();
    }
    ProgressDialog progressDialog(String title) {
        ProgressDialog pd = new ProgressDialog(this, Design.dialogTheme(this));
        pd.setTitle(title);
        pd.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
        pd.setMax(100); pd.setCancelable(false);
        pd.show(); Design.styleDialog(pd);
        return pd;
    }
    void recreateToPage(int page) {
        Intent i = new Intent(this, MainActivity.class);
        i.putExtra("open_page", page);
        finish();
        startActivity(i);
    }
    // ---------- 备份与恢复（模块6） ----------
    void createBackupUi() {
        if (recording || transcribing) { toast("录音/转写中，先结束再备份"); return; }
        ProgressDialog pd = progressDialog("正在创建备份…");
        new Thread(() -> {
            try {
                BackupManager.BackupInfo info = BackupManager.createBackup(this, db, recDir,
                        (stage, pct) -> ui.post(() -> { pd.setMessage(stage); pd.setProgress(pct); }));
                ui.post(() -> { pd.dismiss();
                    if (settingsPage != null) settingsPage.refresh();
                    Design.dialog(this).setTitle("备份完成")
                        .setMessage(info.file.getName() + "\n" + info.summary()
                                + "\n\n建议分享一份到电脑/云盘，手机丢了也能恢复。")
                        .setPositiveButton("分享备份包", (d, w) -> shareFile(info.file, "application/zip", "分享备份包"))
                        .setNegativeButton("就放手机里", null).show(); });
            } catch (Exception e) {
                ui.post(() -> { pd.dismiss(); toast("备份失败: " + e.getMessage()); });
            }
        }).start();
    }
    void confirmRestore(File f) {
        if (recording || transcribing) { toast("录音/转写中，先结束再恢复"); return; }
        ProgressDialog pd = progressDialog("正在校验备份…");
        new Thread(() -> {
            try {
                BackupManager.BackupInfo info = BackupManager.verify(f,
                        (stage, pct) -> ui.post(() -> { pd.setMessage(stage); pd.setProgress(pct); }));
                ui.post(() -> { pd.dismiss();
                    Design.dialog(this).setTitle("恢复这个备份？")
                        .setMessage(info.file.getName() + "\n" + info.summary()
                                + "\n\n恢复会用备份内容替换当前全部记忆、录音与提醒。"
                                + "恢复前自动留回滚副本，失败自动还原。")
                        .setPositiveButton("确认恢复", (d, w) -> doRestore(f))
                        .setNegativeButton("取消", null).show(); });
            } catch (Exception e) {
                ui.post(() -> { pd.dismiss();
                    Design.dialog(this).setTitle("备份校验未通过")
                        .setMessage(e.getMessage() + "\n\n现有数据未做任何改动。")
                        .setPositiveButton("知道了", null).show(); });
            }
        }).start();
    }
    void doRestore(File f) {
        ProgressDialog pd = progressDialog("正在恢复…");
        stopMcp();
        new Thread(() -> {
            try {
                db.close(); // 替换库文件前必须关闭，恢复后重建界面重新打开
                BackupManager.restoreFiles(this, f, recDir,
                        (stage, pct) -> ui.post(() -> { pd.setMessage(stage); pd.setProgress(pct); }));
                ui.post(() -> { pd.dismiss(); toast("恢复完成，正在重新打开");
                    recreateToPage(6); });
            } catch (Exception e) {
                ui.post(() -> { pd.dismiss();
                    Design.dialog(this).setTitle("恢复失败")
                        .setMessage(e.getMessage() + "\n\n已尝试回滚到恢复前状态，点确定重新打开确认。")
                        .setPositiveButton("重新打开", (d, w) -> recreateToPage(6)).show(); });
            }
        }).start();
    }

    // ---------- 分类管理 ----------
    interface CatCallback { void onPick(long catId); }
    long ensureCategory(String name) {
        name = name.trim(); if (name.isEmpty() || name.equals("未分类")) return 0;
        Cursor c = db.rawQuery("SELECT id FROM categories WHERE name=?", new String[]{name});
        if (c.moveToFirst()) { long id = c.getLong(0); c.close(); return id; }
        c.close();
        ContentValues cv = new ContentValues(); cv.put("name", name); cv.put("created", System.currentTimeMillis());
        return db.insert("categories", null, cv);
    }
    String categoryName(long id) {
        if (id <= 0) return "未分类";
        Cursor c = db.rawQuery("SELECT name FROM categories WHERE id=?", new String[]{String.valueOf(id)});
        String n = c.moveToFirst() ? c.getString(0) : "未分类"; c.close(); return n;
    }
    // 返回 [ids, names]，按创建顺序
    Object[] categoryList() {
        List<Long> ids = new ArrayList<>(); List<String> names = new ArrayList<>();
        Cursor c = db.rawQuery("SELECT id,name FROM categories ORDER BY id", null);
        while (c.moveToNext()) { ids.add(c.getLong(0)); names.add(c.getString(1)); }
        c.close(); return new Object[]{ids, names};
    }
    long recCategory(String path) {
        Cursor c = db.rawQuery("SELECT category_id FROM recordings WHERE path=?", new String[]{path});
        long cat = c.moveToFirst() ? c.getLong(0) : 0; c.close(); return cat;
    }
    void setRecCategory(String path, long cat) {
        ContentValues cv = new ContentValues(); cv.put("path", path); cv.put("category_id", cat);
        db.insertWithOnConflict("recordings", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
        ContentValues ev = new ContentValues(); ev.put("category_id", cat);
        db.update("entries", ev, "audio=?", new String[]{path}); // 已入库转写跟着改
    }
    void pickCategory(long current, CatCallback cb) {
        Object[] cl = categoryList();
        @SuppressWarnings("unchecked") List<Long> ids = (List<Long>) cl[0];
        @SuppressWarnings("unchecked") List<String> names = (List<String>) cl[1];
        List<String> items = new ArrayList<>(); items.add("未分类" + (current==0?" ✓":""));
        for (int i=0;i<ids.size();i++) items.add(names.get(i) + (ids.get(i)==current?" ✓":""));
        items.add("＋ 新建分类…");
        Design.dialog(this).setTitle("选择分类")
            .setItems(items.toArray(new String[0]), (d,w) -> {
                if (w == 0) cb.onPick(0);
                else if (w <= ids.size()) cb.onPick(ids.get(w-1));
                else {
                    EditText et = new EditText(this); et.setHint("分类名，如：茶 / 创业 / 家人");
                    Design.dialog(this).setTitle("新建分类").setView(et)
                        .setPositiveButton("创建", (x,y) -> { String n = et.getText().toString().trim();
                            if (n.isEmpty()) { toast("分类名不能为空"); return; }
                            cb.onPick(ensureCategory(n)); })
                        .setNegativeButton("取消", null).show();
                }
            }).show();
    }
    // 分类筛选条：全部 / 各分类 / 未分类，带条目数（录音页数录音，知识库页数条目）
    void buildCatRow(LinearLayout row, boolean forRec) {
        if (row == null) return;
        row.removeAllViews();
        Object[] cl = categoryList();
        @SuppressWarnings("unchecked") List<Long> ids = (List<Long>) cl[0];
        @SuppressWarnings("unchecked") List<String> names = (List<String>) cl[1];
        List<Long> allIds = new ArrayList<>(); allIds.add(-1L); allIds.addAll(ids); allIds.add(0L);
        List<String> allNames = new ArrayList<>(); allNames.add("全部"); allNames.addAll(names); allNames.add("未分类");
        for (int i=0;i<allIds.size();i++) {
            long cid = allIds.get(i);
            int count;
            if (forRec) { count = 0; File[] fs = recDir.listFiles((d,n) -> n.endsWith(".wav"));
                if (fs != null) for (File f : fs) if (cid < 0 || recCategory(f.getAbsolutePath()) == cid) count++; }
            else { Cursor c = cid < 0 ? db.rawQuery("SELECT COUNT(*) FROM entries", null)
                    : db.rawQuery("SELECT COUNT(*) FROM entries WHERE IFNULL(category_id,0)=?", new String[]{String.valueOf(cid)});
                count = c.moveToFirst() ? (int) c.getLong(0) : 0; c.close(); }
            long cur = forRec ? recFilterCat : kbFilterCat;
            Button b = Design.chipButton(this, pal,
                    allNames.get(i) + " " + count + (cid == cur ? " ✓" : ""), cid == cur);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.rightMargin = Design.dp(this, Design.GAP_S);
            lp.topMargin = Design.dp(this, Design.GAP_S); lp.bottomMargin = Design.dp(this, Design.GAP_S);
            b.setLayoutParams(lp);
            b.setOnClickListener(v -> { if (forRec) { recFilterCat = cid; refreshRecs(); }
                else { kbFilterCat = cid; refreshKb(searchEt.getText().toString().trim()); } });
            row.addView(b);
        }
    }
    void manageCategories() {
        Object[] cl = categoryList();
        @SuppressWarnings("unchecked") List<Long> ids = (List<Long>) cl[0];
        @SuppressWarnings("unchecked") List<String> names = (List<String>) cl[1];
        List<String> items = new ArrayList<>();
        for (int i=0;i<ids.size();i++) {
            Cursor c = db.rawQuery("SELECT COUNT(*) FROM entries WHERE IFNULL(category_id,0)=?",
                    new String[]{String.valueOf(ids.get(i))});
            long n = c.moveToFirst() ? c.getLong(0) : 0; c.close();
            items.add(names.get(i) + "（" + n + " 条）");
        }
        items.add("＋ 新建分类…");
        Design.dialog(this).setTitle("分类管理（未分类为系统类）")
            .setItems(items.toArray(new String[0]), (d,w) -> {
                if (w == ids.size()) {
                    EditText et = new EditText(this); et.setHint("分类名");
                    Design.dialog(this).setTitle("新建分类").setView(et)
                        .setPositiveButton("创建", (x,y) -> { String n = et.getText().toString().trim();
                            if (!n.isEmpty()) { ensureCategory(n); refreshAll(); } })
                        .setNegativeButton("取消", null).show();
                } else {
                    long cid = ids.get(w); String old = names.get(w);
                    Design.dialog(this).setTitle(old)
                        .setItems(new String[]{"重命名","删除分类（条目变未分类，不删内容）"}, (x,y) -> {
                            if (y == 0) {
                                EditText et = new EditText(this); et.setText(old);
                                Design.dialog(this).setTitle("重命名分类").setView(et)
                                    .setPositiveButton("保存", (a,b2) -> { String n = et.getText().toString().trim();
                                        if (n.isEmpty() || n.equals("未分类")) { toast("名字不合法"); return; }
                                        ContentValues cv = new ContentValues(); cv.put("name", n);
                                        try { db.update("categories", cv, "id=?", new String[]{String.valueOf(cid)}); }
                                        catch (Exception e) { toast("已有同名分类"); return; }
                                        refreshAll(); })
                                    .setNegativeButton("取消", null).show();
                            } else {
                                Design.dialog(this).setMessage("删除分类「" + old + "」？里面的录音和条目不会删，变为未分类。")
                                    .setPositiveButton("删除", (a,b2) -> {
                                        ContentValues cv = new ContentValues(); cv.put("category_id", 0);
                                        db.update("entries", cv, "category_id=?", new String[]{String.valueOf(cid)});
                                        db.update("recordings", cv, "category_id=?", new String[]{String.valueOf(cid)});
                                        db.delete("categories", "id=?", new String[]{String.valueOf(cid)});
                                        if (recFilterCat == cid) recFilterCat = -1;
                                        if (kbFilterCat == cid) kbFilterCat = -1;
                                        refreshAll(); toast("分类已删除，内容保留在未分类"); })
                                    .setNegativeButton("取消", null).show();
                            }
                        }).show();
                }
            }).show();
    }
    void refreshAll() { refreshRecs(); refreshKb(searchEt == null ? "" : searchEt.getText().toString().trim()); }

    // ---------- 日历 / 提醒（全部在本软件内，不连别的） ----------
    void showPage(int p) {
        if (recording && p != 0 && curPage == 0) { // 录音中离开：退出确认
            Design.dialog(this).setTitle("正在录音")
                .setMessage("离开录音页不会停止录音，录音会继续。确定离开？")
                .setPositiveButton("离开", (d, w) -> showPageForce(p))
                .setNegativeButton("留在录音页", null).show();
            return;
        }
        showPageForce(p);
    }
    public void onBackPressed() {
        if (recording) { confirmDiscard(); return; } // 录音中返回=退出确认
        if (curPage == 4) { detailPage.stopPlayer(); showPageForce(prevPage); return; }
        if (curPage == 5) { showPageForce(3); return; }
        if (curPage == 6) { showPageForce(3); return; }
        if (curPage == 7) { showPageForce(prevPage); return; }
        if (curPage == 8) { showPageForce(prevPage); if (prevPage == 4) detailPage.show(detailPage.currentEntryId()); return; }
        if (curPage != 3) { showPage(3); return; }
        super.onBackPressed();
    }
    void showPageForce(int p) {
        curPage = p;
        recordPage.root.setVisibility(p == 0 ? View.VISIBLE : View.GONE);
        pageKb.setVisibility(p == 1 ? View.VISIBLE : View.GONE);
        if (todoPage != null) todoPage.root.setVisibility(p == 2 ? View.VISIBLE : View.GONE);
        if (homePage != null) homePage.root.setVisibility(p == 3 ? View.VISIBLE : View.GONE);
        if (detailPage != null) { detailPage.root.setVisibility(p == 4 ? View.VISIBLE : View.GONE); if (p != 4) detailPage.stopPlayer(); }
        if (searchPage != null) searchPage.root.setVisibility(p == 5 ? View.VISIBLE : View.GONE);
        if (settingsPage != null) settingsPage.root.setVisibility(p == 6 ? View.VISIBLE : View.GONE);
        if (organizePage != null) organizePage.root.setVisibility(p == 7 ? View.VISIBLE : View.GONE);
        if (eventConfirmPage != null) eventConfirmPage.root.setVisibility(p == 8 ? View.VISIBLE : View.GONE);
        View cur = p == 0 ? recordPage.root : p == 1 ? pageKb : p == 2 ? todoPage.root : p == 4 ? detailPage.root : p == 5 ? searchPage.root : p == 6 ? settingsPage.root : p == 7 ? organizePage.root : p == 8 ? eventConfirmPage.root : homePage.root;
        Design.pageIn(cur);
        // 底部导航选中态：品牌胶囊底 + 青绿图标/文字，其余灰阶
        int[] navPages = {3,1,2,0};
        for (int i = 0; i < navCells.length; i++) {
            if (navCells[i] == null) continue;
            boolean sel = navPages[i] == p;
            navCells[i].setBackground(sel ? Design.rounded(pal.brandSoft, Design.RADIUS_PILL, this) : null);
            navIcons[i].setColorFilter(sel ? pal.brand : pal.text2);
            navLabels[i].setTextColor(sel ? pal.brand : pal.text2);
        }
        if (p == 1) refreshKb(searchEt.getText().toString().trim());
        if (p == 2) refreshCalendar();
        if (p == 3 && homePage != null) homePage.refresh();
        if (p == 6 && settingsPage != null) settingsPage.refresh();
    }
    long dayStart(int y, int m, int d) {
        Calendar c = Calendar.getInstance(); c.clear(); c.set(y, m, d); return c.getTimeInMillis();
    }
    void refreshCalendar() { if (todoPage != null) todoPage.refresh(); }
    void maybeExactAlarmPrompt() {
        if (Build.VERSION.SDK_INT >= 31 && !Reminders.canExact(this))
            Design.dialog(this).setTitle("精确闹钟权限未开")
                .setMessage("没开精确闹钟，提醒可能延迟几分钟。去系统设置开启「闹钟和提醒」后，到点准时响。")
                .setPositiveButton("去开启", (d,w) -> {
                    try { startActivity(new Intent("android.settings.REQUEST_SCHEDULE_EXACT_ALARM",
                            Uri.parse("package:" + getPackageName()))); }
                    catch (Exception e) { toast("请在系统设置里手动开启"); } })
                .setNegativeButton("先这样（非精确兜底）", null).show();
    }
    /** 新建/编辑提醒或日程；presetEntry>0 时预关联条目，presetTitle 预填标题 */
    void editReminder(long id, long presetEntry, String presetTitle) {
        LinearLayout form = new LinearLayout(this); form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(40,20,40,20);
        EditText titleEt = new EditText(this); titleEt.setHint("标题，如：给茶农打电话");
        EditText noteEt = new EditText(this); noteEt.setHint("备注（可空）"); noteEt.setMinLines(2);
        final Calendar when = Calendar.getInstance();
        when.set(Calendar.SECOND, 0); when.set(Calendar.MILLISECOND, 0);
        if (id < 0) { // 默认选中日历当前日 + 下一整点
            when.set(calYear, calMonth, calSelDay);
            Calendar n = Calendar.getInstance();
            if (when.get(Calendar.DAY_OF_YEAR) == n.get(Calendar.DAY_OF_YEAR)
                    && when.get(Calendar.YEAR) == n.get(Calendar.YEAR))
                when.set(Calendar.HOUR_OF_DAY, Math.min(23, n.get(Calendar.HOUR_OF_DAY) + 1));
            else when.set(Calendar.HOUR_OF_DAY, 9);
            when.set(Calendar.MINUTE, 0);
        }
        final int[] repeat = {0}; final int[] priority = {Reminders.PRI_NORMAL}; final long[] linkEntry = {presetEntry};
        CheckBox remindCb = new CheckBox(this); remindCb.setText("到点提醒（关掉=只记事的日程，不响铃）");
        remindCb.setChecked(true);
        if (presetTitle != null) titleEt.setText(presetTitle);
        if (id >= 0) { Cursor c = db.rawQuery(
                "SELECT title,note,trigger_at,repeat_type,remind,entry_id,COALESCE(priority,1) FROM reminders WHERE id=?",
                new String[]{String.valueOf(id)});
            if (c.moveToFirst()) { titleEt.setText(c.getString(0)); noteEt.setText(c.getString(1));
                when.setTimeInMillis(c.getLong(2)); repeat[0] = c.getInt(3);
                remindCb.setChecked(c.getInt(4) == 1); linkEntry[0] = c.getLong(5); priority[0] = c.getInt(6); } c.close(); }
        Button dateBtn = new Button(this), timeBtn = new Button(this);
        Runnable updBtns = () -> { dateBtn.setText("日期：" + new SimpleDateFormat("yyyy-MM-dd E", Locale.CHINA).format(when.getTime()));
            timeBtn.setText("时间：" + new SimpleDateFormat("HH:mm", Locale.US).format(when.getTime())); };
        updBtns.run();
        dateBtn.setOnClickListener(v -> new DatePickerDialog(this, Design.dialogTheme(this), (p,y,m,d) -> {
            when.set(y,m,d); updBtns.run(); },
            when.get(Calendar.YEAR), when.get(Calendar.MONTH), when.get(Calendar.DAY_OF_MONTH)).show());
        timeBtn.setOnClickListener(v -> new TimePickerDialog(this, Design.dialogTheme(this), (p,h,mi) -> {
            when.set(Calendar.HOUR_OF_DAY,h); when.set(Calendar.MINUTE,mi); updBtns.run(); },
            when.get(Calendar.HOUR_OF_DAY), when.get(Calendar.MINUTE), true).show());
        Spinner repeatSp = new Spinner(this);
        repeatSp.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
                new String[]{"不重复","每天","每周"}));
        repeatSp.setSelection(repeat[0]);
        Spinner priSp = new Spinner(this);
        priSp.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
                new String[]{"低","普通","高"}));
        priSp.setSelection(priority[0]);
        // 关联知识库条目（可选）
        List<Long> entryIds = new ArrayList<>(); List<String> entryNames = new ArrayList<>();
        entryIds.add(0L); entryNames.add("不关联条目");
        Cursor ec = db.rawQuery("SELECT id,title FROM entries ORDER BY updated DESC LIMIT 100", null);
        while (ec.moveToNext()) { entryIds.add(ec.getLong(0)); entryNames.add(ec.getString(1)); }
        ec.close();
        Spinner entrySp = new Spinner(this);
        entrySp.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, entryNames));
        int sel = entryIds.indexOf(linkEntry[0]); if (sel >= 0) entrySp.setSelection(sel);
        form.addView(titleEt); form.addView(noteEt); form.addView(dateBtn); form.addView(timeBtn);
        TextView repTv = new TextView(this); repTv.setText("重复："); form.addView(repTv); form.addView(repeatSp);
        TextView priTv = new TextView(this); priTv.setText("优先级："); form.addView(priTv); form.addView(priSp);
        form.addView(remindCb);
        TextView linkTv = new TextView(this); linkTv.setText("关联知识库条目："); form.addView(linkTv); form.addView(entrySp);
        ScrollView sv = new ScrollView(this); sv.addView(form);
        Design.dialog(this).setTitle(id >= 0 ? "编辑提醒/日程" : "新建提醒/日程").setView(sv)
            .setPositiveButton("保存", (d,w) -> {
                String title = titleEt.getText().toString().trim();
                if (title.isEmpty()) { toast("标题不能为空"); return; }
                long t = when.getTimeInMillis(); boolean remind = remindCb.isChecked();
                int rep = repeatSp.getSelectedItemPosition();
                if (remind && rep != 0) t = Reminders.nextTrigger(t, rep);
                ContentValues cv = new ContentValues(); long now = System.currentTimeMillis();
                cv.put("title", title); cv.put("note", noteEt.getText().toString().trim());
                cv.put("trigger_at", t); cv.put("repeat_type", rep);
                cv.put("remind", remind ? 1 : 0); cv.put("done", 0);
                cv.put("entry_id", entryIds.get(entrySp.getSelectedItemPosition()));
                cv.put("priority", priSp.getSelectedItemPosition());
                cv.put("updated", now);
                long rid = id;
                if (id >= 0) db.update("reminders", cv, "id=?", new String[]{String.valueOf(id)});
                else { cv.put("created", now); rid = db.insert("reminders", null, cv); }
                Reminders.schedule(this, rid, t, remind, false);
                if (remind && t <= now) toast("时间已过去，不会响铃（可在列表里改时间）");
                else toast(remind ? "已设提醒：" + Reminders.fmt(t) : "已记为日程：" + Reminders.fmt(t));
                if (remind) maybeExactAlarmPrompt();
                Calendar c = Calendar.getInstance(); c.setTimeInMillis(t);
                calYear = c.get(Calendar.YEAR); calMonth = c.get(Calendar.MONTH);
                calSelDay = c.get(Calendar.DAY_OF_MONTH);
                refreshCalendar();
            }).setNegativeButton("取消", null).show();
    }

    // ---------- helpers ----------
    byte[] readAll(InputStream in) throws IOException { ByteArrayOutputStream o=new ByteArrayOutputStream();
        byte[] b=new byte[65536]; int n; while((n=in.read(b))>0) o.write(b,0,n); return o.toByteArray(); }
    void writeFile(File f, String s) throws IOException { try(FileOutputStream o=new FileOutputStream(f)){ o.write(s.getBytes("UTF-8")); } }
    // ---------- 连接 Muse（单向发送：分享面板选 Muse App，或邮件到 Muse 邮箱） ----------
    static final String MUSE_EMAIL = "vinci-muse@muse.ai";
    String stamp(long ms) { return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date(ms)); }
    void shareToMuse(String title, long createdMs, String body) {
        Intent i = new Intent(Intent.ACTION_SEND); i.setType("text/plain");
        i.putExtra(Intent.EXTRA_SUBJECT, title + "（" + stamp(createdMs) + "）");
        i.putExtra(Intent.EXTRA_TEXT, title + "\n" + stamp(createdMs) + "\n\n" + (body == null ? "" : body));
        startActivity(Intent.createChooser(i, "发给 Muse（或选其他应用）"));
    }
    void emailToMuse(String title, long createdMs, String body) {
        String text = body == null ? "" : body;
        if (text.length() > 6000) text = text.substring(0, 6000) + "\n\n…（正文过长已截断，全文在 App 知识库里）";
        Intent i = new Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:" + MUSE_EMAIL));
        i.putExtra(Intent.EXTRA_SUBJECT, "录音转写 " + stamp(createdMs) + " · " + title);
        i.putExtra(Intent.EXTRA_TEXT, text);
        try { startActivity(i); } catch (ActivityNotFoundException e) { toast("手机上没有可用的邮件应用"); }
    }
    void promptSendToMuse(String title, long createdMs, String body) {
        if (!getSharedPreferences("settings", MODE_PRIVATE).getBoolean("prompt_send_claude", true)) return;
        Design.dialog(this).setTitle("转写完成")
            .setMessage("已存入知识库。要发给 Muse 吗？")
            .setPositiveButton("发给 Muse", (d,w) -> shareToMuse(title, createdMs, body))
            .setNeutralButton("发邮件给 Muse", (d,w) -> emailToMuse(title, createdMs, body))
            .setNegativeButton("不用了", null).show();
    }
    void sendRecToMuse(File f, boolean byEmail) {
        Cursor c = db.rawQuery("SELECT title,body,created FROM entries WHERE audio=? ORDER BY created DESC LIMIT 1",
                new String[]{f.getAbsolutePath()});
        if (!c.moveToFirst()) { c.close(); toast("这条录音还没转写，先点「重新转写」"); return; }
        String title=c.getString(0), body=c.getString(1); long created=c.getLong(2); c.close();
        if (byEmail) emailToMuse(title, created, body); else shareToMuse(title, created, body);
    }
    void shareFile(File f, String type) { shareFile(f, type, "分享"); }
    void shareFile(File f, String type, String chooserTitle) {
        Uri uri = androidx.core.content.FileProvider.getUriForFile(this, getPackageName()+".files", f);
        Intent i=new Intent(Intent.ACTION_SEND); i.setType(type); i.putExtra(Intent.EXTRA_STREAM,uri);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION); startActivity(Intent.createChooser(i,chooserTitle));
    }
    void toast(String s){ Toast.makeText(this,s,Toast.LENGTH_SHORT).show(); }

    // ---------- MCP 服务（默认关，令牌校验，仅局域网/Tailscale） ----------
    String mcpToken() {
        SharedPreferences sp = getSharedPreferences("mcp", MODE_PRIVATE);
        String t = sp.getString("token", null);
        if (t == null) { t = newToken(); sp.edit().putString("token", t).apply(); }
        return t;
    }
    String newToken() {
        byte[] b = new byte[18]; new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format(Locale.US, "%02x", x));
        return sb.toString();
    }
    List<String> localIps() {
        List<String> ips = new ArrayList<>();
        try { Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis.hasMoreElements()) { NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) { InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address) ips.add(a.getHostAddress()); } }
        } catch (Exception ignored) {}
        return ips;
    }
    void mcpDialog() {
        StringBuilder info = new StringBuilder();
        info.append(mcpRunning ? "状态：运行中\n" : "状态：已关闭（默认关）\n");
        List<String> ips = localIps();
        if (ips.isEmpty()) info.append("本机 IP：未获取到（先连 Wi-Fi 或 Tailscale）\n");
        for (String ip : ips) info.append("地址：http://").append(ip).append(":").append(MCP_PORT).append("/mcp\n");
        info.append("令牌：").append(mcpToken()).append("\n\n");
        info.append("开启后，同一网络内凭令牌即可访问你的录音分类和知识库（可读可写）。")
            .append("服务随 App 前台运行，关 App 即停。手机装 Tailscale 后用 100.x 地址，外网也能连。");
        TextView tv = new TextView(this); tv.setText(info.toString()); tv.setPadding(40,30,40,30); tv.setTextIsSelectable(true);
        Design.dialog(this).setTitle("MCP 服务（让 Muse 直连管理）").setView(tv)
            .setPositiveButton(mcpRunning ? "关闭服务" : "开启服务", (d,w) -> { if (mcpRunning) stopMcp(); else startMcp(); })
            .setNeutralButton("重置令牌", (d,w) -> { getSharedPreferences("mcp", MODE_PRIVATE).edit()
                    .putString("token", newToken()).apply(); toast("令牌已重置，旧令牌失效"); mcpDialog(); })
            .setNegativeButton("关闭", null).show();
    }
    void startMcp() {
        if (mcpRunning) return;
        mcpToken();
        new Thread(() -> {
            try {
                mcpServer = new ServerSocket(MCP_PORT); mcpRunning = true;
                ui.post(() -> toast("MCP 服务已开启，端口 " + MCP_PORT));
                while (mcpRunning) { Socket sock = mcpServer.accept();
                    new Thread(() -> handleHttp(sock)).start(); }
            } catch (IOException e) { mcpRunning = false;
                ui.post(() -> toast("MCP 服务启动失败: " + e.getMessage())); }
        }).start();
    }
    void stopMcp() {
        mcpRunning = false;
        try { if (mcpServer != null) mcpServer.close(); } catch (IOException ignored) {}
        toast("MCP 服务已关闭");
    }
    protected void onDestroy() { stopMcp(); super.onDestroy(); }

    void handleHttp(Socket sock) {
        try (Socket s = sock) {
            s.setSoTimeout(15000);
            InputStream in = s.getInputStream();
            String head = readUntil(in, "\r\n\r\n");
            if (head == null) return;
            String[] lines = head.split("\r\n");
            String[] rl = lines[0].split(" ");
            if (rl.length < 2) { httpReply(s, 400, "{}"); return; }
            String method = rl[0], target = rl[1];
            int len = 0; String auth = "";
            for (int i=1;i<lines.length;i++) { String l = lines[i].toLowerCase(Locale.US);
                if (l.startsWith("content-length:")) len = Integer.parseInt(lines[i].substring(15).trim());
                if (l.startsWith("authorization:")) auth = lines[i].substring(14).trim(); }
            byte[] body = new byte[len]; int got = 0;
            while (got < len) { int n = in.read(body, got, len-got); if (n < 0) break; got += n; }
            String path = target, query = "";
            int qi = target.indexOf('?'); if (qi >= 0) { path = target.substring(0,qi); query = target.substring(qi+1); }
            Map<String,String> params = parseQuery(query);
            String token = mcpToken();
            boolean ok = auth.equals("Bearer " + token) || token.equals(params.get("token"));
            if (!ok) { httpReply(s, 401, "{\"error\":\"unauthorized: 需要令牌 Authorization: Bearer <token> 或 ?token=\"}"); return; }
            if (method.equals("POST") && path.equals("/mcp")) {
                String out = handleMcp(new String(body, "UTF-8"));
                if (out == null) httpReply(s, 202, ""); else httpReply(s, 200, out);
            } else if (method.equals("GET") && path.equals("/api/categories")) {
                httpReply(s, 200, toolListCategories().toString());
            } else if (method.equals("GET") && path.equals("/api/search")) {
                JSONObject a = new JSONObject(); a.put("query", params.getOrDefault("q",""));
                httpReply(s, 200, toolSearch(a).toString());
            } else if (method.equals("GET") && path.equals("/api/recordings")) {
                JSONObject a = new JSONObject();
                if (params.containsKey("category")) a.put("category", params.get("category"));
                httpReply(s, 200, toolListRecordings(a).toString());
            } else httpReply(s, 404, "{\"error\":\"not found: POST /mcp, GET /api/categories|search|recordings\"}");
        } catch (Exception ignored) {}
    }
    String readUntil(InputStream in, String end) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream(); int matched = 0; int c;
        while ((c = in.read()) >= 0) { o.write(c);
            if (c == end.charAt(matched)) { matched++; if (matched == end.length()) break; }
            else matched = (c == end.charAt(0)) ? 1 : 0;
            if (o.size() > 65536) return null; }
        return o.size() == 0 ? null : new String(o.toByteArray(), "UTF-8");
    }
    Map<String,String> parseQuery(String q) {
        Map<String,String> m = new HashMap<>();
        for (String pair : q.split("&")) { int i = pair.indexOf('=');
            if (i > 0) try { m.put(URLDecoder.decode(pair.substring(0,i),"UTF-8"),
                    URLDecoder.decode(pair.substring(i+1),"UTF-8")); } catch (Exception ignored) {} }
        return m;
    }
    void httpReply(Socket s, int code, String body) throws IOException {
        byte[] b = body.getBytes("UTF-8");
        String h = "HTTP/1.1 " + code + " OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: "
                + b.length + "\r\nConnection: close\r\n\r\n";
        OutputStream o = s.getOutputStream(); o.write(h.getBytes("UTF-8")); o.write(b); o.flush();
    }

    // MCP JSON-RPC 2.0 最小子集：initialize / ping / tools/list / tools/call
    String handleMcp(String json) {
        try {
            JSONObject req = new JSONObject(json);
            String method = req.optString("method", "");
            Object id = req.has("id") ? req.get("id") : null;
            if (id == null) return null; // notification，如 notifications/initialized
            JSONObject resp = new JSONObject(); resp.put("jsonrpc", "2.0"); resp.put("id", id);
            if (method.equals("initialize")) {
                JSONObject r = new JSONObject();
                r.put("protocolVersion", req.optJSONObject("params") == null ? "2024-11-05"
                        : req.optJSONObject("params").optString("protocolVersion", "2024-11-05"));
                r.put("capabilities", new JSONObject().put("tools", new JSONObject()));
                r.put("serverInfo", new JSONObject().put("name", "tinyrecorder").put("version", "1.0"));
                resp.put("result", r);
            } else if (method.equals("ping")) {
                resp.put("result", new JSONObject());
            } else if (method.equals("tools/list")) {
                resp.put("result", new JSONObject().put("tools", mcpTools()));
            } else if (method.equals("tools/call")) {
                JSONObject params = req.optJSONObject("params");
                String name = params == null ? "" : params.optString("name", "");
                JSONObject args = params == null ? new JSONObject() : params.optJSONObject("arguments");
                if (args == null) args = new JSONObject();
                try {
                    Object out = callTool(name, args);
                    MemoryDb.audit(db, "mcp", name, "", "ok");
                    JSONObject content = new JSONObject().put("type","text").put("text", out.toString());
                    resp.put("result", new JSONObject().put("content", new JSONArray().put(content)).put("isError", false));
                } catch (Exception e) {
                    MemoryDb.audit(db, "mcp", name, "", "error");
                    JSONObject content = new JSONObject().put("type","text").put("text", "错误: " + e.getMessage());
                    resp.put("result", new JSONObject().put("content", new JSONArray().put(content)).put("isError", true));
                }
            } else {
                resp.put("error", new JSONObject().put("code", -32601).put("message", "method not found: " + method));
            }
            return resp.toString();
        } catch (Exception e) { return "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32700,\"message\":\"parse error\"}}"; }
    }
    JSONObject toolDef(String name, String desc, String[][] props, String[] required) throws Exception {
        JSONObject schema = new JSONObject(); schema.put("type","object");
        JSONObject ps = new JSONObject();
        for (String[] pr : props) ps.put(pr[0], new JSONObject().put("type", pr[1]).put("description", pr[2]));
        schema.put("properties", ps);
        JSONArray req = new JSONArray(); for (String r : required) req.put(r);
        schema.put("required", req);
        return new JSONObject().put("name",name).put("description",desc).put("inputSchema",schema);
    }
    JSONArray mcpTools() throws Exception {
        JSONArray t = new JSONArray();
        t.put(toolDef("list_categories","列出所有分类及每类知识库条目数和录音数（含未分类）",new String[][]{},new String[]{}));
        t.put(toolDef("create_category","新建分类（已存在则返回已有）",new String[][]{{"name","string","分类名"}},new String[]{"name"}));
        t.put(toolDef("rename_category","重命名分类",new String[][]{{"old_name","string","原分类名"},{"new_name","string","新分类名"}},new String[]{"old_name","new_name"}));
        t.put(toolDef("delete_category","删除分类，里面的录音和条目变为未分类（不删内容）",new String[][]{{"name","string","分类名"}},new String[]{"name"}));
        t.put(toolDef("list_recordings","列录音文件（文件名/时长秒/分类/是否已转写），可按分类名筛选",new String[][]{{"category","string","可选，分类名，未分类写 未分类"}},new String[]{}));
        t.put(toolDef("search_knowledge","关键词搜知识库（标题/正文/标签），返回条目列表含分类",new String[][]{{"query","string","关键词，空=全部"},{"limit","integer","可选，默认50"}},new String[]{}));
        t.put(toolDef("get_entry","按 id 取条目全文",new String[][]{{"id","integer","条目 id"}},new String[]{"id"}));
        t.put(toolDef("add_entry","新增知识库条目，分类不存在会自动创建",new String[][]{{"title","string","标题"},{"body","string","正文"},{"tags","string","可选，标签空格分隔"},{"category","string","可选，分类名"}},new String[]{"title","body"}));
        t.put(toolDef("set_entry_category","把条目归到某分类（不存在自动创建，未分类=移出）",new String[][]{{"id","integer","条目 id"},{"category","string","分类名"}},new String[]{"id","category"}));
        t.put(toolDef("set_recording_category","把录音文件归到某分类，已入库转写同步改分类",new String[][]{{"filename","string","录音文件名，如 20261230-020000.wav"},{"category","string","分类名"}},new String[]{"filename","category"}));
        t.put(toolDef("list_reminders","列提醒/日程（默认只列待触发，含重复/关联条目）",new String[][]{{"include_done","boolean","可选，true=含已完成"}},new String[]{}));
        t.put(toolDef("add_reminder","在 App 内设提醒/日程，到点手机响铃通知。时间用 time 字符串 yyyy-MM-dd HH:mm（手机本地时区）或 trigger_at 毫秒",new String[][]{{"title","string","标题"},{"time","string","yyyy-MM-dd HH:mm"},{"trigger_at","integer","可选，毫秒时间戳，与 time 二选一"},{"note","string","可选，备注"},{"repeat","string","可选：none/daily/weekly 或 不重复/每天/每周"},{"remind","boolean","可选，默认 true；false=只记事日程不响铃"},{"priority","string","可选：low/normal/high 或 低/普通/高，默认普通"},{"entry_id","integer","可选，关联知识库条目 id"}},new String[]{"title"}));
        t.put(toolDef("complete_reminder","标记提醒完成并取消闹钟",new String[][]{{"id","integer","提醒 id"}},new String[]{"id"}));
        t.put(toolDef("delete_reminder","删除提醒/日程并取消闹钟",new String[][]{{"id","integer","提醒 id"}},new String[]{"id"}));
        t.put(toolDef("list_events","按日期范围查日程/提醒，from/to 用 yyyy-MM-dd 或毫秒",new String[][]{{"from","string","起始日期 yyyy-MM-dd"},{"to","string","结束日期 yyyy-MM-dd（含当天）"}},new String[]{"from","to"}));
        t.put(toolDef("propose_plan","提交候选计划（多天路线/复杂安排）：只进入待确认列表，用户在 App 内逐条确认后才写提醒，绝不直接入日历。items 为 JSON 数组字符串，每项 {title,time(yyyy-MM-dd HH:mm，可空),location,note,evidence,confidence}；evidence 须为该条目原文逐字片段，否则该项被丢弃",new String[][]{{"entry_id","integer","关联知识库条目 id"},{"items","string","候选事项 JSON 数组字符串"}},new String[]{"entry_id","items"}));
        t.put(toolDef("list_pending_events","列待确认候选行程（本地小模型抽取或 propose_plan 提交，尚未写提醒）",new String[][]{{"entry_id","integer","可选，条目 id，不填列全部"}},new String[]{}));
        return t;
    }
    Object callTool(String name, JSONObject a) throws Exception {
        switch (name) {
            case "list_categories": return toolListCategories();
            case "create_category": { long id = ensureCategory(a.getString("name"));
                ui.post(() -> refreshAll());
                return new JSONObject().put("id",id).put("name",categoryName(id)); }
            case "rename_category": {
                long id = ensureCategory(a.getString("old_name"));
                if (id == 0) throw new Exception("未分类不可重命名");
                ContentValues cv = new ContentValues(); cv.put("name", a.getString("new_name").trim());
                db.update("categories", cv, "id=?", new String[]{String.valueOf(id)});
                ui.post(() -> refreshAll());
                return new JSONObject().put("id",id).put("name",categoryName(id)); }
            case "delete_category": {
                String n = a.getString("name").trim();
                Cursor c = db.rawQuery("SELECT id FROM categories WHERE name=?", new String[]{n});
                if (!c.moveToFirst()) { c.close(); throw new Exception("分类不存在: " + n); }
                long id = c.getLong(0); c.close();
                ContentValues cv = new ContentValues(); cv.put("category_id", 0);
                db.update("entries", cv, "category_id=?", new String[]{String.valueOf(id)});
                db.update("recordings", cv, "category_id=?", new String[]{String.valueOf(id)});
                db.delete("categories", "id=?", new String[]{String.valueOf(id)});
                ui.post(() -> refreshAll());
                return new JSONObject().put("deleted", n).put("note","内容已变未分类"); }
            case "list_recordings": return toolListRecordings(a);
            case "search_knowledge": return toolSearch(a);
            case "get_entry": {
                Cursor c = db.rawQuery("SELECT id,title,body,tags,created,updated,audio,IFNULL(category_id,0) FROM entries WHERE id=?",
                        new String[]{String.valueOf(a.getLong("id"))});
                if (!c.moveToFirst()) { c.close(); throw new Exception("条目不存在"); }
                JSONObject o = entryJson(c, true); c.close(); return o; }
            case "add_entry": {
                long now = System.currentTimeMillis(); ContentValues cv = new ContentValues();
                cv.put("title", a.optString("title","无题")); cv.put("body", a.optString("body",""));
                cv.put("tags", a.optString("tags","")); cv.put("created", now); cv.put("updated", now);
                cv.put("category_id", ensureCategory(a.optString("category","")));
                long id = db.insert("entries", null, cv);
                ui.post(() -> refreshAll());
                return new JSONObject().put("id", id).put("category", categoryName(cv.getAsLong("category_id"))); }
            case "set_entry_category": {
                long cat = ensureCategory(a.getString("category"));
                ContentValues cv = new ContentValues(); cv.put("category_id", cat);
                cv.put("updated", System.currentTimeMillis());
                int rows = db.update("entries", cv, "id=?", new String[]{String.valueOf(a.getLong("id"))});
                if (rows == 0) throw new Exception("条目不存在");
                ui.post(() -> refreshAll());
                return new JSONObject().put("id", a.getLong("id")).put("category", categoryName(cat)); }
            case "set_recording_category": {
                String fn = a.getString("filename");
                File f = new File(recDir, fn.endsWith(".wav") ? fn : fn + ".wav");
                if (!f.exists()) throw new Exception("录音不存在: " + fn);
                long cat = ensureCategory(a.getString("category"));
                setRecCategory(f.getAbsolutePath(), cat);
                ui.post(() -> refreshAll());
                return new JSONObject().put("filename", f.getName()).put("category", categoryName(cat)); }
            case "list_reminders": return toolListReminders(a.optBoolean("include_done", false), 0, Long.MAX_VALUE);
            case "add_reminder": {
                long t = parseTimeArg(a);
                if (t <= 0) throw new Exception("需要 time(yyyy-MM-dd HH:mm) 或 trigger_at(毫秒)");
                String repS = a.optString("repeat", "none");
                int rep = (repS.equals("daily") || repS.equals("每天")) ? Reminders.REPEAT_DAILY
                        : (repS.equals("weekly") || repS.equals("每周")) ? Reminders.REPEAT_WEEKLY : Reminders.REPEAT_NONE;
                boolean remind = a.optBoolean("remind", true);
                if (remind && rep != 0) t = Reminders.nextTrigger(t, rep);
                long now = System.currentTimeMillis(); ContentValues cv = new ContentValues();
                cv.put("title", a.getString("title")); cv.put("note", a.optString("note",""));
                cv.put("trigger_at", t); cv.put("repeat_type", rep);
                cv.put("remind", remind ? 1 : 0); cv.put("done", 0);
                cv.put("entry_id", a.optLong("entry_id", 0));
                String priS = a.optString("priority", "normal");
                cv.put("priority", (priS.equals("high") || priS.equals("高")) ? Reminders.PRI_HIGH
                        : (priS.equals("low") || priS.equals("低")) ? Reminders.PRI_LOW : Reminders.PRI_NORMAL);
                cv.put("created", now); cv.put("updated", now);
                long rid = db.insert("reminders", null, cv);
                Reminders.schedule(this, rid, t, remind, false);
                ui.post(() -> refreshCalendar());
                return reminderJson(rid).put("exact_alarm", Reminders.canExact(this)); }
            case "complete_reminder": {
                ContentValues cv = new ContentValues();
                cv.put("done", 1); cv.put("updated", System.currentTimeMillis());
                int rows = db.update("reminders", cv, "id=?", new String[]{String.valueOf(a.getLong("id"))});
                if (rows == 0) throw new Exception("提醒不存在");
                Reminders.cancel(this, a.getLong("id"));
                ui.post(() -> refreshCalendar());
                return reminderJson(a.getLong("id")); }
            case "delete_reminder": {
                Reminders.cancel(this, a.getLong("id"));
                int rows = db.delete("reminders", "id=?", new String[]{String.valueOf(a.getLong("id"))});
                if (rows == 0) throw new Exception("提醒不存在");
                ui.post(() -> refreshCalendar());
                return new JSONObject().put("deleted", a.getLong("id")); }
            case "list_events": {
                long from = parseDayArg(a.getString("from")), to = parseDayArg(a.getString("to"));
                if (from < 0 || to < 0) throw new Exception("from/to 需 yyyy-MM-dd");
                return toolListReminders(true, from, to + 86400000L); }
            case "propose_plan": return toolProposePlan(a);
            case "list_pending_events": return toolListPending(a.optLong("entry_id", 0));
            default: throw new Exception("未知工具: " + name);
        }
    }
    /** Muse 候选计划：只进 extracted_events pending，用户确认前 reminders 零新增。 */
    JSONObject toolProposePlan(JSONObject a) throws Exception {
        long entryId = a.getLong("entry_id");
        String source = "";
        Cursor ec = db.rawQuery("SELECT body FROM entries WHERE id=?",
                new String[]{String.valueOf(entryId)});
        if (!ec.moveToFirst()) { ec.close(); throw new Exception("条目不存在"); }
        source = ec.getString(0) == null ? "" : ec.getString(0);
        ec.close();
        Cursor tc = db.rawQuery("SELECT raw_text FROM transcripts WHERE entry_id=?",
                new String[]{String.valueOf(entryId)});
        if (tc.moveToFirst() && tc.getString(0) != null && !tc.getString(0).trim().isEmpty())
            source = tc.getString(0);
        tc.close();
        JSONArray items = new JSONArray(a.getString("items"));
        OrganizeTypes.Result r = new OrganizeTypes.Result();
        r.origin = "mcp-claude";
        int dropped = 0;
        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.optJSONObject(i);
            if (it == null) { dropped++; continue; }
            String title = it.optString("title", "").trim();
            String evidence = it.optString("evidence", "").trim();
            if (title.isEmpty() || evidence.length() < 4 || !source.contains(evidence)) {
                dropped++; continue; // 无逐字证据不进确认列表
            }
            long start = OutputValidator.parseTime(it.optString("time", ""));
            double conf = Math.max(0, Math.min(1, it.optDouble("confidence", 0.8)));
            if (start > 0) {
                OrganizeTypes.Event e = new OrganizeTypes.Event();
                e.title = title; e.startAt = start;
                e.endAt = OutputValidator.parseTime(it.optString("end", ""));
                if (e.endAt <= start) e.endAt = -1;
                String loc = it.optString("location", "").trim();
                e.location = (!loc.isEmpty() && source.contains(loc)) ? loc : "";
                e.note = it.optString("note", "").trim();
                e.evidence = evidence; e.confidence = conf;
                r.events.add(e);
            } else {
                OrganizeTypes.Todo t = new OrganizeTypes.Todo();
                t.title = title; t.evidence = evidence; t.confidence = conf;
                r.todos.add(t);
            }
        }
        int added = OrganizeStore.saveCandidates(db, entryId, r);
        MemoryDb.audit(db, "mcp", "propose_plan", "entry:" + entryId,
                "pending+" + added + " dropped:" + dropped);
        ui.post(() -> { refreshCalendar(); if (homePage != null) homePage.refresh(); });
        return new JSONObject().put("pending_added", added).put("dropped", dropped)
                .put("note", "候选已进入待确认列表，用户在 App 详情页逐条确认后才写提醒");
    }
    JSONArray toolListPending(long entryId) throws Exception {
        JSONArray arr = new JSONArray();
        String sql = "SELECT id,entry_id,title,start_at,location,note,evidence,confidence,origin"
                + " FROM extracted_events WHERE status='pending'"
                + (entryId > 0 ? " AND entry_id=?" : "") + " ORDER BY (start_at IS NULL),start_at,id";
        Cursor c = entryId > 0
                ? db.rawQuery(sql, new String[]{String.valueOf(entryId)})
                : db.rawQuery(sql, null);
        while (c.moveToNext()) {
            JSONObject o = new JSONObject();
            o.put("id", c.getLong(0)); o.put("entry_id", c.getLong(1));
            o.put("title", c.getString(2));
            o.put("time", c.isNull(3) ? JSONObject.NULL : Reminders.fmt(c.getLong(3)));
            o.put("location", c.getString(4)); o.put("note", c.getString(5));
            o.put("evidence", c.getString(6)); o.put("confidence", c.getDouble(7));
            o.put("origin", c.getString(8));
            arr.put(o);
        }
        c.close();
        return arr;
    }
    JSONObject entryJson(Cursor c, boolean full) throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", c.getLong(0)); o.put("title", c.getString(1));
        String body = c.getString(2) == null ? "" : c.getString(2);
        o.put("body", full || body.length() <= 300 ? body : body.substring(0,300) + "…");
        o.put("tags", c.getString(3)); o.put("created", c.getLong(4)); o.put("updated", c.getLong(5));
        o.put("audio", c.getString(6)); o.put("category", categoryName(c.getLong(7)));
        return o;
    }
    JSONArray toolListCategories() throws Exception {
        JSONArray arr = new JSONArray();
        Object[] cl = categoryList();
        @SuppressWarnings("unchecked") List<Long> ids = (List<Long>) cl[0];
        @SuppressWarnings("unchecked") List<String> names = (List<String>) cl[1];
        List<Long> all = new ArrayList<>(ids); all.add(0L);
        for (int i=0;i<all.size();i++) {
            long cid = all.get(i);
            Cursor c = db.rawQuery("SELECT COUNT(*) FROM entries WHERE IFNULL(category_id,0)=?",
                    new String[]{String.valueOf(cid)});
            long entries = c.moveToFirst() ? c.getLong(0) : 0; c.close();
            int recs = 0; File[] fs = recDir.listFiles((d,n) -> n.endsWith(".wav"));
            if (fs != null) for (File f : fs) if (recCategory(f.getAbsolutePath()) == cid) recs++;
            arr.put(new JSONObject().put("id",cid).put("name", cid==0 ? "未分类" : names.get(i))
                    .put("entries",entries).put("recordings",recs));
        }
        return arr;
    }
    JSONArray toolListRecordings(JSONObject a) throws Exception {
        String catFilter = a.optString("category", "");
        JSONArray arr = new JSONArray();
        File[] fs = recDir.listFiles((d,n) -> n.endsWith(".wav"));
        if (fs != null) { Arrays.sort(fs, (x,y) -> Long.compare(y.lastModified(), x.lastModified()));
            for (File f : fs) {
                String cat = categoryName(recCategory(f.getAbsolutePath()));
                if (!catFilter.isEmpty() && !catFilter.equals(cat)) continue;
                Cursor c = db.rawQuery("SELECT id FROM entries WHERE audio=? ORDER BY created DESC LIMIT 1",
                        new String[]{f.getAbsolutePath()});
                Object entryId = c.moveToFirst() ? c.getLong(0) : JSONObject.NULL; c.close();
                arr.put(new JSONObject().put("filename", f.getName())
                        .put("duration_sec", Math.max(0,(f.length()-44)/32000))
                        .put("category", cat).put("entry_id", entryId)
                        .put("modified", f.lastModified()));
            } }
        return arr;
    }
    JSONArray toolSearch(JSONObject a) throws Exception {
        String q = a.optString("query", ""); int limit = a.optInt("limit", 50);
        String like = "%" + q + "%";
        Cursor c = db.rawQuery("SELECT id,title,body,tags,created,updated,audio,IFNULL(category_id,0) FROM entries"
                + " WHERE title LIKE ? OR body LIKE ? OR tags LIKE ? ORDER BY updated DESC LIMIT ?",
                new String[]{like,like,like,String.valueOf(limit)});
        JSONArray arr = new JSONArray();
        while (c.moveToNext()) arr.put(entryJson(c, false));
        c.close(); return arr;
    }
    // ---------- MCP 提醒工具辅助 ----------
    long parseTimeArg(JSONObject a) {
        if (a.has("trigger_at") && a.optLong("trigger_at", 0) > 0) return a.optLong("trigger_at");
        String s = a.optString("time", "").trim();
        for (String pat : new String[]{"yyyy-MM-dd HH:mm", "yyyy-MM-dd HH:mm:ss", "yyyy/MM/dd HH:mm"})
            try { return new SimpleDateFormat(pat, Locale.US).parse(s).getTime(); }
            catch (Exception ignored) {}
        return -1;
    }
    long parseDayArg(String s) {
        try { return new SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(s.trim()).getTime(); }
        catch (Exception e) { return -1; }
    }
    JSONObject reminderJson(long id) throws Exception {
        Cursor c = db.rawQuery("SELECT id,title,note,trigger_at,repeat_type,remind,done,entry_id,COALESCE(priority,1)"
                + " FROM reminders WHERE id=?", new String[]{String.valueOf(id)});
        if (!c.moveToFirst()) { c.close(); throw new Exception("提醒不存在"); }
        JSONObject o = reminderRowJson(c); c.close(); return o;
    }
    JSONObject reminderRowJson(Cursor c) throws Exception {
        return new JSONObject().put("id", c.getLong(0)).put("title", c.getString(1))
                .put("note", c.getString(2)).put("trigger_at", c.getLong(3))
                .put("time", Reminders.fmt(c.getLong(3)))
                .put("repeat", Reminders.repeatName(c.getInt(4)))
                .put("remind", c.getInt(5) == 1).put("done", c.getInt(6) == 1)
                .put("entry_id", c.getLong(7)).put("priority", Reminders.priorityName(c.getInt(8)));
    }
    JSONArray toolListReminders(boolean includeDone, long from, long to) throws Exception {
        Cursor c = db.rawQuery("SELECT id,title,note,trigger_at,repeat_type,remind,done,entry_id,COALESCE(priority,1)"
                + " FROM reminders WHERE trigger_at>=? AND trigger_at<?"
                + (includeDone ? "" : " AND done=0") + " ORDER BY trigger_at",
                new String[]{String.valueOf(from), String.valueOf(to)});
        JSONArray arr = new JSONArray();
        while (c.moveToNext()) arr.put(reminderRowJson(c));
        c.close(); return arr;
    }
}
