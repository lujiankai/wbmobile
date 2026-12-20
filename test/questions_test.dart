import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:wbmobile/wb/language.dart';
import 'package:wbmobile/wb/question_dialog.dart';
import 'package:wbmobile/wb/questions.dart';

Future<void> present(
  WidgetTester tester,
  List<Map> questions,
  SendAnswers send,
) async {
  await tester.pumpWidget(
    MaterialApp(
      home: Builder(
        builder: (context) {
          return Scaffold(
            body: TextButton(
              onPressed: () => showDialog<void>(
                context: context,
                barrierDismissible: false,
                builder: (_) => QuestionDialog(
                  questions: AskQuestion.parse(questions),
                  send: send,
                ),
              ),
              child: const Text('open'),
            ),
          );
        },
      ),
    ),
  );
  await tester.tap(find.text('open'));
  await tester.pumpAndSettle();
}

void main() {
  for (final code in AppLanguages.names.keys) {
    testWidgets('localization $code custom answer preserves user language', (tester) async {
      languages.apply(code, const []);
      addTearDown(() => languages.apply(AppLanguages.system, const [Locale('zh')]));
      await tester.binding.setSurfaceSize(const Size(320, 660));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      Map? result;
      await present(tester, [
        {'id': 'format', 'question': '选择格式', 'options': ['文档', '图片']},
      ], (answers) async { result = answers; });
      expect(find.text(tr.customAnswer), findsOneWidget);
      expect(find.text('选择格式'), findsOneWidget);
      await tester.enterText(find.byKey(const ValueKey('answer-0')), '日本語・한국어 · 简体中文');
      await tester.pump();
      await tester.tap(find.widgetWithText(FilledButton, tr.submit));
      await tester.pumpAndSettle();
      expect(result, {'format': '日本語・한국어 · 简体中文'});
    });
  }

  test('单选和文本互斥，选项显示名与回传值分离', () {
    final q = AskQuestion.parse([
      {
        'id': 'export',
        'question': '格式',
        'options': [
          {'label': '文档', 'value': 'doc'},
        ],
      },
    ]).single;
    final a = QuestionAnswer(q);
    expect(a.value, isNull);
    a.choose(0);
    expect(a.value, 'doc');
    a.type(' 自定义 ');
    expect(a.selected, isEmpty);
    expect(a.value, '自定义');
    a.choose(0);
    expect(a.value, 'doc');
  });

  test('预填值不能代答，按题序补键，多选可反选且去重', () {
    final qs = AskQuestion.parse([
      {'question': '说明', 'value': '不自动提交'},
      {
        'header': '附件',
        'multiSelect': true,
        'options': ['PDF', '照片'],
      },
    ]);
    expect(qs.map((e) => e.id), ['q_0', 'q_1']);
    expect(QuestionAnswer(qs[0]).answered, isFalse);
    final answer = QuestionAnswer(qs[1])
      ..choose(0)
      ..choose(1)
      ..choose(0)
      ..type('照片');
    expect(answer.value, ['照片']);
    answer.type('  其他  ');
    expect(answer.value, ['照片', '其他']);
  });

  test('重复题号或与自动题号冲突时各题的答案不会相互覆盖', () {
    final qs = AskQuestion.parse([
      {'id': 'q_1', 'question': '第一题'},
      {'question': '第二题'},
      {'id': 'format', 'question': '第三题'},
      {'id': 'format', 'question': '第四题'},
      {'id': 123, 'question': '第五题'},
      {'question': '第六题'},
      {'id': 'q_5', 'question': '第七题'},
    ]);
    expect(qs.map((q) => q.id), [
      'q_0',
      'q_1',
      'q_2',
      'format',
      'q_4',
      '第六题',
      'q_5',
    ]);
  });

  testWidgets('每题有独立输入，空白和部分作答均不能提交，单选清理旧文字', (tester) async {
    Map? result;
    await present(
      tester,
      [
        {
          'id': 'a',
          'question': '选择格式',
          'options': ['图片', '文档'],
        },
        {'id': 'b', 'question': '补充要求'},
      ],
      (answers) async {
        result = answers;
      },
    );
    final button = find.widgetWithText(FilledButton, '提交');
    final first = find.byKey(const ValueKey('answer-0'));
    final second = find.byKey(const ValueKey('answer-1'));
    expect(find.text('输入自定义回答'), findsNWidgets(2));
    await tester.enterText(first, '原来的内容');
    await tester.pump();
    expect(find.text('1 / 2'), findsOneWidget);
    await tester.enterText(second, '  \n  ');
    await tester.pump();
    expect(tester.widget<FilledButton>(button).onPressed, isNull);
    await tester.enterText(second, '  日本語・한국어\nABC ');
    await tester.pump();
    await tester.tap(find.text('文档'));
    await tester.pump();
    expect(tester.widget<TextField>(first).controller!.text, isEmpty);
    await tester.tap(button);
    await tester.pumpAndSettle();
    expect(result, {'a': '文档', 'b': '日本語・한국어\nABC'});
  });

  testWidgets('同一回答等待确认期间不能重复发送', (tester) async {
    final gate = Completer<void>();
    var sent = 0;
    await present(
      tester,
      [
        {'question': '请输入'},
      ],
      (answers) async {
        sent++;
        await gate.future;
      },
    );
    await tester.enterText(find.byType(TextField), '回答');
    await tester.pump();
    await tester.tap(find.text('提交'));
    await tester.pump();
    expect(
      tester
          .widget<TextButton>(find.widgetWithText(TextButton, '跳过'))
          .onPressed,
      isNull,
    );
    expect(tester.widget<TextField>(find.byType(TextField)).readOnly, isTrue);
    await tester.binding.handlePopRoute();
    expect(sent, 1);
    gate.complete();
    await tester.pumpAndSettle();
    expect(find.text('需要你回答'), findsNothing);
  });

  testWidgets('键盘升起切换布局时保留光标和焦点', (tester) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(320, 640);
    addTearDown(() {
      tester.view.resetViewInsets();
      tester.view.resetPhysicalSize();
      tester.view.resetDevicePixelRatio();
    });
    await present(tester, [
      {
        'question': '您的想法',
        'options': ['推荐', '备选'],
      },
    ], (value) async {});
    await tester.enterText(find.byType(TextField), '我的想法');
    await tester.pump();
    tester.view.viewInsets = const FakeViewPadding(bottom: 400);
    await tester.pumpAndSettle();
    expect(
      tester.widget<EditableText>(find.byType(EditableText)).focusNode.hasFocus,
      isTrue,
    );
    expect(
      tester.widget<TextField>(find.byType(TextField)).controller!.text,
      '我的想法',
    );
    expect(tester.takeException(), isNull);
  });

  testWidgets('小屏带键盘时四道长题目可滚动回答，输入不丢失', (tester) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(320, 640);
    addTearDown(() {
      tester.view.resetViewInsets();
      tester.view.resetPhysicalSize();
      tester.view.resetDevicePixelRatio();
    });
    Map? result;
    await present(
      tester,
      [
        for (var i = 0; i < 4; i++)
          {
            'question': '长问题 $i，请在下面选择或输入',
            'options': ['第一项', '第二项', '第三项', '第四项'],
          },
      ],
      (answers) async {
        result = answers;
      },
    );
    tester.view.viewInsets = const FakeViewPadding(bottom: 310);
    await tester.pumpAndSettle();
    for (var i = 0; i < 4; i++) {
      final field = find.byKey(ValueKey('answer-$i'));
      await tester.ensureVisible(field);
      await tester.enterText(field, '第$i条');
      await tester.pumpAndSettle();
    }
    expect(tester.takeException(), isNull);
    await tester.tap(find.text('提交'));
    await tester.pumpAndSettle();
    expect(result, {for (var i = 0; i < 4; i++) 'q_$i': '第$i条'});
  });
}
