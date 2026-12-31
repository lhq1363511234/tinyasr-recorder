package com.vinci.tinyrecorder;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 模型输出语义校验（纯 Java，可桌面单测）——数据边界的执行者（定版方案 §二/§三.C）：
 *
 * - evidence 必须是转写原文逐字连续片段，不匹配整条丢弃（匹配率目标 100%）；
 * - start/end 严格按 yyyy-MM-dd HH:mm 解析，解析不了的 event 降级为 todo（不猜时间、不进日历）；
 * - location 不在原文中出现则清空（无证据地点不进确认列表）；
 * - 过去事项标记且默认不勾选；与已有提醒 ±30 分钟冲突标黄（conflict）；
 *   与已有提醒或本批候选同名同刻判重复，默认不勾选；confidence &lt; 0.75 默认不勾选；
 * - end 不晚于 start 或跨度异常则丢弃 end（不编造结束时间）。
 */
public final class OutputValidator {
    private OutputValidator() {}

    public static final double MIN_CONFIDENCE_CHECKED = 0.75;
    public static final long CONFLICT_WINDOW_MS = 30L * 60 * 1000;

    /** 已有提醒的最小信息（冲突/重复检测用），由调用方查库填充。 */
    public static final class ExistingReminder {
        public final String title;
        public final long triggerAt;
        public ExistingReminder(String title, long triggerAt) {
            this.title = title == null ? "" : title;
            this.triggerAt = triggerAt;
        }
    }

    /**
     * @param parsed   OutputParser 结果
     * @param original 转写原文全文（evidence 逐字校验基准，不是截断文本）
     * @param nowMs    当前时刻（过去事项判定）
     * @param existing 已有未完成提醒（可空）
     */
    public static OrganizeTypes.Result validate(OutputParser.Parsed parsed, String original,
                                                long nowMs, List<ExistingReminder> existing) {
        return validate(parsed, original, nowMs, nowMs, existing);
    }

    /**
     * @param createdAtMs 录音创建时刻（相对日期校正基准）
     */
    public static OrganizeTypes.Result validate(OutputParser.Parsed parsed, String original,
                                                long nowMs, long createdAtMs,
                                                List<ExistingReminder> existing) {
        OrganizeTypes.Result r = new OrganizeTypes.Result();
        r.title = clip(parsed.title, 24);
        r.summary = parsed.summary;
        r.keyPoints.addAll(parsed.keyPoints);
        for (String tag : parsed.tags) {
            String t = clip(tag.replaceAll("\\s+", ""), 12);
            if (!t.isEmpty() && !r.tags.contains(t)) r.tags.add(t);
        }
        r.droppedEvents = parsed.droppedEvents;
        r.droppedTodos = parsed.droppedTodos;
        String body = original == null ? "" : original;

        Set<String> seenEventKeys = new HashSet<>();
        for (OutputParser.RawEvent raw : parsed.events) {
            if (!evidenceOk(raw.evidence, body)) { r.droppedEvents++; continue; }
            long start = parseTime(raw.start);
            // 时间必须有证据：evidence 无任何时间线索的 event 是模型编造时间，整条丢弃
            //（主机实测 0.6B 会给闲聊安上示例时间；无时间事项应走 todos）
            if (start > 0 && !hasTimeCue(raw.evidence)) { r.droppedEvents++; continue; }
            if (start > 0) start = correctRelativeDate(start, raw.evidence, createdAtMs);
            if (start <= 0) {
                // 日期不明：不猜、不进日历，降级为待办保留显式事项
                OrganizeTypes.Todo t = new OrganizeTypes.Todo();
                t.title = raw.title; t.evidence = raw.evidence; t.confidence = raw.confidence;
                addTodo(r, t);
                continue;
            }
            OrganizeTypes.Event e = new OrganizeTypes.Event();
            e.title = raw.title;
            e.startAt = start;
            long end = parseTime(raw.end);
            e.endAt = (end > start && end - start <= 7L * 24 * 3600 * 1000) ? end : -1;
            e.location = (!raw.location.isEmpty() && body.contains(raw.location))
                    ? raw.location : "";
            e.note = raw.note;
            e.evidence = raw.evidence;
            e.confidence = raw.confidence;
            e.past = start < nowMs;
            // 冲突/重复：与已有提醒及本批已收候选比对
            String key = normTitle(e.title) + "@" + (start / 60000);
            if (!seenEventKeys.add(key)) e.duplicate = true;
            if (existing != null) {
                for (ExistingReminder ex : existing) {
                    long diff = Math.abs(ex.triggerAt - start);
                    if (diff <= CONFLICT_WINDOW_MS) {
                        if (diff < 60000 && normTitle(ex.title).equals(normTitle(e.title)))
                            e.duplicate = true;
                        else
                            e.conflict = true;
                    }
                }
            }
            e.defaultChecked = !e.past && !e.duplicate
                    && e.confidence >= MIN_CONFIDENCE_CHECKED;
            r.events.add(e);
        }
        for (OrganizeTypes.Todo t : parsed.todos) {
            if (!evidenceOk(t.evidence, body)) { r.droppedTodos++; continue; }
            addTodo(r, t);
        }
        return r;
    }

    private static void addTodo(OrganizeTypes.Result r, OrganizeTypes.Todo t) {
        for (OrganizeTypes.Todo old : r.todos)
            if (normTitle(old.title).equals(normTitle(t.title))) return; // 同名待办去重
        r.todos.add(t);
    }

    /**
     * evidence 逐字命中：至少 4 字（防「嗯那个」式无信息证据）、且为原文连续子串。
     * 只容忍格式差异——空白/标点/引号不计（模型常自加句号或改全半角），
     * 字本身必须逐字同序出现；翻译、概括、同义改写仍不通过，整条丢弃。
     */
    static boolean evidenceOk(String evidence, String body) {
        if (evidence == null || body == null) return false;
        String ev = normalizeEvidence(evidence);
        return ev.length() >= 4 && normalizeEvidence(body).contains(ev);
    }

    /** 去掉空白与标点引号，只留字本身做逐字比对。 */
    static String normalizeEvidence(String s) {
        return s.replaceAll("[\\s，。；：、,.!?！？;:'\"“”‘’「」『』（）()【】\\[\\]…—\\-·]+", "");
    }

    /**
     * 解析 yyyy-MM-dd HH:mm（本地时区）；容忍云端模型格式漂移：
     * T 分隔（2027-01-02T15:00）、带秒、斜杠日期。非法/越界返回 -1，不猜日期本身。
     */
    static long parseTime(String s) {
        if (s == null) return -1;
        String v = s.trim().replace('T', ' ').replace('/', '-');
        if (v.endsWith("Z") || v.endsWith("z")) v = v.substring(0, v.length() - 1).trim();
        if (v.isEmpty() || "null".equalsIgnoreCase(v)) return -1;
        SimpleDateFormat f = new SimpleDateFormat(
                v.length() > 16 ? "yyyy-MM-dd HH:mm:ss" : "yyyy-MM-dd HH:mm", Locale.US);
        f.setLenient(false);
        try {
            long t = f.parse(v).getTime();
            Calendar c = Calendar.getInstance();
            c.setTimeInMillis(t);
            int year = c.get(Calendar.YEAR);
            return (year >= 2020 && year <= 2100) ? t : -1;
        } catch (ParseException e) {
            return -1;
        }
    }

    /**
     * 相对日期确定性校正（Java 负责时间解析）：小模型常把「明天」算成录音当天。
     * evidence 含明确相对日词（今天/今晚/明天/后天/昨天/前天）且无显式日期时，
     * 以录音日期为基准校正日期部分，保留模型给出的钟点。
     * evidence 含显式日期（yyyy 或 M月d日）或无相对词时不校正，不猜。
     */
    static long correctRelativeDate(long startMs, String evidence, long createdAtMs) {
        if (evidence == null || createdAtMs <= 0) return startMs;
        if (evidence.matches(".*\\d{4}[-/年].*") || evidence.matches(".*\\d{1,2}月\\d{1,2}日.*"))
            return startMs;
        String ev = evidence.toLowerCase(Locale.US);
        int offset;
        if (evidence.contains("后天") || ev.contains("day after tomorrow")) offset = 2;
        else if (evidence.contains("明天") || evidence.contains("明日")
                || evidence.contains("明早") || evidence.contains("明晚")
                || ev.contains("tomorrow")) offset = 1;
        else if (evidence.contains("前天")) offset = -2;
        else if (evidence.contains("昨天") || evidence.contains("昨晚")
                || ev.contains("yesterday")) offset = -1;
        else if (evidence.contains("今天") || evidence.contains("今晚")
                || evidence.contains("今早") || ev.contains("today")
                || ev.contains("tonight")) offset = 0;
        else return startMs;
        Calendar expected = Calendar.getInstance();
        expected.setTimeInMillis(createdAtMs);
        expected.add(Calendar.DAY_OF_MONTH, offset);
        Calendar start = Calendar.getInstance();
        start.setTimeInMillis(startMs);
        if (start.get(Calendar.YEAR) == expected.get(Calendar.YEAR)
                && start.get(Calendar.DAY_OF_YEAR) == expected.get(Calendar.DAY_OF_YEAR))
            return startMs;
        start.set(Calendar.YEAR, expected.get(Calendar.YEAR));
        start.set(Calendar.MONTH, expected.get(Calendar.MONTH));
        start.set(Calendar.DAY_OF_MONTH, expected.get(Calendar.DAY_OF_MONTH));
        return start.getTimeInMillis();
    }

    private static final java.util.regex.Pattern TIME_CUE = java.util.regex.Pattern.compile(
            "点|:\\d|上午|下午|晚上|早上|中午|凌晨|傍晚|明天|明日|后天|今天|今晚|今早|昨天|昨晚"
            + "|周[一二三四五六日天]|星期|下周|\\d{1,2}月\\d{1,2}日|\\d{4}[-/]"
            + "|tomorrow|today|tonight|yesterday|next week|\\d{1,2}\\s*(am|pm)\\b",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    static boolean hasTimeCue(String evidence) {
        return evidence != null && TIME_CUE.matcher(evidence).find();
    }

    static String normTitle(String s) {
        return s == null ? "" : s.trim().replaceAll("[\\s，。；：、,.!?！？]+", "").toLowerCase(Locale.US);
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        s = s.trim();
        return s.length() <= max ? s : s.substring(0, max);
    }
}
