import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:wbmobile/main.dart' show WbApp, cleanUserText;

const _draft = '帮我检查这份草稿';
const _file = 'draft.txt';
const _photo = 'photo.jpg';

// 走真实的 WbRest 请求与解码流程，不访问设备或本机端口。
class _Gateway extends HttpOverrides {
  @override
  HttpClient createHttpClient(SecurityContext? context) => _Client();
}

class _Client extends Fake implements HttpClient {
  @override
  Duration? connectionTimeout;

  @override
  Duration idleTimeout = Duration.zero;

  @override
  set findProxy(String Function(Uri)? value) {}

  @override
  Future<HttpClientRequest> openUrl(String method, Uri url) async {
    final body = switch (url.path) {
      '/_env' => {'engineUp': true},
      '/api/v1/auth/account/status' => {
        'authenticated': true, 'account': {'userId': 'test-user'},
      },
      '/api/v1/health' => {'ok': true},
      '/_attach' => {'path': '/sdcard/${url.queryParameters['name']}'},
      '/api/v1/sessions' => {
        'sessions': [
          {'id': 'original', 'name': '原对话'},
          {'id': 'new', 'name': '另一对话'},
        ],
      },
      '/api/v1/sessions/original/replay' => {'events': []},
      '/api/v1/sessions/replayed/replay' => {
        'events': [
          for (final part in ['部分', '回答'])
            {'update': {
              'sessionUpdate': 'agent_message_chunk',
              '_meta': {'codebuddy.ai/messageId': 'm1'},
              'content': {'text': part},
            }},
          for (final pair in [('m2', '已完成回答'), ('m3', '又停了')])
            {'update': {
              'sessionUpdate': 'agent_message_chunk',
              'messageId': pair.$1,
              '_meta': {'codebuddy.ai/requestId': 'r2'},
              'content': {'text': pair.$2},
            }},
          {'update': {
            'sessionUpdate': 'agent_message_chunk', 'messageId': 'm4',
            'content': {'text': '中断'},
          }},
          {'update': {'sessionUpdate': 'session_end', 'stopReason': 'cancelled'}},
        ],
      },
      '/api/v1/sessions/new/replay' => {
        'events': [
          {
            'update': {
              'sessionUpdate': 'user_message_chunk',
              'content': {'text': '另一会话的历史消息'},
            },
          },
          {'update': {'sessionUpdate': 'usage_update', 'used': 91, 'size': 100}},
          {'update': {'sessionUpdate': 'usage_update', 'used': 0, 'size': 0}},
        ],
      },
      _ => throw UnsupportedError('$method $url'),
    };
    return _Request(body);
  }
}

class _Headers extends Fake implements HttpHeaders {
  @override
  void set(String name, Object value, {bool preserveHeaderCase = false}) {}
}

class _Request extends Fake implements HttpClientRequest {
  _Request(this.body);
  final Object body;

  @override
  final headers = _Headers();

  @override
  bool followRedirects = true;

  @override
  void add(List<int> data) {}

  @override
  Future<HttpClientResponse> close() async => _Response(body);
}

class _Response extends Fake implements HttpClientResponse {
  _Response(this.body);
  final Object body;

  @override
  int get statusCode => HttpStatus.ok;

  @override
  Stream<T> transform<T>(StreamTransformer<List<int>, T> transformer) =>
      Stream<List<int>>.value(
        utf8.encode(jsonEncode(body)),
      ).transform(transformer);
}

class _Bridge {
  int port = 8890;
  String session = 'original';
  bool failPrompt = false;
  bool rejectAnswer = false;
  bool restoring = false;
  bool restoredResult = false;
  bool failResume = false;
  bool largePhoto = false;
  bool enableMemory = false;
  bool activeMemory = true;
  Completer<void>? pendingCommit;
  final memoryEvents = <String>[];
  static const block = '<system-reminder data-role="memory">模拟记忆</system-reminder>';
  final calls = <MethodCall>[];
  late MockStreamHandlerEventSink events;
  int _seq = 0;

  Iterable<MethodCall> requests(String method) =>
      calls.where((call) => call.method == method);

  void update(String type, Map<String, Object> data) {
    emit({
      'method': 'session/update',
      'params': {
        'sessionId': session,
        'update': {'sessionUpdate': type, ...data},
      },
    });
  }

  void finish([String reason = 'end_turn']) {
    emit({'id': 1, 'result': {'stopReason': reason}});
  }

  void emit(Map<String, Object> message) {
    events.success({
      'seq': ++_seq,
      'turn': requests('acpPrompt').last.arguments['turn'],
      'raw': jsonEncode(message),
    });
  }

  Future<Object?> handle(MethodCall call) async {
    calls.add(call);
    switch (call.method) {
      case 'env':
        return {
          'port': port, 'acpSession': session, 'acpReady': port > 0,
          if (restoring) 'acpTurn': 'background-token',
          if (restoring) 'acpAnswered': ['acp:10'],
          if (restoredResult) 'acpLastCompleted': true,
        };
      case 'retryStartup':
        port = 8890;
        return true;
      case 'gatewayKeys':
        return {'app': 'test', 'exec': 'test-exec'};
      case 'kvGet':
        if (enableMemory && call.arguments['key'] == 'memory.enabled') return '1';
        if (enableMemory && activeMemory && call.arguments['key'] == 'memory.active') return '1';
        return null;
      case 'memCall':
        final op = call.arguments['op'] as String;
        memoryEvents.add(op);
        if (op == 'ownerId') return '{"owner":"fake-owner"}';
        if (op == 'commit') {
          expect(jsonDecode(call.arguments['args'])['gen'], 2);
          await pendingCommit?.future;
        }
        if (op == 'preview' || op == 'commit') {
          return jsonEncode({
            'items': [{'id': 'm1', 'revision': 3, 'summary': '模拟记忆', 'type': 'exp', 'tokens': 5}],
            'block': block, 'totalTokens': 8, 'gen': 2,
          });
        }
        return '{"ok":true}';
      case 'acpModels':
        return jsonEncode({
          'currentModelId': 'sample',
          'availableModels': [
            {
              'modelId': 'sample', 'name': 'Model with a very long name',
              '_meta': {'credits': 'x0.29'},
            },
          ],
        });
      case 'acpConfigOptions':
        return jsonEncode([
          {'id': 'mode', 'currentValue': 'default'},
        ]);
      case 'acpStoppedReplies':
        return call.arguments['sessionId'] == 'replayed' ? ['m:m1', 'r:r2'] : <String>[];
      case 'acpReplay':
        if (restoring) {
          for (final id in [10, 11]) {
            events.success({
              'seq': ++_seq, 'turn': 'background-token',
              'raw': jsonEncode({
                'method': 'session/request_permission', 'id': id,
                'params': {
                  'sessionId': session,
                  'toolCall': {'title': '后台操作 $id'},
                  'options': [{'kind': 'allow_once', 'optionId': 'allow_once'}],
                },
              }),
            });
          }
        }
        return 0;
      case 'acpNewSession':
        return session = 'new';
      case 'acpCall':
        if (call.arguments['method'] == '_codebuddy.ai/resolveInterruption' && rejectAnswer) {
          return '{"resolved":false,"queued":false}';
        }
        if (call.arguments['method'] == 'session/resume') {
          if (failResume) throw PlatformException(code: 'RESUME_FAILED');
          session = jsonDecode(call.arguments['params'])['sessionId'] as String;
        }
        return '{}';
      case 'compressPhoto':
        return Uint8List.fromList([255, 216, 255, 217]);
      case 'pickFile':
        if (largePhoto) {
          return {'name': _photo, 'bytes': Uint8List(3 * 1024 * 1024)};
        }
        return {'name': _file, 'bytes': utf8.encode('draft')};
      case 'acpPrompt':
        if (failPrompt) throw PlatformException(code: 'SEND_FAILED');
        return true;
      case 'acpConnect':
      case 'acpCancel':
      case 'acpReply':
      case 'kvSet':
      case 'systemBars':
        return true;
      default:
        throw MissingPluginException(call.method);
    }
  }

  Future<void> launch(WidgetTester tester) async {
    await tester.binding.setSurfaceSize(const Size(360, 800));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    final messenger = tester.binding.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(
      const MethodChannel('wb/bridge'),
      handle,
    );
    messenger.setMockStreamHandler(
      const EventChannel('wb/events'),
      MockStreamHandler.inline(
        onListen: (_, sink) {
          events = sink;
        },
      ),
    );
    await tester.pumpWidget(const WbApp());
    if (restoring) {
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 500));
    } else {
      await tester.pumpAndSettle();
    }
  }
}

String _input(WidgetTester tester) =>
    tester.widget<TextField>(find.byType(TextField)).controller!.text;

Future<void> _tap(WidgetTester tester, Finder target) async {
  await tester.tap(target);
  await tester.pumpAndSettle();
}

Future<void> _compose(WidgetTester tester) async {
  await tester.enterText(find.byType(TextField), _draft);
  await _tap(tester, find.byTooltip('添加附件'));
  expect(find.text(_file), findsOneWidget);
}

Future<void> _send(WidgetTester tester, [String? text]) async {
  if (text != null) {
    await tester.enterText(find.byType(TextField), text);
    await tester.pump();
  }
  await tester.tap(find.byTooltip('发送'));
  await tester.pump();
}

Future<void> _switchTo(WidgetTester tester, String name) async {
  await _tap(tester, find.byTooltip('菜单'));
  await _tap(tester, find.text('会话'));
  await _tap(tester, find.text(name));
}

Future<_Bridge> _showPermission(WidgetTester tester) async {
  final bridge = _Bridge();
  await bridge.launch(tester);
  expect(find.text('每次询问'), findsOneWidget);
  await _send(tester, '查询群聊');
  bridge.emit({
    'jsonrpc': '2.0',
    'id': 73,
    'method': 'session/request_permission',
    'params': {
      'sessionId': bridge.session,
      'toolCall': {'toolCallId': 'call-1', 'title': '查询群聊'},
      'options': [
        {'kind': 'allow_always', 'optionId': 'allow_always'},
        {'kind': 'reject_once', 'optionId': 'reject-12'},
        {'kind': 'allow_once', 'optionId': 'grant-34'},
      ],
    },
  });
  // 正在运行的对话会持续显示进度动画，不能等待所有动画结束。
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 500));
  expect(find.text('允许一次'), findsOneWidget);
  expect(bridge.requests('acpReply'), isEmpty);
  return bridge;
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  setUp(() {
    final previous = HttpOverrides.current;
    HttpOverrides.global = _Gateway();
    addTearDown(() => HttpOverrides.global = previous);
  });

  test('单独回放和合并回放均不展示记忆块', () {
    expect(cleanUserText(_Bridge.block), isEmpty);
    expect(cleanUserText('<user_query>原文</user_query>${_Bridge.block}'), '原文');
    expect(cleanUserText('原文${_Bridge.block}'), '原文');
  });

  testWidgets('用量不四舍五入，收起提醒后仅升级时再提示，压缩保留草稿', (tester) async {
    final bridge = _Bridge();
    await bridge.launch(tester);
    await tester.binding.setSurfaceSize(const Size(320, 700));
    await _send(tester, '回顾');
    void usage(int used) => bridge.update('usage_update', {
      'used': used, 'size': 1000, '_meta': {'codebuddy.ai/requestCredits': 15.49},
    });
    usage(699);
    await tester.pump();
    expect(find.textContaining('上下文已用'), findsNothing);
    usage(700);
    await tester.pump();
    expect(find.text('上下文已用 70%'), findsOneWidget);
    expect(find.text('压缩上下文'), findsNothing);
    await tester.tap(find.byTooltip('收起上下文提醒'));
    usage(899);
    await tester.pump();
    expect(find.textContaining('上下文已用'), findsNothing);
    usage(900);
    bridge.update('usage_update', {'used': 0, 'size': 0});
    await tester.pump();
    expect(find.text('上下文已用 90%'), findsOneWidget);
    expect(tester.widget<TextButton>(find.widgetWithText(TextButton, '压缩上下文')).onPressed, isNull);
    expect(tester.widget<TextButton>(find.widgetWithText(TextButton, '新建对话')).onPressed, isNull);
    bridge.finish();
    await tester.pumpAndSettle();
    expect(find.text('会话累计 15.49 积分'), findsOneWidget);
    expect(find.textContaining('本轮 15.49 积分'), findsOneWidget);
    expect(find.text(' x0.29'), findsOneWidget);
    await _compose(tester);
    await tester.tap(find.text('压缩上下文'));
    await tester.pump();
    final args = bridge.requests('acpPrompt').last.arguments as Map;
    expect(args['text'], '/compact');
    expect(args['parts'] ?? '', isEmpty);
    expect(_input(tester), _draft);
    expect(find.widgetWithText(Chip, _file), findsOneWidget);
    bridge.update('agent_message_chunk', {
      'content': [{'type': 'text', 'text': '<conversation_history_summary><summary>内部摘要</summary></conversation_history_summary>'}],
      '_meta': {'codebuddy.ai/isCompactInternal': true},
    });
    bridge.finish();
    await tester.pumpAndSettle();
    expect(find.textContaining('内部摘要'), findsNothing);
    expect(find.textContaining('上下文已压缩'), findsOneWidget);
    expect(find.textContaining('上下文已用'), findsNothing);
    await _send(tester);
    usage(700);
    bridge.finish();
    await tester.pumpAndSettle();
    expect(find.text('上下文已用 70%'), findsOneWidget);
    expect(find.text('会话累计 30.98 积分'), findsOneWidget);
  });

  testWidgets('回放恢复提醒，取消压缩不清除，新建会话保留旧草稿和旧用量', (tester) async {
    final bridge = _Bridge()..enableMemory = true;
    await bridge.launch(tester);
    await _switchTo(tester, '另一对话');
    expect(find.text('上下文已用 91%'), findsOneWidget);
    await _switchTo(tester, '原对话');
    expect(find.textContaining('上下文已用'), findsNothing);
    await _send(tester, '检查');
    bridge.update('usage_update', {'used': 93, 'size': 100});
    bridge.finish();
    await tester.pumpAndSettle();
    await tester.tap(find.text('压缩上下文'));
    await tester.pump();
    bridge.update('agent_message_chunk', {'content': {'text': '<cb_summary>只有开头'}});
    bridge.update('session_info_update', {
      '_meta': {'codebuddy.ai/compact-cancelled': true},
    });
    bridge.finish();
    await tester.pumpAndSettle();
    expect(find.text('上下文已用 93%'), findsOneWidget);
    expect(find.textContaining('上下文已压缩'), findsNothing);
    expect(bridge.memoryEvents, isNot(contains('compacted')));
    await _compose(tester);
    await _tap(tester, find.widgetWithText(TextButton, '新建对话'));
    expect(bridge.requests('acpNewSession'), hasLength(1));
    expect(find.textContaining('上下文已用'), findsNothing);
    expect(_input(tester), isEmpty);
    await _switchTo(tester, '原对话');
    expect(_input(tester), _draft);
    expect(find.text('上下文已用 93%'), findsOneWidget);
  });

  testWidgets('自动压缩后显示后续回答和最新占用，只重置一次记忆预算', (tester) async {
    final bridge = _Bridge()..enableMemory = true;
    await bridge.launch(tester);
    await _send(tester, '分析');
    bridge.update('usage_update', {'used': 99, 'size': 100});
    bridge.update('agent_message_chunk', {
      '_meta': {'codebuddy.ai/isCompactInternal': true, 'codebuddy.ai/messageId': 'a'},
      'content': [{'type': 'text', 'text': '<summary>内部摘要'}],
    });
    bridge.update('agent_message_chunk', {'messageId': 'a', 'content': '</summary>'});
    bridge.update('agent_message_chunk', {'messageId': 'b', 'content': [{'text': '这是最终回复'}]});
    bridge.update('usage_update', {'used': 73, 'size': 100});
    bridge.finish();
    await tester.pumpAndSettle();
    expect(find.textContaining('内部摘要'), findsNothing);
    expect(find.textContaining('这是最终回复', findRichText: true), findsWidgets);
    expect(find.text('上下文已用 73%'), findsOneWidget);
    expect(bridge.memoryEvents.where((e) => e == 'compacted'), hasLength(1));
  });

  testWidgets('工具未完成不会显示成功，通知停止保留部分回复并同步轨迹', (tester) async {
    final bridge = _Bridge();
    await bridge.launch(tester);
    await _send(tester, '请查询');
    bridge.update('tool_call', {'toolCallId': 'tool-1', 'title': '查询', 'status': 'in_progress'});
    await tester.pump();
    expect(find.textContaining('执行中 · 剩余 1 步'), findsOneWidget);
    expect(find.textContaining('已完成'), findsNothing);
    bridge.update('agent_message_chunk', {'content': '部分回复'});
    bridge.finish('cancelled');
    await tester.pumpAndSettle();
    expect(find.textContaining('已停止 · 1 次工具调用'), findsOneWidget);
    expect(find.textContaining('部分回复', findRichText: true), findsWidgets);
    await _tap(tester, find.text('轨迹'));
    expect(find.text('4 字 · 已停止'), findsOneWidget);
    expect(find.text('已停止 · 查询'), findsOneWidget);
    expect(find.textContaining('已完成'), findsNothing);
  });

  testWidgets('页面重建时恢复当前任务，只展示尚未回答的授权并使用原轮次回包', (tester) async {
    final bridge = _Bridge()..restoring = true;
    await bridge.launch(tester);
    expect(find.textContaining('后台操作 10'), findsNothing);
    expect(find.textContaining('后台操作 11'), findsOneWidget);
    await tester.tap(find.text('允许一次'));
    await tester.pump(const Duration(milliseconds: 500));
    final reply = bridge.requests('acpReply').single.arguments as Map;
    expect(reply['turn'], 'background-token');
    expect(reply['id'], 11);
    bridge.events.success({
      'seq': 3, 'turn': 'background-token',
      'raw': jsonEncode({'id': 12, 'result': {'stopReason': 'end_turn'}}),
    });
    await tester.pumpAndSettle();
    expect(find.byTooltip('发送'), findsOneWidget);
    expect(bridge.requests('acpPrompt'), isEmpty);
  });

  testWidgets('从已完成任务重建页面后恢复会话和上下文', (tester) async {
    final bridge = _Bridge()..restoredResult = true..session = 'new';
    await bridge.launch(tester);
    expect(find.text('上下文已用 91%'), findsOneWidget);
    expect(find.textContaining('另一会话的历史消息', findRichText: true), findsWidgets);
    expect(bridge.requests('acpPrompt'), isEmpty);
  });

  testWidgets('历史回放按消息编号合并分块，只将已中止的回答标记为停止', (tester) async {
    final bridge = _Bridge()..restoredResult = true..session = 'replayed';
    await bridge.launch(tester);
    expect(find.text('已停止'), findsNWidgets(3));
    await _tap(tester, find.text('轨迹'));
    expect(find.text('4 字 · 已停止'), findsOneWidget);
    expect(find.text('5 字 · 已完成'), findsOneWidget);
    expect(find.text('3 字 · 已停止'), findsOneWidget);
    expect(find.text('2 字 · 已停止'), findsOneWidget);
    expect(find.textContaining('输出中'), findsNothing);
  });

  testWidgets('通知停止时关闭待授权面板，不能回送过期决定', (tester) async {
    final bridge = await _showPermission(tester);
    bridge.finish('cancelled');
    await tester.pumpAndSettle();
    expect(find.text('允许一次'), findsNothing);
    expect(bridge.requests('acpReply'), isEmpty);
    expect(find.byTooltip('发送'), findsOneWidget);
  });

  testWidgets('自定义回答替换单选，未送达可重试，不污染下一条消息', (tester) async {
    final bridge = _Bridge()..rejectAnswer = true;
    await bridge.launch(tester);
    await _send(tester, '给我两个方案');
    await tester.enterText(find.byType(TextField), '聊天草稿');
    bridge.update('session_info_update', {
      '_meta': {'codebuddy.ai/interruptionRequest': {
        'toolName': 'AskUserQuestion', 'toolCallId': 'ask1', 'interruptionId': 'ir-ask1',
        'toolInput': {'questions': [{
          'question': '用哪种方式？',
          'options': [{'label': '本地', 'description': '只保存在手机中'}, {'label': '在线'}],
        }]},
      }},
    });
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 400));
    expect(find.text('只保存在手机中'), findsOneWidget);
    final editor = find.byKey(const ValueKey('answer-0'));
    final submit = find.widgetWithText(FilledButton, '提交');
    expect(tester.widget<FilledButton>(submit).onPressed, isNull);
    await tester.tap(find.text('本地'));
    await tester.pump();
    expect(tester.widget<FilledButton>(submit).onPressed, isNotNull);
    await tester.enterText(editor, '  先看看\n不要执行  ');
    await tester.pump();
    await tester.tap(submit);
    await tester.pump();
    expect(find.textContaining('内容已保留'), findsOneWidget);
    expect(tester.widget<TextField>(editor).controller!.text, '  先看看\n不要执行  ');
    bridge.rejectAnswer = false;
    await tester.tap(submit);
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 400));
    final sent = bridge.requests('acpCall').where(
      (e) => e.arguments['method'] == '_codebuddy.ai/resolveInterruption');
    expect(sent, hasLength(2));
    for (final call in sent) {
      expect(jsonDecode(call.arguments['params']), {
        'sessionId': 'original', 'toolCallId': 'ask1', 'interruptionId': 'ir-ask1',
        'decision': 'allow', 'answers': {'q_0': '先看看\n不要执行'},
      });
    }
    bridge.finish();
    await tester.pumpAndSettle();
    expect(_input(tester), '聊天草稿');
    expect(bridge.requests('acpPrompt'), hasLength(1));
  });

  testWidgets('直接提问按原请求编号返回多选和自定义补充，重复事件只回答一次', (tester) async {
    final bridge = _Bridge();
    await bridge.launch(tester);
    await _send(tester, '选择资料');
    for (var i = 0; i < 2; i++) {
      bridge.emit({
        'method': '_codebuddy.ai/question', 'id': 37,
        'params': {
          'sessionId': 'original', 'toolCallId': 'ask2', 'inputType': 'question',
          'schema': {'questions': [{
            'id': 'files', 'question': '要哪些资料？', 'multiSelect': true,
            'options': ['报告', '表格', '截图'],
          }]},
        },
      });
    }
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 400));
    expect(find.text('需要你回答'), findsOneWidget);
    await tester.tap(find.text('报告'));
    await tester.pump();
    await tester.tap(find.text('表格'));
    await tester.pump();
    await tester.enterText(find.byKey(const ValueKey('answer-0')), ' 另附说明 ');
    await tester.pump();
    await tester.tap(find.text('提交'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 400));
    expect(find.text('需要你回答'), findsNothing);
    final args = bridge.requests('acpReply').single.arguments;
    expect(args['id'], 37);
    expect(args['turn'], bridge.requests('acpPrompt').single.arguments['turn']);
    expect(jsonDecode(args['result']), {
      'outcome': 'submitted', 'answers': {'files': ['报告', '表格', '另附说明']},
    });
    expect(bridge.requests('acpCall'), isEmpty);
    bridge.finish();
    await tester.pumpAndSettle();
  });

  testWidgets('直接提问跳过不回传未提交的输入', (tester) async {
    final bridge = _Bridge();
    await bridge.launch(tester);
    await _send(tester, '开放题');
    bridge.emit({
      'method': '_codebuddy.ai/question', 'id': 'q77',
      'params': {
        'sessionId': 'original',
        'schema': {'questions': [{'question': '写什么？'}]},
      },
    });
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 400));
    await tester.enterText(find.byKey(const ValueKey('answer-0')), '不发送这段');
    await tester.pump();
    await tester.tap(find.text('跳过'));
    await tester.pump();
    final args = bridge.requests('acpReply').single.arguments;
    expect(args['id'], 'q77');
    expect(jsonDecode(args['result']), {'outcome': 'cancelled'});
    bridge.finish();
    await tester.pumpAndSettle();
  });

  testWidgets('重复提问只展示一次，通知停止不发送回答', (tester) async {
    final bridge = _Bridge();
    await bridge.launch(tester);
    await _send(tester, '问我');
    final ir = {
      'toolName': 'AskUserQuestion', 'toolCallId': 'a', 'interruptionId': 'b',
      'toolInput': {'questions': [{'question': '选择一个', 'options': ['A', 'B']}]},
    };
    bridge.update('interruption_request', ir);
    bridge.update('session_info_update', {'_meta': {'codebuddy.ai/interruptionRequest': ir}});
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 500));
    expect(find.text('需要你回答'), findsOneWidget);
    await tester.enterText(find.byKey(const ValueKey('answer-0')), '停止后不发送');
    await tester.pump();
    bridge.finish('cancelled');
    await tester.pumpAndSettle();
    expect(find.text('需要你回答'), findsNothing);
    expect(bridge.requests('acpCall'), isEmpty);
  });

  testWidgets('发送等待记忆确认时修改正文，不会发出旧消息或覆盖新草稿', (tester) async {
    final gate = Completer<void>();
    final bridge = _Bridge()..enableMemory = true..pendingCommit = gate;
    await bridge.launch(tester);
    await _compose(tester);
    await _send(tester);
    expect(bridge.memoryEvents, contains('commit'));
    await tester.enterText(find.byType(TextField), '新草稿');
    gate.complete();
    await tester.pumpAndSettle();
    expect(bridge.requests('acpPrompt'), isEmpty);
    expect(_input(tester), '新草稿');
    expect(find.widgetWithText(Chip, _file), findsOneWidget);
    expect(bridge.memoryEvents.where((e) => e == 'rollback'), hasLength(1));
    expect(bridge.memoryEvents, isNot(contains('learn')));
  });

  testWidgets('记忆开启后仅回复成功才学习，经验绑定当前会话及版本', (tester) async {
    final bridge = _Bridge()..enableMemory = true;
    await bridge.launch(tester);
    await _send(tester, _draft);
    final args = bridge.requests('acpPrompt').single.arguments as Map;
    expect(args['text'], _draft);
    expect(args['sessionId'], 'original');
    expect(args['memory'], _Bridge.block);
    expect(args['memoryOwner'], 'fake-owner');
    expect(find.text('引用记忆 1 条 · 预计 8 token'), findsOneWidget);
    expect(args['experienceRevisions'], {'m1': 3});
    expect(bridge.memoryEvents, isNot(contains('learn')));
    bridge.emit({'id': 1, 'result': {'stopReason': 'end_turn'}});
    await tester.pumpAndSettle();
    expect(bridge.memoryEvents.where((e) => e == 'learn'), hasLength(1));
    expect(bridge.memoryEvents, isNot(contains('rollback')));
  });

  testWidgets('引擎拒收时退回引用，保留输入和附件，禁止学习', (tester) async {
    final bridge = _Bridge()..enableMemory = true;
    await bridge.launch(tester);
    await _compose(tester);
    await _send(tester);
    bridge.emit({'id': 1, 'result': {'stopReason': 'refusal','sensitiveInputDecision':'deny'}});
    await tester.pumpAndSettle();
    expect(find.textContaining('引用记忆 1 条'), findsNothing);
    expect(_input(tester), _draft);
    expect(find.widgetWithText(Chip, _file), findsOneWidget);
    expect(bridge.memoryEvents.where((e) => e == 'rollback'), hasLength(1));
    expect(bridge.memoryEvents, isNot(contains('learn')));
  });

  testWidgets('开启开关但引擎尚未切换时，不注入不学习', (tester) async {
    final bridge = _Bridge()..enableMemory = true..activeMemory = false;
    await bridge.launch(tester);
    await tester.pump(const Duration(seconds: 5));
    await tester.pumpAndSettle();
    await _send(tester, _draft);
    expect(bridge.requests('acpPrompt').single.arguments['memory'], isNull);
    bridge.emit({'id': 1, 'result': {'stopReason': 'end_turn'}});
    await tester.pumpAndSettle();
    for (final op in ['preview','commit','learn']) {
      expect(bridge.memoryEvents, isNot(contains(op)));
    }
  });

  testWidgets('隐私措辞优先于记忆关键词，跳过检索、提交和学习', (tester) async {
    final bridge = _Bridge()..enableMemory = true;
    await bridge.launch(tester);
    await _send(tester, '这次不要记住，下次打包用测试签名');
    bridge.emit({'id': 1, 'result': {'stopReason': 'end_turn'}});
    await tester.pumpAndSettle();
    for (final op in ['preview', 'commit', 'learn']) {
      expect(bridge.memoryEvents, isNot(contains(op)));
    }
    expect(bridge.requests('acpPrompt').single.arguments['memory'], isNull);
  });

  testWidgets('失败草稿和下一条草稿独立保留跳过记忆的选择', (tester) async {
    final bridge = _Bridge()..enableMemory = true;
    await bridge.launch(tester);
    await tester.enterText(find.byType(TextField), _draft);
    await tester.pump(const Duration(milliseconds: 400));
    await tester.pumpAndSettle();
    await _tap(tester, find.textContaining('将引用 1 条'));
    await _tap(tester, find.text('本次不追加、不学习'));
    await _send(tester);
    await tester.enterText(find.byType(TextField), '下一条');
    bridge.emit({'error': {'message': '网络断开'}});
    await tester.pumpAndSettle();
    expect(find.textContaining('点此恢复'), findsNothing);
    await _tap(tester, find.textContaining('还有一份草稿'));
    expect(find.textContaining('点此恢复'), findsOneWidget);
    await _send(tester);
    bridge.emit({'id': 2, 'result': {'stopReason': 'end_turn'}});
    await tester.pumpAndSettle();
    expect(bridge.memoryEvents, isNot(contains('commit')));
    expect(bridge.memoryEvents, isNot(contains('learn')));
  });

  testWidgets('新对话不带走草稿和附件，切回原对话时一起恢复' , (tester) async {
    final bridge = _Bridge();
    await bridge.launch(tester);
    await _compose(tester);
    await _tap(tester, find.byTooltip('新建对话'));
    expect(bridge.session, 'new');
    expect(_input(tester), isEmpty);
    expect(find.text(_file), findsNothing);

    await _switchTo(tester, '原对话');
    expect(bridge.session, 'original');
    expect(_input(tester), _draft);
    expect(find.text(_file), findsOneWidget);
    expect(bridge.requests('pickFile'), hasLength(1));
    expect(bridge.requests('acpPrompt'), isEmpty);
  });

  testWidgets('目标会话回放可读但恢复失败时，保留原对话、输入和附件', (tester) async {
    final bridge = _Bridge()..failResume = true;
    await bridge.launch(tester);
    await _send(tester, '原会话的上一条消息');
    bridge.emit({
      'id': 1,
      'result': {'stopReason': 'end_turn'},
    });
    await tester.pumpAndSettle();
    await _compose(tester);
    await _switchTo(tester, '另一对话');
    expect(
      bridge.requests('acpCall').single.arguments['method'],
      'session/resume',
    );
    expect(bridge.session, 'original');
    expect(find.textContaining('打开会话失败'), findsOneWidget);
    expect(find.text('原会话的上一条消息'), findsOneWidget);
    expect(find.text('另一会话的历史消息'), findsNothing);
    expect(_input(tester), _draft);
    expect(find.widgetWithText(Chip, _file), findsOneWidget);
  });

  testWidgets('发送调用失败后，输入框和附件可直接重试', (tester) async {
    final bridge = _Bridge()..failPrompt = true;
    await bridge.launch(tester);
    await _compose(tester);
    await _tap(tester, find.byTooltip('发送'));
    final args = bridge.requests('acpPrompt').single.arguments as Map;
    expect(args['text'], _draft);
    expect(jsonDecode(args['parts']).single['uri'], 'file:///sdcard/$_file');
    expect(_input(tester), _draft);
    expect(find.widgetWithText(Chip, _file), findsOneWidget);

    bridge.failPrompt = false;
    await _send(tester);
    expect(bridge.requests('acpPrompt'), hasLength(2));
    final retry = bridge.requests('acpPrompt').last.arguments as Map;
    expect(retry['text'], args['text']);
    expect(retry['parts'], args['parts']);
    expect(retry['turn'], isNot(args['turn']));
    expect(bridge.requests('pickFile'), hasLength(1));
    expect(_input(tester), isEmpty);
    expect(find.widgetWithText(Chip, _file), findsNothing);
  });

  testWidgets('已经输入下一条消息时断流，两份草稿都可切换并保留原附件', (tester) async {
    final bridge = _Bridge();
    await bridge.launch(tester);
    await _compose(tester);
    await _send(tester);
    await tester.enterText(find.byType(TextField), '下一条消息');
    await tester.pump();
    bridge.emit({
      'error': {'message': '连接中断'},
    });
    await tester.pumpAndSettle();
    expect(_input(tester), '下一条消息');
    expect(find.widgetWithText(Chip, _file), findsNothing);

    final swap = find.textContaining('还有一份草稿');
    await _tap(tester, swap);
    expect(_input(tester), _draft);
    expect(find.widgetWithText(Chip, _file), findsOneWidget);
    await _tap(tester, swap);
    expect(_input(tester), '下一条消息');
    expect(find.widgetWithText(Chip, _file), findsNothing);
    expect(bridge.requests('acpPrompt'), hasLength(1));
  });

  testWidgets('3 MiB 图片提示压缩，选择按文件添加仅发送原文件链接', (tester) async {
    final bridge = _Bridge()..largePhoto = true;
    await bridge.launch(tester);
    await tester.tap(find.byTooltip('添加附件'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 500));
    expect(find.text('压缩副本'), findsOneWidget);
    expect(bridge.requests('acpPrompt'), isEmpty);
    await _tap(tester, find.text('按文件添加'));
    expect(find.widgetWithText(Chip, _photo), findsOneWidget);
    await _send(tester, '请检查原图');
    expect(bridge.requests('compressPhoto'), isEmpty);
    final args = bridge.requests('acpPrompt').single.arguments as Map;
    final part = jsonDecode(args['parts']).single as Map;
    expect(part['type'], 'resource_link');
    expect(part['uri'], 'file:///sdcard/$_photo');
    expect(part.containsKey('data'), isFalse);
  });

  testWidgets('每次询问模式等待点击允许一次，回复引擎提供的选项 ID', (tester) async {
    final bridge = await _showPermission(tester);
    await tester.tap(find.text('允许一次'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 500));
    final reply = bridge.requests('acpReply').single.arguments as Map;
    expect(reply['id'], 73);
    expect(
      reply['turn'],
      bridge.requests('acpPrompt').single.arguments['turn'],
    );
    expect(jsonDecode(reply['result'])['outcome'], {
      'outcome': 'selected',
      'optionId': 'grant-34',
    });
  });

  testWidgets('按返回键关闭工具授权时仅发送取消，不授予权限', (tester) async {
    final bridge = await _showPermission(tester);
    await tester.binding.handlePopRoute();
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 500));
    expect(find.text('允许一次'), findsNothing);
    final reply = bridge.requests('acpReply').single.arguments as Map;
    expect(reply['id'], 73);
    expect(jsonDecode(reply['result'])['outcome'], {'outcome': 'cancelled'});
  });

  testWidgets('本地服务无端口时显示实际故障，重试会请求原生重新启动', (tester) async {
    final bridge = _Bridge()..port = -1;
    await bridge.launch(tester);
    expect(find.textContaining('本地服务'), findsWidgets);
    expect(find.byType(TextField), findsNothing);
    expect(bridge.requests('retryStartup'), isEmpty);
    await _tap(tester, find.text('重试'));
    expect(bridge.requests('retryStartup'), hasLength(1));
    expect(bridge.requests('acpConnect'), hasLength(1));
    expect(
      bridge.requests('acpCall').single.arguments['method'],
      'session/resume',
    );
    expect(find.text('重试'), findsNothing);
    expect(find.byType(TextField), findsOneWidget);
  });

  testWidgets('用户同意压缩后只内嵌压缩副本，附件不能在无输入时误发', (tester) async {
    final bridge = _Bridge()..largePhoto = true;
    await bridge.launch(tester);
    await tester.tap(find.byTooltip('添加附件'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 500));
    await _tap(tester, find.text('压缩副本'));
    final request = bridge.requests('compressPhoto').single.arguments as Map;
    expect(request['maxBytes'], lessThan(3 * 1024 * 1024));
    expect(find.text('请说明要如何处理附件'), findsOneWidget);
    await tester.tap(find.byTooltip('发送'));
    await tester.pump();
    expect(bridge.requests('acpPrompt'), isEmpty);
    await _send(tester, '看一下这张图');
    final args = bridge.requests('acpPrompt').single.arguments as Map;
    final part = jsonDecode(args['parts']).single as Map;
    expect(part['type'], 'image');
    expect(part['mimeType'], 'image/jpeg');
    expect(part['_meta']['filename'], 'photo-压缩.jpg');
    expect(base64Decode(part['data']), [255, 216, 255, 217]);
  });

  testWidgets('长期授权需要确认，返回后仍可选择拒绝', (tester) async {
    final bridge = await _showPermission(tester);
    await tester.tap(find.text('始终允许'));
    await tester.pump();
    expect(find.text('确认始终允许'), findsOneWidget);
    expect(bridge.requests('acpReply'), isEmpty);
    await tester.tap(find.text('返回'));
    await tester.pump();
    await tester.tap(find.text('拒绝'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 500));
    final reply = bridge.requests('acpReply').single.arguments as Map;
    expect(jsonDecode(reply['result'])['outcome']['optionId'], 'reject-12');
  });

  testWidgets('长回复阅读时暂停贴底，点回到最新后继续跟随', (tester) async {
    final bridge = _Bridge();
    await bridge.launch(tester);
    await _send(tester, '请逐行列出');
    void append(String text) {
      bridge.emit({
        'method': 'session/update',
        'params': {
          'sessionId': bridge.session,
          'update': {
            'sessionUpdate': 'agent_message_chunk',
            'content': {'text': text},
          },
        },
      });
    }

    append('一段长回复\n' * 55);
    await tester.pump();
    await tester.pump();
    final list = find.byType(ListView).first;
    final controller = tester.widget<ListView>(list).controller!;
    await tester.drag(list, const Offset(0, 300));
    await tester.pump();
    expect(find.text('回到最新'), findsOneWidget);
    final before = controller.offset;
    append('又一段\n' * 5);
    await tester.pump();
    expect(controller.offset, before);
    await tester.tap(find.text('回到最新'));
    await tester.pump();
    await tester.pump();
    expect(controller.position.extentAfter, lessThan(1));
    append('结尾\n' * 3);
    await tester.pump();
    await tester.pump();
    expect(controller.position.extentAfter, lessThan(1));
  });
}
