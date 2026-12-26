package com.ljk.wbmobile;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.util.Log;
import com.ljk.wbmobile.adb.AdbDaemon;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import rikka.shizuku.Shizuku;

/* loaded from: classes.dex */
public final class Priv {
    static final int APP = 0;
    /** 第 4 档：无线 ADB（uid 2000 shell），不需要 root / Shizuku */
    static final int ADB = 4;
    static final String K_LEVEL = "priv_level";
    static final String K_MODE = "priv_mode";
    static final String K_ROOT_OK = "root_ok";
    static final int ROOT = 3;
    static final String SHIZUKU_PKG = "moe.shizuku.privileged.api";
    static final int SHIZUKU_ROOT = 2;
    static final int SHIZUKU_SHELL = 1;
    private static final long SU_TIMEOUT_MS = 8000;
    private static final String TAG = "WbPriv";
    private static volatile String suPath;
    private static final String[] SU_CANDIDATES = {"/product/bin/su", "/debug_ramdisk/su", "/system/bin/su", "/system/xbin/su", "/sbin/su", "/data/adb/ksu/bin/su", "/data/adb/ap/bin/su", "su"};
    private static int cachedLevel = -1;
    private static volatile long rootCheckedAt = 0;
    private static volatile boolean rootCached = false;

    private Priv() {
    }

    static String name(int i) {
        switch (i) {
            case SHIZUKU_SHELL /* 1 */:
                return "Shizuku（shell）";
            case SHIZUKU_ROOT /* 2 */:
                return "Shizuku（root）";
            case ROOT /* 3 */:
                return "Root";
            case ADB /* 4 */:
                // ★ 以前漏了这个分支，level=4（无线 ADB）落进 default，
                //   面板显示成「应用自身」——明明连着 ADB 拿了 shell 特权，
                //   却看着像没特权，主人根本没法判断能不能用。
                return "无线ADB（shell）";
            default:
                return "应用自身";
        }
    }

    static String mode(Context context) {
        return sp(context).getString(K_MODE, "auto");
    }

    static void setMode(Context context, String str) {
        sp(context).edit().putString(K_MODE, str).commit();
        cachedLevel = -1;
        rootCheckedAt = 0;
    }

    static int level(Context context) {
        if (cachedLevel >= 0) {
            return cachedLevel;
        }
        int detect = detect(context);
        cachedLevel = detect;
        return detect;
    }

    static int levelNoProbe(Context context) {
        if (cachedLevel >= 0) {
            return cachedLevel;
        }
        return "app".equals(mode(context)) ? APP : sp(context).getInt(K_LEVEL, APP);
    }

    static int uid(Context context) {
        return uidFor(level(context));
    }

    /** 当前实际通道执行命令时的 uid（应用自身返回本应用 uid）。 */
    static int uidFor(int level) {
        switch (level) {
            case ROOT:
            case SHIZUKU_ROOT:
                return 0;
            case ADB:
            case SHIZUKU_SHELL:
                return 2000;
            default:
                return android.os.Process.myUid();
        }
    }

    static int shizukuUid() {
        try {
            if (shizukuAlive()) {
                return Shizuku.getUid();
            }
            return -1;
        } catch (Throwable th) {
            return -1;
        }
    }

    static boolean canRunEngine(int i) {
        return true;
    }

    private static int detect(Context context) {
        String mode = mode(context);
        if ("app".equals(mode)) {
            return save(context, APP);
        }
        if ("adb".equals(mode)) {
            return save(context, adbConnected(context) ? ADB : APP);
        }
        if ("root".equals(mode)) {
            return save(context, probeRoot() ? ROOT : APP);
        }
        if ("shizuku".equals(mode)) {
            return save(context, shizukuLevel(context));
        }
        int shizukuLevel = shizukuLevel(context);
        if (shizukuLevel != 0) {
            return save(context, shizukuLevel);
        }
        if (!sp(context).contains(K_ROOT_OK)) {
            boolean probeRoot = probeRoot();
            sp(context).edit().putBoolean(K_ROOT_OK, probeRoot).commit();
            if (probeRoot) {
                return save(context, ROOT);
            }
        } else if (sp(context).getBoolean(K_ROOT_OK, false) && probeRoot()) {
            return save(context, ROOT);
        }
        // 没有 root、没有 Shizuku 时，看无线 ADB 通不通：通了就是 shell 权限
        if (adbConnected(context)) {
            return save(context, ADB);
        }
        return save(context, APP);
    }

    private static int save(Context context, int i) {
        sp(context).edit().putInt(K_LEVEL, i).commit();
        return i;
    }

    /** 缓存失效：特权通道状态变了（root 拿到了、ADB 连上/断开）时调 */
    public static void reset() {
        cachedLevel = -1;
    }

    static boolean probeRoot() {
        return probeRoot(false);
    }

    /** force=true 用于「启用 root」或显式重试：清掉 su 路径缓存并立即探测。 */
    static boolean probeRoot(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - rootCheckedAt < 8000) {
            return rootCached;
        }
        if (force) suPath = null;
        String findSu = findSu();
        boolean ok = false;
        if (findSu == null) {
            Log.w(TAG, "没找到可用的 su");
        } else {
            ok = probeWith(findSu);
        }
        rootCached = ok;
        rootCheckedAt = now;
        return ok;
    }

    private static String findSu() {
        if (suPath != null) {
            if (suPath.isEmpty()) {
                return null;
            }
            return suPath;
        }
        String[] strArr = SU_CANDIDATES;
        int length = strArr.length;
        for (int i = APP; i < length; i += SHIZUKU_SHELL) {
            String str = strArr[i];
            Log.i(TAG, "试 su：" + str);
            if (probeWith(str)) {
                suPath = str;
                Log.i(TAG, "可用 su：" + str);
                return str;
            }
        }
        suPath = "";
        Log.w(TAG, "所有候选路径都拿不到 root");
        return null;
    }

    private static boolean probeWith(String str) {
        Process process = null;
        try {
            Process start = new ProcessBuilder(str, "-c", "id -u").redirectErrorStream(true).start();
            if (!start.waitFor(SU_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                start.destroy();
                Log.w(TAG, str + " 超时（授权框没点？）");
                if (start != null) {
                    try {
                        start.destroy();
                    } catch (Throwable th) {
                    }
                }
                return false;
            }
            String trim = readAll(start.getInputStream()).trim();
            boolean endsWith = trim.endsWith("0");
            if (!endsWith) {
                Log.w(TAG, str + " 返回：" + trim);
            }
            if (start != null) {
                try {
                    start.destroy();
                } catch (Throwable th2) {
                }
            }
            return endsWith;
        } catch (Throwable th3) {
            try {
                Log.w(TAG, str + " 执行失败：" + th3);
                return false;
            } finally {
                if (APP != 0) {
                    try {
                        process.destroy();
                    } catch (Throwable th4) {
                    }
                }
            }
        }
    }

    static boolean enableRoot(Context context) {
        boolean probeRoot = probeRoot(true);
        sp(context).edit().putBoolean(K_ROOT_OK, probeRoot).commit();
        if (probeRoot) {
            setMode(context, "root");
        }
        return probeRoot;
    }

    static boolean shizukuInstalled(Context context) {
        try {
            context.getPackageManager().getPackageInfo("moe.shizuku.privileged.api", APP);
            return true;
        } catch (Throwable th) {
            return false;
        }
    }

    static boolean shizukuAlive() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable th) {
            return false;
        }
    }

    static boolean shizukuGranted() {
        try {
            if (Shizuku.pingBinder()) {
                return Shizuku.checkSelfPermission() == 0;
            }
            return false;
        } catch (Throwable th) {
            return false;
        }
    }

    static int shizukuVersion() {
        try {
            if (shizukuAlive()) {
                return Shizuku.getVersion();
            }
            return -1;
        } catch (Throwable th) {
            return -1;
        }
    }

    static boolean requestShizuku(int i) {
        try {
            if (!Shizuku.pingBinder() || Shizuku.isPreV11()) {
                return false;
            }
            Shizuku.requestPermission(i);
            return true;
        } catch (Throwable th) {
            return false;
        }
    }

    private static int shizukuLevel(Context context) {
        if (!shizukuAlive() || !shizukuGranted()) {
            return APP;
        }
        try {
            return Shizuku.getUid() == 0 ? SHIZUKU_ROOT : SHIZUKU_SHELL;
        } catch (Throwable th) {
            return APP;
        }
    }

    static boolean hasPrivileged() {
        if (shizukuAlive() && shizukuGranted()) {
            return true;
        }
        return probeRoot();
    }

    /** 当前按启动方式实际可用的特权通道（与命令执行、面板一致）。 */
    static boolean hasPrivileged(Context context) {
        return level(context) != APP;
    }

    static boolean adbConnected(Context context) {
        try {
            return AdbDaemon.get(context).isConnected();
        } catch (Throwable th) {
            return false;
        }
    }

    static String privChannelName() {
        if (shizukuAlive() && shizukuGranted()) {
            try {
                return Shizuku.getUid() == 0 ? "Shizuku（root）" : "Shizuku（shell）";
            } catch (Throwable th) {
            }
        }
        if (probeRoot()) {
            return "Root";
        }
        return "无";
    }

    static Process execPriv(Context context, String str) throws Exception {
        return dispatch(context, level(context), str, null);
    }

    /** 需要 shell/system 域权限的操作：所有入口统一按 level()（受启动方式约束）选择实际通道。 */
    static Process execSystem(Context context, String str) throws Exception {
        return dispatch(context, level(context), str, null);
    }

    /** 是否有可用的非应用自身通道（受启动方式约束）；虚拟屏需要该条件。 */
    static boolean canSystem(Context context) {
        return level(context) != APP;
    }

    static Process execShell(Context context, String str) throws Exception {
        return dispatch(context, level(context), str, null);
    }

    static Process exec(Context context, String str, File file) throws Exception {
        return dispatch(context, level(context), str, file);
    }

    /** 统一分发：面板显示的通道就是这里实际使用的通道。 */
    private static Process dispatch(Context context, int level, String str, File file) throws Exception {
        switch (level) {
            case ROOT: {
                ProcessBuilder pb = new ProcessBuilder((suPath == null || suPath.isEmpty()) ? "su" : suPath, "-c", str);
                if (file != null) pb.directory(file);
                pb.redirectErrorStream(true);
                return pb.start();
            }
            case SHIZUKU_ROOT:
            case SHIZUKU_SHELL:
                return shizukuExec(str, file);
            case ADB:
                return AdbDaemon.get(context).exec(str);
            default: {
                ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c", str);
                if (file != null) pb.directory(file);
                pb.redirectErrorStream(true);
                return pb.start();
            }
        }
    }

    /**
     * 以应用自身身份执行脚本。
     * 引擎启动固定走这里：引擎跑在 app uid，HOME 属主就不会在
     * root / shell / app 三种身份之间来回变，登录态和工具链文件不会再"换档即失效"。
     */
    static Process execApp(String str) throws Exception {
        ProcessBuilder processBuilder = new ProcessBuilder("/system/bin/sh", "-c", str);
        processBuilder.redirectErrorStream(true);
        return processBuilder.start();
    }

    /**
     * 修一次 HOME 的属主/权限。
     * 老装机上引擎以 root 跑过，home/.codebuddy 里的账号凭证会被 root 占住，
     * 之后降级成应用身份时引擎既读不到也写不进，表现就是"一直未登录"。
     * 只有 root / Shizuku(root) 能把文件 chown 给应用，其它档直接跳过。
     */
    static void repairHome(Context context, int i, File file) {
        if (i != ROOT && i != SHIZUKU_ROOT) {
            return;
        }
        try {
            String uid = String.valueOf(android.os.Process.myUid());
            String path = file.getAbsolutePath();
            execPriv(context, "chown -R " + uid + ":" + uid + " '" + path + "' 2>/dev/null; chmod -R u+rwX '" + path + "' 2>/dev/null");
        } catch (Throwable th) {
            Log.w(TAG, "修 HOME 属主失败：" + th);
        }
    }

    static boolean waitFor(final Process process, long j) {
        if (process == null) {
            return false;
        }
        final CountDownLatch countDownLatch = new CountDownLatch(SHIZUKU_SHELL);
        Thread thread = new Thread(new Runnable() { // from class: com.ljk.wbmobile.Priv.0
            @Override // java.lang.Runnable
            public final void run() {
                Priv.lambda$waitFor$0(process, countDownLatch);
            }
        }, "wb-wait");
        thread.setDaemon(true);
        thread.start();
        try {
            return countDownLatch.await(j, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    static /* synthetic */ void lambda$waitFor$0(Process process, CountDownLatch countDownLatch) {
        try {
            process.waitFor();
        } catch (Throwable th) {
        }
        countDownLatch.countDown();
    }

    private static Process shizukuExec(String str, File file) throws Exception {
        Method declaredMethod = Shizuku.class.getDeclaredMethod("newProcess", String[].class, String[].class, String.class);
        declaredMethod.setAccessible(true);
        try {
            // ★ 必须显式给 PATH：Shizuku.newProcess 的 env 传 null 时环境非常干净，
            //   相对命令名（rm / nohup / tail …）会找不到。dsh 那边全程用绝对路径，
            //   就是因为踩过这个坑。这里两边都做：给 PATH，命令也用绝对路径。
            String[] env = new String[]{
                    "PATH=/system/bin:/system/xbin:/vendor/bin:/product/bin:/apex/com.android.runtime/bin",
                    "HOME=/data/local/tmp",
                    "TMPDIR=/data/local/tmp",
                    "ANDROID_DATA=/data",
                    "ANDROID_ROOT=/system",
            };
            Process process = (Process) declaredMethod.invoke(null, new String[]{"/system/bin/sh", "-c", str}, env,
                    file == null ? null : file.getAbsolutePath());
            GwLog.i("shizukuExec uid=" + Shizuku.getUid());
            return process;
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            GwLog.i("shizukuExec failed");
            if (cause instanceof Exception) {
                throw ((Exception) cause);
            }
            throw e;
        }
    }

    static Process execHighest(Context context, String str) throws Exception {
        return dispatch(context, level(context), str, null);
    }

    static String adbState(Context context) {
        try {
            return AdbDaemon.get(context).stateName();
        } catch (Throwable th) {
            return "";
        }
    }

    static boolean allFiles() {
        if (Build.VERSION.SDK_INT < 30) {
            return true;
        }
        try {
            return Environment.isExternalStorageManager();
        } catch (Throwable th) {
            return false;
        }
    }

    static boolean sdcardOk(Context context) {
        int level = level(context);
        return level == ROOT || level == SHIZUKU_ROOT || level == SHIZUKU_SHELL || allFiles();
    }

    static void openAllFilesSettings(Context context) {
        if (Build.VERSION.SDK_INT < 30) {
            return;
        }
        try {
            Intent intent = new Intent("android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION", Uri.parse("package:" + context.getPackageName()));
            intent.addFlags(268435456);
            context.startActivity(intent);
        } catch (Throwable th) {
            try {
                Intent intent2 = new Intent("android.settings.MANAGE_ALL_FILES_ACCESS_PERMISSION");
                intent2.addFlags(268435456);
                context.startActivity(intent2);
            } catch (Throwable th2) {
                Log.w(TAG, "打不开所有文件访问设置页");
            }
        }
    }

    private static SharedPreferences sp(Context context) {
        return context.getSharedPreferences("priv", APP);
    }

    private static String readAll(InputStream inputStream) throws Exception {
        ByteArrayOutputStream byteArrayOutputStream = new ByteArrayOutputStream();
        byte[] bArr = new byte[4096];
        while (true) {
            int read = inputStream.read(bArr);
            if (read > 0) {
                byteArrayOutputStream.write(bArr, APP, read);
            } else {
                return new String(byteArrayOutputStream.toByteArray(), "UTF-8");
            }
        }
    }
}
