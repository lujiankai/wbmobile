package com.ljk.wbmobile;

import java.util.regex.Pattern;

/**
 * 自动学习与记忆入库前的本地哨兵（纯 Java，可在 JVM 单测里直接覆盖）：
 *   · looksSecret：凭证、验证码、Cookie、令牌、卡号/身份证等敏感信息不得入库；
 *   · hasAbsoluteCoords / stripAbsoluteCoords：经验步骤不得长期依赖绝对点击坐标。
 * 这里只做保守的规则判定（宁可漏报噪声文本，也不把真实凭据写进记忆库）。
 */
final class MemoryGuard {
    private MemoryGuard() {
    }

    private static final Pattern P_VERIFY_CODE = Pattern.compile(
            "(?i)(验证码|校验码|动态码|verification\\s*code)[^0-9]{0,6}\\d{4,8}");
    private static final Pattern P_PASSWORD = Pattern.compile(
            "(?i)(密码|口令|password|passwd|pwd)\\s*[:：=是为]?\\s*[A-Za-z0-9!@#$%^&*_.\\-]{3,}");
    private static final Pattern P_PASSWORD_CN = Pattern.compile("密码\\s*[:：=是为]\\s*[\\u4e00-\\u9fa5A-Za-z0-9!@#$%^&*_.\\-]{3,}");
    private static final Pattern P_TOKEN = Pattern.compile(
            "(?i)(token|令牌|bearer|authorization|cookie|session[_-]?id|api[ _-]?key|secret|access[_-]?key)"
                    + "\\s*[:：=]?\\s*[A-Za-z0-9._\\-]{8,}");
    private static final Pattern P_HEADER = Pattern.compile(
            "(?i)(?:cookie|authorization|api[ _-]?key|access[ _-]?token|password|secret|令牌|密码)[\"']?\\s*[:：=]\\s*\\S+");
    private static final Pattern P_KEY_PREFIX = Pattern.compile(
            "(?i)\\b(sk|ak|pk|ghp|gho|xox[baprs])[-_][A-Za-z0-9_]{10,}\\b");
    private static final Pattern P_CARD = Pattern.compile("(?<!\\d)\\d{16,19}(?!\\d)");
    private static final Pattern P_IDCARD = Pattern.compile("(?<!\\d)\\d{17}[\\dXx](?!\\d)");

    /** 文本是否疑似包含凭证/验证码/令牌/卡号等敏感信息。 */
    private static final Pattern P_PRIVATE_TURN = Pattern.compile(
            "(?i)(?:不要|别|不用|无需|不得|禁止|不准|不必|勿|不)(?:再|去|给我|自动)?"
                    + "(?:记住|记下|记录这|写入记忆|保存记忆|学习这|使用记忆|调用记忆|存入记忆)"
                    + "|(?:本轮|本次|这次)无痕|do not remember|don.t remember");

    static boolean excludeTurn(String text) {
        return text != null && (P_PRIVATE_TURN.matcher(text).find() || looksSecret(text));
    }

    static boolean looksSecret(String text) {
        if (text == null || text.isEmpty()) return false;
        return P_VERIFY_CODE.matcher(text).find()
                || P_PASSWORD.matcher(text).find()
                || P_PASSWORD_CN.matcher(text).find()
                || P_HEADER.matcher(text).find()
                || P_TOKEN.matcher(text).find()
                || P_KEY_PREFIX.matcher(text).find()
                || P_CARD.matcher(text).find()
                || P_IDCARD.matcher(text).find();
    }

    private static final Pattern P_COORD_PAREN = Pattern.compile(
            "[（(]\\s*\\d{1,5}\\s*[,，]\\s*\\d{1,5}\\s*[)）]");
    private static final Pattern P_COORD_XY = Pattern.compile(
            "(?i)x\\s*[=:：]\\s*\\d{1,5}\\s*[,，]?\\s*y\\s*[=:：]\\s*\\d{1,5}");
    private static final Pattern P_COORD_CN = Pattern.compile(
            "坐标[^0-9]{0,4}\\d{1,5}\\s*[,，]\\s*\\d{1,5}");
    private static final Pattern P_COORD_TAP = Pattern.compile(
            "(点击|点按|长按|滑动|拖动)\\s*[（(]?\\s*\\d{1,5}\\s*[,，]\\s*\\d{1,5}\\s*[)）]?");

    /** 是否写了绝对坐标（“(123, 456)”“x=1,y=2”“坐标(1,2)”“点击 123,456”）。 */
    static boolean hasAbsoluteCoords(String text) {
        if (text == null || text.isEmpty()) return false;
        return P_COORD_PAREN.matcher(text).find()
                || P_COORD_XY.matcher(text).find()
                || P_COORD_CN.matcher(text).find()
                || P_COORD_TAP.matcher(text).find();
    }

    /** 把绝对坐标替换成“（按语义定位）”，避免经验步骤长期依赖固定像素。 */
    static String stripAbsoluteCoords(String text) {
        if (text == null || text.isEmpty()) return "";
        String s = text;
        s = P_COORD_XY.matcher(s).replaceAll("（按语义定位）");
        s = P_COORD_CN.matcher(s).replaceAll("（按语义定位）");
        s = P_COORD_TAP.matcher(s).replaceAll("$1（按语义定位）");
        s = P_COORD_PAREN.matcher(s).replaceAll("（按语义定位）");
        s = s.replaceAll("[ \\t]+", " ").replaceAll("\\s+\\n", "\n");
        return s.trim();
    }
}
