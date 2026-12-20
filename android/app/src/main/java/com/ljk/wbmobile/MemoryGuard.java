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
            "(?i)(验证码|校验码|动态码|認証コード|確認コード|ワンタイムパスワード|인증\\s*(?:번호|코드)|verification\\s*code)[^0-9]{0,6}\\d{4,8}");
    private static final Pattern P_LOCALIZED_SECRET = Pattern.compile(
            "(?:パスワード|パスコード|暗証番号|トークン|APIキー|비밀번호|암호|토큰|API\\s*키)"
            + "\\s*(?:は|が|を|은|는|이|가)?\\s*[:：=]?\\s*\\S{3,}", Pattern.CASE_INSENSITIVE);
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
            + "(?:记住|记下|记录这|学习这|(?:写入|保存|使用|调用|存入|用|查|查询|检索|读取|引用)(?:我的|本机|智能)?记忆)"
            + "|(?:本轮|本次|这次|这轮)无痕"
            + "|(?:do\\s+not|don['’]?t|never)\\s+(?:remember|memorize|(?:use|read|search|access|check|save\\s+to)\\s+(?:(?:my|your|smart|local|the|any)\\s+)*(?:memory|memories))"
            + "|(?:skip|without|disable)\\s+(?:(?:my|your|smart|local|the|any)\\s+)*(?:memory|memories)"
            + "|(?:覚え|記憶し|記録し|保存し)(?:ないで|るな|ないこと|ずに)|(?:記憶|メモリ[ー]?)(?:を|は|に)?\\s*(?:使わ|保存し|参照し|利用し|検索し|読み込ま)(?:ない|ず)"
            + "|(?:기억|저장|기록)\\s*하지\\s*(?:마|말|않)|(?:기억|메모리)(?:을|를|에|는|은)?\\s*(?:사용|활용|참조|검색|저장)\\s*하지\\s*(?:마|말|않)"
            + "|(?:기억|메모리)(?:을|를|는|은)?\\s*(?:쓰지\\s*(?:마|말|않)|없이)");

    static boolean excludeTurn(String text) {
        return text != null && (P_PRIVATE_TURN.matcher(text).find() || looksSecret(text));
    }

    static boolean looksSecret(String text) {
        if (text == null || text.isEmpty()) return false;
        return P_VERIFY_CODE.matcher(text).find()
                || P_LOCALIZED_SECRET.matcher(text).find()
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
