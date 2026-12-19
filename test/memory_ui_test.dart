import 'dart:async';
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:wbmobile/wb/memory_ui.dart';
import 'package:wbmobile/wb/rest.dart';

class _Rest extends Fake implements WbRest {
  @override
  Future<dynamic> memoryList() async => const [];
}

Widget _center({String owner = 'u1', String? session = 's1'}) => MaterialApp(
  home: Scaffold(
    body: SingleChildScrollView(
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

void _mockMemory(
  WidgetTester tester,
  FutureOr<Map> Function(String op, Map args) handle,
) {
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
}
