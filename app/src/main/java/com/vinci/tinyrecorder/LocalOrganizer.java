package com.vinci.tinyrecorder;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 模块7：本地规则整理引擎（纯 Java、无 Android 依赖，可桌面单测）。
 *
 * 如实定位：这是规则/统计方法，不是大模型、不用云、不联网。
 * - 摘要：关键句抽取（词频 + 位置 + 长度打分），不生成原文没有的话；
 * - 要点：高分句筛选；待办：模式识别逐行；重要信息：日期/金额/数字/联系方式抽取；
 * - 推荐标签：高频词（2–4 字 n-gram + 英文词，停用词过滤）。
 * 结果只是建议，用户在整理页可改、确认后才写入 edited_notes，绝不覆盖原文。
 *
 * 将来接 Muse/大模型：实现 OrganizerEngine 接口即可替换，UI 与存储不变；
 * 届时须经用户授权才可把正文发出去（本地优先原则不变）。
 */
public final class LocalOrganizer {
    private LocalOrganizer() {}

    /** 整理引擎接口：本地规则是当前实现；将来 Claude/大模型实现同一接口。 */
    public interface OrganizerEngine {
        String name();                       // 界面如实标注的引擎名
        boolean isLocal();                   // 是否纯本地（决定隐私提示）
        Result analyze(String title, String body);
    }

    public static final class Result {
        public String summary = "";
        public final List<String> keypoints = new ArrayList<>();
        public final List<String> todos = new ArrayList<>();
        public final List<String> important = new ArrayList<>();
        public final List<String> tags = new ArrayList<>();
        public int sentenceCount;
    }

    public static final OrganizerEngine ENGINE = new OrganizerEngine() {
        public String name() { return "本地规则整理（无云、无大模型）"; }
        public boolean isLocal() { return true; }
        public Result analyze(String title, String body) { return LocalOrganizer.analyze(title, body); }
    };

    // ---------- 主入口 ----------
    public static Result analyze(String title, String body) {
        Result r = new Result();
        String text = body == null ? "" : body.trim();
        if (text.isEmpty()) return r;
        List<String> sentences = splitSentences(text);
        r.sentenceCount = sentences.size();
        Map<String, Integer> freq = wordFreq(text);
        r.summary = summary(sentences, freq);
        r.keypoints.addAll(keypoints(sentences, freq, r.summary));
        r.todos.addAll(extractTodos(text));
        r.important.addAll(extractImportant(sentences));
        r.tags.addAll(recommendTags(title, text, freq));
        return r;
    }

    // ---------- 分句 ----------
    public static List<String> splitSentences(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) return out;
        for (String part : text.split("(?<=[。！？!?；;])|\\n+")) {
            String s = part.trim().replaceAll("\\s+", " ");
            if (s.length() >= 2) out.add(s);
        }
        if (out.isEmpty() && !text.trim().isEmpty()) out.add(text.trim());
        return out;
    }

    // ---------- 摘要：关键句（首句权重 + 词频 + 适中长度） ----------
    static String summary(List<String> sentences, Map<String, Integer> freq) {
        if (sentences.isEmpty()) return "";
        if (sentences.size() == 1) return clip(sentences.get(0), 120);
        int best = 0; double bestScore = -1;
        for (int i = 0; i < sentences.size(); i++) {
            double sc = sentenceScore(sentences.get(i), freq);
            if (i == 0) sc *= 1.6;                 // 开头句常是主题
            else if (i == sentences.size() - 1) sc *= 1.2; // 结尾句常是结论
            if (sc > bestScore) { bestScore = sc; best = i; }
        }
        String s = sentences.get(best);
        // 摘要太短且还有句子时，补上首句（若不同）凑成可读摘要
        if (s.length() < 25 && best != 0) s = sentences.get(0) + s;
        return clip(s, 140);
    }

    static double sentenceScore(String s, Map<String, Integer> freq) {
        int len = s.length();
        if (len < 6) return 0;
        double score = 0;
        for (Map.Entry<String, Integer> e : freq.entrySet())
            if (e.getValue() >= 2 && s.contains(e.getKey()))
                score += e.getValue() * Math.min(4, e.getKey().length());
        score /= Math.sqrt(len);                   // 长句不占便宜
        if (len >= 12 && len <= 60) score *= 1.3;  // 适中长度加分
        if (s.contains("重要") || s.contains("关键") || s.contains("决定")
                || s.contains("结论") || s.contains("所以") || s.contains("因此")) score *= 1.4;
        return score;
    }

    static List<String> keypoints(List<String> sentences, Map<String, Integer> freq, String summary) {
        List<String> out = new ArrayList<>();
        if (sentences.size() <= 1) return out;
        List<Integer> idx = new ArrayList<>();
        for (int i = 0; i < sentences.size(); i++) idx.add(i);
        idx.sort(Comparator.comparingDouble(
                (Integer i) -> sentenceScore(sentences.get(i), freq)).reversed());
        int want = Math.min(5, Math.max(2, sentences.size() / 3));
        List<Integer> picked = new ArrayList<>();
        for (int i : idx) {
            if (picked.size() >= want) break;
            String s = sentences.get(i);
            if (s.length() < 6) continue;
            if (summary.contains(clip(s, 30))) continue; // 不与摘要重复
            picked.add(i);
        }
        picked.sort(Integer::compareTo);           // 恢复原文顺序
        for (int i : picked) out.add(clip(sentences.get(i), 100));
        return out;
    }

    // ---------- 待办：模式识别，逐行/逐句 ----------
    private static final String[] TODO_CUES = {
            "记得", "别忘了", "不要忘", "待办", "TODO", "todo",
            "明天", "后天", "下周", "下个月", "今晚", "下午", "上午",
            "需要", "要去", "得去", "必须", "应该", "安排", "提醒我",
            "买", "打电话", "发给", "提交", "完成", "处理", "确认", "预约", "报名"
    };
    private static final Pattern TODO_LINE = Pattern.compile(
            "^\\s*(?:[-*•·]|\\d+[.、)]|\\[[ ]\\]|☐)\\s*(.+)$");

    public static List<String> extractTodos(String text) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (text == null) return new ArrayList<>();
        for (String rawLine : text.split("\\n+")) {
            String line = rawLine.trim();
            if (line.length() < 3) continue;
            Matcher m = TODO_LINE.matcher(line);
            if (m.matches()) {                     // 清单行直接算待办
                String t = cleanTodo(m.group(1));
                if (t.length() >= 3) out.add(t);
                continue;
            }
            for (String s : splitSentences(line)) {
                if (s.length() < 4 || s.length() > 80) continue;
                if (isTodoSentence(s)) out.add(cleanTodo(s));
            }
        }
        List<String> list = new ArrayList<>(out);
        return list.size() > 12 ? list.subList(0, 12) : list;
    }

    static boolean isTodoSentence(String s) {
        // 强信号：明确的提醒/义务词
        for (String cue : new String[]{"记得", "别忘了", "不要忘", "待办", "提醒我", "必须", "需要"})
            if (s.contains(cue)) return true;
        // 时间 + 动作
        boolean time = false, act = false;
        for (String cue : new String[]{"明天", "后天", "下周", "下个月", "今晚", "下午", "上午", "周一", "周二", "周三", "周四", "周五", "周六", "周日"})
            if (s.contains(cue)) { time = true; break; }
        for (String cue : new String[]{"要", "得", "去", "买", "打", "发", "交", "办", "约", "开会", "见"})
            if (s.contains(cue)) { act = true; break; }
        return time && act;
    }

    private static String cleanTodo(String s) {
        String t = s.trim().replaceAll("[。；;]+$", "");
        t = t.replaceFirst("^(记得|别忘了|不要忘|提醒我)[，,：:]?\\s*", "");
        return clip(t, 60);
    }

    // ---------- 重要信息：含日期/金额/数字/联系方式的句子 ----------
    private static final Pattern IMPORTANT = Pattern.compile(
            "\\d{4}[-/年]\\d{1,2}[-/月]\\d{1,2}日?|\\d{1,2}月\\d{1,2}日|\\d{1,2}:\\d{2}"
            + "|[¥￥$]\\s?\\d|\\d+(\\.\\d+)?\\s*(元|块|万|亿|%|％|kg|公斤|斤|米|公里|小时|分钟|天|岁|人|个|次)"
            + "|[一二三四五六七八九十百千万亿两]+\\s*(元|块|万|亿|斤|公斤|小时|分钟|天|岁|人|次|月|号|点)"
            + "|1[3-9]\\d{9}|[\\w.+-]+@[\\w-]+\\.[\\w.]+|https?://\\S+");

    static List<String> extractImportant(List<String> sentences) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String s : sentences)
            if (IMPORTANT.matcher(s).find()) out.add(clip(s, 100));
        List<String> list = new ArrayList<>(out);
        return list.size() > 6 ? list.subList(0, 6) : list;
    }

    // ---------- 推荐标签：高频词 ----------
    private static final Set<String> STOP = new LinkedHashSet<>();
    static {
        String[] stop = {"的", "了", "是", "在", "和", "我", "你", "他", "她", "我们", "你们", "他们",
                "这个", "那个", "一个", "就是", "可以", "没有", "什么", "怎么", "因为", "所以", "但是",
                "然后", "如果", "已经", "还是", "或者", "而且", "不过", "这样", "那样", "时候", "现在",
                "今天", "明天", "昨天", "知道", "觉得", "感觉", "真的", "比较", "非常", "一下", "一些",
                "这些", "那些", "自己", "大家", "还有", "不是", "不会", "不能", "不要", "需要", "应该",
                "进行", "通过", "对于", "关于", "以及", "之后", "之前", "以后", "以前", "里面", "外面",
                "上面", "下面", "开始", "结束", "问题", "事情", "东西", "地方", "时间", "工作", "学习"};
        for (String s : stop) STOP.add(s);
    }

    /** 词频：中文 2–4 字 n-gram（只统计汉字串内）+ 英文单词。 */
    static Map<String, Integer> wordFreq(String text) {
        Map<String, Integer> freq = new HashMap<>();
        if (text == null) return freq;
        // 英文/数字词
        Matcher en = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{1,}").matcher(text);
        while (en.find()) {
            String w = en.group().toLowerCase();
            freq.merge(w, 1, Integer::sum);
        }
        // 中文 n-gram
        Matcher zh = Pattern.compile("[\\u4e00-\\u9fff]+").matcher(text);
        while (zh.find()) {
            String run = zh.group();
            for (int n = 2; n <= 4; n++)
                for (int i = 0; i + n <= run.length(); i++) {
                    String w = run.substring(i, i + n);
                    if (!STOP.contains(w)) freq.merge(w, 1, Integer::sum);
                }
        }
        return freq;
    }

    static List<String> recommendTags(String title, String text, Map<String, Integer> freq) {
        List<Map.Entry<String, Integer>> cand = new ArrayList<>();
        for (Map.Entry<String, Integer> e : freq.entrySet()) {
            String w = e.getKey();
            if (STOP.contains(w)) continue;
            boolean zh = w.charAt(0) >= 0x4e00 && w.charAt(0) <= 0x9fff;
            if (zh && e.getValue() < 2 && (title == null || !title.contains(w))) continue;
            if (!zh && e.getValue() < 2) continue;
            cand.add(e);
        }
        // 打分：频次 × 长度权重（长词更具体），标题出现加分；同词包含关系去重（留长词）
        cand.sort((a, b) -> Double.compare(tagScore(b, title), tagScore(a, title)));
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Integer> e : cand) {
            if (out.size() >= 6) break;
            String w = e.getKey();
            boolean covered = false;
            for (String picked : out)
                if (picked.contains(w) || w.contains(picked)) { covered = true; break; }
            if (!covered) out.add(w);
        }
        return out;
    }

    private static double tagScore(Map.Entry<String, Integer> e, String title) {
        double sc = e.getValue() * (1 + 0.6 * (e.getKey().length() - 2));
        if (title != null && title.contains(e.getKey())) sc += 2;
        return sc;
    }

    // ---------- 今日总结（本地生成：只汇总真实条目，不编造） ----------
    public static String todaySummary(List<String> titles, List<String> bodies,
                                      int reminderCount, int todoLineCount) {
        StringBuilder sb = new StringBuilder();
        if (titles.isEmpty()) {
            sb.append("今天还没有新增记忆。");
        } else {
            sb.append("今天新增 ").append(titles.size()).append(" 条记忆");
            List<String> named = new ArrayList<>();
            for (String t : titles) if (t != null && !t.trim().isEmpty() && !"无题".equals(t.trim())) named.add(t.trim());
            if (!named.isEmpty()) {
                sb.append("：");
                for (int i = 0; i < Math.min(5, named.size()); i++) {
                    if (i > 0) sb.append("、");
                    sb.append("《").append(clip(named.get(i), 24)).append("》");
                }
                if (named.size() > 5) sb.append(" 等");
            }
            sb.append("。");
            // 今日高频词
            StringBuilder all = new StringBuilder();
            for (String b : bodies) if (b != null) all.append(b).append('\n');
            List<String> tags = recommendTags("", all.toString(), wordFreq(all.toString()));
            if (!tags.isEmpty()) {
                sb.append("今日关键词：");
                for (int i = 0; i < Math.min(4, tags.size()); i++) {
                    if (i > 0) sb.append("、");
                    sb.append(tags.get(i));
                }
                sb.append("。");
            }
        }
        if (todoLineCount > 0) sb.append("从记忆里识别到 ").append(todoLineCount).append(" 条待办。");
        if (reminderCount > 0) sb.append("还有 ").append(reminderCount).append(" 条待提醒。");
        return sb.toString();
    }

    static String clip(String s, int max) {
        if (s == null) return "";
        s = s.trim();
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    public static String joinLines(List<String> list) {
        return String.join("\n", list);
    }

    public static List<String> splitLines(String s) {
        List<String> out = new ArrayList<>();
        if (s == null) return out;
        for (String line : s.split("\\n+")) {
            String t = line.trim().replaceFirst("^[-*•·]\\s*", "");
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }
}
