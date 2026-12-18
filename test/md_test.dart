import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:wbmobile/wb/md.dart';

/// Markdown 渲染器单元测试
///
/// 只测纯函数部分（解析），不测像素。这些用例覆盖了 AI 回答里最常见的语法，
/// 以及流式场景最怕的「半截标记」。
void main() {
  const base = TextStyle(fontSize: 14);

  group('行内语法', () {
    test('粗体 **x**', () {
      final spans = WbMd.inlineSpans('a **b** c', base);
      expect(spans.length, 3);
      expect(spans[0].toPlainText(), 'a ');
      expect(spans[1].toPlainText(), 'b');
      expect(spans[1].style?.fontWeight, FontWeight.w700);
      expect(spans[2].toPlainText(), ' c');
    });

    test('行内代码 `x` 用等宽字体', () {
      final spans = WbMd.inlineSpans('跑 `flutter build` 试试', base);
      final code = spans.firstWhere((s) => s.toPlainText() == 'flutter build');
      expect(code.style?.fontFamily, 'monospace');
    });

    test('斜体 *x*', () {
      final spans = WbMd.inlineSpans('*重点*', base);
      expect(spans.first.style?.fontStyle, FontStyle.italic);
      expect(spans.first.toPlainText(), '重点');
    });

    test('删除线 ~~x~~', () {
      final spans = WbMd.inlineSpans('~~删掉~~', base);
      expect(spans.first.style?.decoration, TextDecoration.lineThrough);
    });

    test('链接 [t](u) 只显示文字且上色', () {
      final spans = WbMd.inlineSpans('见 [文档](https://x.com)', base);
      final link = spans.firstWhere((s) => s.toPlainText() == '文档');
      expect(link.style?.decoration, TextDecoration.underline);
    });

    test('未闭合的 ** 退化成普通字符，不丢内容', () {
      final spans = WbMd.inlineSpans('这是 **没闭合', base);
      expect(spans.map((s) => s.toPlainText()).join(), '这是 **没闭合');
    });

    test('未闭合的反引号也退化成普通字符', () {
      final spans = WbMd.inlineSpans('半个 `code', base);
      expect(spans.map((s) => s.toPlainText()).join(), '半个 `code');
    });

    test('转义 \\* 输出字面星号', () {
      final spans = WbMd.inlineSpans(r'2 \* 3', base);
      expect(spans.map((s) => s.toPlainText()).join(), '2 * 3');
    });
  });

  group('块级语法', () {
    testWidgets('围栏代码块单独成块且内容完整', (tester) async {
      final w = WbMd.blocks('```dart\nvoid main() {}\n```');
      // 代码块 = Container(带边框) > Column > ...
      expect(w.any((e) => e is Container), isTrue);
      await tester.pumpWidget(MaterialApp(home: Scaffold(body: Column(children: w))));
      expect(find.textContaining('void main'), findsOneWidget);
    });

    testWidgets('未闭合代码块（流式）仍渲染成代码块', (tester) async {
      final w = WbMd.blocks('```sh\nls -la', streaming: true);
      await tester.pumpWidget(MaterialApp(home: Scaffold(body: Column(children: w))));
      expect(find.textContaining('ls -la'), findsOneWidget);
    });

    testWidgets('标题、列表、引用都能渲染', (tester) async {
      final w = WbMd.blocks('''# 标题一

- 条目甲
- 条目乙

1. 第一
2. 第二

> 引用一句''');
      await tester.pumpWidget(MaterialApp(home: Scaffold(body: SingleChildScrollView(child: Column(children: w)))));
      expect(find.textContaining('标题一'), findsOneWidget);
      expect(find.textContaining('条目甲'), findsOneWidget);
      expect(find.textContaining('第一'), findsOneWidget);
      expect(find.textContaining('引用一句'), findsOneWidget);
    });

    testWidgets('表格降级为等宽块，内容不丢', (tester) async {
      final w = WbMd.blocks('''| 项 | 值 |
|---|---|
| A | 1 |''');
      await tester.pumpWidget(MaterialApp(home: Scaffold(body: Column(children: w))));
      expect(find.textContaining('A'), findsOneWidget);
    });

    testWidgets('纯文本原样输出', (tester) async {
      final w = WbMd.blocks('就是一句普通的话');
      await tester.pumpWidget(MaterialApp(home: Scaffold(body: Column(children: w))));
      expect(find.textContaining('就是一句普通的话'), findsOneWidget);
    });
  });

  group('looksLikeMd 判定', () {
    test('代码块', () => expect(WbMd.looksLikeMd('说明：\n```\ncode\n```'), isTrue));
    test('标题', () => expect(WbMd.looksLikeMd('# 一级标题'), isTrue));
    test('无序列表', () => expect(WbMd.looksLikeMd('- 甲\n- 乙'), isTrue));
    test('有序列表', () => expect(WbMd.looksLikeMd('1. 甲\n2. 乙'), isTrue));
    test('粗体', () => expect(WbMd.looksLikeMd('这里是**重点**内容'), isTrue));
    test('行内代码', () => expect(WbMd.looksLikeMd('执行 `ls` 命令看看'), isTrue));
    test('普通中文句子不算', () => expect(WbMd.looksLikeMd('好的，我这就去看一下'), isFalse));
    test('太短不算', () => expect(WbMd.looksLikeMd('收到'), isFalse));
  });
}
