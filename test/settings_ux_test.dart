import 'dart:async';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:wbmobile/wb/language.dart';
import 'package:wbmobile/wb/rest.dart';
import 'package:wbmobile/wb/sheets.dart';

class _LocalHttp extends HttpOverrides {}

class _Rest extends WbRest {
  _Rest() : super(8890, appKey: 'test', execKey: 'test');

  final posts = <String>[];
  final saves = <Map>[];
  final feishu = <String, dynamic>{
    'enabled': true,
    'ready': true,
    'appId': 'cli_12…7890',
    'hasSecret': true,
    'scope': 'im:message',
    'redirectUri': 'http://127.0.0.1:3846/',
    'identity': 'tenant',
  };
  final adb = {'pairingPort': 1234, 'connectPort': 2345};
  bool screen = false;
  bool engineBack = false;
  bool needRestart = false;
  final deleted = Completer<void>();

  @override
  Future<dynamic> getJson(String path) async {
    if (path == '/_env') return {'engineUp': engineBack};
    if (path == '/_connectors') {
      return {
        'ok': true,
        'feishu': {...feishu},
      };
    }
    if (path == '/_vscreen') {
      return {
        'running': screen,
        'displayId': screen ? 1 : -1,
        'width': 1080,
        'height': 2160,
        'priv': true,
      };
    }
    if (path == '/_adb') return {...adb};
    if (path.startsWith('/api/v1/sessions?')) {
      return [
        {'id': 'old', 'name': '旧对话'},
        {'id': 'active', 'name': '当前对话'},
      ];
    }
    return {};
  }

  @override
  Future<dynamic> postJson(String path, [Object? body]) async {
    posts.add(path);
    if (path == '/_connectors/save') {
      final request = body as Map;
      saves.add(request);
      feishu['enabled'] = request['enable'];
      feishu['scope'] = request['scope'] ?? feishu['scope'];
      feishu['redirectUri'] = request['redirect'] ?? feishu['redirectUri'];
    }
    if (path == '/_connectors/off') feishu['enabled'] = false;
    if (path == '/_connectors/clear') feishu.clear();
    if (path.startsWith('/_connectors/')) {
      return {
        'ok': true,
        'needRestart': needRestart,
        'feishu': {...feishu},
      };
    }
    if (path == '/_adb/discover') return {...adb};
    if (path == '/_vscreen/start') return {'ok': false, 'error': '模拟建屏失败'};
    if (path == '/_vscreen/stop') {
      screen = false;
      return {'ok': true, 'running': false};
    }
    if (path.endsWith('/marketplaces/browse')) {
      return [
        {'name': 'demo'},
        {'name': 'installed', 'status': 'enabled', 'installedPath': '/app'},
      ];
    }
    return {'ok': true};
  }

  @override
  String vscreenShotUrl() => '$base/example.jpg';

  @override
  Future<void> deleteSession(String id) => deleted.future;

  @override
  Future<bool> waitEngineBack({int tries = 50}) async => engineBack;

  @override
  Future<void> pluginUninstall(String id) async {}
}

Future<void> _open(WidgetTester tester, Widget panel) async {
  await tester.pumpWidget(
    MaterialApp(
      home: Scaffold(body: SingleChildScrollView(child: panel)),
    ),
  );
  await tester.pump();
}

Future<void> _tap(WidgetTester tester, String label) async {
  final target = find.text(label);
  await tester.ensureVisible(target);
  await tester.pump();
  await tester.tap(target);
  await tester.pumpAndSettle();
}

void main() {
  for (final code in AppLanguages.names.keys) {
    testWidgets('localization $code narrow settings and tool panels', (tester) async {
      languages.apply(code, const []);
      addTearDown(() => languages.apply(AppLanguages.system, const [Locale('zh')]));
      await tester.binding.setSurfaceSize(const Size(320, 700));
      addTearDown(() => tester.binding.setSurfaceSize(null));
      const channel = MethodChannel('wb/bridge');
      final messenger = tester.binding.defaultBinaryMessenger;
      messenger.setMockMethodCallHandler(channel, (call) async => call.method == 'kvGet' ? null : {});
      addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
      final rest = _Rest();
      for (final panel in [
        ConnectorPanel(rest: rest),
        AdbPanel(rest: rest),
        VscreenPanel(rest: rest),
        EnvPanel(env: const {'port': 8890}, onRestart: () async {}),
        const AppearancePanel(),
        const UsagePanel(usage: [{'t': 2000, 'c': 123.4, 'm': 'model-with-a-very-long-id'}]),
        CommandsPanel(commands: const [{'name': 'help'}], onRun: (_) {}),
        SkillsPanel(rest: rest),
        SessionsPanel(rest: rest, currentId: 'active', onPick: (_) async {}),
        ConfigPanel(options: [
          {'id': 'mode', 'currentValue': 'default', 'options': [
            for (final id in modeLabels.keys) {'value': id, 'name': id},
          ]},
        ], values: const {'mode': 'default'}, onSet: (_, _) async => true),
      ]) {
        await _open(tester, Padding(padding: const EdgeInsets.symmetric(horizontal: 16), child: panel));
        await tester.pumpAndSettle();
        if (panel is SkillsPanel) {
          await _tap(tester, tr.market);
          await tester.pumpAndSettle();
          expect(find.text('demo'), findsOneWidget);
        }
        expect(tester.takeException(), isNull, reason: panel.runtimeType.toString());
        expect(find.byType(panel.runtimeType), findsOneWidget);
        await tester.pumpWidget(const SizedBox());
      }
    });
  }

  test('区分网关拦截和引擎鉴权，仅 2xx 响应算成功删除', () async {
    await HttpOverrides.runWithHttpOverrides(() async {
      final server = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
      addTearDown(() => server.close(force: true));
      final rest = WbRest(server.port, appKey: 'app', execKey: 'exec');
      var denied = true;
      var status = 401;
      server.listen((request) async {
        request.response.statusCode = status;
        if (denied) request.response.headers.set('X-WB-Denied', '1');
        await request.response.close();
      });
      expect(await rest.healthStatus(), -1);
      status = 403;
      expect(await rest.healthStatus(), -1);
      denied = false;
      expect(await rest.healthStatus(), 403);
      await expectLater(rest.deleteSession('old'), throwsA(isA<WbRestError>()));
      status = 204;
      await rest.deleteSession('old');
    }, _LocalHttp());
  });

  testWidgets('关闭飞书不提交表单，保存时保留空凭证并更新回调地址', (tester) async {
    final rest = _Rest();
    await _open(tester, ConnectorPanel(rest: rest));
    const callback = 'http://127.0.0.1:8890/_connectors/oauth/callback';
    await tester.enterText(find.byType(TextField).at(3), callback);
    await _tap(tester, '关闭连接器');
    expect(rest.posts, ['/_connectors/off']);
    expect(rest.feishu['enabled'], isFalse);
    expect(find.text(callback), findsOneWidget);
    await _tap(tester, '保存并启用');
    expect(rest.saves.single, {'enable': true, 'redirect': callback});
    expect(find.text('cli_12…7890'), findsOneWidget);
  });

  testWidgets('飞书测试与授权保留关闭状态，回到应用时读取身份', (tester) async {
    final rest = _Rest();
    rest.feishu['enabled'] = false;
    await _open(tester, ConnectorPanel(rest: rest));
    await tester.enterText(find.byType(TextField).at(2), 'docx:document');
    await _tap(tester, '测试连接');
    expect(rest.saves.single, {'enable': false, 'scope': 'docx:document'});
    await tester.enterText(find.byType(TextField).at(3), '');
    await _tap(tester, '本人授权');
    await _tap(tester, '用飞书账号授权');
    expect(rest.saves.last, {'enable': false, 'redirect': ''});
    expect(rest.posts.last, '/_connectors/oauth/start');
    rest.feishu.addAll({'identity': 'user', 'userName': '测试账号'});
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.hidden);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.hidden);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pumpAndSettle();
    expect(find.text('你本人（测试账号）'), findsOneWidget);
  });

  testWidgets('重启中关闭飞书面板仍恢复连接，握手失败只提示一次', (tester) async {
    final rest = _Rest()
      ..needRestart = true
      ..engineBack = true;
    var reconnects = 0;
    await _open(
      tester,
      ConnectorPanel(
        rest: rest,
        onEngineRestarted: () async {
          reconnects++;
          throw StateError('模拟连接失败');
        },
      ),
    );
    final save = find.text('保存并启用');
    await tester.ensureVisible(save);
    await tester.tap(save);
    await tester.pump();
    expect(rest.posts.last, '/_env/restart');
    await _open(tester, const SizedBox());
    await tester.pump(const Duration(milliseconds: 850));
    await tester.pumpAndSettle();
    expect(find.textContaining('重连引擎'), findsOneWidget);
    await tester.pump(const Duration(seconds: 2));
    expect(reconnects, 1);
  });

  testWidgets('清除飞书凭证需要确认，取消时保留配置', (tester) async {
    final rest = _Rest();
    await _open(tester, ConnectorPanel(rest: rest));
    await _tap(tester, '清除凭证');
    await _tap(tester, '取消');
    expect(rest.posts, isEmpty);
    await _tap(tester, '清除凭证');
    await _tap(tester, '确认清除');
    expect(rest.posts, ['/_connectors/clear']);
    expect(find.text('cli_12…7890'), findsNothing);
    expect(find.text('im:message'), findsNothing);
  });

  testWidgets('虚拟屏启动错误不会被状态查询覆盖', (tester) async {
    final rest = _Rest();
    await _open(tester, VscreenPanel(rest: rest));
    await _tap(tester, '启动');
    expect(find.text('模拟建屏失败'), findsOneWidget);
    expect(
      tester
          .widget<FilledButton>(find.widgetWithText(FilledButton, '主页'))
          .onPressed,
      isNull,
    );
    expect(find.byType(Image), findsNothing);
  });

  testWidgets('滚动面板里的截图仅在抬手后点按，停止立即清除画面', (tester) async {
    final rest = _Rest()..screen = true;
    final provider = NetworkImage(
      rest.vscreenShotUrl(),
      headers: rest.imageHeaders,
    );
    final image = await tester.runAsync(
      () => createTestImage(width: 100, height: 200),
    );
    final cache = PaintingBinding.instance.imageCache;
    cache.putIfAbsent(
      provider,
      () =>
          OneFrameImageStreamCompleter(Future.value(ImageInfo(image: image!))),
    );
    addTearDown(() => cache.evict(provider));
    await _open(tester, VscreenPanel(rest: rest));
    await tester.pumpAndSettle();
    final shot = find.byType(Image);
    await tester.ensureVisible(shot);
    await tester.pumpAndSettle();
    final rect = tester.getRect(shot);
    expect(rect.size, const Size(230, 460));
    await tester.tapAt(rect.centerLeft - const Offset(10, 0));
    final drag = await tester.startGesture(rect.center);
    await tester.pump(const Duration(milliseconds: 180));
    await drag.moveBy(const Offset(0, 50));
    await drag.up();
    await tester.pumpAndSettle();
    expect(rest.posts, isEmpty);
    final touch = await tester.startGesture(tester.getCenter(shot));
    await tester.pump(const Duration(milliseconds: 180));
    expect(rest.posts, isEmpty);
    await touch.up();
    await tester.pumpAndSettle();
    expect(rest.posts, ['/_vscreen/tap?x=540&y=1080']);
    await _tap(tester, '停止');
    expect(shot, findsNothing);
  });

  testWidgets('无线 ADB 自动更新端口且不覆盖手动输入', (tester) async {
    final rest = _Rest();
    await _open(tester, AdbPanel(rest: rest));
    expect(find.text('1234'), findsNWidgets(2));
    rest.adb['pairingPort'] = 4567;
    rest.adb['connectPort'] = 5678;
    await tester.pump(const Duration(seconds: 2));
    await tester.pump();
    expect(find.text('4567'), findsNWidgets(2));
    await tester.enterText(find.byType(TextField).at(1), '8888');
    rest.adb['connectPort'] = 6789;
    await _tap(tester, '重新发现');
    await tester.pump(const Duration(seconds: 2));
    expect(find.text('8888'), findsOneWidget);
    expect(find.text('6789'), findsOneWidget);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('Web 口令说明页关闭不换口令，确认后只生成一次', (tester) async {
    var generated = 0;
    const channel = MethodChannel('wb/bridge');
    final messenger = tester.binding.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'webKey') {
        generated++;
        return 'test-web-key';
      }
      return {};
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
    await _open(
      tester,
      EnvPanel(env: const {'port': 8890}, onRestart: () async {}),
    );
    await _tap(tester, 'Web 控制台口令');
    await _tap(tester, '关闭');
    expect(generated, 0);
    await _tap(tester, 'Web 控制台口令');
    await _tap(tester, '生成并复制');
    expect(generated, 1);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('删除旧会话期间不可切换，成功后通知上层清理该会话草稿', (tester) async {
    final rest = _Rest();
    final changes = <String>[];
    await _open(
      tester,
      SessionsPanel(
        rest: rest,
        currentId: 'active',
        onPick: (id) async => changes.add('pick:$id'),
        onDeleted: (id) async => changes.add('delete:$id'),
      ),
    );
    await tester.tap(find.byIcon(Icons.delete_outline).first);
    await tester.pumpAndSettle();
    await tester.tap(find.text('删除'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 500));
    expect(
      tester.widget<ListTile>(find.byType(ListTile).last).enabled,
      isFalse,
    );
    expect(changes, isEmpty);
    rest.deleted.complete();
    await tester.pumpAndSettle();
    expect(changes, ['delete:old']);
  });

  testWidgets('安装成功且引擎恢复或卸载成功才通知上层', (tester) async {
    var changes = 0;
    final rest = _Rest();
    await _open(tester, SkillsPanel(rest: rest, onChanged: () => changes++));
    await _tap(tester, '市场');
    await _tap(tester, '安装');
    expect(changes, 0);
    rest.engineBack = true;
    await _tap(tester, '安装');
    expect(changes, 1);
    await _tap(tester, '卸载');
    expect(changes, 2);
  });
}
