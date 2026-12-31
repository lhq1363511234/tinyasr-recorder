package com.vinci.tinyrecorder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.Locale;

/**
 * 本地小模型整理管线单测（假生成器注入，桌面 JUnit 可跑）：
 * PromptBuilder 截断/录音日期基准、OutputParser 严格 JSON、
 * OutputValidator evidence 逐字校验与冲突/重复/过去/低置信标记。
 * 中文盲测集场景见 docs/LLM_BLIND_TEST.md，此处覆盖其可自动化部分。
 */
public class LlmOrganizerTest {

    private static long time(String s) throws Exception {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).parse(s).getTime();
    }

    /** 相对今天偏移 days 天的 "yyyy-MM-dd HH:mm"（防写死日期过期成过去时间）。 */
    private static String dayOffset(int days, String hhmm) {
        Calendar c = Calendar.getInstance();
        c.add(Calendar.DAY_OF_MONTH, days);
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(c.getTime())
                + " " + hhmm;
    }

    private static LlmOrganizer organizerReturning(final String json) {
        return new LlmOrganizer(new LlmOrganizer.TextGenerator() {
            @Override public String generate(String prompt, int maxTokens) { return json; }
            @Override public void cancel() {}
            @Override public String origin() { return "test/fake-model"; }
        });
    }

    // ---------- PromptBuilder ----------
    @Test public void promptUsesRecordingDateAndNoThink() throws Exception {
        PromptBuilder.Prompt p = PromptBuilder.build("录音 12-30 07:00",
                "明天上午九点去仓库盘点。", time("2026-12-30 07:00"));
        assertTrue(p.user.contains("录音日期：2026-12-30"));
        assertTrue(p.system.contains("/no_think"));
        assertTrue(p.user.contains("evidence 必须逐字抄转写原文的连续片段"));
        assertFalse(p.truncated);
        String chatMl = PromptBuilder.toChatMl(p);
        assertTrue(chatMl.contains("<|im_start|>assistant\n<think>\n\n</think>"));
    }

    @Test public void longBodyTruncatesHead4000Tail1500() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 6000; i++) sb.append('茶');
        sb.append("结尾标记句。");
        PromptBuilder.Prompt p = PromptBuilder.build("", sb.toString(),
                System.currentTimeMillis());
        assertTrue(p.truncated);
        assertTrue(p.user.contains("开头 4000 字和结尾 1500 字"));
        assertTrue(p.user.contains("中间已截断"));
        assertTrue(p.user.contains("结尾标记句"));
    }

    // ---------- 明确时间 + 无时间待办 ----------
    @Test public void explicitEventAndTodoPassValidation() throws Exception {
        String body = "明天上午九点在仓库盘点茶叶库存。记得给茶农打电话确认数量。";
        String json = "{\"title\":\"仓库盘点\",\"summary\":\"明天盘点茶叶库存，并给茶农打电话。\","
                + "\"key_points\":[\"盘点茶叶库存\"],\"tags\":[\"茶叶\",\"盘点\"],"
                + "\"events\":[{\"title\":\"仓库盘点\",\"start\":\"" + dayOffset(1, "09:00") + "\",\"end\":null,"
                + "\"location\":\"仓库\",\"note\":\"\",\"evidence\":\"明天上午九点在仓库盘点茶叶库存\","
                + "\"confidence\":0.92}],"
                + "\"todos\":[{\"title\":\"给茶农打电话确认数量\","
                + "\"evidence\":\"记得给茶农打电话确认数量\",\"confidence\":0.88}]}";
        OrganizeTypes.Result r = organizerReturning(json).analyzeStructured(
                "", body, System.currentTimeMillis(), Collections.emptyList());
        assertEquals("test/fake-model", r.origin);
        assertEquals(1, r.events.size());
        assertEquals(time(dayOffset(1, "09:00")), r.events.get(0).startAt);
        assertEquals("仓库", r.events.get(0).location);
        assertTrue(r.events.get(0).defaultChecked);
        assertEquals(1, r.todos.size());
        assertEquals(0, r.droppedEvents);
    }

    // ---------- evidence 不匹配整条丢弃 ----------
    @Test public void fabricatedEvidenceDropped() throws Exception {
        String body = "今天聊了聊茶叶行情，没有具体安排。";
        String json = "{\"title\":\"茶叶行情\",\"summary\":\"聊了茶叶行情。\","
                + "\"key_points\":[],\"tags\":[],"
                + "\"events\":[{\"title\":\"去机场接人\",\"start\":\"" + dayOffset(1, "10:00") + "\","
                + "\"evidence\":\"明天去机场接人\",\"confidence\":0.95}],"
                + "\"todos\":[{\"title\":\"买机票\",\"evidence\":\"记得买机票\",\"confidence\":0.9}]}";
        OrganizeTypes.Result r = organizerReturning(json).analyzeStructured(
                "", body, System.currentTimeMillis(), Collections.emptyList());
        assertEquals(0, r.events.size());
        assertEquals(0, r.todos.size());
        assertEquals(1, r.droppedEvents);
        assertEquals(1, r.droppedTodos);
    }

    // ---------- 日期不明降级待办、不进日历 ----------
    @Test public void unclearDateBecomesTodo() throws Exception {
        String body = "回头有空把样品寄给客户看看。";
        String json = "{\"title\":\"寄样品\",\"summary\":\"寄样品给客户。\",\"key_points\":[],"
                + "\"tags\":[],\"events\":[{\"title\":\"寄样品给客户\",\"start\":\"下周\","
                + "\"evidence\":\"回头有空把样品寄给客户看看\",\"confidence\":0.8}],\"todos\":[]}";
        OrganizeTypes.Result r = organizerReturning(json).analyzeStructured(
                "", body, System.currentTimeMillis(), Collections.emptyList());
        assertEquals(0, r.events.size());
        assertEquals(1, r.todos.size());
    }

    // ---------- 地点不在原文则清空 ----------
    @Test public void inventedLocationCleared() throws Exception {
        String body = "后天下午三点开会讨论预算。";
        String json = "{\"title\":\"预算会\",\"summary\":\"讨论预算。\",\"key_points\":[],\"tags\":[],"
                + "\"events\":[{\"title\":\"预算会\",\"start\":\"" + dayOffset(2, "15:00") + "\","
                + "\"location\":\"北京国贸\",\"evidence\":\"后天下午三点开会讨论预算\","
                + "\"confidence\":0.9}],\"todos\":[]}";
        OrganizeTypes.Result r = organizerReturning(json).analyzeStructured(
                "", body, System.currentTimeMillis(), Collections.emptyList());
        assertEquals(1, r.events.size());
        assertEquals("", r.events.get(0).location);
    }

    // ---------- 过去/冲突/重复/低置信标记 ----------
    @Test public void pastConflictDuplicateLowConfidenceFlags() throws Exception {
        String body = "昨天晚上八点已经开过会了。明天下午两点去见客户。"
                + "明天下午两点去见客户。周五上午十点可能去看茶园。";
        String json = "{\"title\":\"安排\",\"summary\":\"多项安排。\",\"key_points\":[],\"tags\":[],"
                + "\"events\":["
                + "{\"title\":\"开会\",\"start\":\"2026-12-29 20:00\","
                + "\"evidence\":\"昨天晚上八点已经开过会了\",\"confidence\":0.9},"
                + "{\"title\":\"见客户\",\"start\":\"2026-12-31 14:00\","
                + "\"evidence\":\"明天下午两点去见客户\",\"confidence\":0.9},"
                + "{\"title\":\"看茶园\",\"start\":\"2027-01-01 10:00\","
                + "\"evidence\":\"周五上午十点可能去看茶园\",\"confidence\":0.5}],"
                + "\"todos\":[]}";
        long now = time("2026-12-30 07:00");
        // 已有提醒：明天下午两点「见客户」（重复）——冲突/重复都应命中
        java.util.List<OutputValidator.ExistingReminder> existing = Arrays.asList(
                new OutputValidator.ExistingReminder("见客户", time("2026-12-31 14:00")));
        OutputParser.Parsed parsed = OutputParser.parse(json);
        OrganizeTypes.Result r = OutputValidator.validate(parsed, body, now, existing);
        assertEquals(3, r.events.size());
        assertTrue(r.events.get(0).past);
        assertFalse(r.events.get(0).defaultChecked);
        assertTrue(r.events.get(1).duplicate);
        assertFalse(r.events.get(1).defaultChecked);
        assertFalse(r.events.get(2).defaultChecked); // 低置信
    }

    @Test public void conflictWithin30MinutesFlagged() throws Exception {
        String body = "明天下午两点去见客户。";
        String json = "{\"title\":\"见客户\",\"summary\":\"见客户。\",\"key_points\":[],\"tags\":[],"
                + "\"events\":[{\"title\":\"见客户\",\"start\":\"2026-12-31 14:00\","
                + "\"evidence\":\"明天下午两点去见客户\",\"confidence\":0.9}],\"todos\":[]}";
        java.util.List<OutputValidator.ExistingReminder> existing = Arrays.asList(
                new OutputValidator.ExistingReminder("打电话", time("2026-12-31 14:20")));
        OrganizeTypes.Result r = OutputValidator.validate(
                OutputParser.parse(json), body, time("2026-12-30 07:00"), existing);
        assertTrue(r.events.get(0).conflict);
        assertFalse(r.events.get(0).duplicate);
    }

    // ---------- think 剥离与坏 JSON ----------
    @Test public void thinkBlockStripped() throws Exception {
        String raw = "<think>我先想想……</think>\n```json\n"
                + "{\"title\":\"标题\",\"summary\":\"摘要\",\"key_points\":[],\"tags\":[],"
                + "\"events\":[],\"todos\":[]}\n```";
        OutputParser.Parsed p = OutputParser.parse(raw);
        assertEquals("标题", p.title);
    }

    @Test public void badJsonThrowsForFallback() {
        try {
            OutputParser.parse("这不是 JSON");
            fail("应抛 BAD_JSON");
        } catch (OrganizeTypes.OrganizeException e) {
            assertEquals(OrganizeTypes.Failure.BAD_JSON, e.failure);
        }
        try {
            OutputParser.parse("{\"title\":123}");
            fail("字段类型错误应抛 BAD_JSON");
        } catch (OrganizeTypes.OrganizeException e) {
            assertEquals(OrganizeTypes.Failure.BAD_JSON, e.failure);
        }
    }

    // ---------- prompt 太长缩小重试 ----------
    @Test public void promptTooLongRetriesSmaller() throws Exception {
        final int[] calls = {0};
        LlmOrganizer org = new LlmOrganizer(new LlmOrganizer.TextGenerator() {
            @Override public String generate(String prompt, int maxTokens)
                    throws OrganizeTypes.OrganizeException {
                calls[0]++;
                if (calls[0] == 1)
                    throw new OrganizeTypes.OrganizeException(
                            OrganizeTypes.Failure.NATIVE_ERROR, "prompt too long: 5000 tokens");
                return "{\"title\":\"标题\",\"summary\":\"摘要\",\"key_points\":[],"
                        + "\"tags\":[],\"events\":[],\"todos\":[]}";
            }
            @Override public void cancel() {}
            @Override public String origin() { return "test/fake"; }
        });
        OrganizeTypes.Result r = org.analyzeStructured("", "正文",
                System.currentTimeMillis(), null);
        assertEquals(2, calls[0]);
        assertEquals("标题", r.title);
    }

    // ---------- 相对日期确定性校正（小模型把明天算成当天时） ----------
    @Test public void relativeDateCorrectedByJava() throws Exception {
        long created = time("2026-12-30 07:00");
        long wrong = time("2026-12-30 09:00");
        assertEquals(time("2026-12-31 09:00"), OutputValidator.correctRelativeDate(
                wrong, "明天上午九点在仓库盘点", created));
        assertEquals(time("2027-01-01 15:00"), OutputValidator.correctRelativeDate(
                time("2026-12-31 15:00"), "后天下午三点在茶厂", created));
        // 显式日期不校正
        assertEquals(wrong, OutputValidator.correctRelativeDate(
                wrong, "12月30日上午九点开会，明天再说", created));
        // 无相对词不校正
        assertEquals(wrong, OutputValidator.correctRelativeDate(
                wrong, "上午九点开会", created));
    }

    // ---------- 无时间线索的编造行程丢弃 ----------
    @Test public void inventedTimeEventDropped() throws Exception {
        String body = "今天天气不错，茶也好喝，心情很好。";
        String json = "{\"title\":\"天气\",\"summary\":\"天气不错。\",\"key_points\":[],"
                + "\"tags\":[],\"events\":[{\"title\":\"喝茶\",\"start\":\"" + dayOffset(0, "15:00") + "\","
                + "\"evidence\":\"茶也好喝\",\"confidence\":0.9}],\"todos\":[]}";
        OrganizeTypes.Result r = organizerReturning(json).analyzeStructured(
                "", body, System.currentTimeMillis(), Collections.emptyList());
        assertEquals(0, r.events.size());
        assertEquals(1, r.droppedEvents);
    }

    // ---------- 多事项 + 口语碎片 ----------
    @Test public void multiEventsFromOralFragments() throws Exception {
        String body = "嗯那个，明天九点，先去仓库，然后下午三点去茶厂，"
                + "晚上八点跟老王吃饭，就这样。";
        String json = "{\"title\":\"明日安排\",\"summary\":\"仓库、茶厂、晚饭。\","
                + "\"key_points\":[],\"tags\":[],\"events\":["
                + "{\"title\":\"去仓库\",\"start\":\"" + dayOffset(1, "09:00") + "\","
                + "\"evidence\":\"明天九点，先去仓库\",\"confidence\":0.85},"
                + "{\"title\":\"去茶厂\",\"start\":\"" + dayOffset(1, "15:00") + "\","
                + "\"evidence\":\"下午三点去茶厂\",\"confidence\":0.85},"
                + "{\"title\":\"跟老王吃饭\",\"start\":\"" + dayOffset(1, "20:00") + "\","
                + "\"evidence\":\"晚上八点跟老王吃饭\",\"confidence\":0.85}],\"todos\":[]}";
        OrganizeTypes.Result r = organizerReturning(json).analyzeStructured(
                "", body, System.currentTimeMillis(), Collections.emptyList());
        assertEquals(3, r.events.size());
        assertEquals(0, r.droppedEvents);
    }

    // ---------- 中文种子行程：证据标点差异/T 格式/字符串置信度都不能挡住提醒 ----------
    @Test public void chineseSeedEventSurvivesFormatDrift() throws Exception {
        String body = "明天下午三点提醒我给妈妈打电话，这是第一次测试整理记忆库。";
        String start = dayOffset(1, "15:00").replace(' ', 'T') + ":00";
        String json = "{\"title\":\"提醒给妈妈打电话\",\"summary\":\"明天下午三点给妈妈打电话。\","
                + "\"key_points\":[\"给妈妈打电话\"],\"tags\":[\"家庭\"],"
                + "\"events\":[{\"title\":\"给妈妈打电话\",\"start\":\"" + start + "\",\"end\":null,"
                + "\"location\":\"\",\"note\":\"\","
                + "\"evidence\":\"明天下午三点，提醒我给妈妈打电话。\",\"confidence\":\"high\"}],"
                + "\"todos\":[]}";
        OrganizeTypes.Result r = organizerReturning(json).analyzeStructured(
                "", body, System.currentTimeMillis(), Collections.emptyList());
        assertEquals(1, r.events.size());
        assertEquals(0, r.droppedEvents);
        assertEquals(time(dayOffset(1, "15:00")), r.events.get(0).startAt);
        assertTrue(r.events.get(0).defaultChecked);
    }

    // ---------- 证据翻译/改写仍丢弃（英文原文给中文证据） ----------
    @Test public void translatedEvidenceStillDropped() throws Exception {
        String body = "Remind me tomorrow at 3pm to call mom.";
        String json = "{\"title\":\"打电话\",\"summary\":\"给妈妈打电话。\","
                + "\"key_points\":[],\"tags\":[],"
                + "\"events\":[{\"title\":\"给妈妈打电话\",\"start\":\"" + dayOffset(1, "15:00") + "\","
                + "\"evidence\":\"明天下午三点提醒我给妈妈打电话\",\"confidence\":0.95}],\"todos\":[]}";
        OrganizeTypes.Result r = organizerReturning(json).analyzeStructured(
                "", body, System.currentTimeMillis(), Collections.emptyList());
        assertEquals(0, r.events.size());
        assertEquals(1, r.droppedEvents);
    }

    // ---------- 英文原文逐字证据 + 英文时间线索可通过 ----------
    @Test public void englishVerbatimEvidencePasses() throws Exception {
        String body = "Remind me tomorrow at 3pm to call mom.";
        String json = "{\"title\":\"Call mom\",\"summary\":\"Call mom tomorrow 3pm.\","
                + "\"key_points\":[],\"tags\":[],"
                + "\"events\":[{\"title\":\"Call mom\",\"start\":\"" + dayOffset(1, "15:00") + "\","
                + "\"evidence\":\"tomorrow at 3pm to call mom\",\"confidence\":0.9}],\"todos\":[]}";
        OrganizeTypes.Result r = organizerReturning(json).analyzeStructured(
                "", body, System.currentTimeMillis(), Collections.emptyList());
        assertEquals(1, r.events.size());
        assertTrue(r.events.get(0).defaultChecked);
    }
}
