package com.vinci.tinyrecorder;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * cir「整理大脑」远程引擎：OpenAI 兼容 POST /v1/chat/completions。
 *
 * 隐私边界：只发送转写文字（不发音频），且仅在用户在设置里填令牌并开启后；
 * 令牌存 SharedPreferences，不进备份/导出，不写日志。模型只产出候选 JSON，
 * 证据校验/日期校正/改名/入日历全由本地 Java 确定性代码执行（与本地小模型同一管线）。
 * 失败抛 OrganizeException 带分类，调用方回退本地模型/规则并如实标注。
 */
public final class RemoteOrganizer implements LocalOrganizer.OrganizerEngine {
    public static final String DEFAULT_BASE_URL = "https://llm.opctoai.xyz";
    public static final String DEFAULT_MODEL = "huihui-qwen3-14b";
    public static final long TIMEOUT_MS = 180_000;
    static final int CONNECT_TIMEOUT_MS = 15_000;
    static final int MAX_TOKENS = 1024;

    // SharedPreferences 键（settings 文件；备份不含 prefs，见 BackupManager）
    public static final String KEY_ENABLED = "remote_brain_enabled";
    public static final String KEY_URL = "remote_brain_url";
    public static final String KEY_TOKEN = "remote_brain_token";
    public static final String KEY_MODEL = "remote_brain_model";
    public static final String KEY_LAST_TEST = "remote_brain_last_test";
    public static final String KEY_LAST_TEST_OK = "remote_brain_last_test_ok";

    /** HTTP 抽象：生产走 HttpURLConnection，单测注入假实现。 */
    public interface Transport {
        /** @return 响应体；非 2xx 抛 OrganizeException（带分类） */
        String post(String url, String token, String jsonBody, int readTimeoutMs)
                throws OrganizeTypes.OrganizeException;
        String get(String url, String token, int readTimeoutMs)
                throws OrganizeTypes.OrganizeException;
        void cancel();
    }

    public static final class Config {
        public final boolean enabled;
        public final String baseUrl, token, model;
        public Config(boolean enabled, String baseUrl, String token, String model) {
            this.enabled = enabled;
            this.baseUrl = normalizeBaseUrl(baseUrl);
            this.token = token == null ? "" : token.trim();
            this.model = model == null || model.trim().isEmpty() ? DEFAULT_MODEL : model.trim();
        }
        public boolean configured() { return !baseUrl.isEmpty() && !token.isEmpty(); }
        public boolean active() { return enabled && configured(); }
        public String origin() { return "cir-llm:" + model; }
    }

    public static Config config(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE);
        return new Config(
                p.getBoolean(KEY_ENABLED, false),
                p.getString(KEY_URL, DEFAULT_BASE_URL),
                p.getString(KEY_TOKEN, ""),
                p.getString(KEY_MODEL, DEFAULT_MODEL));
    }

    /** 去尾斜杠、去误填的 /v1 后缀；空/非法返回空串。 */
    public static String normalizeBaseUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (s.endsWith("/v1")) s = s.substring(0, s.length() - 3);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (!s.startsWith("https://") && !s.startsWith("http://")) return "";
        return s;
    }

    /** origin → 界面友好名（如实标注，不冒充）。 */
    public static String engineLabel(String origin) {
        if (origin == null || origin.isEmpty()) return "未知引擎";
        if (origin.startsWith("cir-llm:")) return "整理大脑（cir · " + origin.substring(8) + "）";
        if (origin.equals("local-rules")) return "本地规则整理";
        if (origin.equals("manual")) return "手动编辑";
        if (origin.startsWith("qwen") || origin.contains("Qwen")) return "本地小模型（" + origin + "）";
        return origin;
    }

    private final Config cfg;
    private final Transport transport;

    public RemoteOrganizer(Config cfg) { this(cfg, new HttpTransport()); }
    public RemoteOrganizer(Config cfg, Transport transport) {
        this.cfg = cfg; this.transport = transport;
    }

    public void cancel() { transport.cancel(); }
    public String origin() { return cfg.origin(); }

    @Override public String name() { return engineLabel(cfg.origin()); }
    @Override public boolean isLocal() { return false; }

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
            return LocalOrganizer.analyze(title, body);
        }
    }

    /**
     * 结构化整理主入口（串行队列线程调用）。14B 上下文 8192，
     * 截断放宽到头 6000 + 尾 2000；坏 JSON 改提示词重试一次。
     */
    public OrganizeTypes.Result analyzeStructured(
            String title, String body, long createdAtMs,
            List<OutputValidator.ExistingReminder> existing)
            throws OrganizeTypes.OrganizeException {
        if (!cfg.configured())
            throw new OrganizeTypes.OrganizeException(
                    OrganizeTypes.Failure.REMOTE_NOT_CONFIGURED,
                    "整理大脑未配置（缺地址或令牌）");
        String text = body == null ? "" : body;
        PromptBuilder.Prompt prompt = PromptBuilder.build(title, text, createdAtMs, 6000, 2000);
        String raw = chat(prompt);
        OutputParser.Parsed parsed;
        try {
            parsed = OutputParser.parse(raw);
        } catch (OrganizeTypes.OrganizeException badJson) {
            PromptBuilder.Prompt retry = new PromptBuilder.Prompt(prompt.system,
                    prompt.user + "\n注意：上次输出不是合法 JSON。这次只输出一个完整合法的 JSON 对象，"
                            + "不要截断，不要多余文字，不要思考过程。",
                    prompt.truncated);
            parsed = OutputParser.parse(chat(retry));
        }
        OrganizeTypes.Result result = OutputValidator.validate(
                parsed, text, System.currentTimeMillis(), createdAtMs, existing);
        result.origin = cfg.origin();
        return result;
    }

    private String chat(PromptBuilder.Prompt prompt) throws OrganizeTypes.OrganizeException {
        String payload = buildChatPayload(cfg.model, prompt);
        String resp = transport.post(cfg.baseUrl + "/v1/chat/completions",
                cfg.token, payload, (int) TIMEOUT_MS);
        return extractContent(resp);
    }

    /** OpenAI 兼容请求体：贪心采样，关思考（llama.cpp chat_template_kwargs）。 */
    static String buildChatPayload(String model, PromptBuilder.Prompt prompt) {
        try {
            JSONObject o = new JSONObject();
            o.put("model", model);
            o.put("temperature", 0);
            o.put("max_tokens", MAX_TOKENS);
            o.put("stream", false);
            JSONObject kw = new JSONObject();
            kw.put("enable_thinking", false);
            o.put("chat_template_kwargs", kw);
            JSONArray msgs = new JSONArray();
            msgs.put(new JSONObject().put("role", "system").put("content", prompt.system));
            msgs.put(new JSONObject().put("role", "user").put("content", prompt.user));
            o.put("messages", msgs);
            return o.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 从 chat completions 响应取 choices[0].message.content；结构不对抛 REMOTE_ERROR。 */
    static String extractContent(String resp) throws OrganizeTypes.OrganizeException {
        try {
            JSONObject o = new JSONObject(resp == null ? "" : resp);
            JSONArray choices = o.optJSONArray("choices");
            if (choices == null || choices.length() == 0)
                throw new OrganizeTypes.OrganizeException(
                        OrganizeTypes.Failure.REMOTE_ERROR, "整理大脑响应没有 choices");
            JSONObject msg = choices.optJSONObject(0) == null
                    ? null : choices.optJSONObject(0).optJSONObject("message");
            String content = msg == null ? "" : msg.optString("content", "");
            if (content.trim().isEmpty())
                throw new OrganizeTypes.OrganizeException(
                        OrganizeTypes.Failure.REMOTE_ERROR, "整理大脑返回空内容");
            return content;
        } catch (OrganizeTypes.OrganizeException e) {
            throw e;
        } catch (Exception e) {
            throw new OrganizeTypes.OrganizeException(
                    OrganizeTypes.Failure.REMOTE_ERROR, "整理大脑响应解析失败");
        }
    }

    /** 测试连接：GET /v1/models，返回模型 id 列表文本；失败抛带分类异常。 */
    public String testConnection() throws OrganizeTypes.OrganizeException {
        if (!cfg.configured())
            throw new OrganizeTypes.OrganizeException(
                    OrganizeTypes.Failure.REMOTE_NOT_CONFIGURED, "请先填地址和令牌");
        String resp = transport.get(cfg.baseUrl + "/v1/models", cfg.token, 20_000);
        return parseModelIds(resp);
    }

    static String parseModelIds(String resp) throws OrganizeTypes.OrganizeException {
        try {
            JSONObject o = new JSONObject(resp == null ? "" : resp);
            JSONArray data = o.optJSONArray("data");
            if (data == null || data.length() == 0)
                throw new OrganizeTypes.OrganizeException(
                        OrganizeTypes.Failure.REMOTE_ERROR, "服务在线但模型列表为空");
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < data.length(); i++) {
                JSONObject m = data.optJSONObject(i);
                if (m == null) continue;
                if (sb.length() > 0) sb.append("、");
                sb.append(m.optString("id", "?"));
            }
            return sb.toString();
        } catch (OrganizeTypes.OrganizeException e) {
            throw e;
        } catch (Exception e) {
            throw new OrganizeTypes.OrganizeException(
                    OrganizeTypes.Failure.REMOTE_ERROR, "模型列表解析失败");
        }
    }

    /** HttpURLConnection 实现：可取消（disconnect），不记录令牌/正文日志。 */
    static final class HttpTransport implements Transport {
        private volatile HttpURLConnection conn;
        private volatile boolean cancelled;

        @Override public void cancel() {
            cancelled = true;
            HttpURLConnection c = conn;
            if (c != null) c.disconnect();
        }

        @Override
        public String post(String url, String token, String jsonBody, int readTimeoutMs)
                throws OrganizeTypes.OrganizeException {
            return request("POST", url, token, jsonBody, readTimeoutMs);
        }

        @Override
        public String get(String url, String token, int readTimeoutMs)
                throws OrganizeTypes.OrganizeException {
            return request("GET", url, token, null, readTimeoutMs);
        }

        private String request(String method, String url, String token,
                               String body, int readTimeoutMs)
                throws OrganizeTypes.OrganizeException {
            cancelled = false;
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(url).openConnection();
                conn = c;
                c.setRequestMethod(method);
                c.setConnectTimeout(CONNECT_TIMEOUT_MS);
                c.setReadTimeout(readTimeoutMs);
                c.setRequestProperty("Authorization", "Bearer " + token);
                c.setRequestProperty("Accept", "application/json");
                if (body != null) {
                    c.setDoOutput(true);
                    c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                    c.setFixedLengthStreamingMode(bytes.length);
                    try (OutputStream os = c.getOutputStream()) { os.write(bytes); }
                }
                int code = c.getResponseCode();
                String resp = readAll(code >= 200 && code < 300
                        ? c.getInputStream() : c.getErrorStream());
                if (code == 401 || code == 403)
                    throw new OrganizeTypes.OrganizeException(
                            OrganizeTypes.Failure.REMOTE_AUTH,
                            "令牌被拒绝（HTTP " + code + "），请检查设置里的令牌");
                if (code < 200 || code >= 300)
                    throw new OrganizeTypes.OrganizeException(
                            OrganizeTypes.Failure.REMOTE_ERROR,
                            "整理大脑返回 HTTP " + code);
                return resp;
            } catch (OrganizeTypes.OrganizeException e) {
                throw e;
            } catch (SocketTimeoutException e) {
                throw new OrganizeTypes.OrganizeException(
                        OrganizeTypes.Failure.TIMEOUT,
                        "整理大脑超时（" + (readTimeoutMs / 1000) + " 秒），cir 可能忙或关机");
            } catch (Exception e) {
                if (cancelled)
                    throw new OrganizeTypes.OrganizeException(
                            OrganizeTypes.Failure.CANCELLED, "整理已取消");
                throw new OrganizeTypes.OrganizeException(
                        OrganizeTypes.Failure.REMOTE_UNREACHABLE,
                        "连不上整理大脑（cir 关机或网络不通）");
            } finally {
                conn = null;
                if (c != null) c.disconnect();
            }
        }

        private static String readAll(InputStream in) {
            if (in == null) return "";
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8))) {
                char[] buf = new char[4096];
                int n;
                while ((n = r.read(buf)) > 0) sb.append(buf, 0, n);
            } catch (Exception ignored) {}
            return sb.toString();
        }
    }
}
