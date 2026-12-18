package com.ljk.wbmobile;

import static org.junit.Assert.*;

import java.util.Collections;
import org.junit.Test;

public class LegacyMemoryTextTest {
    private static MemoryRanking.Item legacy(String body) {
        MemoryRanking.Item it = new MemoryRanking.Item();
        it.id = "m_file";
        it.source = "legacy";
        it.summary = "工作记忆";
        it.body = body;
        return it;
    }

    private final MemoryRanking.Req req = new MemoryRanking.Req();

    private MemoryRanking.Result ask(MemoryRanking.Item it, String input) {
        req.input = input;
        return MemoryRanking.select(Collections.singletonList(it), req);
    }

    @Test public void oldFileReturnsMatchingFactAndKeepsTheOriginal() {
        MemoryRanking.Item it = legacy("# 工作记忆\n青柚计划的代号是紫杉742。\n- 邮件模板用青色。");
        MemoryRanking.Result first = ask(it, "青柚计划的代号是什么？");
        assertEquals(1, first.picks.size());
        assertTrue(first.picks.get(0).summary.contains("紫杉742"));
        assertTrue(first.block.contains(first.picks.get(0).summary));
        assertFalse(first.block.contains("青色"));
        assertEquals("工作记忆", it.summary);
        assertEquals(MemoryRanking.estimateTokens(first.block), first.totalTokens);
        assertTrue(first.totalTokens <= MemoryRanking.HARD_BUDGET);
    }

    @Test public void sameFileCanContributeDifferentFactsButNeverTheSameOneTwice() {
        MemoryRanking.Item it = legacy("# 工作记忆\n- 青柚计划代号是紫杉742\n- 出差报告用蓝色封面");
        String line = ask(it, "青柚计划代号").lines.get(0);
        String fragment = LegacyMemoryText.fingerprint(it, line);
        assertFalse(fragment.isEmpty());
        req.injected.put(MemoryRanking.injectionKey(it.id, fragment), it.revision);
        assertTrue(ask(it, "再说一下青柚计划代号").picks.isEmpty());
        MemoryRanking.Result next = ask(it, "出差报告用什么封面");
        assertTrue(next.block.contains("蓝色封面"));
        assertFalse(next.block.contains("紫杉742"));
        it.revision++;
        assertTrue(ask(it, "青柚计划代号").block.contains("紫杉742"));
    }

    @Test public void matchesLaterSectionsAndContinuation() {
        StringBuilder body = new StringBuilder("# 工作记忆\r\n");
        for (int i = 0; i < 500; i++) body.append("其他信息\r\n");
        body.append("## 青柚计划\r\n- 代号为紫杉742\r\n");
        MemoryRanking.Item it = legacy(body.toString());
        req.lastQuery = "青柚计划的代号";
        assertTrue(ask(it, "继续").block.contains("紫杉742"));
        assertTrue(ask(it, "天气怎么样").block.isEmpty());
    }

    @Test public void noHeadersOnlyAndNoMetadataSecretsOrCode() {
        MemoryRanking.Item it = legacy("---\ntitle: 青柚计划\n---\n# 青柚计划\n"
                + "<!-- 青柚计划旧值 -->\n~~~\n青柚计划旧值\n~~~\n青柚计划 password: example");
        assertTrue(ask(it, "青柚计划").block.isEmpty());
        assertTrue(ask(legacy("# 工作记忆"), "工作记忆").block.isEmpty());
    }

    @Test public void projectExclusionsAndBudgetsStillApply() {
        MemoryRanking.Item it = legacy("# 记录\n- 构建参数使用 arm64");
        it.scope = "project";
        it.projectId = "p";
        assertTrue(ask(it, "构建参数").block.isEmpty());
        req.projectId = "p";
        req.excluded.add(it.id);
        assertTrue(ask(it, "构建参数").block.isEmpty());
        req.excluded.clear();
        req.remaining = 10;
        assertTrue(ask(it, "构建参数").block.isEmpty());
        req.remaining = 1000;
        assertTrue(ask(it, "构建参数").block.contains("arm64"));
    }

    @Test public void manualNotesStillOnlyShareSummary() {
        MemoryRanking.Item it = legacy("工作记忆里有一条私密备注");
        it.source = "manual";
        MemoryRanking.Result result = ask(it, "工作记忆");
        assertFalse(result.block.contains("私密备注"));
        assertTrue(result.block.contains("工作记忆"));
    }
}
