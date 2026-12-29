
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
    TextView timerTv, levelTv, statusTv; Button recBtn, pauseBtn;
    LinearLayout pageRec, pageKb; ListView recList, kbList; EditText searchEt;
    ArrayAdapter<String> recAdapter, kbAdapter; List<File> recFiles = new ArrayList<>();
    List<Long> kbIds = new ArrayList<>(); MediaPlayer player; String playingPath;
    java.net.ServerSocket mcpServer; volatile boolean mcpRunning; static final int MCP_PORT = 8765;
    LinearLayout recCatRow, kbCatRow; long recFilterCat = -1, kbFilterCat = -1; // -1=全部 0=未分类 >0=分类id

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
        Cursor cc = db.rawQuery("SELECT COUNT(*) FROM categories", null);
        if (cc.moveToFirst() && cc.getLong(0) == 0)
            for (String n : new String[]{"日记","学习","工作","想法"}) ensureCategory(n);
        cc.close();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
        buildUi(); refreshRecs(); refreshKb("");
        new Thread(this::extractModels).start();
    }

    void buildUi() {
        LinearLayout root = new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL);
        LinearLayout tabs = new LinearLayout(this);
        Button t1 = new Button(this); t1.setText("录音"); Button t2 = new Button(this); t2.setText("知识库");
        t1.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1)); t2.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        tabs.addView(t1); tabs.addView(t2); root.addView(tabs);
        FrameLayout frame = new FrameLayout(this);
        frame.setLayoutParams(new LinearLayout.LayoutParams(-1, 0, 1)); root.addView(frame);
        // --- recording page ---
        pageRec = new LinearLayout(this); pageRec.setOrientation(LinearLayout.VERTICAL); pageRec.setPadding(40,40,40,40);
        timerTv = new TextView(this); timerTv.setText("00:00"); timerTv.setTextSize(48); timerTv.setGravity(Gravity.CENTER);
        levelTv = new TextView(this); levelTv.setText(""); levelTv.setGravity(Gravity.CENTER); levelTv.setTextColor(Color.rgb(0,150,0));
        statusTv = new TextView(this); statusTv.setText("离线转写 · 模型内置 · 不上传"); statusTv.setGravity(Gravity.CENTER);
        LinearLayout btns = new LinearLayout(this); btns.setGravity(Gravity.CENTER);
        recBtn = new Button(this); recBtn.setText("● 开始录音"); recBtn.setTextSize(20);
        pauseBtn = new Button(this); pauseBtn.setText("暂停"); pauseBtn.setEnabled(false);
        btns.addView(recBtn); btns.addView(pauseBtn);
        recList = new ListView(this);
        recCatRow = new LinearLayout(this);
        HorizontalScrollView recCatScroll = new HorizontalScrollView(this); recCatScroll.addView(recCatRow);
        pageRec.addView(timerTv); pageRec.addView(levelTv); pageRec.addView(btns); pageRec.addView(statusTv);
        pageRec.addView(recCatScroll); pageRec.addView(recList);
        frame.addView(pageRec);
        // --- knowledge base page ---
        pageKb = new LinearLayout(this); pageKb.setOrientation(LinearLayout.VERTICAL); pageKb.setPadding(30,30,30,30);
        searchEt = new EditText(this); searchEt.setHint("搜我学过的、知道的、关于我的一切…");
        searchEt.addTextChangedListener(new TextWatcher(){ public void afterTextChanged(Editable s){ refreshKb(s.toString().trim()); }
            public void beforeTextChanged(CharSequence s,int a,int b,int c){} public void onTextChanged(CharSequence s,int a,int b,int c){} });
        LinearLayout kbBtns = new LinearLayout(this);
        Button addBtn = new Button(this); addBtn.setText("＋ 新建条目");
        Button expBtn = new Button(this); expBtn.setText("导出");
        Button impBtn = new Button(this); impBtn.setText("导入");
        Button catBtn = new Button(this); catBtn.setText("分类管理");
        Button mcpBtn = new Button(this); mcpBtn.setText("MCP 服务");
        kbBtns.addView(addBtn); kbBtns.addView(catBtn); kbBtns.addView(mcpBtn); kbBtns.addView(expBtn); kbBtns.addView(impBtn);
        kbList = new ListView(this);
        kbCatRow = new LinearLayout(this);
        HorizontalScrollView kbCatScroll = new HorizontalScrollView(this); kbCatScroll.addView(kbCatRow);
        pageKb.addView(searchEt); pageKb.addView(kbCatScroll); pageKb.addView(kbBtns); pageKb.addView(kbList);
        catBtn.setOnClickListener(v -> manageCategories());
        mcpBtn.setOnClickListener(v -> mcpDialog());
        pageKb.setVisibility(View.GONE); frame.addView(pageKb);
        t1.setOnClickListener(v -> { pageRec.setVisibility(View.VISIBLE); pageKb.setVisibility(View.GONE); });
        t2.setOnClickListener(v -> { pageRec.setVisibility(View.GONE); pageKb.setVisibility(View.VISIBLE); refreshKb(searchEt.getText().toString().trim()); });
        recBtn.setOnClickListener(v -> { if (!recording) startRec(); else stopRec(); });
        pauseBtn.setOnClickListener(v -> togglePause());
        addBtn.setOnClickListener(v -> editEntry(-1));
        expBtn.setOnClickListener(v -> exportKb());
        impBtn.setOnClickListener(v -> { Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT); i.setType("*/*"); startActivityForResult(i, 7); });
        recList.setOnItemClickListener((p,v,pos,id) -> recMenu(recFiles.get(pos)));
        kbList.setOnItemClickListener((p,v,pos,id) -> showEntry(kbIds.get(pos)));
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
            } catch (IOException e) { ui.post(() -> statusTv.setText("模型解压失败: " + name)); }
        }
    }

    // ---------- recording ----------
    void startRec() {
        int sr = 16000, min = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        recorder = new AudioRecord(MediaRecorder.AudioSource.MIC, sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, 64000));
        if (recorder.getState() != AudioRecord.STATE_INITIALIZED) { toast("麦克风初始化失败"); return; }
        pcmBuf = new ByteArrayOutputStream(); recording = true; paused = false; pausedAccum = 0;
        recStartMs = System.currentTimeMillis();
        recorder.startRecording();
        recBtn.setText("■ 停止并转写"); pauseBtn.setEnabled(true); pauseBtn.setText("暂停");
        recThread = new Thread(() -> {
            byte[] buf = new byte[3200];
            while (recording) {
                int n = recorder.read(buf, 0, buf.length);
                if (n > 0 && !paused) {
                    synchronized (pcmBuf) { pcmBuf.write(buf, 0, n); }
                    int peak = 0; for (int i = 0; i + 1 < n; i += 2) { int s = Math.abs((short)(buf[i] | (buf[i+1] << 8))); if (s > peak) peak = s; }
                    int bars = Math.min(30, peak * 30 / 32768);
                    ui.post(() -> { StringBuilder sb = new StringBuilder(); for (int i=0;i<bars;i++) sb.append('▮'); levelTv.setText(sb.toString()); });
                }
            }
        }); recThread.start();
        ui.postDelayed(this::tick, 200);
    }
    void tick() {
        if (!recording) return;
        long el = System.currentTimeMillis() - recStartMs - pausedAccum - (paused ? System.currentTimeMillis() - pauseStart : 0);
        timerTv.setText(String.format(Locale.US, "%02d:%02d", el/60000, el/1000%60));
        ui.postDelayed(this::tick, 200);
    }
    void togglePause() {
        if (!paused) { paused = true; pauseStart = System.currentTimeMillis(); pauseBtn.setText("继续"); }
        else { paused = false; pausedAccum += System.currentTimeMillis() - pauseStart; pauseBtn.setText("暂停"); }
    }
    void stopRec() {
        recording = false; recBtn.setText("● 开始录音"); pauseBtn.setEnabled(false);
        try { recThread.join(1000); } catch (Exception ignored) {}
        recorder.stop(); recorder.release(); recorder = null;
        byte[] pcm; synchronized (pcmBuf) { pcm = pcmBuf.toByteArray(); }
        if (pcm.length < 16000) { toast("录音太短"); return; }
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        File wav = new File(recDir, stamp + ".wav");
        try { writeWav(wav, pcm); } catch (IOException e) { toast("保存失败"); return; }
        refreshRecs(); statusTv.setText("转写中…（离线）");
        new Thread(() -> {
            float[] floats = new float[pcm.length / 2];
            for (int i = 0; i < floats.length; i++) floats[i] = (short)(pcm[2*i] | (pcm[2*i+1] << 8)) / 32768f;
            String text = nativeTranscribe(modelFile("zh.tzf").getAbsolutePath(), modelFile("silero_vad.onnx").getAbsolutePath(),
                    modelFile("tinypar.tpar").getAbsolutePath(), floats);
            long now = System.currentTimeMillis();
            ContentValues cv = new ContentValues();
            cv.put("title", "录音 " + new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date(now)));
            cv.put("body", text); cv.put("tags", "录音"); cv.put("created", now); cv.put("updated", now); cv.put("audio", wav.getAbsolutePath());
            cv.put("category_id", recCategory(wav.getAbsolutePath()));
            db.insert("entries", null, cv);
            String title = cv.getAsString("title");
            ui.post(() -> { statusTv.setText("转写完成，已存入知识库"); refreshKb(""); toast("已转写并入库");
                promptSendToMuse(title, now, text); });
        }).start();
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
        new AlertDialog.Builder(this).setTitle(f.getName())
            .setItems(new String[]{"播放/停止","改分类","重新转写","发转写给 Muse","发邮件给 Muse","分享音频","删除"}, (d,w) -> {
                if (w == 0) playToggle(f);
                else if (w == 1) pickCategory(recCategory(f.getAbsolutePath()), cat -> {
                        setRecCategory(f.getAbsolutePath(), cat); refreshRecs(); refreshKb(searchEt.getText().toString().trim());
                        toast("已归到「" + categoryName(cat) + "」"); });
                else if (w == 2) retranscribe(f);
                else if (w == 3) sendRecToMuse(f, false);
                else if (w == 4) sendRecToMuse(f, true);
                else if (w == 5) shareFile(f, "audio/wav");
                else new AlertDialog.Builder(this).setMessage("删除这条录音？（知识库条目保留）")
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
    void retranscribe(File f) {
        statusTv.setText("转写中…（离线）");
        new Thread(() -> {
            try {
                byte[] all = readAll(new FileInputStream(f)); int off = 44;
                float[] floats = new float[(all.length-off)/2];
                for (int i=0;i<floats.length;i++) floats[i] = (short)(all[off+2*i] | (all[off+2*i+1]<<8))/32768f;
                String text = nativeTranscribe(modelFile("zh.tzf").getAbsolutePath(), modelFile("silero_vad.onnx").getAbsolutePath(),
                        modelFile("tinypar.tpar").getAbsolutePath(), floats);
                long now = System.currentTimeMillis(); ContentValues cv = new ContentValues();
                cv.put("title","录音 "+f.getName().replace(".wav","")); cv.put("body",text); cv.put("tags","录音");
                cv.put("created",now); cv.put("updated",now); cv.put("audio",f.getAbsolutePath()); cv.put("category_id", recCategory(f.getAbsolutePath()));
                db.insert("entries",null,cv);
                String title = cv.getAsString("title");
                ui.post(() -> { statusTv.setText("转写完成，已存入知识库"); refreshKb("");
                    promptSendToMuse(title, now, text); });
            } catch (IOException e) { ui.post(() -> toast("读取录音失败")); }
        }).start();
    }

    // ---------- knowledge base ----------
    void refreshKb(String q) {
        kbIds.clear(); List<String> labels = new ArrayList<>();
        StringBuilder sql = new StringBuilder("SELECT id,title,tags,created,body,IFNULL(category_id,0) FROM entries WHERE 1=1");
        List<String> args = new ArrayList<>();
        if (kbFilterCat >= 0) { sql.append(" AND IFNULL(category_id,0)=?"); args.add(String.valueOf(kbFilterCat)); }
        if (!q.isEmpty()) { String like = "%" + q + "%";
            sql.append(" AND (title LIKE ? OR body LIKE ? OR tags LIKE ?)");
            args.add(like); args.add(like); args.add(like); }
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
        Cursor c = db.rawQuery("SELECT title,body,tags,created,IFNULL(category_id,0) FROM entries WHERE id=?", new String[]{String.valueOf(id)});
        if (!c.moveToFirst()) { c.close(); return; }
        String title=c.getString(0), body=c.getString(1), tags=c.getString(2); long created=c.getLong(3); long catId=c.getLong(4); c.close();
        TextView tv = new TextView(this); tv.setText(body); tv.setTextSize(17); tv.setPadding(40,30,40,30); tv.setTextIsSelectable(true);
        ScrollView sv = new ScrollView(this); sv.addView(tv);
        LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL);
        LinearLayout museBtns = new LinearLayout(this); museBtns.setPadding(30,10,30,10);
        Button sendBtn = new Button(this); sendBtn.setText("发给 Muse");
        sendBtn.setLayoutParams(new LinearLayout.LayoutParams(0,-2,1));
        Button mailBtn = new Button(this); mailBtn.setText("发邮件给 Muse");
        mailBtn.setLayoutParams(new LinearLayout.LayoutParams(0,-2,1));
        museBtns.addView(sendBtn); museBtns.addView(mailBtn);
        box.addView(sv); box.addView(museBtns);
        AlertDialog dlg = new AlertDialog.Builder(this).setTitle(title + "  [" + categoryName(catId) + " · " + tags + "]").setView(box)
            .setPositiveButton("复制", (d,w) -> { android.content.ClipboardManager cm=(android.content.ClipboardManager)getSystemService(CLIPBOARD_SERVICE);
                cm.setPrimaryClip(ClipData.newPlainText("kb", body)); toast("已复制"); })
            .setNeutralButton("编辑", (d,w) -> editEntry(id))
            .setNegativeButton("关闭", null).create();
        sendBtn.setOnClickListener(v -> { dlg.dismiss(); shareToMuse(title, created, body); });
        mailBtn.setOnClickListener(v -> { dlg.dismiss(); emailToMuse(title, created, body); });
        dlg.show();
    }
    void editEntry(long id) {
        LinearLayout form = new LinearLayout(this); form.setOrientation(LinearLayout.VERTICAL); form.setPadding(40,20,40,20);
        EditText titleEt = new EditText(this); titleEt.setHint("标题");
        EditText tagsEt = new EditText(this); tagsEt.setHint("标签（空格分隔，如：茶 创业）");
        EditText bodyEt = new EditText(this); bodyEt.setHint("正文"); bodyEt.setMinLines(6); bodyEt.setGravity(Gravity.TOP);
        final long[] selCat = { kbFilterCat > 0 ? kbFilterCat : 0 };
        if (id >= 0) { Cursor c = db.rawQuery("SELECT title,body,tags,IFNULL(category_id,0) FROM entries WHERE id=?", new String[]{String.valueOf(id)});
            if (c.moveToFirst()) { titleEt.setText(c.getString(0)); bodyEt.setText(c.getString(1)); tagsEt.setText(c.getString(2)); selCat[0]=c.getLong(3); } c.close(); }
        Button catPickBtn = new Button(this);
        catPickBtn.setText("分类：" + categoryName(selCat[0]) + "（点选）");
        catPickBtn.setOnClickListener(v -> pickCategory(selCat[0], cat -> { selCat[0]=cat;
            catPickBtn.setText("分类：" + categoryName(cat) + "（点选）"); }));
        form.addView(titleEt); form.addView(catPickBtn); form.addView(tagsEt); form.addView(bodyEt);
        AlertDialog.Builder b = new AlertDialog.Builder(this).setTitle(id>=0?"编辑条目":"新建条目").setView(form)
            .setPositiveButton("保存", (d,w) -> {
                ContentValues cv = new ContentValues(); long now = System.currentTimeMillis();
                cv.put("title", titleEt.getText().toString().trim().isEmpty() ? "无题" : titleEt.getText().toString().trim());
                cv.put("body", bodyEt.getText().toString()); cv.put("tags", tagsEt.getText().toString().trim()); cv.put("updated", now); cv.put("category_id", selCat[0]);
                if (id >= 0) db.update("entries", cv, "id=?", new String[]{String.valueOf(id)});
                else { cv.put("created", now); db.insert("entries", null, cv); }
                refreshKb(searchEt.getText().toString().trim());
            }).setNegativeButton("取消", null);
        if (id >= 0) b.setNeutralButton("删除", (d,w) -> new AlertDialog.Builder(this).setMessage("删除这条知识？")
            .setPositiveButton("删除",(x,y)->{ db.delete("entries","id=?",new String[]{String.valueOf(id)}); refreshKb(""); })
            .setNegativeButton("取消",null).show());
        b.show();
    }
    void exportKb() {
        try {
            JSONArray arr = new JSONArray(); StringBuilder md = new StringBuilder("# 我的知识库\n\n");
            Cursor c = db.rawQuery("SELECT title,body,tags,created,IFNULL(category_id,0) FROM entries ORDER BY created", null);
            SimpleDateFormat df = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
            while (c.moveToNext()) { JSONObject o = new JSONObject();
                o.put("title",c.getString(0)); o.put("body",c.getString(1)); o.put("tags",c.getString(2)); o.put("created",c.getLong(3)); o.put("category",categoryName(c.getLong(4)));
                arr.put(o);
                md.append("## ").append(c.getString(0)).append("\n\n- 时间: ").append(df.format(new Date(c.getLong(3))))
                  .append("\n- 分类: ").append(categoryName(c.getLong(4)))
                  .append("\n- 标签: ").append(c.getString(2)).append("\n\n").append(c.getString(1)).append("\n\n---\n\n"); }
            c.close();
            File dir = new File(getExternalFilesDir(null), "export"); dir.mkdirs();
            writeFile(new File(dir,"knowledge.json"), arr.toString(2));
            File mdFile = new File(dir,"knowledge.md"); writeFile(mdFile, md.toString());
            toast("已导出 " + arr.length() + " 条，可在分享面板选 Muse 或邮件");
            shareFile(mdFile, "text/markdown", "导出知识库（可选 Muse / 邮件）");
        } catch (Exception e) { toast("导出失败: " + e.getMessage()); }
    }
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != 7 || res != RESULT_OK || data == null || data.getData() == null) return;
        new Thread(() -> {
            try (InputStream in = getContentResolver().openInputStream(data.getData())) {
                String s = new String(readAll(in), "UTF-8"); int count = 0;
                if (s.trim().startsWith("[")) { JSONArray arr = new JSONArray(s);
                    for (int i=0;i<arr.length();i++){ JSONObject o=arr.getJSONObject(i); ContentValues cv=new ContentValues();
                        long now=System.currentTimeMillis();
                        cv.put("title",o.optString("title","无题")); cv.put("body",o.optString("body",""));
                        cv.put("tags",o.optString("tags","导入")); cv.put("created",o.optLong("created",now)); cv.put("updated",now);
                        String catName = o.optString("category","").trim();
                        cv.put("category_id", (catName.isEmpty() || catName.equals("未分类")) ? 0 : ensureCategory(catName));
                        db.insert("entries",null,cv); count++; } }
                else { ContentValues cv=new ContentValues(); long now=System.currentTimeMillis();
                    cv.put("title","导入文本 "+new SimpleDateFormat("MM-dd HH:mm",Locale.US).format(new Date(now)));
                    cv.put("body",s); cv.put("tags","导入"); cv.put("created",now); cv.put("updated",now);
                    db.insert("entries",null,cv); count=1; }
                int fc = count; ui.post(() -> { toast("导入 " + fc + " 条"); refreshKb(""); });
            } catch (Exception e) { ui.post(() -> toast("导入失败")); }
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
        new AlertDialog.Builder(this).setTitle("选择分类")
            .setItems(items.toArray(new String[0]), (d,w) -> {
                if (w == 0) cb.onPick(0);
                else if (w <= ids.size()) cb.onPick(ids.get(w-1));
                else {
                    EditText et = new EditText(this); et.setHint("分类名，如：茶 / 创业 / 家人");
                    new AlertDialog.Builder(this).setTitle("新建分类").setView(et)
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
            Button b = new Button(this);
            long cur = forRec ? recFilterCat : kbFilterCat;
            b.setText(allNames.get(i) + " " + count + (cid == cur ? " ✓" : ""));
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
        new AlertDialog.Builder(this).setTitle("分类管理（未分类为系统类）")
            .setItems(items.toArray(new String[0]), (d,w) -> {
                if (w == ids.size()) {
                    EditText et = new EditText(this); et.setHint("分类名");
                    new AlertDialog.Builder(this).setTitle("新建分类").setView(et)
                        .setPositiveButton("创建", (x,y) -> { String n = et.getText().toString().trim();
                            if (!n.isEmpty()) { ensureCategory(n); refreshAll(); } })
                        .setNegativeButton("取消", null).show();
                } else {
                    long cid = ids.get(w); String old = names.get(w);
                    new AlertDialog.Builder(this).setTitle(old)
                        .setItems(new String[]{"重命名","删除分类（条目变未分类，不删内容）"}, (x,y) -> {
                            if (y == 0) {
                                EditText et = new EditText(this); et.setText(old);
                                new AlertDialog.Builder(this).setTitle("重命名分类").setView(et)
                                    .setPositiveButton("保存", (a,b2) -> { String n = et.getText().toString().trim();
                                        if (n.isEmpty() || n.equals("未分类")) { toast("名字不合法"); return; }
                                        ContentValues cv = new ContentValues(); cv.put("name", n);
                                        try { db.update("categories", cv, "id=?", new String[]{String.valueOf(cid)}); }
                                        catch (Exception e) { toast("已有同名分类"); return; }
                                        refreshAll(); })
                                    .setNegativeButton("取消", null).show();
                            } else {
                                new AlertDialog.Builder(this).setMessage("删除分类「" + old + "」？里面的录音和条目不会删，变为未分类。")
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
        new AlertDialog.Builder(this).setTitle("转写完成")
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
        new AlertDialog.Builder(this).setTitle("MCP 服务（让 Muse 直连管理）").setView(tv)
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
                    JSONObject content = new JSONObject().put("type","text").put("text", out.toString());
                    resp.put("result", new JSONObject().put("content", new JSONArray().put(content)).put("isError", false));
                } catch (Exception e) {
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
            default: throw new Exception("未知工具: " + name);
        }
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
}
