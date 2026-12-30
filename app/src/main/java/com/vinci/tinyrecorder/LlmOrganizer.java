package com.vinci.tinyrecorder;

import java.util.List;

/**
 * 本地小模型整理引擎（定版方案 §三.C）：实现现有 OrganizerEngine 接口，
 * 内部走 PromptBuilder -> LlmEngine(llama.cpp) -> OutputParser -> OutputValidator。
 *
 * - Qwen3 是纯文本 LLM，只读 TinyASR 转写结果，不听音频、不做 ASR；
 * - 模型只产出候选，DB/提醒/文件操作全由 Java 确定性代码执行（OrganizeStore 等）；
 * - 任何失败抛 OrganizeException 并带 Failure 分类，调用方回退 LocalOrganizer
 *   并如实标注引擎来源，绝不冒充 LLM 结果；
 * - 4096 上下文装不下默认截断（头4000+尾1500）时缩小截断重试一次，再失败才回退。
 */
public final class LlmOrganizer implements LocalOrganizer.OrganizerEngine {

    /** 文本生成抽象：生产实现是 LlmEngine，单测可注入假实现。 */
    public interface TextGenerator {
        String generate(String chatMlPrompt, int maxTokens)
                throws OrganizeTypes.OrganizeException;
        void cancel();
        String origin();
    }

    /** LlmEngine 适配器。 */
    public static TextGenerator fromEngine(final LlmEngine engine) {
        return new TextGenerator() {
            @Override public String generate(String prompt, int maxTokens)
                    throws OrganizeTypes.OrganizeException {
                return engine.generate(prompt, maxTokens);
            }
            @Override public void cancel() { engine.cancel(); }
            @Override public String origin() { return engine.originLabel(); }
        };
    }

    public static final int MAX_TOKENS = 768;
    public static final long TIMEOUT_MS = 120_000;

    private final TextGenerator generator;

    public LlmOrganizer(TextGenerator generator) {
        this.generator = generator;
    }

    public void cancel() { generator.cancel(); }
    public String origin() { return generator.origin(); }

    @Override public String name() { return "本地小模型整理（" + generator.origin() + "）"; }
    @Override public boolean isLocal() { return true; }

    /** OrganizerEngine 兼容入口（无录音日期/已有提醒信息时用当前时刻）。 */
    @Override
    public LocalOrganizer.Result analyze(String title, String body) {
        try {
            OrganizeTypes.Result r = analyzeStructured(
                    title, body, System.currentTimeMillis(), null);
            LocalOrganizer.Result out = new LocalOrganizer.Result();
            out.summary = r.summary;
            out.keypoints.addAll(r.keyPoints);
            for (OrganizeTypes.Todo t : r.todos) out.todos.add(t.title);
            out.tags.addAll(r.tags);
            return out;
        } catch (OrganizeTypes.OrganizeException e) {
            // 接口无异常通道：回退规则引擎（调用方若需区分来源应走 analyzeStructured）
            return LocalOrganizer.analyze(title, body);
        }
    }

    /**
     * 结构化整理主入口。须在串行队列线程调用（与 ASR 互斥）。
     * @param createdAtMs 录音创建时刻，相对时间换算基准
     * @param existing    已有未完成提醒（冲突/重复检测），可空
     */
    public OrganizeTypes.Result analyzeStructured(
            String title, String body, long createdAtMs,
            List<OutputValidator.ExistingReminder> existing)
            throws OrganizeTypes.OrganizeException {
        String text = body == null ? "" : body;
        PromptBuilder.Prompt prompt = PromptBuilder.build(title, text, createdAtMs);
        String raw;
        try {
            raw = generator.generate(PromptBuilder.toChatMl(prompt), MAX_TOKENS);
        } catch (OrganizeTypes.OrganizeException e) {
            if (e.failure == OrganizeTypes.Failure.NATIVE_ERROR
                    && e.getMessage() != null && e.getMessage().contains("prompt too long")) {
                // 上下文装不下：缩小截断（头2500+尾800）重试一次
                PromptBuilder.Prompt smaller = PromptBuilder.build(
                        title, text, createdAtMs, 2500, 800);
                raw = generator.generate(PromptBuilder.toChatMl(smaller), MAX_TOKENS);
            } else {
                throw e;
            }
        }
        OutputParser.Parsed parsed;
        try {
            parsed = OutputParser.parse(raw);
        } catch (OrganizeTypes.OrganizeException badJson) {
            // 坏 JSON 带提醒重试一次（贪心同提示词结果相同，必须改提示词）
            PromptBuilder.Prompt retry = new PromptBuilder.Prompt(prompt.system,
                    prompt.user + "\n注意：上次输出不是合法 JSON。这次只输出一个完整合法的 JSON 对象，"
                            + "不要截断，不要多余文字。",
                    prompt.truncated);
            String raw2 = generator.generate(PromptBuilder.toChatMl(retry), MAX_TOKENS);
            parsed = OutputParser.parse(raw2);
        }
        OrganizeTypes.Result result = OutputValidator.validate(
                parsed, text, System.currentTimeMillis(), createdAtMs, existing);
        result.origin = generator.origin();
        return result;
    }

    /** LocalOrganizer 结果转结构化形态（回退路径统一展示；origin 如实标注 local-rules）。 */
    public static OrganizeTypes.Result fromLocal(LocalOrganizer.Result local, String body) {
        OrganizeTypes.Result r = new OrganizeTypes.Result();
        r.origin = "local-rules";
        if (local == null) return r;
        r.summary = local.summary;
        r.keyPoints.addAll(local.keypoints);
        r.tags.addAll(local.tags);
        String text = body == null ? "" : body;
        for (String todo : local.todos) {
            OrganizeTypes.Todo t = new OrganizeTypes.Todo();
            t.title = todo;
            // 规则待办多为原文句清理版：能在原文逐字命中的才带 evidence 入候选
            t.evidence = text.contains(todo) ? todo : "";
            t.confidence = 0.6;
            r.todos.add(t);
        }
        return r;
    }
}
