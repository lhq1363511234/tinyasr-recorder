package com.vinci.tinyrecorder;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

/** 模块7 本地规则整理纯逻辑单测（桌面 JUnit 可跑）。 */
public class LocalOrganizerTest {
    private static final String BODY =
            "今天去凤凰山看茶，凤凰单丛的茶青今年涨价了，一斤茶青要八十元。"
            + "茶农说凤凰单丛要看山场，乌岽山的茶最好。"
            + "记得明天给茶农打电话确认茶青数量。"
            + "下午要去仓库盘点茶叶库存。"
            + "茶青采摘要在晴天，雨天茶青做出来不香。"
            + "预算一共五万元，先付两万元定金。";

    @Test public void analyzeExtractsAllSections() {
        LocalOrganizer.Result r = LocalOrganizer.analyze("凤凰山看茶", BODY);
        assertFalse(r.summary.isEmpty());
        assertTrue(BODY.contains(r.summary.replace("…", ""))); // 摘要是原文关键句，不编造
        assertFalse(r.keypoints.isEmpty());
        assertTrue(r.todos.toString().contains("打电话"));
        assertTrue(r.todos.toString().contains("盘点"));
        assertFalse(r.important.isEmpty()); // 含金额/数字的句子
        assertTrue(r.tags.toString().contains("茶")); // 高频词进推荐标签
    }

    @Test public void todosFromChecklistAndCues() {
        List<String> todos = LocalOrganizer.extractTodos(
                "- 买电机驱动板\n- [ ] 焊接开关\n今天天气不错，适合散步。\n别忘了周五交报告。");
        assertTrue(todos.toString().contains("买电机驱动板"));
        assertTrue(todos.toString().contains("焊接开关"));
        assertTrue(todos.toString().contains("交报告"));
        assertFalse(todos.toString().contains("散步"));
    }

    @Test public void emptyAndShortTextSafe() {
        assertTrue(LocalOrganizer.analyze("", "").summary.isEmpty());
        assertTrue(LocalOrganizer.analyze("题", null).todos.isEmpty());
        LocalOrganizer.Result r = LocalOrganizer.analyze("题", "就一句话。");
        assertTrue(r.summary.contains("就一句话"));
    }

    @Test public void todaySummaryOnlyRealData() {
        String s = LocalOrganizer.todaySummary(
                Arrays.asList("凤凰山看茶", "机器人零件"),
                Arrays.asList(BODY, "电机和驱动板都到了，记得明天组装机器人。"), 2, 3);
        assertTrue(s.contains("新增 2 条"));
        assertTrue(s.contains("凤凰山看茶"));
        assertTrue(s.contains("待提醒"));
        assertTrue(LocalOrganizer.todaySummary(
                java.util.Collections.emptyList(), java.util.Collections.emptyList(), 0, 0)
                .contains("还没有新增"));
    }
}
