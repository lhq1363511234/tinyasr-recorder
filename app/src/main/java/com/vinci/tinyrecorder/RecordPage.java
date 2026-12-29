package com.vinci.tinyrecorder;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Locale;

/**
 * 录音页（模块2）：沉浸式录音界面。
 * 对照 UI 要求 §六.2 / §七录音动效 / §八真实交互：
 * 大录音按钮、真实波形（AudioRecord 采样峰值，非随机动画）、计时、
 * 暂停/继续/结束、退出确认（由 MainActivity 守卫）、转写状态如实呈现
 * （录后离线转写，不假装实时字幕）、按钮呼吸、波形平滑出现/暂停冻结、
 * 结束状态过渡。套模块1设计系统，深浅色跟随系统。
 */
public final class RecordPage {
    public interface Actions {
        void onToggleRecord();   // 开始 / 停止并转写
        void onTogglePause();
        void onDiscard();        // 放弃本次录音（已确认后）
        void onMark();           // 录音中打点标记
    }

    public final LinearLayout root;
    private final Context ctx;
    private final Design.Palette pal;
    private final Actions act;
    private final TextView stateTv, timerTv, hintTv, resultTv;
    private final WaveformView wave;
    private final Button recBtn, pauseBtn, discardBtn, markBtn;
    private final TextView marksTv;
    private final ProgressBar transBar;
    private final LinearLayout listBox;
    private ValueAnimator breath;
    private boolean breathing;

    public RecordPage(Context ctx, Actions act) {
        this.ctx = ctx; this.act = act;
        pal = Design.palette(ctx);

        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        int pad = Design.dp(ctx, Design.PAGE_PAD);
        col.setPadding(pad, Design.dp(ctx, Design.GAP_L), pad, pad);
        col.setBackgroundColor(pal.bg);

        stateTv = Design.caption(ctx, pal, "准备好了");
        stateTv.setGravity(Gravity.CENTER);
        stateTv.setContentDescription("录音状态");
        col.addView(stateTv);

        timerTv = Design.text(ctx, pal, "00:00", 56, pal.text, true);
        timerTv.setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD);
        timerTv.setGravity(Gravity.CENTER);
        timerTv.setContentDescription("录音时长");
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(-2, -2);
        tlp.topMargin = Design.dp(ctx, Design.GAP_S);
        timerTv.setLayoutParams(tlp);
        col.addView(timerTv);

        wave = new WaveformView(ctx, pal);
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(-1, Design.dp(ctx, 120));
        wlp.topMargin = Design.dp(ctx, Design.GAP_M);
        wave.setLayoutParams(wlp);
        wave.setContentDescription("实时音量波形");
        col.addView(wave);

        hintTv = Design.caption(ctx, pal, "离线转写 · 模型内置 · 不上传。停止后自动转写存入知识库。");
        hintTv.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(-2, -2);
        hlp.topMargin = Design.dp(ctx, Design.GAP_S);
        hintTv.setLayoutParams(hlp);
        col.addView(hintTv);

        marksTv = Design.caption(ctx, pal, "");
        marksTv.setGravity(Gravity.CENTER);
        marksTv.setVisibility(View.GONE);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(-1, -2);
        mlp.topMargin = Design.dp(ctx, Design.GAP_S);
        marksTv.setLayoutParams(mlp);
        col.addView(marksTv);

        // 大录音按钮（圆形，呼吸动效只在录音中）——底部固定拇指区，位置不移动
        recBtn = new Button(ctx);
        recBtn.setText("●");
        recBtn.setTextSize(34);
        recBtn.setTextColor(pal.onBrand);
        recBtn.setAllCaps(false);
        recBtn.setStateListAnimator(null);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(pal.brand);
        recBtn.setBackground(circle);
        int sz = Design.dp(ctx, 88);
        recBtn.setLayoutParams(new LinearLayout.LayoutParams(sz, sz));
        recBtn.setContentDescription("开始录音");
        Design.pressable(recBtn, pal);
        recBtn.setOnClickListener(v -> act.onToggleRecord());

        pauseBtn = Design.ghostButton(ctx, pal, "暂停");
        pauseBtn.setEnabled(false);
        pauseBtn.setOnClickListener(v -> act.onTogglePause());
        markBtn = Design.ghostButton(ctx, pal, "⚑ 打点");
        markBtn.setEnabled(false);
        markBtn.setContentDescription("打点标记");
        markBtn.setOnClickListener(v -> act.onMark());
        discardBtn = Design.ghostButton(ctx, pal, "放弃");
        discardBtn.setEnabled(false);
        discardBtn.setOnClickListener(v -> act.onDiscard());

        // 转写状态区：如实呈现录后转写，不假装实时字幕
        transBar = new ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal);
        transBar.setIndeterminate(true);
        transBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-1, -2);
        plp.topMargin = Design.dp(ctx, Design.GAP_M);
        transBar.setLayoutParams(plp);
        col.addView(transBar);

        resultTv = Design.body(ctx, pal, "");
        resultTv.setVisibility(View.GONE);
        LinearLayout.LayoutParams relp = new LinearLayout.LayoutParams(-1, -2);
        relp.topMargin = Design.dp(ctx, Design.GAP_M);
        resultTv.setLayoutParams(relp);
        resultTv.setBackground(Design.cardBg(ctx, pal));
        int rp = Design.dp(ctx, Design.GAP_M);
        resultTv.setPadding(rp, rp, rp, rp);
        col.addView(resultTv);

        // 录音列表区（分类筛选 + 列表由 MainActivity 填入，旧功能不丢）
        listBox = new LinearLayout(ctx);
        listBox.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(-1, -2);
        llp.topMargin = Design.dp(ctx, Design.GAP_L);
        listBox.setLayoutParams(llp);
        TextView listTitle = Design.title(ctx, pal, "我的录音");
        listBox.addView(listTitle);
        col.addView(listBox);

        ScrollView scroll = new ScrollView(ctx);
        scroll.setBackgroundColor(pal.bg);
        scroll.setFillViewport(true);
        scroll.addView(col);
        // 底部固定控制区：暂停 | 88dp 大圆钮 | 打点，放弃为次级小钮
        LinearLayout bottom = new LinearLayout(ctx);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setBackgroundColor(pal.surface);
        bottom.setPadding(Design.dp(ctx, Design.PAGE_PAD), Design.dp(ctx, Design.GAP_M),
                Design.dp(ctx, Design.PAGE_PAD), Design.dp(ctx, Design.GAP_M));
        LinearLayout row = new LinearLayout(ctx);
        row.setGravity(Gravity.CENTER);
        row.addView(pauseBtn);
        LinearLayout.LayoutParams rlp2 = new LinearLayout.LayoutParams(Design.dp(ctx, 88), Design.dp(ctx, 88));
        rlp2.setMargins(Design.dp(ctx, Design.GAP_L), 0, Design.dp(ctx, Design.GAP_L), 0);
        recBtn.setLayoutParams(rlp2);
        row.addView(recBtn);
        row.addView(markBtn);
        bottom.addView(row);
        LinearLayout.LayoutParams dlp2 = new LinearLayout.LayoutParams(-2, -2);
        dlp2.gravity = Gravity.CENTER_HORIZONTAL;
        dlp2.topMargin = Design.dp(ctx, Design.GAP_S);
        discardBtn.setLayoutParams(dlp2);
        bottom.addView(discardBtn);
        root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(pal.bg);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(-1, 0, 1));
        root.addView(scroll);
        root.addView(Design.divider(ctx, pal));
        root.addView(bottom);
    }

    /** MainActivity 把分类筛选条和录音列表挂到这里。 */
    public LinearLayout listBox() { return listBox; }

    // ---------- 状态呈现（MainActivity 驱动，全部真实状态） ----------
    public void showIdle(String msg) {
        stopBreath();
        stateTv.setText(msg);
        recBtn.setText("●"); recBtn.setEnabled(true);
        recBtn.setContentDescription("开始录音");
        pauseBtn.setEnabled(false); pauseBtn.setText("暂停");
        discardBtn.setEnabled(false); markBtn.setEnabled(false);
        transBar.setVisibility(View.GONE);
        wave.setActive(false);
    }

    public void showRecording(boolean paused) {
        stateTv.setText(paused ? "已暂停" : "正在录音");
        recBtn.setText("■"); recBtn.setEnabled(true);
        recBtn.setContentDescription("停止并转写");
        pauseBtn.setEnabled(true); pauseBtn.setText(paused ? "继续" : "暂停");
        discardBtn.setEnabled(true); markBtn.setEnabled(!paused);
        transBar.setVisibility(View.GONE);
        wave.setActive(!paused); // 暂停时波形冻结
        if (paused) stopBreath(); else startBreath();
    }

    public void showTranscribing() {
        stopBreath();
        stateTv.setText("转写中…（离线，录后转写）");
        recBtn.setEnabled(false);
        pauseBtn.setEnabled(false);
        discardBtn.setEnabled(false); markBtn.setEnabled(false);
        transBar.setVisibility(View.VISIBLE);
        wave.setActive(false);
        resultTv.setVisibility(View.GONE);
    }

    public void showResult(String text) {
        transBar.setVisibility(View.GONE);
        if (text == null || text.trim().isEmpty()) {
            resultTv.setText("转写完成，但没识别到文字。录音已保存，可在下方列表重新转写。");
        } else {
            String t = text.trim();
            resultTv.setText("转写完成，已存入知识库：\n" + (t.length() > 300 ? t.substring(0, 300) + "…" : t));
        }
        resultTv.setVisibility(View.VISIBLE);
        Design.cardIn(resultTv, 0);
    }

    public void showError(String msg) {
        stopBreath();
        stateTv.setText(msg);
        stateTv.setTextColor(pal.error);
        transBar.setVisibility(View.GONE);
        wave.setActive(false);
        // 错误态短暂停留后恢复状态色（文案保留到下一次操作）
        stateTv.postDelayed(() -> stateTv.setTextColor(pal.text2), 4000);
    }

    public void setTimer(long elapsedMs) {
        long s = elapsedMs / 1000;
        timerTv.setText(String.format(Locale.US, "%02d:%02d", s / 60, s % 60));
    }

    /** 真实电平 0..1（AudioRecord 采样峰值），主线程调用。 */
    public void pushLevel(float level) { wave.push(level); }

    public void clearWave() { wave.clear(); }

    /** 打点标记呈现：⚑ 00:32 · 01:05（真实时间点，存条目 marks 字段）。 */
    public void showMarks(java.util.List<Long> marksMs) {
        if (marksMs == null || marksMs.isEmpty()) { marksTv.setVisibility(View.GONE); markBtn.setText("⚑ 打点"); return; }
        StringBuilder sb = new StringBuilder("⚑ ");
        for (int i = 0; i < marksMs.size(); i++) {
            long sec = marksMs.get(i) / 1000;
            if (i > 0) sb.append(" · ");
            sb.append(String.format(Locale.US, "%02d:%02d", sec / 60, sec % 60));
        }
        marksTv.setText(sb.toString());
        marksTv.setVisibility(View.VISIBLE);
        markBtn.setText("⚑ 打点 (" + marksMs.size() + ")");
    }

    // 录音按钮呼吸：1.0↔1.06 缩放，1.6s 往返，克制
    private void startBreath() {
        if (breathing || !Design.motionEnabled(ctx)) return; // 减少动态：不呼吸
        breathing = true;
        breath = ValueAnimator.ofFloat(1f, 1.06f);
        breath.setDuration(800);
        breath.setRepeatMode(ValueAnimator.REVERSE);
        breath.setRepeatCount(ValueAnimator.INFINITE);
        breath.setInterpolator(new AccelerateDecelerateInterpolator());
        breath.addUpdateListener(a -> {
            float v = (Float) a.getAnimatedValue();
            recBtn.setScaleX(v); recBtn.setScaleY(v);
        });
        breath.start();
    }

    private void stopBreath() {
        breathing = false;
        if (breath != null) { breath.cancel(); breath = null; }
        recBtn.animate().scaleX(1f).scaleY(1f).setDuration(Design.dur(ctx, Design.DUR_PRESS)).start();
    }

    /**
     * 真实波形：环形缓冲保存最近电平，竖条镜像绘制。
     * 数据只来自 push() 的采样峰值；静默时条高趋零，不随机生成。
     * 开始时 alpha 平滑出现；暂停/停止时冻结并渐隐到基线。
     */
    static final class WaveformView extends View {
        private static final int BARS = 48;
        private final float[] levels = new float[BARS];
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Design.Palette pal;
        private int head;
        private boolean active;
        private float alphaF = 0.25f;

        WaveformView(Context ctx, Design.Palette pal) {
            super(ctx);
            this.pal = pal;
            paint.setColor(pal.brand);
            paint.setStrokeCap(Paint.Cap.ROUND);
        }

        void push(float level) {
            if (!active) return;
            levels[head] = Math.max(0f, Math.min(1f, level));
            head = (head + 1) % BARS;
            invalidate();
        }

        void clear() {
            java.util.Arrays.fill(levels, 0f);
            head = 0;
            invalidate();
        }

        void setActive(boolean on) {
            active = on;
            // 波形平滑出现 / 冻结渐隐
            animate().cancel();
            ValueAnimator a = ValueAnimator.ofFloat(alphaF, on ? 1f : 0.25f);
            a.setDuration(Design.dur(getContext(), 350));
            a.addUpdateListener(v -> { alphaF = (Float) v.getAnimatedValue(); invalidate(); });
            a.start();
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            super.onDraw(c);
            int w = getWidth(), h = getHeight();
            if (w == 0 || h == 0) return;
            float slot = (float) w / BARS;
            float barW = Math.max(Design.dp(getContext(), 3), slot * 0.55f);
            paint.setStrokeWidth(barW);
            paint.setAlpha(Math.round(255 * alphaF));
            float mid = h / 2f;
            float minHalf = Design.dp(getContext(), 2);
            for (int i = 0; i < BARS; i++) {
                float lv = levels[(head + i) % BARS];
                // 对数感知的视觉映射，仍单调对应真实电平
                float half = minHalf + (float) Math.sqrt(lv) * (mid - minHalf);
                float x = slot * i + slot / 2f;
                c.drawLine(x, mid - half, x, mid + half, paint);
            }
        }
    }
}
