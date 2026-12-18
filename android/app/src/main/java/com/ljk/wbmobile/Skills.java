package com.ljk.wbmobile;

import android.content.Context;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/* loaded from: classes.dex */
final class Skills {
    private static final String DIR_OFF = "skills-disabled";
    private static final String DIR_ON = "skills";
    private static final String DIR_PLUGIN = "plugins/cache";
    private static final int HEAD_BYTES = 8192;
    private static final int MAX_DEPTH = 5;

    private Skills() {
    }

    static final class Item {
        long bytes;
        int files;
        boolean scripts;
        String name = "";
        String desc = "";
        String path = "";
        String root = "user";
        String plugin = "";
        String pluginId = "";
        boolean on = true;

        Item() {
        }
    }

    private static File configRoot(Context context) {
        return new File(Engine.homeDir(context), ".codebuddy");
    }

    private static File userSkills(Context context) {
        return new File(configRoot(context), DIR_ON);
    }

    private static File userDisabled(Context context) {
        return new File(configRoot(context), DIR_OFF);
    }

    private static File projectSkills() {
        return new File("/sdcard/.codebuddy/skills");
    }

    private static File projectDisabled() {
        return new File("/sdcard/.codebuddy/skills-disabled");
    }

    static List<Item> all(Context context) {
        ArrayList arrayList = new ArrayList();
        collect(arrayList, userSkills(context), true, "user");
        collect(arrayList, userDisabled(context), false, "user");
        collect(arrayList, projectSkills(), true, "project");
        collect(arrayList, projectDisabled(), false, "project");
        collectPlugins(arrayList, context);
        return arrayList;
    }

    private static void collectPlugins(List<Item> list, Context context) {
        File[] listFiles;
        File[] fileArr;
        List<String> list2;
        File[] listFiles2 = new File(configRoot(context), DIR_PLUGIN).listFiles();
        if (listFiles2 == null) {
            return;
        }
        List<String> enabledIds = Plugins.enabledIds(context);
        int length = listFiles2.length;
        int i = 0;
        while (i < length) {
            File file = listFiles2[i];
            if (file.isDirectory() && !file.getName().startsWith(".") && (listFiles = file.listFiles()) != null) {
                int length2 = listFiles.length;
                int i2 = 0;
                while (i2 < length2) {
                    File file2 = listFiles[i2];
                    if (!file2.isDirectory()) {
                        fileArr = listFiles2;
                    } else if (file2.getName().startsWith(".")) {
                        fileArr = listFiles2;
                    } else {
                        String str = file2.getName() + "@" + file.getName();
                        boolean z = enabledIds.contains(str) || enabledIds.contains(file2.getName());
                        scanPluginDir(list, file2, file2.getName(), str, z);
                        File file3 = new File(file2, DIR_ON);
                        if (file3.isDirectory()) {
                            scanPluginDir(list, file3, file2.getName(), str, z);
                        }
                        File[] listFiles3 = file2.listFiles();
                        if (listFiles3 == null) {
                            fileArr = listFiles2;
                        } else {
                            int length3 = listFiles3.length;
                            fileArr = listFiles2;
                            int i3 = 0;
                            while (i3 < length3) {
                                int i4 = i3;
                                File file4 = listFiles3[i4];
                                if (file4.isDirectory()) {
                                    list2 = enabledIds;
                                    if (!file4.getName().startsWith(".")) {
                                        File file5 = new File(file4, DIR_ON);
                                        if (file5.isDirectory()) {
                                            scanPluginDir(list, file5, file2.getName(), str, z);
                                        }
                                    }
                                } else {
                                    list2 = enabledIds;
                                }
                                i3 = i4 + 1;
                                enabledIds = list2;
                            }
                        }
                    }
                    i2++;
                    listFiles2 = fileArr;
                    enabledIds = enabledIds;
                }
            }
            i++;
            listFiles2 = listFiles2;
            enabledIds = enabledIds;
        }
    }

    private static void scanPluginDir(List<Item> list, File file, String str, String str2, boolean z) {
        int size = list.size();
        walk(file, file, "plugin", z, 0, list);
        for (int i = size; i < list.size(); i++) {
            list.get(i).plugin = str;
            list.get(i).pluginId = str2;
        }
        for (int size2 = list.size() - 1; size2 >= size; size2--) {
            String str3 = list.get(size2).name;
            int i2 = 0;
            while (true) {
                if (i2 >= size2) {
                    break;
                }
                if (!list.get(i2).name.equals(str3)) {
                    i2++;
                } else {
                    list.remove(size2);
                    break;
                }
            }
        }
    }

    private static void collect(List<Item> list, File file, boolean z, String str) {
        if (file == null || !file.isDirectory()) {
            return;
        }
        walk(file, file, str, z, 0, list);
    }

    private static void walk(File file, File file2, String str, boolean z, int i, List<Item> list) {
        File file3;
        String str2;
        boolean z2;
        List<Item> list2;
        Item parse;
        if (i > MAX_DEPTH) {
            return;
        }
        File file4 = new File(file, "SKILL.md");
        if (file4.isFile() && (parse = parse(file4, file, file2, str, z)) != null) {
            list.add(parse);
            return;
        }
        File[] listFiles = file.listFiles();
        if (listFiles == null) {
            return;
        }
        int length = listFiles.length;
        int i2 = 0;
        while (i2 < length) {
            File file5 = listFiles[i2];
            if (!file5.isDirectory() || file5.getName().startsWith(".")) {
                file3 = file2;
                str2 = str;
                z2 = z;
                list2 = list;
            } else {
                file3 = file2;
                str2 = str;
                z2 = z;
                list2 = list;
                walk(file5, file3, str2, z2, i + 1, list2);
            }
            i2++;
            file2 = file3;
            str = str2;
            z = z2;
            list = list2;
        }
    }

    private static Item parse(File file, File file2, File file3, String str, boolean z) {
        try {
            String head = head(file, HEAD_BYTES);
            Item item = new Item();
            item.path = file2.getAbsolutePath();
            item.root = str;
            item.on = z;
            String relativize = relativize(file3, file2);
            item.name = fmName(head);
            if (item.name.isEmpty()) {
                if (relativize.isEmpty()) {
                    relativize = file2.getName();
                }
                item.name = relativize;
            }
            item.desc = fmDesc(head);
            item.scripts = new File(file2, "scripts").isDirectory();
            measure(file2, item, 0);
            return item;
        } catch (IOException e) {
            return null;
        }
    }

    private static void measure(File file, Item item, int i) {
        File[] listFiles;
        if (i > 3 || item.files > 2000 || (listFiles = file.listFiles()) == null) {
            return;
        }
        for (File file2 : listFiles) {
            if (file2.isDirectory()) {
                measure(file2, item, i + 1);
            } else {
                item.files++;
                item.bytes += file2.length();
            }
            if (item.files > 2000) {
                return;
            }
        }
    }

    private static String relativize(File file, File file2) {
        String absolutePath = file.getAbsolutePath();
        String absolutePath2 = file2.getAbsolutePath();
        if (absolutePath2.equals(absolutePath)) {
            return "";
        }
        if (absolutePath2.startsWith(absolutePath + "/")) {
            return absolutePath2.substring(absolutePath.length() + 1);
        }
        return file2.getName();
    }

    private static String fence(String str) {
        int indexOf;
        int indexOf2;
        if (str.startsWith("\ufeff")) {
            str = str.substring(1);
        }
        if (str.startsWith("---") && (indexOf = str.indexOf(10)) >= 0 && (indexOf2 = str.indexOf("\n---", indexOf)) >= 0) {
            return str.substring(indexOf + 1, indexOf2);
        }
        return null;
    }

    private static String fmName(String str) {
        String fmGet = fmGet(str, "name");
        if (fmGet == null) {
            return "";
        }
        String stripQuote = stripQuote(fmGet.trim());
        return stripQuote.length() > 80 ? stripQuote.substring(0, 80) : stripQuote;
    }

    private static String fmDesc(String str) {
        String fmGet = fmGet(str, "description");
        if (fmGet == null) {
            fmGet = fmGet(str, "display_name");
        }
        if (fmGet == null) {
            fmGet = fmGet(str, "display-name");
        }
        if (fmGet == null) {
            return "";
        }
        return stripQuote(fmGet.trim().replaceAll("\\s+", " "));
    }

    private static String fmGet(String str, String str2) {
        int indexOf;
        boolean z;
        String fence = fence(str);
        if (fence == null) {
            return null;
        }
        String[] split = fence.split("\n", -1);
        String[] strArr = {str2, str2.replace('-', '_'), str2.replace('_', '-')};
        for (int i = 0; i < split.length; i++) {
            String str3 = split[i];
            if (!str3.isEmpty() && str3.charAt(0) != ' ' && str3.charAt(0) != '\t' && (indexOf = str3.indexOf(58)) > 0) {
                String lowerCase = str3.substring(0, indexOf).trim().toLowerCase(Locale.ROOT);
                int i2 = 0;
                while (true) {
                    if (i2 >= 3) {
                        z = false;
                        break;
                    }
                    if (!lowerCase.equals(strArr[i2].toLowerCase(Locale.ROOT))) {
                        i2++;
                    } else {
                        z = true;
                        break;
                    }
                }
                if (z) {
                    String trim = str3.substring(indexOf + 1).trim();
                    if (trim.startsWith(">") || trim.startsWith("|")) {
                        StringBuilder sb = new StringBuilder();
                        for (int i3 = i + 1; i3 < split.length; i3++) {
                            String str4 = split[i3];
                            if (str4.isEmpty()) {
                                sb.append(' ');
                            } else {
                                if (str4.charAt(0) != ' ' && str4.charAt(0) != '\t') {
                                    break;
                                }
                                if (sb.length() > 0) {
                                    sb.append(' ');
                                }
                                sb.append(str4.trim());
                            }
                        }
                        return sb.toString().trim();
                    }
                    return trim;
                }
            }
        }
        return null;
    }

    private static String stripQuote(String str) {
        if (str.length() >= 2) {
            char charAt = str.charAt(0);
            char charAt2 = str.charAt(str.length() - 1);
            if ((charAt == '\"' && charAt2 == '\"') || (charAt == '\'' && charAt2 == '\'')) {
                return str.substring(1, str.length() - 1);
            }
        }
        return str;
    }

    private static String head(File file, int i) throws IOException {
        FileInputStream fileInputStream = new FileInputStream(file);
        try {
            byte[] bArr = new byte[i];
            int i2 = 0;
            while (i2 < i) {
                int read = fileInputStream.read(bArr, i2, i - i2);
                if (read <= 0) {
                    break;
                }
                i2 += read;
            }
            return new String(bArr, 0, i2, "UTF-8");
        } finally {
            try {
                fileInputStream.close();
            } catch (IOException e) {
            }
        }
    }

    static String toggle(Context context, String str, boolean z) {
        Item item;
        if (str == null || str.isEmpty()) {
            return "缺少路径";
        }
        Iterator<Item> it = all(context).iterator();
        while (true) {
            if (!it.hasNext()) {
                item = null;
                break;
            }
            item = it.next();
            if (item.path.equals(str)) {
                break;
            }
        }
        if (item == null) {
            return "找不到这个技能，刷新后再试";
        }
        if ("plugin".equals(item.root)) {
            return "插件技能要跟着插件走，请到「市场」里卸载或启用插件";
        }
        if (item.on == z) {
            return null;
        }
        File file = new File(item.path);
        File rootOn = item.on ? rootOn(item.root, context) : rootOff(item.root, context);
        File rootOn2 = z ? rootOn(item.root, context) : rootOff(item.root, context);
        String relativize = relativize(rootOn, file);
        if (!relativize.isEmpty()) {
            rootOn2 = new File(rootOn2, relativize);
        }
        if (!mkdirs(rootOn2.getParentFile())) {
            return "建不了目录：" + rootOn2.getParent();
        }
        if (file.renameTo(rootOn2)) {
            return null;
        }
        try {
            if (Priv.exec(context, "mv '" + file.getAbsolutePath() + "' '" + rootOn2.getAbsolutePath() + "'", null).waitFor() != 0) {
                return "搬不动，可能没有写权限";
            }
            if (rootOn2.isDirectory()) {
                return null;
            }
            return "搬不动，可能没有写权限";
        } catch (Exception e) {
            return "搬不动，可能没有写权限";
        }
    }

    private static File rootOn(String str, Context context) {
        return "project".equals(str) ? projectSkills() : userSkills(context);
    }

    private static File rootOff(String str, Context context) {
        return "project".equals(str) ? projectDisabled() : userDisabled(context);
    }

    private static boolean mkdirs(File file) {
        return file != null && (file.isDirectory() || file.mkdirs());
    }

    static String toJson(Context context, List<Item> list) {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("{\"roots\":{\"user\":\"").append(LocalServer.esc(userSkills(context).getAbsolutePath())).append("\",\"project\":\"").append(LocalServer.esc(projectSkills().getAbsolutePath())).append("\"},\"projectReadable\":").append(projectSkills().isDirectory()).append(",\"items\":[");
        for (int i = 0; i < list.size(); i++) {
            Item item = list.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"name\":\"").append(LocalServer.esc(item.name)).append("\",\"desc\":\"").append(LocalServer.esc(item.desc)).append("\",\"path\":\"").append(LocalServer.esc(item.path)).append("\",\"root\":\"").append(item.root).append("\",\"plugin\":\"").append(LocalServer.esc(item.plugin)).append("\",\"pluginId\":\"").append(LocalServer.esc(item.pluginId)).append("\",\"on\":").append(item.on).append(",\"scripts\":").append(item.scripts).append(",\"bytes\":").append(item.bytes).append(",\"files\":").append(item.files).append('}');
        }
        sb.append("]}");
        return sb.toString();
    }
}
