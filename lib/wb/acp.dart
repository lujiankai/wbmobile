import 'dart:async';
import 'dart:convert';

import 'package:flutter/services.dart';

import 'language.dart';

/// 实时事件、历史回放和旧引擎的 ID 字段位置不同。
String acpId(Map update, String key) {
  final meta = update['_meta'];
  final data = meta is Map ? meta : const {};
  return (update[key] ?? data['codebuddy.ai/$key'] ?? data['codebuddy.ai.$key'] ?? '').toString();
}

/// 一条事件。Java 侧把 SSE 的 data 行原样转过来，这里只做分类，不解释业务。
class WbEvent {
  WbEvent(this.seq, this.raw);

  final int seq;
  final String raw;

  Map<String, dynamic>? _json;
  Map<String, dynamic> get json => _json ??= _parse();

  Map<String, dynamic> _parse() {
    try {
      final v = jsonDecode(raw);
      return v is Map ? Map<String, dynamic>.from(v) : <String, dynamic>{};
    } catch (_) {
      return <String, dynamic>{};
    }
  }

  /// session/update 里的 update 对象
  Map<String, dynamic>? get update {
    if (json['method'] != 'session/update') return null;
    final p = json['params'];
    if (p is! Map) return null;
    final u = p['update'];
    return u is Map ? Map<String, dynamic>.from(u) : null;
  }

  /// 引擎反向请求：工具授权
  bool get isPermissionRequest => json['method'] == 'session/request_permission';

  /// 引擎反向请求：要人回答问题
  bool get isQuestion => json['method'] == '_codebuddy.ai/question';

  /// 引擎给这一轮的终态（带 id 的 result / error）
  bool get isTurnResult =>
      json['id'] != null && (json.containsKey('result') || json.containsKey('error'));

  /// 传输层错误（Java 侧自己塞的）
  bool get isTransportError => json['error'] != null && json['id'] == null;

  String get errorMessage {
    final e = json['error'];
    if (e is Map) return (e['message'] ?? e.toString()).toString();
    return e?.toString() ?? tr.unknownError;
  }

  String get sessionId {
    final p = json['params'];
    if (p is Map) return (p['sessionId'] ?? '').toString();
    return '';
  }
}

/// ACP 的门面。
///
/// 连接、SSE 解析、事件缓冲全在 Java（WbAcpClient），这里只做两件事：
///   1. 通过 MethodChannel 下指令；
///   2. 通过 EventChannel 收事件，并按 seq 去重 / 补漏。
///
/// 这样 UI 被重建、App 切后台都不会打断正在跑的那一轮。
class WbAcp {
  static const _m = MethodChannel('wb/bridge');
  static const _e = EventChannel('wb/events');

  final _events = StreamController<WbEvent>.broadcast();
  StreamSubscription<dynamic>? _sub;
  int _lastSeq = 0;
  int _nextTurn = 0;
  final String _client = DateTime.now().microsecondsSinceEpoch.toString();
  String? _turn;
  Future<void>? _connecting;
  Future<void>? _stopping;
  String? sessionId;

  /// 事件流：UI 订阅它，不再自己读 SSE
  Stream<WbEvent> get events => _events.stream;

  int get lastSeq => _lastSeq;

  /// 连引擎 + 建会话。已连过就直接复用（Java 侧持有连接）。
  Future<void> connect({void Function(Map)? onRestore}) =>
      _connecting ??= _connect(false, onRestore: onRestore).whenComplete(() {
    _connecting = null;
  });

  /// 账号切换后同时清掉原生回放缓存和 Dart 端的游标，不删除历史文件。
  Future<void> forgetSession() async {
    if (_connecting != null) await _connecting;
    await _m.invokeMethod<bool>('acpForgetSession');
    sessionId = null;
    _turn = null;
    _lastSeq = 0;
  }

  /// 用户重连或重启引擎后必须重新握手。恢复失败时保留原 ID，避免误发到新会话。
  Future<void> reconnect() async {
    final pending = _connecting;
    if (pending != null) {
      try {
        await pending;
      } catch (_) {
        // 上一次连接失败仍可显式重试。
      }
    }
    await (_connecting ??= _connect(true).whenComplete(() {
      _connecting = null;
    }));
  }

  Future<void> _connect(bool force, {void Function(Map)? onRestore}) async {
    final env = await _m.invokeMethod<Map>('env') ?? const {};
    final existing = (env['acpSession'] ?? sessionId ?? '').toString();
    if (!force && existing.isNotEmpty && env['acpReady'] == true) {
      final firstBind = sessionId == null;
      sessionId = existing;
      if (firstBind && onRestore != null) {
        final token = env['acpTurn'];
        if (token is String && token.isNotEmpty) _turn = token;
        onRestore(env);
      }
    } else {
      _turn = null;
      if (existing.isNotEmpty) sessionId = existing;
      final ok = await _m.invokeMethod<bool>('acpConnect');
      if (ok != true) throw StateError(tr.engineConnectionFailed);
      if (existing.isEmpty) {
        await startNew();
      } else {
        await attachSession(existing);
      }
    }
    // Replayed and live events can interleave while a new Activity is binding.
    // Do not advance the sequence past an earlier, unanswered permission request.
    final batch = _replaying = <Map>[];
    _listen();
    try {
      await _m.invokeMethod<int>('acpReplay', {'from': _lastSeq});
    } finally {
      _replaying = null;
      batch.sort((a, b) => _seq(a).compareTo(_seq(b)));
      for (final event in batch) {
        _receive(event);
      }
    }
  }

  List<Map>? _replaying;
  static int _seq(Map data) => (data['seq'] as num?)?.toInt() ?? 0;

  void _receive(Map d) {
    final seq = _seq(d);
    final raw = d['raw'];
    if (raw is! String) return;
    if (seq > 0 && seq <= _lastSeq) return; // 重连补发时的去重
    if (seq > 0) _lastSeq = seq;
    final turn = d['turn'];
    if (turn != null && turn != _turn) return;
    final event = WbEvent(seq, raw);
    if (event.sessionId.isNotEmpty &&
        sessionId != null &&
        event.sessionId != sessionId) {
      return;
    }
    if (event.isTurnResult || event.isTransportError) {
      if (turn == null) return;
      _turn = null;
    }
    _events.add(event);
  }

  void _listen() {
    _sub ??= _e.receiveBroadcastStream().listen((dynamic d) {
      if (d is! Map) return;
      final batch = _replaying;
      if (batch != null) {
        batch.add(d);
      } else {
        _receive(d);
      }
    }, onError: (Object e) {
      _turn = null;
      _events.addError(e);
    }, onDone: () {
      _sub = null;
      if (_turn != null) {
        _turn = null;
        _events.addError(StateError(tr.messageDisconnected));
      }
    });
  }

  Future<void> prompt(String text, {String parts = '', String memory = '',
    String? memoryOwner, Map<String, dynamic>? memoryScope,
      Map<String, int> experienceRevisions = const {}}) async {
    if (_stopping != null) await _stopping;
    if (_turn != null) throw StateError(tr.previousBusy);
    final turn = '$_client-${++_nextTurn}';
    _turn = turn;
    try {
      await _m.invokeMethod<bool>('acpPrompt', {
        'turn': turn,
        'text': text,
        if (parts.isNotEmpty) 'parts': parts,
        'sessionId': sessionId,
        if (memory.isNotEmpty) 'memory': memory,
        if (memoryScope != null) 'memoryScope': memoryScope,
        if (memory.isNotEmpty) 'memoryOwner': memoryOwner,
        if (memory.isNotEmpty && experienceRevisions.isNotEmpty)
          'experienceRevisions': experienceRevisions,
      });
    } catch (_) {
      if (_turn == turn) _turn = null;
      rethrow;
    }
  }

  /// 新建一个干净会话（当前会话被删、或用户点「新建对话」时用）
  Future<String> startNew() async {
    final sid = await _m.invokeMethod<String>('acpNewSession');
    if (sid == null || sid.isEmpty) throw StateError(tr.newChatFailed);
    _turn = null;
    sessionId = sid;
    return sid;
  }

  /// 仅补上引擎没有回放的本地停止状态。找不到记录时仍可正常读历史。
  Future<Set<String>> stoppedReplies(String id) async {
    try {
      final ids = await _m.invokeListMethod<String>('acpStoppedReplies', {'sessionId': id});
      return ids?.toSet() ?? const {};
    } on MissingPluginException {
      return const {};
    } on PlatformException {
      return const {};
    }
  }

  /// 当前会话可用的模型（session/new 时引擎给的），没建会话时为空
  Future<Map<String, dynamic>> models() async {
    final raw = await _m.invokeMethod<String>('acpModels');
    if (raw == null || raw.isEmpty) {
      return {'availableModels': <dynamic>[], 'currentModelId': ''};
    }
    try {
      final j = jsonDecode(raw);
      return j is Map ? Map<String, dynamic>.from(j) : {'availableModels': <dynamic>[], 'currentModelId': ''};
    } catch (_) {
      return {'availableModels': <dynamic>[], 'currentModelId': ''};
    }
  }

  /// 引擎下发的可配置项（session/new 的 configOptions）
  ///
  /// 每项形如 {id:'mode', currentValue:'default', options:[{value,name,description}]}，
  /// id 取值：mode（权限模式）/ model / thought_level（思考深度）/ sandbox / multitask。
  Future<List<Map<String, dynamic>>> configOptions() async {
    final raw = await _m.invokeMethod<String>('acpConfigOptions');
    if (raw == null || raw.isEmpty) return const [];
    try {
      final j = jsonDecode(raw);
      if (j is! List) return const [];
      return j.whereType<Map>().map((e) => Map<String, dynamic>.from(e)).toList();
    } catch (_) {
      return const [];
    }
  }

  /// 设置配置项（ACP: session/set_config_option）
  Future<void> setConfigOption(String configId, Object value) async {
    await _m.invokeMethod<bool>('acpSetConfigOption',
        {'configId': configId, 'value': value});
  }

  /// 切模型（ACP: session/set_model）
  Future<void> setModel(String modelId) async {
    await _m.invokeMethod<bool>('acpSetModel', {'modelId': modelId});
  }

  Future<void> attachSession(String id) async {
    await callAcp('session/resume', {'sessionId': id, 'cwd': '/sdcard'});
    // Java 在请求成功后原子切换当前会话，避免恢复失败时两端指向不同会话。
    _turn = null;
    sessionId = id;
  }

  /// 通用 ACP 调用（提问回答案走这里）
  Future<Map<String, dynamic>> callAcp(String method, Map<String, dynamic> params) async {
    final raw = await _m.invokeMethod<String>('acpCall', {
      'method': method,
      'params': jsonEncode(params),
    });
    if (raw == null || raw.isEmpty) throw StateError(tr.missingEngineResult);
    final j = jsonDecode(raw);
    if (j is! Map) throw StateError(tr.invalidEngineResult);
    return Map<String, dynamic>.from(j);
  }

  Future<void> cancel() {
    final turn = _turn;
    _turn = null;
    if (turn == null) return _stopping ?? Future<void>.value();
    return _stopping = _m.invokeMethod<void>('acpCancel', {
      'turn': turn,
    }).whenComplete(() => _stopping = null);
  }

  /// 回引擎的反向请求（工具授权 / 提问）
  Future<void> reply(Object? id, Map<String, dynamic> result) async {
    if (_turn == null) throw StateError(tr.permissionEnded);
    await _m.invokeMethod<bool>('acpReply', {
      'turn': _turn,
      'id': id,
      'result': jsonEncode(result),
    });
  }

  void dispose() {
    _sub?.cancel();
    _sub = null;
  }
}
