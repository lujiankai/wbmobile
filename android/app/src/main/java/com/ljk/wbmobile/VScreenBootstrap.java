package com.ljk.wbmobile;

/** app_process 入口。仅在 Java 内存中组装随包服务的参数，口令不进入系统命令行。 */
public final class VScreenBootstrap {
    private VScreenBootstrap() {}

    public static void main(String[] args) throws Exception {
        String key = System.getenv("WB_VSCREEN_KEY");
        String[] argv = arguments(args, key);
        android.system.Os.unsetenv("WB_VSCREEN_KEY");
        Class.forName("com.ljk.wbmobile.vscreen.Main")
                .getMethod("main", String[].class).invoke(null, (Object) argv);
    }

    static String[] arguments(String[] args, String key) {
        if (key == null || !key.matches("[A-Za-z0-9+/]{43}=")) {
            throw new IllegalArgumentException("Missing virtual display credential");
        }
        String[] argv = new String[args.length + 2];
        System.arraycopy(args, 0, argv, 0, args.length);
        argv[args.length] = "--token";
        argv[args.length + 1] = key;
        return argv;
    }
}
