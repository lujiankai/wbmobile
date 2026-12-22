import 'dart:convert';

import 'package:flutter/services.dart';

import 'language.dart';
import 'native_messages.dart';

/// 本轮是否为“不要记住 / 不要用记忆 / 无痕”的否定指令。
/// 与原生 MemoryGuard.P_PRIVATE_TURN 保持同步：否定词与记忆动作之间允许插入
/// “把刚才说的 / 你 / 这些内容”等成分；避免把“特别 / 识别 / 别人 / 别的方法 / 不得不”误判为否定。
final RegExp _privateTurnPattern = RegExp(
  r"(?:不要|不用|不需要|无需|没必要|用不着|不得(?!不)|禁止|不准|不必|勿|不希望|不想让?|不让你?|请勿"
  r"|(?<![特区识分级性告离差个出派类])别(?![人处的]))"
  r"[^。！？!?；;\n]{0,20}?"
  r"(?:记(?:住|下来|下|着|入|一下|这|到|了)|牢记|记录(?:一下|下来|这|本|这些|本条|本轮)?"
  r"|(?:写入|保存|存入|存进|使用|调用|查询|检索|读取|引用|查|用|写到|存在|放到|带进)"
  r"(?:一下|我的|本机|智能|手机|这|这些|本条|本轮|到|进|入)*(?:记忆|回忆))"
  r"|(?:本轮|本次|这次|这轮)无痕"
  r"|(?:do\s+not|don['’]?t|never)\s+(?:remember|memorize|(?:use|read|search|access|check|save\s+to)\s+(?:(?:my|your|smart|local|the|any)\s+)*(?:memory|memories))"
  r"|(?:skip|without|disable)\s+(?:(?:my|your|smart|local|the|any)\s+)*(?:memory|memories)"
  r"|(?:覚え|記憶し|記録し|保存し)(?:ないで|るな|ないこと|ずに)|(?:記憶|メモリ[ー]?)(?:を|は|に)?\s*(?:使わ|保存し|参照し|利用し|検索し|読み込ま)(?:ない|ず)"
  r"|(?:기억|저장|기록)\s*하지\s*(?:마|말|않)|(?:기억|메모리)(?:을|를|에|는|은)?\s*(?:사용|활용|참조|검색|저장)\s*하지\s*(?:마|말|않)"
  r"|(?:기억|메모리)(?:을|를|는|은)?\s*(?:쓰지\s*(?:마|말|않)|없이)",
  caseSensitive: false,
);

/// 只看用户原话的字面指令，不依赖界面语言。
bool privateMemoryTurn(String text) => text.trim().isNotEmpty && _privateTurnPattern.hasMatch(text);

/// 智能记忆的 Dart 门面：MethodChannel 转发 + 纯状态机。
///
/// 所有真正的存储、检索、预算裁剪都在 Android 原生（MemoryStore / MemoryRanking），
/// 这里只负责：
///   1. 把 op + JSON 参数丢给原生 `memCall`；
///   2. 维护“本次草稿”的预览状态（输入版本、移除条目、本次不用、迟到结果丢弃）。
class MemApi {
  static const MethodChannel _ch = MethodChannel('wb/bridge');

  static Future<Map<String, dynamic>> call(String op, [Map<String, dynamic>? args]) async {
    final raw = await _ch.invokeMethod<String>('memCall', {
      'op': op,
      'args': jsonEncode(args ?? const <String, dynamic>{}),
    });
    if (raw == null || raw.isEmpty) throw FormatException(tr.memoryOffline);
    final j = jsonDecode(raw);
    if (j is! Map) throw FormatException(tr.memoryInvalid);
    if (j['error'] is String) j['error'] = nativeMessage(j['error'] as String);
    return Map<String, dynamic>.from(j);
  }

  /// 账号稳定本地映射：uid 只进原生做哈希，落库的是 owner_id。
  static Future<String> ownerId(String uid) async {
    final r = await call('ownerId', {'uid': uid});
    return (r['owner'] ?? '').toString();
  }

  static Future<Map<String, dynamic>> preview({
    required String owner,
    required String projectId,
    required String sessionId,
    required String input,
    String lastQuery = '',
    String experienceId = '',
    List<String> excluded = const [],
    List<String> repeat = const [],
  }) =>
      call('preview', {
        'owner': owner,
        'projectId': projectId,
        'sessionId': sessionId,
        'input': input,
      'lastQuery': lastQuery,
      'experienceId': experienceId,
      'excluded': excluded,
        if (repeat.isNotEmpty) 'repeat': repeat,
      });

  static Future<Map<String, dynamic>> commit({
    required String owner,
    required String projectId,
    required String sessionId,
    required int gen,
    required String turnId,
    required String model,
    required String input,
    String lastQuery = '',
    required List<Map<String, dynamic>> items,
  }) =>
      call('commit', {
        'owner': owner,
        'projectId': projectId,
        'sessionId': sessionId,
        'gen': gen,
        'turnId': turnId,
        'model': model,
        'input': input,
        'lastQuery': lastQuery,
        'items': items,
      });

  static Future<Map<String, dynamic>> rollback({required String owner, required String sessionId, required String turnId}) =>
      call('rollback', {'owner': owner, 'sessionId': sessionId, 'turnId': turnId});

  static Future<Map<String, dynamic>> compacted(String sessionId, {String? owner}) =>
      call('compacted', {'sessionId': sessionId, if (owner != null) 'owner': owner});

  static Future<Map<String, dynamic>> sessionProject({required String sessionId, required String owner}) =>
      call('sessionProject', {'sessionId': sessionId, 'owner': owner});

  /// 记忆中心能展示多个项目，也可以在未连接会话时打开。查名称不触碰会话绑定。
  static Future<Map<String, String>> projects(String owner) async {
    final result = await call('projects', {'owner': owner});
    final items = result['items'];
    if (items is! List) throw FormatException(tr.projectsInvalid);
    final names = <String, String>{};
    for (final p in items.whereType<Map>()) {
      final id = (p['id'] ?? '').toString();
      final name = (p['name'] ?? '').toString().trim();
      if (id.isNotEmpty && name.isNotEmpty) names[id] = name;
    }
    return names;
  }

  static Future<Map<String, dynamic>> setProject({
    required String sessionId,
    required String owner,
    required String projectId,
  }) =>
      call('setProject', {'sessionId': sessionId, 'owner': owner, 'projectId': projectId});

  static Future<Map<String, dynamic>> createProject({required String owner, required String name}) =>
      call('createProject', {'owner': owner, 'name': name});

  static Future<Map<String, dynamic>> list({
    required String owner,
    String projectId = '',
    String query = '',
    String type = 'all',
    String scope = 'all',
  }) =>
      call('list', {
        'owner': owner,
        'projectId': projectId,
        'query': query,
        'type': type,
        'scope': scope,
      });

  static Future<Map<String, dynamic>> get(String id, {required String owner}) =>
      call('get', {'id': id, 'owner': owner});

  static Future<Map<String, dynamic>> save(Map<String, dynamic> item, {bool force = false}) =>
      call('save', {...item, 'force': force});

  static Future<Map<String, dynamic>> pin({required String id, required String owner, required bool pinned}) =>
      call('pin', {'id': id, 'owner': owner, 'pinned': pinned ? 1 : 0});

  static Future<Map<String, dynamic>> setState({
    required String id,
    required String owner,
    required String state,
  }) =>
      call('state', {'id': id, 'owner': owner, 'state': state});

  static Future<Map<String, dynamic>> trash({required String id, required String owner}) =>
      call('trash', {'id': id, 'owner': owner});

  static Future<Map<String, dynamic>> restore({required String id, required String owner}) =>
      call('restore', {'id': id, 'owner': owner});

  static Future<Map<String, dynamic>> purge({required String id, required String owner}) =>
      call('purge', {'id': id, 'owner': owner});

  static Future<Map<String, dynamic>> stats(String owner) => call('stats', {'owner': owner});

  static Future<Map<String, dynamic>> legacyScan(String owner) => call('legacyScan', {'owner': owner});

  static Future<Map<String, dynamic>> legacyImport({
    required String owner,
    required String projectId,
    required List<Map<String, dynamic>> picks,
  }) =>
      call('legacyImport', {'owner': owner, 'projectId': projectId, 'picks': picks});

  static Future<Map<String, dynamic>> exportAll(String owner) => call('export', {'owner': owner});

  // ------------------------------------------------------------ 第二阶段：自动学习

  /// 本地规则学习：只上报用户自己这轮的原话 + 最近几条用户消息 + 上一轮工具摘要（App 自己记的）。
  /// 原生侧产生的结果只会是 pending（待确认），不会直接生效、不会调模型。
  static Future<Map<String, dynamic>> learn({
    required String owner,
    required String sessionId,
    required String projectId,
    required String text,
    String turnId = '',
    List<String> recent = const [],
    Map<String, dynamic>? prevTurn,
  }) =>
      call('learn', {
        'owner': owner,
        'sessionId': sessionId,
        'projectId': projectId,
        'text': text,
        if (turnId.isNotEmpty) 'turnId': turnId,
        'recent': recent,
        if (prevTurn != null) 'prevTurn': prevTurn,
      });

  /// 忽略一条待确认候选
  static Future<Map<String, dynamic>> reject({required String id, required String owner}) =>
      call('reject', {'id': id, 'owner': owner});

  /// 经验记忆：用户验证成功 / 失败（连续失败 3 次原生侧自动停用并留复核提示）
  static Future<Map<String, dynamic>> verifyExp({
    required String id,
    required String owner,
    required bool ok,
  }) =>
      call('verifyExp', {'id': id, 'owner': owner, 'ok': ok});
}

class MemPick {
  MemPick({
    required this.id,
    required this.revision,
    required this.type,
    required this.scope,
    required this.projectId,
    required this.factKey,
    required this.summary,
    required this.tokens,
    required this.score,
    required this.reasons,
    this.repeated = false,
    this.requiredTokens = 0,
  });

  final String id;
  final int revision;
  final String type;
  final String scope;
  final String projectId;
  final String factKey;
  final String summary;
  final int tokens;
  final double score;
  final List<String> reasons;
  final bool repeated;
  final int requiredTokens;
  int get repeatCost => requiredTokens > 0 ? requiredTokens : tokens;

  factory MemPick.fromJson(Map j) => MemPick(
        id: (j['id'] ?? '').toString(),
        revision: (j['revision'] as num?)?.toInt() ?? 0,
        type: (j['type'] ?? 'pref').toString(),
        scope: (j['scope'] ?? 'user').toString(),
        projectId: (j['projectId'] ?? '').toString(),
        factKey: (j['factKey'] ?? '').toString(),
        summary: (j['summary'] ?? '').toString(),
        tokens: (j['tokens'] as num?)?.toInt() ?? 0,
        score: (j['score'] as num?)?.toDouble() ?? 0,
        repeated: j['repeated'] == true,
        requiredTokens: (j['requiredTokens'] as num?)?.toInt() ?? 0,
        reasons: ((j['reasons'] as List?) ?? const []).map((e) => e.toString()).toList(),
      );
}

/// 一次预览的冻结快照。绑定输入版本 + 账号 + 项目 + 会话，任何一项变了就作废。
class MemSelection {
  MemSelection({
    required this.inputVersion,
    required this.sessionId,
    required this.ownerId,
    required this.projectId,
    required this.items,
    this.previous = const [],
    this.budgetLimited = false,
    this.eligible = false,
    required this.totalTokens,
    required this.block,
    required this.remaining,
    required this.gen,
  });

  final int inputVersion;
  final String sessionId;
  final String ownerId;
  final String projectId;
  final List<MemPick> items;
  final List<MemPick> previous;
  final bool budgetLimited;
  final bool eligible;
  final int totalTokens;
  final String block;
  final int remaining;
  final int gen;

  bool get isEmpty => items.isEmpty || block.isEmpty;
  bool get canRepeat => previous.any((it) => it.repeatCost <= remaining);

  bool stillValid({
    required int inputVersion,
    required String? sessionId,
    required String? ownerId,
    required String projectId,
  }) =>
      this.inputVersion == inputVersion &&
      this.sessionId == sessionId &&
      this.ownerId == ownerId &&
      this.projectId == projectId;

  MemSelection without(String id) => MemSelection(
        inputVersion: inputVersion + 1,
        sessionId: sessionId,
        ownerId: ownerId,
        projectId: projectId,
        items: items.where((e) => e.id != id).toList(),
        previous: previous,
        budgetLimited: budgetLimited,
        eligible: eligible,
        totalTokens: 0, // 总量还包含包装和说明，等原生重新估算。
        block: '', // 旧块包含已移除的内容，等原生重新组装。
        remaining: remaining,
        gen: gen,
      );

  factory MemSelection.fromJson(
    Map<String, dynamic> j, {
    required int inputVersion,
    required String sessionId,
    required String ownerId,
    required String projectId,
  }) {
    final list = ((j['items'] as List?) ?? const [])
        .whereType<Map>()
        .map((e) => MemPick.fromJson(e))
        .toList();
    return MemSelection(
      inputVersion: inputVersion,
      sessionId: sessionId,
      ownerId: ownerId,
      projectId: projectId,
      items: list,
      eligible: j['eligible'] == true,
      previous: ((j['previous'] as List?) ?? const [])
          .whereType<Map>().map((e) => MemPick.fromJson(e)).toList(),
      budgetLimited: (j['eligible'] == true && j['remaining'] == 0) ||
          ((j['dropped'] as List?) ?? const [])
          .whereType<Map>().any((e) => e['why'].toString().contains('预算')),
      totalTokens: (j['totalTokens'] as num?)?.toInt() ?? 0,
      block: (j['block'] ?? '').toString(),
      remaining: (j['remaining'] as num?)?.toInt() ?? 0,
      gen: (j['gen'] as num?)?.toInt() ?? 0,
    );
  }
}

/// “本次草稿”的记忆引用状态机（纯 Dart，方便单测）：
///   · 输入一变 → inputVersion++，旧预览自动作废（迟到结果被 accept 丢弃）；
///   · 用户移除的单条进入 excluded，后续刷新不能再被悄悄加回来；
///   · “本次不用”跳过整轮注入；
///   · 切会话/切账号/切项目 → 清空预览和移除记录。
class MemDraft {
  int inputVersion = 0;
  String? sessionId;
  String? ownerId;
  String projectId = '';
  final Set<String> excluded = <String>{};
  // An edited draft must revalidate its picks, never substitute a newer revision.
  final repeat = <String, int>{};
  bool get repeatValid => repeat.entries.every((e) =>
      selection?.items.any((p) => p.id == e.key && p.revision == e.value && p.repeated) == true);

  // 只有用户从当前预览中明确选中的条目，才允许在本轮再次追加。
  void repeatItem(String id) {
    if (skipTurn || selection?.previous.any((e) => e.id == id) != true) return;
    repeat[id] = selection!.previous.firstWhere((e) => e.id == id).revision;
    inputVersion++;
    selection = null;
  }

  bool skipTurn = false;
  MemSelection? selection;

  void inputChanged() {
    inputVersion++;
    selection = null;
  }

  /// 换会话 / 换账号：清空候选、缓存与预览，输入版本也往前走，旧结果一律作废。
  void reset({String? sessionId, String? ownerId, String projectId = ''}) {
    this.sessionId = sessionId;
    this.ownerId = ownerId;
    this.projectId = projectId;
    excluded.clear();
    repeat.clear();
    skipTurn = false;
    selection = null;
    inputVersion++;
  }

  /// 只换项目：清空预览和移除记录，会话/账号不变。
  void projectChanged(String projectId) {
    this.projectId = projectId;
    excluded.clear();
    repeat.clear();
    selection = null;
    inputVersion++;
  }

  /// 接收异步返回的预览：账号/项目/会话/输入版本任何一项对不上都丢弃（返回 false）。
  bool accept(MemSelection s) {
    if (skipTurn || s.items.any((it) => excluded.contains(it.id))) return false;
    if (!s.stillValid(
      inputVersion: inputVersion,
      sessionId: sessionId,
      ownerId: ownerId,
      projectId: projectId,
    )) {
      return false;
    }
    selection = s;
    return true;
  }

  /// 移除单条（本次草稿内有效；再次刷新会带着 excluded 去重算）。
  void removeItem(String id) {
    if (!excluded.add(id)) return;
    repeat.remove(id);
    inputVersion++;
    final cur = selection;
    if (cur != null) selection = cur.without(id);
  }

  /// 本次不用：整轮不注入。
  void skipThisTurn() {
    inputVersion++;
    skipTurn = true;
    repeat.clear();
    selection = null;
  }

  void allowThisTurn() {
    inputVersion++;
    skipTurn = false;
  }
}
