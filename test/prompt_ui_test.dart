import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:wbmobile/wb/language.dart';
import 'package:wbmobile/wb/prompt_ui.dart';

Map<String, dynamic> _state({
  String mode = 'default',
  String active = '',
  List<Map<String, String>> presets = const [],
  String effective = '<wb_core>fixed</wb_core>\n<wb_behavior mode="default">默认行为</wb_behavior>',
}) {
  return {
    'ok': true,
    'mode': mode,
    'activePresetId': active,
    'presets': presets,
    'effectivePrompt': effective,
    'effectiveChars': effective.length,
    'effectiveTokens': 123,
    'layers': {'core': 10, 'tools': 20, 'env': 30, 'memory': 0, 'behavior': 40, 'total': 123},
    'memoryEnabled': false,
    'envUpdatedAt': '2026-12-27T01:30:00+08:00',
    'levelName': '应用自身',
    'defaultBehavior': '默认行为',
  };
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  const channel = MethodChannel('wb/bridge');
  tearDown(() async {
    messenger.setMockMethodCallHandler(channel, null);
    languages.apply(AppLanguages.system, const [Locale('zh')]);
  });

  testWidgets('loads effective prompt, switches modes, manages presets and previews', (tester) async {
    languages.apply('zh', const []);
    var saved = _state();
    final saves = <Map<String, dynamic>>[];
    var resets = 0;
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'promptState') return jsonEncode(saved);
      if (call.method == 'promptSave') {
        final cfg = jsonDecode(call.arguments['config'] as String) as Map<String, dynamic>;
        saves.add(cfg);
        final ps = (cfg['presets'] as List).map((e) => Map<String, String>.from(e as Map)).toList();
        saved = _state(mode: cfg['mode'] as String, active: cfg['active'] as String, presets: ps);
        return jsonEncode(saved);
      }
      if (call.method == 'promptReset') {
        resets++;
        saved = _state(presets: saved['presets'] is List
            ? (saved['presets'] as List).map((e) => Map<String, String>.from(e as Map)).toList()
            : const []);
        return jsonEncode(saved);
      }
      return null;
    });

    await tester.pumpWidget(MaterialApp(
      home: Scaffold(body: SingleChildScrollView(child: PromptPanel())),
    ));
    await tester.pumpAndSettle();

    expect(find.text(tr.promptModeDefault), findsOneWidget);
    expect(find.text(tr.promptModeAppend), findsOneWidget);
    expect(find.text(tr.promptModeReplace), findsOneWidget);
    expect(find.textContaining('123'), findsWidgets);
    expect(find.text(tr.promptNoPresets), findsOneWidget);
    expect(find.textContaining('应用自身'), findsWidgets);

    // 没有预设时点“追加”应提示先选择/新建，不发保存
    await tester.tap(find.text(tr.promptModeAppend));
    await tester.pump();
    expect(saves, isEmpty);

    // 查看当前实际生效提示词
    await tester.tap(find.text(tr.promptPreview));
    await tester.pumpAndSettle();
    expect(find.text(tr.promptPreviewTitle), findsOneWidget);
    expect(find.textContaining('<wb_core>fixed</wb_core>'), findsOneWidget);
    await tester.tap(find.text(tr.close));
    await tester.pumpAndSettle();

    // 新建预设 -> 自动选中并切到追加模式
    await tester.tap(find.text(tr.promptNewPreset));
    await tester.pumpAndSettle();
    final fields = find.byType(TextField);
    await tester.enterText(fields.at(0), '简洁模式');
    await tester.enterText(fields.at(1), '先给结论，少寒暄。');
    await tester.tap(find.text(tr.save));
    await tester.pumpAndSettle();
    expect(saves.length, 1);
    expect(saves.last['mode'], 'append');
    expect((saves.last['presets'] as List).single['name'], '简洁模式');
    expect(find.text('简洁模式'), findsOneWidget);
    expect(find.text(tr.promptActive), findsOneWidget);

    // 切换到替换模式
    await tester.tap(find.text(tr.promptModeReplace));
    await tester.pumpAndSettle();
    expect(saves.last['mode'], 'replace');
    expect(find.text(tr.promptModeHelpReplace), findsOneWidget);

    // 恢复默认：预设保留
    await tester.tap(find.text(tr.promptRestoreDefault).first);
    await tester.pumpAndSettle();
    await tester.tap(find.widgetWithText(FilledButton, tr.promptRestoreDefault).last);
    await tester.pumpAndSettle();
    expect(resets, 1);
    expect(find.text('简洁模式'), findsOneWidget);

    // 删除预设
    await tester.tap(find.byIcon(Icons.delete_outline).first);
    await tester.pumpAndSettle();
    await tester.tap(find.widgetWithText(TextButton, tr.delete));
    await tester.pumpAndSettle();
    expect((saves.last['presets'] as List), isEmpty);
    expect(saves.last['mode'], 'default');
    expect(find.text(tr.promptNoPresets), findsOneWidget);
  });

  testWidgets('copy default behavior as a preset opens replace mode with full text', (tester) async {
    languages.apply('zh', const []);
    var saved = _state();
    final saves = <Map<String, dynamic>>[];
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'promptState') return jsonEncode(saved);
      if (call.method == 'promptSave') {
        final cfg = jsonDecode(call.arguments['config'] as String) as Map<String, dynamic>;
        saves.add(cfg);
        final ps = (cfg['presets'] as List).map((e) => Map<String, String>.from(e as Map)).toList();
        saved = _state(mode: cfg['mode'] as String, active: cfg['active'] as String, presets: ps);
        return jsonEncode(saved);
      }
      return null;
    });
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(body: SingleChildScrollView(child: PromptPanel())),
    ));
    await tester.pumpAndSettle();
    await tester.tap(find.text(tr.promptCopyDefault));
    await tester.pumpAndSettle();
    final fields = find.byType(TextField);
    expect((tester.widget<TextField>(fields.at(0))).controller!.text, tr.promptDefaultCopyName);
    expect((tester.widget<TextField>(fields.at(1))).controller!.text, '默认行为');
    // 空白替换被拦截
    await tester.enterText(fields.at(1), '   \n  ');
    await tester.tap(find.text(tr.save));
    await tester.pumpAndSettle();
    expect(saves, isEmpty);
    expect(find.text(tr.promptContentRequired), findsOneWidget);
    // 填回文字后保存：进入替换模式，原文不丢
    await tester.enterText(fields.at(1), '  保留前导空格\n第二行  ');
    await tester.tap(find.text(tr.save));
    await tester.pumpAndSettle();
    expect(saves.length, 1);
    expect(saves.last['mode'], 'replace');
    expect((saves.last['presets'] as List).single['content'], '  保留前导空格\n第二行  ');
  });

  testWidgets('all four languages fit on a narrow phone without overflow', (tester) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(320, 640);
    addTearDown(tester.view.reset);
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'promptState') {
        return jsonEncode(_state(presets: [
          {'id': 'p_1', 'name': '标准工作模式', 'content': '按步骤执行并报告结果。'},
        ], active: 'p_1', mode: 'append'));
      }
      return null;
    });
    for (final code in AppLanguages.names.keys) {
      languages.apply(code, const []);
      await tester.pumpWidget(MaterialApp(
        home: Scaffold(body: SingleChildScrollView(child: PromptPanel())),
      ));
      await tester.pumpAndSettle();
      expect(find.text(tr.promptModeDefault), findsOneWidget, reason: code);
      expect(find.text(tr.promptPresets), findsOneWidget, reason: code);
      expect(tester.takeException(), isNull, reason: code);
    }
  });

  testWidgets('shows load error and retry', (tester) async {
    languages.apply('en', const []);
    var calls = 0;
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'promptState') {
        calls++;
        if (calls == 1) throw PlatformException(code: 'FAIL', message: 'boom');
        return jsonEncode(_state());
      }
      return null;
    });
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(body: SingleChildScrollView(child: PromptPanel())),
    ));
    await tester.pumpAndSettle();
    expect(find.textContaining('boom'), findsOneWidget);
    await tester.tap(find.text(tr.promptRetry));
    await tester.pumpAndSettle();
    expect(find.text(tr.promptModeDefault), findsOneWidget);
  });

  testWidgets('native ok=false keeps the draft available for retry', (tester) async {
    languages.apply('zh', const []);
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'promptState') return jsonEncode(_state());
      if (call.method == 'promptSave') return jsonEncode({'ok': false, 'error': 'disk full'});
      return null;
    });
    await tester.pumpWidget(MaterialApp(home: Scaffold(
      body: SingleChildScrollView(child: PromptPanel()),
    )));
    await tester.pumpAndSettle();
    await tester.ensureVisible(find.text(tr.promptNewPreset));
    await tester.tap(find.text(tr.promptNewPreset));
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(TextField).first, 'preset');
    await tester.enterText(find.byType(TextField).last, 'my draft');
    await tester.tap(find.text(tr.save));
    await tester.pumpAndSettle();
    expect(find.text('my draft'), findsOneWidget);
    expect(find.text(tr.promptSaved), findsNothing);
    expect(find.textContaining('disk full'), findsWidgets);
  });

}
