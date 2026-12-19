import 'dart:async';
import 'dart:convert';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'wb/acp.dart';
import 'wb/chat_input.dart';
import 'wb/context_usage.dart';
import 'wb/md.dart';
import 'wb/memory.dart';
import 'wb/memory_ui.dart';
import 'wb/permission.dart';
import 'wb/rest.dart';
import 'wb/sheets.dart';
import 'wb/theme.dart';

/// WorkBuddy 2.0 —— 对话 / 轨迹 双视图 + 运行岛 + 工具折叠。
///
/// 这一版才真正能聊天：UI 直连本地服务的 ACP 通道，正文/思考/工具调用三类事件
/// 分开处理，工具不铺开、折叠成一行，进度放在顶部运行岛。
/// 外观变了就让整棵树重建一次：颜色是 getter，读的时候才求值，
/// 所以必须触发重建，不能指望 const 树自己刷新。
final ValueNotifier<int> wbThemeRev = ValueNotifier<int>(0);

void wbRepaint() => wbThemeRev.value++;

/// 本机键值存储（Java 侧 SharedPreferences）——主题、模型、积分流水都放这
const MethodChannel _kv = MethodChannel('wb/bridge');

Future<String?> kvGet(String key) async {
  try {
    return await _kv.invokeMethod<String>('kvGet', {'key': key});
  } catch (_) {
    return null;
  }
}

Future<void> kvSet(String key, String? value) async {
  try {
    await _kv.invokeMethod('kvSet', {'key': key, 'value': value});
  } catch (_) {}
}

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  runApp(const WbApp());
}

class WbApp extends StatefulWidget {
  const WbApp({super.key});

  @override
  State<WbApp> createState() => _WbAppState();
}

class _WbAppState extends State<WbApp> with WidgetsBindingObserver {
  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    wbThemeRev.addListener(_onThemeChanged);
    _restore();
  }

  @override
  void dispose() {
    wbThemeRev.removeListener(_onThemeChanged);
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  void _onThemeChanged() {
    if (mounted) setState(() {});
  }

  /// 系统亮度变了（跟随系统时立刻跟着走）
  @override
  void didChangePlatformBrightness() {
    if (Wb.mode == 'system' && mounted) setState(() {});
  }

  Future<void> _restore() async {
    final id = await kvGet('ui.accent');
    final mode = await kvGet('ui.mode');
    if (!mounted) return;
    setState(() {
      if (id != null && wbAccents.any((a) => a.id == id)) Wb.accentId = id;
      if (mode == 'light' || mode == 'dark' || mode == 'system') Wb.mode = mode!;
    });
  }

  @override
  Widget build(BuildContext context) {
    Wb.applyBrightness(
      systemDark:
          WidgetsBinding.instance.platformDispatcher.platformBrightness ==
              Brightness.dark,
    );
    final dark = Wb.isDark;
    // ★ 状态栏/导航栏跟着主题走。
    //   Android 15 起 setStatusBarColor 被系统忽略，状态栏区域露出的
    //   是窗口背景；而 Flutter 的 SystemChrome 只能管图标亮度，管不了底色，
    //   两者不同步就会出现「黑图标压黑底」——时钟和信号图标全看不见。
    //   所以这里两件事一起做：
    //     1) SystemChrome 设图标亮度（Flutter 侧能管的）
    //     2) 通过原生通道把主题底色 + 亮度一起同步过去（原生侧能管的）
    SystemChrome.setSystemUIOverlayStyle(SystemUiOverlayStyle(
      statusBarColor: Wb.c0,
      statusBarIconBrightness: dark ? Brightness.light : Brightness.dark,
      systemNavigationBarColor: Wb.c0,
      systemNavigationBarIconBrightness: dark ? Brightness.light : Brightness.dark,
    ));
    _syncSystemBars(dark);
    return MaterialApp(
      title: 'WorkBuddy',
      debugShowCheckedModeBanner: false,
      theme: Wb.theme,
      home: const ChatPage(),
    );
  }

  /// 把主题底色同步给原生（状态栏区域露出的就是窗口背景）
  void _syncSystemBars(bool dark) {
    _kv.invokeMethod('systemBars', <String, Object>{
      'dark': dark,
      'bg': Wb.c0.toARGB32(),
    }).catchError((_) => null);
  }
}

class Tool {
  Tool({required this.id, this.name = '工具', this.done = false, this.failed = false});
  final String id;
  String name;
  bool done;
  bool failed;
  bool stopped = false;

  void update(Map data) {
    if (data['title'] != null) name = data['title'].toString();
    final status = data['status']?.toString().toLowerCase();
    if (status == 'completed' || status == 'failed' ||
        status == 'cancelled' || status == 'canceled') {
      done = true;
      failed = status == 'failed';
      stopped = status == 'cancelled' || status == 'canceled';
    }
  }

  String state(Msg m) {
    if (failed) return '失败';
    if (stopped || (!done && m.stopped)) return '已停止';
    if (done) return '已完成';
    return m.streaming ? '执行中' : '未完成';
  }

  Color get color => failed ? Wb.err : stopped ? Wb.dim : done ? Wb.ok : Wb.warn;
}

class Msg {
  Msg({required this.role, this.text = ''});
  final String role; // user | bot
  String text;
  List<String> fileNames = const [];
  String thoughts = '';
  final List<Tool> tools = [];
  int ms = 0;
  bool failed = false;
  DateTime? t0;
  /// 本轮消耗积分（引擎 usage_update 的 _meta['codebuddy.ai/requestCredits']）
  double? credits;
  int? percent;
  bool stopped = false;
  bool replayed = false;
  /// 思考内容是否展开（折叠时只显示一行摘要）
  bool thoughtsOpen = false;
  /// 这一轮是命令（引擎本地执行，通常不产生回复文本）
  bool isCmd = false;
  final compact = CompactTracker();
  bool manualCompact = false;
  bool get isSummary => compact.succeeded && text.isEmpty && !stopped && !failed;
  /// 正文回答是否展开（流式时始终展开，长回答可折叠）
  bool bodyOpen = true;
  /// 这一轮注入时引用的记忆（摘要 / 预计 token / 命中原因），消息气泡下方的小条用
  List<MemPick> memoryRefs = const [];
  int memoryTokens = 0;
  bool get streaming => role == 'bot' && !replayed && ms == 0;

  Tool addTool(Map update) {
    final id = (update['toolCallId'] ?? '').toString();
    final existing = id.isEmpty ? null : tools.where((x) => x.id == id).firstOrNull;
    final tool = existing ?? Tool(id: id, name: (update['kind'] ?? '工具').toString());
    tool.update(update);
    if (existing == null) tools.add(tool);
    return tool;
  }
}

/// 从 usage_update 的 _meta 里取本轮积分。
/// 引擎可能给 number / "1.23" / {a:1,b:2} 三种形态，都要认。
double? pickCredits(Object? meta) {
  if (meta is! Map) return null;
  final raw = meta['codebuddy.ai/requestCredits'];
  if (raw == null) return null;
  if (raw is num) return raw.toDouble();
  if (raw is String) {
    final v = double.tryParse(raw.trim());
    return v;
  }
  if (raw is Map) {
    var sum = 0.0;
    var any = false;
    for (final v in raw.values) {
      if (v is num) {
        sum += v.toDouble();
        any = true;
      }
    }
    return any ? sum : null;
  }
  return null;
}

/// 引擎压缩上下文时，会把历史消息转成这类结构塞进新的用户消息里：
///   `<previous_user_message>` `<user_query>` … `</user_query>` `</previous_user_message>`
///   `<previous_assistant_message>` … `</previous_assistant_message>`
///   `<previous_tool_call>` Tool: Bash … `<result>``<omitted />``</result>` `</previous_tool_call>`
/// 用户自己从没打过这些内容，显示时必须整块去掉。
final List<String> _prevTags = [
  'previous_user_message',
  'previous_assistant_message',
  'previous_tool_call',
];

/// 清洗用户可见的正文：去掉引擎注入的所有结构，只留用户真正输入的部分。
///
/// 处理顺序有讲究：先删 previous_* 整块（它们内部还套着 `<user_query>`），
/// 再删技能索引块，最后才剥 `<user_query>` 包装 —— 反过来会把引擎注入的内容留下来。
String cleanUserText(String s) {
  var t = s.replaceAll(
    RegExp(r'<system-reminder\s+data-role="memory">[\s\S]*?</system-reminder>'),
    '',
  );
  for (final tag in _prevTags) {
    t = t.replaceAll(
        RegExp('<$tag>[\\s\\S]*?</$tag>', caseSensitive: false), ' ');
  }
  t = stripSkillBlock(t);
  // user_query 包装：取内部内容
  final m = RegExp(r'<user_query>\s*([\s\S]*?)\s*</user_query>').firstMatch(t);
  if (m != null) t = m.group(1) ?? t;
  // 压缩摘要消息不是用户说的话
  if (isCompactSummary(t)) return '';
  return t.trim();
}

/// 积分显示：整数不带小数点，小数留两位
String fmtCredits(double v) =>
    v == v.roundToDouble() ? v.toStringAsFixed(0) : v.toStringAsFixed(2);

/// 技能索引是每轮拼进用户正文的注入块，引擎会把它当用户消息原样存档。
/// 恢复会话时不剥掉，用户就会看到一大段自己从没打过的提示词。
/// （移植自 1.5.x 的 Web 前端 app.js：stripSkillBlock）
final RegExp _skHeadRe = RegExp(r'^【(?:本机技能索引|本轮指定技能)】');
final RegExp _skItemRe = RegExp(r'^-\s.+—\s+\S*/SKILL\.md$');

String stripSkillBlock(String s) {
  var str = s;
  // 正文外面还套了 <user_query>（引擎靠这对标签识别「用户真正说了什么」），
  // 会话命名 / 摘要都从这里取，显示时一起去掉
  str = str.replaceFirst(RegExp(r'^\s*<user_query>\s*'), '');
  str = str.replaceFirst(RegExp(r'\s*</user_query>\s*$'), '');
  if (!_skHeadRe.hasMatch(str) &&
      !str.contains('【本机技能索引】') &&
      !str.contains('【本轮指定技能】')) {
    return str;
  }
  final out = <String>[];
  var inBlock = false;
  for (final line in str.split('\n')) {
    final l = line.trim();
    if (_skHeadRe.hasMatch(l)) {
      inBlock = true;
      continue;
    }
    if (inBlock) {
      // 块体：技能行 / 空行；遇到别的行说明块结束了
      if (l.isEmpty || _skItemRe.hasMatch(l)) continue;
      inBlock = false;
    }
    out.add(line);
  }
  // 整条都是注入块（用户只发了个附件或空消息）时剩下空串，交给外层过滤掉
  return out.join('\n').replaceFirst(RegExp(r'^\s*\n+'), '').trim();
}

/// 会话名是引擎从「首条用户消息」里取的（初始摘要 / 话题），
/// 1.5.29 之前正文前面带着注入块，于是一批老会话的名字就是那段提示词。
/// 展示前统一剥一遍。
String cleanSessionName(String raw) =>
    stripSkillBlock(raw).replaceAll(RegExp(r'\s+'), ' ').trim();

/// 引擎压缩上下文时会插一条 role=user、正文以 `<cb_summary>` 开头的「摘要消息」。
/// 它不是用户说的话，回放时不能显示，否则聊天里会冒出整段 XML。
bool isCompactSummary(String s) {
  final t = s.trimLeft();
  return t.startsWith('<cb_summary>') || t.startsWith('<cb_summary ');
}

class ChatPage extends StatefulWidget {
  const ChatPage({super.key});

  @override
  State<ChatPage> createState() => _ChatPageState();
}

class _ChatPageState extends State<ChatPage> with WidgetsBindingObserver {
  final _input = TextEditingController();
  final _scroll = ScrollController();
  /// 是否自动贴底；用户上滑看历史时置 false，滑回近底部再恢复。
  /// 之前 _toBottom() 无条件滚到底，导致「思考/流式输出时根本没法往上翻」。
  bool _stickBottom = true;
  /// 程序触发的滚动不影响用户的贴底选择。
  bool _autoScrolling = false;
  final List<Msg> _msgs = [];

  final WbAcp _bus = WbAcp();
  StreamSubscription<WbEvent>? _sub;
  Msg? _active; // 正在接收流式更新的那条机器人消息
  bool _busy = false;
  bool _preparing = false;
  bool _restarting = false;
  bool _starting = false;
  bool _switching = false;
  bool _stopping = false;
  Future<void> _permissionQueue = Future.value();
  final _permissionIds = <String>{};
  ModalRoute<dynamic>? _permissionRoute;
  bool _uploading = false;
  bool _sessionDeleted = false;
  bool _pendingReconnect = false;
  String _startupText = '正在启动本地服务…';
  bool get _ready => !_preparing && !_restarting && !_starting && !_needLogin && _err == null &&
      !_switching && !_sessionDeleted && (_bus.sessionId?.isNotEmpty ?? false);
  final _drafts = <String, ChatDraft>{};
  final _costs = <String, double>{};
  final _contexts = <String, ContextUsage>{};
  ChatDraft? _inFlight;
  final _failedDrafts = <String, ChatDraft>{};
  ChatDraft get _draft => ChatDraft(_input.text, _attach,
      skipMemory: _mem.skipTurn, excludedMemories: _mem.excluded, experienceId: _experienceId);
  void _notice(String text) {
    if (!mounted) return;
    ScaffoldMessenger.of(context)
      ..hideCurrentSnackBar()
      ..showSnackBar(SnackBar(content: Text(text)));
  }

  // 登录（引擎要账号凭证，光有本机密码不够）
  bool _needLogin = false;
  String _loginSite = 'internal';
  String _loginTip = '';
  String _loginErr = '';      // 引擎给的 loginError（如 account.login.failed）
  List<Map<String, dynamic>> _loginMethods = const [];  // 引擎支持的站点
  String _loginHost = '';     // 本次登录页的域名
  Timer? _loginTimer;

  static const _native = MethodChannel('wb/bridge');
  WbRest? _rest;
  Map<String, dynamic> _env = const {};

  // ---- 模型与用量
  /// 当前会话可用模型（session/new 下发的，冷启动时先用本地缓存垫上）
  List<Map<String, dynamic>> _models = const [];
  String _modelId = '';
  /// 本次会话累计积分
  double _sessionCredits = 0;
  /// 最近一次工具调用 id：引擎回包要求 toolCallId 与其中断项对上
  String _lastToolCallId = '';

  // ---- 引擎下发的配置项与可用命令
  /// 可配置项原文（mode / model / thought_level / sandbox / multitask）
  List<Map<String, dynamic>> _configOptions = const [];
  /// 当前配置值：configId -> value
  final Map<String, dynamic> _cfgValues = {};
  /// 引擎推送的可用命令与技能（available_commands_update）
  List<Map<String, dynamic>> _commands = const [];
  /// 积分流水（本地，供用量面板统计）
  List<Map<String, dynamic>> _usage = [];
  final List<AttachChip> _attach = [];
  bool _trajectory = false;
  String? _err;

  // ---- 智能记忆（lib/wb/memory.dart / memory_ui.dart）
  /// 本次草稿的引用状态：输入版本 / 已移除条目 / 本次不用 / 冻结的预览
  final MemDraft _mem = MemDraft();
  bool _memEnabled = false;
  bool _memRequested = false;
  bool _scopeConflict = false;
  String _observedInput = '';
  String _experienceId = '';
  final _recentLearn = <String>[];
  void Function()? _learnOnSuccess;
  Future<void> Function()? _refundTurn;
  static final _privateTurn = RegExp(
    r'(?:(?:不要|别|不用|无需|不得|禁止|不准|不必|勿|不)(?:再|去|给我|自动)?(?:记住|记下|记录这|写入记忆|保存记忆|学习这|使用记忆|调用记忆|存入记忆)|(?:本轮|本次|这次)无痕|do not remember|don.t remember)',
    caseSensitive: false,
  );
  /// 账号的本地哈希映射（null = 未识别/未登录 → 不读不注入）
  String? _ownerId;
  String _projectId = '';
  String _projectName = '';
  List<Map<String, dynamic>> _projects = const [];
  Timer? _memTimer;
  int _memSeq = 0;
  /// 上一轮的工具摘要（只在下一句用户消息时用于「成功证据」规则，用完即弃）
  Map<String, dynamic>? _lastTurnInfo;
  /// 当前这一轮用户原话（_finishTurn 记 _lastTurnInfo 的 goal 用）
  String _activeUserText = '';

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _sub = _bus.events.listen(_onEvent, onError: (Object e) {
      if (!mounted) return;
      if (_busy) _finishTurn(error: _pretty(e));
      setState(() => _err = _pretty(e));
    });
    _scroll.addListener(_onScroll);
    _input.addListener(_onInputChanged);
    _boot();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _loginTimer?.cancel();
    _memTimer?.cancel();
    _sub?.cancel();
    _bus.dispose();
    _input.removeListener(_onInputChanged);
    _input.dispose();
    _scroll.removeListener(_onScroll);
    _scroll.dispose();
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state != AppLifecycleState.resumed || _starting || _switching) return;
    if (_needLogin) {
      _checkLoginOnce();
      return;
    }
    if (!_ready) return;
    // 只补前后台切换期间的事件，不在登录中重复创建会话。
    _bus.connect().catchError((Object e) {
      if (!mounted) return;
      if (_busy) _finishTurn(error: _pretty(e));
      setState(() => _err = _pretty(e));
    });
  }

  Future<void> _retry() async {
    if (!_canChangeSession()) return;
    await _boot(reconnect: true, retryService: true);
  }

  Future<void> _boot({bool reconnect = false, bool retryService = false}) async {
    if (!mounted || _preparing || _starting || _switching || _busy || _stopping) return;
    setState(() {
      _err = null;
      _pendingReconnect = false;
      _starting = true;
      _startupText = retryService ? '正在重新启动本地服务…' : '正在连接本地服务…';
    });
    try {
      if (retryService && await _native.invokeMethod<bool>('retryStartup') != true) {
        throw Exception('本地服务启动失败，请稍后重试');
      }
      final env = await _native.invokeMethod<Map>('env');
      final merged = <String, dynamic>{};
      if (env != null) merged.addAll(Map<String, dynamic>.from(env));
      final port = (merged['port'] as num?)?.toInt() ?? 0;
      if (port <= 0) {
        _rest = null;
        throw Exception('本地服务尚未启动，点重试重新启动服务');
      }
      final keys = await _native.invokeMapMethod<String, String>('gatewayKeys');
      if (keys == null) throw Exception('无法取得本地服务凭证，请重试');
      final rest = WbRest(port, appKey: keys['app']!, execKey: keys['exec']!);
      if (!mounted) return;
      setState(() {
        _rest = rest;
        _env = merged;
        _startupText = '正在等待引擎启动…';
      });
      if (!await _waitEngine()) throw Exception('引擎启动超过 40 秒，请重试');
      if (!mounted) return;
      setState(() => _startupText = reconnect ? '正在恢复会话…' : '正在连接会话…');
      try {
        final live = await rest.envJson().timeout(const Duration(seconds: 3));
        if (mounted) setState(() => _env = {..._env, ...live});
      } catch (_) {}
      if (!mounted) return;
      var restoreHistory = false;
      if (reconnect || _bus.sessionId != null) {
        await _bus.reconnect();
      } else {
        await _bus.connect(onRestore: (state) {
          if (!mounted) return;
          final token = state['acpTurn'];
          if (token is! String || token.isEmpty) {
            restoreHistory = state['acpLastCompleted'] == true;
            return;
          }
          // The foreground service survived Android recreating this page.
          // Bind before replay. Already answered requests must not pop up again.
          final answered = state['acpAnswered'];
          if (answered is List) _permissionIds.addAll(answered.whereType<String>());
          _lastToolCallId = (state['acpLastToolId'] ?? '').toString();
          final started = state['acpStartedAt'];
          final bot = Msg(role: 'bot')
            ..t0 = started is int && started > 0
                ? DateTime.fromMillisecondsSinceEpoch(started) : DateTime.now();
          setState(() {
            _stopping = state['acpStopping'] == true;
            _msgs.add(bot);
            _active = bot;
            _busy = true;
          });
        });
      }
      if (_bus.sessionId?.isNotEmpty != true) throw Exception('没有连接到会话，请重试');
      await _loadModels();
      await _loadConfigOptions();
      await _loadUsage();
      await _loadMemPrefs();
      await _refreshOwner();
      await _loadMemSession();
      if (mounted && restoreHistory && !_scopeConflict && _ownerId != null && _msgs.isEmpty) {
        final id = _bus.sessionId!;
        try {
          final owner = _ownerId;
          final check = await MemApi.call('checkSession', {'owner': owner, 'sessionId': id});
          if (!mounted || owner != _ownerId || check['ok'] != true) return;
          final (messages, percent) = await _history(rest, id);
          if (mounted && _bus.sessionId == id && _msgs.isEmpty) {
            setState(() {
              _msgs.addAll(messages);
              if (percent != null) _contexts.putIfAbsent(id, ContextUsage.new).report(percent);
            });
          }
        } catch (_) {
          _notice('未能恢复上一轮内容，可从会话列表重新打开');
        }
      }
      if (mounted) _toBottom();
    } catch (e) {
      if (!mounted) return;
      final msg = '$e';
      if (msg.contains('Authentication required') || msg.contains('authenticated')) {
        setState(() {
          _needLogin = true;
          _ownerId = null;
          _contexts.clear();
          _mem.reset();
          _recentLearn.clear();
          _lastTurnInfo = null;
          _err = null;
        });
      } else {
        setState(() => _err = _pretty(e));
      }
    } finally {
      if (mounted) setState(() => _starting = false);
    }
  }

  Future<void> _restartEngine() async {
    if (!_canChangeSession()) return;
    final rest = _rest;
    if (rest == null) {
      await _retry();
      return;
    }
    setState(() => _restarting = true);
    try {
      await rest.restartEngine().timeout(const Duration(seconds: 10));
      // 本地服务立即应答，给旧进程时间退出后再探测就绪状态。
      await Future<void>.delayed(const Duration(milliseconds: 800));
      await _boot(reconnect: true);
      if (mounted) _notice(_err == null && !_needLogin ? '引擎已重启，会话已连接' : '会话未连接，请返回对话页重试');
    } catch (e) {
      _notice('重启失败：${_pretty(e)}');
    } finally {
      if (mounted) setState(() => _restarting = false);
    }
  }

  void _afterSkillsChange() {
    if (!mounted) return;
    if (_busy || _stopping || _uploading || _switching) {
      _pendingReconnect = true;
      return;
    }
    _boot(reconnect: true);
  }

  /// 拉模型列表并恢复上次选的模型。
  ///
  /// 冷启动走的是"复用已有 ACP 会话"（connect 里 existing 分支），
  /// 这条路径不经过 session/new，Java 侧的 models 缓存是空的，
  /// 所以先用本地缓存垫上，再拿引擎的最新值覆盖。
  Future<void> _loadModels() async {
    final cached = await kvGet('model.list');
    if (cached != null && cached.isNotEmpty) {
      try {
        final j = jsonDecode(cached);
        if (j is List) {
          final list = j.whereType<Map>().map((e) => Map<String, dynamic>.from(e)).toList();
          if (list.isNotEmpty && mounted) setState(() => _models = list);
        }
      } catch (_) {}
    }

    try {
      final m = await _bus.models();
      final list = ((m['availableModels'] as List?) ?? const [])
          .whereType<Map>()
          .map((e) => Map<String, dynamic>.from(e))
          .toList();
      final cur = (m['currentModelId'] ?? '').toString();
      if (list.isNotEmpty) {
        if (mounted) setState(() => _models = list);
        await kvSet('model.list', jsonEncode(list));
      }
      if (cur.isNotEmpty && mounted) setState(() => _modelId = cur);
    } catch (_) {}

    // 上次选过的模型：引擎新会话的默认值不一定还是它，主动切回去
    final saved = await kvGet('model.id');
    if (!_busy && saved != null &&
        saved.isNotEmpty &&
        saved != _modelId &&
        _models.any((x) => (x['modelId'] ?? '').toString() == saved)) {
      try {
        await _bus.setModel(saved);
        if (mounted) setState(() => _modelId = saved);
      } catch (_) {}
    }
  }

  /// 拉引擎下发的可配置项（权限模式、思考深度、沙箱…）
  Future<void> _loadConfigOptions() async {
    // 先用本地缓存垫上：冷启动走的是"复用已有会话"，不经过 session/new，
    // Java 侧的 configOptions 缓存会是空的
    final cached = await kvGet('cfg.options');
    if (cached != null && cached.isNotEmpty) {
      try {
        final j = jsonDecode(cached);
        if (j is List) {
          final list =
              j.whereType<Map>().map((e) => Map<String, dynamic>.from(e)).toList();
          if (list.isNotEmpty && mounted) setState(() => _configOptions = list);
        }
      } catch (_) {}
    }
    try {
      final list = await _bus.configOptions();
      if (list.isEmpty) return;
      if (mounted) setState(() => _configOptions = list);
      await kvSet('cfg.options', jsonEncode(list));
    } catch (_) {}
  }

  /// 取某个配置项的当前值
  dynamic _cfg(String id, [dynamic fallback]) {
    if (_cfgValues.containsKey(id)) return _cfgValues[id];
    for (final o in _configOptions) {
      if ((o['id'] ?? '') == id) return o['currentValue'];
    }
    return fallback;
  }

  /// 设置配置项：mode（权限模式）/ thought_level / sandbox / multitask
  ///
  /// 返回 true 表示引擎那边已经接受了；false 表示失败并已回滚。
  Future<bool> _setCfg(String id, Object value) async {
    final old = _cfg(id);
    setState(() => _cfgValues[id] = value); // 先动界面，失败再回滚
    try {
      await _bus.setConfigOption(id, value);
      await kvSet('cfg.$id', value.toString());
      return true;
    } catch (e) {
      if (mounted) {
        setState(() {
          if (old == null) {
            _cfgValues.remove(id);
          } else {
            _cfgValues[id] = old;
          }
        });
        ScaffoldMessenger.of(context)
            .showSnackBar(SnackBar(content: Text('设置失败：$e')));
      }
      return false;
    }
  }

  /// 执行一个引擎命令（/compact、/clear 之类）。
  ///
  /// available_commands_update 推来的 name **不带斜杠**（引擎把前导 "/" 去掉了），
  /// 发给引擎时必须补回去，否则会被当成普通聊天内容。
  Future<bool> _runCommand(String name) async {
    final n = name.startsWith('/') ? name.substring(1) : name;
    if (n.isEmpty) return false;
    return _sendText('/$n', isCmd: true);
  }

  /// 压缩上下文：引擎识别 /compact 这条命令
  Future<void> _compactContext() async {
    await _runCommand('compact');
  }

  Future<void> _loadUsage() async {
    final raw = await kvGet('usage.log');
    if (raw == null || raw.isEmpty) return;
    try {
      final j = jsonDecode(raw);
      if (j is List) {
        final list = j.whereType<Map>().map((e) => Map<String, dynamic>.from(e)).toList();
        if (mounted) setState(() => _usage = list);
      }
    } catch (_) {}
  }

  /// 一轮结束时记一条流水（按轮记，不按事件记，否则同一轮会被重复计）
  void _logUsage(double credits) {
    final rec = <String, dynamic>{
      't': DateTime.now().millisecondsSinceEpoch,
      'c': credits,
      'm': _modelId,
    };
    _usage.add(rec);
    if (_usage.length > 2000) _usage.removeRange(0, _usage.length - 2000);
    kvSet('usage.log', jsonEncode(_usage));
  }

  String get _modelName {
    for (final m in _models) {
      if ((m['modelId'] ?? '').toString() == _modelId) {
        return (m['name'] ?? _modelId).toString();
      }
    }
    return _modelId.isEmpty ? '模型' : _modelId;
  }

  /// 模型对应的单价（引擎给的 credits，形如 "x0.29"）
  String _modelRate(Map<String, dynamic> m) {
    final meta = m['_meta'];
    final c = meta is Map ? meta['credits'] : null;
    return (c ?? '').toString();
  }

  /// 轮询本地服务的健康检查，直到引擎回话（401/403 也算起来了）
  Future<bool> _waitEngine() async {
    final rest = _rest;
    if (rest == null) return false;
    final deadline = DateTime.now().add(const Duration(seconds: 40));
    while (mounted && DateTime.now().isBefore(deadline)) {
      final remaining = deadline.difference(DateTime.now());
      final code = await rest.healthStatus().timeout(
        remaining < const Duration(seconds: 4) ? remaining : const Duration(seconds: 4),
        onTimeout: () => 0,
      );
      if (code == -1) throw Exception('本地服务凭证已失效，点重试重新连接');
      if (code == 200 || code == 401 || code == 403) return true;
      await Future<void>.delayed(const Duration(milliseconds: 700));
    }
    return false;
  }

  /// 把 PlatformException 的长串拆成可读的两行
  String _pretty(Object e) {
    var s = '$e'.replaceFirst(RegExp(r'^Exception: '), '');
    if (e is TimeoutException) return '连接超时，请重试';
    if (s.contains('HTTP 413')) return '内容过大，请缩短正文或分开发送附件';
    final i = s.indexOf('UPSTREAM_DOWN');
    if (i >= 0) {
      return '本地引擎还没就绪（8891 未响应）。稍等几秒点重试；'
          '若一直这样，去「运行环境」看引擎错误。';
    }
    if (s.startsWith('PlatformException')) {
      s = s.replaceAll(RegExp(r'^PlatformException\([^,]*,?'), '').trim();
      s = s.replaceAll(RegExp(r', null, null\)$'), '');
    }
    return s;
  }

  // ============================================================ 智能记忆

  Future<void> _loadMemPrefs() async {
    final requested = await kvGet('memory.enabled') == '1';
    final active = await kvGet('memory.active') == '1';
    if (!mounted) return;
    setState(() {
      _memRequested = requested;
      _memEnabled = requested && active;
    });
    if (active != requested) _notice('记忆设置尚未生效，请重启引擎');
  }

  void _onInputChanged() {
    if (_observedInput == _input.text) return;
    _observedInput = _input.text;
    _experienceId = '';
    final hadSelection = _mem.selection != null;
    _mem.inputChanged();
    if (hadSelection && mounted) setState(() {});
    _scheduleMemPreview();
  }

  void _scheduleMemPreview() {
    _memTimer?.cancel();
    if (!_memEnabled || _scopeConflict) return;
    _memTimer = Timer(const Duration(milliseconds: 280), () {
      if (mounted) _refreshMemPreview();
    });
  }

  /// 按当前输入重新挑记忆（原生本地检索 + 预算）。结果带输入版本/账号/项目/会话，
  /// 迟到的结果会被 MemDraft.accept 丢掉（切会话/切账号/改输入之后返回的一律作废）。
  Future<void> _refreshMemPreview() async {
    _memTimer?.cancel();
    final sid = _bus.sessionId;
    final owner = _ownerId;
    final text = _input.text.trim();
    final ver = _mem.inputVersion;
    _mem.sessionId = sid;
    _mem.ownerId = owner;
    _mem.projectId = _projectId;
    final blocked = _privateTurn.hasMatch(text) || !_memEnabled || _scopeConflict ||
        owner == null ||
        owner.isEmpty ||
        sid == null ||
        sid.isEmpty ||
        _mem.skipTurn ||
        text.isEmpty ||
        text.startsWith('/');
    if (blocked) {
      if (mounted && _mem.selection != null) setState(() => _mem.selection = null);
      return;
    }
    final seq = ++_memSeq;
    try {
      final r = await MemApi.preview(
        owner: owner,
        projectId: _projectId,
        sessionId: sid,
        input: text,
        lastQuery: _recentLearn.isEmpty ? '' : _recentLearn.last,
        experienceId: _experienceId,
        excluded: _mem.excluded.toList(),
      ).timeout(const Duration(milliseconds: 1500));
      if (!mounted || seq != _memSeq || !_memEnabled || _scopeConflict) return;
      final sel = MemSelection.fromJson(r,
          inputVersion: ver, sessionId: sid, ownerId: owner, projectId: _projectId);
      if (!_mem.accept(sel)) return;
      setState(() {});
    } catch (_) {
      if (mounted && _preparing && seq == _memSeq) _notice('暂时无法检索记忆，本轮不追加记忆');

    }
  }

  /// 第二阶段自动学习：本地规则产生「待确认」候选。只在发送成功后调用，不调模型。
  Future<void> _runLearn(String text, List<String> recent, Map<String, dynamic>? prevTurn) async {
    final owner = _ownerId;
    final sid = _bus.sessionId;
    if (!_memEnabled || _scopeConflict || owner == null || owner.isEmpty || sid == null || sid.isEmpty) return;
    final t = text.trim();
    if (t.isEmpty || t.startsWith('/') || t.length > 500) return;
    try {
      final r = await MemApi.learn(
        owner: owner,
        sessionId: sid,
        projectId: _projectId,
        text: t,
        recent: recent,
        prevTurn: prevTurn,
      );
      final created = ((r['created'] as List?) ?? const []).length;
      if (created > 0 && mounted) {
        _notice('已生成 $created 条待确认记忆：侧栏「记忆」→「待确认」里确认');
      }
    } catch (_) {}
  }

  /// 读登录账号（/api/v1/auth/account/status 的 account.userId）→ 本地哈希成 owner_id。
  /// 未登录/识别不到账号 → _ownerId = null → 不查、不注入。
  Future<void> _refreshOwner() async {
    final rest = _rest;
    if (rest == null) return;
    String? owner;
    try {
      final st = await rest.accountStatus().timeout(const Duration(seconds: 5));
      final acc = st['account'];
      final uid = acc is Map ? (acc['userId'] ?? '').toString() : '';
      if (st['authenticated'] == true && uid.isNotEmpty) {
        final o = await MemApi.ownerId(uid);
        if (o.isNotEmpty) owner = o;
      }
    } catch (_) {
      owner = null;
    }
    if (!mounted || rest != _rest) return;
    if (owner != _ownerId) {
      setState(() {
        if (_ownerId != null) _contexts.clear();
        _ownerId = owner;
        _recentLearn.clear();
        _lastTurnInfo = null;
        _experienceId = '';
        _projectId = '';
        _projectName = '';
        _projects = const [];
        _mem.reset(sessionId: _bus.sessionId, ownerId: owner, projectId: '');
      });
    }
  }

  /// 读当前会话绑定的项目 + 该账号的项目列表；切会话时清掉预览/移除记录/本次不用。
  Future<void> _loadMemSession() async {
    final owner = _ownerId;
    final sid = _bus.sessionId;
    _memSeq++;
    _scopeConflict = false;
    final draft = _draft;
    _recentLearn.clear();
    _lastTurnInfo = null;
    _projectId = '';
    _projectName = '';
    _mem.reset(sessionId: sid, ownerId: owner);
    _restoreDraftMemory(draft);
    if (owner == null || owner.isEmpty || sid == null || sid.isEmpty) {
      if (mounted) {
        setState(() {
          _projectId = '';
          _projectName = '';
        });
      }
      return;
    }
    try {
      final r = await MemApi.sessionProject(sessionId: sid, owner: owner);
      if (!mounted || sid != _bus.sessionId || owner != _ownerId) return;
      if (r['ok'] == false) {
        setState(() => _scopeConflict = true);
        _notice('此会话属于其他账号，请新建对话');
        return;
      }
      setState(() {
        _projects = ((r['projects'] as List?) ?? const [])
            .whereType<Map>()
            .map((e) => Map<String, dynamic>.from(e))
            .toList();
        _projectId = (r['projectId'] ?? '').toString();
        _projectName = (r['projectName'] ?? '').toString();
        _mem.projectId = _projectId;
      });
    } catch (_) {}
    _scheduleMemPreview();
  }

  Future<void> _changeProject(String id, String name) async {
    final owner = _ownerId;
    final sid = _bus.sessionId;
    if (owner == null || sid == null || !_canChangeSession()) return;
    final r = await MemApi.setProject(sessionId: sid, owner: owner, projectId: id);
    if (r['ok'] != true) {
      _notice((r['error'] ?? '切换项目失败').toString());
      return;
    }
    if (!mounted || owner != _ownerId || sid != _bus.sessionId) return;
    setState(() {
      _projectId = id;
      _projectName = name;
      _resetProjectMemory(id);
    });
    _scheduleMemPreview();
  }

  Future<void> _pickProjectForSession() async {
    final owner = _ownerId;
    final sid = _bus.sessionId;
    if (owner == null || sid == null) {
      _notice('会话还没连上，稍后再试');
      return;
    }
    try {
      final r = await MemApi.sessionProject(sessionId: sid, owner: owner);
      if (mounted) {
        setState(() {
          _projects = ((r['projects'] as List?) ?? const [])
              .whereType<Map>()
              .map((e) => Map<String, dynamic>.from(e))
              .toList();
        });
      }
    } catch (_) {}
    if (!mounted) return;
    final ctl = TextEditingController();
    final picked = await showModalBottomSheet<Map<String, dynamic>>(
      context: context,
      backgroundColor: Wb.c0,
      isScrollControlled: true,
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, setLocal) => SafeArea(
          child: Padding(
            padding: EdgeInsets.only(bottom: MediaQuery.of(ctx).viewInsets.bottom),
            child: SingleChildScrollView(
              padding: const EdgeInsets.fromLTRB(16, 14, 16, 16),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                mainAxisSize: MainAxisSize.min,
                children: [
                  Text('当前项目（与本次会话绑定）',
                      style: TextStyle(color: Wb.text, fontSize: 14, fontWeight: FontWeight.w600)),
                  const SizedBox(height: 4),
                  Text('未选择时只查本账号通用记忆；项目记忆只在其绑定的会话里生效。',
                      style: TextStyle(color: Wb.dim, fontSize: 11)),
                  const SizedBox(height: 8),
                  ListTile(
                    dense: true,
                    contentPadding: EdgeInsets.zero,
                    leading: Icon(Icons.close, size: 18, color: _projectId.isEmpty ? Wb.accent : Wb.dim),
                    title: Text('不选择项目', style: TextStyle(color: Wb.text, fontSize: 13)),
                    onTap: () => Navigator.pop(ctx, {'id': '', 'name': ''}),
                  ),
                  for (final p in _projects)
                    ListTile(
                      dense: true,
                      contentPadding: EdgeInsets.zero,
                      leading: Icon(Icons.folder_outlined,
                          size: 18, color: (p['id'] ?? '') == _projectId ? Wb.accent : Wb.dim),
                      title: Text((p['name'] ?? '').toString(),
                          style: TextStyle(color: Wb.text, fontSize: 13)),
                      onTap: () => Navigator.pop(ctx, p),
                    ),
                  const Divider(height: 16),
                  Row(
                    children: [
                      Expanded(
                        child: TextField(
                          controller: ctl,
                          style: TextStyle(color: Wb.text, fontSize: 13),
                          decoration: InputDecoration(
                            hintText: '新建项目名，如：手机版开发',
                            hintStyle: TextStyle(color: Wb.dim, fontSize: 12),
                            isDense: true,
                            border: OutlineInputBorder(borderRadius: BorderRadius.circular(8)),
                          ),
                        ),
                      ),
                      const SizedBox(width: 8),
                      FilledButton(
                        onPressed: () async {
                          final name = ctl.text.trim();
                          if (name.isEmpty) return;
                          final r = await MemApi.createProject(owner: owner, name: name);
                          if (r['ok'] == true && ctx.mounted) {
                            Navigator.pop(ctx, {'id': r['id'], 'name': r['name']});
                          }
                        },
                        child: const Text('新建'),
                      ),
                    ],
                  ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
    if (picked == null) return;
    await _changeProject((picked['id'] ?? '').toString(), (picked['name'] ?? '').toString());
  }

  void _resetProjectMemory(String id) {
    _lastTurnInfo = null;
    _recentLearn.clear();
    _experienceId = '';
    _mem.projectChanged(id);
  }

  Future<void> _openMemoryCenter() async {
    if (_preparing || _switching || _restarting) return;
    final originalOwner = _ownerId;
    await _refreshOwner();
    if (!mounted) return;
    if (_ownerId != originalOwner) await _loadMemSession();
    if (!mounted) return;
    final owner = _ownerId;
    final sid = _bus.sessionId;
    final rest = _rest;
    if (rest == null) return;
    await wbSheet(
      context,
      '记忆',
      MemoryCenterPanel(
        rest: rest,
        ownerId: _ownerId,
        sessionId: _bus.sessionId,
        projectId: _projectId,
        projectName: _projectName,
        enabled: _memRequested,
        onEnabledChanged: _setMemEnabled,
        onProjectChanged: (id, name) {
          if (!mounted || owner != _ownerId || sid != _bus.sessionId) return;
          setState(() {
            _projectId = id;
            _projectName = name;
            _resetProjectMemory(id);
          });
          _scheduleMemPreview();
        },
        onChanged: () {
          if (!mounted || owner != _ownerId || sid != _bus.sessionId) return;
          setState(_mem.inputChanged);
          _scheduleMemPreview();
        },
        onRunExp: (id, prompt) {
          if (!mounted || owner != _ownerId || sid != _bus.sessionId) return;
          if (!_ready || _busy || _stopping || _uploading || !_memEnabled || _mem.skipTurn) {
            _notice('请在空闲且已开启智能记忆的会话中使用');
            return;
          }
          if (!_draft.isEmpty) {
            _notice('已保留原草稿和附件。请先处理草稿，或在新对话中使用经验');
            return;
          }
          setState(() {
            _loadDraft(ChatDraft(prompt, const []));
            _experienceId = id;
          });
          _scheduleMemPreview();
          _notice('请核对经验和任务，再点发送');
        },
      ),
    );
  }

  /// 总开关：写 kv（Engine 启动脚本读同一个键决定是否注原生记忆开关），需要重启引擎生效。
  Future<void> _setMemEnabled(bool on) async {
    if (on == _memRequested || !_ready || !_canChangeSession()) return;
    final ok = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        backgroundColor: Wb.surface,
        title: Text(on ? '开启智能记忆' : '关闭智能记忆', style: TextStyle(color: Wb.text, fontSize: 14)),
        content: Text(
          on
              ? '立即重启引擎，切换到本机智能记忆。选中的内容会发给模型并随会话保留，确认后的候选才会自动引用。' 
              : '重启后将恢复原生记忆。已发出的记忆仍在旧会话中，如需隔离请新建对话。',
          style: TextStyle(color: Wb.dim, fontSize: 12.5, height: 1.5),
        ),
        actions: [
          TextButton(onPressed: () => Navigator.pop(ctx, false), child: const Text('取消')),
          FilledButton(onPressed: () => Navigator.pop(ctx, true), child: const Text('立即重启')),
        ],
      ),
    );
    if (ok != true || !mounted || !_ready || !_canChangeSession()) return;
    await kvSet('memory.enabled', on ? '1' : '0');
    if (!mounted) return;
    setState(() {
      _memRequested = on;
      _memEnabled = false;
      _memSeq++;
      _mem.inputChanged();
    });
    await _restartEngine();
  }

  Future<void> _openMemPreviewSheet() async {
    final sel = _mem.selection;
    if (sel == null) return;
    await showMemRefSheet(
      context,
      sel: sel,
      projectName: _projectName,
      onRemove: (id) {
        if (!mounted) return;
        setState(() => _mem.removeItem(id));
        _scheduleMemPreview();
      },
      onSkipTurn: () {
        if (!mounted) return;
        setState(() => _mem.skipThisTurn());
      },
      onPickProject: _pickProjectForSession,
    );
  }

  /// 长按用户消息 → 「记住」：预填原文，选类型/范围后存进本机记忆库。
  Future<void> _rememberFromMessage(Msg m) async {
    final owner = _ownerId;
    if (owner == null) {
      _notice('未识别账号，不能保存记忆');
      return;
    }
    final text = m.text.trim();
    final ok = await showMemoryEditDialog(
      context,
      ownerId: owner,
      projectId: _projectId,
      projectName: _projectName,
      prefillSummary: text.length > 200 ? text.substring(0, 200) : text,
      prefillSource: 'chat',
      sourceSession: _bus.sessionId ?? '',
      sourceTurn: DateTime.now().millisecondsSinceEpoch.toString(),
    );
    if (ok) {
      _notice('已记住');
      _scheduleMemPreview();
    }
  }

  Future<void> _showMemRefsOfMessage(Msg m) async {
    final items = m.memoryRefs;
    if (items.isEmpty) return;
    await showDialog<void>(
      context: context,
      builder: (ctx) => AlertDialog(
        backgroundColor: Wb.surface,
        title: Text('本轮引用的记忆', style: TextStyle(color: Wb.text, fontSize: 14)),
        content: SizedBox(
          width: double.maxFinite,
          child: SingleChildScrollView(
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
              Text('本轮预计 ${m.memoryTokens} token，含记忆说明和格式。各条下方仅估算正文。'
                  '引用内容随消息保留在会话历史中。',
                    style: TextStyle(color: Wb.dim, fontSize: 10.5, height: 1.4)),
                const SizedBox(height: 8),
                for (final it in items)
                  Padding(
                    padding: const EdgeInsets.only(bottom: 8),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text('· ${it.summary}',
                            style: TextStyle(color: Wb.text, fontSize: 12.5, height: 1.45)),
                        Text(
                          '${kMemTypeCn[it.type] ?? it.type} · 预计 ${it.tokens} token'
                          '${it.reasons.isEmpty ? '' : ' · ${it.reasons.join('，')}'}',
                          style: TextStyle(color: Wb.dim, fontSize: 10.5),
                        ),
                      ],
                    ),
                  ),
              ],
            ),
          ),
        ),
        actions: [TextButton(onPressed: () => Navigator.pop(ctx), child: const Text('关闭'))],
      ),
    );
  }

  Future<void> _send() async {
    await _sendText(_input.text);
  }

  /// 工具栏命令和正在编辑的草稿相互独立。
  Future<bool> _sendText(String text, {bool isCmd = false}) async {
    if (!_ready || _busy || _stopping || _uploading) return false;
    if (_scopeConflict) {
      _notice('会话账号不匹配，请新建对话');
      return false;
    }
    setState(() => _preparing = true);
    try {
      return await _prepareSend(text, isCmd: isCmd);
    } finally {
      if (mounted) setState(() => _preparing = false);
    }
  }

  Future<bool> _prepareSend(String text, {required bool isCmd}) async {
    final draft = isCmd ? ChatDraft(text, const []) : _draft;
    text = text.trim();
    if (text.isEmpty) return false;
    final parts = draft.parts();
    if (draft.remaining(parts) < 0) {
      _notice('消息太大，请缩短正文或分开发送图片。草稿已保留。');
      return false;
    }

    // ---- 智能记忆：发送前冻结本次选择，核对账号 / 项目 / 会话 / 输入版本 / 记忆版本。
    // 任何一项在异步过程中变了 → 放弃注入（并回滚刚写的记录），绝不把旧范围的记忆带出去。
    String memBlock = '';
    var memPicks = const <MemPick>[];
    var memTokens = 0;
    final sid0 = _bus.sessionId;
    final owner0 = _ownerId;
    final project0 = _projectId;
    final version = _mem.inputVersion;
    final requestedExperience = _experienceId;
    final skip = _mem.skipTurn || _privateTurn.hasMatch(text);
    if (!isCmd && requestedExperience.isNotEmpty && (skip || !_memEnabled || owner0 == null)) {
      _notice('本轮无法引用指定经验，已保留草稿');
      return false;
    }
    final command = isCmd || text.startsWith('/');
    bool valid() => mounted && !_starting && !_switching && !_sessionDeleted &&
        _err == null && !_needLogin && !_scopeConflict && !_busy &&
        owner0 == _ownerId && sid0 == _bus.sessionId && project0 == _projectId &&
        (isCmd || (_mem.inputVersion == version && _input.text.trim() == text));
    if (sid0 == null || !valid()) return false;
    _refundTurn = null;
    _learnOnSuccess = null;
    if (_memEnabled && owner0 != null && owner0.isNotEmpty) {
      await _refreshOwner();
      if (!mounted) return false;
      if (_ownerId != owner0) {
        await _loadMemSession();
        _notice('登录状态已变化，本轮未发送。请确认账号后再试');
        return false;
      }
      if (!valid()) return false;
      if (!command && !skip) {
        if (_mem.selection == null || (_mem.selection!.items.isNotEmpty && _mem.selection!.block.isEmpty)) {
          await _refreshMemPreview();
        }
        if (!valid()) return false;
        final sel = _mem.selection;
        if (sel != null && sel.items.isNotEmpty && sel.stillValid(
            inputVersion: version, sessionId: sid0, ownerId: owner0, projectId: project0)) {
          final turnId = 't_${DateTime.now().microsecondsSinceEpoch}';
          Future<void> refund() async {
            try {
              await MemApi.rollback(owner: owner0, sessionId: sid0, turnId: turnId);
              if (mounted && sid0 == _bus.sessionId && owner0 == _ownerId) {
                setState(_mem.inputChanged);
                _scheduleMemPreview();
              }
            } catch (_) {
              _notice('这次记忆用量未能回退，请核对本轮引用');
            }
          }

          try {
            final r = await MemApi.commit(
              owner: owner0, projectId: project0, sessionId: sid0, turnId: turnId,
              gen: sel.gen, model: _modelId, input: text,
              lastQuery: _recentLearn.isEmpty ? '' : _recentLearn.last,
              items: [for (final it in sel.items) {'id': it.id, 'revision': it.revision}],
            ).timeout(const Duration(seconds: 2));
            if (!valid()) {
              await refund();
              return false;
            }
            memBlock = (r['block'] ?? '').toString();
            if (memBlock.isNotEmpty) {
            memTokens = (r['totalTokens'] as num?)?.toInt() ?? sel.totalTokens;
            final byId = {for (final it in sel.items) it.id: it};
              memPicks = [
                for (final e in ((r['items'] as List?) ?? const []).whereType<Map>())
                  if (byId[e['id']]?.revision == e['revision'] && byId.containsKey(e['id']))
                    byId[e['id']]!,
              ];
              _refundTurn = refund;
            }
            if (memPicks.length != sel.items.length || memBlock != sel.block) {
              if (_refundTurn != null) await _refundTurn!();
              _refundTurn = null;
              if (mounted) setState(_mem.inputChanged);
              _scheduleMemPreview();
              _notice('引用内容已变化，请核对后再发送');
              return false;
            }
          } catch (_) {
            _refundTurn = null;
            // 原生队列会先处理已提交的写入，再退回同一轮的预留。
            unawaited(refund());
            memBlock = '';
          memPicks = const [];
          memTokens = 0;
            if (!valid()) return false;
            _notice('记忆服务暂不可用，本轮不追加记忆');
          }
        }
        if (requestedExperience.isNotEmpty && !memPicks.any((it) => it.id == requestedExperience)) {
          if (_refundTurn != null) await _refundTurn!();
          _refundTurn = null;
          _notice('未能引用所选经验，可能已引用、已修改或超出预算。本轮未发送，请在对应项目的新对话中重试');
          return false;
        }
        final prev = _lastTurnInfo;
        final recent = List<String>.of(_recentLearn);
        if (requestedExperience.isEmpty) {
          _learnOnSuccess = () {
            if (sid0 != _bus.sessionId || owner0 != _ownerId || project0 != _projectId || !_memEnabled) return;
            unawaited(_runLearn(text, recent, prev));
            if (text.length <= 500) {
              _recentLearn.add(text);
              if (_recentLearn.length > 8) _recentLearn.removeAt(0);
            }
          };
        }
      }
    }
    _lastTurnInfo = null;

    final bot = Msg(role: 'bot')
      ..t0 = DateTime.now()
      ..isCmd = command
      ..manualCompact = text == '/compact' || text.startsWith('/compact ');
    setState(() {
      _msgs.add(Msg(role: 'user', text: text)
        ..fileNames = draft.files.map((a) => a.name).toList()
        ..memoryRefs = memPicks
        ..memoryTokens = memTokens);
      _msgs.add(bot);
      _active = bot;
      _busy = true;
      _lastToolCallId = '';
      _inFlight = isCmd ? null : draft;
      if (!isCmd) {
        _input.clear();
        _attach.clear();
        _mem.excluded.clear();
        _mem.skipTurn = false;
      }
    });
    _activeUserText = text;
    _toBottom(force: true);
    try {
      await _bus.prompt(text, parts: parts, memory: memBlock, memoryOwner: owner0,
        experienceRevisions: {for (final p in memPicks) if (p.type == 'exp') p.id: p.revision},
      );
      return true;
    } catch (e) {
      if (_active == bot) _finishTurn(error: _pretty(e), unsent: true);
      return false;
    }
  }

  Future<void> _pickAttach() async {
    final rest = _rest;
    final sid = _bus.sessionId;
    if (rest == null || !_ready || _uploading || sid == null) return;
    setState(() => _uploading = true);
    try {
      final r = await _native.invokeMethod<Map>('pickFile');
      if (r == null || !mounted || sid != _bus.sessionId) return;
      var name = (r['name'] ?? 'file').toString();
      var bytes = r['bytes'] as Uint8List?;
      if (bytes == null || bytes.isEmpty) {
        _notice('这个文件是空的，请重新选择');
        return;
      }
      var image = ChatDraft.mime(name).startsWith('image/');
      if (image && !_draft.canInline(AttachChip(
          name: name, path: '', isImage: true, bytes: bytes))) {
        final available = ((_draft.remaining(_draft.parts()) - 1024) * 0.70).floor();
        final compressible = available >= 65536;
        final choice = await showDialog<String>(
          context: context,
          builder: (ctx) => AlertDialog(
            title: const Text('图片超过消息大小限制'),
            content: Text(compressible
                ? '可压缩为静态 JPG 副本，原图不变。按文件添加会保留原图，但模型可能无法直接看图。'
                : '请分开发送图片，或按文件添加原图。作为文件时模型可能无法直接看图。'),
            actions: [
              TextButton(onPressed: () => Navigator.pop(ctx), child: const Text('取消')),
              TextButton(onPressed: () => Navigator.pop(ctx, 'file'), child: const Text('按文件添加')),
              if (compressible)
                FilledButton(onPressed: () => Navigator.pop(ctx, 'jpg'), child: const Text('压缩副本')),
            ],
          ),
        );
        if (choice == null || !mounted || sid != _bus.sessionId) return;
        image = choice == 'jpg';
        if (image) {
          bytes = await _native.invokeMethod<Uint8List>('compressPhoto', {
            'bytes': bytes, 'maxBytes': available,
          });
          final stem = name.replaceFirst(RegExp(r'\.[^.]+$'), '');
          name = '$stem-压缩.jpg';
          if (bytes == null || bytes.isEmpty ||
              !_draft.canInline(AttachChip(name: name, path: '', isImage: true, bytes: bytes))) {
            _notice('压缩后仍超出限制，请分开发送');
            return;
          }
        }
      }
      final up = await rest.upload(name, bytes).timeout(const Duration(seconds: 30));
      final path = (up['path'] ?? '').toString();
      if (path.isEmpty) throw Exception('上传没有返回路径');
      if (!mounted || sid != _bus.sessionId) return;
      setState(() => _attach.add(AttachChip(
        name: (up['label'] ?? name).toString(),
        path: path,
        isImage: image,
        bytes: image ? bytes : null,
      )));
    } catch (e) {
      _notice('添加附件失败：${_pretty(e)}');
    } finally {
      if (mounted) setState(() => _uploading = false);
      if (_pendingReconnect) _afterSkillsChange();
    }
  }

  void _restoreDraftMemory(ChatDraft? draft) {
    _mem.inputChanged();
    _mem.skipTurn = draft?.skipMemory ?? false;
    _mem.excluded
      ..clear()
      ..addAll(draft?.excludedMemories ?? const <String>{});
    _experienceId = draft?.experienceId ?? '';
  }

  void _loadDraft(ChatDraft? draft) {
    _input.value = TextEditingValue(
      text: draft?.text ?? '',
      selection: TextSelection.collapsed(offset: draft?.text.length ?? 0),
    );
    _attach
      ..clear()
      ..addAll(draft?.files ?? const []);
    _restoreDraftMemory(draft);
    _scheduleMemPreview();
  }

  void _swapFailedDraft() {
    final sid = _bus.sessionId;
    if (_preparing || sid == null || _uploading || _switching) return;
    final failed = _failedDrafts.remove(sid);
    if (failed == null) return;
    final current = _draft;
    if (!current.isEmpty) _failedDrafts[sid] = current;
    setState(() => _loadDraft(failed));
  }

  Future<(List<Msg>, int?)> _history(WbRest rest, String id) async {
    final stopped = await _bus.stoppedReplies(id);
    try {
      final events = await rest.replay(id).timeout(const Duration(seconds: 15));
      return _msgsFromReplay(events, stopped);
    } catch (_) {
      final h = await rest.history(id).timeout(const Duration(seconds: 15));
      final out = <Msg>[];
      for (final m in ((h['requests'] as List?) ?? const []).whereType<Map>()) {
        final ui = cleanUserText((m['userInput'] ?? '').toString());
        final fr = (m['finalReply'] ?? '').toString();
        if (ui.isNotEmpty) out.add(Msg(role: 'user', text: ui));
        if (fr.isNotEmpty) {
          final request = acpId(m, 'requestId');
          out.add(Msg(role: 'bot', text: fr)
            ..replayed = true
            ..stopped = stopped.contains('r:$request') ||
                m['stopReason'] == 'cancelled' || m['stopReason'] == 'canceled');
        }
      }
      return (out, null);
    }
  }

  Future<void> _onSessionDeleted(String id) async {
    _drafts.remove(id);
    _failedDrafts.remove(id);
    _costs.remove(id);
    _contexts.remove(id);
    if (id != _bus.sessionId || !mounted) return;
    setState(() {
      _sessionDeleted = true;
      _msgs.clear();
      _sessionCredits = 0;
      _loadDraft(null);
    });
    await _openSession();
  }

  /// 确认引擎已切换后，再一次性切换聊天记录、草稿与用量。
  Future<void> _openSession([String? id]) async {
    final rest = _rest;
    if (rest == null || !_canChangeSession()) return;
    final previous = _bus.sessionId;
    if (id != null && id.isEmpty) return;
    setState(() => _switching = true);
    try {
      if (id != null && _ownerId != null) {
        final check = await MemApi.call('checkSession', {'owner': _ownerId, 'sessionId': id});
        if (!mounted) return;
        if (check['ok'] != true) {
          _notice('会话账号不匹配，请新建对话');
          return;
        }
      }
      final (out, percent) = id == null ? (<Msg>[], null) : await _history(rest, id);
      if (!mounted) return;
      if (id == null) {
        await _bus.startNew();
      } else if (id != previous || _err != null) {
        await _bus.attachSession(id);
      }
      if (!mounted) return;
      final next = _bus.sessionId!;
      setState(() {
        if (previous != null && !_sessionDeleted) {
          final draft = _draft;
          if (!draft.isEmpty) _drafts[previous] = draft;
          _costs[previous] = _sessionCredits;
        }
        _sessionDeleted = false;
        _err = null;
        _msgs..clear()..addAll(out);
        if (id == null) _contexts.remove(next);
        if (percent != null) {
          _contexts.putIfAbsent(next, ContextUsage.new).report(percent);
        }
        _loadDraft(_drafts.remove(next));
        _sessionCredits = _costs.remove(next) ?? 0;
        _lastToolCallId = '';
        _stickBottom = true;
        _trajectory = false;
        if (next != previous) _cfgValues.clear();
      });
      await _loadModels();
      await _loadConfigOptions();
      await _loadMemSession();
      _lastTurnInfo = null;
      _toBottom(force: true);
    } catch (e) {
      _notice('${id == null ? "新建" : "打开"}会话失败：${_pretty(e)}');
    } finally {
      if (mounted) setState(() => _switching = false);
      if (_pendingReconnect) _afterSkillsChange();
    }
  }

  bool _canChangeSession() {
    if (_preparing || _restarting || _busy || _stopping) {
      _notice('请等待当前回复完成，或先点停止');
      return false;
    }
    if (_uploading) {
      _notice('正在添加附件，请稍候');
      return false;
    }
    return !_starting && !_needLogin && !_switching;
  }

  /// 用引擎的 replay 事件序列重建消息列表（含思考过程与工具调用）
  ///
  /// ★ 三个关键点：
  ///   1) 按 messageId 分组 —— 一轮里可能有多个 messageId：
  ///      一个是引擎压缩上下文产生的 `<cb_summary>` 摘要，一个是真正的回复，
  ///      混在一条里显示就会出现一大段 XML。
  ///   2) 引擎压缩时还会把历史转成 `<previous_*>` 块塞进正文，显示前要剥掉。
  ///   3) 纯摘要的消息整条不显示（那是给模型看的，不是给用户看的）。
  (List<Msg>, int?) _msgsFromReplay(List<Map<String, dynamic>> evs, Set<String> stopped) {
    final lastReplies = <String, Msg>{};
    Msg? lastReply;
    int? percent;
    final tools = <String, Tool>{};
    final compact = CompactTracker();
    final out = <Msg>[];
    final byId = <String, Msg>{};

    Msg slot(String role, Object? mid) {
      var id = (mid ?? '').toString();
      if (id.isEmpty) id = '${role}_${out.length}';
      final key = '$role#$id';
      final hit = byId[key];
      if (hit != null) return hit;
      final m = Msg(role: role)..replayed = true;
      byId[key] = m;
      out.add(m);
      return m;
    }

    for (final e in evs) {
      final u = (e['update'] as Map?)?.cast<String, dynamic>() ?? const {};
      final t = (u['sessionUpdate'] ?? '').toString();
      final txt = chunkText(u['content']);
      final mid = acpId(u, 'messageId');

      if (t == 'usage_update') {
        percent = contextPercent(u) ?? percent;
      } else if (t == 'user_message_chunk') {
        if (txt.trim().isEmpty) continue;
        lastReply = null;
        slot('user', mid).text += txt;
      } else if (t == 'agent_thought_chunk') {
        final m = slot('bot', mid);
        if (txt.isNotEmpty) {
          // 同一轮的思考在 replay 里已合并成整段，中间隔过工具调用的会另起一段
          m.thoughts += (m.thoughts.isEmpty ? '' : '\n\n') + txt;
        }
      } else if (t == 'agent_message_chunk') {
        final before = compact.confirmed;
        if (compact.consume(u, txt)) {
          if (!before && compact.confirmed) percent = 0;
          continue;
        }
        if (txt.isEmpty) continue;
        final m = slot('bot', mid);
        m.text += txt;
        if (mid.isNotEmpty && stopped.contains('m:$mid')) m.stopped = true;
        lastReply = m;
        final request = acpId(u, 'requestId');
        if (request.isNotEmpty) lastReplies[request] = m;
      } else if (t == 'session_end' &&
          (u['stopReason'] == 'cancelled' || u['stopReason'] == 'canceled')) {
        final request = acpId(u, 'requestId');
        final reply = request.isEmpty ? lastReply : lastReplies[request];
        reply?.stopped = true;
      } else if (t == 'tool_call') {
        final tool = slot('bot', mid).addTool(u);
        if (tool.id.isNotEmpty) tools[tool.id] = tool;
      } else if (t == 'tool_call_update') {
        tools[u['toolCallId']?.toString()]?.update(u);
      }
    }

    for (final entry in lastReplies.entries) {
      if (stopped.contains('r:${entry.key}')) entry.value.stopped = true;
    }

    // 收尾：清洗正文，剔除压缩摘要消息
    final keep = <Msg>[];
    for (final m in out) {
      if (m.role == 'user') {
        final text = cleanUserText(m.text);
        if (text.trim().isEmpty) continue;
        m.text = text;
        keep.add(m);
      } else {
        final raw = m.text.trimLeft();
        if (raw.startsWith('<cb_summary')) {
          // 引擎压缩上下文的摘要，不是给用户看的回复 → 整条不显示
          continue;
        }
        m.text = cleanUserText(m.text);
        if (m.text.isEmpty && m.thoughts.isEmpty && m.tools.isEmpty) continue;
        keep.add(m);
      }
    }
    return (keep, percent);
  }

  /// 兼容旧调用：现在统一走 stripSkillBlock
  // ignore: unused_element
  String _stripQuery(String s) => stripSkillBlock(s);

  Future<void> _stop() async {
    final turn = _active;
    if (_stopping || turn == null) return;
    setState(() => _stopping = true);
    try {
      await _bus.cancel();
      if (_active == turn) _finishTurn(stopped: true);
    } catch (e) {
      if (_active == turn) _finishTurn(error: '无法确认引擎已停止，请检查执行结果。${_pretty(e)}');
    } finally {
      if (mounted) setState(() => _stopping = false);
      if (_pendingReconnect) _afterSkillsChange();
    }
  }

  /// 这一轮结束：不管是正常、出错还是被用户停掉，都走这里收尾
  void _finishTurn({String? error, bool stopped = false, bool unsent = false}) {
    final bot = _active;
    if (!mounted || bot == null) return;
    final refund = _refundTurn;
    final learn = _learnOnSuccess;
    _refundTurn = null;
    _learnOnSuccess = null;
    if (unsent && refund != null) unawaited(refund());
    final route = _permissionRoute;
    _permissionRoute = null;
    if (route != null && route.isActive) route.navigator?.removeRoute(route);
    _permissionIds.clear();
    setState(() {
      final draft = _inFlight;
      _inFlight = null;
      if (error != null && draft != null) {
        if (_draft.isEmpty && !_uploading) {
          _loadDraft(draft);
        } else if (_bus.sessionId != null) {
          _failedDrafts[_bus.sessionId!] = draft;
        }
      }
      if (unsent && _msgs.length >= 2) {
        _msgs[_msgs.length - 2].memoryRefs = const [];
      }
      bot.stopped = stopped;
      bot.text = cleanUserText(bot.text);
      if (error == null && !stopped) {
        final sid = _bus.sessionId;
        if (bot.compact.succeeded && sid != null) {
          // Forget the old snapshot only after a full summary, then use any newer report.
          _contexts.remove(sid);
          if (bot.percent != null) {
            _contexts.putIfAbsent(sid, ContextUsage.new).report(bot.percent!);
          }
        } else if (bot.manualCompact && bot.text.isEmpty) {
          bot.text = bot.compact.cancelled ? '上下文压缩未完成' : '暂未收到压缩结果，请核对上下文用量。';
        }
      }
      if (error != null) {
        bot.failed = true;
        final message = _pretty(error);
        bot.text = bot.text.isEmpty ? '请求失败：$message' : '${bot.text}\n\n_(回复中断：$message)_';
      } else if (stopped && bot.text.isEmpty) {
        bot.text = '_已停止_';
      }
      if (bot.ms == 0 && bot.t0 != null) {
        bot.ms = DateTime.now().difference(bot.t0!).inMilliseconds.clamp(1, 1 << 31);
      }
      if (bot.credits != null && bot.credits! > 0) _logUsage(bot.credits!);
      _busy = false;
      _stopping = false;
      _active = null;
    });
    final succeeded = error == null && !stopped;
    if (succeeded && !bot.isSummary && learn != null) learn();
    if (succeeded && bot.compact.succeeded && _memEnabled && _ownerId != null) {
      final sid = _bus.sessionId;
      if (sid != null && sid.isNotEmpty) {
        // 收到完整摘要后才恢复可注入额度。
        // 光点压缩按钮不算。
        MemApi.compacted(sid, owner: _ownerId).then((_) {
          if (!mounted || sid != _bus.sessionId) return;
          setState(_mem.inputChanged);
          _scheduleMemPreview();
        }).catchError((_) {});
      }
    }
    // 第二阶段「成功证据」规则素材：只在下一句用户消息时用一次，用完即弃
    _lastTurnInfo = null;
    if (succeeded && learn != null && !bot.isCmd && !bot.failed && bot.tools.isNotEmpty && _activeUserText.isNotEmpty) {
      final steps = <String>[];
      for (final t in bot.tools) {
        final n = t.name.trim();
        if (n.isNotEmpty) steps.add(n);
      }
      if (steps.isNotEmpty) {
        _lastTurnInfo = {
          'hadTools': true,
          'toolsOk': bot.tools.every((t) => t.done && !t.failed && !t.stopped),
          'goal': _activeUserText.length > 200 ? _activeUserText.substring(0, 200) : _activeUserText,
          'steps': steps.length > 8 ? steps.sublist(0, 8) : steps,
        };
      }
    }
    _toBottom();
    if (_pendingReconnect) _afterSkillsChange();
  }

  /// 两类授权都按顺序询问。权限模式由引擎执行，客户端不替用户作长期授权。
  void _queuePermission(String key, Future<void> Function(Msg) ask) {
    final turn = _active;
    if (turn == null || _stopping || !_permissionIds.add(key)) return;
    _permissionQueue = _permissionQueue.then((_) async {
      if (!mounted || _active != turn || _stopping) return;
      try {
        await ask(turn);
      } catch (e) {
        if (!mounted || _active != turn) return;
        _permissionIds.remove(key);
        ScaffoldMessenger.of(context).showSnackBar(SnackBar(
          content: Text('授权回复失败：${_pretty(e)}'),
          action: SnackBarAction(label: '重试', onPressed: () {
            if (_active == turn) _queuePermission(key, ask);
          }),
        ));
      }
    });
  }

  Future<T?> _showPermissionRoute<T>(ModalRoute<T> route) async {
    _permissionRoute = route;
    try {
      return await Navigator.of(context).push(route);
    } finally {
      if (_permissionRoute == route) _permissionRoute = null;
    }
  }

  Future<String?> _choosePermission(
      String title, Object? details, List<PermissionChoice> choices) async {
    if (choices.isEmpty) return null;
    return _showPermissionRoute(ModalBottomSheetRoute<String>(
      backgroundColor: Wb.c0,
      isScrollControlled: true,
      useSafeArea: true,
      barrierLabel: MaterialLocalizations.of(context).modalBarrierDismissLabel,
      builder: (_) => ToolPermissionSheet(title: title, details: details, choices: choices),
    ));
  }

  void _requestPermission(WbEvent event) {
    final id = event.json['id'];
    final params = event.json['params'];
    if (id == null || params is! Map) return;
    final call = params['toolCall'];
    final title = call is Map ? call['title'] ?? call['kind'] : null;
    final input = call is Map ? call['rawInput'] ?? call['locations'] : null;
    final choices = PermissionChoice.fromAcp(params['options']);
    _queuePermission('acp:$id', (turn) async {
      final selected = await _choosePermission(
          (title ?? '工具请求执行操作').toString(), input, choices);
      if (!mounted || _active != turn || _stopping) return;
      await _bus.reply(id, {
        'outcome': selected == null
            ? {'outcome': 'cancelled'}
            : {'outcome': 'selected', 'optionId': selected},
      });
    });
  }

  void _onEvent(WbEvent e) {
    if (!mounted) return;

    if (e.isTurnResult) {
      final result = e.json['result'];
      final reason = result is Map ? result['stopReason'] : null;
      final rejected = reason == 'refusal';
      final err = e.json.containsKey('error') ? e.errorMessage : switch (reason) {
        'refusal' => '引擎未接受本次请求',
        'max_tokens' => '回复已达到长度上限',
        'max_turn_requests' => '已达到本轮请求上限',
        _ => null,
      };
      _finishTurn(error: err, stopped: reason == 'cancelled' || reason == 'canceled',
          unsent: rejected && result is Map && result.containsKey('sensitiveInputDecision'));
      return;
    }
    if (e.isTransportError) {
      _finishTurn(error: e.errorMessage, unsent: e.json['wbUnsent'] == true);
      return;
    }

    if (e.isPermissionRequest) {
      _requestPermission(e);
      return;
    }

    final u = e.update;
    if (u == null) return;

    final t = u['sessionUpdate'];

    // ★ 这两类是引擎主动推的状态，跟"当前有没有在跑的一轮"无关。
    //   放在下面的 _active 检查之前，否则空闲时收到的推送会被直接丢掉，
    //   命令清单永远是空的、配置项也同步不回来。
    if (t == 'available_commands_update') {
      final list = (u['availableCommands'] as List?) ?? const [];
      final cmds =
          list.whereType<Map>().map((e) => Map<String, dynamic>.from(e)).toList();
      setState(() => _commands = cmds);
      return;
    }
    if (t == 'config_option_update') {
      final co = u['configOptions'];
      if (co is List) {
        final list =
            co.whereType<Map>().map((e) => Map<String, dynamic>.from(e)).toList();
        if (list.isNotEmpty) {
          setState(() {
            _configOptions = list;
            for (final o in list) {
              _cfgValues[o['id'] ?? ''] = o['currentValue'];
            }
          });
        }
      }
      return;
    }

    final bot = _active;
    if (t == 'usage_update') {
      final sid = _bus.sessionId;
      if (sid == null || (e.sessionId.isNotEmpty && e.sessionId != sid)) return;
      final percent = contextPercent(u);
      final credits = bot == null ? null : pickCredits(u['_meta']);
      if (percent == null && credits == null) return;
      setState(() {
        if (percent != null) {
          _contexts.putIfAbsent(sid, ContextUsage.new).report(percent);
          bot?.percent = percent;
        }
        if (bot != null && credits != null) {
          _sessionCredits += credits - (bot.credits ?? 0);
          bot.credits = credits;
        }
      });
      return;
    }
    if (bot == null) return; // 没有进行中的一轮，历史事件丢弃

    // ★ 权限请求：引擎用 interruption_request 通知（不是 ACP 的 session/request_permission）。
    //   不接住它，工具就不会执行、那一轮也不会结束。
    if (t == 'interruption_request') {
      // 同一条通道两种用途：AskUserQuestion 要人回答，其余是要授权
      final toolName = (u['toolName'] ?? '').toString();
      if (toolName == 'AskUserQuestion') {
        _askInterruption(u, e.sessionId);
      } else {
        _askPermission(u, e.sessionId);
      }
      return;
    }

    // 引擎要人回答问题：藏在 session_info_update 的 _meta 里，不回就超时
    if (t == 'session_info_update') {
      final meta = u['_meta'];
      bot.compact.onInfo(meta);
      final ir = meta is Map ? meta['codebuddy.ai/interruptionRequest'] : null;
      if (ir is Map && (ir['toolName'] ?? '') == 'AskUserQuestion') {
        _askInterruption(Map<String, dynamic>.from(ir), e.sessionId);
      } else if (ir is Map) {
        _askPermission(Map<String, dynamic>.from(ir), e.sessionId);
      }
      return;
    }

    if (t == 'agent_message_chunk') {
      final txt = chunkText(u['content']);
      final wasConfirmed = bot.compact.confirmed;
      if (bot.compact.consume(u, txt, manual: bot.manualCompact)) {
        if (!wasConfirmed && bot.compact.confirmed) bot.percent = null;
        return;
      }
      if (txt.isNotEmpty) setState(() => bot.text += txt);
    } else if (t == 'agent_thought_chunk') {
      final txt = chunkText(u['content']);
      if (txt.isNotEmpty) setState(() => bot.thoughts += txt);
    } else if (t == 'tool_call') {
      final id = (u['toolCallId'] ?? '').toString();
      // 记住最近一次工具调用：授权回包里的 toolCallId 要能对上引擎那边的中断项
      if (id.isNotEmpty) _lastToolCallId = id;
      setState(() => bot.addTool(u));
    } else if (t == 'tool_call_update') {
      final id = (u['toolCallId'] ?? '').toString();
      if (id.isEmpty) return;
      setState(() {
        for (final tool in bot.tools) {
          if (tool.id == id) tool.update(u);
        }
      });
    }
    _toBottom();
  }

  /// AskUserQuestion：按题号收集答案，再用 _codebuddy.ai/resolveInterruption 塞回去。
  ///
  /// ★ 答案的 key 必须是**题目 id**（没有 id 时用题目下标）。
  ///   引擎那边做的是 `answers[题目id] = 答案` 的映射，key 写成 "q_0" 这种它认不出来，
  ///   结果就是"答完了、对话却不往下走"。
  ///   多个选项可以给数组，引擎会 join 成字符串。
  void _askInterruption(Map<String, dynamic> ir, String sessionId) {
    final input = ir['toolInput'];
    final qs = (input is Map ? input['questions'] : null) as List? ?? const [];
    if (qs.isEmpty) return;
    final interruptionId = (ir['interruptionId'] ?? '').toString();
    final toolId = (ir['toolCallId'] ??
        (interruptionId.isNotEmpty ? interruptionId : _lastToolCallId)).toString();
    _queuePermission('interrupt:$toolId:$interruptionId', (turn) async {
      final answers = await _chooseAnswer(qs);
      if (!mounted || _active != turn || _stopping) return;
      await _resolveInterruption(
        sessionId: sessionId,
        toolCallId: toolId,
        interruptionId: interruptionId,
        decision: answers == null ? 'deny' : 'allow',
        answers: answers,
        allowRetry: true,
      );
    });
  }

  Future<Map<String, dynamic>?> _chooseAnswer(List qs) {
    // 题号 -> 选项下标
    final picked = <String, int>{};
    final answers = <String, dynamic>{};

    String keyOf(int i) {
      final q = qs[i] as Map;
      final id = q['id'];
      return id == null ? '$i' : id.toString();
    }

    void collect(StateSetter setLocal) {
      answers
        ..clear()
        ..addAll(picked.map((k, v) => MapEntry(k, v)));
      for (var i = 0; i < qs.length; i++) {
        final q = qs[i] as Map;
        final key = keyOf(i);
        final opts = (q['options'] as List?) ?? const [];
        if (opts.isEmpty) {
          answers[key] = (q['value'] ?? q['answer'] ?? '').toString();
          continue;
        }
        final sel = picked[key];
        if (sel == null) continue;
        final o = opts[sel];
        final v = (o is Map ? (o['value'] ?? o['label'] ?? o['id']) : o).toString();
        // 多选的选项本身可能是数组，直接给数组引擎会 join
        answers[key] = v;
      }
    }

    return _showPermissionRoute(DialogRoute<Map<String, dynamic>>(
      context: context,
      barrierDismissible: false,
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, setLocal) => AlertDialog(
          backgroundColor: Wb.surface,
          title: Text('需要你回答',
              style: TextStyle(color: Wb.text, fontSize: 14)),
          content: SizedBox(
            width: double.maxFinite,
            child: SingleChildScrollView(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                mainAxisSize: MainAxisSize.min,
                children: [
                  for (var i = 0; i < qs.length; i++) ...[
                    Text(
                      ((qs[i] as Map)['question'] ??
                              (qs[i] as Map)['header'] ??
                              '问题 ${i + 1}')
                          .toString(),
                      style: TextStyle(color: Wb.text, fontSize: 13, height: 1.5),
                    ),
                    const SizedBox(height: 6),
                    Wrap(
                      spacing: 8,
                      runSpacing: 6,
                      children: [
                        for (var oi = 0;
                            oi < (((qs[i] as Map)['options'] as List?) ?? const []).length;
                            oi++)
                          Builder(builder: (bc) {
                            final opts = ((qs[i] as Map)['options'] as List?) ?? const [];
                            final o = opts[oi];
                            final label = (o is Map ? (o['label'] ?? o['value'] ?? o['id']) : o)
                                .toString();
                            final key = keyOf(i);
                            return ChoiceChip(
                              label: Text(label,
                                  style: const TextStyle(fontSize: 12)),
                              selected: picked[key] == oi,
                              onSelected: (_) => setLocal(() {
                                picked[key] = oi;
                                collect(setLocal);
                              }),
                            );
                          }),
                      ],
                    ),
                    const SizedBox(height: 14),
                  ],
                ],
              ),
            ),
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(ctx),
              child: Text('跳过'),
            ),
            FilledButton(
              onPressed: () {
                collect(setLocal);
                Navigator.pop(ctx, answers);
              },
              child: Text('提交'),
            ),
          ],
        ),
      ),
    ));
  }

  /// 回包给引擎：引擎只认 _codebuddy.ai/resolveInterruption，
  /// 且 sessionId / toolCallId / decision 三个字段缺一不可，缺了会抛
  /// "Invalid resolveInterruption params"，那一轮就再也不会继续。
  Future<void> _resolveInterruption({
    required String sessionId,
    required String toolCallId,
    required String interruptionId,
    required String decision,
    Map<String, dynamic>? answers,
    bool allowRetry = false,
  }) async {
    if (toolCallId.isEmpty) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
            const SnackBar(content: Text('授权回包缺少 toolCallId，引擎那边会一直等')));
      }
      return;
    }
    final params = <String, dynamic>{
      'sessionId': sessionId,
      'toolCallId': toolCallId,
      'interruptionId': interruptionId,
      'decision': decision,
    };
    if (answers != null && answers.isNotEmpty) params['answers'] = answers;
    try {
      await _bus.callAcp('_codebuddy.ai/resolveInterruption', params);
    } catch (e) {
      if (allowRetry) rethrow;
      if (mounted) {
        ScaffoldMessenger.of(context)
            .showSnackBar(SnackBar(content: Text('授权回包失败：$e')));
      }
    }
  }

  void _askPermission(Map<String, dynamic> u, String sessionId) {
    final interruptionId = (u['interruptionId'] ?? '').toString();
    final toolName = (u['toolName'] ?? '').toString();
    final reason = (u['reason'] ?? '请求执行操作').toString();
    final toolCallId = (u['toolCallId'] ??
        (interruptionId.isNotEmpty ? interruptionId : _lastToolCallId)).toString();
    final raw = (u['options'] as List?) ?? const [];
    final opts = raw.isEmpty ? const ['allow', 'deny'] : raw.whereType<String>();
    final choices = [for (final id in opts) PermissionChoice(id, id)];
    _queuePermission('interrupt:$toolCallId:$interruptionId', (turn) async {
      final selected = await _choosePermission(
          toolName.isEmpty ? reason : '$toolName · $reason', u['toolInput'], choices);
      if (!mounted || _active != turn || _stopping) return;
      await _resolveInterruption(
        sessionId: sessionId,
        toolCallId: toolCallId,
        interruptionId: interruptionId,
        decision: selected ?? 'deny',
        allowRetry: true,
      );
    });
  }

  void _onScroll() {
    if (_autoScrolling || !_scroll.hasClients) return;
    final stick = _scroll.position.extentAfter < 80;
    if (stick != _stickBottom) setState(() => _stickBottom = stick);
  }

  void _toBottom({bool force = false}) {
    if (force && !_stickBottom) setState(() => _stickBottom = true);
    if (!_stickBottom) return;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || !_scroll.hasClients || !_stickBottom) return;
      final pos = _scroll.position;
      if (pos.extentAfter <= 0) return;
      _autoScrolling = true;
      try {
        _scroll.jumpTo(pos.maxScrollExtent);
      } finally {
        _autoScrolling = false;
      }
    });
  }

  Widget _chatWithJump() {
    return Stack(
      fit: StackFit.expand,
      children: [
        _chatView(),
        if (!_stickBottom && _msgs.isNotEmpty)
          Positioned(
            bottom: 10,
            left: 0, right: 0,
            child: Center(
              child: FilledButton.tonalIcon(
                onPressed: () => _toBottom(force: true),
                icon: const Icon(Icons.arrow_downward, size: 16),
                label: const Text('回到最新'),
              ),
            ),
          ),
      ],
    );
  }

  @override
  Widget build(BuildContext context) {
    final usage = _contexts[_bus.sessionId];
    final canAct = _ready && !_busy && !_stopping && !_uploading;
    return Scaffold(
      drawer: _drawer(),
      body: SafeArea(
        child: Column(
          children: [
            _topBar(),
            if (_busy) _runIsland(),
            if (_switching) const LinearProgressIndicator(minHeight: 2),
            if (usage != null && usage.visible && !_switching && !_starting &&
                !_needLogin && _err == null && !_sessionDeleted)
              ContextNotice(
                percent: usage.percent,
                onDismiss: () => setState(usage.dismiss),
                onCompact: canAct && !_scopeConflict ? _compactContext : null,
                onNew: canAct ? () => _openSession() : null,
              ),
            Expanded(
              child: _needLogin
                  ? _loginView()
                  : _starting
                  ? Center(
                      child: Column(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          SizedBox(
                              width: 18,
                              height: 18,
                              child: CircularProgressIndicator(strokeWidth: 2)),
                          SizedBox(height: 12),
                          Text(_startupText,
                              style: TextStyle(color: Wb.dim, fontSize: 12.5)),
                        ],
                      ),
                    )
                  : _err != null
                  ? _errorView()
                  : _trajectory
                      ? _trajectoryView()
                      : _chatWithJump(),
            ),
            if (_sessionDeleted && !_switching)
              TextButton(onPressed: _openSession, child: const Text('原会话已删除，点此新建对话'))
            else if (!_starting && !_needLogin && _err == null)
              _composer(),
          ],
        ),
      ),
    );
  }

  Future<void> _showSessions() async {
    final rest = _rest;
    if (rest == null || !_canChangeSession()) return;
    await wbSheet(context, '会话', SessionsPanel(
      rest: rest,
      currentId: _bus.sessionId,
      onPick: _openSession,
      onDeleted: _onSessionDeleted,
    ));
  }

  Future<void> _showCommands() async {
    if (!_canChangeSession()) return;
    await wbSheet(context, '可用命令与技能', CommandsPanel(
      commands: _commands,
      onRun: (name) {
        Navigator.pop(context);
        _runCommand(name);
      },
    ));
  }

  Widget _drawer() {
    Widget item(IconData ic, String label, VoidCallback tap) => ListTile(
          leading: Icon(ic, size: 18, color: Wb.dim),
          title: Text(label, style: TextStyle(color: Wb.text, fontSize: 13.5)),
          onTap: tap,
        );
    final rest = _rest;
    return Drawer(
      backgroundColor: Wb.c0,
      child: SafeArea(
        child: ListView(
          children: [
            Padding(
              padding: EdgeInsets.fromLTRB(16, 18, 16, 10),
              child: Text('WorkBuddy',
                  style: TextStyle(
                      color: Wb.text, fontSize: 15, fontWeight: FontWeight.w600)),
            ),
            item(Icons.forum_outlined, '会话', () {
              Navigator.pop(context);
              _showSessions();
            }),
            item(Icons.bolt_outlined, '技能', () async {
              Navigator.pop(context);
              if (rest == null || !_canChangeSession()) return;
              var changed = false;
              var closed = false;
              await wbSheet(context, '技能', SkillsPanel(rest: rest, onChanged: () {
                changed = true;
                if (closed) _afterSkillsChange();
              }));
              closed = true;
              if (changed) _afterSkillsChange();
            }),
            item(Icons.memory_outlined, '记忆', () async {
              Navigator.pop(context);
              await _openMemoryCenter();
            }),
            item(Icons.usb, '无线调试', () async {
              Navigator.pop(context);
              if (rest == null) return;
              await wbSheet(context, '无线调试', AdbPanel(rest: rest));
            }),
            item(Icons.extension_outlined, '连接器', () async {
              Navigator.pop(context);
              if (rest == null || !_canChangeSession()) return;
              await wbSheet(
                  context,
                  '连接器 · 飞书',
                  ConnectorPanel(
                    rest: rest,
                    // ★ 引擎重启后重新接上 ACP 连接。
                    //   引擎进程重启 = ACP 连接断开，必须重连；
                    //   但**不新建会话** —— 对话记录留着，主人能接着聊。
                    onEngineRestarted: () async {
                      await _boot(reconnect: true);
                      if (!_ready) throw StateError('会话还未重新连接');
                    },
                  ));
            }),
            item(Icons.smartphone, '虚拟屏', () async {
              Navigator.pop(context);
              if (rest == null) return;
              await wbSheet(context, '虚拟屏', VscreenPanel(rest: rest));
            }),
            item(Icons.terminal_outlined, '可用命令', () {
              Navigator.pop(context);
              _showCommands();
            }),
            item(Icons.compress, '压缩上下文', () async {
              Navigator.pop(context);
              await _compactContext();
            }),
            item(Icons.donut_small_outlined, '用量统计', () async {
              Navigator.pop(context);
              await wbSheet(context, '积分用量', UsagePanel(usage: _usage));
            }),
            item(Icons.palette_outlined, '外观', () async {
              Navigator.pop(context);
              await wbSheet(context, '外观', const AppearancePanel());
            }),
            item(Icons.tune, '运行环境', () async {
              Navigator.pop(context);
              await wbSheet(
                  context,
                  '运行环境',
                  EnvPanel(
                    env: _env,
                    rest: _rest,
                    onRestart: _restartEngine,
                    onEnv: (m) {
                      if (mounted) setState(() => _env = m);
                    },
                  ));
            }),
            const Divider(height: 18),
            item(Icons.add_comment_outlined, '新建对话', () {
              Navigator.pop(context);
              _openSession();
            }),
            item(Icons.refresh, '重连引擎', () {
              Navigator.pop(context);
              _retry();
            }),
          ],
        ),
      ),
    );
  }

  /// 输入框上方那一条：左边当前模型（点开可切），右边本次会话消耗
  Widget _statusRow() => LayoutBuilder(
    builder: (_, constraints) => _statusContent(constraints.maxWidth),
  );

  Widget _statusContent(double width) {
    final rate = _models.isEmpty
        ? ''
        : _models
            .where((m) => (m['modelId'] ?? '').toString() == _modelId)
            .map(_modelRate)
            .firstWhere((e) => e.isNotEmpty, orElse: () => '');
    return Padding(
      padding: const EdgeInsets.only(bottom: 8),
      child: Row(
        children: [
          Flexible(
            child: GestureDetector(
              onTap: _ready ? _openModelSheet : null,
              child: Container(
                padding: const EdgeInsets.fromLTRB(8, 4, 6, 4),
                decoration: BoxDecoration(
                  color: Wb.accentSoft,
                  borderRadius: BorderRadius.circular(7),
                ),
                child: Row(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    if (width >= 340) ...[
                      Icon(Icons.auto_awesome, size: 12, color: Wb.accent),
                      const SizedBox(width: 5),
                    ],
                    Flexible(
                      child: Text(_modelName,
                          maxLines: 1, overflow: TextOverflow.ellipsis,
                          style: TextStyle(color: Wb.accent, fontSize: 11.5, fontWeight: FontWeight.w500)),
                    ),
                    if (rate.isNotEmpty)
                      ConstrainedBox(
                        constraints: BoxConstraints(maxWidth: width * .13),
                        child: FittedBox(fit: BoxFit.scaleDown, child: Text(' $rate',
                            maxLines: 1, style: TextStyle(color: Wb.accent, fontSize: 11.5))),
                      ),
                    Icon(Icons.expand_more, size: 13, color: Wb.accent),
                  ],
                ),
              ),
            ),
          ),
          const SizedBox(width: 6),
          ConstrainedBox(constraints: BoxConstraints(maxWidth: width * .30),
              child: _modeChip()),
          if (_sessionCredits > 0)
            Padding(
              padding: const EdgeInsets.only(left: 6),
              child: ConstrainedBox(
                constraints: BoxConstraints(maxWidth: width * .30),
                child: Text('会话累计 ${fmtCredits(_sessionCredits)} 积分', maxLines: 2,
                    overflow: TextOverflow.ellipsis, style: TextStyle(color: Wb.dim, fontSize: 10.5)),
              ),
            ),
        ],
      ),
    );
  }

  /// 当前 agent 操作权限模式（引擎的 mode 配置项）。
  ///
  /// 这是"agent 动手前要不要问你"的开关：每次询问 / 自动接受改文件 / 只读规划 /
  /// 智能判断 / 不再询问 / 全部放行 / 完全控制。点开可以改。
  Widget _modeChip() {
    final raw = (_cfg('mode') ?? 'default').toString();
    final cn = kModeCn[raw] ?? raw;
    // 越宽松的档位越显眼：全部放行 / 完全控制 用警告色
    final loose = raw == 'bypassPermissions' ||
        raw == 'fullAccess' ||
        raw == 'dontAsk';
    final c = loose ? Wb.warn : Wb.dim;
    return GestureDetector(
      onTap: _ready ? _openConfigSheet : null,
      child: Container(
        padding: const EdgeInsets.fromLTRB(6, 4, 6, 4),
        decoration: BoxDecoration(
          color: loose ? Wb.warn.withValues(alpha: 0.14) : Colors.transparent,
          borderRadius: BorderRadius.circular(7),
          border: Border.all(color: c.withValues(alpha: loose ? 0.5 : 0.28)),
        ),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(Icons.shield_outlined, size: 11, color: c),
            const SizedBox(width: 4),
            Flexible(child: Text(cn, maxLines: 1, overflow: TextOverflow.ellipsis,
                style: TextStyle(
                    color: c, fontSize: 10.5, fontWeight: FontWeight.w500))),
          ],
        ),
      ),
    );
  }

  /// 「模型与参数」：权限模式、思考深度、沙箱、并行任务
  Future<void> _openConfigSheet() async {
    await wbSheet(
      context,
      '模型与参数',
      ConfigPanel(
        options: _configOptions,
        values: _cfgValues,
        onSet: (id, v) => _setCfg(id, v),
      ),
    );
  }

  /// 模型选择：列出引擎下发的全部模型（17 个），带倍率与能力标记
  Future<void> _openModelSheet() async {
    if (_models.isEmpty) {
      ScaffoldMessenger.of(context)
          .showSnackBar(const SnackBar(content: Text('还没拿到模型列表，先发一条消息或重连引擎')));
      return;
    }
    final picked = await showModalBottomSheet<String>(
      context: context,
      backgroundColor: Wb.c0,
      isScrollControlled: true,
      shape: const RoundedRectangleBorder(
        borderRadius: BorderRadius.vertical(top: Radius.circular(14)),
      ),
      builder: (ctx) => DraggableScrollableSheet(
        expand: false,
        initialChildSize: 0.62,
        maxChildSize: 0.92,
        builder: (ctx, ctl) => Column(
          children: [
            Padding(
              padding: const EdgeInsets.fromLTRB(16, 14, 16, 8),
              child: Row(
                children: [
                  Text('选择模型',
                      style: TextStyle(
                          color: Wb.text, fontSize: 14, fontWeight: FontWeight.w600)),
                  const Spacer(),
                  Text('${_models.length} 个可用',
                      style: TextStyle(color: Wb.dim, fontSize: 10.5)),
                ],
              ),
            ),
            Divider(height: 1, color: Wb.line),
            Expanded(
              child: ListView.builder(
                controller: ctl,
                itemCount: _models.length,
                itemBuilder: (ctx, i) {
                  final m = _models[i];
                  final id = (m['modelId'] ?? '').toString();
                  final on = id == _modelId;
                  final meta = m['_meta'] is Map ? m['_meta'] as Map : const {};
                  final rate = _modelRate(m);
                  final caps = <String>[
                    if (meta['supportsImages'] == true) '图片',
                    if (meta['supportsReasoning'] == true) '思考',
                    if (meta['maxInputTokens'] is num)
                      '${((meta['maxInputTokens'] as num) / 1000).round()}k',
                  ];
                  return InkWell(
                    onTap: () => Navigator.pop(ctx, id),
                    child: Container(
                      padding: const EdgeInsets.fromLTRB(16, 11, 16, 11),
                      decoration: BoxDecoration(
                        color: on ? Wb.accentSoft : Colors.transparent,
                        border: Border(bottom: BorderSide(color: Wb.line.withValues(alpha: 0.6))),
                      ),
                      child: Row(
                        children: [
                          Expanded(
                            child: Column(
                              crossAxisAlignment: CrossAxisAlignment.start,
                              children: [
                                Row(
                                  children: [
                                    Flexible(child: Text((m['name'] ?? id).toString(),
                                        maxLines: 2, overflow: TextOverflow.ellipsis,
                                        style: TextStyle(
                                            color: Wb.text,
                                            fontSize: 13,
                                            fontWeight: on ? FontWeight.w600 : FontWeight.w400))),
                                    if (rate.isNotEmpty) ...[
                                      const SizedBox(width: 6),
                                      Text(rate,
                                          style: TextStyle(color: Wb.dim, fontSize: 10)),
                                    ],
                                  ],
                                ),
                                if (caps.isNotEmpty)
                                  Padding(
                                    padding: const EdgeInsets.only(top: 3),
                                    child: Text(caps.join(' · '),
                                        style: TextStyle(
                                            color: Wb.dim.withValues(alpha: 0.8), fontSize: 10)),
                                  ),
                              ],
                            ),
                          ),
                          if (on) Icon(Icons.check, size: 17, color: Wb.accent),
                        ],
                      ),
                    ),
                  );
                },
              ),
            ),
          ],
        ),
      ),
    );
    if (picked == null || picked == _modelId) return;
    final old = _modelId;
    setState(() => _modelId = picked); // 先动界面，失败再回滚
    try {
      await _bus.setModel(picked);
      await kvSet('model.id', picked);
    } catch (e) {
      if (!mounted) return;
      setState(() => _modelId = old);
      ScaffoldMessenger.of(context)
          .showSnackBar(SnackBar(content: Text('切换失败：$e')));
    }
  }

  Widget _topBar() {
    return Container(
      height: 46,
      padding: const EdgeInsets.symmetric(horizontal: 12),
      child: Row(
        children: [
          Builder(
            builder: (c) => IconButton(
              onPressed: () => Scaffold.of(c).openDrawer(),
              icon: Icon(Icons.menu, size: 20, color: Wb.dim),
              tooltip: '菜单',
              padding: EdgeInsets.zero,
              constraints: const BoxConstraints.tightFor(width: 34, height: 34),
            ),
          ),
          const SizedBox(width: 2),
          Expanded(
            child: LayoutBuilder(builder: (_, box) {
              if (box.maxWidth < 82) {
                return Align(alignment: Alignment.centerLeft,
                    child: Icon(Icons.auto_awesome, size: 20, color: Wb.accent,
                        semanticLabel: 'WorkBuddy'));
              }
              return FittedBox(
                fit: BoxFit.scaleDown,
                alignment: Alignment.centerLeft,
                child: Row(children: [
                  if (box.maxWidth > 116) ...[
                    Icon(Icons.auto_awesome, size: 16, color: Wb.accent),
                    const SizedBox(width: 6),
                  ],
                  Text('WorkBuddy', style: TextStyle(
                      color: Wb.text, fontSize: 15, fontWeight: FontWeight.w600)),
                ]),
              );
            }),
          ),
          const SizedBox(width: 8),
          _segmented(),
          IconButton(
            onPressed: _ready && !_busy && !_uploading && !_stopping ? _openSession : null,
            icon: const Icon(Icons.add_comment_outlined, size: 20),
            color: Wb.dim,
            tooltip: '新建对话',
          ),
        ],
      ),
    );
  }

  Widget _segmented() {
    Widget item(String label, bool on, VoidCallback tap) => GestureDetector(
          onTap: tap,
          child: Container(
            padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
            decoration: BoxDecoration(
              color: on ? Wb.surfaceHi : Colors.transparent,
              borderRadius: BorderRadius.circular(7),
            ),
            child: Text(label,
                style: TextStyle(
                    color: on ? Wb.text : Wb.dim,
                    fontSize: 12,
                    fontWeight: on ? FontWeight.w600 : FontWeight.w400)),
          ),
        );
    return Container(
      padding: const EdgeInsets.all(2),
      decoration: BoxDecoration(
        color: Wb.surface,
        borderRadius: BorderRadius.circular(9),
        border: Border.all(color: Wb.line),
      ),
      child: Row(children: [
        item('对话', !_trajectory, () {
          setState(() => _trajectory = false);
          _toBottom();
        }),
        item('轨迹', _trajectory, () => setState(() => _trajectory = true)),
      ]),
    );
  }

  /// 运行岛：顶部胶囊，跑的时候才出现
  Widget _runIsland() {
    final bot = _msgs.isEmpty ? null : _msgs.last;
    final steps = bot?.tools.length ?? 0;
    return Container(
      margin: const EdgeInsets.fromLTRB(12, 0, 12, 8),
      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 9),
      decoration: BoxDecoration(
        color: Wb.surfaceHi,
        borderRadius: BorderRadius.circular(Wb.r12),
        border: Border.all(color: Wb.accent.withValues(alpha: 0.35)),
      ),
      child: Row(
        children: [
          SizedBox(
            width: 12,
            height: 12,
            child: CircularProgressIndicator(strokeWidth: 1.8, color: Wb.accent),
          ),
          const SizedBox(width: 10),
          Expanded(child: Text(_islandText(steps), maxLines: 1, overflow: TextOverflow.ellipsis,
              style: TextStyle(color: Wb.text, fontSize: 12))),
          GestureDetector(
            onTap: _stopping ? null : _stop,
            child: Container(
              padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
              decoration: BoxDecoration(
                color: Wb.surface,
                borderRadius: BorderRadius.circular(7),
                border: Border.all(color: Wb.line),
              ),
              child: Text('停止',
                  style: TextStyle(color: Wb.dim, fontSize: 12)),
            ),
          ),
        ],
      ),
    );
  }

  String _islandText(int steps) {
    final bot = _msgs.isEmpty ? null : _msgs.last;
    final thinking = (bot?.text ?? '').isEmpty;
    if (_stopping) return '正在停止…';
    if (bot?.manualCompact == true) return '正在压缩上下文…';
    if (steps == 0 || bot!.tools.every((tool) => tool.done)) {
      return thinking ? '思考中…' : '正在输出…';
    }
    return '第 $steps 步 · 正在执行工具';
  }

  static const _siteCN = {
    'internal': '微信登录',
    'external': 'Google / GitHub',
    'selfhosted': '公司统一认证',
    'iOA': 'iOA',
  };
  static const _siteHint = {
    'internal': '国内账号选这个',
    'external': '海外账号',
    'selfhosted': '企业域名',
    'iOA': '仅腾讯内部',
  };

  Widget _loginView() {
    // 站点以引擎返回的 loginMethods 为准；拿不到时才退回内置四个
    final sites = _loginMethods.isNotEmpty
        ? _loginMethods.map((m) => (m['id'] ?? '').toString()).where((e) => e.isNotEmpty).toList()
        : _siteCN.keys.toList();
    // 选中的站点不在引擎列表里（或还没拿到），默认第一个
    final sel = sites.contains(_loginSite) ? _loginSite : (sites.isEmpty ? 'internal' : sites.first);

    Widget line(String k, String v, {Color? c}) => Padding(
          padding: const EdgeInsets.only(top: 4),
          child: Text('$k：$v',
              style: TextStyle(color: c ?? Wb.dim, fontSize: 10.5, height: 1.5)),
        );

    return ListView(
      padding: const EdgeInsets.fromLTRB(20, 48, 20, 20),
      children: [
        Center(child: Icon(Icons.auto_awesome, color: Wb.accent, size: 30)),
        const SizedBox(height: 14),
        Center(
          child: Text('登录 WorkBuddy 账号',
              style: TextStyle(color: Wb.text, fontSize: 16, fontWeight: FontWeight.w600)),
        ),
        const SizedBox(height: 8),
        Center(
          child: Text('选择账号类型，登录完成后将自动返回对话。\n建议在应用内登录，避免切换应用时连接中断。',
              textAlign: TextAlign.center,
              style: TextStyle(color: Wb.dim, fontSize: 11.5, height: 1.6)),
        ),
        const SizedBox(height: 20),
        for (final id in sites)
          Padding(
            padding: const EdgeInsets.only(bottom: 8),
            child: OutlinedButton(
              onPressed: _loginBusy ? null : () => setState(() => _loginSite = id),
              style: OutlinedButton.styleFrom(
                foregroundColor: sel == id ? Wb.text : Wb.dim,
                backgroundColor: sel == id ? Wb.surfaceHi : Wb.surface,
                side: BorderSide(color: sel == id ? Wb.accent : Wb.line),
                padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
                shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(10)),
              ),
              child: Row(
                children: [
                  Expanded(
                    child: Text(_siteCN[id] ?? id,
                        style: const TextStyle(fontSize: 13, fontWeight: FontWeight.w500)),
                  ),
                  Text(_siteHint[id] ?? '', style: TextStyle(color: Wb.dim, fontSize: 10.5)),
                ],
              ),
            ),
          ),
        const SizedBox(height: 8),
        FilledButton(
          onPressed: _loginBusy ? null : () => _startLogin(sel),
          style: FilledButton.styleFrom(
            backgroundColor: Wb.accent,
            padding: const EdgeInsets.symmetric(vertical: 13),
            shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(10)),
          ),
          child: Text(_loginBusy ? '正在打开登录页…' : '在本应用内登录'),
        ),
        const SizedBox(height: 6),
        TextButton(
          onPressed: _loginBusy ? null : () => _startLogin(sel, external: true),
          child: const Text('用系统浏览器打开（不推荐）', style: TextStyle(fontSize: 11.5)),
        ),
        if (_loginTip.isNotEmpty)
          Padding(
            padding: const EdgeInsets.only(top: 12),
            child: Text(_loginTip,
                style: TextStyle(color: Wb.dim, fontSize: 11.5, height: 1.6)),
          ),
        const SizedBox(height: 10),
        // 诊断：出问题时这几行就是全部线索，别藏起来
        Container(
          padding: const EdgeInsets.fromLTRB(12, 10, 12, 10),
          decoration: BoxDecoration(
            color: Wb.surface,
            borderRadius: BorderRadius.circular(8),
            border: Border.all(color: Wb.line),
          ),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text('诊断', style: TextStyle(color: Wb.text, fontSize: 11, fontWeight: FontWeight.w600)),
              line('本次站点', '$sel（${_siteCN[sel] ?? sel}）'),
              if (_loginHost.isNotEmpty) line('登录页域名', _loginHost),
              if (_loginMethods.isNotEmpty)
                line('引擎支持的站点',
                    _loginMethods.map((m) => '${_siteCN[(m['id'] ?? '').toString()] ?? m['id']}').join('、')),
              if (_loginErr.isNotEmpty)
                line('引擎报错', _loginErr, c: Wb.warn),
            ],
          ),
        ),
        const SizedBox(height: 8),
        TextButton(
          onPressed: () {
            _loginTimer?.cancel();
            setState(() {
              _needLogin = false;
              _loginTip = '';
            });
            _boot();
          },
          child: const Text('我已登录，重新连接', style: TextStyle(fontSize: 12)),
        ),
      ],
    );
  }

  bool _loginBusy = false;

  /// 内嵌 WebView 打开登录页。
  ///
  /// 不能丢给系统浏览器：那会把我们的进程推到后台，ColorOS 限后台网络的
  /// 结果是引擎的 token 轮询在 12 秒左右抛 ECONNABORTED，整轮登录判死。
  /// 1.5.x 用 WebView 内跳转，一直是同一个道理。
  Future<void> _startLogin(String site, {bool external = false}) async {
    final rest = _rest;
    if (rest == null || _loginBusy) return;
    _loginTimer?.cancel();
    setState(() {
      _loginSite = site;
      _loginBusy = true;
      _loginTip = '正在取登录链接…';
      _loginErr = '';
    });
    try {
      final d = await rest.accountLogin(site).timeout(const Duration(seconds: 15));
      if (!mounted || !_needLogin) return;
      final url = (d['authUrl'] ?? '').toString();
      if (url.isEmpty) {
        setState(() => _loginTip =
            '引擎没给登录链接：${d['loginError'] ?? 'authUrl 为空'}');
        return;
      }
      try {
        final u = Uri.parse(url);
        _loginHost = u.host;
      } catch (_) {}

      if (external) {
        await _native.invokeMethod('openUrl', {'url': url});
        if (!mounted || !_needLogin) return;
        setState(() => _loginTip = '请在浏览器完成登录，然后回到 WorkBuddy。');
      } else {
        await _native.invokeMethod('openLogin', {'url': url});
        if (!mounted || !_needLogin) return;
        setState(() => _loginTip = '正在检查登录结果…');
        await _checkLoginOnce();
      }
      if (mounted && _needLogin) _pollLogin();
    } catch (e) {
      if (mounted) setState(() => _loginTip = '登录失败：${_pretty(e)}');
    } finally {
      if (mounted) setState(() => _loginBusy = false);
    }
  }

  Future<void> _checkLoginOnce() async {
    final rest = _rest;
    if (rest == null) return;
    try {
      final st = await rest.accountStatus().timeout(const Duration(seconds: 5));
      if (st['authenticated'] == true) {
        _loginTimer?.cancel();
        if (!mounted || !_needLogin) return;
        setState(() {
          _needLogin = false;
          _loginTip = '';
        });
        await _boot();
      }
    } catch (_) {}
  }

  void _pollLogin() {
    _loginTimer?.cancel();
    var n = 0;
    _loginTimer = Timer.periodic(const Duration(seconds: 3), (t) async {
      n++;
      final rest = _rest;
      if (rest == null) return;
      try {
        final st = await rest.accountStatus().timeout(const Duration(seconds: 5));
        if (!t.isActive || !mounted || !_needLogin) return;
        if (mounted) {
          final m = st['loginMethods'];
          setState(() {
            if (m is List) _loginMethods = m.whereType<Map>().map((e) => Map<String, dynamic>.from(e)).toList();
            _loginErr = (st['loginError'] ?? '').toString();
          });
        }
        if (st['authenticated'] == true) {
          t.cancel();
          if (!mounted || !_needLogin) return;
          setState(() {
            _needLogin = false;
            _loginTip = '';
          });
          await _boot();
          return;
        }
        if (mounted && n % 5 == 0) {
          setState(() => _loginTip = '还在等待登录结果'
              '${(st['loginError'] ?? '') != '' ? '：${st['loginError']}' : ''}');
        }
      } catch (_) {}
      if (t.isActive && n >= 100) {
        t.cancel();
        if (mounted && _needLogin) {
          setState(() => _loginTip = '登录等待超时。已完成登录请点下方重新连接，也可以重新登录。');
        }
      }
    });
  }

  Widget _chatView() {
    if (_msgs.isEmpty) {
      return LayoutBuilder(builder: (context, constraints) {
        return ListView(
          controller: _scroll,
          padding: EdgeInsets.fromLTRB(16, constraints.maxHeight * .24, 16, 16),
          children: [
            Icon(Icons.auto_awesome, size: 32, color: Wb.accent),
            const SizedBox(height: 16),
            Text('今天想做什么？', textAlign: TextAlign.center,
                style: TextStyle(color: Wb.text, fontWeight: FontWeight.w600, fontSize: 19)),
            const SizedBox(height: 16),
            Wrap(
              spacing: 10, runSpacing: 6, alignment: WrapAlignment.center,
              children: [
                OutlinedButton.icon(
                  onPressed: _ready && !_uploading ? _showSessions : null,
                  style: OutlinedButton.styleFrom(side: BorderSide(color: Wb.line)),
                  icon: const Icon(Icons.history, size: 17),
                  label: const Text('历史会话', style: TextStyle(fontSize: 13)),
                ),
                OutlinedButton.icon(
                  onPressed: _ready && !_uploading ? _showCommands : null,
                  style: OutlinedButton.styleFrom(side: BorderSide(color: Wb.line)),
                  icon: const Icon(Icons.terminal, size: 17),
                  label: const Text('查看命令', style: TextStyle(fontSize: 13)),
                ),
              ],
            ),
          ],
        );
      });
    }
    return ListView.builder(
      controller: _scroll,
      padding: const EdgeInsets.fromLTRB(12, 4, 12, 12),
      itemCount: _msgs.length,
      itemBuilder: (_, i) => _bubble(_msgs[i]),
    );
  }

  Widget _bubble(Msg m) {
    if (m.role == 'user') {
      final refTokens = m.memoryTokens;
      return Align(
        alignment: Alignment.centerRight,
        child: GestureDetector(
          behavior: HitTestBehavior.opaque,
          onLongPress: () => _rememberFromMessage(m),
          child: Container(
            margin: const EdgeInsets.only(top: 10, left: 40),
            padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 9),
            decoration: BoxDecoration(
              color: Wb.accent.withValues(alpha: 0.16),
              borderRadius: BorderRadius.circular(Wb.r12),
              border: Border.all(color: Wb.accent.withValues(alpha: 0.3)),
            ),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              mainAxisSize: MainAxisSize.min,
              children: [
                for (final name in m.fileNames)
                  Row(mainAxisSize: MainAxisSize.min, children: [
                    Icon(Icons.attach_file, size: 14, color: Wb.dim),
                    const SizedBox(width: 3),
                    Flexible(child: Text(name, maxLines: 2, overflow: TextOverflow.ellipsis,
                        style: TextStyle(color: Wb.dim, fontSize: 12))),
                  ]),
                SelectableText(m.text,
                    style: TextStyle(color: Wb.text, fontSize: 14, height: 1.55)),
                if (m.memoryRefs.isNotEmpty)
                  Padding(
                    padding: const EdgeInsets.only(top: 5),
                    child: InkWell(
                      onTap: () => _showMemRefsOfMessage(m),
                      child: Text(
                        '引用记忆 ${m.memoryRefs.length} 条 · 预计 $refTokens token',
                        style: TextStyle(color: Wb.accent, fontSize: 10.5),
                      ),
                    ),
                  ),
              ],
            ),
          ),
        ),
      );
    }

    if (m.streaming && m.text.isEmpty && m.thoughts.isEmpty && m.tools.isEmpty) {
      return const SizedBox.shrink();
    }
    return Container(
      margin: const EdgeInsets.only(top: 12),
      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
      decoration: BoxDecoration(
        color: Wb.surface,
        borderRadius: BorderRadius.circular(Wb.r12),
        border: Border.all(color: Wb.line),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          if (m.thoughts.isNotEmpty) _thoughtLine(m),
          if (m.tools.isNotEmpty) _toolsLine(m),
          if (m.text.isNotEmpty) _answerLine(m),
          if (m.text.isEmpty && !m.streaming)
            Text(
                m.isSummary
                    ? '（上下文已压缩）'
                    : m.isCmd
                        ? '✓ 命令已执行（引擎本地处理，不会产生回复文本）'
                        : '（没有返回内容）',
                style: TextStyle(
                    color: m.isSummary || m.isCmd ? Wb.ok : Wb.dim, fontSize: 13)),
          if (!m.streaming) _footLine(m),
          if (m.failed && m == _msgs.last && !_busy)
            TextButton.icon(
              onPressed: _ready && !_uploading ? _retry : null,
              icon: const Icon(Icons.refresh, size: 16),
              label: const Text('重连引擎'),
            ),
        ],
      ),
    );
  }

  /// 正文回答：默认展开，长回答可点标题收起。
  ///
  /// 流式生成期间锁定平铺（不加折叠条）—— 否则内容一变长就冒出折叠条，
  /// 高度跳一下，看着像闪烁。阈值 400 字以下也没必要折叠。
  Widget _answerLine(Msg m) {
    final text = m.text;
    final body = _mdBody(m);
    if (m.streaming || text.length < 400) {
      return body;
    }
    return Theme(
      data: Theme.of(context).copyWith(dividerColor: Colors.transparent),
      child: ExpansionTile(
        key: ValueKey('body-${m.t0?.microsecondsSinceEpoch ?? text.hashCode}'),
        initiallyExpanded: m.bodyOpen,
        tilePadding: EdgeInsets.zero,
        childrenPadding: EdgeInsets.zero,
        dense: true,
        title: Text('回答 · ${text.length} 字',
            style: TextStyle(color: Wb.dim, fontSize: 11.5)),
        children: [body],
        onExpansionChanged: (v) => m.bodyOpen = v,
      ),
    );
  }

  /// 正文渲染：markdown → 富文本
  ///
  /// 三种情况刻意保留纯文本：
  ///   1) 流式结束前无法判定的极短内容（<8 字），走富文本没有意义；
  ///   2) 明显不含任何 markdown 语法的短回答 —— 少一层解析、也不会有误判；
  ///   3) 超长文本（>2 万字）—— 每个 chunk 都重解析会拖慢滚动，
  ///      这种长度基本是日志/粘贴内容，纯文本更稳。
  Widget _mdBody(Msg m) {
    final text = m.text;
    final plainStyle = TextStyle(
        color: m.failed ? Wb.err : Wb.text, fontSize: 14, height: 1.62);

    final tooLong = text.length > 20000;
    final worthMd = m.streaming || WbMd.looksLikeMd(text);
    if (tooLong || !worthMd) {
      return SelectableText(text, style: plainStyle);
    }
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: WbMd.blocks(
        text,
        streaming: m.streaming,
        fontSize: 14,
        failed: m.failed,
      ),
    );
  }

  /// 思考内容：折叠时显示一行摘要，点开看完整正文。
  ///
  /// ★ 之前这里只显示"已思考 · N 字"，正文被整段丢掉了 ——
  ///   agent 想什么、怎么决策的，完全看不到。引擎的 agent_thought_chunk
  ///   已经把内容推过来了，必须显示出来。
  Widget _thoughtLine(Msg m) {
    final raw = m.thoughts.trim();
    if (raw.isEmpty) return const SizedBox.shrink();
    final n = raw.length;
    final oneLine = raw.replaceAll(RegExp(r'\s+'), ' ').trim();
    final preview = oneLine.length > 60 ? '${oneLine.substring(0, 60)}…' : oneLine;
    return Theme(
      data: Theme.of(context).copyWith(dividerColor: Colors.transparent),
      child: ExpansionTile(
        // 固定 key：思考内容是流式追加的，重建时不能让展开状态被清掉
        key: ValueKey('thought-${m.t0?.microsecondsSinceEpoch ?? m.text.hashCode}'),
        initiallyExpanded: m.thoughtsOpen,
        tilePadding: EdgeInsets.zero,
        childrenPadding: const EdgeInsets.only(bottom: 6),
        dense: true,
        title: Row(
          children: [
            Icon(Icons.psychology_outlined,
                size: 14, color: Wb.dim.withValues(alpha: 0.9)),
            const SizedBox(width: 6),
            Text('已思考 · $n 字',
                style: TextStyle(
                    color: Wb.dim.withValues(alpha: 0.95),
                    fontSize: 11.5,
                    fontWeight: FontWeight.w500)),
          ],
        ),
        // 折叠时给一句摘要，不用展开也知道 agent 在想什么
        subtitle: Text(preview,
            maxLines: 2,
            overflow: TextOverflow.ellipsis,
            style: TextStyle(
                color: Wb.dim.withValues(alpha: 0.75), fontSize: 11, height: 1.45)),
        children: [
          Container(
            width: double.infinity,
            padding: const EdgeInsets.fromLTRB(10, 8, 8, 8),
            decoration: BoxDecoration(
              color: Wb.surface.withValues(alpha: 0.6),
              borderRadius: BorderRadius.circular(Wb.r8),
              border: Border(left: BorderSide(color: Wb.accent.withValues(alpha: 0.5), width: 2)),
            ),
            child: SelectableText(
              raw,
              style: TextStyle(
                  color: Wb.text.withValues(alpha: 0.82),
                  fontSize: 12.5,
                  height: 1.6),
            ),
          ),
        ],
        onExpansionChanged: (v) => m.thoughtsOpen = v,
      ),
    );
  }

  /// 工具折叠成一行：默认不铺开，点一下才展开
  Widget _toolsLine(Msg m) {
    final failed = m.tools.where((t) => t.failed).length;
    final pending = m.tools.where((t) => !t.done).length;
    final stopped = m.tools.any((t) => t.stopped) || (pending > 0 && m.stopped);
    final running = pending > 0 && m.streaming;
    final complete = !stopped && pending == 0 && failed == 0;
    final status = running ? '执行中 · 剩余 $pending 步'
        : stopped ? '已停止' : pending > 0 ? '未完成' : complete ? '已完成' : '';
    final label = [
      if (status.isNotEmpty) status,
      '${m.tools.length} 次工具调用',
      if (failed > 0) '$failed 个失败',
    ].join(' · ');
    return Theme(
      data: Theme.of(context).copyWith(dividerColor: Colors.transparent),
      child: ExpansionTile(
        tilePadding: EdgeInsets.zero,
        childrenPadding: const EdgeInsets.only(bottom: 6),
        dense: true,
        leading: Icon(
          complete ? Icons.check_circle_outline : running ? Icons.pending_outlined
              : stopped ? Icons.stop_circle_outlined : Icons.error_outline,
          size: 15,
          color: complete ? Wb.ok : running ? Wb.accent : failed > 0 ? Wb.err : Wb.dim,
        ),
        title: Text(label,
            style: TextStyle(color: Wb.dim, fontSize: 12, height: 1.3)),
        children: [
          for (final t in m.tools)
            Padding(
              padding: const EdgeInsets.only(left: 22, bottom: 4),
              child: Row(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Icon(
                    t.stopped || (!t.done && m.stopped) ? Icons.stop_circle_outlined
                        : t.failed ? Icons.close : (t.done ? Icons.check : Icons.more_horiz),
                    size: 12,
                    color: t.color,
                  ),
                  const SizedBox(width: 6),
                  Expanded(
                    child: Text('${t.state(m)} · ${t.name}',
                        maxLines: 2,
                        overflow: TextOverflow.ellipsis,
                        style: TextStyle(
                            color: Wb.dim, fontSize: 11.5, height: 1.4)),
                  ),
                ],
              ),
            ),
        ],
      ),
    );
  }

  Widget _footLine(Msg m) {
    if (m.ms <= 0 && !m.stopped) return const SizedBox.shrink();
    final s = m.ms / 1000;
    final cost = s < 10 ? s.toStringAsFixed(1) : s.round().toString();
    return Padding(
      padding: const EdgeInsets.only(top: 8),
      child: Text(
          [
            if (m.stopped && m.text != '_已停止_') '已停止',
            if (m.ms > 0) '$cost 秒',
            if (!m.replayed) '${m.tools.length} 步',
            if (m.credits != null) '本轮 ${fmtCredits(m.credits!)} 积分',
            if (m.percent != null) '上下文 ${m.percent}%',
          ].join(' · '),
          style: TextStyle(color: Wb.dim.withValues(alpha: 0.75), fontSize: 11)),
    );
  }

  /// 轨迹视图：把这一轮的步骤按顺序摊开，不做折叠
  Widget _trajectoryView() {
    final rows = <Widget>[];
    for (final m in _msgs) {
      if (m.role == 'user') {
        rows.add(Padding(
          padding: const EdgeInsets.only(top: 10, bottom: 6),
          child: Text('▸ ${m.text}',
              maxLines: 2,
              overflow: TextOverflow.ellipsis,
              style: TextStyle(color: Wb.dim, fontSize: 12)),
        ));
        continue;
      }
      if (m.thoughts.isNotEmpty) {
        rows.add(_step('思考', '${m.thoughts.length} 字', Wb.dim));
      }
      for (var i = 0; i < m.tools.length; i++) {
        final t = m.tools[i];
        rows.add(_step('第 ${i + 1} 步', '${t.state(m)} · ${t.name}', t.color));
      }
      if (m.text.isNotEmpty || m.isSummary) {
        final state = m.stopped ? '已停止' : m.streaming ? '输出中' : m.failed ? '已中断' : '已完成';
        final label = m.isSummary ? '上下文已压缩' : m.text == '_已停止_' ? '已停止' : '${m.text.length} 字 · $state';
        rows.add(_step('回复', label, m.failed ? Wb.err : m.stopped ? Wb.dim : Wb.accent));
      }
    }
    if (rows.isEmpty) {
      return Center(
          child: Text('还没有步骤', style: TextStyle(color: Wb.dim, fontSize: 13)));
    }
    return ListView(
      padding: const EdgeInsets.fromLTRB(14, 6, 14, 12),
      children: rows,
    );
  }

  Widget _step(String tag, String body, Color color) {
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 5),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          SizedBox(
            width: 58,
            child: Text(tag,
                style: TextStyle(color: color, fontSize: 11.5, height: 1.5)),
          ),
          Expanded(
            child: Text(body,
                maxLines: 3,
                overflow: TextOverflow.ellipsis,
                style: TextStyle(color: Wb.text, fontSize: 12, height: 1.5)),
          ),
        ],
      ),
    );
  }

  Widget _errorView() {
    return Center(
      child: SingleChildScrollView(
        padding: const EdgeInsets.all(24),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(Icons.cloud_off, color: Wb.warn, size: 30),
            const SizedBox(height: 12),
            Text('连不上引擎\n$_err',
                textAlign: TextAlign.center,
                style: TextStyle(color: Wb.dim, fontSize: 12.5, height: 1.6)),
            const SizedBox(height: 16),
            OutlinedButton(onPressed: _retry, child: const Text('重试')),
            if (_rest != null && _bus.sessionId != null)
              TextButton(onPressed: _switching ? null : _openSession,
                  child: const Text('另开新对话')),
          ],
        ),
      ),
    );
  }

  Widget _composer() {
    return Container(
      padding: const EdgeInsets.fromLTRB(8, 8, 8, 8),
      decoration: BoxDecoration(
        color: Wb.c0,
        border: Border(top: BorderSide(color: Wb.line)),
      ),
      child: Column(
        mainAxisSize: MainAxisSize.min,
        children: [
          _statusRow(),
          if (_memEnabled && !_mem.skipTurn && _mem.selection != null && _mem.selection!.items.isNotEmpty)
            MemoryRefBar(
              count: _mem.selection!.items.length,
              tokens: _mem.selection!.totalTokens,
              onOpen: _openMemPreviewSheet,
            ),
            if (_memEnabled && !_mem.skipTurn && _mem.selection?.items.isEmpty == true &&
                _input.text.trim().isNotEmpty && !_input.text.trim().startsWith('/'))
              Align(
                alignment: Alignment.centerLeft,
                child: TextButton.icon(
                  onPressed: () => setState(_mem.skipThisTurn),
                  icon: Icon(Icons.psychology_outlined, size: 14, color: Wb.dim),
                  label: Text('未引用记忆 · 点此跳过学习', style: TextStyle(color: Wb.dim, fontSize: 11)),
                ),
              ),
            if (_memEnabled && _mem.skipTurn && _input.text.trim().isNotEmpty)
            Align(
              alignment: Alignment.centerLeft,
              child: TextButton.icon(
                onPressed: () {
                  setState(() => _mem.allowThisTurn());
                  _scheduleMemPreview();
                },
                icon: Icon(Icons.psychology_outlined, size: 14, color: Wb.dim),
                label: Text('本轮不追加、不学习 · 点此恢复', style: TextStyle(color: Wb.dim, fontSize: 11)),
              ),
            ),
          if (_failedDrafts.containsKey(_bus.sessionId))
            TextButton.icon(
              onPressed: _ready && !_uploading ? _swapFailedDraft : null,
              icon: const Icon(Icons.swap_horiz, size: 17),
              label: const Text('还有一份草稿，点此切换'),
            ),
          if (_attach.isNotEmpty)
            SingleChildScrollView(
              scrollDirection: Axis.horizontal,
              child: Row(
                children: [
                  for (final a in _attach)
                    Padding(
                      padding: const EdgeInsets.only(right: 6),
                      child: Chip(
                        label: ConstrainedBox(
                          constraints: BoxConstraints(maxWidth: MediaQuery.sizeOf(context).width * .6),
                          child: Text(a.name, overflow: TextOverflow.ellipsis, maxLines: 1,
                              style: TextStyle(color: Wb.text, fontSize: 11)),
                        ),
                        backgroundColor: Wb.surface,
                        side: BorderSide(color: Wb.line),
                        deleteIcon: Icon(Icons.close, size: 16, color: Wb.dim),
                        onDeleted: _ready ? () => setState(() => _attach.remove(a)) : null,
                      ),
                    ),
                ],
              ),
            ),
          if (_uploading) const LinearProgressIndicator(minHeight: 2),
          Row(
            crossAxisAlignment: CrossAxisAlignment.end,
            children: [
              IconButton(
                tooltip: _uploading ? '正在添加附件' : '添加附件',
                onPressed: _ready && !_uploading ? _pickAttach : null,
                icon: const Icon(Icons.attach_file, size: 21),
                color: Wb.dim,
              ),
              Expanded(
                child: Container(
                  padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 4),
                  decoration: BoxDecoration(
                    color: Wb.surface,
                    borderRadius: BorderRadius.circular(Wb.r16),
                    border: Border.all(color: Wb.line),
                  ),
                  child: TextField(
                    controller: _input,
                    enabled: _ready || _preparing,
                    minLines: 1,
                    maxLines: MediaQuery.sizeOf(context).height - MediaQuery.viewInsetsOf(context).bottom < 430 ? 2 : 5,
                    style: TextStyle(color: Wb.text, fontSize: 14, height: 1.5),
                    textInputAction: TextInputAction.newline,
                    decoration: InputDecoration(
                      hintText: _uploading ? '正在添加附件…'
                          : _attach.isEmpty ? '发消息，或 / 调用命令' : '请说明要如何处理附件',
                      hintMaxLines: 1,
                      hintStyle: TextStyle(color: Wb.dim.withValues(alpha: 0.9), fontSize: 13),
                      border: InputBorder.none,
                      isDense: true,
                      contentPadding: const EdgeInsets.symmetric(vertical: 10),
                    ),
                  ),
                ),
              ),
              ValueListenableBuilder<TextEditingValue>(
                valueListenable: _input,
                builder: (_, value, child) {
                  final canSend = _ready && !_uploading && !_stopping && value.text.trim().isNotEmpty;
                  return IconButton.filled(
                    tooltip: _busy ? '停止回复' : '发送',
                    onPressed: _busy ? (_stopping ? null : _stop) : (canSend ? _send : null),
                    style: IconButton.styleFrom(
                      backgroundColor: _busy ? Wb.surfaceHi : Wb.accent,
                      foregroundColor: _busy ? Wb.text : Theme.of(context).colorScheme.onPrimary,
                      disabledBackgroundColor: Wb.surfaceHi,
                      disabledForegroundColor: Wb.dim,
                    ),
                    icon: Icon(_busy ? Icons.stop_rounded : Icons.arrow_upward_rounded, size: 21),
                  );
                },
              ),
            ],
          ),
        ],
      ),
    );
  }
}
