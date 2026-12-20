package com.ljk.wbmobile;

import static org.junit.Assert.*;

import java.util.List;
import java.util.Locale;
import org.junit.Test;

public class UiLanguageTest {
    @Test public void explicitChoiceWinsAndSystemChoosesFirstSupportedLanguage() {
        for (String key : new String[]{"en", "ja", "ko", "zh"}) {
            assertEquals(key, UiLanguage.resolve(key, Locale.FRANCE, Locale.CHINA));
        }
        assertEquals("ja", UiLanguage.resolve(null, Locale.FRANCE, Locale.JAPAN, Locale.CHINA));
        assertEquals("ko", UiLanguage.resolve("system", Locale.KOREA));
        assertEquals("zh", UiLanguage.resolve("invalid", Locale.TAIWAN));
        assertEquals("en", UiLanguage.resolve("unknown", Locale.GERMANY));
        assertEquals("en", UiLanguage.resolve(null));
    }

    private static List<MemoryLearn.Candidate> candidates(String text) {
        MemoryLearn.Input input = new MemoryLearn.Input();
        input.text = text;
        return MemoryLearn.analyze(input);
    }

    @Test public void negativeInstructionsExcludeBothLookupAndLearning() {
        for (String text : new String[]{
                "这次不要使用智能记忆，打包应用", "Please don’t remember this",
                "Do not use my smart memory", "Don't read memories this time", "Skip memory",
                "今回メモリを使わないでください", "覚えないで", "今回は記憶しないでください",
                "이 내용은 기억하지 마세요", "메모리를 사용하지 마", "이번에는 기억을 쓰지 말아줘"}) {
            assertTrue(text, MemoryGuard.excludeTurn(text));
            assertTrue(text, candidates(text).isEmpty());
        }
    }

    @Test public void localizedCredentialLabelsAreAlsoExcluded() {
        for (String text : new String[]{
                "記憶して：確認コードは123456", "覚えて：パスワードは秘密の文字列", "認証コード 1234",
                "인증 번호는 987654 기억해 줘", "기억해줘: 비밀번호는 abc1234", "토큰: abcdefg"}) {
            assertTrue(text, MemoryGuard.looksSecret(text));
            assertTrue(text, candidates(text).isEmpty());
        }
    }

    @Test public void explicitRequestsRemainPendingAndKeepTheOriginalText() {
        for (String[] item : new String[][]{
                {"请记住：每次只编译 ARM64", "每次只编译 ARM64"},
                {"Please remember that I prefer ARM64 builds.", "I prefer ARM64 builds"},
                {"Remember: Use Dark Mode", "Use Dark Mode"},
                {"ビルドは ARM64 のみと覚えておいてください。", "ビルドは ARM64 のみ"},
                {"記憶して：青いテーマが好き", "青いテーマが好き"},
                {"기억해 줘: ARM64 빌드만 사용", "ARM64 빌드만 사용"},
                {"어두운 테마를 좋아한다고 기억해줘", "어두운 테마를 좋아한다고"}}) {
            List<MemoryLearn.Candidate> list = candidates(item[0]);
            assertEquals(item[0], 1, list.size());
            assertEquals(item[1], list.get(0).summary);
            assertEquals("user", list.get(0).scope);
        }
    }

    @Test public void recallQuestionsAndCasualPhrasesDoNotCreateNewPreferences() {
        for (String text : new String[]{
                "I remember this example", "Do you remember my last request?", "Remember that trip?",
                "何か覚えていますか？", "다음에 할까요?", "이거 기억해?"}) {
            assertTrue(text, candidates(text).isEmpty());
        }
        for (String text : new String[]{
                "From now on, reply in English.", "今後は日本語で回答してください", "앞으로는 한국어로 답변해 주세요"}) {
            assertEquals(text, 1, candidates(text).size());
        }
    }

    @Test public void continuationAndToolchainSearchWorkInJapaneseAndKorean() {
        assertTrue(MemoryRanking.isContinuation("続けてください。"));
        assertTrue(MemoryRanking.isContinuation("계속해 줘"));
        assertTrue(MemoryRanking.terms("ツールチェーンを確認").contains("ツール"));
        assertTrue(MemoryRanking.terms("툴체인을 확인해 줘").contains("툴체인"));
        assertTrue(MemoryRanking.variants("툴체인").contains("工具链"));
        assertTrue(MemoryRanking.variants("ツール").contains("toolchain"));
    }
}
