import 'dart:async';
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'l10n/generated/app_localizations.dart';
import 'wb/account_auth.dart';
import 'wb/acp.dart';
import 'wb/chat_input.dart';
import 'wb/chat_activity.dart';
import 'wb/context_usage.dart';
import 'wb/language.dart';
import 'wb/md.dart';
import 'wb/message_actions.dart';
import 'wb/memory.dart';
import 'wb/memory_ui.dart';
import 'wb/native_messages.dart';
import 'wb/permission.dart';
import 'wb/plan_dialog.dart';
import 'wb/press_scale.dart';
import 'wb/prompt_ui.dart';
import 'wb/question_dialog.dart';
import 'wb/questions.dart';
import 'wb/rest.dart';
import 'wb/sheets.dart';
import 'wb/theme.dart';
import 'wb/update_ui.dart';
import 'wb/workbuddy_drawer.dart';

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

/// 把当前 WorkBuddy 账号同步给原生提示词管理器：预设按账号隔离，/v1 使用独立中性提示词。
Future<void> syncPromptAccount(String account) async {
  try {
    await _kv.invokeMethod('promptSetAccount', {'account': account});
  } catch (_) {}
}

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  await languages.restore();
  runApp(const WbApp());
}

/// 只有已注册且不执行工具的控制命令才按斜杠命令处理；/sdcard/... 等文件路径按普通消息处理。
const _slashControlCommands = <String>{
  '/compact', '/clear', '/help', '/model', '/status', '/cost', '/skills',
};

bool isSlashControl(String text) {
  final t = text.trim();
  if (!t.startsWith('/')) return false;
  var end = 0;
  while (end < t.length && !RegExp(r'\s').hasMatch(t[end])) {
    end++;
  }
  return _slashControlCommands.contains(t.substring(0, end).toLowerCase());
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
    languages.addListener(_onThemeChanged);
    _restore();
  }

  @override
  void dispose() {
    languages.removeListener(_onThemeChanged);
    wbThemeRev.removeListener(_onThemeChanged);
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeLocales(List<Locale>? locales) {
    if (languages.choice == AppLanguages.system) {
      languages.apply(AppLanguages.system, locales ?? WidgetsBinding.instance.platformDispatcher.locales);
    }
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
      locale: languages.locale,
      supportedLocales: AppLocalizations.supportedLocales,
      localizationsDelegates: AppLocalizations.localizationsDelegates,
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
  Tool({required this.id, String? name, this.done = false, this.failed = false}) : name = name ?? tr.tool;
  final String id;
  String name;
  bool done;
  bool failed;
  bool stopped = false;

  static Map<String, String> get memoryNames => {
    'mcp__wb_memory__search': tr.memoryToolSearch,
    'mcp__wb_memory__read': tr.memoryToolRead,
    'mcp__wb_memory__suggest': tr.memoryToolSuggest,
  };
  String? _memoryKey;
  String get displayName => memoryNames[_memoryKey] ?? name;
  bool get isMemory => _memoryKey != null;
  bool get isDiscovery => name == 'ToolSearch';

  void update(Map data) {
    if (data['title'] != null) name = data['title'].toString();
    final meta = data['_meta'];
    final tool = meta is Map ? meta['codebuddy.ai/toolName'] ?? name : name;
    // 延迟工具先上报空参数，再用相同的调用编号补全目标名。只记录标签。
    final input = data['rawInput'];
    final target = tool == 'DeferExecuteTool' && input is Map ? input['toolName'] : tool;
    if (target is String && memoryNames.containsKey(target)) _memoryKey ??= target;
    final status = data['status']?.toString().toLowerCase();
    if (status == 'completed' || status == 'failed' ||
        status == 'cancelled' || status == 'canceled') {
      done = true;
      failed = status == 'failed';
      stopped = status == 'cancelled' || status == 'canceled';
    }
  }

  String state(Msg m) {
    if (failed) return tr.failed;
    if (stopped || (!done && m.stopped)) return tr.stopped;
    if (done) return tr.completed;
    return m.streaming ? tr.running : tr.unfinished;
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
  String confirmedPlan = '';
  String proposedPlan = '';
  String planStatus = '';
  String directionDraft = '';
  bool analyzing = false;
  bool receivedAnalysis = false;
  Map<String, dynamic>? pauseReport;

  void applyPause(Object? raw) {
    if (raw is! Map || !const {'tools', 'credits', 'failures'}.contains(raw['reason'])) return;
    planStatus = raw['reason'] as String;
    // Only keep the bounded metadata the local gate emits. Never cache tool input or stderr.
    pauseReport = {
      'reason': planStatus,
      for (final key in ['count','limit','done','failed','pending'])
        if (raw[key] is num && (raw[key] as num).isFinite && raw[key] >= 0) key: raw[key],
      for (final key in ['call','tool','cause','diagnostic'])
        if (raw[key] is String && RegExp(r'^[A-Za-z0-9_.:-]{1,160}$|^exit -?[0-9]{1,5}$').hasMatch(raw[key])) key: raw[key],
    };
    final call = pauseReport!['call'];
    if (planStatus == 'failures' && call != null) {
      for (final item in tools.where((t) => t.id == call)) {
        item.done = item.failed = true;
        item.stopped = false;
      }
    }
  }
  bool reviewOpen = false;
  PlanDraft? limits;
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
  Map<String,dynamic>? receipt;
  String requestId = '';
  String messageId = '';
  DateTime? lastProgress;
  String model = '';
  bool get streaming => role == 'bot' && !replayed && ms == 0;

  Tool addTool(Map update) {
    final id = (update['toolCallId'] ?? '').toString();
    final existing = id.isEmpty ? null : tools.where((x) => x.id == id).firstOrNull;
    final tool = existing ?? Tool(id: id, name: (update['kind'] ?? tr.tool).toString());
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
  if (raw is num) return raw.isFinite && raw>=0 ? raw.toDouble():null;
  if (raw is String) {
    final v = double.tryParse(raw.trim());
    return v!=null && v.isFinite && v>=0?v:null;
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
    return any && sum.isFinite && sum>=0 ? sum : null;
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
    RegExp(r'<system-reminder\s+data-role="(?:memory|wb-memory-mode)">[\s\S]*?</system-reminder>'),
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
  bool _planExpanded = false;
  bool _accountUnknown = false;
  Completer<void>? _hiddenPlan;
  void _restorePlan() {
    final wait = _hiddenPlan;
    if (wait == null) return;
    _hiddenPlan = null;
    if (!wait.isCompleted) wait.complete();
  }

  bool _idleForUpdate() => mounted && !_starting && !_needLogin &&
      !_preparing && !_uploading && !_switching && !_busy && _permissionRoute == null;

  void _resumeUpdate() {
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (_idleForUpdate()) unawaited(maybeShowPendingUpdate(context));
    });
  }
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
  String Function() _startupLabel = () => tr.serviceStarting;
  bool get _ready => !_preparing && !_restarting && !_starting && !_needLogin && _err == null &&
      !_switching && !_sessionDeleted && (_bus.sessionId?.isNotEmpty ?? false);
  final _drafts = <String, ChatDraft>{};
  final _activity = ChatActivity();
  final _costs = <String, double>{};
  final _contexts = <String, ContextUsage>{};
  ChatDraft? _inFlight;
  final _failedDrafts = <String, ChatDraft>{};
  ChatDraft get _draft => ChatDraft(_input.text, _attach,
      repeat: _mem.repeat, skipMemory: _mem.skipTurn, excludedMemories: _mem.excluded, experienceId: _experienceId);
  void _notice(String text) {
    if (!mounted) return;
    ScaffoldMessenger.of(context)
      ..hideCurrentSnackBar()
      ..showSnackBar(SnackBar(content: Text(text)));
  }

  // 登录（引擎要账号凭证，光有本机密码不够）
  bool _needLogin = false;
  bool _expired = false;
  bool _renewCredentials = false;
  bool _checkingLogin = false;
  int _authEpoch = 0;
  String _loginSite = 'internal';
  String Function() _loginLabel = () => '';
  String get _loginTip => _loginLabel();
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
  /// 账号的本地哈希映射（null = 未识别/未登录 → 不读不注入）
  String? _ownerId;
  String _projectId = '';
  String _projectName = '';
  List<Map<String, dynamic>> _projects = const [];
  Timer? _memTimer;
  int _memSeq = 0;
  int? _failedPreviewVersion;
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
    // 打开应用时检查新版本；有提示时展示更新内容，可更新 / 跳过此版本 / 稍后。
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted) unawaited(checkAndPromptUpdate(context, idle: _idleForUpdate));
    });
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _loginTimer?.cancel();
    _memTimer?.cancel();
    _sub?.cancel();
    _bus.dispose();
    _restorePlan();
    _input.removeListener(_onInputChanged);
    _composeFocus.dispose();
    _input.dispose();
    _scroll.removeListener(_onScroll);
    _scroll.dispose();
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state != AppLifecycleState.resumed || _starting || _switching) return;
    if (_needLogin) {
      if (!_loginBusy) _checkLoginOnce();
      return;
    }
    if (!_ready) return;
    _resumeUpdate();
    unawaited(_refreshEnvLive());
    if (!_busy && !_uploading) unawaited(_checkExpiry());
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
      _startupLabel = () => retryService ? tr.serviceRestarting : tr.serviceConnecting;
    });
    try {
      if (retryService && await _native.invokeMethod<bool>('retryStartup') != true) {
        throw Exception(tr.serviceStartFailed);
      }
      final env = await _native.invokeMethod<Map>('env');
      final merged = <String, dynamic>{};
      if (env != null) merged.addAll(Map<String, dynamic>.from(env));
      final port = (merged['port'] as num?)?.toInt() ?? 0;
      if (port <= 0) {
        _rest = null;
        throw Exception(tr.serviceNotStarted);
      }
      final keys = await _native.invokeMapMethod<String, String>('gatewayKeys');
      if (keys == null) throw Exception(tr.serviceKeyUnavailable);
      final rest = WbRest(port, appKey: keys['app']!, execKey: keys['exec']!);
      if (!mounted) return;
      setState(() {
        _rest = rest;
        _env = merged;
        _startupLabel = () => tr.waitingForEngine;
      });
      if (!await _waitEngine()) throw Exception(tr.engineStartupTimeout);
      if (!mounted) return;
      setState(() => _startupLabel = () => reconnect ? tr.restoringChat : tr.connectingChat);
      try {
        final live = await rest.envJson().timeout(const Duration(seconds: 3));
        if (mounted) setState(() => _env = {..._env, ...live});
      } catch (_) {}
      if (!mounted) return;
      await _loadUsage();
      await _refreshOwner();
      if (!mounted || _needLogin) return;
      var restoreHistory = false;
      // 页面在轮次进行中被系统回收后重建：当前轮先以占位气泡恢复，之前的消息也要一并拉回来。
      var restoringTurn = false;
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
          restoringTurn = true;
          restoreHistory = true;
          // The foreground service survived Android recreating this page.
          // Bind before replay. Already answered requests must not pop up again.
          final answered = state['acpAnswered'];
          if (answered is List) _permissionIds.addAll(answered.whereType<String>());
          _lastToolCallId = (state['acpLastToolId'] ?? '').toString();
          final started = state['acpStartedAt'];
          final memoryTurn=state['acpMemoryTurn'];
          final bot = Msg(role: 'bot')
            ..receipt = memoryTurn is String && memoryTurn.isNotEmpty ? {
              'sid':_bus.sessionId,'turnId':memoryTurn,'project':state['acpMemoryProject']??'',
            }:null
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
      if (_bus.sessionId?.isNotEmpty != true) throw Exception(tr.chatConnectionFailed);
      await _loadModels();
      await _loadConfigOptions();
      await _loadMemPrefs();
      if (_ownerId == null) await _refreshOwner();
      if (!mounted || _needLogin) return;
      await _loadMemSession();
      if (mounted && !_scopeConflict) {
        setState(() => _restoreActivity(_bus.sessionId!, _msgs));
      }
      final placeholderOnly = restoringTurn && _msgs.length == 1 && _msgs.first.role == 'bot';
      if (mounted && restoreHistory && !_scopeConflict && _ownerId != null &&
          (_msgs.isEmpty || placeholderOnly)) {
        final id = _bus.sessionId!;
        try {
          final owner = _ownerId;
          final check = await MemApi.call('checkSession', {'owner': owner, 'sessionId': id});
          if (!mounted || owner != _ownerId || check['ok'] != true) return;
          final (messages, percent) = await _history(rest, id);
          if (mounted &&
              _bus.sessionId == id &&
              (_msgs.isEmpty || (placeholderOnly && _msgs.length == 1 && _msgs.first.role == 'bot'))) {
            setState(() {
              if (placeholderOnly) {
                // 历史消息排在当前轮占位气泡之前，正在输出的回复保持原对象不动。
                _msgs.insertAll(0, messages);
              } else {
                _msgs.addAll(messages);
              }
              _restoreActivity(id, messages);
              if (percent != null) _contexts.putIfAbsent(id, ContextUsage.new).report(percent);
            });
          }
        } catch (_) {
          _notice(tr.restoreTurnFailed);
        }
      }
      if (mounted) _toBottom();
    } catch (e) {
      if (!mounted) return;
      if (accountAuthExpired(e)) {
        _showLogin(expired: _bus.sessionId != null || _ownerId != null, renew: true);
      } else {
        setState(() => _err = _pretty(e));
      }
    } finally {
      if (mounted) setState(() => _starting = false);
      _resumeUpdate();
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
      if (mounted) _notice(_err == null && !_needLogin ? tr.engineReconnected : tr.chatOffline);
    } catch (e) {
      _notice(tr.restartFailed(_pretty(e)));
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
            .showSnackBar(SnackBar(content: Text(tr.settingsFailed(e.toString()))));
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

  void _saveActivity() {
    final owner = _ownerId;
    if (owner != null && !_scopeConflict) unawaited(kvSet('activity.$owner', _activity.encode()));
  }

  void _recordTurn(Msg bot) {
    final sid = _bus.sessionId;
    if (sid == null || _ownerId == null || _scopeConflict) return;
    final entry = <String, dynamic>{
      'sid': sid,
      't': DateTime.now().millisecondsSinceEpoch,
      'm': bot.model.isEmpty ? _modelId : bot.model,
      if (bot.requestId.isNotEmpty) 'request': bot.requestId,
      if (bot.messageId.isNotEmpty) 'message': bot.messageId,
      if (bot.credits != null) 'c': bot.credits,
      if (bot.pauseReport != null) 'pauseReport': bot.pauseReport,
      if (bot.pauseReport != null && bot.failed) 'stopUnconfirmed': true,
      if (bot.receivedAnalysis) 'analysisReceived': true,
      ...?bot.receipt,
    };
    final fresh = _activity.add(entry);
    _activity.touch(sid);
    _saveActivity();
    if (fresh && (bot.credits ?? 0) > 0) _logUsage(bot.credits!, entry['m']);
  }

  void _restoreActivity(String sid, List<Msg> messages) {
    final rows = _activity.forChat(sid);
    final requests = {
      for (final r in rows)
        if (r['request'] != null) r['request']: r,
    };
    final replies = {
      for (final r in rows)
        if (r['message'] != null) r['message']: r,
    };
    final byCall = {
      for (final row in rows)
        if (row['pauseReport'] is Map && row['pauseReport']['call'] != null)
          row['pauseReport']['call']: row,
    };
    final seen = <Activity>{};
    var replayCost = 0.0;
    for (final msg in messages.reversed) {
      if (msg.role != 'bot') continue;
      final row = msg.tools.map((t) => byCall[t.id]).nonNulls.firstOrNull ??
          requests[msg.requestId] ?? replies[msg.messageId];
      if (row != null && seen.add(row)) {
        if (row['turnId'] != null || row['skip'] == true) msg.receipt = row;
        msg.credits ??= (row['c'] as num?)?.toDouble();
        msg.applyPause(row['pauseReport']);
        if (msg.pauseReport != null) {
          msg.receivedAnalysis = row['analysisReceived'] == true;
          msg.failed = row['stopUnconfirmed'] == true;
          msg.stopped = !msg.failed;
        }
      }
      replayCost += msg.credits ?? 0;
    }
    // A replay can omit turns, and older engines omit identifiers. Never sum overlapping snapshots.
    final local = _activity.total(sid);
    _sessionCredits = [replayCost, local, _costs[sid] ?? 0.0].reduce((a, b) => a > b ? a : b);
    _activity.touch(sid);
    _saveActivity();
  }

  Future<void> _viewReceipt(Activity entry) async {
    final owner = _ownerId;
    if (owner == null || _scopeConflict || entry['sid'] != _bus.sessionId) {
      _notice(tr.memoryOffline);
      return;
    }
    await wbSheet(context, tr.memoryReceipt, MemoryReceipt(entry: entry, owner: owner));
  }

  Future<void> _showActivity() async {
    final sid = _bus.sessionId;
    if (sid == null) return;
    final records = _activity.forChat(sid).toList();
    var count = 30;
    await wbSheet(
      context,
      tr.chatLog,
      StatefulBuilder(
        builder: (ctx, update) => Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Text(_sessionCredits > 0 ? tr.chatCredits(fmtCredits(_sessionCredits)) : tr.unknownUsage),
            Text(tr.localBill, style: TextStyle(color: Wb.dim, fontSize: 12)),
            for (final r in records.take(count))
              ListTile(
                contentPadding: EdgeInsets.zero,
                title: Text(
                  r['c'] == null ? tr.unknownUsage : tr.turnCredits(fmtCredits((r['c'] as num).toDouble())),
                ),
                subtitle: Text([shortDate(context, r['t']), r['m'] ?? ''].join(' · ')),
                trailing: r['turnId'] == null && r['skip'] != true
                    ? null
                    : IconButton(
                        tooltip: tr.memoryReceipt,
                        icon: const Icon(Icons.psychology_outlined),
                        onPressed: () => _viewReceipt(r),
                      ),
              ),
            if (count < records.length)
              IconButton(
                onPressed: () => update(() => count += 30),
                tooltip: MaterialLocalizations.of(ctx).nextPageTooltip,
                icon: const Icon(Icons.expand_more),
              ),
          ],
        ),
      ),
    );
  }

  /// 一轮结束时记一条流水（按轮记，不按事件记，否则同一轮会被重复计）
  void _logUsage(double credits, String model) {
    final rec = <String, dynamic>{
      't': DateTime.now().millisecondsSinceEpoch,
      'c': credits,
      'm': model,
      'owner': _ownerId,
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
    return _modelId.isEmpty ? tr.model : _modelId;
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
      if (code == -1) throw Exception(tr.serviceKeyExpired);
      if (code == 200 || code == 401 || code == 403) return true;
      await Future<void>.delayed(const Duration(milliseconds: 700));
    }
    return false;
  }

  /// 把 PlatformException 的长串拆成可读的两行
  String _pretty(Object e) {
    var s = '$e'.replaceFirst(RegExp(r'^Exception: '), '');
    if (e is TimeoutException) return tr.connectionTimeout;
    if (s.contains('HTTP 413')) return tr.payloadTooLarge;
    final i = s.indexOf('UPSTREAM_DOWN');
    if (i >= 0) {
      return tr.engineNotReady;
    }
    if (s.startsWith('PlatformException')) {
      s = s.replaceAll(RegExp(r'^PlatformException\([^,]*,?'), '').trim();
      s = s.replaceAll(RegExp(r', null, null\)$'), '');
    }
    return nativeMessage(s);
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
    if (active != requested) _notice(tr.memoryRestartNeeded);
  }

  void _onInputChanged() {
    if (_observedInput == _input.text) return;
    _observedInput = _input.text;
    _experienceId = '';
    final hadSelection = _mem.selection != null || _mem.repeat.isNotEmpty || _mem.skipTurn;
    final text = _input.text.trim();
    if (text.isEmpty || isSlashControl(text) || privateMemoryTurn(text)) {
      _mem.repeat.clear();
    }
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
    final blocked = privateMemoryTurn(text) || !_memEnabled || _scopeConflict ||
        owner == null ||
        owner.isEmpty ||
        sid == null ||
        sid.isEmpty ||
        _mem.skipTurn ||
        text.isEmpty ||
        isSlashControl(text);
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
        repeat: _mem.repeat.keys.toList(),
      ).timeout(const Duration(milliseconds: 1500));
      if (!mounted || seq != _memSeq || !_memEnabled || _scopeConflict) return;
      final sel = MemSelection.fromJson(r,
          inputVersion: ver, sessionId: sid, ownerId: owner, projectId: _projectId);
      if (!_mem.accept(sel)) return;
      setState(() => _failedPreviewVersion = null);
    } catch (_) {
      if (mounted && seq == _memSeq) {
        if (_mem.repeat.isNotEmpty && _mem.inputVersion==ver) {
          setState(() => _failedPreviewVersion = ver);
          _notice(tr.reviewRepeat);
        } else if (_preparing) {
          _notice(tr.memoryLookupFailed);
        }
      }

    }
  }

  /// 第二阶段自动学习：本地规则产生「待确认」候选。只在发送成功后调用，不调模型。
  Future<void> _runLearn(String text, String turnId, List<String> recent, Map<String, dynamic>? prevTurn) async {
    final owner = _ownerId;
    final sid = _bus.sessionId;
    if (!_memEnabled || _scopeConflict || owner == null || owner.isEmpty || sid == null || sid.isEmpty) return;
    final t = text.trim();
    if (t.isEmpty || isSlashControl(t) || t.length > 500) return;
    try {
      final r = await MemApi.learn(
        owner: owner,
        sessionId: sid,
        projectId: _projectId,
        text: t,
        turnId: turnId,
        recent: recent,
        prevTurn: prevTurn,
      );
      final created = ((r['created'] as List?) ?? const []).length;
      if (created > 0 && mounted) {
        _notice(tr.memorySuggestions(created.toString()));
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
      if (!mounted || rest != _rest || _needLogin) return;
      if (st['authenticated'] == false && !_busy) {
        // Before alpha81 there was no sign-in marker. Recorded usage also
        // distinguishes an upgrade with expired credentials from first launch.
        final signedIn = await kvGet('auth.signedIn');
        if (!mounted || rest != _rest) return;
        final returning = signedIn == '1' || (signedIn == null && _usage.isNotEmpty);
        _showLogin(status: st, expired: returning || _ownerId != null ||
            _bus.sessionId != null || (_env['acpSession'] ?? '').toString().isNotEmpty);
        return;
      }
      final acc = st['account'];
      final uid = acc is Map ? (acc['userId'] ?? '').toString() : '';
      if (st['authenticated'] == true && uid.isNotEmpty) {
        await syncPromptAccount(uid);
        final o = await MemApi.ownerId(uid);
        if (o.isEmpty) throw StateError('Missing owner');
        owner = o;
      } else {
        throw StateError('Account not verified');
      }
    } catch (_) {
      if (mounted && rest == _rest) _accountUnknown = true;
      return;
    }
    if (!mounted || rest != _rest) return;
    _accountUnknown = false;
    if (owner != _ownerId) {
      setState(() {
        _activity.restore(null);
        _costs.clear();
        _sessionCredits=0;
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
      unawaited(kvSet('auth.signedIn', '1'));
      final raw = await kvGet('activity.$owner');
      if (mounted && _ownerId==owner) setState(()=>_activity.restore(raw));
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
        _notice(tr.otherAccountChat);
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
      _notice((r['error'] ?? tr.switchProjectFailed).toString());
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
      _notice(tr.chatNotReady);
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
                  Text(tr.boundProject,
                      style: TextStyle(color: Wb.text, fontSize: 14, fontWeight: FontWeight.w600)),
                  const SizedBox(height: 4),
                  Text(tr.projectScopeInfo,
                      style: TextStyle(color: Wb.dim, fontSize: 11)),
                  const SizedBox(height: 8),
                  ListTile(
                    dense: true,
                    contentPadding: EdgeInsets.zero,
                    leading: Icon(Icons.close, size: 18, color: _projectId.isEmpty ? Wb.accent : Wb.dim),
                    title: Text(tr.noProject, style: TextStyle(color: Wb.text, fontSize: 13)),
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
                            hintText: tr.newProjectHint,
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
                        child: Text(tr.create),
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
    if (!mounted || _needLogin) return;
    if (_ownerId != originalOwner) await _loadMemSession();
    if (!mounted) return;
    final owner = _ownerId;
    final sid = _bus.sessionId;
    final rest = _rest;
    if (rest == null) return;
    await wbSheet(
      context,
      tr.memory,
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
            _notice(tr.experienceWhenIdle);
            return;
          }
          if (!_draft.isEmpty) {
            _notice(tr.draftBeforeExperience);
            return;
          }
          setState(() {
            _loadDraft(ChatDraft(prompt, const []));
            _experienceId = id;
          });
          _scheduleMemPreview();
          _notice(tr.reviewExperience);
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
        title: Text(on ? tr.enableSmartMemory : tr.disableSmartMemory, style: TextStyle(color: Wb.text, fontSize: 14)),
        content: Text(
          on
              ? tr.enableMemoryDetails
              : tr.disableMemoryDetails,
          style: TextStyle(color: Wb.dim, fontSize: 12.5, height: 1.5),
        ),
        actions: [
          TextButton(onPressed: () => Navigator.pop(ctx, false), child: Text(tr.cancel)),
          FilledButton(onPressed: () => Navigator.pop(ctx, true), child: Text(tr.restartNow)),
        ],
      ),
    );
    if (ok != true || !mounted || !_ready || !_canChangeSession()) return;
    await kvSet('memory.enabled', on ? '1' : '0');
    if (!mounted) return;
    setState(() {
      _memRequested = on;
      _memEnabled = false;
      _mem.repeat.clear();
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
      busy: _busy,
      onRepeat: (id) async {
        if (!mounted || !_ready || _busy || !_memEnabled ||
            _mem.selection?.previous.any((it) => it.id == id) != true) {
          return;
        }
        setState(() => _mem.repeatItem(id));
        final version = _mem.inputVersion;
        await _refreshMemPreview();
        if (!mounted || version != _mem.inputVersion) return;
        if (!_mem.repeatValid) {
          setState(() => _mem.repeat.remove(id));
          _notice(tr.repeatFailed);
          _scheduleMemPreview();
        }
      },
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

  Future<void> _messageMenu(Msg message) async {
    final user = message.role == 'user';
    final sid = _bus.sessionId;
    final choice = await chooseMessageAction(context, user: user);
    if (!mounted || choice == null || sid != _bus.sessionId) return;
    final source = message.text;
    final text = user || !WbMd.looksLikeMd(source) ? source : WbMd.plain(source);
    switch (choice) {
      case 'remember':
        await _rememberFromMessage(message, text);
      case 'select':
        await wbSheet(
          context,
          tr.selectMessage,
          SelectableText(
            text,
            contextMenuBuilder: (ctx, state) => selectionToolbar(
              ctx,
              state,
              (part) {
                Navigator.pop(ctx);
                _rememberFromMessage(message, part);
              },
              () {
                Navigator.pop(ctx);
                _messageMenu(message);
              },
            ),
          ),
        );
      case 'edit':
        if (!_ready) {
          _notice(tr.chatNotReady);
          return;
        }
        if (!_draft.isEmpty) {
          final append = await showDialog<bool>(
            context: context,
            builder: (ctx) => AlertDialog(
              title: Text(tr.insertDraft),
              actions: [
                TextButton(onPressed: () => Navigator.pop(ctx, false), child: Text(tr.cancel)),
                FilledButton(onPressed: () => Navigator.pop(ctx, true), child: Text(tr.appendText)),
              ],
            ),
          );
          if (append != true || !mounted || sid != _bus.sessionId || !_ready) return;
        }
        final updated = _input.text.isEmpty ? source : '${_input.text}\n$source';
        _input.value = TextEditingValue(
          text: updated,
          selection: TextSelection.collapsed(offset: updated.length),
        );
        _composeFocus.requestFocus();
      case 'source':
        await messageAction(context, 'copy', source);
      default:
        await messageAction(context, choice, text);
    }
  }

  Widget _messageButton(Msg message) => IconButton(
    tooltip: tr.msgMenu,
    visualDensity: VisualDensity.compact,
    constraints: const BoxConstraints(minWidth: 34, minHeight: 34),
    padding: EdgeInsets.zero,
    icon: Icon(Icons.more_horiz, size: 18, color: Wb.dim),
    onPressed: () => _messageMenu(message),
  );

  /// 长按用户消息 → 「记住」：预填原文，选类型/范围后存进本机记忆库。
  Future<void> _rememberFromMessage(Msg m, [String? selected]) async {
    final owner = _ownerId;
    if (owner == null) {
      _notice(tr.noAccountSave);
      return;
    }
    final text = (selected ?? m.text).trim();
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
      _notice(tr.remembered);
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
        title: Text(tr.memoriesThisTurn, style: TextStyle(color: Wb.text, fontSize: 14)),
        content: SizedBox(
          width: double.maxFinite,
          child: SingleChildScrollView(
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
              Text(tr.usedMemoryHelp(m.memoryTokens.toString()),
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
                          tr.estimatedMemory(
                            memoryTypeLabels[it.type] ?? it.type,
                            it.tokens.toString(),
                            it.reasons.isEmpty ? '' : ' · ${it.reasons.map(memoryReason).join(tr.listSeparator)}',
                          ),
                          style: TextStyle(color: Wb.dim, fontSize: 10.5),
                        ),
                      ],
                    ),
                  ),
              ],
            ),
          ),
        ),
        actions: [TextButton(onPressed: () => Navigator.pop(ctx), child: Text(tr.close))],
      ),
    );
  }

  Future<void> _send() async {
    await _sendText(_input.text);
  }

  /// 工具栏命令和正在编辑的草稿相互独立。
  Future<bool> _sendText(String text, {bool isCmd = false, PlanDraft? resumeLimits}) async {
    if (!_ready || _busy || _stopping || _uploading) return false;
    if (_scopeConflict) {
      _notice(tr.accountMismatch);
      return false;
    }
    setState(() => _preparing = true);
    try {
      return await _prepareSend(text, isCmd: isCmd, resumeLimits: resumeLimits);
    } finally {
      if (mounted) setState(() => _preparing = false);
    }
  }

  Future<bool> _prepareSend(String text, {required bool isCmd, PlanDraft? resumeLimits}) async {
    final draft = isCmd ? ChatDraft(text, const []) : _draft;
    text = text.trim();
    if (text.isEmpty) return false;
    final parts = draft.parts();
    if (draft.remaining(parts) < 0) {
      _notice(tr.messageTooLarge);
      return false;
    }

    // ---- 智能记忆：发送前冻结本次选择，核对账号 / 项目 / 会话 / 输入版本 / 记忆版本。
    // 任何一项在异步过程中变了 → 放弃注入（并回滚刚写的记录），绝不把旧范围的记忆带出去。
    Activity? receipt;
    Map<String, dynamic>? memoryScope;
    String memBlock = '';
    var memPicks = const <MemPick>[];
    var memTokens = 0;
    final sid0 = _bus.sessionId;
    final owner0 = _ownerId;
    final project0 = _projectId;
    final version = _mem.inputVersion;
    final requestedExperience = _experienceId;
    final requestedRepeat = Set<String>.of(_mem.repeat.keys);
    final skip = _mem.skipTurn || privateMemoryTurn(text);
    if (!isCmd && (requestedExperience.isNotEmpty || requestedRepeat.isNotEmpty) &&
        (skip || !_memEnabled || owner0 == null || owner0.isEmpty)) {
      _notice(tr.selectionNotAvailable);
      return false;
    }
    final command = isCmd || isSlashControl(text);
    bool valid() => mounted && !_starting && !_switching && !_sessionDeleted &&
        _err == null && !_needLogin && !_scopeConflict && !_busy &&
        owner0 == _ownerId && sid0 == _bus.sessionId && project0 == _projectId &&
        (isCmd || (_mem.inputVersion == version && _input.text.trim() == text));
    if (sid0 == null || !valid()) return false;
    _refundTurn = null;
    _learnOnSuccess = null;
    await _refreshOwner();
    if (!mounted || _needLogin) return false;
    if (_accountUnknown) {
      _notice(tr.accountCheckFailed);
      return false;
    }
    if (_ownerId != owner0) {
      await _loadMemSession();
      _notice(tr.accountChanged);
      return false;
    }
    if (!valid()) return false;
    if (_memEnabled && owner0 != null && owner0.isNotEmpty) {
      if (!command && !skip) {
        if (_mem.selection == null || (_mem.selection!.items.isNotEmpty && _mem.selection!.block.isEmpty)) {
          await _refreshMemPreview();
        }
        if (!valid()) return false;
        final turnId = 't_${DateTime.now().microsecondsSinceEpoch}';
        final sel = _mem.selection;
        if(sel!=null && sel.eligible) {
          receipt={
            'turnId':turnId,'sid':sid0,'project':project0,
            if(sel.previous.isNotEmpty)'omitted':[for(final p in sel.previous){'id':p.id,'revision':p.revision}],
          };
        }
        if (!_mem.repeatValid) {
          _notice(tr.reviewRepeat);
          return false;
        }
        if (sel != null && sel.eligible && sel.stillValid(
            inputVersion: version, sessionId: sid0, ownerId: owner0, projectId: project0)) {
          // 仅在本机通道传递授权范围，不进入发给模型的内容。
          memoryScope = {
            'owner': owner0, 'projectId': project0, 'gen': sel.gen,
            'turnId': turnId, 'excluded': _mem.excluded.toList(),
          };
        }
        if (sel != null && sel.items.isNotEmpty && sel.stillValid(
            inputVersion: version, sessionId: sid0, ownerId: owner0, projectId: project0)) {
          Future<void> refund() async {
            try {
              await MemApi.rollback(owner: owner0, sessionId: sid0, turnId: turnId);
              if (mounted && sid0 == _bus.sessionId && owner0 == _ownerId) {
                setState(_mem.inputChanged);
                _scheduleMemPreview();
              }
            } catch (_) {
              _notice(tr.memoryRefundFailed);
            }
          }

          try {
            final r = await MemApi.commit(
              owner: owner0, projectId: project0, sessionId: sid0, turnId: turnId,
              gen: sel.gen, model: _modelId, input: text,
              lastQuery: _recentLearn.isEmpty ? '' : _recentLearn.last,
              items: [
                for (final it in sel.items)
                  {'id': it.id, 'revision': it.revision, if (it.repeated) 'repeat': true},
              ],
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
              _notice(tr.memoryChanged);
              return false;
            }
          } catch (_) {
            _refundTurn = null;
            // 原生队列会先处理已提交的写入，再退回同一轮的预留。
            unawaited(refund());
            memoryScope = null;
            memBlock = '';
            memPicks = const [];
            memTokens = 0;
            if (!valid()) return false;
            _notice(tr.memoryUnavailable);
          }
        }
        if (!requestedRepeat.every((id) => memPicks.any((it) => it.id == id && it.repeated))) {
          if (_refundTurn != null) await _refundTurn!();
          _refundTurn = null;
          _notice(tr.repeatChanged);
          return false;
        }
        if (requestedExperience.isNotEmpty && !memPicks.any((it) => it.id == requestedExperience)) {
          if (_refundTurn != null) await _refundTurn!();
          _refundTurn = null;
          _notice(tr.experienceFailed);
          return false;
        }
        final prev = _lastTurnInfo;
        final recent = List<String>.of(_recentLearn);
        if (requestedExperience.isEmpty) {
          _learnOnSuccess = () {
            if (sid0 != _bus.sessionId || owner0 != _ownerId || project0 != _projectId || !_memEnabled) return;
            unawaited(_runLearn(text, turnId, recent, prev));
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
      ..limits = resumeLimits?.forResume()
      ..t0 = DateTime.now()
      ..model = _modelId
      ..receipt = skip && _memEnabled && !command ? {'skip':true,'sid':sid0}:receipt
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
        _mem.repeat.clear();
        _mem.skipTurn = false;
      }
    });
    _activeUserText = text;
    _toBottom(force: true);
    try {
      await _bus.prompt(text, parts: parts, memory: memBlock, memoryOwner: owner0,
        memoryScope: memoryScope,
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
        _notice(tr.emptyFile);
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
            title: Text(tr.imageTooLarge),
            content: Text(compressible
                ? tr.compressCopyHelp
                : tr.sendImagesSeparately),
            actions: [
              TextButton(onPressed: () => Navigator.pop(ctx), child: Text(tr.cancel)),
              TextButton(onPressed: () => Navigator.pop(ctx, 'file'), child: Text(tr.attachAsFile)),
              if (compressible)
                FilledButton(onPressed: () => Navigator.pop(ctx, 'jpg'), child: Text(tr.compressCopy)),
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
          name = tr.compressedName(stem.toString());
          if (bytes == null || bytes.isEmpty ||
              !_draft.canInline(AttachChip(name: name, path: '', isImage: true, bytes: bytes))) {
            _notice(tr.compressionTooLarge);
            return;
          }
        }
      }
      final up = await rest.upload(name, bytes).timeout(const Duration(seconds: 30));
      final path = (up['path'] ?? '').toString();
      if (path.isEmpty) throw Exception(tr.uploadMissingPath);
      if (!mounted || sid != _bus.sessionId) return;
      setState(() => _attach.add(AttachChip(
        name: (up['label'] ?? name).toString(),
        path: path,
        isImage: image,
        bytes: image ? bytes : null,
      )));
    } catch (e) {
      _notice(tr.attachmentFailed(_pretty(e)));
    } finally {
      if (mounted) setState(() => _uploading = false);
      if (_pendingReconnect) _afterSkillsChange();
    }
  }

  void _restoreDraftMemory(ChatDraft? draft) {
    _mem.inputChanged();
    _mem.repeat..clear()..addAll(draft?.repeat ?? const {});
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
            ..requestId=request
            ..credits=pickCredits(m['_meta'])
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
    _activity.remove(id);
    _saveActivity();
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
          _notice(tr.accountMismatch);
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
        _restoreActivity(next,out);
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
      _notice(tr.chatActionFailed(id == null ? tr.create : tr.open, _pretty(e)));
    } finally {
      if (mounted) setState(() => _switching = false);
      if (_pendingReconnect) _afterSkillsChange();
    }
  }

  bool _canChangeSession() {
    if (_preparing || _restarting || _busy || _stopping) {
      _notice(tr.waitForReply);
      return false;
    }
    if (_uploading) {
      _notice(tr.attaching);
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
    final costs = <String,double>{};
    double? anonymousCost;
    Msg? turnReply;
    void closeTurn(){
      if(anonymousCost!=null && turnReply!=null) turnReply!.credits=anonymousCost;
      anonymousCost=null;
      turnReply=null;
    }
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
        final amount=pickCredits(u['_meta']);
        final request=acpId(u,'requestId');
        if(amount!=null){
          if(request.isEmpty){anonymousCost=amount;}
          else {costs[request]=amount;}
        }
      } else if (t == 'user_message_chunk') {
        closeTurn();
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
        turnReply=m;
        m.messageId=mid;
        if(request.isNotEmpty) {
          m.requestId=request;
          lastReplies[request] = m;
        }
      } else if (t == 'session_end' &&
          (u['stopReason'] == 'cancelled' || u['stopReason'] == 'canceled')) {
        final request = acpId(u, 'requestId');
        final reply = request.isEmpty ? lastReply : lastReplies[request];
        reply?.stopped = true;
      } else if (t == 'tool_call') {
        final msg = slot('bot', mid);
        final request = acpId(u, 'requestId');
        if (request.isNotEmpty) msg.requestId = request;
        if (mid.isNotEmpty) msg.messageId = mid;
        final raw = u['rawInput'];
        if (raw is Map) {
          final plans = AskQuestion.parse(raw['questions']).where((q) => q.isPlan);
          if (plans.isNotEmpty) msg.proposedPlan = plans.first.text;
        }
        final tool = msg.addTool(u);
        if (tool.id.isNotEmpty) tools[tool.id] = tool;
      } else if (t == 'tool_call_update') {
        tools[u['toolCallId']?.toString()]?.update(u);
      }
    }

    closeTurn();
    for(final entry in costs.entries){
      lastReplies[entry.key]?.credits=entry.value;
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

  Future<void> _interruptPlan(bool redirect) async {
    final task = _active;
    if (task == null || _stopping) return;
    if (task.pauseReport == null) task.planStatus = redirect ? 'redirect' : 'pause';
    await _stop();
    if (mounted && !_busy && !task.failed && redirect) {
      await _editDirection(task);
    }
  }

  Future<void> _editDirection(Msg task) async {
    final sid = _bus.sessionId;
    if (!mounted || _msgs.lastOrNull != task || _busy) return;
    _composeFocus.unfocus();
    final revised = await showDialog<String>(
      context: context,
      builder: (ctx) => DirectionDialog(
        initial: task.directionDraft,
        onChanged: (text) => task.directionDraft = text,
      ),
    );
    if (!mounted || revised == null || sid != _bus.sessionId || _msgs.lastOrNull != task) return;
    if (!_ready || _busy || _stopping || _uploading) {
      _notice(tr.planDirectionSaved);
      return;
    }
    final sent = await _sendText('${tr.planDirectionPrompt}\n\n$revised',
        isCmd: true, resumeLimits: task.limits);
    if (sent) task.directionDraft = '';
  }

  Future<void> _stop() async {
    final turn = _active;
    if (_stopping || turn == null) return;
    setState(() => _stopping = true);
    try {
      await _bus.cancel();
      if (_active == turn) _finishTurn(stopped: true);
    } catch (e) {
      if (_active == turn) _finishTurn(error: tr.stopUnconfirmed(_pretty(e)));
    } finally {
      if (mounted) setState(() => _stopping = false);
      if (_pendingReconnect) _afterSkillsChange();
    }
  }

  /// 这一轮结束：不管是正常、出错还是被用户停掉，都走这里收尾
  void _finishTurn({String? error, Object? engineError, bool stopped = false, bool unsent = false}) {
    final bot = _active;
    if (!mounted || bot == null) return;
    if (bot.pauseReport != null && error == null) stopped = true;
    bot.analyzing = false;
    final refund = _refundTurn;
    final learn = _learnOnSuccess;
    _refundTurn = null;
    _learnOnSuccess = null;
    if (unsent && refund != null) unawaited(refund());
    final route = _permissionRoute;
    _permissionRoute = null;
    if (route != null && route.isActive) route.navigator?.removeRoute(route);
    _permissionIds.clear();
    _restorePlan();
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
          bot.text = bot.compact.cancelled ? tr.compactIncomplete : tr.compactNoResult;
        }
      }
      if (error != null) {
        bot.failed = true;
        final message = _pretty(error);
        bot.text = bot.text.isEmpty ? tr.requestFailed(message) : tr.interruptedReply(bot.text, message);
      }
      if (bot.ms == 0 && bot.t0 != null) {
        bot.ms = DateTime.now().difference(bot.t0!).inMilliseconds.clamp(1, 1 << 31);
      }
      if(unsent) bot.receipt=null;
      if (bot.planStatus == 'idle') bot.planStatus = '';
      if(!unsent) _recordTurn(bot);
      _busy = false;
      _stopping = false;
      _active = null;
      _planExpanded = false;
    });
    _resumeUpdate();
    final succeeded = error == null && !stopped;
    if (succeeded && !bot.isSummary && learn != null) learn();
    // 回复期间可能已经输入下一条草稿。按需查询会改变本机预算和去重记录。
    if (_memEnabled && _input.text.isNotEmpty && bot.tools.any((t) => t.isMemory)) {
      _scheduleMemPreview();
    }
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
      // 查询记忆和发现工具不是实际的手机操作步骤，不能再被学成操作经验。
      final actions = bot.tools.where((t) => !t.isMemory && !t.isDiscovery);
      for (final t in actions) {
        final n = t.name.trim();
        if (n.isNotEmpty) steps.add(n);
      }
      if (steps.isNotEmpty) {
        _lastTurnInfo = {
          'hadTools': true,
          'toolsOk': actions.every((t) => t.done && !t.failed && !t.stopped),
          'goal': _activeUserText.length > 200 ? _activeUserText.substring(0, 200) : _activeUserText,
          'steps': steps.length > 8 ? steps.sublist(0, 8) : steps,
        };
      }
    }
    if (error != null && accountAuthExpired(engineError ?? error)) {
      _showLogin(expired: true, renew: true);
      return;
    }
    if (error != null) unawaited(_checkExpiry());
    if (!_stickBottom && bot.pauseReport != null) _notice(_holdLabel(bot.planStatus));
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
          content: Text(tr.permissionReplyFailed(_pretty(e))),
          action: SnackBarAction(label: tr.retry, onPressed: () {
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
      _resumeUpdate();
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
          (title ?? tr.toolPermissionRequest).toString(), input, choices);
      if (!mounted || _active != turn || _stopping) return;
      await _bus.reply(id, {
        'outcome': selected == null
            ? {'outcome': 'cancelled'}
            : {'outcome': 'selected', 'optionId': selected},
      });
    });
  }

  void _onEvent(WbEvent e) {
    if (!mounted || _needLogin) return;

    if (e.json['method'] == 'wb/planStatus') {
      final params = e.json['params'];
      final current = _active;
      if (current != null && params is Map) {
        setState(() {
          if (params['reason'] == 'idle' && current.pauseReport == null) {
            current.planStatus = 'idle';
          } else {
            current.applyPause(params);
            if (current.pauseReport != null) {
              current.analyzing = e.json['wbAnalyzing'] == true;
              if (!current.analyzing) _stopping = true;
            }
          }
        });
      }
      return;
    }
    if (e.isTurnResult || e.isTransportError) _active?.applyPause(e.json['wbPlanStop']);
    if (e.isTurnResult) {
      final result = e.json['result'];
      final reason = result is Map ? result['stopReason'] : null;
      final rejected = reason == 'refusal';
      final err = e.json.containsKey('error') ? e.errorMessage : switch (reason) {
        'refusal' => tr.requestNotAccepted,
        'max_tokens' => tr.responseLimit,
        'max_turn_requests' => tr.turnLimit,
        _ => null,
      };
      _finishTurn(error: err, engineError: e.json['error'], stopped: reason == 'cancelled' || reason == 'canceled',
          unsent: rejected && result is Map && result.containsKey('sensitiveInputDecision'));
      return;
    }
    if (e.isTransportError) {
      _finishTurn(error: e.errorMessage, engineError: e.json['error'], unsent: e.json['wbUnsent'] == true);
      return;
    }

    if (e.isQuestion) {
      _requestQuestion(e);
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
    if(e.sessionId.isNotEmpty && e.sessionId!=_bus.sessionId)return;
    if(bot!=null){
      final request=acpId(u,'requestId');
      if(request.isNotEmpty)bot.requestId=request;
      if(t=='agent_message_chunk' && acpId(u,'messageId').isNotEmpty)bot.messageId=acpId(u,'messageId');
      if(t=='agent_message_chunk'||t=='agent_thought_chunk'||t=='tool_call'||t=='tool_call_update') {
        if (bot.planStatus == 'idle') bot.planStatus = '';
        bot.lastProgress=DateTime.now();
      }
    }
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
      if (txt.isNotEmpty) {
        setState(() {
          if (bot.analyzing && !bot.receivedAnalysis && txt.trim().isNotEmpty) {
            if (bot.text.trim().isNotEmpty) bot.text += '\n\n';
            bot.receivedAnalysis = true;
          }
          bot.text += txt;
        });
      }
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

  /// Direct question requests and tool interruptions use different response
  /// envelopes. Only their form and the lifecycle of the current turn are shared.
  void _requestQuestion(WbEvent event) {
    final id = event.json['id'];
    final params = event.json['params'];
    if (id == null || params is! Map) return;
    final schema = params['schema'];
    final raw = schema is Map ? schema['questions'] : params['questions'];
    _queueQuestions('acp:$id', raw, (answers) => _bus.reply(id, {
      'outcome': answers == null ? 'cancelled' : 'submitted',
      if (AskQuestion.parse(raw).any((q) => q.isPlan)) '_wbPlan': true,
      if (answers != null) 'answers': answers,
    }));
  }

  void _askInterruption(Map<String, dynamic> ir, String sessionId) {
    final input = ir['toolInput'];
    final isPlan = input is Map && AskQuestion.parse(input['questions']).any((q) => q.isPlan);
    final interruptionId = (ir['interruptionId'] ?? '').toString();
    final toolId = (ir['toolCallId'] ??
        (isPlan ? '' : (interruptionId.isNotEmpty ? interruptionId : _lastToolCallId))).toString();
    final sid = sessionId.isNotEmpty ? sessionId : _bus.sessionId ?? '';
    _queueQuestions('interrupt:$toolId:$interruptionId',
        input is Map ? input['questions'] : null, (answers) {
      return _resolveInterruption(
        sessionId: sid,
        toolCallId: toolId,
        interruptionId: interruptionId,
        decision: answers == null ? 'deny' : 'allow',
        plan: isPlan,
        answers: answers,
      );
    });
  }

  void _queueQuestions(String key, Object? raw, SendAnswers send) {
    final questions = AskQuestion.parse(raw);
    _queuePermission(key, (turn) async {
      if (questions.isEmpty) {
        await send(null);
        return;
      }
      final plans = questions.where((q) => q.isPlan).toList();
      if (plans.isNotEmpty) {
        final question = plans.first;
        final draft = turn.limits ??= PlanDraft();
        draft.adjustment = '';
        draft.adjusting = false;
        turn.proposedPlan = question.text;
        while (_active == turn && !_stopping) {
          if (!mounted) return;
          final hidden = await _showPermissionRoute(DialogRoute<bool>(
            context: context,
            barrierDismissible: false,
            builder: (ctx) => PlanDialog(
              question: question, draft: draft,
              enginePlanOnly: _cfg('mode') == 'plan',
              hide: () => Navigator.pop(ctx, true),
              stop: () { if (_active == turn) unawaited(_stop()); },
              send: (answers) async {
                if (!mounted || _active != turn || _stopping) throw StateError(tr.permissionEnded);
                await send(answers);
                if (!mounted || _active != turn || _stopping) return;
                final choice = answers[question.id].toString().split('\n').first;
                setState(() {
                  turn.confirmedPlan = choice == 'wb:plan:approve' || choice == 'wb:plan:delegate'
                      ? question.text : '';
                  if (choice == 'wb:plan:pause') turn.planStatus = 'pause';
                  _planExpanded = false;
                });
              },
            ),
          ));
          if (hidden != true || !mounted || _active != turn || _stopping) return;
          final wait = Completer<void>();
          setState(() => _hiddenPlan = wait);
          await wait.future;
          if (mounted) setState(() {});
        }
        return;
      }
      await _showPermissionRoute(DialogRoute<void>(
        context: context,
        barrierDismissible: false,
        builder: (_) => QuestionDialog(
          questions: questions,
          send: (answers) async {
            if (!mounted || _active != turn || _stopping) return;
            await send(answers);
          },
        ),
      ));
    });
  }

  /// 回包给引擎：引擎只认 _codebuddy.ai/resolveInterruption，
  /// 且 sessionId / toolCallId / decision 三个字段缺一不可，缺了会抛
  /// "Invalid resolveInterruption params"，那一轮就再也不会继续。
  Future<void> _resolveInterruption({
    required String sessionId,
    required String toolCallId,
    required String interruptionId,
    required String decision,
    bool plan = false,
    Map<String, dynamic>? answers,
  }) async {
    if (toolCallId.isEmpty) throw StateError(tr.missingToolId);
    final params = <String, dynamic>{
      'sessionId': sessionId,
      'toolCallId': toolCallId,
      'interruptionId': interruptionId,
      'decision': decision,
      if (plan) '_wbPlan': true,
    };
    if (answers != null && answers.isNotEmpty) params['answers'] = answers;
    final response = await _bus.callAcp('_codebuddy.ai/resolveInterruption', params);
    if (response['resolved'] == false && response['queued'] != true) {
      throw StateError(tr.answerNotReceived);
    }
  }

  void _askPermission(Map<String, dynamic> u, String sessionId) {
    final interruptionId = (u['interruptionId'] ?? '').toString();
    final toolName = (u['toolName'] ?? '').toString();
    final reason = (u['reason'] ?? tr.permissionRequest).toString();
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

  double? _chatHeight;

  Widget _chatWithJump() {
    return Stack(
      fit: StackFit.expand,
      children: [
        LayoutBuilder(builder:(_,size){
          // Keyboard and draft rows change the viewport independently of stream events.
          if (_chatHeight!=size.maxHeight && _stickBottom) _toBottom();
          _chatHeight=size.maxHeight;
          return _chatView();
        }),
        if (!_stickBottom && _msgs.isNotEmpty)
          Positioned(
            bottom: 10,
            left: 0, right: 0,
            child: Center(
              child: FilledButton.tonalIcon(
                onPressed: () => _toBottom(force: true),
                icon: const Icon(Icons.arrow_downward, size: 16),
                label: Text(tr.jumpLatest),
              ),
            ),
          ),
      ],
    );
  }

  @override
  Widget build(BuildContext context) {
    Localizations.localeOf(context); // Rebuild in place on a language change, keeping the chat and draft.
    final usage = _contexts[_bus.sessionId];
    final available = MediaQuery.sizeOf(context).height - MediaQuery.viewInsetsOf(context).bottom -
        MediaQuery.paddingOf(context).vertical;
    final compact = available<550 || MediaQuery.viewInsetsOf(context).bottom>0;
    final canAct = _ready && !_busy && !_stopping && !_uploading;
    return Scaffold(
      drawer: _needLogin ? null : WorkBuddyDrawer(
        onSelect: _onMenuAction, canSignOut: _rest != null,
      ),
      body: SafeArea(
        child: Column(
          children: [
            if (!_needLogin) _topBar(),
            if (!_needLogin && !_starting && _err == null && _env['planReady'] == false)
              _planNotReadyBar(),
            if (_busy) _runIsland(),
            if (_busy && _hiddenPlan != null)
              TextButton.icon(onPressed: _stopping ? null : _restorePlan,
                icon: const Icon(Icons.fact_check_outlined), label: Text(tr.planWaiting)),
            if (_busy && _active?.analyzing == true)
              Padding(
                padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 3),
                child: Text(tr.planAnalysisNotice, style: TextStyle(color: Wb.dim, fontSize: 12)),
              ),
            if (_busy && _active?.planStatus == 'idle')
              Text(tr.planIdle, style: TextStyle(color: Wb.warn, fontSize: 12)),
            if (_busy && _planExpanded && _msgs.isNotEmpty)
              _planProgress(_msgs.last),
            if (_switching) const LinearProgressIndicator(minHeight: 2),
            if (!compact && usage != null && usage.visible && !_switching && !_starting &&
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
                          Text(_startupLabel(),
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
            if (!_needLogin && _sessionDeleted && !_switching)
              TextButton(onPressed: _openSession, child: Text(tr.deletedStartNew))
            else if (!_starting && !_needLogin && _err == null)
              _composer(compact, available),
          ],
        ),
      ),
    );
  }

  Future<void> _showSessions() async {
    final rest = _rest;
    if (rest == null || !_canChangeSession()) return;
    await wbSheet(context, tr.chats, SessionsPanel(
      rest: rest,
      currentId: _bus.sessionId,
      activity:_ownerId==null?null:_activity,
      onSave:_saveActivity,
      drafts:{..._drafts.keys,..._failedDrafts.keys,if(!_draft.isEmpty && _bus.sessionId!=null)_bus.sessionId!},
      onPick: _openSession,
      onDeleted: _onSessionDeleted,
    ));
  }

  Future<void> _showCommands() async {
    if (!_canChangeSession()) return;
    await wbSheet(context, tr.commandsAndSkills, CommandsPanel(
      commands: _commands,
      onRun: (name) {
        Navigator.pop(context);
        _runCommand(name);
      },
    ));
  }

  Future<void> _onMenuAction(MenuAction action) async {
    final rest = _rest;
    switch (action) {
      case MenuAction.newChat:
        await _openSession();
      case MenuAction.chats:
        await _showSessions();
      case MenuAction.skills:
        if (rest == null || !_canChangeSession()) return;
        var changed = false;
        var closed = false;
        await wbSheet(context, tr.skills, SkillsPanel(rest: rest, onChanged: () {
          changed = true;
          if (closed) _afterSkillsChange();
        }));
        closed = true;
        if (changed) _afterSkillsChange();
      case MenuAction.memory:
        await _openMemoryCenter();
      case MenuAction.commands:
        await _showCommands();
      case MenuAction.compact:
        await _compactContext();
      case MenuAction.chatLog:
        await _showActivity();
      case MenuAction.wirelessDebug:
        if (rest == null) return;
        await wbSheet(context, tr.wirelessDebug, AdbPanel(rest: rest));
      case MenuAction.virtualDisplay:
        if (rest == null) return;
        await wbSheet(context, tr.virtualDisplay, VscreenPanel(rest: rest));
      case MenuAction.connectors:
        if (rest == null || !_canChangeSession()) return;
        await wbSheet(context, tr.feishuConnector, ConnectorPanel(
          rest: rest,
          onEngineRestarted: () async {
            // Reconnect ACP to the current conversation, keeping its history.
            await _boot(reconnect: true);
            if (!_ready) throw StateError(tr.chatNotReconnected);
          },
        ));
      case MenuAction.systemPrompt:
        await wbSheet(context, tr.systemPrompt, const PromptPanel());
      case MenuAction.runtime:
        await wbSheet(context, tr.runtime, EnvPanel(
          env: _env,
          rest: rest,
          onRestart: _restartEngine,
          onEnv: (m) {
            if (mounted) setState(() => _env = m);
          },
        ));
      case MenuAction.reconnect:
        _retry();
      case MenuAction.usage:
        await wbSheet(context, tr.creditUsage, UsagePanel(
          usage: _usage.where((r) => r['owner'] == null || r['owner'] == _ownerId).toList(),
        ));
      case MenuAction.appearance:
        await wbSheet(context, tr.appearance, const AppearancePanel());
      case MenuAction.language:
        await showLanguagePicker(context);
      case MenuAction.signOut:
        await _signOut();
    }
  }

  /// 输入框上方那一条：左边当前模型（点开可切），右边本次会话消耗
  Future<void> _contextSheet() async {
    final pct = _contexts[_bus.sessionId]?.percent;
    final canAct = _ready && !_busy && !_stopping && !_uploading;
    final action = await showModalBottomSheet<String>(
      context: context,
      showDragHandle: true,
      isScrollControlled: true,
      backgroundColor: Wb.surface,
      builder: (ctx) => SafeArea(
        child: SingleChildScrollView(
          padding: const EdgeInsets.fromLTRB(18, 0, 18, 12),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            mainAxisSize: MainAxisSize.min,
            children: [
              Text(
                pct == null ? tr.contextDetails : tr.contextUsed(pct.toString()),
                style: TextStyle(fontWeight: FontWeight.bold, color: Wb.text),
              ),
              const SizedBox(height: 10),
              if (pct != null) LinearProgressIndicator(value: pct / 100, color: _contextColor(pct)),
              ListTile(
                contentPadding: EdgeInsets.zero,
                title: Text(
                  _sessionCredits > 0 ? tr.chatCredits(fmtCredits(_sessionCredits)) : tr.unknownUsage,
                ),
                subtitle: Text(tr.localBill),
                trailing: const Icon(Icons.receipt_long_outlined),
                onTap: () => Navigator.pop(ctx, 'activity'),
              ),
              ListTile(
                leading: const Icon(Icons.compress),
                title: Text(tr.compact),
                enabled: canAct && !_scopeConflict,
                onTap: () => Navigator.pop(ctx, 'compact'),
              ),
              ListTile(
                leading: const Icon(Icons.add_comment_outlined),
                title: Text(tr.newChat),
                enabled: canAct,
                onTap: () => Navigator.pop(ctx, 'new'),
              ),
            ],
          ),
        ),
      ),
    );
    if (!mounted) return;
    if (action == 'activity') await _showActivity();
    if (action == 'compact' && _canChangeSession()) await _compactContext();
    if (action == 'new' && _canChangeSession()) await _openSession();
  }

  Color _contextColor(int pct) => pct >= 90
      ? Wb.err
      : pct >= 70
      ? Wb.warn
      : Wb.accent;

  Widget _contextChip() {
    final pct = _contexts[_bus.sessionId]?.percent;
    final c = _contextColor(pct ?? 0);
    return Tooltip(
      message: tr.contextDetails,
      child: InkWell(
        key: const ValueKey('context-chip'),
        onTap: _contextSheet,
        borderRadius: BorderRadius.circular(8),
        child: Container(
          constraints: const BoxConstraints(minHeight: 32, maxWidth: 54),
          alignment: Alignment.center,
          padding: const EdgeInsets.symmetric(horizontal: 4),
          decoration: BoxDecoration(color: c.withValues(alpha: .09), borderRadius: BorderRadius.circular(8)),
          child: pct == null
              ? Icon(Icons.donut_small_outlined, size: 16, color: c)
              : FittedBox(
                  fit: BoxFit.scaleDown,
                  child: Text(
                    '$pct%',
                    style: TextStyle(fontWeight: FontWeight.w600, color: c, fontSize: 12),
                  ),
                ),
        ),
      ),
    );
  }

  Widget _statusRow(bool compact) => LayoutBuilder(
    builder: (_, constraints) => _statusContent(constraints.maxWidth,compact),
  );

  Widget _statusContent(double width,bool compact) {
    final rate = _models.isEmpty
        ? ''
        : _models
            .where((m) => (m['modelId'] ?? '').toString() == _modelId)
            .map(_modelRate)
            .firstWhere((e) => e.isNotEmpty, orElse: () => '');
    return Padding(
      padding: EdgeInsets.only(bottom: compact ? 2 : 6),
      child: Row(
        children: [
          Expanded(
            child: PressScale(
              scale: .97, enabled: _ready,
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
                      if (width >= 390 && !compact) ...[
                        Icon(Icons.auto_awesome, size: 12, color: Wb.accent),
                        const SizedBox(width: 5),
                      ],
                      Flexible(
                        child: Text(_modelName,
                            maxLines: 1, overflow: TextOverflow.ellipsis,
                            style: TextStyle(color: Wb.accent, fontSize: 11.5, fontWeight: FontWeight.w500)),
                      ),
                      if (!compact && rate.isNotEmpty)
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
          ),
          const SizedBox(width: 6),
          ConstrainedBox(constraints: BoxConstraints(maxWidth: width * .30),
              child: PressScale(enabled: _ready, child: _modeChip())),
          const SizedBox(width:5),
          PressScale(child: _contextChip()),
          if (!compact && _sessionCredits > 0)
            Padding(
              padding: const EdgeInsets.only(left: 6),
              child: ConstrainedBox(
                constraints: BoxConstraints(maxWidth: width * .22),
                child: Text(tr.chatCredits((fmtCredits(_sessionCredits)).toString()), maxLines: 2,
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
    final cn = modeLabels[raw] ?? raw;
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
      tr.modelSettings,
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
          .showSnackBar(SnackBar(content: Text(tr.modelListMissing)));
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
                  Flexible(child: Text(tr.chooseModel,
                      style: TextStyle(
                          color: Wb.text, fontSize: 14, fontWeight: FontWeight.w600))),
                  const Spacer(),
                  Flexible(child:Text(tr.availableCount(_models.length.toString()),
                      style: TextStyle(color: Wb.dim, fontSize: 10.5))),
                ],
              ),
            ),
            if(_sessionCredits>0) InkWell(onTap:_showActivity,
              child:Text(tr.chatCredits(fmtCredits(_sessionCredits)),style:TextStyle(color:Wb.accent,fontSize:12))),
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
                    if (meta['supportsImages'] == true) tr.images,
                    if (meta['supportsReasoning'] == true) tr.reasoning,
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
          .showSnackBar(SnackBar(content: Text(tr.switchFailed(e.toString()))));
    }
  }

  Widget _topBar() {
    final canCreate = _ready && !_busy && !_uploading && !_stopping;
    return Container(
      height: 48,
      padding: const EdgeInsets.symmetric(horizontal: 6),
      child: Row(
        children: [
          Builder(
            builder: (c) => PressScale(
              child: IconButton(
                onPressed: () => Scaffold.of(c).openDrawer(),
                icon: Icon(Icons.menu, size: 20, color: Wb.dim),
                tooltip: tr.menu,
                padding: EdgeInsets.zero,
              ),
            ),
          ),
          const SizedBox(width: 2),
          Expanded(
            child: LayoutBuilder(builder: (_, bar) {
              return Row(
                children: [
                  Expanded(
                    child: LayoutBuilder(builder: (_, box) {
                      if (box.maxWidth < 66) {
                        return Align(
                          alignment: AlignmentDirectional.centerStart,
                          child: Icon(Icons.auto_awesome, size: 20, color: Wb.accent, semanticLabel: 'WorkBuddy'),
                        );
                      }
                      return FittedBox(
                        fit: BoxFit.scaleDown,
                        alignment: AlignmentDirectional.centerStart,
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
                  ConstrainedBox(
                    constraints: BoxConstraints(maxWidth: bar.maxWidth * .82),
                    child: FittedBox(fit: BoxFit.scaleDown, child: _segmented()),
                  ),
                ],
              );
            }),
          ),
          PressScale(
            enabled: canCreate,
            child: IconButton(
              onPressed: canCreate ? _openSession : null,
              icon: const Icon(Icons.add_comment_outlined, size: 20),
              color: Wb.dim,
              tooltip: tr.newChat,
            ),
          ),
        ],
      ),
    );
  }

  Widget _segmented() {
    final animated = !MediaQuery.disableAnimationsOf(context);
    Widget item(String label, bool isTimeline) {
      final selected = _trajectory == isTimeline;
      return Expanded(
        child: Semantics(
          selected: selected,
          button: true,
          child: PressScale(
            child: InkWell(
              borderRadius: BorderRadius.circular(9),
              onTap: () {
                setState(() => _trajectory = isTimeline);
                if (!isTimeline) _toBottom();
              },
              child: Padding(
                padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
                child: Text(label, textAlign: TextAlign.center, style: TextStyle(
                  color: selected ? Wb.text : Wb.dim, fontSize: 12, height: 1.4,
                  fontWeight: FontWeight.w600,
                )),
              ),
            ),
          ),
        ),
      );
    }

    return Container(
      padding: const EdgeInsets.all(3),
      decoration: BoxDecoration(
        color: Wb.surfaceHi,
        borderRadius: BorderRadius.circular(12),
      ),
      child: Stack(children: [
        Positioned.fill(
          child: AnimatedAlign(
            alignment: _trajectory ? Alignment.centerRight : Alignment.centerLeft,
            duration: animated ? const Duration(milliseconds: 265) : Duration.zero,
            curve: Curves.easeOutBack,
            child: FractionallySizedBox(
              widthFactor: .5,
              heightFactor: 1,
              child: DecoratedBox(
                decoration: BoxDecoration(
                  color: Wb.isDark ? Wb.accentSoft : Wb.c0,
                  borderRadius: BorderRadius.circular(9),
                  boxShadow: const [BoxShadow(
                    color: Color(0x14000000), offset: Offset(0, 1), blurRadius: 3,
                  )],
                ),
              ),
            ),
          ),
        ),
        IntrinsicWidth(
          child: Row(children: [item(tr.chat, false), item(tr.timeline, true)]),
        ),
      ]),
    );
  }

  /// 计划确认钩子未就绪：保留聊天与历史，暂停工具调用，提供重试入口。
  Widget _planNotReadyBar() {
    return Container(
      margin: const EdgeInsets.fromLTRB(12, 4, 12, 4),
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 5),
      decoration: BoxDecoration(
        color: Wb.err.withValues(alpha: 0.10),
        borderRadius: BorderRadius.circular(Wb.r12),
        border: Border.all(color: Wb.err.withValues(alpha: 0.55)),
      ),
      child: Row(
        children: [
          Icon(Icons.gpp_maybe_outlined, size: 16, color: Wb.err),
          const SizedBox(width: 8),
          Expanded(
            child: Text(tr.planNotReady,
                style: TextStyle(color: Wb.err, fontSize: 12, height: 1.35)),
          ),
          TextButton(
            onPressed: _repairPlan,
            style: TextButton.styleFrom(
              padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 2),
              minimumSize: const Size(0, 30),
            ),
            child: Text(tr.planRetry, style: const TextStyle(fontSize: 12)),
          ),
        ],
      ),
    );
  }

  Future<void> _repairPlan() async {
    try {
      await _native.invokeMethod<bool>('repairPlan');
    } catch (_) {}
    await _refreshEnvLive();
  }

  Future<void> _refreshEnvLive() async {
    final rest = _rest;
    if (rest == null) return;
    try {
      final live = await rest.envJson().timeout(const Duration(seconds: 3));
      if (mounted && rest == _rest) setState(() => _env = {..._env, ...live});
    } catch (_) {}
  }

  String _holdLabel(String reason) => switch (reason) {
    'tools' => tr.planHeldTools,
    'credits' => tr.planHeldCredits,
    'failures' => tr.planHeldFailures,
    'redirect' => tr.planChangeHint,
    _ => tr.planPaused,
  };

  Widget _pauseSummary(Msg m) {
    final report = m.pauseReport!;
    final repeated = m.planStatus == 'failures';
    final count = report['count'];
    final tool = report['tool'] ?? m.tools.where((t) => t.failed).lastOrNull?.displayName ?? tr.tool;
    final diagnostic = report['diagnostic'];
    final recent = m.tools.reversed.where((t) => t.done && !t.failed && !t.stopped &&
        !t.isDiscovery && t.name != 'AskUserQuestion').take(3).toList().reversed;
    final hint = switch (report['cause']) {
      'permission' => tr.pausePermission,
      'missing' => tr.pauseMissing,
      'space' => tr.pauseSpace,
      'timeout' => tr.pauseTimeout,
      'network' => tr.pauseNetwork,
      'memory' => tr.pauseMemory,
      'dependency' => tr.pauseDependency,
      'compile' => tr.pauseCompile,
      'build' => tr.pauseBuild,
      _ => tr.pauseUnknown,
    };
    return Container(
      width: double.infinity,
      margin: const EdgeInsets.only(top: 8, bottom: 4),
      padding: const EdgeInsets.all(12),
      decoration: BoxDecoration(
        color: Wb.warn.withValues(alpha: .07),
        borderRadius: BorderRadius.circular(10),
        border: Border.all(color: Wb.warn.withValues(alpha: .32)),
      ),
      child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
        Row(children: [
          Icon(Icons.pause_circle_outline, size: 18, color: Wb.warn),
          const SizedBox(width: 6),
          Expanded(child: Text(tr.pauseReport, style: TextStyle(fontWeight: FontWeight.bold, color: Wb.text))),
        ]),
        const SizedBox(height: 6),
        Text(repeated && count != null ? tr.pauseRepeated(tool.toString(), '$count') : _holdLabel(m.planStatus),
            style: TextStyle(color: Wb.text, height: 1.45)),
        if (repeated && !m.receivedAnalysis) Text(tr.planAnalysisEmpty,
            style: TextStyle(color: Wb.dim, fontSize: 13)),
        if (repeated && !m.receivedAnalysis) Text([if (diagnostic != null) diagnostic, hint].join(' · '),
            style: TextStyle(color: Wb.text, height: 1.45)),
        if (!repeated && count is num && report['limit'] is num)
          Text('${fmtCredits(count.toDouble())} / ${fmtCredits((report['limit'] as num).toDouble())}'),
        const SizedBox(height: 5),
        if (report['done'] != null && report['failed'] != null && report['pending'] != null)
          Text(tr.pauseBreakdown('${report['done']}', '${report['failed']}', '${report['pending']}'),
              style: TextStyle(color: Wb.dim, fontSize: 13))
        else if (m.tools.isNotEmpty) _planStats(m),
        for (final item in recent)
          Text('${tr.completed} · ${item.displayName}', maxLines: 2, overflow: TextOverflow.ellipsis,
              style: TextStyle(color: Wb.dim, fontSize: 13)),
        Text(m.failed ? tr.pauseUnconfirmed : tr.pauseKept,
            style: TextStyle(color: m.failed ? Wb.err : Wb.dim, fontSize: 13)),
        if (repeated && !m.receivedAnalysis && !_busy && _msgs.lastOrNull == m && !m.failed)
          ValueListenableBuilder<TextEditingValue>(
            valueListenable: _input,
            builder: (_, value, child) => value.text.isEmpty && _attach.isEmpty
                ? child! : const SizedBox.shrink(),
            child: TextButton.icon(
              onPressed: !_ready || _uploading ? null : () {
                if (!_draft.isEmpty) return;
                final details = [tool, if (diagnostic != null) diagnostic].join(' · ');
                final question = '$details\n$hint\n${tr.pauseRequest}';
                _input.value = TextEditingValue(text: question,
                    selection: TextSelection.collapsed(offset: question.length));
                _composeFocus.requestFocus();
              },
              icon: const Icon(Icons.edit_note, size: 18),
              label: Text(tr.pauseDraft),
            ),
          ),
      ]),
    );
  }

  Widget _planReview(Msg m) {
    final paused = !m.failed && (m.stopped || m.planStatus.isNotEmpty);
    final plan = m.confirmedPlan.isNotEmpty ? m.confirmedPlan : m.proposedPlan;
    return Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
      if (m.pauseReport != null) _pauseSummary(m)
      else if (paused) Text(_holdLabel(m.planStatus), style: TextStyle(color:Wb.warn,fontSize:13)),
      if (plan.isNotEmpty || m.tools.isNotEmpty) ...[
        TextButton.icon(
          onPressed: () => setState(() => m.reviewOpen = !m.reviewOpen),
          icon: Icon(m.reviewOpen ? Icons.expand_less : Icons.fact_check_outlined, size:16),
          label: Text(tr.planReview),
        ),
        if (m.reviewOpen) ...[
          if (plan.isNotEmpty) SelectableText('${tr.planProposed}\n$plan',
              style: TextStyle(fontSize:13, height:1.45, color:Wb.text)),
          _planStats(m),
          for (final tool in m.tools.where((t) => !t.isDiscovery && t.name != 'AskUserQuestion'))
            Text('${tool.state(m)} · ${tool.displayName}',
                maxLines: 2, overflow: TextOverflow.ellipsis,
                style: TextStyle(fontSize: 12, color: tool.color)),
        ],
      ],
      if (paused && !_busy && _msgs.lastOrNull == m)
        Wrap(children:[
          TextButton.icon(
            icon: const Icon(Icons.play_arrow, size:16),
            onPressed: !_ready || _uploading ? null : () => _sendText(tr.planResumeText, isCmd: true, resumeLimits: m.limits),
            label: Text(tr.planResume),
          ),
          OutlinedButton.icon(
            onPressed: () => _editDirection(m),
            icon: const Icon(Icons.edit_note, size: 18),
            label: Text(tr.planChange),
          ),
        ]),
    ]);
  }

  Widget _planStats(Msg bot) {
    final items = bot.tools.where((t) => !t.isDiscovery && t.name != 'AskUserQuestion').toList();
    final done = items.where((t) => t.done && !t.failed && !t.stopped).length;
    final fail = items.where((t) => t.failed).length;
    return Text([
      '${tr.planCheckpoint}  $done / $fail / ${items.length-done-fail}',
      if (bot.credits != null) tr.turnCredits(fmtCredits(bot.credits!)),
    ].join('  ·  '),style:TextStyle(fontSize:12,height:1.5,color:Wb.dim));
  }

  Widget _planProgress(Msg bot) {
    return Container(
      width: double.infinity,
      margin: const EdgeInsets.fromLTRB(12, 0, 12, 6),
      padding: const EdgeInsets.symmetric(horizontal:10,vertical:4),
      decoration: BoxDecoration(color: Wb.surfaceHi, borderRadius: BorderRadius.circular(12)),
      constraints: BoxConstraints(maxHeight: MediaQuery.sizeOf(context).height * .24),
      child: SingleChildScrollView(
        child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
          Wrap(crossAxisAlignment:WrapCrossAlignment.center,children:[
            TextButton.icon(
              icon:const Icon(Icons.edit_note, size:18),
              onPressed: _stopping ? null : () => _interruptPlan(true),label:Text(tr.planChange)),
            if (bot.limits?.readOnly == true)
              Text(tr.planReadOnly,style:TextStyle(color:Wb.accent,fontSize:12)),
          ]),
          _planStats(bot),
          if (bot.limits case final limits?) ...[
            if ((int.tryParse(limits.calls) ?? 0) > 0)
              Text('${tr.planCallCap}  ${bot.tools.where((t) => t.name != 'AskUserQuestion').length} / ${limits.calls}',
                  style: TextStyle(fontSize: 12, color: Wb.dim)),
            if ((double.tryParse(limits.credits) ?? 0) > 0)
              Text('${tr.planCreditCap}  ${limits.credits}', style: TextStyle(fontSize: 12, color: Wb.dim)),
            if (limits.readOnly && limits.dir.isNotEmpty)
              Text(limits.dir, style: TextStyle(fontSize: 12, color: Wb.dim)),
          ],
          for (final tool in bot.tools.reversed.take(3))
            Text('${tool.state(bot)} · ${tool.displayName}', maxLines: 1, overflow: TextOverflow.ellipsis,
                style: TextStyle(fontSize: 12, color: tool.color)),
          if (bot.confirmedPlan.isNotEmpty) ...[
            Divider(color: Wb.line),
            Text(bot.confirmedPlan, style: TextStyle(color: Wb.text, fontSize: 12.5, height: 1.45)),
          ],
        ]),
      ),
    );
  }

  /// 运行岛：顶部胶囊，跑的时候才出现
  Widget _runIsland() {
    final bot = _msgs.isEmpty ? null : _msgs.last;
    final steps = bot?.tools.length ?? 0;
    return Container(
      margin: const EdgeInsets.fromLTRB(12, 0, 12, 4),
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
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
          Expanded(
            flex: 3,
            child: Tooltip(
              message: _islandText(steps),
              child: Text(
                _islandText(steps),
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                style: TextStyle(color: Wb.text, fontSize: 12),
              ),
            ),
          ),
          if (bot != null)
            IconButton(
              tooltip: tr.planProgress,
              visualDensity: VisualDensity.compact,
              iconSize: 18,
              icon: Icon(_planExpanded ? Icons.expand_less : Icons.fact_check_outlined, color: Wb.accent),
              onPressed: () => setState(() => _planExpanded = !_planExpanded),
            ),
          if (bot?.t0 != null)
            Expanded(
              flex: 2,
              child: Padding(
                padding: const EdgeInsets.symmetric(horizontal: 5),
                child: Align(
                  alignment: Alignment.centerRight,
                  widthFactor: 1,
                  heightFactor: 1,
                  child: TaskClock(key: ObjectKey(bot), started: bot!.t0!, last: bot.lastProgress ?? bot.t0!),
                ),
              ),
            ),
          IconButton(
            visualDensity: VisualDensity.compact,
            tooltip: tr.planPauseRun,
            icon: Icon(Icons.pause_rounded, color: Wb.accent, size: 20),
            onPressed: _stopping ? null : () => _interruptPlan(false),
          ),
          GestureDetector(
            onTap: _stopping ? null : _stop,
            child: Container(
              padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
              decoration: BoxDecoration(
                color: Wb.surface,
                borderRadius: BorderRadius.circular(7),
                border: Border.all(color: Wb.line),
              ),
              child: Text(tr.stop, style: TextStyle(color: Wb.dim, fontSize: 12)),
            ),
          ),
        ],
      ),
    );
  }

  String _islandText(int steps) {
    final bot = _msgs.isEmpty ? null : _msgs.last;
    final thinking = (bot?.text ?? '').isEmpty;
    if (_stopping) return tr.stopping;
    if (bot?.analyzing == true) return tr.planAnalyzing;
    if (bot?.manualCompact == true) return tr.compacting;
    if (steps == 0 || bot!.tools.every((tool) => tool.done)) {
      return thinking ? tr.thinking : tr.writing;
    }
    final current = bot.tools.lastWhere((tool) => !tool.done);
    final name = current.displayName.replaceAll(RegExp(r'\s+'), ' ').trim();
    return name.isEmpty
        ? tr.stepRunning(steps.toString())
        : tr.taskStep((bot.tools.indexOf(current) + 1).toString(), name);
  }

  void _readLoginOptions(Map<String, dynamic> status) {
    final methods = status['loginMethods'];
    if (methods is List) {
      _loginMethods = methods.whereType<Map>().map((e) => Map<String, dynamic>.from(e)).toList();
    }
    _loginErr = (status['loginError'] ?? '').toString();
  }

  void _showLogin({required bool expired, bool renew = false,
      Map<String, dynamic> status = const {}, bool signedOut = false}) {
    if (!mounted || _needLogin || _busy) return;
    unawaited(syncPromptAccount(''));
    _loginTimer?.cancel();
    _memTimer?.cancel();
    _memSeq++;
    _authEpoch++;
    _composeFocus.unfocus();
    // Close account-specific sheets before hiding the conversation.
    Navigator.of(context).popUntil((route) => route.isFirst);
    setState(() {
      _needLogin = true;
      _expired = expired;
      _renewCredentials = renew;
      _err = null;
      _pendingReconnect = false;
      _loginHost = '';
      _loginMethods = const [];
      _readLoginOptions(status);
      _loginLabel = () => signedOut ? tr.signedOutHint : '';
    });
  }

  Future<void> _checkExpiry() async {
    final rest = _rest;
    final epoch = _authEpoch;
    if (rest == null || _needLogin) return;
    try {
      final status = await rest.accountStatus().timeout(const Duration(seconds: 5));
      if (!mounted || rest != _rest || epoch != _authEpoch || _switching || _busy) return;
      if (status['authenticated'] == false) _showLogin(status: status, expired: true);
    } catch (_) {
      // Engine downtime, gateway rejections and timeouts do not prove expiry.
    }
  }

  void _clearAccountView() {
    _memTimer?.cancel();
    _memSeq++;
    _ownerId = null;
    _env = {..._env, 'acpSession': null};
    _activity.restore(null);
    _sessionCredits = 0;
    _costs.clear();
    _contexts.clear();
    _drafts.clear();
    _failedDrafts.clear();
    _inFlight = null;
    _msgs.clear();
    _trajectory = false;
    _sessionDeleted = false;
    _lastToolCallId = '';
    _activeUserText = '';
    _lastTurnInfo = null;
    _scopeConflict = false;
    _memEnabled = false;
    _mem.reset();
    _recentLearn.clear();
    _projectId = '';
    _projectName = '';
    _projects = const [];
    _loadDraft(null);
    _modelId = '';
    _models = const [];
    _commands = const [];
    _configOptions = const [];
    _cfgValues.clear();
  }

  Future<void> _signOut() async {
    final rest = _rest;
    if (rest == null || !_canChangeSession()) return;
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: Text(tr.signOutTitle),
        content: Text(tr.signOutBody),
        actions: [
          TextButton(onPressed: () => Navigator.pop(ctx), child: Text(tr.cancel)),
          FilledButton(onPressed: () => Navigator.pop(ctx, true), child: Text(tr.signOut)),
        ],
      ),
    );
    if (!mounted || confirmed != true || rest != _rest || !_canChangeSession()) return;
    setState(() => _switching = true);
    _authEpoch++;
    try {
      final status = await rest.accountLogout().timeout(const Duration(seconds: 12));
      await _bus.forgetSession();
      await kvSet('auth.signedIn', '0');
      if (!mounted) return;
      _clearAccountView();
      _showLogin(expired: false, signedOut: true, status: status);
    } catch (_) {
      if (mounted) _notice(tr.signOutFailed);
    } finally {
      if (mounted) setState(() => _switching = false);
    }
  }

  static Map<String, String> get _siteNames => {
    'internal': tr.wechatLogin,
    'external': 'Google / GitHub',
    'selfhosted': tr.companyLogin,
    'iOA': 'iOA',
  };
  static Map<String, String> get _siteHint => {
    'internal': tr.chinaAccount,
    'external': tr.internationalAccount,
    'selfhosted': tr.enterpriseDomain,
    'iOA': tr.tencentOnly,
  };

  Widget _loginView() {
    // 站点以引擎返回的 loginMethods 为准；拿不到时才退回内置四个
    final sites = _loginMethods.isNotEmpty
        ? _loginMethods.map((m) => (m['id'] ?? '').toString()).where((e) => e.isNotEmpty).toList()
        : _siteNames.keys.toList();
    // 选中的站点不在引擎列表里（或还没拿到），默认第一个
    final sel = sites.contains(_loginSite) ? _loginSite : (sites.isEmpty ? 'internal' : sites.first);

    Widget line(String k, String v, {Color? c}) => Padding(
          padding: const EdgeInsets.only(top: 4),
          child: Text('$k${tr.labelSeparator}$v',
              style: TextStyle(color: c ?? Wb.dim, fontSize: 10.5, height: 1.5)),
        );

    return ListView(
      padding: const EdgeInsets.fromLTRB(20, 4, 20, 20),
      children: [
        Align(
          alignment: AlignmentDirectional.centerEnd,
          child: TextButton.icon(
            key: const ValueKey('login-language'),
            onPressed: () => showLanguagePicker(context),
            icon: const Icon(Icons.translate, size: 18),
            label: Text(AppLanguages.names[languages.locale.languageCode]!),
          ),
        ),
        if (_expired) ...[
          Semantics(
            liveRegion: true,
            child: Text(tr.accountExpired, textAlign: TextAlign.center,
                style: TextStyle(color: Wb.warn, fontWeight: FontWeight.w600)),
          ),
          const SizedBox(height: 12),
        ],
        Center(child: Icon(Icons.auto_awesome, color: Wb.accent, size: 30)),
        const SizedBox(height: 14),
        Center(
          child: Text(tr.loginTitle,
              style: TextStyle(color: Wb.text, fontSize: 16, fontWeight: FontWeight.w600)),
        ),
        const SizedBox(height: 8),
        Center(
          child: Text(tr.loginHint,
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
                    child: Text(_siteNames[id] ?? id,
                        style: const TextStyle(fontSize: 13, fontWeight: FontWeight.w500)),
                  ),
                  const SizedBox(width: 8),
                  Flexible(child: Text(_siteHint[id] ?? '', textAlign: TextAlign.end,
                      style: TextStyle(color: Wb.dim, fontSize: 10.5))),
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
          child: Text(_loginBusy ? tr.openingSignIn : _expired ? tr.signInAgain : tr.signInHere),
        ),
        const SizedBox(height: 6),
        TextButton(
          onPressed: _loginBusy ? null : () => _startLogin(sel, external: true),
          child: Text(tr.browserSignIn, style: TextStyle(fontSize: 11.5)),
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
              Text(tr.diagnostics, style: TextStyle(color: Wb.text, fontSize: 11, fontWeight: FontWeight.w600)),
              line(tr.selectedSite, '$sel · ${_siteNames[sel] ?? sel}'),
              if (_loginHost.isNotEmpty) line(tr.loginDomain, _loginHost),
              if (_loginMethods.isNotEmpty)
                line(tr.supportedSites,
                    _loginMethods.map((m) => '${_siteNames[(m['id'] ?? '').toString()] ?? m['id']}').join(tr.listSeparator)),
              if (_loginErr.isNotEmpty)
                line(tr.engineError, _loginErr, c: Wb.warn),
            ],
          ),
        ),
        const SizedBox(height: 8),
        TextButton(
          onPressed: _loginBusy || _renewCredentials ? null : () => _checkLoginOnce(manual: true),
          child: Text(tr.signedInReconnect, style: TextStyle(fontSize: 12)),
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
    if (rest == null || !_needLogin || _loginBusy || _checkingLogin) return;
    _loginTimer?.cancel();
    setState(() {
      _loginSite = site;
      _loginBusy = true;
      _loginHost = '';
      _loginLabel = () => tr.gettingSignInLink;
      _loginErr = '';
    });
    try {
      // A rejected token may still appear authenticated in the engine cache.
      // Never accept that cached identity as a successful browser sign-in.
      if (_renewCredentials) {
        final status = await rest.accountStatus().timeout(const Duration(seconds: 5));
        if (status['authenticated'] != false) {
          await rest.accountLogout().timeout(const Duration(seconds: 12));
        }
        if (!mounted || !_needLogin) return;
        _renewCredentials = false;
      }
      final d = await rest.accountLogin(site).timeout(const Duration(seconds: 15));
      if (!mounted || !_needLogin) return;
      final url = (d['authUrl'] ?? '').toString();
      if (url.isEmpty) {
        setState(() => _loginLabel = () =>
            tr.missingLoginUrl((d['loginError'] ?? tr.emptyAuthUrl).toString()));
        return;
      }
      try {
        final u = Uri.parse(url);
        _loginHost = u.host;
      } catch (_) {}

      if (external) {
        await _native.invokeMethod('openUrl', {'url': url});
        if (!mounted || !_needLogin) return;
        setState(() => _loginLabel = () => tr.finishBrowserLogin);
      } else {
        final outcome = await _native.invokeMethod<String>('openLogin', {'url': url});
        if (!mounted || !_needLogin) return;
        setState(() => _loginLabel = () => tr.checkingSignIn);
        // Closing the page can race with a successful authorization.
        await _checkLoginOnce();
        if (!mounted || !_needLogin) return;
        if (outcome != 'authenticated') {
          setState(() => _loginLabel = () => switch (outcome) {
            'timeout' => tr.loginTimedOut,
            'offline' => tr.connectionTimeout,
            'failed' => tr.loginRejected,
            _ => tr.loginCancelled,
          });
          return;
        }
      }
      if (mounted && _needLogin) _pollLogin();
    } catch (e) {
      if (mounted) setState(() => _loginLabel = () => tr.signInFailed(_pretty(e)));
    } finally {
      if (mounted) setState(() => _loginBusy = false);
    }
  }

  Future<void> _checkLoginOnce({bool manual = false, bool waiting = false}) async {
    final rest = _rest;
    if (rest == null || _checkingLogin || _renewCredentials || !_needLogin) return;
    _checkingLogin = true;
    final epoch = _authEpoch;
    try {
      final st = await rest.accountStatus().timeout(const Duration(seconds: 5));
      if (!mounted || !_needLogin || epoch != _authEpoch || rest != _rest) return;
      if (st['authenticated'] != true) {
        setState(() {
          _readLoginOptions(st);
          if (manual) _loginLabel = () => tr.notSignedInYet;
          if (waiting) {
            _loginLabel = () => tr.waitingForSignIn(
                _loginErr.isEmpty ? '' : '${tr.labelSeparator}$_loginErr');
          }
        });
        return;
      }
      final account = st['account'];
      final uid = account is Map ? (account['userId'] ?? '').toString() : '';
      String? owner;
      if (_ownerId != null && uid.isNotEmpty) {
        try {
          owner = await MemApi.ownerId(uid);
        } catch (_) {
          // A missing local identity must not block login or restore old data.
        }
      }
      if (!mounted || !_needLogin || epoch != _authEpoch) return;
      // Resume drafts and the native session only for the verified same account.
      if (_ownerId == null || _ownerId != owner || _sessionDeleted) {
        if (_bus.sessionId != null || (_env['acpSession'] ?? '').toString().isNotEmpty) {
          await _bus.forgetSession();
        }
        if (!mounted) return;
        _clearAccountView();
      }
      _loginTimer?.cancel();
      _authEpoch++;
      setState(() {
        _needLogin = false;
        _expired = false;
        _loginLabel = () => '';
      });
      await _boot();
    } catch (e) {
      if (mounted && _needLogin && manual) {
        setState(() => _loginLabel = () => tr.signInFailed(_pretty(e)));
      }
    } finally {
      _checkingLogin = false;
    }
  }

  void _pollLogin() {
    _loginTimer?.cancel();
    _loginTimer = Timer.periodic(const Duration(seconds: 3), (t) async {
      await _checkLoginOnce(waiting: t.tick % 5 == 0);
      if (t.isActive && t.tick >= 100) {
        t.cancel();
        if (mounted && _needLogin) {
          setState(() => _loginLabel = () => tr.loginTimedOut);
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
            Text(tr.emptyChatTitle, textAlign: TextAlign.center,
                style: TextStyle(color: Wb.text, fontWeight: FontWeight.w600, fontSize: 19)),
            const SizedBox(height: 16),
            Wrap(
              spacing: 10, runSpacing: 6, alignment: WrapAlignment.center,
              children: [
                PressScale(
                  enabled: _ready && !_uploading,
                  scale: .96,
                  child: OutlinedButton.icon(
                    onPressed: _ready && !_uploading ? _showSessions : null,
                    style: OutlinedButton.styleFrom(side: BorderSide(color: Wb.line)),
                    icon: const Icon(Icons.history, size: 17),
                    label: Text(tr.chatHistory, style: TextStyle(fontSize: 13)),
                  ),
                ),
                PressScale(
                  enabled: _ready && !_uploading,
                  scale: .96,
                  child: OutlinedButton.icon(
                    onPressed: _ready && !_uploading ? _showCommands : null,
                    style: OutlinedButton.styleFrom(side: BorderSide(color: Wb.line)),
                    icon: const Icon(Icons.terminal, size: 17),
                    label: Text(tr.viewCommands, style: TextStyle(fontSize: 13)),
                  ),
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
                Row(mainAxisSize: MainAxisSize.min, crossAxisAlignment: CrossAxisAlignment.center, children: [
                  Flexible(child: SelectableText(m.text,
                    contextMenuBuilder:(ctx,state)=>selectionToolbar(ctx,state,
                      (text)=>_rememberFromMessage(m,text),()=>_messageMenu(m)),
                    style: TextStyle(color: Wb.text, fontSize: 14, height: 1.55))),
                  _messageButton(m),
                ]),
                if (m.memoryRefs.isNotEmpty)
                  Padding(
                    padding: const EdgeInsets.only(top: 5),
                    child: InkWell(
                      onTap: () => _showMemRefsOfMessage(m),
                      child: Text(
                        tr.memoriesUsed(m.memoryRefs.length.toString(), refTokens.toString()),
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
          if (!m.streaming && (m.confirmedPlan.isNotEmpty || m.proposedPlan.isNotEmpty ||
              m.planStatus.isNotEmpty || m.stopped)) _planReview(m),
          if (m.text.isEmpty && !m.streaming && m.pauseReport == null)
            Text(
                m.stopped ? tr.stopped : m.isSummary
                    ? tr.compactedNote
                    : m.isCmd
                        ? tr.localCommandDone
                        : tr.noResponse,
                style: TextStyle(
                    color: m.isSummary || m.isCmd ? Wb.ok : Wb.dim, fontSize: 13)),
          if (!m.streaming) Row(children:[
            Expanded(child:_footLine(m)),
            if(m.receipt!=null) IconButton(
              tooltip: tr.memoryReceipt, visualDensity:VisualDensity.compact,
              icon: Icon(Icons.psychology_outlined, size:18, color:Wb.accent),
              onPressed:()=>_viewReceipt(m.receipt!)),
            if (m.text.isNotEmpty) _messageButton(m),
          ]),
          if (m.failed && m == _msgs.last && !_busy)
            TextButton.icon(
              onPressed: _ready && !_uploading ? _retry : null,
              icon: const Icon(Icons.refresh, size: 16),
              label: Text(tr.reconnectEngine),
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
    final body = MessageSelection(
      remember:(text)=>_rememberFromMessage(m,text),
      menu:()=>_messageMenu(m),
      child:_mdBody(m),
    );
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
        title: Text(tr.answerLength(text.length.toString()),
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
      return SelectableText(text, style: plainStyle,
        contextMenuBuilder:(ctx,state)=>selectionToolbar(ctx,state,
          (part)=>_rememberFromMessage(m,part),()=>_messageMenu(m)));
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
            Text(tr.thoughtLength(n.toString()),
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
    final status = running ? tr.runningStepsLeft(pending.toString())
        : stopped ? tr.stopped : pending > 0 ? tr.unfinished : complete ? tr.completed : '';
    final label = [
      if (status.isNotEmpty) status,
      tr.toolCallCount(m.tools.length.toString()),
      if (m.tools.any((t) => t.isMemory)) tr.localMemory,
      if (failed > 0) tr.failureCount(failed.toString()),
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
                    child: Text('${t.state(m)} · ${t.displayName}',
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
    if (m.ms <= 0 && !m.stopped && m.credits == null) return const SizedBox.shrink();
    final s = m.ms / 1000;
    final cost = s < 10 ? s.toStringAsFixed(1) : s.round().toString();
    return Padding(
      padding: const EdgeInsets.only(top: 8),
      child: Text(
          [
            if (m.stopped && m.text.isNotEmpty) tr.stopped,
            if (m.ms > 0) tr.secondsShort(cost.toString()),
            if (!m.replayed) tr.stepCount(m.tools.length.toString()),
            if (m.credits != null) tr.turnCredits(fmtCredits(m.credits!)),
            if (m.percent != null) tr.contextPercent(m.percent.toString()),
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
        rows.add(_step(tr.reasoning, tr.charCount(m.thoughts.length.toString()), Wb.dim));
      }
      for (var i = 0; i < m.tools.length; i++) {
        final t = m.tools[i];
        rows.add(_step(tr.stepNumber((i + 1).toString()), '${t.state(m)} · ${t.displayName}', t.color));
      }
      if (m.pauseReport != null && !m.streaming) {
        rows.add(_pauseSummary(m));
      } else if (m.text.isNotEmpty || m.isSummary || m.stopped) {
        final state = m.stopped ? tr.stopped : m.streaming ? tr.streaming : m.failed ? tr.interrupted : tr.completed;
        final label = m.isSummary ? tr.contextCompacted : m.stopped && m.text.isEmpty ? tr.stopped : tr.charsAndState(m.text.length.toString(), state);
        rows.add(_step(tr.reply, label, m.failed ? Wb.err : m.stopped ? Wb.dim : Wb.accent));
      }
    }
    if (rows.isEmpty) {
      return Center(
          child: Text(tr.noSteps, style: TextStyle(color: Wb.dim, fontSize: 13)));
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
            Text(tr.engineOffline(_err.toString()),
                textAlign: TextAlign.center,
                style: TextStyle(color: Wb.dim, fontSize: 12.5, height: 1.6)),
            const SizedBox(height: 16),
            OutlinedButton(onPressed: _retry, child: Text(tr.retry)),
            if (_rest != null && _bus.sessionId != null)
              TextButton(onPressed: _switching ? null : _openSession,
                  child: Text(tr.startAnotherChat)),
          ],
        ),
      ),
    );
  }

  final _composeFocus = FocusNode();

  void _cancelRepeats() {
    setState(() {
      _mem.repeat.clear();
      _mem.inputChanged();
    });
    _scheduleMemPreview();
  }

  Future<void> _showAttachments() async {
    await wbSheet(
      context,
      tr.attachmentsCount(_attach.length.toString()),
      StatefulBuilder(
        builder: (ctx, refresh) => Column(
          children: [
            for (final file in _attach)
              ListTile(
                title: Text(file.name),
                trailing: IconButton(
                  icon: const Icon(Icons.close),
                  tooltip: tr.delete,
                  onPressed: !_ready
                      ? null
                      : () {
                          setState(() => _attach.remove(file));
                          if (_attach.isEmpty) {
                            Navigator.pop(ctx);
                          } else {
                            refresh(() {});
                          }
                        },
                ),
              ),
          ],
        ),
      ),
    );
  }

  Widget _compactExtras() {
    final sel = _mem.selection;
    final repeat = _mem.repeat.isNotEmpty;
    final invalid = repeat && (sel != null || _failedPreviewVersion==_mem.inputVersion) && !_mem.repeatValid;
    final failed = _failedDrafts.containsKey(_bus.sessionId);
    final hasMemory =
        _memEnabled && (_mem.skipTurn || sel != null || repeat) && _input.text.trim().isNotEmpty;
    if (!hasMemory && !failed && _attach.isEmpty) return const SizedBox.shrink();
    Widget item(IconData icon, String label, VoidCallback? tap, {Color? color}) {
      return Flexible(
        child: Tooltip(
          message: label,
          child: InkWell(
            onTap: tap,
            child: Container(
              margin: const EdgeInsets.only(right: 5),
              padding: const EdgeInsets.symmetric(horizontal: 6),
              height: 34,
              decoration: BoxDecoration(color: Wb.surfaceHi, borderRadius: BorderRadius.circular(8)),
              child: Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  Icon(icon, size: 15, color: color ?? Wb.accent),
                  const SizedBox(width: 4),
                  Flexible(
                    child: Text(
                      label,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(fontSize: 11, color: color ?? Wb.text),
                    ),
                  ),
                ],
              ),
            ),
          ),
        ),
      );
    }

    final previous = sel != null && sel.items.isEmpty && sel.previous.isNotEmpty;
    return Padding(
      padding: const EdgeInsets.only(bottom: 3),
      child: Row(
        children: [
          if (hasMemory)
            item(
              invalid ? Icons.close : Icons.psychology_outlined,
              invalid
                  ? tr.clearRepeat
                  : _mem.skipTurn
                  ? tr.memoryPaused
                  : repeat
                  ? tr.reuse
                  : previous
                  ? tr.usedBefore(sel.previous.length.toString(), tr.noRepeat)
                  : tr.compactMemory((sel?.items.length ?? 0).toString()),
              () {
                if (invalid) {
                  _cancelRepeats();
                  return;
                }
                if (repeat && sel == null) {
                  _refreshMemPreview();
                  return;
                }
                if (_mem.skipTurn) {
                  setState(_mem.allowThisTurn);
                  _scheduleMemPreview();
                  return;
                }
                _openMemPreviewSheet();
              },
              color: invalid ? Wb.warn : Wb.accent,
            ),
          if (_attach.isNotEmpty)
            item(Icons.attach_file, tr.attachmentsCount(_attach.length.toString()), _showAttachments),
          if (failed) item(Icons.swap_horiz, tr.switchDraft, _ready && !_uploading ? _swapFailedDraft : null),
        ],
      ),
    );
  }

  Widget _composer(bool compact, double available) {
    return Container(
      padding: EdgeInsets.fromLTRB(8, compact ? 3 : 8, 8, compact ? 3 : 8),
      decoration: BoxDecoration(
        color: Wb.c0,
        border: Border(top: BorderSide(color: Wb.line)),
      ),
      child: Column(
        mainAxisSize: MainAxisSize.min,
        children: [
          _statusRow(compact),
          if (compact)
            _compactExtras()
          else ...[
            if (_memEnabled && (_mem.selection != null || _failedPreviewVersion==_mem.inputVersion) && !_mem.repeatValid)
              TextButton.icon(
                onPressed: _cancelRepeats,
                icon: const Icon(Icons.close, size: 16),
                label: Text(tr.clearRepeat),
              ),
            if (_memEnabled &&
                !_mem.skipTurn &&
                _mem.selection != null &&
                (_mem.selection!.items.isNotEmpty || _mem.selection!.previous.isNotEmpty))
              MemoryRefBar(
                previousCount: _mem.selection!.previous.length,
                canRepeat: _mem.selection!.canRepeat,
                hasRepeat: _mem.selection!.items.any((it) => it.repeated),
                count: _mem.selection!.items.length,
                tokens: _mem.selection!.totalTokens,
                onOpen: _openMemPreviewSheet,
              ),
            if (_memEnabled &&
                !_mem.skipTurn &&
                _mem.selection?.items.isEmpty == true &&
                _mem.selection!.previous.isEmpty &&
                _input.text.trim().isNotEmpty &&
                !isSlashControl(_input.text.trim()))
              Align(
                alignment: Alignment.centerLeft,
                child: TextButton.icon(
                  onPressed: () => setState(_mem.skipThisTurn),
                  icon: Icon(Icons.psychology_outlined, size: 14, color: Wb.dim),
                  label: Text(
                    _mem.selection!.budgetLimited ? tr.memoryBudgetSkip : tr.memoryNoneSkip,
                    style: TextStyle(color: Wb.dim, fontSize: 11),
                  ),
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
                  label: Text(tr.memorySkipped, style: TextStyle(color: Wb.dim, fontSize: 11)),
                ),
              ),
            if (_failedDrafts.containsKey(_bus.sessionId))
              TextButton.icon(
                onPressed: _ready && !_uploading ? _swapFailedDraft : null,
                icon: const Icon(Icons.swap_horiz, size: 17),
                label: Text(tr.switchDraft),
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
                            child: Text(
                              a.name,
                              overflow: TextOverflow.ellipsis,
                              maxLines: 1,
                              style: TextStyle(color: Wb.text, fontSize: 11),
                            ),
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
          ],
          if (_uploading) const LinearProgressIndicator(minHeight: 2),
          Row(
            crossAxisAlignment: CrossAxisAlignment.end,
            children: [
              PressScale(
                enabled: _ready && !_uploading,
                child: IconButton(
                  tooltip: _uploading ? tr.addingAttachment : tr.addAttachment,
                  onPressed: _ready && !_uploading ? _pickAttach : null,
                  icon: const Icon(Icons.attach_file, size: 21),
                  color: Wb.dim,
                ),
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
                    focusNode: _composeFocus,
                    controller: _input,
                    enabled: _ready || _preparing,
                    minLines: 1,
                    maxLines: available < 370 || (_busy && compact)
                        ? 1
                        : compact
                        ? 2
                        : 5,
                    style: TextStyle(color: Wb.text, fontSize: 14, height: 1.5),
                    textInputAction: TextInputAction.newline,
                    decoration: InputDecoration(
                      hintText: _uploading
                          ? tr.uploadingAttachment
                          : _attach.isEmpty
                          ? tr.composerHint
                          : tr.attachmentHint,
                      hintMaxLines: 1,
                      hintStyle: TextStyle(color: Wb.dim.withValues(alpha: 0.9), fontSize: 13),
                      border: InputBorder.none,
                      isDense: true,
                      contentPadding: EdgeInsets.symmetric(vertical: compact ? 6 : 10),
                    ),
                  ),
                ),
              ),
              ValueListenableBuilder<TextEditingValue>(
                valueListenable: _input,
                builder: (_, value, child) {
                  final canSend = _ready && !_uploading && !_stopping && value.text.trim().isNotEmpty;
                  return PressScale(
                    enabled: _busy ? !_stopping : canSend,
                    child: IconButton.filled(
                      tooltip: _busy ? tr.stopReply : tr.send,
                      onPressed: _busy ? (_stopping ? null : _stop) : (canSend ? _send : null),
                      style: IconButton.styleFrom(
                        backgroundColor: _busy ? Wb.surfaceHi : Wb.accent,
                        foregroundColor: _busy ? Wb.text : Theme.of(context).colorScheme.onPrimary,
                        disabledBackgroundColor: Wb.surfaceHi,
                        disabledForegroundColor: Wb.dim,
                      ),
                      icon: Icon(_busy ? Icons.stop_rounded : Icons.arrow_upward_rounded, size: 21),
                    ),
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
