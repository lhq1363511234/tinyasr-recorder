package com.vinci.tinyrecorder;

import java.util.ArrayList;
import java.util.List;

/**
 * 本地小模型结构化整理结果（纯 Java，无 Android 依赖，可桌面单测）。
 *
 * 数据边界（定版方案 §二）：模型只产出候选文本与结构化事项；
 * events/todos 在用户逐条确认前绝不写入 reminders。
 * 每条事项带 evidence（转写原文逐字连续片段），校验在 OutputValidator。
 */
public final class OrganizeTypes {
    private OrganizeTypes() {}

    /** 一条抽取出的行程事项（候选，未确认）。startAt/endAt 为毫秒，-1 = 无明确时间。 */
    public static final class Event {
        public long id;                 // extracted_events 行 id，未入库为 0
        public long entryId;
        public String title = "";
        public long startAt = -1;
        public long endAt = -1;
        public String location = "";
        public String note = "";
        public String evidence = "";
        public double confidence = 0;
        // 校验标记（OutputValidator 填充，UI 据此默认勾选与标色）
        public boolean past;
        public boolean conflict;        // 与已有提醒 ±30 分钟冲突
        public boolean duplicate;       // 与已有提醒/候选重复
        public boolean defaultChecked = true;

        public boolean hasTime() { return startAt > 0; }
    }

    /** 无明确时间的待办（候选）。同样必须带 evidence。 */
    public static final class Todo {
        public String title = "";
        public String evidence = "";
        public double confidence = 0;
    }

    /** 一次整理的完整结构化结果。origin 如实标注引擎与模型版本。 */
    public static final class Result {
        public String title = "";
        public String summary = "";
        public final List<String> keyPoints = new ArrayList<>();
        public final List<String> tags = new ArrayList<>();
        public final List<Event> events = new ArrayList<>();
        public final List<Todo> todos = new ArrayList<>();
        public String origin = "";
        /** 校验中被丢弃的事项数（evidence 不匹配/字段非法），如实上报不掩盖。 */
        public int droppedEvents;
        public int droppedTodos;
    }

    /** 整理失败原因分类：每类都回退 LocalOrganizer 并如实标注，不冒充 LLM。 */
    public enum Failure {
        MODEL_NOT_DOWNLOADED,   // 模型未下载
        MODEL_LOAD_FAILED,      // 模型文件损坏/内存不足/加载失败
        TIMEOUT,                // 120 秒超时
        CANCELLED,              // 用户取消
        BAD_JSON,               // 输出不是合法 JSON / 字段类型非法
        EVIDENCE_ALL_DROPPED,   // 事项证据全不匹配（整理文本仍可用时不算失败，见 LlmOrganizer）
        NATIVE_ERROR,           // JNI/推理异常
        REMOTE_NOT_CONFIGURED,  // 整理大脑未填地址/令牌
        REMOTE_UNREACHABLE,     // cir 关机/网络不通
        REMOTE_AUTH,            // 令牌被拒绝（401/403）
        REMOTE_ERROR            // 远程服务返回错误/响应结构不对
    }

    public static final class OrganizeException extends Exception {
        public final Failure failure;
        public OrganizeException(Failure failure, String message) {
            super(message);
            this.failure = failure;
        }
    }
}
