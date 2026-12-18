import 'dart:async';
import 'dart:convert';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:wbmobile/wb/acp.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const method = MethodChannel('wb/bridge');
  const events = MethodChannel('wb/events');
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  late WbAcp bus;
  late List<MethodCall> calls;
  late Map<String, Object> env;
  late List<WbEvent> received;
  late StreamSubscription<WbEvent> subscription;
  bool failResume = false;
  bool failReply = false;
  Completer<bool>? stop;

  Future<void> send(int seq, String turn, String raw) async {
    final packet = {'seq': seq, 'turn': turn, 'raw': raw};
    await messenger.handlePlatformMessage(
      'wb/events',
      const StandardMethodCodec().encodeSuccessEnvelope(packet),
      (_) {},
    );
    await Future<void>.delayed(Duration.zero);
  }

  String latestToken() =>
      (calls.lastWhere((c) => c.method == 'acpPrompt').arguments as Map)['turn']
          as String;

  setUp(() {
    bus = WbAcp();
    calls = [];
    env = {'acpSession': 'old', 'acpReady': true};
    failResume = false;
    failReply = false;
    stop = null;
    received = [];
    subscription = bus.events.listen(received.add);
    messenger.setMockMethodCallHandler(events, (_) async => null);
    messenger.setMockMethodCallHandler(method, (call) async {
      calls.add(call);
      switch (call.method) {
        case 'env':
          return env;
        case 'acpNewSession':
          return 'new';
        case 'acpReplay':
          return 0;
        case 'acpCall':
          if (failResume) throw PlatformException(code: 'ACP_CALL');
          return '{}';
        case 'acpCancel':
          if (stop != null) return stop!.future;
          return true;
        case 'acpReply':
          if (failReply) throw PlatformException(code: 'ACP_REPLY');
          return true;
        default:
          return true;
      }
    });
  });

  tearDown(() async {
    await subscription.cancel();
    bus.dispose();
    messenger.setMockMethodCallHandler(method, null);
    messenger.setMockMethodCallHandler(events, null);
  });

  test('前台恢复复用已有连接，主动重连握手后恢复原会话', () async {
    await bus.connect();
    expect(calls.map((c) => c.method), ['env', 'acpReplay']);
    calls.clear();
    await bus.reconnect();
    expect(calls.map((c) => c.method), [
      'env',
      'acpConnect',
      'acpCall',
      'acpReplay',
    ]);
    final args = calls[2].arguments as Map;
    expect(args['method'], 'session/resume');
    expect(jsonDecode(args['params'] as String)['sessionId'], 'old');
    expect(bus.sessionId, 'old');
  });

  test('恢复失败保留原会话编号，重试重新握手而不新建会话', () async {
    env['acpReady'] = false;
    failResume = true;
    await expectLater(bus.connect(), throwsA(isA<PlatformException>()));
    expect(bus.sessionId, 'old');
    failResume = false;
    await bus.reconnect();
    expect(calls.where((c) => c.method == 'acpConnect'), hasLength(2));
    expect(calls.where((c) => c.method == 'acpNewSession'), isEmpty);
    expect(bus.sessionId, 'old');
  });

  test('无原会话时仅新建一次', () async {
    env = {};
    await Future.wait([bus.connect(), bus.connect()]);
    expect(calls.where((c) => c.method == 'acpNewSession'), hasLength(1));
    expect(bus.sessionId, 'new');
  });

  test('停止等待确认，重发忽略旧轮次、其他会话和重复的事件', () async {
    await bus.connect();
    await bus.prompt('第一轮');
    final old = latestToken();
    stop = Completer<bool>();
    final cancelled = bus.cancel();
    final next = bus.prompt('第二轮');
    await send(1, old, '{"id":1,"result":{}}');
    expect(calls.where((c) => c.method == 'acpPrompt'), hasLength(1));
    stop!.complete(true);
    await Future.wait([cancelled, next]);
    final token = latestToken();
    expect(token, isNot(old));
    await send(2, old, '{"error":{"message":"上一轮断开"}}');
    await send(
      3,
      token,
      '{"method":"session/update","params":{"sessionId":"other"}}',
    );
    await send(
      4,
      token,
      '{"method":"session/update","params":{"sessionId":"old"}}',
    );
    await send(4, token, '{"id":1,"result":{}}');
    await send(5, token, '{"error":{"message":"连接中断"}}');
    await send(6, token, '{"id":2,"result":{}}');
    expect(received.map((e) => e.seq), [4, 5]);
    expect(received.last.errorMessage, '连接中断');
    await bus.prompt('重试');
  });

  test('后台恢复仅补发未处理的事件，不重建连接或打断进行中的消息', () async {
    await bus.connect();
    await bus.prompt('长回复');
    final token = latestToken();
    await send(
      1,
      token,
      '{"method":"session/update","params":{"sessionId":"old"}}',
    );
    calls.clear();
    await bus.connect();
    expect(calls.map((c) => c.method), ['env', 'acpReplay']);
    expect((calls.last.arguments as Map)['from'], 1);
    await send(1, token, '{"method":"session/update"}');
    await send(2, token, '{"method":"session/update"}');
    await send(3, token, '{"id":2,"result":{}}');
    expect(received.map((event) => event.seq), [1, 2, 3]);
    expect(received.last.isTurnResult, isTrue);
    await bus.prompt('下一轮');
  });

  test('停止未确认时抛错，稍后旧请求的结果仍被隔离', () async {
    await bus.connect();
    await bus.prompt('旧消息');
    final old = latestToken();
    stop = Completer<bool>();
    final stopping = expectLater(
      bus.cancel(),
      throwsA(isA<PlatformException>()),
    );
    await Future<void>.delayed(Duration.zero);
    stop!.completeError(PlatformException(code: 'ACP_CANCEL'));
    await stopping;
    await bus.prompt('新消息');
    await send(1, old, '{"id":1,"result":{}}');
    await send(2, latestToken(), '{"id":2,"result":{}}');
    expect(received.map((event) => event.seq), [2]);
  });

  test('历史恢复失败不会将发送目标改成失败会话', () async {
    await bus.connect();
    failResume = true;
    await expectLater(
      bus.attachSession('bad'),
      throwsA(isA<PlatformException>()),
    );
    expect(bus.sessionId, 'old');
    failResume = false;
    await bus.attachSession('replacement');
    expect(bus.sessionId, 'replacement');
  });

  test('权限回包失败不会伪报成功，仍可本轮重试', () async {
    await bus.connect();
    await bus.prompt('调用工具');
    failReply = true;
    await expectLater(bus.reply(12, {}), throwsA(isA<PlatformException>()));
    failReply = false;
    await bus.reply(12, {});
    expect((calls.last.arguments as Map)['turn'], latestToken());
    await bus.cancel();
    await expectLater(bus.reply(12, {}), throwsStateError);
  });
}
