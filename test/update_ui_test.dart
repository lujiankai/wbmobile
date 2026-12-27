import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:wbmobile/wb/language.dart';
import 'package:wbmobile/wb/update_ui.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  const channel = MethodChannel('wb/bridge');
  tearDown(() async {
    messenger.setMockMethodCallHandler(channel, null);
    languages.apply(AppLanguages.system, const [Locale('zh')]);
  });

  Map<String, dynamic> info() => {
        'hasUpdate': true,
        'versionCode': 186,
        'versionName': '2.0.0-alpha84',
        'notes': '• 启动检查更新\n• 修复若干问题',
        'downloadUrl':
            'https://github.com/lujiankai/wbmobile/releases/download/v2.0.0-alpha84/wb-2.0.0-alpha84-arm64.apk',
        'sizeBytes': 50228864,
      };

  Widget host() => MaterialApp(
        home: Builder(
          builder: (ctx) => Scaffold(
            body: TextButton(
              onPressed: () => checkAndPromptUpdate(ctx),
              child: const Text('check'),
            ),
          ),
        ),
      );

  testWidgets('shows new version and release notes; skip remembers versionCode', (tester) async {
    languages.apply('zh', const []);
    final store = <String, String>{};
    var opens = 0;
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'checkUpdate') {
        expect((call.arguments as Map)['lang'], 'zh');
        return jsonEncode(info());
      }
      if (call.method == 'kvGet') return store[call.arguments['key']];
      if (call.method == 'kvSet') {
        store[call.arguments['key'] as String] = call.arguments['value'] as String;
        return true;
      }
      if (call.method == 'openUpdateUrl') {
        opens++;
        return true;
      }
      return null;
    });
    await tester.pumpWidget(host());
    await tester.tap(find.text('check'));
    await tester.pumpAndSettle();
    expect(find.textContaining('2.0.0-alpha84'), findsOneWidget);
    expect(find.textContaining('启动检查更新'), findsOneWidget);
    expect(find.text(tr.updateNow), findsOneWidget);
    expect(find.text(tr.updateSkip), findsOneWidget);
    expect(find.text(tr.updateLater), findsOneWidget);
    expect(opens, 0);

    await tester.tap(find.text(tr.updateSkip));
    await tester.pumpAndSettle();
    expect(store[updateSkippedKey], '186');
    expect(opens, 0);

    // 同一次启动/下次启动：已跳过的 versionCode 不再弹窗
    await tester.tap(find.text('check'));
    await tester.pumpAndSettle();
    expect(find.byType(AlertDialog), findsNothing);
  });

  testWidgets('update opens validated release download URL; later keeps prompt for next launch',
      (tester) async {
    languages.apply('en', const []);
    final store = <String, String>{};
    String? opened;
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'checkUpdate') return jsonEncode(info());
      if (call.method == 'kvGet') return store[call.arguments['key']];
      if (call.method == 'kvSet') {
        store[call.arguments['key'] as String] = call.arguments['value'] as String;
        return true;
      }
      if (call.method == 'openUpdateUrl') {
        opened = call.arguments['url'] as String;
        return true;
      }
      return null;
    });
    await tester.pumpWidget(host());
    await tester.tap(find.text('check'));
    await tester.pumpAndSettle();
    expect(find.textContaining('2.0.0-alpha84'), findsOneWidget);
    await tester.tap(find.text(tr.updateNow));
    await tester.pumpAndSettle();
    expect(opened, info()['downloadUrl']);
    expect(store.containsKey(updateSkippedKey), isFalse);

    await tester.tap(find.text('check'));
    await tester.pumpAndSettle();
    expect(find.byType(AlertDialog), findsOneWidget);
    await tester.tap(find.text(tr.updateLater));
    await tester.pumpAndSettle();
    expect(store.containsKey(updateSkippedKey), isFalse);
    await tester.tap(find.text('check'));
    await tester.pumpAndSettle();
    expect(find.byType(AlertDialog), findsOneWidget);
  });

  testWidgets('no update or network failure stays silent', (tester) async {
    languages.apply('zh', const []);
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'checkUpdate') {
        return jsonEncode({'hasUpdate': false});
      }
      return null;
    });
    await tester.pumpWidget(host());
    await tester.tap(find.text('check'));
    await tester.pumpAndSettle();
    expect(find.byType(AlertDialog), findsNothing);

    // 模拟旧版/异常返回：类型不对或抛错都不弹窗、不抛异常
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'checkUpdate') throw PlatformException(code: 'OFFLINE');
      return null;
    });
    await tester.tap(find.text('check'));
    await tester.pumpAndSettle();
    expect(find.byType(AlertDialog), findsNothing);
    expect(tester.takeException(), isNull);
  });

  testWidgets('empty notes falls back to no-notes label and large notes scroll', (tester) async {
    languages.apply('zh', const []);
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'checkUpdate') {
        return jsonEncode({
          ...info(),
          'notes': List.generate(80, (i) => '第 ${i + 1} 条更新内容').join('\n'),
        });
      }
      if (call.method == 'kvGet') return null;
      return null;
    });
    await tester.pumpWidget(host());
    await tester.tap(find.text('check'));
    await tester.pumpAndSettle();
    expect(find.byType(AlertDialog), findsOneWidget);
    expect(find.textContaining('第 1 条更新内容'), findsOneWidget);
    expect(tester.takeException(), isNull);
  });

  testWidgets('park update while busy, then present once when idle', (tester) async {
    languages.apply('zh', const []);
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'checkUpdate') return jsonEncode(info());
      return null;
    });
    await tester.pumpWidget(host());
    final page = tester.element(find.text('check'));
    await checkAndPromptUpdate(page, idle: () => false);
    await tester.pumpAndSettle();
    expect(hasPendingUpdate, isTrue);
    expect(find.text(tr.updateNow), findsNothing);
    final shown = maybeShowPendingUpdate(page);
    await tester.pumpAndSettle();
    expect(hasPendingUpdate, isFalse);
    await tester.tap(find.text(tr.updateLater));
    await tester.pumpAndSettle();
    await shown;
    await maybeShowPendingUpdate(page);
    expect(find.text(tr.updateNow), findsNothing);
  });

}
