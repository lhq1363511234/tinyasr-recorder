package com.vinci.tinyrecorder;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 串行推理队列 + 自动整理编排（定版方案 §三.F）：
 *
 * - 转写与 LLM 共用同一单线程执行器：ASR 与 LLM 永不同时高负载推理；
 * - 先保存原文并刷新 UI，再后台异步整理，绝不阻塞录音保存；
 * - 引擎链：cir 整理大脑（远程 14B，180 秒超时）→ 本地小模型（120 秒）
 *   → 本地规则；每级失败都回退下一级并 audit 记录原因，origin 如实标注；
 * - 整理状态（排队/进行中/完成/回退）按条目记录，详情页可见；
 * - 进程被杀后候选与整理稿都在库里，用户可在详情页手动重触发整理。
 */
public final class AutoOrganizer {
    private AutoOrganizer() {}

    /** ASR + LLM 共用串行执行器。 */
    private static final ExecutorService INFERENCE_QUEUE =
            Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "inference-queue");
                t.setDaemon(true);
                return t;
            });

    private static final ScheduledExecutorService TIMER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "organize-timer");
                t.setDaemon(true);
                return t;
            });

    // ---------- 整理状态（详情页/整理页可见进度与失败） ----------
    public enum Phase { QUEUED, RUNNING, DONE, FALLBACK }
    public static final class Status {
        public final Phase phase;
        public final String engine;   // 友好名，如「整理大脑（cir · …）」
        public final String message;  // 失败/回退原因，可空
        public final long startedAt, finishedAt;
        Status(Phase phase, String engine, String message, long startedAt, long finishedAt) {
            this.phase = phase; this.engine = engine; this.message = message;
            this.startedAt = startedAt; this.finishedAt = finishedAt;
        }
        public boolean active() { return phase == Phase.QUEUED || phase == Phase.RUNNING; }
    }
    private static final java.util.Map<Long, Status> STATUSES =
            new java.util.concurrent.ConcurrentHashMap<>();
    public static Status statusFor(long entryId) { return STATUSES.get(entryId); }
    private static void setStatus(long entryId, Phase phase, String engine, String message) {
        Status old = STATUSES.get(entryId);
        long started = old != null && old.active() ? old.startedAt : System.currentTimeMillis();
        long finished = (phase == Phase.DONE || phase == Phase.FALLBACK)
                ? System.currentTimeMillis() : 0;
        STATUSES.put(entryId, new Status(phase, engine, message, started, finished));
    }

    /** 把转写等推理任务排入串行队列（与 LLM 互斥）。 */
    public static Future<?> submitInference(Runnable task) {
        return INFERENCE_QUEUE.submit(task);
    }

    // ---------- 引擎缓存（按档位复用，切换/卸载时释放） ----------
    private static LlmEngine cachedEngine;
    private static String cachedTierId;

    public static synchronized LlmEngine engineFor(Context ctx) {
        ModelManager.Tier tier = ModelManager.selectedTier(ctx);
        if (cachedEngine != null && tier.id.equals(cachedTierId)) return cachedEngine;
        releaseEngineLocked();
        cachedEngine = new LlmEngine(ModelManager.modelFile(ctx, tier), tier.origin());
        cachedTierId = tier.id;
        return cachedEngine;
    }

    /** 切换档位/卸载模型前释放引擎（释放模型文件占用与内存）。 */
    public static synchronized void releaseEngine() {
        releaseEngineLocked();
    }

    private static void releaseEngineLocked() {
        if (cachedEngine != null) {
            cachedEngine.close();
            cachedEngine = null;
            cachedTierId = null;
        }
    }

    public static boolean autoEnabled(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE);
        return p.getBoolean("llm_auto_organize", true)
                && p.getBoolean("local_organize_enabled", true);
    }

    public interface Callback {
        /** 回调在队列线程，UI 侧自行切主线程。failureReason 非空 = 已回退规则引擎。 */
        void onDone(OrganizeTypes.Result result, boolean fromLlm, String failureReason);
    }

    private static volatile LlmOrganizer currentOrganizer;
    private static volatile RemoteOrganizer currentRemote;
    private static volatile Future<?> currentTask;

    /** 取消正在进行的整理（手动整理页取消按钮/超时共用）。 */
    public static void cancelCurrent() {
        LlmOrganizer o = currentOrganizer;
        if (o != null) o.cancel();
        RemoteOrganizer r = currentRemote;
        if (r != null) r.cancel();
    }

    /** 当前将使用的引擎友好名（设置/详情/整理页状态显示）。 */
    public static String activeEngineLabel(Context ctx) {
        RemoteOrganizer.Config cfg = RemoteOrganizer.config(ctx);
        if (cfg.active()) return RemoteOrganizer.engineLabel(cfg.origin());
        if (ModelManager.selectedReady(ctx))
            return "本地小模型（" + ModelManager.selectedTier(ctx).displayName + "）";
        return "本地规则整理";
    }
    public static boolean structuredEngineReady(Context ctx) {
        return RemoteOrganizer.config(ctx).active() || ModelManager.selectedReady(ctx);
    }

    /**
     * 手动整理：只算不存，结果交 UI 编辑确认（OrganizePage）。
     * 模型未就绪时直接回退规则结果（fromLlm=false 并说明原因）。
     */
    public static Future<?> organizeManual(Context ctx, SQLiteDatabase db, long entryId,
                                           Callback callback) {
        final Context app = ctx.getApplicationContext();
        setStatus(entryId, Phase.QUEUED, activeEngineLabel(app), null);
        Future<?> f = INFERENCE_QUEUE.submit(() -> {
            setStatus(entryId, Phase.RUNNING, activeEngineLabel(app), null);
            EntryData e = readEntry(db, entryId);
            if (e == null) {
                callback.onDone(new OrganizeTypes.Result(), false, "条目不存在");
                return;
            }
            RunOutcome out = runLlm(app, db, e);
            if (out.result != null) {
                setStatus(entryId, Phase.DONE,
                        RemoteOrganizer.engineLabel(out.result.origin), out.failure);
                callback.onDone(out.result, true, out.failure);
            } else {
                setStatus(entryId, Phase.FALLBACK, "本地规则整理", out.failure);
                LocalOrganizer.Result local = LocalOrganizer.analyze(e.title, e.source);
                callback.onDone(LlmOrganizer.fromLocal(local, e.source), false, out.failure);
            }
        });
        currentTask = f;
        return f;
    }

    /**
     * 自动整理（转写保存并刷新 UI 后调用）：算完直接落库——
     * 整理稿写 edited_notes（尊重手动编辑）、标签只增合并、候选行程进 pending、
     * 默认标题按 LLM 标题改名（事务）。失败回退规则整理同样落库并标注来源。
     */
    public static void organizeAndSave(Context ctx, SQLiteDatabase db, long entryId,
                                       Callback callback) {
        final Context app = ctx.getApplicationContext();
        setStatus(entryId, Phase.QUEUED, activeEngineLabel(app), null);
        INFERENCE_QUEUE.submit(() -> {
            setStatus(entryId, Phase.RUNNING, activeEngineLabel(app), null);
            EntryData e = readEntry(db, entryId);
            if (e == null) return;
            RunOutcome out = runLlm(app, db, e);
            if (out.result != null) {
                OrganizeTypes.Result r = out.result;
                OrganizeStore.saveResultNotes(db, entryId, r, true);
                OrganizeStore.mergeTags(db, entryId, r.tags);
                int added = OrganizeStore.saveCandidates(db, entryId, r);
                if (!r.title.isEmpty())
                    RecordingRenameService.renameEntry(db, entryId, r.title);
                MemoryDb.audit(db, r.origin, "auto_organize", "entry:" + entryId,
                        "ok candidates+" + added + " dropped:" + r.droppedEvents
                                + "/" + r.droppedTodos
                                + (out.failure != null ? " fallback_from:" + out.failure : ""));
                setStatus(entryId, Phase.DONE,
                        RemoteOrganizer.engineLabel(r.origin), out.failure);
                if (callback != null) callback.onDone(r, true, out.failure);
            } else {
                LocalOrganizer.Result local = LocalOrganizer.analyze(e.title, e.source);
                OrganizeTypes.Result r = LlmOrganizer.fromLocal(local, e.source);
                OrganizeStore.saveResultNotes(db, entryId, r, true);
                OrganizeStore.mergeTags(db, entryId, r.tags);
                // 规则待办只有带逐字 evidence 的才入候选，避免无证据事项
                OrganizeTypes.Result cand = new OrganizeTypes.Result();
                cand.origin = r.origin;
                for (OrganizeTypes.Todo t : r.todos)
                    if (!t.evidence.isEmpty()) cand.todos.add(t);
                OrganizeStore.saveCandidates(db, entryId, cand);
                MemoryDb.audit(db, "local-rules", "auto_organize_fallback",
                        "entry:" + entryId, out.failure);
                setStatus(entryId, Phase.FALLBACK, "本地规则整理", out.failure);
                if (callback != null) callback.onDone(r, false, out.failure);
            }
        });
    }

    private static final class RunOutcome {
        OrganizeTypes.Result result;
        String failure;
    }

    /**
     * 引擎链（队列线程同步执行）：cir 整理大脑 → 本地小模型 → 返回失败由调用方回退规则。
     * 上级失败原因保留在 out.failure（成功回退到下级时也带上，UI 如实提示）。
     */
    private static RunOutcome runLlm(Context ctx, SQLiteDatabase db, EntryData e) {
        RunOutcome out = new RunOutcome();
        StringBuilder failures = new StringBuilder();
        // 1) cir 整理大脑（用户开启且已配置才走；只发转写文字）
        RemoteOrganizer.Config cfg = RemoteOrganizer.config(ctx);
        if (cfg.active()) {
            RemoteOrganizer remote = new RemoteOrganizer(cfg);
            currentRemote = remote;
            try {
                out.result = remote.analyzeStructured(e.title, e.source, e.created,
                        OrganizeStore.existingReminders(db));
                return out;
            } catch (OrganizeTypes.OrganizeException ex) {
                failures.append("整理大脑失败（").append(ex.failure.name())
                        .append("：").append(ex.getMessage()).append("）");
                if (ex.failure == OrganizeTypes.Failure.CANCELLED) {
                    out.failure = failures.toString();
                    return out; // 用户取消不继续烧本地算力
                }
            } catch (Throwable t) {
                failures.append("整理大脑异常（").append(t).append("）");
            } finally {
                currentRemote = null;
            }
        }
        // 2) 本地小模型
        if (!ModelManager.selectedReady(ctx)) {
            if (failures.length() == 0)
                failures.append(OrganizeTypes.Failure.MODEL_NOT_DOWNLOADED.name());
            out.failure = failures.toString();
            return out;
        }
        LlmEngine engine = engineFor(ctx);
        LlmOrganizer organizer = new LlmOrganizer(LlmOrganizer.fromEngine(engine));
        currentOrganizer = organizer;
        final boolean[] timedOut = {false};
        ScheduledFuture<?> timer = TIMER.schedule(() -> {
            timedOut[0] = true;
            organizer.cancel();
        }, LlmOrganizer.TIMEOUT_MS, TimeUnit.MILLISECONDS);
        try {
            out.result = organizer.analyzeStructured(e.title, e.source, e.created,
                    OrganizeStore.existingReminders(db));
            if (failures.length() > 0) out.failure = failures + "，已回退本地小模型";
        } catch (OrganizeTypes.OrganizeException ex) {
            if (failures.length() > 0) failures.append("；");
            failures.append((timedOut[0]
                    ? OrganizeTypes.Failure.TIMEOUT
                    : ex.failure).name()).append(": ").append(ex.getMessage());
            out.failure = failures.toString();
        } catch (Throwable t) {
            if (failures.length() > 0) failures.append("；");
            failures.append(OrganizeTypes.Failure.NATIVE_ERROR.name()).append(": ").append(t);
            out.failure = failures.toString();
        } finally {
            timer.cancel(false);
            currentOrganizer = null;
        }
        return out;
    }

    private static final class EntryData {
        String title = "", source = "";
        long created;
    }

    private static EntryData readEntry(SQLiteDatabase db, long entryId) {
        Cursor c = db.rawQuery("SELECT title,body,created FROM entries WHERE id=?",
                new String[]{String.valueOf(entryId)});
        if (!c.moveToFirst()) { c.close(); return null; }
        EntryData e = new EntryData();
        e.title = c.getString(0) == null ? "" : c.getString(0);
        String body = c.getString(1) == null ? "" : c.getString(1);
        e.created = c.getLong(2);
        c.close();
        // 原始转写优先（只读源），与 OrganizePage 一致
        Cursor t = db.rawQuery("SELECT raw_text FROM transcripts WHERE entry_id=?",
                new String[]{String.valueOf(entryId)});
        String raw = t.moveToFirst() ? t.getString(0) : null;
        t.close();
        e.source = raw != null && !raw.trim().isEmpty() ? raw : body;
        return e;
    }
}
