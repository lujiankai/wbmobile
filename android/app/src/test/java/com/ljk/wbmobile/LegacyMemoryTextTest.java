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

    @Test public void pointerToFileIsNotAMemoryFact() {
        String question = "你这工具记忆在哪里";
        MemoryRanking.Item idx = legacy("# 工具记忆\n- [本机工具链/构建环境](reference_toolchain.md)");
        assertTrue(ask(idx, question).block.isEmpty());
        MemoryRanking.Item real = legacy("# 本机工具链/构建环境\n- 设备使用 Termux 和 JDK 17。\n- 发票请寄往公司。");
        String block = ask(real, question).block;
        assertTrue(block.contains("Termux"));
        assertFalse(block.contains("发票"));
        assertFalse(block.contains(".md"));
        String mixed = ask(legacy("- [本机工具链](reference.md) 使用 JDK 17。"), "本机工具链").block;
        assertTrue(mixed.contains("JDK 17"));
        assertFalse(mixed.contains("reference.md"));
    }

    @Test public void manualBodyOptInOnlySharesRelevantPassage() {
        MemoryRanking.Item it = legacy("本机工具链依赖 JDK 17。\n发票资料在邮箱里。");
        it.source = "manual";
        it.summary = "开发环境";
        it.shareBody = false;
        assertTrue(ask(it, "本机工具链").picks.isEmpty());
        it.shareBody = true;
        String line = ask(it, "本机工具链").picks.get(0).line;
        assertTrue(line.contains("JDK 17"));
        assertTrue(line.contains("开发环境"));
        assertFalse(line.contains("发票"));
        req.injected.put(MemoryRanking.injectionKey(it.id, LegacyMemoryText.fingerprint(it, line)), it.revision);
        assertEquals(1, ask(it, "本机工具链").previous.size());
        assertTrue(ask(it, "发票资料").block.contains("邮箱"));
        it.shareBody = false;
        assertTrue(ask(it, "发票资料").picks.isEmpty());
    }

    @Test public void repeatedPickRequiresExplicitChoiceAndBudget() {
        MemoryRanking.Item it = legacy("本机工具链采用 Termux。");
        String line = ask(it, "工具链").picks.get(0).line;
        req.injected.put(MemoryRanking.injectionKey(it.id, LegacyMemoryText.fingerprint(it, line)), it.revision);
        MemoryRanking.Result second = ask(it, "你这工具记忆在哪里");
        assertEquals(1, second.previous.size());
        assertTrue(second.picks.isEmpty());
        assertEquals(0, second.totalTokens);
        req.repeat.add(it.id);
        MemoryRanking.Result manual = ask(it, "你这工具记忆在哪里");
        assertTrue(manual.picks.get(0).repeated);
        assertTrue(manual.previous.isEmpty());
        assertTrue(manual.block.contains("Termux"));
        req.remaining = manual.totalTokens - 1;
        assertTrue(ask(it, "工具链").picks.isEmpty());
        req.remaining = 1000;
        req.excluded.add(it.id);
        assertTrue(ask(it, "工具链").picks.isEmpty());
    }

    @Test public void explicitExperienceCanBeSelectedTwice() {
        MemoryRanking.Item it = legacy("本机备注");
        it.type = "exp";
        it.source = "manual";
        req.experienceId = it.id;
        req.injected.put(it.id, it.revision);
        MemoryRanking.Pick p = ask(it, "按上次操作").picks.get(0);
        assertTrue(p.repeated);
        assertTrue(p.reasons.contains("手动选择"));
        assertFalse(p.line.contains("本机备注"));
    }

    @Test public void topicInSummaryOrImportedFilenameCanIdentifyBodyWithoutRepeatingKeywords() {
        MemoryRanking.Item it = legacy("已安装 Termux 和 JDK 17。\n发票寄往公司。");
        it.tags = "reference_toolchain";
        String q = "你这工具记忆在哪里";
        assertTrue(ask(it, q).block.contains("Termux"));
        assertFalse(ask(it, q).block.contains("发票"));
        it.source = "manual";
        it.shareBody = true;
        it.summary = "本机工具链";
        it.tags = "";
        assertTrue(ask(it, q).block.contains("JDK 17"));
        assertFalse(ask(it, q).block.contains("发票"));
        it.shareBody = false;
        assertFalse(ask(it, q).block.contains("Termux"));
        it.summary = "[本机工具链](reference_toolchain.md)";
        assertTrue(ask(it, q).picks.isEmpty());
        assertTrue(ask(legacy("# 工作记忆\n只给发票抬头用。"), q).picks.isEmpty());
    }
}
