import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:wbmobile/wb/language.dart';
import 'package:wbmobile/wb/plan_dialog.dart';
import 'package:wbmobile/wb/questions.dart';

void main() {
  setUp(() => languages.apply('zh', const []));

  AskQuestion planQ() => const AskQuestion(
    id: 'q_0',
    text: '目标：找报表\n步骤：列出下载目录',
    header: 'WB_PLAN',
    options: [],
    multiple: false,
  );

  test(
    'WB_PLAN header identifies a plan card; other headers are ordinary questions',
    () {
      final parsed = AskQuestion.parse([
        {
          'id': 'q_0',
          'question': '计划正文',
          'header': 'WB_PLAN',
          'options': [
            {'label': 'x'},
          ],
        },
        {'id': 'q_1', 'question': '普通问题', 'header': '需求', 'options': []},
      ]);
      expect(parsed[0].isPlan, isTrue);
      expect(parsed[0].text, '计划正文');
      expect(parsed[1].isPlan, isFalse);
    },
  );

  testWidgets('four fixed buttons send fixed tokens and ignore option labels', (
    tester,
  ) async {
    Map<String, dynamic>? sent;
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: Builder(
            builder: (ctx) => TextButton(
              onPressed: () => showDialog<void>(
                context: ctx,
                builder: (_) => PlanDialog(
                  question: planQ(),
                  send: (answers) async {
                    sent = answers;
                    Navigator.of(ctx).pop();
                  },
                ),
              ),
              child: const Text('open'),
            ),
          ),
        ),
      ),
    );
    for (final entry in {
      tr.planApprove: 'wb:plan:approve',
      tr.planDelegate: 'wb:plan:delegate',
      tr.planPause: 'wb:plan:pause',
    }.entries) {
      sent = null;
      await tester.tap(find.text('open'));
      await tester.pumpAndSettle();
      expect(find.text('目标：找报表\n步骤：列出下载目录'), findsOneWidget);
      await tester.tap(find.text(entry.key));
      await tester.pumpAndSettle();
      expect(sent, {'q_0': entry.value});
      expect(find.byType(PlanDialog), findsNothing);
    }
  });

  testWidgets('adjust expands input and sends raw text after fixed token', (
    tester,
  ) async {
    Map<String, dynamic>? sent;
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: Builder(
            builder: (ctx) => TextButton(
              onPressed: () => showDialog<void>(
                context: ctx,
                builder: (_) => PlanDialog(
                  question: planQ(),
                  send: (answers) async {
                    sent = answers;
                    Navigator.of(ctx).pop();
                  },
                ),
              ),
              child: const Text('open'),
            ),
          ),
        ),
      ),
    );
    await tester.tap(find.text('open'));
    await tester.pumpAndSettle();
    await tester.tap(find.text(tr.planAdjust));
    await tester.pumpAndSettle();
    expect(find.byType(TextField), findsOneWidget);
    await tester.enterText(find.byType(TextField), '  只看 Download  ');
    await tester.tap(find.text(tr.planSubmitAdjust));
    await tester.pumpAndSettle();
    expect(sent, {'q_0': 'wb:plan:adjust\n  只看 Download  '});
  });

  testWidgets('send failure keeps dialog and draft for retry', (tester) async {
    var attempts = 0;
    Map<String, dynamic>? sent;
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: Builder(
            builder: (ctx) => TextButton(
              onPressed: () => showDialog<void>(
                context: ctx,
                builder: (_) => PlanDialog(
                  question: planQ(),
                  send: (answers) async {
                    attempts++;
                    if (attempts == 1) throw StateError('network');
                    sent = answers;
                    Navigator.of(ctx).pop();
                  },
                ),
              ),
              child: const Text('open'),
            ),
          ),
        ),
      ),
    );
    await tester.tap(find.text('open'));
    await tester.pumpAndSettle();
    await tester.tap(find.text(tr.planAdjust));
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(TextField), '改成只读');
    await tester.tap(find.text(tr.planSubmitAdjust));
    await tester.pumpAndSettle();
    expect(attempts, 1);
    expect(find.byType(PlanDialog), findsOneWidget);
    expect(find.text('改成只读'), findsOneWidget);
    await tester.tap(find.text(tr.planSubmitAdjust));
    await tester.pumpAndSettle();
    expect(sent, {'q_0': 'wb:plan:adjust\n改成只读'});
  });

  testWidgets('adjustment on a narrow phone cannot accidentally approve', (
    tester,
  ) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(320, 580);
    addTearDown(tester.view.reset);
    for (final lang in ['zh', 'en', 'ja', 'ko']) {
      languages.apply(lang, const []);
      await tester.pumpWidget(
        MaterialApp(
          key: ValueKey(lang),
          builder: (context, child) => MediaQuery(
            data: MediaQuery.of(
              context,
            ).copyWith(textScaler: const TextScaler.linear(1.3)),
            child: child!,
          ),
          home: Scaffold(
            body: PlanDialog(question: planQ(), send: (_) async {}),
          ),
        ),
      );
      await tester.pumpAndSettle();
      await tester.ensureVisible(find.text(tr.planAdjust));
      await tester.tap(find.text(tr.planAdjust));
      await tester.pumpAndSettle();
      expect(find.text(tr.planApprove), findsNothing);
      expect(find.text(tr.planDelegate), findsNothing);
      expect(find.byType(TextField), findsOneWidget);
      expect(tester.takeException(), isNull);
    }
  });
}
