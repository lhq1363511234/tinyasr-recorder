package com.vinci.tinyrecorder;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 模型输出解析（纯 Java + org.json，可桌面单测）。
 *
 * 严格 JSON：先剥离 think 内容与 Markdown 代码块围栏，再取首个 { 到末个 } 解析；
 * 顶层字段类型非法直接抛 BAD_JSON（触发回退 LocalOrganizer）；
 * 单条 event/todo 字段非法只丢弃该条并计数，不拖垮整次整理。
 * 时间/evidence 的语义校验在 OutputValidator，这里只做结构解析。
 */
public final class OutputParser {
    private OutputParser() {}

    /** 解析中间态：start/end 保留原始字符串，严格解析在校验阶段。 */
    public static final class RawEvent {
        public String title = "", start = "", end = "", location = "", note = "", evidence = "";
        public double confidence = 0;
    }

    public static final class Parsed {
        public String title = "", summary = "";
        public final List<String> keyPoints = new ArrayList<>();
        public final List<String> tags = new ArrayList<>();
        public final List<RawEvent> events = new ArrayList<>();
        public final List<OrganizeTypes.Todo> todos = new ArrayList<>();
        public int droppedEvents, droppedTodos;
    }

    /** 剥离 <think>…</think>（含未闭合的尾部 think）与代码块围栏。 */
    static String stripThink(String raw) {
        if (raw == null) return "";
        String s = raw;
        int open;
        while ((open = s.indexOf("<think>")) >= 0) {
            int close = s.indexOf("</think>", open);
            if (close < 0) { s = s.substring(0, open); break; }
            s = s.substring(0, open) + s.substring(close + "</think>".length());
        }
        s = s.replace("```json", " ").replace("```JSON", " ").replace("```", " ");
        return s.trim();
    }

    public static Parsed parse(String raw) throws OrganizeTypes.OrganizeException {
        String s = stripThink(raw);
        int first = s.indexOf('{'), last = s.lastIndexOf('}');
        if (first < 0 || last <= first)
            throw new OrganizeTypes.OrganizeException(
                    OrganizeTypes.Failure.BAD_JSON, "模型输出不是 JSON 对象");
        JSONObject o;
        try {
            o = new JSONObject(s.substring(first, last + 1));
        } catch (JSONException e) {
            throw new OrganizeTypes.OrganizeException(
                    OrganizeTypes.Failure.BAD_JSON, "JSON 解析失败: " + e.getMessage());
        }
        Parsed p = new Parsed();
        p.title = optStringStrict(o, "title");
        p.summary = optStringStrict(o, "summary");
        p.keyPoints.addAll(optStringArray(o, "key_points", 6));
        p.tags.addAll(optStringArray(o, "tags", 6));

        JSONArray events = optArrayStrict(o, "events");
        if (events != null) {
            for (int i = 0; i < events.length(); i++) {
                JSONObject e = events.optJSONObject(i);
                if (e == null) { p.droppedEvents++; continue; }
                RawEvent r = new RawEvent();
                r.title = optStringLoose(e, "title");
                r.start = optStringLoose(e, "start");
                r.end = optStringLoose(e, "end");
                r.location = optStringLoose(e, "location");
                r.note = optStringLoose(e, "note");
                r.evidence = optStringLoose(e, "evidence");
                r.confidence = optConfidence(e);
                if (r.title.isEmpty()) { p.droppedEvents++; continue; }
                p.events.add(r);
            }
        }
        JSONArray todos = optArrayStrict(o, "todos");
        if (todos != null) {
            for (int i = 0; i < todos.length(); i++) {
                JSONObject e = todos.optJSONObject(i);
                if (e == null) { p.droppedTodos++; continue; }
                OrganizeTypes.Todo t = new OrganizeTypes.Todo();
                t.title = optStringLoose(e, "title");
                t.evidence = optStringLoose(e, "evidence");
                t.confidence = optConfidence(e);
                if (t.title.isEmpty()) { p.droppedTodos++; continue; }
                p.todos.add(t);
            }
        }
        if (p.title.isEmpty() && p.summary.isEmpty() && p.keyPoints.isEmpty()
                && p.events.isEmpty() && p.todos.isEmpty())
            throw new OrganizeTypes.OrganizeException(
                    OrganizeTypes.Failure.BAD_JSON, "模型输出为空结果");
        return p;
    }

    /** 顶层字符串字段：缺失/null 给空串，类型错误抛 BAD_JSON。 */
    private static String optStringStrict(JSONObject o, String key)
            throws OrganizeTypes.OrganizeException {
        if (!o.has(key) || o.isNull(key)) return "";
        Object v = o.opt(key);
        if (!(v instanceof String))
            throw new OrganizeTypes.OrganizeException(
                    OrganizeTypes.Failure.BAD_JSON, "字段 " + key + " 不是字符串");
        return ((String) v).trim();
    }

    private static JSONArray optArrayStrict(JSONObject o, String key)
            throws OrganizeTypes.OrganizeException {
        if (!o.has(key) || o.isNull(key)) return null;
        JSONArray a = o.optJSONArray(key);
        if (a == null)
            throw new OrganizeTypes.OrganizeException(
                    OrganizeTypes.Failure.BAD_JSON, "字段 " + key + " 不是数组");
        return a;
    }

    private static List<String> optStringArray(JSONObject o, String key, int max)
            throws OrganizeTypes.OrganizeException {
        List<String> out = new ArrayList<>();
        JSONArray a = optArrayStrict(o, key);
        if (a == null) return out;
        for (int i = 0; i < a.length() && out.size() < max; i++) {
            Object v = a.opt(i);
            if (v instanceof String) {
                String s = ((String) v).trim();
                if (!s.isEmpty() && !out.contains(s)) out.add(s);
            }
        }
        return out;
    }

    /** 事项内字符串字段：宽容处理，null/缺失/非字符串一律空串（校验阶段再决定去留）。 */
    private static String optStringLoose(JSONObject o, String key) {
        if (!o.has(key) || o.isNull(key)) return "";
        Object v = o.opt(key);
        return v instanceof String ? ((String) v).trim() : "";
    }

    /**
     * confidence 容忍云端格式漂移：数字照用；数字字符串解析；
     * "high"/"medium"/"low" 映射 0.9/0.6/0.3（否则变 0 会让行程默认不勾选、设不了提醒）。
     */
    private static double optConfidence(JSONObject o) {
        Object v = o.opt("confidence");
        double c;
        if (v instanceof Number) {
            c = ((Number) v).doubleValue();
        } else if (v instanceof String) {
            String s = ((String) v).trim().toLowerCase(java.util.Locale.US);
            if (s.equals("high") || s.equals("高")) c = 0.9;
            else if (s.equals("medium") || s.equals("mid") || s.equals("中")) c = 0.6;
            else if (s.equals("low") || s.equals("低")) c = 0.3;
            else {
                try { c = Double.parseDouble(s); }
                catch (NumberFormatException e) { return 0; }
            }
        } else {
            return 0;
        }
        if (Double.isNaN(c) || c < 0) return 0;
        return Math.min(c, 1.0);
    }
}
