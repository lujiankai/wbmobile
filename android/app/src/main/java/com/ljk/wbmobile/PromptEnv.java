package com.ljk.wbmobile;

/** 一次运行环境快照的纯数据对象，不依赖 Android，便于 JVM 单测。 */
final class PromptEnv {
    String updatedAt = "";
    String versionName = "";
    String androidRelease = "";
    int sdkInt = 0;
    int uid = 0;
    int level = 0; // 0 = APP；由 Java 侧填 Priv 通道档位
    String levelName = "";
    int privUid = 0;
    String mode = "auto";
    String cwd = "/sdcard";
    String home = "";
    boolean allFiles = false;
    boolean sdcardWritable = false;
    boolean rootAvailable = false;
    /** 是否真的探测过 root；被动读取环境时保持 false，避免打开面板就弹 su 授权。 */
    boolean rootChecked = true;
    boolean shizukuInstalled = false;
    boolean shizukuAlive = false;
    boolean shizukuGranted = false;
    int shizukuUid = -1;
    int shizukuVersion = -1;
    boolean adbConnected = false;
    String adbState = "";
    boolean vscreenAvailable = false;
    boolean vscreenRunning = false;
    boolean memoryEnabled = false;

    /** 不含 updatedAt 的环境签名，用于判断环境是否真的变化。 */
    String signature() {
        return versionName + "|" + androidRelease + "|" + sdkInt + "|" + uid + "|" + level + "|"
                + levelName + "|" + privUid + "|" + mode + "|" + cwd + "|" + home + "|"
                + allFiles + "|" + sdcardWritable + "|" + rootAvailable + "|" + rootChecked + "|" + shizukuInstalled + "|"
                + shizukuAlive + "|" + shizukuGranted + "|" + shizukuUid + "|" + shizukuVersion + "|"
                + adbConnected + "|" + adbState + "|" + vscreenAvailable + "|" + vscreenRunning + "|" + memoryEnabled;
    }

    boolean fingerprintEquals(PromptEnv o) {
        if (o == null) return false;
        return eq(versionName, o.versionName) && eq(androidRelease, o.androidRelease)
                && sdkInt == o.sdkInt && uid == o.uid && level == o.level
                && eq(levelName, o.levelName) && privUid == o.privUid && eq(mode, o.mode)
                && eq(cwd, o.cwd) && eq(home, o.home) && allFiles == o.allFiles
                && sdcardWritable == o.sdcardWritable && rootAvailable == o.rootAvailable
                && rootChecked == o.rootChecked
                && shizukuInstalled == o.shizukuInstalled && shizukuAlive == o.shizukuAlive
                && shizukuGranted == o.shizukuGranted && shizukuUid == o.shizukuUid
                && shizukuVersion == o.shizukuVersion && adbConnected == o.adbConnected
                && eq(adbState, o.adbState) && vscreenAvailable == o.vscreenAvailable
                && vscreenRunning == o.vscreenRunning && memoryEnabled == o.memoryEnabled;
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }
}
