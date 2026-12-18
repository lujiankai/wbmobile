import 'package:flutter_test/flutter_test.dart';

import 'package:wbmobile/main.dart';

void main() {
  test('stripSkillBlock 剥掉技能索引注入块', () {
    const s = '你好\n\n'
        '【本机技能索引】下面这些技能已经装在这台手机上。\n'
        '- vscreen：在本机虚拟屏上跑安卓应用 — /data/x/SKILL.md\n'
        '- find-skills：找技能 — /data/y/SKILL.md\n'
        '\n还有别的内容';
    final out = stripSkillBlock(s);
    expect(out.contains('【本机技能索引】'), isFalse);
    expect(out.contains('SKILL.md'), isFalse);
    expect(out.contains('你好'), isTrue);
    expect(out.contains('还有别的内容'), isTrue);
  });

  test('stripSkillBlock 剥掉 user_query 包装', () {
    expect(stripSkillBlock('<user_query>你好</user_query>'), '你好');
  });

  test('stripSkillBlock 对普通内容原样返回', () {
    expect(stripSkillBlock('就是一句话'), '就是一句话');
  });

  test('cleanSessionName 把换行压成空格', () {
    expect(cleanSessionName('标题\n第二行'), '标题 第二行');
  });

  test('isCompactSummary 认得出压缩摘要消息', () {
    expect(isCompactSummary('<cb_summary>xxx'), isTrue);
    expect(isCompactSummary('<cb_summary attr="1">xxx'), isTrue);
    expect(isCompactSummary('正常内容'), isFalse);
  });

  test('cleanUserText 去掉引擎压缩时注入的上下文回放块', () {
    const s = '你好\n\n'
        '<previous_user_message> <user_query> 老问题 </user_query> </previous_user_message>\n'
        '<previous_tool_call>\nTool: Bash\nArguments: {"command":"ls"}\n'
        '<result><omitted /></result>\n</previous_tool_call>';
    final out = cleanUserText(s);
    expect(out.contains('previous_user_message'), isFalse);
    expect(out.contains('previous_tool_call'), isFalse);
    expect(out.contains('老问题'), isFalse);
    expect(out.contains('你好'), isTrue);
  });

  test('cleanUserText 去掉 assistant 回放块与 user_query 包装', () {
    const s = '<previous_assistant_message> 我上次的回答 </previous_assistant_message>'
        '<user_query>真正的问题</user_query>';
    final out = cleanUserText(s);
    expect(out.contains('我上次的回答'), isFalse);
    expect(out.contains('真正的问题'), isTrue);
    expect(out.contains('user_query'), isFalse);
  });

  test('cleanUserText 对普通用户输入原样保留', () {
    expect(cleanUserText('今天天气不错'), '今天天气不错');
  });
}
