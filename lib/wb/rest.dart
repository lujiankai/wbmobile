import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'language.dart';
import 'native_messages.dart';

/// 本地服务的 REST 封装（会话、技能、记忆、无线调试、虚拟屏、附件）。
///
/// 这些都走 127.0.0.1 的 LocalServer，不经过引擎；路径与 1.5.x 的 app.js 完全一致，
/// 免得两边行为分叉。
class WbRest {
  WbRest(int port, {required String appKey, required String execKey})
      : base = 'http://127.0.0.1:$port',
        _appKey = appKey,
        _execKey = execKey;

  final String _appKey;
  final String _execKey;
  Map<String, String> get imageHeaders => {'x-wb-token': _appKey};

  /// 形如 http://127.0.0.1:8890
  final String base;

  final _client = HttpClient()
    ..findProxy = ((_) => 'DIRECT')
    ..connectionTimeout = const Duration(seconds: 8)
    ..idleTimeout = const Duration(seconds: 30);

  Future<HttpClientResponse> _send(
    String method,
    String path, {
    Object? json,
    List<int>? bytes,
    String? text,
    String? contentType,
  }) async {
    final uri = Uri.parse('$base$path');
    if (uri.origin != base) throw ArgumentError(tr.invalidGatewayPath);
    final req = await _client.openUrl(method, uri);
    req.followRedirects = false;
    final privileged = uri.path == '/_adb/shell' || uri.path == '/_exec';
    req.headers.set('x-wb-token', privileged ? _execKey : _appKey);
    if (json != null) {
      req.headers.contentType = ContentType('application', 'json', charset: 'utf-8');
      req.add(utf8.encode(jsonEncode(json)));
    } else if (bytes != null) {
      req.headers.set('Content-Type', contentType ?? 'application/octet-stream');
      req.add(bytes);
    } else if (text != null) {
      req.headers.set('Content-Type', contentType ?? 'text/plain; charset=utf-8');
      req.add(utf8.encode(text));
    }
    return req.close();
  }

  Future<String> _text(HttpClientResponse r) => r.transform(utf8.decoder).join();

  /// 网关拒绝客户端时返回 -1，和引擎本身的 401/403 区分。
  Future<int> healthStatus() async {
    try {
      final r = await _send('GET', '/api/v1/health');
      await _text(r);
      if ((r.statusCode == 401 || r.statusCode == 403) &&
          r.headers.value('X-WB-Denied') == '1') {
        return -1;
      }
      return r.statusCode;
    } catch (_) {
      return 0;
    }
  }

  dynamic _decode(String path, String text) {
    final value = text.isEmpty ? null : jsonDecode(text);
    if (path.startsWith('/_') && value is Map && value['error'] is String) {
      value['error'] = nativeMessage(value['error'] as String);
    }
    return value;
  }

  Future<dynamic> getJson(String path) async {
    final r = await _send('GET', path);
    final t = await _text(r);
    if (r.statusCode != 200) throw WbRestError('HTTP ${r.statusCode}${tr.labelSeparator}${nativeMessage(t)}');
    return _decode(path, t);
  }

  Future<dynamic> postJson(String path, [Object? body]) async {
    final r = await _send('POST', path, json: body ?? const {});
    final t = await _text(r);
    if (r.statusCode != 200) throw WbRestError('HTTP ${r.statusCode}${tr.labelSeparator}${nativeMessage(t)}');
    return _decode(path, t);
  }

  // ------------------------------------------------------------ 账号

  Future<Map<String, dynamic>> accountStatus() async {
    final j = await getJson('/api/v1/auth/account/status');
    final d = j is Map ? (j['data'] ?? j) : const {};
    return d is Map ? Map<String, dynamic>.from(d) : <String, dynamic>{};
  }

  Future<Map<String, dynamic>> accountLogout() async {
    final result = await postJson('/api/v1/auth/account/logout');
    final data = result is Map ? (result['data'] ?? result) : null;
    if (data is! Map || data['success'] != true) {
      throw WbRestError(tr.signOutFailed);
    }
    // Verify that the engine has actually dropped its cached credentials.
    final status = await accountStatus();
    if (status['authenticated'] != false) throw WbRestError(tr.signOutFailed);
    return status;
  }

  /// method: internal(微信) / external(Google·GitHub) / selfhosted(企业域名) / iOA
  Future<Map<String, dynamic>> accountLogin(String method) async {
    final j = await postJson('/api/v1/auth/account/login', {'method': method});
    final d = j is Map ? (j['data'] ?? j) : const {};
    return d is Map ? Map<String, dynamic>.from(d) : <String, dynamic>{};
  }

  // ------------------------------------------------------------ 会话

  Future<List<Map<String, dynamic>>> sessions() async {
    final j = await getJson('/api/v1/sessions?cwd=${Uri.encodeComponent('/sdcard')}');
    final d = j is Map ? (j['data'] ?? j) : const {};
    final list = (d is Map ? d['sessions'] : null) ?? (j is List ? j : const []);
    return (list as List).whereType<Map>().map((e) => Map<String, dynamic>.from(e)).toList();
  }

  Future<Map<String, dynamic>> history(String id) async {
    final j = await getJson(
        '/api/v1/sessions/${Uri.encodeComponent(id)}/history?cwd=${Uri.encodeComponent('/sdcard')}');
    final d = j is Map ? (j['data'] ?? j) : const {};
    return d is Map ? Map<String, dynamic>.from(d) : <String, dynamic>{};
  }

  /// 会话回放：引擎给完整 session/update 序列。
  ///
  /// ★ history 接口只给 userInput/finalReply 纯文本，**没有思考过程、没有工具轨迹**；
  ///   replay 里 agent_thought_chunk / tool_call / tool_call_update 都在，
  ///   而且同一轮的思考已是合并好的整段（不像实时推送那样逐 token 碎片）。
  ///   恢复历史会话必须走这个接口，否则思考永远显示不出来。
  Future<List<Map<String, dynamic>>> replay(String id) async {
    final j = await getJson(
        '/api/v1/sessions/${Uri.encodeComponent(id)}/replay?cwd=${Uri.encodeComponent('/sdcard')}');
    final d = j is Map ? (j['data'] ?? j) : const {};
    final evs = (d is Map ? d['events'] : null) ?? const [];
    return (evs as List)
        .whereType<Map>()
        .map((e) => Map<String, dynamic>.from(e))
        .toList();
  }

  Future<void> deleteSession(String id) async {
    final r = await _send('DELETE',
        '/api/v1/sessions/${Uri.encodeComponent(id)}?cwd=${Uri.encodeComponent('/sdcard')}');
    final t = await _text(r);
    if (r.statusCode < 200 || r.statusCode >= 300) {
      throw WbRestError('HTTP ${r.statusCode}${tr.labelSeparator}${nativeMessage(t)}');
    }
  }

  // ------------------------------------------------------------ 技能

  Future<Map<String, dynamic>> skills() async {
    final j = await getJson('/_skills');
    return j is Map ? Map<String, dynamic>.from(j) : <String, dynamic>{};
  }

  Future<void> toggleSkill(String path, bool on) async {
    await postJson('/_skills/toggle', {'path': path, 'on': on});
  }

  /// 市场列表（官方 / 团队两个 marketplace）
  Future<List<Map<String, dynamic>>> market(String marketplace) async {
    final j = await postJson('/api/v1/plugins/marketplaces/browse', {'marketplace': marketplace});
    final d = j is Map ? (j['data'] ?? j) : j;
    final l = d is List ? d : const [];
    return l.whereType<Map>().map((e) => Map<String, dynamic>.from(e)).toList();
  }

  /// 写插件开关配置（安装 = 打开开关；启用未装的插件也走这里）
  Future<void> pluginEnable(String id, bool on) async {
    await postJson('/_plugins/enable', {'id': id, 'on': on});
  }

  Future<void> pluginRestart() async {
    await postJson('/_plugins/restart');
  }

  Future<void> pluginUninstall(String id) async {
    final r = await _send('POST', '/api/v1/plugins/uninstall', json: {'plugin': id});
    final t = await _text(r);
    if (r.statusCode != 200 && r.statusCode != 204) {
      throw WbRestError('HTTP ${r.statusCode}${tr.labelSeparator}${nativeMessage(t)}');
    }
  }

  /// 等引擎重启回来（安装插件后必须重启引擎）
  Future<bool> waitEngineBack({int tries = 50}) async {
    for (var i = 0; i < tries; i++) {
      await Future<void>.delayed(const Duration(milliseconds: 800));
      final status = await healthStatus();
      if (status == 200 || status == 401 || status == 403) return true;
      if (status == -1) return false;
    }
    return false;
  }

  // ------------------------------------------------------------ 记忆（旧版 Markdown 文件入口）

  Future<dynamic> memoryList() => getJson('/_memory');

  Future<String> memoryText(String f) async {
    final r = await _send('GET', '/_memory?f=${Uri.encodeComponent(f)}');
    final t = await _text(r);
    if (r.statusCode != 200) throw WbRestError('HTTP ${r.statusCode}${tr.labelSeparator}${nativeMessage(t)}');
    return t;
  }

  Future<void> deleteMemory(String f) async {
    final r = await _send('DELETE', '/_memory?f=${Uri.encodeComponent(f)}');
    final t = await _text(r);
    if (r.statusCode != 200) throw WbRestError('HTTP ${r.statusCode}${tr.labelSeparator}${nativeMessage(t)}');
    // 旧服务端删除失败时曾返回 HTTP 200 + {"ok":false}，这里必须看业务结果
    if (t.trim().isNotEmpty) {
      try {
        final j = jsonDecode(t);
        if (j is Map && j['ok'] == false) {
          throw WbRestError((j['error'] ?? tr.deleteFailed).toString());
        }
      } catch (e) {
        if (e is WbRestError) rethrow;
      }
    }
  }

  Future<void> saveMemory(String f, String text, {bool overwrite = false}) async {
    final r = await _send('POST', '/_memory?f=${Uri.encodeComponent(f)}${overwrite ? '&overwrite=1' : ''}', text: text);
    final t = await _text(r);
    if (r.statusCode != 200) {
      if (r.statusCode == 409) throw WbRestError(tr.confirmOverwrite);
      throw WbRestError('HTTP ${r.statusCode}${tr.labelSeparator}${nativeMessage(t)}');
    }
    if (t.trim().isNotEmpty) {
      try {
        final j = jsonDecode(t);
        if (j is Map && j['ok'] == false) {
          throw WbRestError((j['error'] ?? tr.saveFailed).toString());
        }
      } catch (e) {
        if (e is WbRestError) rethrow;
      }
    }
  }

  // ------------------------------------------------------------ 无线调试

  /// 运行环境状态。
  /// 走 LocalServer 而不是 Java 的 env 通道：LocalServer 在自己的线程里探测引擎，
  /// 不会踩「主线程网络访问被禁止」那个坑（Android 9+ 默认抛 NetworkOnMainThreadException）。
  Future<Map<String, dynamic>> envJson() async {
    final j = await getJson('/_env');
    return j is Map ? Map<String, dynamic>.from(j) : <String, dynamic>{};
  }

  /// 重启本地引擎进程。
  ///
  /// 引擎的 MCP 配置是**进程启动时读一次**就缓存的（`scopeDataCache` 没有 TTL），
  /// 所以改了 MCP 配置后必须重启引擎才能让新工具注册上。
  /// 但没必要重启整个 App —— 重启引擎就够了，对话界面和输入框都不会丢。
  Future<void> restartEngine() async {
    await postJson('/_env/restart');
  }

  Future<Map<String, dynamic>> adbStatus() async {
    final j = await getJson('/_adb');
    return j is Map ? Map<String, dynamic>.from(j) : <String, dynamic>{};
  }

  Future<Map<String, dynamic>> adbDiscover({int waitMs = 4000}) async {
    final j = await postJson('/_adb/discover', {'waitMs': waitMs});
    return j is Map ? Map<String, dynamic>.from(j) : <String, dynamic>{};
  }

  /// 把「输入配对码」的输入框挂到通知栏（下拉直接在通知里敲 6 位码）
  Future<Map<String, dynamic>> adbPairNotify() async {
    final j = await postJson('/_adb/pairNotify');
    return j is Map ? Map<String, dynamic>.from(j) : <String, dynamic>{};
  }

  Future<Map<String, dynamic>> adbPair(String code, int pairingPort, int connectPort) async {
    final j = await postJson('/_adb/pair',
        {'code': code, 'pairingPort': pairingPort, 'connectPort': connectPort});
    return j is Map ? Map<String, dynamic>.from(j) : <String, dynamic>{};
  }

  Future<Map<String, dynamic>> adbConnect(int connectPort) async {
    final j = await postJson('/_adb/connect', {'connectPort': connectPort});
    return j is Map ? Map<String, dynamic>.from(j) : <String, dynamic>{};
  }

  Future<Map<String, dynamic>> adbShell(String cmd) async {
    final j = await postJson('/_adb/shell', {'command': cmd});
    return j is Map ? Map<String, dynamic>.from(j) : <String, dynamic>{};
  }

  Future<Map<String, dynamic>> adbStop() async {
    final j = await postJson('/_adb/stop');
    return j is Map ? Map<String, dynamic>.from(j) : <String, dynamic>{};
  }

  // ------------------------------------------------------------ 特权通道

  /// 切换启动方式：auto / root / shizuku / adb / app
  Future<Map<String, dynamic>> envMode(String mode) async {
    final j = await postJson('/_env/mode', {'mode': mode});
    return j is Map ? Map<String, dynamic>.from(j) : <String, dynamic>{};
  }

  /// 启用 root（会弹 Magisk 授权框，需要用户点允许）
  Future<Map<String, dynamic>> envEnableRoot() async {
    final j = await postJson('/_env/root');
    return j is Map ? Map<String, dynamic>.from(j) : <String, dynamic>{};
  }

  /// 请求 Shizuku 授权
  Future<Map<String, dynamic>> envShizukuRequest() async {
    final j = await postJson('/_env/shizuku');
    return j is Map ? Map<String, dynamic>.from(j) : <String, dynamic>{};
  }

  /// 打开 Shizuku 应用
  Future<Map<String, dynamic>> envShizukuOpen() async {
    final j = await postJson('/_env/shizuku-open');
    return j is Map ? Map<String, dynamic>.from(j) : <String, dynamic>{};
  }

  // ------------------------------------------------------------ 虚拟屏

  Future<Map<String, dynamic>> vscreenStatus() async {
    final j = await getJson('/_vscreen');
    return j is Map ? Map<String, dynamic>.from(j) : <String, dynamic>{};
  }

  Future<Map<String, dynamic>> vscreenStart() async {
    final j = await postJson('/_vscreen/start');
    return j is Map ? Map<String, dynamic>.from(j) : <String, dynamic>{};
  }

  Future<Map<String, dynamic>> vscreenStop() async {
    final j = await postJson('/_vscreen/stop');
    return j is Map ? Map<String, dynamic>.from(j) : <String, dynamic>{};
  }

  Future<void> _vscreenInput(String path) async {
    final result = await postJson(path);
    if (result is Map && result['ok'] == false) {
      throw WbRestError((result['error'] ?? tr.virtualDisplayFailed).toString());
    }
  }

  /// 点按。服务端参数名是 x / y。
  Future<void> vscreenTap(int x, int y) => _vscreenInput('/_vscreen/tap?x=$x&y=$y');

  /// 在虚拟屏里启动一个应用。
  /// ★ 服务端只认 querystring / form-urlencoded，**不解析 JSON body**，
  ///   所以参数必须放 URL 上，不能放 body。
  ///   参数名用 pkg（包名）或 cmp（包名/类名）。
  Future<Map<String, dynamic>> vscreenLaunch(String cmp) async {
    final v = cmp.trim();
    // 「包名/类名」用 cmp，纯包名用 pkg —— 服务端两个都认
    final q = v.contains('/')
        ? 'cmp=${Uri.encodeComponent(v)}'
        : 'pkg=${Uri.encodeComponent(v)}';
    final j = await postJson('/_vscreen/launch?$q');
    final d = j is Map ? (j['data'] ?? j) : const {};
    return d is Map ? Map<String, dynamic>.from(d) : <String, dynamic>{};
  }

  /// 虚拟屏里滑动。服务端参数名是 x1/y1/x2/y2/ms。
  Future<void> vscreenSwipe(int x1, int y1, int x2, int y2, {int ms = 300}) =>
      _vscreenInput('/_vscreen/swipe?x1=$x1&y1=$y1&x2=$x2&y2=$y2&ms=$ms');

  /// 按键。服务端参数名是 code（3=HOME、4=BACK，或 KEYCODE_HOME）。
  Future<void> vscreenKey(String code) =>
      _vscreenInput('/_vscreen/key?code=${Uri.encodeComponent(code)}');

  /// 输入文字。服务端参数名是 s。
  Future<void> vscreenText(String text) =>
      _vscreenInput('/_vscreen/text?s=${Uri.encodeComponent(text)}');

  /// 截屏地址（直接给 Image.network 用）
  String vscreenShotUrl() => '$base/_vscreen/see?w=700&q=72&t=${DateTime.now().millisecondsSinceEpoch}';

  // ------------------------------------------------------------ 连接器

  Future<Map<String, dynamic>> connectorStatus() async {
    final j = await getJson('/_connectors');
    return j is Map ? Map<String, dynamic>.from(j) : <String, dynamic>{};
  }

  /// 仅通过 JSON 请求体提交凭证。
  Future<Map<String, dynamic>> connectorSave({
    String? appId,
    String? appSecret,
    String? userToken,
    String? scope,
    String? redirect,
    bool enable = true,
  }) async {
    final j = await postJson('/_connectors/save', {
      if (appId != null && appId.trim().isNotEmpty) 'appId': appId.trim(),
      if (appSecret != null && appSecret.trim().isNotEmpty) 'appSecret': appSecret.trim(),
      if (userToken != null && userToken.trim().isNotEmpty) 'userToken': userToken.trim(),
      if (scope != null) 'scope': scope.trim(),
      if (redirect != null) 'redirect': redirect.trim(),
      'enable': enable,
    });
    return j is Map ? Map<String, dynamic>.from(j) : <String, dynamic>{};
  }

  Future<Map<String, dynamic>> connectorOff() async {
    final j = await postJson('/_connectors/off');
    return Map<String, dynamic>.from(j as Map);
  }

  Future<Map<String, dynamic>> connectorTest() async {
    final j = await postJson('/_connectors/test');
    return j is Map ? Map<String, dynamic>.from(j) : <String, dynamic>{};
  }

  /// 打开飞书授权页（App 会拉起系统浏览器）
  Future<Map<String, dynamic>> connectorOauthStart() async {
    final j = await postJson('/_connectors/oauth/start');
    return j is Map ? Map<String, dynamic>.from(j) : <String, dynamic>{};
  }

  /// 只接受同时包含授权码和本次随机 state 的回调。
  Future<Map<String, dynamic>> connectorOauthManual(String callback) async {
    final uri = Uri.tryParse(callback);
    final params = uri?.queryParametersAll;
    if (uri == null || uri.host != '127.0.0.1' || uri.scheme != 'http' ||
        params == null || params['code']?.length != 1 ||
        params['state']?.length != 1 || params.containsKey('error')) {
      throw FormatException(tr.pasteFullCallback);
    }
    final j = await postJson('/_connectors/oauth/manual', {
      'code': params['code']!.single,
      'state': params['state']!.single,
    });
    return j is Map ? Map<String, dynamic>.from(j) : <String, dynamic>{};
  }

  /// 退出用户身份，回到机器人身份
  /// 直接打开飞书开放平台对应页面
  /// （list 建应用 · baseinfo 凭证与基础信息 · safe 安全设置/重定向白名单）
  Future<Map<String, dynamic>> connectorOpenPortal(String page) async {
    final j = await postJson('/_connectors/openPortal?page=$page');
    return j is Map ? Map<String, dynamic>.from(j) : <String, dynamic>{};
  }

  /// 把飞书错误码翻译成人话指引（主人把页面上的数字码粘进来）
  Future<Map<String, dynamic>> connectorExplain(int code) async {
    final j = await postJson('/_connectors/explain?code=$code');
    return j is Map ? Map<String, dynamic>.from(j) : <String, dynamic>{};
  }

  /// 清空全部飞书凭证与授权（单独入口：保存时空值代表"不修改"，清空得明确表达）
  Future<Map<String, dynamic>> connectorClear() async {
    final j = await postJson('/_connectors/clear');
    return j is Map ? Map<String, dynamic>.from(j) : <String, dynamic>{};
  }

  Future<Map<String, dynamic>> connectorOauthLogout() async {
    final j = await postJson('/_connectors/oauth/logout');
    return j is Map ? Map<String, dynamic>.from(j) : <String, dynamic>{};
  }

  // ------------------------------------------------------------ 附件

  Future<Map<String, dynamic>> upload(String name, Uint8List bytes) async {
    final r = await _send('POST', '/_attach?name=${Uri.encodeComponent(name)}', bytes: bytes);
    final t = await _text(r);
    if (r.statusCode != 200) throw WbRestError(tr.uploadHttpFailure(r.statusCode.toString(), t.toString()));
    final j = jsonDecode(t);
    return j is Map ? Map<String, dynamic>.from(j) : <String, dynamic>{};
  }
}

class WbRestError implements Exception {
  WbRestError(this.message);
  final String message;
  @override
  String toString() => nativeMessage(message);
}
