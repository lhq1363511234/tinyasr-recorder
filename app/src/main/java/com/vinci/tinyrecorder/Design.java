package com.vinci.tinyrecorder;

import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.TextUtils;
import android.content.res.ColorStateList;
import android.os.Build;
import android.provider.Settings;
import android.animation.ValueAnimator;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.animation.DecelerateInterpolator;
import android.widget.Button;
import android.widget.EditText;
import android.graphics.drawable.ColorDrawable;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

/**
 * 「记得」设计系统（模块1）。
 *
 * 原生 Java + View 体系，不引 Compose。所有颜色/字体/间距/圆角只在这里定义，
 * 页面代码只引用语义 token，不散落硬编码。深浅色跟随系统（uiMode night mask）。
 *
 * 视觉方向：高级、简约、现代。暖纸底 + 深墨字 + 青绿品牌色（记忆/生长），
 * 大留白、细分割线、柔和圆角；不用霓虹、不堆默认控件。
 */
public final class Design {
    private Design() {}

    // ---------- 间距 / 圆角（dp） ----------
    public static final int PAGE_PAD = 20;      // 页面边距
    public static final int GAP_S = 8;
    public static final int GAP_M = 16;
    public static final int GAP_L = 24;
    public static final int RADIUS_CARD = 16;
    public static final int RADIUS_PILL = 999;
    public static final int RADIUS_INPUT = 12;

    // ---------- 动效参数 ----------
    public static final long DUR_PAGE = 220;    // 页面渐隐
    public static final long DUR_CARD = 320;    // 卡片入场
    public static final long DUR_PRESS = 120;   // 点击反馈
    public static final long DUR_MICRO = 180;   // 微交互（标签/图标/撤销条）
    public static final long DUR_EXIT = 200;    // 删除滑出/淡出
    public static final long DUR_COUNT = 500;   // 数字变化

    /**
     * 系统「减少动态效果」：开发者选项/无障碍把动画缩放设为 0 时，
     * ANIMATOR/TRANSITION_DURATION_SCALE 为 0 —— 此时所有动效直接落终态。
     * 纯函数版供单测：任一缩放为 0 即视为减少动态。
     */
    public static boolean reducedMotion(float animatorScale, float transitionScale) {
        return animatorScale == 0f || transitionScale == 0f;
    }
    public static boolean motionEnabled(Context ctx) {
        try {
            float a = Settings.Global.getFloat(ctx.getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
            float t = Settings.Global.getFloat(ctx.getContentResolver(),
                    Settings.Global.TRANSITION_ANIMATION_SCALE, 1f);
            return !reducedMotion(a, t);
        } catch (Exception e) { return true; }
    }
    /** 统一时长：减少动态时为 0（立即终态），否则原值。 */
    public static long dur(Context ctx, long base) {
        return motionEnabled(ctx) ? base : 0L;
    }

    /** 一套语义颜色。浅/深各一份，字段名即用途。 */
    public static final class Palette {
        public final boolean dark;
        public final int brand;        // 品牌主色（录音按钮、选中态）
        public final int brandSoft;    // 品牌浅底（标签、选中胶囊）
        public final int onBrand;      // 品牌色上的文字
        public final int bg;           // 页面背景
        public final int surface;      // 卡片表面
        public final int surface2;     // 次级表面（搜索框、概览块）
        public final int text;         // 主文字
        public final int text2;        // 辅助文字
        public final int divider;      // 分割线 / 卡片描边
        public final int success;
        public final int warning;
        public final int error;
        public final int band;         // 顶部品牌带
        public final int onBand;       // 品牌带上的文字
        public final int sheet;        // 内容 sheet 表面

        Palette(boolean dark) {
            this.dark = dark;
            if (!dark) {
                brand     = Color.rgb(0x1F, 0x7A, 0x5C); // 青绿
                brandSoft = Color.rgb(0xE3, 0xF0, 0xEA);
                onBrand   = Color.WHITE;
                bg        = Color.rgb(0xF7, 0xF5, 0xF0); // 暖纸
                surface   = Color.WHITE;
                surface2  = Color.rgb(0xEF, 0xEC, 0xE4);
                text      = Color.rgb(0x1C, 0x1E, 0x1A);
                text2     = Color.rgb(0x6E, 0x72, 0x6A);
                divider   = Color.rgb(0xE4, 0xE0, 0xD6);
                success   = Color.rgb(0x2E, 0x7D, 0x32);
                warning   = Color.rgb(0xB2, 0x6A, 0x00);
                error     = Color.rgb(0xB3, 0x26, 0x1E);
                band      = Color.rgb(0x1F, 0x7A, 0x5C);
                onBand    = Color.WHITE;
                sheet     = Color.WHITE;
            } else {
                brand     = Color.rgb(0x4C, 0xC3, 0x9A);
                brandSoft = Color.rgb(0x1E, 0x33, 0x2B);
                onBrand   = Color.rgb(0x0B, 0x1F, 0x17);
                bg        = Color.rgb(0x14, 0x16, 0x14);
                surface   = Color.rgb(0x1E, 0x21, 0x1E);
                surface2  = Color.rgb(0x27, 0x2B, 0x27);
                text      = Color.rgb(0xEC, 0xEE, 0xEA);
                text2     = Color.rgb(0x9A, 0x9E, 0x97);
                divider   = Color.rgb(0x2E, 0x33, 0x2E);
                success   = Color.rgb(0x81, 0xC7, 0x84);
                warning   = Color.rgb(0xFF, 0xB7, 0x4D);
                error     = Color.rgb(0xEF, 0x9A, 0x9A);
                band      = Color.rgb(0x16, 0x2B, 0x23);
                onBand    = Color.rgb(0xEC, 0xEE, 0xEA);
                sheet     = Color.rgb(0x1E, 0x21, 0x1E);
            }
        }
    }

    /** 主题：设置页可选浅色/深色/跟随系统（模块6），偏好存 settings/theme_mode。 */
    public static Palette palette(Context ctx) {
        String mode = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
                .getString("theme_mode", "system");
        if ("light".equals(mode)) return new Palette(false);
        if ("dark".equals(mode)) return new Palette(true);
        int ui = ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return new Palette(ui == Configuration.UI_MODE_NIGHT_YES);
    }

    public static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    // ---------- 字体层级 ----------
    public static TextView text(Context ctx, Palette p, String s, float sp, int color, boolean bold) {
        TextView tv = new TextView(ctx);
        tv.setText(s);
        tv.setTextSize(sp);
        tv.setTextColor(color);
        if (bold) tv.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        tv.setLineSpacing(0, 1.4f);
        return tv;
    }
    public static TextView display(Context ctx, Palette p, String s) { return text(ctx, p, s, 28, p.text, true); }
    public static TextView title(Context ctx, Palette p, String s)   { return text(ctx, p, s, 22, p.text, true); }
    public static TextView body(Context ctx, Palette p, String s)    { return text(ctx, p, s, 16, p.text, false); }
    public static TextView caption(Context ctx, Palette p, String s) { return text(ctx, p, s, 12, p.text2, false); }

    // ---------- 背景 / 形状 ----------
    public static GradientDrawable rounded(int fill, int radiusDp, Context ctx) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(ctx, radiusDp));
        return g;
    }
    public static GradientDrawable cardBg(Context ctx, Palette p) {
        GradientDrawable g = rounded(p.surface, RADIUS_CARD, ctx);
        g.setStroke(Math.max(1, dp(ctx, 1) / 2), p.divider);
        return g;
    }

    /** 内容 sheet：仅上两角大圆角（Day One 式分层）。 */
    public static GradientDrawable sheetBg(Context ctx, Palette p) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(p.sheet);
        float r = dp(ctx, 24);
        g.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        return g;
    }

    /** 给可点击 View 加水波纹（API21+）+ 轻微缩放反馈。 */
    public static void pressable(View v, Palette p) {
        if (Build.VERSION.SDK_INT >= 21 && v.getBackground() != null) {
            int ripple = Color.argb(p.dark ? 60 : 40, Color.red(p.brand), Color.green(p.brand), Color.blue(p.brand));
            v.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple), v.getBackground(), null));
        }
        v.setOnTouchListener((view, ev) -> {
            if (ev.getAction() == MotionEvent.ACTION_DOWN)
                view.animate().scaleX(0.98f).scaleY(0.98f).setDuration(dur(view.getContext(), DUR_PRESS)).start();
            else if (ev.getAction() == MotionEvent.ACTION_UP || ev.getAction() == MotionEvent.ACTION_CANCEL)
                view.animate().scaleX(1f).scaleY(1f).setDuration(dur(view.getContext(), DUR_PRESS)).start();
            return false; // 不拦截点击
        });
    }

    // ---------- 组件 ----------
    /** 卡片容器：表面色 + 圆角 + 细描边 + 内边距。 */
    public static LinearLayout card(Context ctx, Palette p) {
        LinearLayout c = new LinearLayout(ctx);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(cardBg(ctx, p));
        int pad = dp(ctx, GAP_M);
        c.setPadding(pad, pad, pad, pad);
        return c;
    }

    /** 胶囊按钮共用：单行不折行、小内边距、禁用置灰（背景+文字状态色）。 */
    private static Button pill(Context ctx, Palette p, String s, float sp, boolean bold,
                               int fill, int textColor) {
        Button b = new Button(ctx);
        b.setText(s); b.setTextSize(sp);
        b.setTypeface(Typeface.DEFAULT, bold ? Typeface.BOLD : Typeface.NORMAL);
        b.setAllCaps(false);
        b.setSingleLine(true);
        b.setEllipsize(TextUtils.TruncateAt.END);
        b.setIncludeFontPadding(false);
        b.setMinWidth(0); b.setMinimumWidth(0);
        b.setMinHeight(dp(ctx, 40)); b.setMinimumHeight(dp(ctx, 40));
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[]{-android.R.attr.state_enabled},
                rounded(p.dark ? p.surface2 : p.divider, RADIUS_PILL, ctx));
        bg.addState(new int[]{}, rounded(fill, RADIUS_PILL, ctx));
        b.setBackground(bg);
        b.setTextColor(new ColorStateList(
                new int[][]{{-android.R.attr.state_enabled}, {}},
                new int[]{p.text2, textColor}));
        b.setPadding(dp(ctx, 14), dp(ctx, 8), dp(ctx, 14), dp(ctx, 8));
        b.setStateListAnimator(null);
        pressable(b, p);
        return b;
    }

    /** 主按钮（品牌色胶囊）。 */
    public static Button primaryButton(Context ctx, Palette p, String s) {
        return pill(ctx, p, s, 15, true, p.brand, p.onBrand);
    }

    /** 次按钮（次级表面胶囊）。 */
    public static Button ghostButton(Context ctx, Palette p, String s) {
        return pill(ctx, p, s, 14, false, p.surface2, p.text);
    }

    /** 全站统一返回按钮。 */
    public static Button backButton(Context ctx, Palette p) {
        Button b = ghostButton(ctx, p, "‹ 返回");
        b.setContentDescription("返回");
        return b;
    }

    /** 可点分类/筛选胶囊：选中品牌色，未选次级表面，单行。 */
    public static Button chipButton(Context ctx, Palette p, String s, boolean selected) {
        Button b = pill(ctx, p, s, 13, selected,
                selected ? p.brand : p.surface2, selected ? p.onBrand : p.text2);
        b.setPadding(dp(ctx, 12), dp(ctx, 6), dp(ctx, 12), dp(ctx, 6));
        b.setMinHeight(dp(ctx, 36)); b.setMinimumHeight(dp(ctx, 36));
        return b;
    }

    /** 标签/分类胶囊（只读展示）。 */
    public static TextView chip(Context ctx, Palette p, String s) {
        TextView tv = text(ctx, p, s, 12, p.text2, false);
        tv.setBackground(rounded(p.surface2, RADIUS_PILL, ctx));
        tv.setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 10), dp(ctx, 4));
        popIn(tv); // 标签入场微交互
        return tv;
    }

    /** 搜索框样式（知识库页与首页入口共用视觉）。 */
    public static void styleSearch(EditText et, Palette p) {
        Context ctx = et.getContext();
        et.setBackground(rounded(p.surface2, RADIUS_INPUT, ctx));
        et.setTextColor(p.text);
        et.setHintTextColor(p.text2);
        et.setTextSize(15);
        et.setPadding(dp(ctx, 16), dp(ctx, 12), dp(ctx, 16), dp(ctx, 12));
        et.setSingleLine(true);
    }

    /** 空状态：居中文案 + 可选行动按钮。 */
    public static LinearLayout emptyState(Context ctx, Palette p, String msg, String action, Runnable onAction) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        int pad = dp(ctx, GAP_L);
        box.setPadding(pad, pad, pad, pad);
        TextView tv = caption(ctx, p, msg);
        tv.setGravity(Gravity.CENTER);
        box.addView(tv);
        popIn(box); // 空状态柔和出现
        if (action != null && onAction != null) {
            Button b = ghostButton(ctx, p, action);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.topMargin = dp(ctx, GAP_M);
            b.setLayoutParams(lp);
            b.setOnClickListener(v -> onAction.run());
            box.addView(b);
        }
        return box;
    }

    /** 细分割线。 */
    public static View divider(Context ctx, Palette p) {
        View v = new View(ctx);
        v.setBackgroundColor(p.divider);
        v.setLayoutParams(new LinearLayout.LayoutParams(-1, Math.max(1, dp(ctx, 1) / 2)));
        return v;
    }


    // ---------- 弹窗主题（全站统一） ----------
    /**
     * 弹窗必须跟 App 自己的深浅色（设置里的 theme_mode）走，不能跟系统走：
     * 用户系统深色 + App 浅色暖纸时，系统默认弹窗是深灰，与暖纸主题不一致
     * （2026-12-30 真机截图：转写完成弹窗、详情更多菜单）。
     * 全站 AlertDialog 一律用 Design.dialog(ctx) 建，禁止裸 new AlertDialog.Builder。
     */
    public static int dialogTheme(Context ctx) {
        return palette(ctx).dark
                ? android.R.style.Theme_Material_Dialog_Alert
                : android.R.style.Theme_Material_Light_Dialog_Alert;
    }
    /** Activity 主题同理按 palette 选，默认控件（输入框/列表/开关）才不串色。 */
    public static int activityTheme(Context ctx) {
        return palette(ctx).dark
                ? android.R.style.Theme_Material_NoActionBar
                : android.R.style.Theme_Material_Light_NoActionBar;
    }
    public static AlertDialog.Builder dialog(Context ctx) {
        return new ThemedDialogBuilder(ctx);
    }
    private static final class ThemedDialogBuilder extends AlertDialog.Builder {
        ThemedDialogBuilder(Context ctx) { super(ctx, dialogTheme(ctx)); }
        @Override public AlertDialog show() {
            AlertDialog d = super.show();
            styleDialog(d);
            return d;
        }
    }
    /** 弹窗外观：暖纸/深色底 + 大圆角 + 品牌色按钮 + 列表/输入框同色系。 */
    public static void styleDialog(Dialog d) {
        if (d == null) return;
        Context ctx = d.getContext();
        Palette p = palette(ctx);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(rounded(p.bg, 20, ctx));
            styleDialogView(w.getDecorView(), p);
        }
        if (d instanceof AlertDialog) {
            AlertDialog ad = (AlertDialog) d;
            styleDialogButton(ad.getButton(AlertDialog.BUTTON_POSITIVE), p, p.brand, true);
            styleDialogButton(ad.getButton(AlertDialog.BUTTON_NEGATIVE), p, p.text2, false);
            styleDialogButton(ad.getButton(AlertDialog.BUTTON_NEUTRAL), p, p.brand, false);
        }
    }
    private static void styleDialogButton(Button b, Palette p, int color, boolean bold) {
        if (b == null) return;
        b.setTextColor(color);
        b.setAllCaps(false);
        b.setTypeface(Typeface.DEFAULT, bold ? Typeface.BOLD : Typeface.NORMAL);
    }
    private static void styleDialogView(View v, Palette p) {
        if (v == null) return;
        Context ctx = v.getContext();
        if (v instanceof EditText) {
            EditText et = (EditText) v;
            et.setTextColor(p.text);
            et.setHintTextColor(p.text2);
            et.setBackground(rounded(p.surface2, RADIUS_INPUT, ctx));
            int pad = dp(ctx, 14);
            et.setPadding(pad, dp(ctx, 10), pad, dp(ctx, 10));
        } else if (v instanceof ListView) {
            ListView lv = (ListView) v;
            lv.setDivider(new ColorDrawable(p.divider));
            lv.setDividerHeight(Math.max(1, dp(ctx, 1) / 2));
            lv.setSelector(rounded(p.brandSoft, 0, ctx));
            // 菜单项是 show 之后才挂上的，挂上时再上色
            lv.setOnHierarchyChangeListener(new ViewGroup.OnHierarchyChangeListener() {
                public void onChildViewAdded(View parent, View child) { styleDialogView(child, p); }
                public void onChildViewRemoved(View parent, View child) {}
            });
        } else if (v instanceof TextView && !(v instanceof Button)) {
            TextView tv = (TextView) v;
            tv.setTextColor(p.text);
            if (v.getId() == android.R.id.title) {
                tv.setTextSize(18);
                tv.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            } else if (v.getId() == android.R.id.message) {
                tv.setTextSize(15);
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) styleDialogView(g.getChildAt(i), p);
        }
    }

    // ---------- 动效 ----------
    /** 页面切换：新页渐隐入 + 轻微上移。 */
    public static void pageIn(View v) {
        if (!motionEnabled(v.getContext())) { v.setAlpha(1f); v.setTranslationY(0f); return; }
        v.setAlpha(0f);
        v.setTranslationY(dp(v.getContext(), 10));
        v.animate().alpha(1f).translationY(0f).setDuration(DUR_PAGE)
                .setInterpolator(new DecelerateInterpolator()).start();
    }

    /** 卡片入场：错峰位移渐显。index 越大延迟越久（封顶）。 */
    public static void cardIn(View v, int index) {
        if (!motionEnabled(v.getContext())) { v.setAlpha(1f); v.setTranslationY(0f); return; }
        v.setAlpha(0f);
        v.setTranslationY(dp(v.getContext(), 16));
        v.animate().alpha(1f).translationY(0f).setDuration(DUR_CARD)
                .setStartDelay(Math.min(index, 8) * 45L)
                .setInterpolator(new DecelerateInterpolator()).start();
    }

    /** 数字变化：从 0 滚动到目标值（概览计数）；减少动态/小数值直接落值。 */
    public static void countUp(TextView tv, long target) {
        if (!motionEnabled(tv.getContext()) || target <= 1) { tv.setText(String.valueOf(target)); return; }
        ValueAnimator a = ValueAnimator.ofInt(0, (int) Math.min(target, Integer.MAX_VALUE));
        a.setDuration(DUR_COUNT);
        a.setInterpolator(new DecelerateInterpolator());
        a.addUpdateListener(an -> tv.setText(String.valueOf(an.getAnimatedValue())));
        a.start();
    }

    /** 标签/小元素入场：轻微放大渐显。 */
    public static void popIn(View v) {
        if (!motionEnabled(v.getContext())) { v.setAlpha(1f); v.setScaleX(1f); v.setScaleY(1f); return; }
        v.setAlpha(0f); v.setScaleX(0.85f); v.setScaleY(0.85f);
        v.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(DUR_MICRO)
                .setInterpolator(new DecelerateInterpolator()).start();
    }

    /** 完成反馈：圆圈/图标弹一下。 */
    public static void completePop(View v, Runnable end) {
        if (!motionEnabled(v.getContext())) { if (end != null) end.run(); return; }
        v.animate().scaleX(1.35f).scaleY(1.35f).setDuration(DUR_MICRO * 3 / 4)
                .withEndAction(() -> v.animate().scaleX(1f).scaleY(1f)
                        .setDuration(DUR_MICRO * 3 / 4)
                        .withEndAction(end).start()).start();
    }

    /** 删除/完成滑出后执行 end（真正删数据/刷新在 end 里）。 */
    public static void slideOut(View v, int dir, Runnable end) {
        if (!motionEnabled(v.getContext())) { if (end != null) end.run(); return; }
        v.animate().translationX(dp(v.getContext(), 160) * dir).alpha(0.35f)
                .setDuration(DUR_EXIT).withEndAction(end).start();
    }

    /** 淡出后执行 end（撤销条/提示消失）。 */
    public static void fadeOut(View v, Runnable end) {
        if (!motionEnabled(v.getContext())) { v.setAlpha(0f); if (end != null) end.run(); return; }
        v.animate().alpha(0f).setDuration(DUR_MICRO).withEndAction(end).start();
    }
}
