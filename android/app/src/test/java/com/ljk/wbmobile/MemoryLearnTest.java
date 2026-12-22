package com.ljk.wbmobile;

import static org.junit.Assert.*;

import java.util.List;
import org.junit.Test;

/** 第二阶段自动学习的本地规则：候选生成、范围、去噪、成功证据与敏感标记。 */
public class MemoryLearnTest {

    private static MemoryLearn.Input in(String text) {
        MemoryLearn.Input i = new MemoryLearn.Input();
        i.text = text;
        return i;
    }

    @Test public void explicitRememberCreatesPrefCandidate() {
        List<MemoryLearn.Candidate> cs = MemoryLearn.analyze(in("以后打包只要 ARM64"));
        assertEquals(1, cs.size());
        MemoryLearn.Candidate c = cs.get(0);
        assertEquals("pref", c.type);
        assertEquals("user", c.scope);
        assertTrue(c.summary.contains("ARM64"));
        assertTrue(c.reason.contains("长期偏好") || c.reason.contains("记住"));
    }

    @Test public void explicitRememberInProjectSessionScopesToProject() {
        MemoryLearn.Input i = in("以后打包只要 ARM64");
        i.projectId = "p_1";
        List<MemoryLearn.Candidate> cs = MemoryLearn.analyze(i);
        assertEquals(1, cs.size());
        assertEquals("project", cs.get(0).scope);
    }

    @Test public void rememberCueIsStrippedFromSummary() {
        List<MemoryLearn.Candidate> cs = MemoryLearn.analyze(in("请记住：报告一律用 Word 格式"));
        assertEquals(1, cs.size());
        assertEquals("报告一律用 Word 格式", cs.get(0).summary);
    }

    @Test public void casualFutureTalkDoesNotBecomeCandidate() {
        assertTrue(MemoryLearn.analyze(in("以后再说吧")).isEmpty());
        assertTrue(MemoryLearn.analyze(in("下次吧")).isEmpty());
        assertTrue(MemoryLearn.analyze(in("今天天气不错，挺好的")).isEmpty());
    }

    @Test public void correctionCreatesCandidate() {
        List<MemoryLearn.Candidate> cs = MemoryLearn.analyze(in("不对，应该用 ARM64，不要用 x86 了"));
        assertEquals(1, cs.size());
        assertEquals("pref", cs.get(0).type);
        assertTrue(cs.get(0).reason.contains("纠正"));
    }

    @Test public void pureEmotionCorrectionWithoutFixIsIgnored() {
        assertTrue(MemoryLearn.analyze(in("不对")).isEmpty());
    }

    @Test public void projectDecisionNeedsBoundProject() {
        MemoryLearn.Input i = in("决定用 /api/v2 作为接口前缀");
        assertTrue(MemoryLearn.analyze(i).isEmpty());
        i.projectId = "p_1";
        List<MemoryLearn.Candidate> cs = MemoryLearn.analyze(i);
        assertEquals(1, cs.size());
        assertEquals("project", cs.get(0).type);
        assertEquals("project", cs.get(0).scope);
        assertTrue(cs.get(0).reason.contains("项目决定"));
    }

    @Test public void repeatedPreferenceInRecentConversation() {
        MemoryLearn.Input i = in("报告必须用 Word 格式");
        i.recent.add("报告必须用 Word 格式交付");
        List<MemoryLearn.Candidate> cs = MemoryLearn.analyze(i);
        assertEquals(1, cs.size());
        assertTrue(cs.get(0).reason.contains("重复偏好"));
    }

    @Test public void looksPreferenceAndSignal() {
        assertTrue(MemoryLearn.looksPreference("报告必须用 Word 格式"));
        assertFalse(MemoryLearn.looksPreference("今天天气不错"));
        assertEquals(MemoryLearn.signal("报告必须用 Word 格式！"), MemoryLearn.signal("报告必须用word格式"));
    }

    @Test public void recognitionWordsAreNotMistakenForPreference() {
        // “识别/特别”里的“别”不能当成偏好词
        assertFalse(MemoryLearn.looksPreference("先重新识别当前界面再按步骤操作"));
        assertTrue(MemoryLearn.analyze(in("按经验记忆 #m_1 执行：把设置页的深色模式打开")).isEmpty());
    }

    @Test public void successEvidenceCreatesExpCandidateWithSemanticSteps() {
        MemoryLearn.Input i = in("好了");
        i.prevHadTools = true;
        i.prevToolsOk = true;
        i.prevGoal = "帮我把设置页的深色模式打开";
        i.prevSteps.add("点击(120, 480) 打开设置");
        i.prevSteps.add("找到深色模式开关并打开");
        List<MemoryLearn.Candidate> cs = MemoryLearn.analyze(i);
        assertEquals(1, cs.size());
        MemoryLearn.Candidate c = cs.get(0);
        assertEquals("exp", c.type);
        assertEquals("帮我把设置页的深色模式打开", c.goal);
        assertTrue(c.steps.contains("按语义定位"));
        assertFalse(c.steps.contains("480"));
        assertTrue(c.successCriteria.contains("好了"));
        assertTrue(c.reason.contains("成功"));
    }

    @Test public void confirmWithoutToolEvidenceIsIgnored() {
        assertTrue(MemoryLearn.analyze(in("好了")).isEmpty());
        MemoryLearn.Input i = in("好了");
        i.prevHadTools = true;
        i.prevToolsOk = false; // 上一轮有失败步骤 → 不算成功证据
        i.prevGoal = "改一下设置";
        i.prevSteps.add("打开设置");
        assertTrue(MemoryLearn.analyze(i).isEmpty());
    }

    @Test public void sensitiveOperationIsFlaggedOnExpCandidate() {
        MemoryLearn.Input i = in("成功了");
        i.prevHadTools = true;
        i.prevToolsOk = true;
        i.prevGoal = "把那个文件删除掉";
        i.prevSteps.add("点击删除按钮");
        List<MemoryLearn.Candidate> cs = MemoryLearn.analyze(i);
        assertEquals(1, cs.size());
        assertTrue(cs.get(0).reason.contains("敏感操作"));
    }

    @Test public void secretTextNeverBecomesCandidate() {
        assertTrue(MemoryLearn.analyze(in("记住我的验证码是 123456")).isEmpty());
        assertTrue(MemoryLearn.analyze(in("以后 token=abcd1234efgh 就用这个")).isEmpty());
    }

    @Test public void longCommandAndEmptyTextAreIgnored() {
        assertTrue(MemoryLearn.analyze(in("/compact")).isEmpty());
        assertTrue(MemoryLearn.analyze(in("")).isEmpty());
        StringBuilder sb = new StringBuilder("以后");
        for (int k = 0; k < 600; k++) sb.append("好");
        assertTrue(MemoryLearn.analyze(in(sb.toString())).isEmpty());
    }

    @Test public void similarityIsSymmetricAndReasonable() {
        assertTrue(MemoryLearn.similarity("报告必须用 Word 格式", "报告必须用 Word 格式交付") >= 0.55);
        assertTrue(MemoryLearn.similarity("今天天气不错", "以后打包只要 ARM64") < 0.2);
        assertEquals(1.0, MemoryLearn.similarity("一样的话", "一样的话"), 0.0001);
    }

    @Test public void interposedNegationsProduceNoCandidates() {
        for (String t : new String[]{
                "不要把刚才说的记下来", "别把我说的记住", "我不希望你记住这件事",
                "千万别把我刚才说的记下来", "这段对话不要保存到记忆里", "下次别用记忆回答我",
                "以后不要把刚才说的这些内容记下来", "请不要把我刚才说的密码记下来"}) {
            assertTrue(t, MemoryLearn.analyze(in(t)).isEmpty());
        }
        // “特别记录一下…”不是否定，不应被误判
        assertTrue(MemoryLearn.analyze(in("特别记录一下以后打包只用 ARM64")).size() >= 1);
    }

    @Test public void explicitPrivacyWinsOverRememberAndCorrectionCues() {
        MemoryLearn.Input in = new MemoryLearn.Input();
        in.text = "这次不要记住，下次打包优先使用测试签名";
        org.junit.Assert.assertTrue(MemoryLearn.analyze(in).isEmpty());
        in.text = "请记住，以后不要再生成另外的签名文件";
        org.junit.Assert.assertFalse(MemoryLearn.analyze(in).isEmpty());
    }
}
