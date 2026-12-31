package com.vinci.tinyrecorder;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Qwen3 整理提示词构建（纯 Java，可桌面单测）。
 *
 * 约定（定版方案 §三.C）：
 * - 一次调用返回 title/summary/key_points/tags/events/todos 严格 JSON；
 * - 长文本保留开头 4000 字 + 结尾 1500 字，并在提示词中明确说明已截断；
 * - 相对时间（明天/下周三等）按录音创建日期换算，不按执行日期；
 * - 每条事项必须带 evidence，且是转写原文逐字连续片段；
 * - 不编造日期/时间/地点/人物/结束时间；无明确时间进 todos；
 * - 关闭思考：system 末尾 /no_think（Qwen3 模板开关），解析端再剥离 think 兜底。
 *
 * 注意：evidence 必须能在完整原文中逐字命中；截断时模型只能引用可见部分，
 * 校验以完整原文为准，引用截断区外文字会被丢弃——这是有意的安全取舍。
 */
public final class PromptBuilder {
    private PromptBuilder() {}

    public static final int HEAD_CHARS = 4000;
    public static final int TAIL_CHARS = 1500;

    public static final class Prompt {
        public final String system;
        public final String user;
        public final boolean truncated;
        Prompt(String system, String user, boolean truncated) {
            this.system = system; this.user = user; this.truncated = truncated;
        }
    }

    /** 截断结果：text 为送入模型的文本，truncated 表示发生了截断。 */
    static final class Truncated {
        final String text; final boolean truncated;
        Truncated(String text, boolean truncated) { this.text = text; this.truncated = truncated; }
    }

    static Truncated truncate(String body) {
        return truncate(body, HEAD_CHARS, TAIL_CHARS);
    }

    static Truncated truncate(String body, int headChars, int tailChars) {
        String text = body == null ? "" : body;
        if (text.length() <= headChars + tailChars) return new Truncated(text, false);
        String head = text.substring(0, headChars);
        String tail = text.substring(text.length() - tailChars);
        return new Truncated(head + "\n……（中间部分已截断，以下是结尾部分）……\n" + tail, true);
    }

    /**
     * @param title        现有标题（可空）
     * @param body         转写原文（只读源）
     * @param createdAtMs  录音创建时刻（相对时间换算基准）
     */
    public static Prompt build(String title, String body, long createdAtMs) {
        return build(title, body, createdAtMs, HEAD_CHARS, TAIL_CHARS);
    }

    /** head/tail 可调：仅当 4096 上下文装不下默认截断时由 LlmOrganizer 缩小重试。 */
    public static Prompt build(String title, String body, long createdAtMs,
                               int headChars, int tailChars) {
        Truncated t = truncate(body, headChars, tailChars);
        String recDate = new SimpleDateFormat("yyyy-MM-dd HH:mm E", Locale.CHINA)
                .format(new Date(createdAtMs));
        // 示例日期按录音日期算「后天」，帮小模型学相对时间换算（示例内容与正文无关，
        // 抄示例的 evidence 会被校验丢弃，不会污染结果）
        java.util.Calendar ex = java.util.Calendar.getInstance();
        ex.setTimeInMillis(createdAtMs);
        ex.add(java.util.Calendar.DAY_OF_MONTH, 2);
        ex.set(java.util.Calendar.HOUR_OF_DAY, 15);
        ex.set(java.util.Calendar.MINUTE, 0);
        String exDate = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
                .format(ex.getTime());
        // 0.6B 小模型对长规则跟随差：短规则 + 一例示范（主机实测后定版）
        String system = "你是离线录音整理助手，只根据转写原文工作。"
                + "只输出一个 JSON 对象，不要解释，不要代码块。/no_think";
        StringBuilder user = new StringBuilder();
        user.append("录音日期：").append(recDate)
            .append("。相对时间（明天/后天/下周三等）按录音日期换算。\n")
            .append("把转写整理成 JSON，字段照例子：title（16字内）、summary（一句话）、")
            .append("key_points（字符串数组，最多6条）、tags（最多6个）、")
            .append("events（有明确时间的事项）、todos（没明确时间的待办）。\n")
            .append("规则：evidence 必须逐字抄转写原文的连续片段，一个字不能改、不能翻译、")
            .append("不能概括、不能自己加标点，原文是中文就抄中文、是英文就抄英文；")
            .append("抄不准的事项宁可不抽，证据对不上会被程序整条丢弃。")
            .append("start/end 格式固定 yyyy-MM-dd HH:mm（空格分隔，不要用 T）；")
            .append("confidence 必须是 0 到 1 的数字，不要写 high/low 字符串。")
            .append("地点原文没说就填\"\"；")
            .append("结束时间没说就填 null；只给日期没给钟点时 start 填 09:00 且 confidence 小于 0.7；")
            .append("闲聊感想不要抽成事项；不要编造原文没有的事实。\n")
            .append("例子转写：后天下午三点在茶厂看新茶，晚上七点跟老王吃饭。记得买包装袋。\n")
            .append("例子输出：{\"title\":\"茶厂看新茶\",\"summary\":\"后天去茶厂看新茶，晚上跟老王吃饭，并买包装袋。\",")
            .append("\"key_points\":[\"茶厂看新茶\",\"跟老王吃饭\"],\"tags\":[\"茶叶\"],")
            .append("\"events\":[{\"title\":\"茶厂看新茶\",\"start\":\"").append(exDate)
            .append("\",\"end\":null,\"location\":\"茶厂\",\"note\":\"\",")
            .append("\"evidence\":\"后天下午三点在茶厂看新茶\",\"confidence\":0.9},")
            .append("{\"title\":\"跟老王吃饭\",\"start\":\"").append(exDate.substring(0, 11))
            .append("19:00\",\"end\":null,\"location\":\"\",\"note\":\"\",")
            .append("\"evidence\":\"晚上七点跟老王吃饭\",\"confidence\":0.9}],")
            .append("\"todos\":[{\"title\":\"买包装袋\",\"evidence\":\"记得买包装袋\",")
            .append("\"confidence\":0.9}]}\n");
        if (t.truncated)
            user.append("注意：转写较长，只保留开头 ").append(headChars)
                .append(" 字和结尾 ").append(tailChars)
                .append(" 字，中间已截断，evidence 只能抄下面可见文字。\n");
        user.append("现在整理这条转写：\n").append(t.text);
        return new Prompt(system, user.toString(), t.truncated);
    }

    /**
     * Qwen3 ChatML 拼装（与模型内置模板一致）。
     * assistant 后预填空 think 块 = 官方模板 enable_thinking=false 的形态，
     * 与 system 末尾 /no_think 双保险关闭思考输出；解析端仍剥离 think 兜底。
     */
    public static String toChatMl(Prompt p) {
        return "<|im_start|>system\n" + p.system + "<|im_end|>\n"
                + "<|im_start|>user\n" + p.user + "<|im_end|>\n"
                + "<|im_start|>assistant\n<think>\n\n</think>\n\n";
    }
}
