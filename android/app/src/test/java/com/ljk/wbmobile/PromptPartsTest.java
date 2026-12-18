package com.ljk.wbmobile;

import static org.junit.Assert.*;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/** ACP prompt 数组的组装规则：命令不包标签、不注记忆；普通消息带记忆 part 且正文原样可恢复。 */
public class PromptPartsTest {

    @Test public void normalMessageWrapsUserQueryAndKeepsOriginalText() throws Exception {
        JSONArray parts = PromptParts.build("  帮我打包  ", null, "");
        assertEquals(1, parts.length());
        JSONObject p0 = parts.getJSONObject(0);
        assertEquals("text", p0.getString("type"));
        assertEquals("<user_query>帮我打包</user_query>", p0.getString("text"));
        assertTrue(PromptParts.wrapUserQuery("x").contains("<user_query>x</user_query>"));
    }

    @Test public void memoryBlockIsASeparateTextPart() throws Exception {
        String block = "<system-reminder data-role=\"memory\">\n- [偏好] 打包只要 ARM64\n</system-reminder>";
        JSONArray parts = PromptParts.build("帮我打包", null, block);
        assertEquals(2, parts.length());
        assertEquals("<user_query>帮我打包</user_query>", parts.getJSONObject(0).getString("text"));
        assertEquals("text", parts.getJSONObject(1).getString("type"));
        assertEquals(block, parts.getJSONObject(1).getString("text"));
    }

    @Test public void slashCommandIsSentRawAndNeverCarriesMemory() throws Exception {
        JSONArray parts = PromptParts.build("/skills", null, "SHOULD-NOT-APPEAR");
        assertEquals(1, parts.length());
        assertEquals("/skills", parts.getJSONObject(0).getString("text"));
        assertFalse(parts.toString().contains("SHOULD-NOT-APPEAR"));
        assertFalse(parts.getJSONObject(0).getString("text").contains("<user_query>"));
    }

    @Test public void extraPartsFollowAfterMemory() throws Exception {
        String extras = "[{\"type\":\"image\",\"data\":\"abc\",\"mimeType\":\"image/png\"}]";
        JSONArray parts = PromptParts.build("看图", extras, "MEM");
        assertEquals(3, parts.length());
        assertEquals("MEM", parts.getJSONObject(1).getString("text"));
        assertEquals("image", parts.getJSONObject(2).getString("type"));
    }

    @Test public void memoryTextWithQuotesAndNewlinesRoundTrips() throws Exception {
        String block = "<system-reminder data-role=\"memory\">\n- [偏好 · a\"b] 含\"引号\"和\\反斜杠\n</system-reminder>";
        String json = PromptParts.buildJson("问", null, block);
        JSONArray back = new JSONArray(json);
        assertEquals(block, back.getJSONObject(1).getString("text"));
    }

    private static int count(String hay, String needle) {
        int n = 0, i = 0;
        while ((i = hay.indexOf(needle, i)) >= 0) {
            n++;
            i += needle.length();
        }
        return n;
    }

    /**
     * 模拟第 3 节的“唯一标记追踪”（无真机，仅在 prompt 组装层做静态模拟）：
     *   · 标记在模型输入（prompt 数组）里恰好 1 次；
     *   · 引擎 extractVisiblePromptText 会剥掉 system-reminder → 可见文本（标题/回放来源）里 0 次；
     *   · 用户原文 <user_query> 原样保留；
     *   · 斜杠命令里 0 次。
     * 真正的首轮/追问/压缩/重连计数需要在真机上跑，见交付说明里的未验证项。
     */
    @Test public void uniqueMarkerTraceSimulation() throws Exception {
        String marker = "WBMEM-TRACE-9271";
        String block = "<system-reminder data-role=\"memory\">\n- [偏好 · build.target_abi] 打包只要 ARM64 "
                + marker + "\n</system-reminder>";
        String json = PromptParts.buildJson("帮我打包", null, block);
        JSONArray arr = new JSONArray(json);
        // org.json 会把 "</" 转义成 "<\/"，这里按引擎收到的方式先反序列化出纯文本
        StringBuilder all = new StringBuilder();
        StringBuilder visible = new StringBuilder();
        for (int i = 0; i < arr.length(); i++) {
            String t = arr.getJSONObject(i).optString("text", "");
            all.append(t);
            // 模拟引擎 extractVisiblePromptText：stripSystemReminderXml 剥掉 system-reminder
            visible.append(t.replaceAll("(?s)<system-reminder\\b[^>]*>.*?</system-reminder>", ""));
        }
        // 1) 模型输入（prompt 里的文本块）里恰好 1 次
        assertEquals(1, count(all.toString(), marker));
        // 2) 可见文本（标题 / 回放的来源）里 0 次
        assertEquals(0, count(visible.toString(), marker));
        // 3) 用户原文原样可恢复
        assertTrue(visible.toString().contains("<user_query>帮我打包</user_query>"));
        // 4) 斜杠命令不带记忆
        assertEquals(0, count(PromptParts.buildJson("/skills", null, block), marker));
    }
}
