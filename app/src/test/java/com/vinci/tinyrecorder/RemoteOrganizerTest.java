package com.vinci.tinyrecorder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONObject;
import org.junit.Test;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Collections;
import java.util.Locale;

/**
 * cir 整理大脑远程引擎单测（假 Transport 注入，不联网）：
 * 地址归一化、请求体（贪心/关思考）、响应解析、证据校验复用、
 * 坏 JSON 重试、未配置/鉴权失败分类、引擎标注。
 */
public class RemoteOrganizerTest {

    private static long time(String s) throws Exception {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).parse(s).getTime();
    }

    private static String dayOffset(int days, String hhmm) {
        Calendar c = Calendar.getInstance();
        c.add(Calendar.DAY_OF_MONTH, days);
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(c.getTime())
                + " " + hhmm;
    }

    private static RemoteOrganizer.Config cfg() {
        return new RemoteOrganizer.Config(true,
                "https://llm.opctoai.xyz/", "test-token", "huihui-qwen3-14b");
    }

    private static String chatResp(String content) throws Exception {
        JSONObject msg = new JSONObject().put("role", "assistant").put("content", content);
        JSONObject choice = new JSONObject().put("message", msg);
        return new JSONObject().put("choices",
                new org.json.JSONArray().put(choice)).toString();
    }

    private static final class FakeTransport implements RemoteOrganizer.Transport {
        String[] responses;
        int calls;
        String lastUrl, lastToken, lastBody;
        OrganizeTypes.OrganizeException toThrow;
        FakeTransport(String... responses) { this.responses = responses; }
        @Override public String post(String url, String token, String body, int timeout)
                throws OrganizeTypes.OrganizeException {
            lastUrl = url; lastToken = token; lastBody = body;
            if (toThrow != null) throw toThrow;
            return responses[Math.min(calls++, responses.length - 1)];
        }
        @Override public String get(String url, String token, int timeout)
                throws OrganizeTypes.OrganizeException {
            lastUrl = url; lastToken = token;
            if (toThrow != null) throw toThrow;
            return responses[Math.min(calls++, responses.length - 1)];
        }
        @Override public void cancel() {}
    }

    @Test public void normalizeBaseUrl() {
        assertEquals("https://llm.opctoai.xyz",
                RemoteOrganizer.normalizeBaseUrl("https://llm.opctoai.xyz/"));
        assertEquals("https://llm.opctoai.xyz",
                RemoteOrganizer.normalizeBaseUrl("https://llm.opctoai.xyz/v1"));
        assertEquals("https://llm.opctoai.xyz",
                RemoteOrganizer.normalizeBaseUrl(" https://llm.opctoai.xyz/v1/ "));
        assertEquals("", RemoteOrganizer.normalizeBaseUrl("llm.opctoai.xyz"));
        assertEquals("", RemoteOrganizer.normalizeBaseUrl(""));
        assertEquals("", RemoteOrganizer.normalizeBaseUrl(null));
    }

    @Test public void configActiveNeedsEnabledAndToken() {
        assertTrue(cfg().active());
        assertFalse(new RemoteOrganizer.Config(false,
                "https://llm.opctoai.xyz", "t", "m").active());
        assertFalse(new RemoteOrganizer.Config(true,
                "https://llm.opctoai.xyz", " ", "m").active());
        assertEquals(RemoteOrganizer.DEFAULT_MODEL,
                new RemoteOrganizer.Config(true, "https://x", "t", "").model);
    }

    @Test public void payloadIsGreedyNoThink() throws Exception {
        PromptBuilder.Prompt p = PromptBuilder.build("", "明天九点开会。",
                time("2026-12-30 07:00"), 6000, 2000);
        JSONObject o = new JSONObject(RemoteOrganizer.buildChatPayload("m1", p));
        assertEquals("m1", o.getString("model"));
        assertEquals(0.0, o.getDouble("temperature"), 0.001);
        assertFalse(o.getJSONObject("chat_template_kwargs").getBoolean("enable_thinking"));
        assertEquals(2, o.getJSONArray("messages").length());
    }

    @Test public void structuredResultWithEvidenceValidation() throws Exception {
        String body = "明天上午九点在仓库盘点茶叶。记得买包装袋。";
        String json = "<think>\n\n</think>{\"title\":\"仓库盘点\",\"summary\":\"明天盘点茶叶并买包装袋。\","
                + "\"key_points\":[\"盘点茶叶\"],\"tags\":[\"茶叶\"],"
                + "\"events\":[{\"title\":\"仓库盘点\",\"start\":\"" + dayOffset(1, "09:00") + "\",\"end\":null,"
                + "\"location\":\"仓库\",\"note\":\"\",\"evidence\":\"明天上午九点在仓库盘点茶叶\","
                + "\"confidence\":0.92},"
                + "{\"title\":\"编造事项\",\"start\":\"" + dayOffset(1, "20:00") + "\",\"end\":null,"
                + "\"location\":\"\",\"note\":\"\",\"evidence\":\"晚上去机场接人\",\"confidence\":0.9}],"
                + "\"todos\":[{\"title\":\"买包装袋\",\"evidence\":\"记得买包装袋\",\"confidence\":0.88}]}";
        FakeTransport fake = new FakeTransport(chatResp(json));
        RemoteOrganizer org = new RemoteOrganizer(cfg(), fake);
        OrganizeTypes.Result r = org.analyzeStructured(
                "", body, System.currentTimeMillis(), Collections.emptyList());
        assertEquals("https://llm.opctoai.xyz/v1/chat/completions", fake.lastUrl);
        assertEquals("test-token", fake.lastToken);
        assertEquals("cir-llm:huihui-qwen3-14b", r.origin);
        assertEquals(1, r.events.size());
        assertEquals(1, r.droppedEvents); // 编造证据被丢弃
        assertEquals(1, r.todos.size());
        assertFalse(org.isLocal());
        assertTrue(org.name().contains("整理大脑"));
    }

    @Test public void badJsonRetriesOnce() throws Exception {
        String good = "{\"title\":\"标题\",\"summary\":\"摘要\",\"key_points\":[],\"tags\":[],"
                + "\"events\":[],\"todos\":[]}";
        FakeTransport fake = new FakeTransport(chatResp("这不是JSON"), chatResp(good));
        OrganizeTypes.Result r = new RemoteOrganizer(cfg(), fake).analyzeStructured(
                "", "随便聊聊。", time("2026-12-30 07:00"), Collections.emptyList());
        assertEquals(2, fake.calls);
        assertEquals("标题", r.title);
        assertTrue(fake.lastBody.contains("上次输出不是合法 JSON"));
    }

    @Test public void notConfiguredThrows() throws Exception {
        RemoteOrganizer org = new RemoteOrganizer(
                new RemoteOrganizer.Config(true, "https://llm.opctoai.xyz", "", "m"),
                new FakeTransport("{}"));
        try {
            org.analyzeStructured("", "正文", System.currentTimeMillis(),
                    Collections.emptyList());
            fail("应抛 REMOTE_NOT_CONFIGURED");
        } catch (OrganizeTypes.OrganizeException e) {
            assertEquals(OrganizeTypes.Failure.REMOTE_NOT_CONFIGURED, e.failure);
        }
    }

    @Test public void authFailurePropagates() throws Exception {
        FakeTransport fake = new FakeTransport("{}");
        fake.toThrow = new OrganizeTypes.OrganizeException(
                OrganizeTypes.Failure.REMOTE_AUTH, "令牌被拒绝（HTTP 401）");
        try {
            new RemoteOrganizer(cfg(), fake).analyzeStructured(
                    "", "正文", System.currentTimeMillis(), Collections.emptyList());
            fail("应抛 REMOTE_AUTH");
        } catch (OrganizeTypes.OrganizeException e) {
            assertEquals(OrganizeTypes.Failure.REMOTE_AUTH, e.failure);
        }
    }

    @Test public void testConnectionParsesModels() throws Exception {
        FakeTransport fake = new FakeTransport(
                "{\"data\":[{\"id\":\"huihui-qwen3-14b\"}]}");
        String models = new RemoteOrganizer(cfg(), fake).testConnection();
        assertEquals("huihui-qwen3-14b", models);
        assertEquals("https://llm.opctoai.xyz/v1/models", fake.lastUrl);
    }

    @Test public void extractContentRejectsEmpty() {
        try {
            RemoteOrganizer.extractContent("{\"choices\":[]}");
            fail("应抛 REMOTE_ERROR");
        } catch (OrganizeTypes.OrganizeException e) {
            assertEquals(OrganizeTypes.Failure.REMOTE_ERROR, e.failure);
        }
    }

    @Test public void engineLabelsHonest() {
        assertTrue(RemoteOrganizer.engineLabel("cir-llm:huihui-qwen3-14b")
                .contains("整理大脑"));
        assertEquals("本地规则整理", RemoteOrganizer.engineLabel("local-rules"));
        assertEquals("手动编辑", RemoteOrganizer.engineLabel("manual"));
    }
}
