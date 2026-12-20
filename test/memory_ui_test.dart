import 'dart:async';
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:wbmobile/wb/language.dart';
import 'package:wbmobile/wb/memory_ui.dart';
import 'package:wbmobile/wb/rest.dart';

class _Rest extends Fake implements WbRest {
  @override
  Future<dynamic> memoryList() async => const [];
}

Widget _center({String owner = 'u1', String? session = 's1'}) => MaterialApp(
  home: Scaffold(
    body: SingleChildScrollView(
      padding: const EdgeInsets.symmetric(horizontal: 16),
      child: MemoryCenterPanel(
        rest: _Rest(),
        ownerId: owner,
        sessionId: session,
        projectId: 'p1',
        projectName: '甲',
        enabled: true,
        onEnabledChanged: (_) {},
        onProjectChanged: (_, _) => fail('加载记忆列表不应切换项目'),
      ),
    ),
  ),
);

void _mockMemory(WidgetTester tester, FutureOr<Map> Function(String op, Map args) handle) {
  const bridge = MethodChannel('wb/bridge');
  final messenger = tester.binding.defaultBinaryMessenger;
  messenger.setMockMethodCallHandler(bridge, (call) async {
    if (call.method == 'kvGet') return '1';
    if (call.method != 'memCall') return null;
    final op = call.arguments['op'] as String;
    final args = jsonDecode(call.arguments['args'] as String) as Map;
    return jsonEncode(await handle(op, args));
  });
  addTearDown(() => messenger.setMockMethodCallHandler(bridge, null));
}

Map _row(String state, {String project = 'p2'}) => {
  'id': 'm-$project',
  'projectId': project,
  'scope': 'project',
  'summary': '记忆-$project',
  'revision': 7,
  'state': state,
};

void main() {
  for (final code in AppLanguages.names.keys) {
    testWidgets('localization $code narrow memory, project, editor and sharing controls', (tester) async {
      languages.apply(code, const []);
      addTearDown(() => languages.apply(AppLanguages.system, const [Locale('zh')]));
      await tester.binding.setSurfaceSize(const Size(320, 700));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      _mockMemory(tester, (op, args) {
        if (op == 'projects') {
          return {
            'items': [
              {'id': 'p1', 'name': '同一个项目名称'},
            ],
          };
        }
        if (op == 'list') {
          return {
            'items': [
              {
                ..._row(args['scope'] == 'pending' ? 'pending' : 'active', project: 'p1'),
                'type': 'exp',
                'updatedAt': 123456789,
              },
            ],
            'pendingCount': 3,
            'trashCount': 2,
          };
        }
        return {'ok': true};
      });
      await tester.pumpWidget(_center());
      await tester.pumpAndSettle();
      expect(find.textContaining('记忆-p1'), findsOneWidget);
      for (final label in [tr.pendingCount('3'), tr.all]) {
        await tester.ensureVisible(find.text(label));
        await tester.pumpAndSettle();
        await tester.tap(find.text(label));
        await tester.pumpAndSettle();
      }
      await tester.ensureVisible(find.textContaining('记忆-p1'));
      await tester.pumpAndSettle();
      await tester.tap(find.textContaining('记忆-p1'));
      await tester.pumpAndSettle();
      expect(find.text(tr.privateBody), findsOneWidget);
      expect(find.text(tr.allowExcerpts), findsNothing);
      final pref = find.widgetWithText(ChoiceChip, tr.preference).last;
      await tester.ensureVisible(pref);
      await tester.pumpAndSettle();
      await tester.tap(pref);
      await tester.pumpAndSettle();
      await tester.ensureVisible(find.text(tr.allowExcerpts));
      await tester.pumpAndSettle();
      await tester.tap(find.text(tr.allowExcerpts));
      await tester.pumpAndSettle();
      expect(find.text(tr.sharedBody), findsOneWidget);
    });
  }

  testWidgets('全部、回收站、待确认按记录显示项目，确认保留原项目和版本', (tester) async {
    Map? saved;
    _mockMemory(tester, (op, args) {
      switch (op) {
        case 'projects':
          return {
            'items': [
              {'id': 'p1', 'name': '甲'},
              {'id': 'p2', 'name': '乙'},
            ],
          };
        case 'list':
          return {
            'items': switch (args['scope']) {
              'pending' => [_row('pending')],
              'trash' => [_row('trashed')],
              _ => [_row('active'), _row('active', project: 'unlisted')],
            },
            'pendingCount': 1,
            'trashCount': 1,
          };
        case 'save':
          saved = args;
          return {'ok': true};
        default:
          fail('意外调用 $op');
      }
    });
    await tester.pumpWidget(_center());
    await tester.pumpAndSettle();
    expect(find.textContaining('项目 · 乙'), findsOneWidget);
    expect(find.textContaining('项目 · unlisted'), findsOneWidget);
    for (final tab in ['回收站', '待确认 1']) {
      await tester.tap(find.text(tab));
      await tester.pumpAndSettle();
      expect(find.textContaining('项目 · 乙'), findsOneWidget);
      expect(find.textContaining('项目 · 甲'), findsNothing);
      expect(find.text('当前项目：甲'), findsOneWidget);
    }
    await tester.ensureVisible(find.text('确认保存'));
    await tester.tap(find.text('确认保存'));
    await tester.pumpAndSettle();
    expect(saved?['owner'], 'u1');
    expect(saved?['id'], 'm-p2');
    expect(saved?['scope'], 'project');
    expect(saved?['projectId'], 'p2');
    expect(saved?['revision'], 7);
    expect(saved?['confirm'], true);
  });

  testWidgets('没有会话也能查项目名，切账号后丢弃旧项目表与记忆列表', (tester) async {
    final oldNames = Completer<Map>();
    final oldRows = Completer<Map>();
    _mockMemory(tester, (op, args) {
      if (op == 'projects') {
        if (args['owner'] == 'u1') return oldNames.future;
        return {
          'items': [
            {'id': 'p2', 'name': '新项目'},
          ],
        };
      }
      if (op == 'list') {
        if (args['owner'] == 'u1') return oldRows.future;
        return {
          'items': [_row('active')],
        };
      }
      fail('意外调用 $op');
    });
    await tester.pumpWidget(_center(session: null));
    await tester.pumpAndSettle();
    await tester.pumpWidget(_center(owner: 'u2', session: null));
    await tester.pumpAndSettle();
    expect(find.textContaining('项目 · 新项目'), findsOneWidget);
    oldNames.complete({
      'items': [
        {'id': 'p2', 'name': '旧项目'},
      ],
    });
    oldRows.complete({
      'items': [_row('active', project: 'old')],
    });
    await tester.pumpAndSettle();
    expect(find.textContaining('项目 · 新项目'), findsOneWidget);
    expect(find.textContaining('旧项目'), findsNothing);
    expect(find.text('记忆-old'), findsNothing);
  });

  testWidgets('移除条目后等完整估算返回才展示 token 总数', (tester) async {
    Widget bar(int tokens) => MaterialApp(
      home: Scaffold(
        body: MemoryRefBar(count: 1, tokens: tokens, onOpen: () {}),
      ),
    );
    await tester.pumpWidget(bar(0));
    expect(find.textContaining('等待重新估算'), findsOneWidget);
    expect(find.textContaining('token'), findsNothing);
    await tester.pumpWidget(bar(48));
    expect(find.textContaining('预计 48 token'), findsOneWidget);
  });

  testWidgets('手动记忆正文默认关闭，明确打开后才保存引用授权', (tester) async {
    Map? saved;
    _mockMemory(tester, (op, args) {
      if (op == 'save') saved = args;
      return {'ok': true};
    });
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: Builder(
            builder: (context) => TextButton(
              onPressed: () => showMemoryEditDialog(
                context,
                ownerId: 'u1',
                projectId: '',
                projectName: '',
                prefillSummary: '工具链',
                prefillBody: '只存本机的内容',
              ),
              child: const Text('编辑'),
            ),
          ),
        ),
      ),
    );
    await tester.tap(find.text('编辑'));
    await tester.pumpAndSettle();
    expect(find.text('正文 / 备注（只存本机）'), findsOneWidget);
    await tester.ensureVisible(find.text('允许引用相关正文'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('允许引用相关正文'));
    await tester.pumpAndSettle();
    expect(find.text('正文（按需引用片段）'), findsOneWidget);
    await tester.tap(find.text('保存'));
    await tester.pumpAndSettle();
    expect(saved?['shareBody'], isTrue);
  });
}
