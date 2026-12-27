package com.ljk.wbmobile;

import static org.junit.Assert.*;

import org.junit.Test;

public class PromptComposerTest {
    private static final String DEFAULT_MARKER = "你是运行在 Android 手机上的 WorkBuddy 助手。用用户的语言直接解决当前问题。";

    private static int count(String text, String sub) {
        int n = 0, i = 0;
        while ((i = text.indexOf(sub, i)) >= 0) {
            n++;
            i += sub.length();
        }
        return n;
    }

    private static PromptEnv env(boolean mem, int level, String levelName, int privUid, boolean adb) {
        PromptEnv e = new PromptEnv();
        e.updatedAt = "2026-12-27T01:30:00+08:00";
        e.versionName = "2.0.0-alpha83";
        e.androidRelease = "16";
        e.sdkInt = 36;
        e.uid = 10234;
        e.level = level;
        e.levelName = levelName;
        e.privUid = privUid;
        e.mode = "auto";
        e.cwd = "/sdcard";
        e.home = "/data/user/0/com.ljk.wbmobile/files/home";
        e.allFiles = false;
        e.sdcardWritable = false;
        e.rootAvailable = level == Priv.ROOT;
        e.shizukuInstalled = true;
        e.shizukuAlive = level == Priv.SHIZUKU_SHELL || level == Priv.SHIZUKU_ROOT;
        e.shizukuGranted = e.shizukuAlive;
        e.shizukuUid = level == Priv.SHIZUKU_ROOT ? 0 : 2000;
        e.shizukuVersion = 13;
        e.adbConnected = adb;
        e.adbState = adb ? "已连接" : "未连接";
        e.vscreenAvailable = level != Priv.APP;
        e.vscreenRunning = false;
        e.memoryEnabled = mem;
        return e;
    }

    @Test public void defaultModeHasFixedLayersEnvAndBehavior() {
        PromptComposer.Layered l = PromptComposer.compose(
                env(false, Priv.APP, "应用自身", 10234, false), false, "default", "ignored-custom");
        String p = l.effective;
        assertTrue(p.contains("<wb_core>"));
        assertTrue(p.contains("<wb_tools>"));
        assertTrue(p.contains("<wb_runtime_environment"));
        assertTrue(p.contains("<wb_behavior mode=\"default\">"));
        assertTrue(p.contains("当前实际特权通道: 应用自身"));
        assertTrue(p.contains("uid=10234"));
        assertTrue(p.contains("工作目录: /sdcard"));
        assertTrue(p.contains("所有文件访问=否"));
        assertTrue(p.contains("虚拟屏: 不可用"));
        assertFalse(p.contains("<wb_memory_rules>\n"));
        assertFalse(p.contains("ignored-custom"));
        // 默认 1 次，自定义 0 次
        assertEquals(1, count(p, DEFAULT_MARKER));
        assertEquals(0, count(p, "MY_CUSTOM_RULE"));
        assertTrue(p.contains("按计划执行"));
        assertTrue(p.contains("未回复不等于委托"));
        assertTrue(p.contains("普通读取失败时，先判断是路径、文件类型、权限还是连接问题"));
    }

    @Test public void environmentReflectsPrivilegeAndStorageAndVScreen() {
        PromptEnv e = env(false, Priv.ADB, "无线ADB（shell）", 2000, true);
        e.allFiles = true;
        e.sdcardWritable = true;
        e.vscreenAvailable = true;
        e.vscreenRunning = true;
        PromptComposer.Layered l = PromptComposer.compose(e, false, "default", "");
        String p = l.effective;
        assertTrue(p.contains("当前实际特权通道: 无线ADB（shell）（通道 uid=2000）"));
        assertTrue(p.contains("所有文件访问=是"));
        assertTrue(p.contains("无线ADB=已连接"));
        assertTrue(p.contains("虚拟屏: 可用"));
        assertTrue(p.contains("服务=运行中"));
        assertTrue(p.contains("root=不可用"));
    }

    @Test public void appendIsDefaultOncePlusCustomOnceAndReplaceIsCustomOnly() {
        PromptEnv e = env(true, Priv.SHIZUKU_SHELL, "Shizuku（shell）", 2000, false);
        PromptComposer.Layered ap = PromptComposer.compose(e, true, "append", "MY_CUSTOM_RULE\n  保留前导缩进");
        assertEquals(1, count(ap.effective, DEFAULT_MARKER));
        assertEquals(1, count(ap.effective, "MY_CUSTOM_RULE"));
        assertTrue(ap.effective.contains("<wb_user_append>\nMY_CUSTOM_RULE\n  保留前导缩进\n</wb_user_append>"));
        assertTrue(ap.effective.contains("<wb_memory_rules>\n"));
        assertTrue(ap.effective.contains("wb_memory"));

        PromptComposer.Layered rp = PromptComposer.compose(e, true, "replace", "MY_CUSTOM_RULE\n  保留前导缩进");
        assertEquals(0, count(rp.effective, DEFAULT_MARKER));
        assertFalse(rp.effective.contains("计划确认后，不必逐条命令索取确认"));
        assertEquals(1, count(rp.effective, "MY_CUSTOM_RULE"));
        assertTrue(rp.effective.contains("<wb_behavior mode=\"replace\">\nMY_CUSTOM_RULE\n  保留前导缩进\n</wb_behavior>"));
        // 替换模式仍保留必要固定层与授权/手机工具说明
        assertTrue(rp.effective.contains("<wb_core>"));
        assertTrue(rp.effective.contains("<wb_tools>"));
        assertTrue(rp.effective.contains("<wb_runtime_environment"));
        assertTrue(rp.effective.contains("<wb_memory_rules>\n"));
        assertTrue(rp.effective.contains("不得自动申请 root"));
        assertTrue(rp.effective.contains("priv"));
        assertTrue(rp.effective.contains("当前实际特权通道: Shizuku（shell）"));
    }

    @Test public void blankReplaceNeverSilentlyRestoresDefault() {
        PromptEnv e = env(true, Priv.APP, "应用自身", 10234, false);
        PromptComposer.Layered r = PromptComposer.compose(e, true, "replace", "   ");
        assertEquals(0, count(r.effective, DEFAULT_MARKER));
        assertTrue(r.effective.contains("<wb_behavior mode=\"replace\">"));
        PromptComposer.Layered ap = PromptComposer.compose(e, true, "append", "   ");
        assertEquals(1, count(ap.effective, DEFAULT_MARKER));
        assertFalse(ap.effective.contains("<wb_user_append>"));
    }

    @Test public void memoryToggleControlsRulesAndEnvConsistently() {
        PromptEnv e = env(true, Priv.APP, "应用自身", 10234, false);
        PromptComposer.Layered on = PromptComposer.compose(e, true, "default", "");
        assertTrue(on.effective.contains("<wb_memory_rules>\n"));
        assertTrue(on.effective.contains("智能记忆: 已开启"));
        PromptEnv e2 = env(false, Priv.APP, "应用自身", 10234, false);
        PromptComposer.Layered off = PromptComposer.compose(e2, false, "default", "");
        assertFalse(off.effective.contains("<wb_memory_rules>\n"));
        assertTrue(off.effective.contains("智能记忆: 未开启"));
        assertTrue(PromptComposer.estimateTokens("中文四个字abcd") >= 6);
        assertEquals(0, PromptComposer.estimateTokens(""));
    }

    @Test public void fixedProtocolExplainsNoPrivilegeAndFileFailureFallback() {
        PromptEnv e = env(false, Priv.APP, "应用自身", 10234, false);
        PromptComposer.Layered l = PromptComposer.compose(e, false, "replace", "custom");
        String p = l.effective;
        assertTrue(p.contains("普通 Bash 命令默认都以「应用自身 uid」运行"));
        assertTrue(p.contains("am pm settings cmd dumpsys input screencap screenrecord wm svc content appops priv"));
        assertTrue(p.contains("priv '<完整 shell 脚本>'"));
        assertTrue(p.contains("EACCES/EPERM"));
        assertTrue(p.contains("虚拟屏需要 root、Shizuku 或已连接的无线 ADB"));
        assertTrue(p.contains("不得自动申请 root、Shizuku 或无线 ADB"));
        // 计划确认协议属于固定工具层：替换模式同样保留
        assertTrue(p.contains("任务计划确认（应用强制拦截）"));
        assertTrue(p.contains("AskUserQuestion"));
        assertTrue(p.contains("按计划执行"));
        assertTrue(p.contains("你来决定"));
        assertTrue(p.contains("先不做"));
        assertTrue(p.contains("关闭弹窗、切后台、未回复都不视为同意"));
        // 进度与两步无进展暂停属于固定层：替换模式也必须保留
        assertTrue(p.contains("执行进度与无进展暂停"));
        assertTrue(p.contains("连续两次同类失败"));
        assertTrue(p.contains("WB_PLAN"));
        assertTrue(p.contains("wb:plan:approve"));
    }

    @Test public void replaceModeKeepsProgressAndScopeChangeRules() {
        PromptEnv e = env(false, Priv.APP, "应用自身", 10234, false);
        String replaced = PromptComposer.compose(e, false, "replace", "只回答简短").effective;
        assertTrue(replaced.contains("执行进度与无进展暂停"));
        assertTrue(replaced.contains("连续两次同类失败"));
        assertTrue(replaced.contains("其它超出已确认计划的影响"));
        assertTrue(replaced.contains("WB_PLAN"));
        assertTrue(replaced.contains("只回答简短"));
        assertFalse(replaced.contains(DEFAULT_MARKER));
    }

    @Test public void externalNeutralPromptHasNoPersonalOrPlanCardContent() {
        PromptEnv e = env(true, Priv.ADB, "无线ADB（shell）", 2000, true);
        PromptComposer.Layered ex = PromptComposer.composeExternal(e);
        String p = ex.effective;
        assertTrue(p.contains("外部接口模式"));
        assertTrue(p.contains("执行进度与无进展暂停"));
        assertTrue(p.contains("<wb_behavior mode=\"external\">"));
        assertFalse(p.contains(DEFAULT_MARKER));
        assertFalse(p.contains("<wb_memory_rules>"));
        assertFalse(p.contains("任务计划确认（应用强制拦截）"));
        assertFalse(p.contains("WB_PLAN"));
        assertTrue(p.contains("智能记忆: 未开启"));
        assertTrue(p.contains("当前实际特权通道: 无线ADB（shell）"));
    }

    @Test public void passiveRootStateIsShownAsUnchecked() {
        PromptEnv e = env(false, Priv.APP, "应用自身", 10234, false);
        e.rootChecked = false;
        e.rootAvailable = false;
        String p = PromptComposer.compose(e, false, "default", "").effective;
        assertTrue(p.contains("root=未检查"));
        assertFalse(p.contains("root=不可用"));
    }
}
