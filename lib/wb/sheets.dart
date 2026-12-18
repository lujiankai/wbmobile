import 'dart:async';

import 'package:flutter/material.dart';

import '../main.dart' show kvSet, fmtCredits, wbRepaint, cleanSessionName;
import 'package:flutter/services.dart';

import 'rest.dart';
import 'theme.dart';

const MethodChannel _native = MethodChannel('wb/bridge');

/// 统一底部面板外壳：标题 + 关闭 + 滚动区
Future<void> wbSheet(BuildContext context, String title, Widget body) {
  return showModalBottomSheet<void>(
    context: context,
    backgroundColor: Wb.surface,
    isScrollControlled: true,
    shape: const RoundedRectangleBorder(
      borderRadius: BorderRadius.vertical(top: Radius.circular(16)),
    ),
    builder: (ctx) => Container(
      // 背景自己画，不用 showModalBottomSheet 的 backgroundColor：
      // 那个值在打开时就定死了，面板里切主题后不会跟着变，
      // 会出现"深色主题 + 白色面板"这种字都看不清的组合。
      color: Wb.c0,
      child: SafeArea(
      child: ConstrainedBox(
        constraints: BoxConstraints(maxHeight: MediaQuery.of(ctx).size.height * 0.85),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Padding(
              padding: const EdgeInsets.fromLTRB(16, 14, 8, 6),
              child: Row(
                children: [
                  Expanded(
                    child: Text(title,
                        style: TextStyle(
                            color: Wb.text, fontSize: 14, fontWeight: FontWeight.w600)),
                  ),
                  IconButton(
                    onPressed: () => Navigator.of(ctx).pop(),
                    icon: Icon(Icons.close, size: 18, color: Wb.dim),
                  ),
                ],
              ),
            ),
            Flexible(
              child: SingleChildScrollView(
                  padding: const EdgeInsets.fromLTRB(16, 0, 16, 20), child: body),
            ),
          ],
        ),
      ),
      ),
    ),
  );
}

Widget wbRow(String k, String v, {Color? tone, bool mono = false}) => Padding(
      padding: const EdgeInsets.symmetric(vertical: 4),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          SizedBox(
              width: 82, child: Text(k, style: TextStyle(color: Wb.dim, fontSize: 12))),
          Expanded(
            child: Text(v,
                style: TextStyle(
                    color: tone ?? Wb.text,
                    fontSize: 12,
                    height: 1.45,
                    fontFamily: mono ? 'monospace' : null)),
          ),
        ],
      ),
    );

Widget wbBtn(String text, VoidCallback? on, {bool primary = false, bool danger = false}) =>
    Padding(
      padding: const EdgeInsets.only(right: 8, top: 6),
      child: FilledButton(
        onPressed: on,
        style: FilledButton.styleFrom(
          backgroundColor: danger ? Wb.err : (primary ? Wb.accent : Wb.surfaceHi),
          foregroundColor: primary || danger ? Colors.white : Wb.text,
          padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 8),
          minimumSize: const Size(0, 34),
          textStyle: const TextStyle(fontSize: 12.5),
          shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(9)),
        ),
        child: Text(text),
      ),
    );

Widget wbInput(TextEditingController c, String hint, {bool number = false, FocusNode? focusNode}) => Padding(
      padding: const EdgeInsets.only(bottom: 8),
      child: TextField(
        controller: c,
        focusNode: focusNode,
        keyboardType: number ? TextInputType.number : TextInputType.text,
        style: TextStyle(color: Wb.text, fontSize: 13),
        decoration: InputDecoration(
          hintText: hint,
          hintStyle: TextStyle(color: Wb.dim, fontSize: 12),
          isDense: true,
          filled: true,
          fillColor: Wb.c0,
          contentPadding: const EdgeInsets.symmetric(horizontal: 10, vertical: 10),
          border: OutlineInputBorder(
              borderRadius: BorderRadius.circular(8), borderSide: BorderSide(color: Wb.line)),
          enabledBorder: OutlineInputBorder(
              borderRadius: BorderRadius.circular(8), borderSide: BorderSide(color: Wb.line)),
        ),
      ),
    );

Widget wbTag(String text, {Color? color}) => Container(
      margin: const EdgeInsets.only(right: 6),
      padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
      decoration: BoxDecoration(
        color: (color ?? Wb.dim).withValues(alpha: 0.14),
        borderRadius: BorderRadius.circular(5),
      ),
      child: Text(text, style: TextStyle(color: color ?? Wb.dim, fontSize: 10)),
    );

// ============================================================ 会话

class SessionsPanel extends StatefulWidget {
  const SessionsPanel({
    super.key,
    required this.rest,
    required this.onPick,
    required this.currentId,
    this.onDeleted,
  });
  final WbRest rest;
  final String? currentId;
  final Future<void> Function(String id) onPick;
  final Future<void> Function(String id)? onDeleted;

  @override
  State<SessionsPanel> createState() => _SessionsPanelState();
}

class _SessionsPanelState extends State<SessionsPanel> {
  List<Map<String, dynamic>>? _items;
  String? _err;
  bool _busy = false;

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    try {
      final l = await widget.rest.sessions();
      if (mounted) setState(() => _items = l);
    } catch (e) {
      if (mounted) setState(() => _err = '$e');
    }
  }

  Future<void> _delete(Map<String, dynamic> s) async {
    if (_busy) return;
    final id = (s['id'] ?? '').toString();
    final name = (s['name'] ?? id).toString();
    final ok = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        backgroundColor: Wb.surface,
        title: Text('删除会话', style: TextStyle(color: Wb.text, fontSize: 14)),
        content: Text('「$name」将从引擎里删掉，不能恢复。',
            style: TextStyle(color: Wb.dim, fontSize: 12.5, height: 1.5)),
        actions: [
          TextButton(onPressed: () => Navigator.pop(ctx, false), child: const Text('取消')),
          TextButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: Text('删除', style: TextStyle(color: Wb.err)),
          ),
        ],
      ),
    );
    if (ok != true || !mounted || _busy) return;
    setState(() => _busy = true);
    final onDeleted = widget.onDeleted;
    try {
      await widget.rest.deleteSession(id);
      await onDeleted?.call(id);
      if (mounted) await _load();
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text('已删除 $name')));
      }
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text('删除失败：$e')));
      }
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _pick(String id) async {
    if (_busy) return;
    setState(() => _busy = true);
    try {
      await widget.onPick(id);
      if (mounted && ModalRoute.of(context)?.isCurrent == true) {
        Navigator.of(context).pop();
      }
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text('切换失败：$e')));
      }
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    if (_err != null) {
      return Text('读不到会话：$_err', style: TextStyle(color: Wb.err, fontSize: 12));
    }
    if (_items == null) return Text('读取中…', style: TextStyle(color: Wb.dim, fontSize: 12));
    if (_items!.isEmpty) return Text('还没有会话', style: TextStyle(color: Wb.dim, fontSize: 12));
    return Column(
      children: [
        if (_busy) const LinearProgressIndicator(),
        for (final s in _items!)
          ListTile(
            enabled: !_busy,
            dense: true,
            contentPadding: EdgeInsets.zero,
            title: Text(
              // 会话名是引擎从首条用户消息取的，可能带着技能索引注入块 → 显示前剥掉
              cleanSessionName((s['name'] ?? s['id'] ?? '未命名').toString()),
              maxLines: 1,
              overflow: TextOverflow.ellipsis,
              style: TextStyle(
                  color: s['id'] == widget.currentId ? Wb.accent : Wb.text, fontSize: 13),
            ),
            subtitle: Text((s['id'] ?? '').toString(),
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                style: TextStyle(color: Wb.dim, fontSize: 10, fontFamily: 'monospace')),
            trailing: IconButton(
              icon: Icon(Icons.delete_outline, size: 17, color: Wb.dim),
              tooltip: '删除',
              onPressed: _busy ? null : () => _delete(s),
            ),
            onTap: _busy ? null : () => _pick((s['id'] ?? '').toString()),
          ),
      ],
    );
  }
}

// ============================================================ 技能（含市场）

class SkillsPanel extends StatefulWidget {
  const SkillsPanel({super.key, required this.rest, this.onChanged});
  final WbRest rest;
  final VoidCallback? onChanged;

  @override
  State<SkillsPanel> createState() => _SkillsPanelState();
}

class _SkillsPanelState extends State<SkillsPanel> {
  bool _market = false;
  bool _busy = false;
  String _marketplace = 'codebuddy-plugins-official';
  String _kw = '';
  String? _err;

  List<Map<String, dynamic>>? _local;
  List<Map<String, dynamic>>? _remote;

  @override
  void initState() {
    super.initState();
    _loadLocal();
  }

  Future<void> _loadLocal() async {
    try {
      final j = await widget.rest.skills();
      final l = (j['items'] as List?) ?? const [];
      if (mounted) {
        setState(() {
          _local = l.whereType<Map>().map((e) => Map<String, dynamic>.from(e)).toList();
          _err = null;
        });
      }
    } catch (e) {
      if (mounted) setState(() => _err = '$e');
    }
  }

  Future<void> _loadMarket() async {
    setState(() {
      _remote = null;
      _err = null;
    });
    try {
      final l = await widget.rest.market(_marketplace);
      if (mounted) setState(() => _remote = l);
    } catch (e) {
      if (mounted) setState(() => _err = '$e');
    }
  }

  Future<void> _toggle(Map<String, dynamic> it) async {
    final path = (it['path'] ?? '').toString();
    final on = it['on'] == true;
    try {
      await widget.rest.toggleSkill(path, !on);
      setState(() => it['on'] = !on);
    } catch (e) {
      _toast('切换失败：$e');
    }
  }

  /// 安装 / 启用：写插件开关 → 重启引擎 → 等它回来
  Future<void> _install(Map<String, dynamic> it) async {
    final id = '${it['name']}@${it['marketplaceName'] ?? _marketplace}';
    final rest = widget.rest;
    final onChanged = widget.onChanged;
    setState(() => _busy = true);
    try {
      await rest.pluginEnable(id, true);
      await rest.pluginRestart();
      final ok = await rest.waitEngineBack();
      if (!ok) throw Exception('引擎没回来，稍后重启 App');
      onChanged?.call();
      if (!mounted) return;
      await _loadMarket();
      if (mounted) await _loadLocal();
      _toast('已安装 ${it['name']}');
    } catch (e) {
      _toast('安装失败：$e');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _uninstall(Map<String, dynamic> it) async {
    final id = '${it['name']}@${it['marketplaceName'] ?? _marketplace}';
    final onChanged = widget.onChanged;
    setState(() => _busy = true);
    try {
      await widget.rest.pluginUninstall(id);
      onChanged?.call();
      if (!mounted) return;
      await _loadMarket();
      if (mounted) await _loadLocal();
      _toast('已卸载 ${it['name']}');
    } catch (e) {
      _toast('卸载失败：$e');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  void _toast(String s) {
    if (!mounted) return;
    ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(s)));
  }

  @override
  Widget build(BuildContext context) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(
          children: [
            _tab('本机技能', !_market, () {
              if (_market) setState(() => _market = false);
            }),
            const SizedBox(width: 8),
            _tab('市场', _market, () {
              if (!_market) {
                setState(() => _market = true);
                _loadMarket();
              }
            }),
            const Spacer(),
            if (_busy)
              const SizedBox(
                  width: 14, height: 14, child: CircularProgressIndicator(strokeWidth: 1.8)),
          ],
        ),
        const SizedBox(height: 10),
        if (_err != null)
          Text('读不到：$_err', style: TextStyle(color: Wb.err, fontSize: 12))
        else if (!_market)
          _localList()
        else
          _marketList(),
      ],
    );
  }

  Widget _tab(String t, bool on, VoidCallback tap) => GestureDetector(
        onTap: tap,
        child: Container(
          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
          decoration: BoxDecoration(
            color: on ? Wb.surfaceHi : Colors.transparent,
            borderRadius: BorderRadius.circular(8),
          ),
          child: Text(t,
              style: TextStyle(
                  color: on ? Wb.text : Wb.dim,
                  fontSize: 12.5,
                  fontWeight: on ? FontWeight.w600 : FontWeight.w400)),
        ),
      );

  Widget _localList() {
    final items = _local;
    if (items == null) return Text('读取中…', style: TextStyle(color: Wb.dim, fontSize: 12));
    if (items.isEmpty) return Text('没有已安装的技能', style: TextStyle(color: Wb.dim, fontSize: 12));
    return Column(
      children: [
        for (final it in items)
          SwitchListTile(
            dense: true,
            contentPadding: EdgeInsets.zero,
            value: it['on'] == true,
            activeThumbColor: Wb.accent,
            onChanged: (_) => _toggle(it),
            title: Text((it['name'] ?? '未命名').toString(),
                style: TextStyle(color: Wb.text, fontSize: 13)),
            subtitle: Text((it['desc'] ?? '').toString(),
                maxLines: 2,
                overflow: TextOverflow.ellipsis,
                style: TextStyle(color: Wb.dim, fontSize: 11)),
          ),
      ],
    );
  }

  Widget _marketList() {
    final items = _remote;
    final kw = _kw.trim().toLowerCase();
    final list = items
            ?.where((x) =>
                kw.isEmpty ||
                '${x['name']}'.toLowerCase().contains(kw) ||
                '${x['description'] ?? ''}'.toLowerCase().contains(kw) ||
                '${x['description_zh'] ?? ''}'.toLowerCase().contains(kw))
            .toList() ??
        const <Map<String, dynamic>>[];

    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(
          children: [
            for (final m in const [
              ['codebuddy-plugins-official', '官方'],
              ['cb_teams_marketplace', '团队'],
            ])
              Padding(
                padding: const EdgeInsets.only(right: 8),
                child: _tab(m[1], _marketplace == m[0], () {
                  if (_marketplace == m[0]) return;
                  setState(() => _marketplace = m[0]);
                  _loadMarket();
                }),
              ),
          ],
        ),
        const SizedBox(height: 8),
        TextField(
          onChanged: (v) => setState(() => _kw = v),
          style: TextStyle(color: Wb.text, fontSize: 13),
          decoration: InputDecoration(
            hintText: '搜名字或描述（${items?.length ?? 0} 个）',
            hintStyle: TextStyle(color: Wb.dim, fontSize: 12),
            isDense: true,
            filled: true,
            fillColor: Wb.c0,
            prefixIcon: Icon(Icons.search, size: 16, color: Wb.dim),
            contentPadding: const EdgeInsets.symmetric(horizontal: 10, vertical: 10),
            border: OutlineInputBorder(
                borderRadius: BorderRadius.circular(8),
                borderSide: BorderSide(color: Wb.line)),
            enabledBorder: OutlineInputBorder(
                borderRadius: BorderRadius.circular(8),
                borderSide: BorderSide(color: Wb.line)),
          ),
        ),
        const SizedBox(height: 10),
        if (items == null)
          Text('读取中…', style: TextStyle(color: Wb.dim, fontSize: 12))
        else if (list.isEmpty)
          Text('没搜到', style: TextStyle(color: Wb.dim, fontSize: 12))
        else
          for (final it in list) _marketRow(it),
      ],
    );
  }

  Widget _marketRow(Map<String, dynamic> it) {
    final installed = (it['installedPath'] ?? '').toString().isNotEmpty;
    final enabled = it['status'] == 'enabled';
    return Container(
      margin: const EdgeInsets.only(bottom: 8),
      padding: const EdgeInsets.all(10),
      decoration: BoxDecoration(
        color: Wb.c0,
        borderRadius: BorderRadius.circular(9),
        border: Border.all(color: Wb.line),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Expanded(
                child: Text('${it['name'] ?? ''}',
                    style: TextStyle(color: Wb.text, fontSize: 12.5)),
              ),
              if (enabled) wbTag('已启用', color: Wb.ok),
              if (!enabled && installed) wbTag('已装未启用', color: Wb.warn),
            ],
          ),
          if ('${it['description_zh'] ?? it['description'] ?? ''}'.isNotEmpty)
            Padding(
              padding: const EdgeInsets.only(top: 4),
              child: Text('${it['description_zh'] ?? it['description']}',
                  maxLines: 2,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(color: Wb.dim, fontSize: 11, height: 1.45)),
            ),
          const SizedBox(height: 6),
          Row(
            children: [
              if (it['version'] != null) wbTag('v${it['version']}'),
              wbTag('${it['marketplaceName'] ?? _marketplace}'),
              const Spacer(),
              if (!installed)
                wbBtn('安装', _busy ? null : () => _install(it), primary: true)
              else
                wbBtn(enabled ? '卸载' : '启用', _busy
                    ? null
                    : () => enabled ? _uninstall(it) : _install(it),
                    danger: enabled),
            ],
          ),
        ],
      ),
    );
  }
}

// ============================================================ 记忆

class MemoryPanel extends StatefulWidget {
  const MemoryPanel({super.key, required this.rest});
  final WbRest rest;

  @override
  State<MemoryPanel> createState() => _MemoryPanelState();
}

class _MemoryPanelState extends State<MemoryPanel> {
  List<Map<String, dynamic>>? _items;
  String? _err;

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    try {
      final j = await widget.rest.memoryList();
      final l = j is List ? j : const [];
      if (mounted) {
        setState(() {
          _items = l.whereType<Map>().map((e) => Map<String, dynamic>.from(e)).toList();
          _err = null;
        });
      }
    } catch (e) {
      if (mounted) setState(() => _err = '$e');
    }
  }

  /// 项目范围从已有条目推：形如 project/<项目名>
  String? _projectScope() {
    for (final m in _items ?? const []) {
      final scope = (m['scope'] ?? '').toString();
      if (scope.startsWith('project/')) return scope;
    }
    return null;
  }

  Future<void> _create() async {
    final name = TextEditingController(text: '新记忆.md');
    final project = _projectScope();
    var useProject = project != null;
    final ok = await showDialog<bool>(
      context: context,
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, setLocal) => AlertDialog(
          backgroundColor: Wb.surface,
          title: Text('新建记忆', style: TextStyle(color: Wb.text, fontSize: 14)),
          content: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              wbInput(name, '文件名，必须以 .md 结尾'),
              if (project != null)
                CheckboxListTile(
                  dense: true,
                  contentPadding: EdgeInsets.zero,
                  value: useProject,
                  activeColor: Wb.accent,
                  onChanged: (v) => setLocal(() => useProject = v == true),
                  title: Text('放进当前项目（$project）',
                      style: TextStyle(color: Wb.text, fontSize: 12)),
                  subtitle: Text('不勾就是全局记忆',
                      style: TextStyle(color: Wb.dim, fontSize: 10.5)),
                ),
            ],
          ),
          actions: [
            TextButton(onPressed: () => Navigator.pop(ctx, false), child: const Text('取消')),
            FilledButton(onPressed: () => Navigator.pop(ctx, true), child: const Text('创建')),
          ],
        ),
      ),
    );
    if (ok != true) return;
    var n = name.text.trim();
    if (!n.endsWith('.md')) n = '$n.md';
    if (n.contains('/') || n.contains('..')) {
      _toast('文件名不能带 / 或 ..');
      return;
    }
    final f = useProject && project != null ? '$project/$n' : 'global/$n';
    try {
      await widget.rest.saveMemory(f, '# $n\n\n');
      await _load();
      _toast('已创建 $f');
    } catch (e) {
      _toast('创建失败：$e');
    }
  }

  Future<void> _delete(String f, String name) async {
    final ok = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        backgroundColor: Wb.surface,
        title: Text('删除记忆', style: TextStyle(color: Wb.text, fontSize: 14)),
        content: Text('删除 $name？不能恢复。',
            style: TextStyle(color: Wb.dim, fontSize: 12.5)),
        actions: [
          TextButton(onPressed: () => Navigator.pop(ctx, false), child: const Text('取消')),
          TextButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: Text('删除', style: TextStyle(color: Wb.err)),
          ),
        ],
      ),
    );
    if (ok != true) return;
    try {
      await widget.rest.deleteMemory(f);
      await _load();
      _toast('已删除');
    } catch (e) {
      _toast('删除失败：$e');
    }
  }

  void _toast(String s) {
    if (!mounted) return;
    ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(s)));
  }

  Future<void> _edit(String f, String name) async {
    final ctl = TextEditingController();
    try {
      ctl.text = await widget.rest.memoryText(f);
    } catch (_) {}
    if (!mounted) return;
    await showDialog<void>(
      context: context,
      builder: (ctx) => AlertDialog(
        backgroundColor: Wb.surface,
        title: Text(name, style: TextStyle(color: Wb.text, fontSize: 14)),
        content: SizedBox(
          width: double.maxFinite,
          height: 380,
          child: TextField(
            controller: ctl,
            maxLines: null,
            expands: true,
            style: TextStyle(color: Wb.text, fontSize: 12.5, height: 1.55),
            decoration: const InputDecoration(border: InputBorder.none),
          ),
        ),
        actions: [
          TextButton(onPressed: () => Navigator.pop(ctx), child: const Text('取消')),
          TextButton(
            onPressed: () async {
              try {
                await widget.rest.saveMemory(f, ctl.text);
                if (ctx.mounted) Navigator.pop(ctx);
                _toast('已保存');
                await _load();
              } catch (e) {
                if (ctx.mounted) Navigator.pop(ctx);
                _toast('保存失败：$e');
              }
            },
            child: const Text('保存'),
          ),
        ],
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(children: [wbBtn('新建记忆', _create, primary: true)]),
        const SizedBox(height: 6),
        if (_err != null)
          Text('读不到记忆：$_err', style: TextStyle(color: Wb.err, fontSize: 12))
        else if (_items == null)
          Text('读取中…', style: TextStyle(color: Wb.dim, fontSize: 12))
        else if (_items!.isEmpty)
          Text('还没有记忆文件', style: TextStyle(color: Wb.dim, fontSize: 12))
        else
          for (final m in _items!)
            ListTile(
              dense: true,
              contentPadding: EdgeInsets.zero,
              title: Text((m['f'] ?? m['name'] ?? '').toString(),
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(
                      color: Wb.text, fontSize: 12.5, fontFamily: 'monospace')),
              subtitle: Text('${(m['bytes'] ?? 0)} 字节 · ${m['scope'] ?? ''}',
                  style: TextStyle(color: Wb.dim, fontSize: 10.5)),
              trailing: IconButton(
                icon: Icon(Icons.delete_outline, size: 17, color: Wb.dim),
                onPressed: () => _delete((m['f'] ?? '').toString(), (m['name'] ?? '').toString()),
              ),
              onTap: () => _edit((m['f'] ?? '').toString(), (m['name'] ?? '').toString()),
            ),
      ],
    );
  }
}

// ============================================================ 无线调试

class AdbPanel extends StatefulWidget {
  const AdbPanel({super.key, required this.rest});
  final WbRest rest;

  @override
  State<AdbPanel> createState() => _AdbPanelState();
}

class _AdbPanelState extends State<AdbPanel> {
  Map<String, dynamic>? _st;
  String? _out;
  bool _busy = false;
  final _code = TextEditingController();
  final _pp = TextEditingController();
  final _cp = TextEditingController();
  final _ppFocus = FocusNode();
  final _cpFocus = FocusNode();
  String _autoPP = '';
  String _autoCP = '';
  int _revision = 0;
  Timer? _timer;

  @override
  void initState() {
    super.initState();
    _run(_refresh);
    // 自动发现是后台常驻的（端口一变就变），面板这边定时同步，
    // 用户不用再点"重新发现"去追端口。
    _timer = Timer.periodic(const Duration(seconds: 2), (_) => _sync());
  }

  @override
  void dispose() {
    _timer?.cancel();
    _code.dispose();
    _pp.dispose();
    _cp.dispose();
    _ppFocus.dispose();
    _cpFocus.dispose();
    super.dispose();
  }

  /// 静默同步一次状态与端口（不占用 busy 状态，不打断用户操作）
  Future<void> _sync() async {
    if (_busy) return;
    try {
      await _refresh();
    } catch (_) {
      // 引擎没起来时忽略
    }
  }

  /// 端口回填：只在用户没动过（或还是我们填的那个值）时覆盖
  void _applyPorts(Map<String, dynamic> s) {
    final pp = (s['pairingPort'] as num?)?.toInt() ?? 0;
    final cp = (s['connectPort'] as num?)?.toInt() ?? 0;
    if (!_ppFocus.hasFocus && (_pp.text.isEmpty || _pp.text == _autoPP)) {
      _autoPP = pp > 0 ? '$pp' : '';
      if (_pp.text != _autoPP) _pp.text = _autoPP;
    }
    if (!_cpFocus.hasFocus && (_cp.text.isEmpty || _cp.text == _autoCP)) {
      _autoCP = cp > 0 ? '$cp' : '';
      if (_cp.text != _autoCP) _cp.text = _autoCP;
    }
  }

  Future<void> _run(Future<void> Function() fn) async {
    if (_busy) return;
    _revision++;
    setState(() => _busy = true);
    try {
      await fn();
    } catch (e) {
      if (mounted) setState(() => _out = '失败：$e');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  /// 跳到系统「开发者选项」，用户在那儿开无线调试 / 配对码弹窗
  Future<void> _openDev() async {
    try {
      await _native.invokeMethod('openDevOptions');
      if (!mounted) return;
      setState(() => _out = '已发起跳转。若没反应，是系统或权限管理（如 Thanox）拦了跳转，'
          '请手动进 设置 → 系统 → 开发者选项。\n'
          '1) 打开「无线调试」；\n'
          '2) 点「使用配对码配对设备」，弹窗里是 6 位码；\n'
          '3) 别关弹窗，回到这里点「重新发现」→「配对并连接」。');
    } catch (e) {
      if (mounted) setState(() => _out = '打不开开发者选项：$e（手动去 设置 → 系统 → 开发者选项）');
    }
  }

  /// 把配对码输入框挂到通知栏
  Future<void> _pairNotify() async {
    await _run(() async {
      final r = await widget.rest.adbPairNotify();
      if (!mounted) return;
      setState(() {
        _out = "${r['hint'] ?? '已挂到通知栏'}"
            '\n\n提示：先把「开发者选项 → 无线调试 → 使用配对码配对设备」的弹窗打开，'
            '配对端口才会广播出来，否则配对会报「还没发现配对端口」。';
      });
    });
  }

  Future<void> _discover() async {
    FocusScope.of(context).unfocus();
    await _run(() async {
      final s = await widget.rest.adbDiscover();
      if (!mounted) return;
      final pp = (s['pairingPort'] as num?)?.toInt() ?? 0;
      final cp = (s['connectPort'] as num?)?.toInt() ?? 0;
      setState(() {
        _st = s;
        _applyPorts(s);
        if (pp <= 0 && cp <= 0) {
          final de = (s['discoveryError'] ?? '').toString();
          _out = '${de.isNotEmpty ? '发现失败：$de\n\n' : ''}'
              '没发现到 adb 服务。按顺序确认：\n'
              '1) 开发者选项 → 无线调试 已打开且连同一个 Wi-Fi；\n'
              '2) 点「使用配对码配对设备」，弹窗先别关；\n'
              '3) 回来再点一次「重新发现」；\n'
              '4) 仍然发现不到就手填：弹窗里有「IP 地址和端口」（配对端口），'
              '无线调试主页面有另一个「IP 地址和端口」（连接端口）。';
        } else if (pp <= 0) {
          _out = '已发现连接端口 $cp。已配对可点「仅连接」，首次配对请先在系统打开配对码弹窗。';
        } else {
          _out = '已发现配对端口 $pp。填入 6 位配对码后点「配对并连接」。';
        }
      });
    });
  }

  Future<void> _refresh() async {
    final request = ++_revision;
    final s = await widget.rest.adbStatus();
    if (!mounted || request != _revision) return;
    setState(() {
      _st = s;
      _applyPorts(s);
    });
  }

  Future<void> _connect({required bool pair}) async {
    final cp = int.tryParse(_cp.text.trim()) ?? 0;
    final code = _code.text.trim();
    final result = pair
        ? await widget.rest.adbPair(code, int.tryParse(_pp.text.trim()) ?? 0, cp)
        : await widget.rest.adbConnect(cp);
    if (!mounted) return;
    setState(() {
      if (result['connected'] == true) {
        _out = pair ? '已配对并连接无线 ADB' : '已连接无线 ADB';
        if (pair && _code.text.trim() == code) _code.clear();
      } else {
        _out = (result['error'] ?? '无线 ADB 未连接，请核对端口').toString();
      }
    });
    await _refresh();
  }

  @override
  Widget build(BuildContext context) {
    final s = _st ?? const {};
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        wbRow('状态', (s['state'] ?? '未读取').toString(),
            tone: s['connected'] == true ? Wb.ok : Wb.dim),
        wbRow('自动发现', s['discovering'] == true ? '运行中（端口会自动更新）' : '未启动',
            tone: s['discovering'] == true ? Wb.ok : Wb.dim),
        wbRow('连接', s['connected'] == true ? '已连接' : '未连接',
            tone: s['connected'] == true ? Wb.ok : Wb.dim),
        wbRow('配对端口', '${s['pairingPort'] ?? '-'}'),
        wbRow('连接端口', '${s['connectPort'] ?? '-'}'),
        if ((s['error'] ?? '').toString().isNotEmpty)
          wbRow('最近错误', '${s['error']}', tone: Wb.err),
        if ((s['discoveryError'] ?? '').toString().isNotEmpty)
          wbRow('发现异常', '${s['discoveryError']}', tone: Wb.err),
        Padding(
          padding: const EdgeInsets.only(top: 8, bottom: 2),
          child: Text(
            '端口会自动检测：连接端口开着无线调试就有；'
            '配对端口要系统那边开着「使用配对码配对设备」弹窗才会广播。'
            '找不到时可手填冒号后的数字。清空手填端口并移开光标后，会恢复自动更新。',
            style: TextStyle(color: Wb.dim.withValues(alpha: 0.85), fontSize: 10, height: 1.5),
          ),
        ),
        const SizedBox(height: 4),
        wbInput(_pp, '配对端口', number: true, focusNode: _ppFocus),
        wbInput(_cp, '连接端口', number: true, focusNode: _cpFocus),
        wbInput(_code, '六位配对码', number: true),
        // ★ 通知栏输入：省掉「看码 → 切回 App → 输入」来回跳
        Container(
          width: double.infinity,
          margin: const EdgeInsets.only(top: 8, bottom: 6),
          padding: const EdgeInsets.fromLTRB(10, 9, 10, 9),
          decoration: BoxDecoration(
            color: Wb.c0,
            borderRadius: BorderRadius.circular(8),
            border: Border.all(color: Wb.accent.withValues(alpha: 0.45)),
          ),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text('不想来回切 App？',
                  style: TextStyle(
                      color: Wb.text, fontSize: 11.5, fontWeight: FontWeight.w600)),
              const SizedBox(height: 3),
              Text(
                '点下面的按钮，把输入框挂到通知栏。之后下拉通知栏，'
                '直接在「无线调试 · 输入配对码」里敲 6 位码并发送 —— '
                '配对、发现端口、连接全自动，不用回 App。',
                style: TextStyle(color: Wb.dim, fontSize: 10.5, height: 1.5),
              ),
              const SizedBox(height: 7),
              wbBtn('在通知栏输入配对码', _busy ? null : _pairNotify),
            ],
          ),
        ),
        Wrap(children: [
          wbBtn(_busy ? '处理中…' : '重新发现', _busy ? null : _discover),
          wbBtn('配对并连接', _busy ? null : () => _run(() => _connect(pair: true)), primary: true),
          wbBtn('仅连接', _busy ? null : () => _run(() => _connect(pair: false))),
          wbBtn('测一条 id', _busy
              ? null
              : () => _run(() async {
                    final r = await widget.rest.adbShell('id');
                    if (mounted) setState(() => _out = (r['error'] ?? r['output'] ?? '未返回结果').toString());
                  })),
          wbBtn('断开', _busy
              ? null
              : () => _run(() async {
                    final r = await widget.rest.adbStop();
                    if (!mounted) return;
                    setState(() => _out = r['ok'] == false
                        ? (r['error'] ?? '断开失败').toString()
                        : '已断开无线 ADB');
                    await _refresh();
                  })),
          wbBtn('打开开发者选项', _busy ? null : _openDev),
        ]),
        if (_out != null)
          Container(
            width: double.infinity,
            margin: const EdgeInsets.only(top: 10),
            padding: const EdgeInsets.all(10),
            decoration: BoxDecoration(
              color: Wb.c0,
              borderRadius: BorderRadius.circular(8),
              border: Border.all(color: Wb.line),
            ),
            child: Text(_out!,
                style: TextStyle(
                    color: Wb.dim, fontSize: 11, height: 1.5, fontFamily: 'monospace')),
          ),
      ],
    );
  }
}

// ============================================================ 虚拟屏

class VscreenPanel extends StatefulWidget {
  const VscreenPanel({super.key, required this.rest});
  final WbRest rest;

  @override
  State<VscreenPanel> createState() => _VscreenPanelState();
}

class _VscreenPanelState extends State<VscreenPanel> {
  Map<String, dynamic>? _st;
  String? _err;
  bool _busy = false;
  String? _shot;
  String? _tapInfo;
  /// 输入文字用的输入框（服务端 /vscreen/text 参数名是 s）
  final TextEditingController _text = TextEditingController();

  /// 要在虚拟屏里启动的应用（组件名或包名）
  final TextEditingController _cmp =
      TextEditingController(text: 'com.android.settings/.Settings');

  @override
  void dispose() {
    _text.dispose();
    _cmp.dispose();
    super.dispose();
  }

  @override
  void initState() {
    super.initState();
    _refresh();
  }

  bool get _ready => _st?['running'] == true &&
      (_st?['displayId'] as num? ?? -1) >= 0 &&
      (_st?['width'] as num? ?? 0) > 0 && (_st?['height'] as num? ?? 0) > 0;

  // 启停命令和随后的状态读取单独处理，避免成功查状态把失败原因抹掉。
  Future<void> _refresh({bool? start}) async {
    if (_busy) return;
    setState(() {
      _busy = true;
      _err = null;
      _tapInfo = null;
    });
    try {
      if (start != null) {
        final result = start
            ? await widget.rest.vscreenStart()
            : await widget.rest.vscreenStop();
        if (!mounted) return;
        if (result['ok'] == false) {
          setState(() => _err = (result['error'] ?? (start ? '启动失败' : '停止失败')).toString());
        } else if (!start && result['running'] == false) {
          setState(() {
            _st = {...?_st, 'running': false};
            _shot = null;
          });
        }
      }
      final s = await widget.rest.vscreenStatus();
      if (!mounted) return;
      setState(() {
        _st = s;
        _shot = _ready ? widget.rest.vscreenShotUrl() : null;
        if (start == false && s['running'] == true) _err ??= '虚拟屏仍在运行，请重试停止';
        if (start == true && !_ready) _err ??= '虚拟屏还未就绪，请刷新状态或重试启动';
      });
    } catch (e) {
      if (mounted) setState(() => _err ??= '$e');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  void _updateShot() {
    if (mounted && _ready && !_busy) setState(() => _shot = widget.rest.vscreenShotUrl());
  }

  /// 按键（返回 / 主页 / 任务）
  Future<void> _key(String code) async {
    setState(() => _err = null);
    try {
      await widget.rest.vscreenKey(code);
      await Future<void>.delayed(const Duration(milliseconds: 600));
      _updateShot();
    } catch (e) {
      if (mounted) setState(() => _err = '按键失败：$e');
    }
  }

  /// 在虚拟屏里启动应用
  Future<void> _launch() async {
    final cmp = _cmp.text.trim();
    if (cmp.isEmpty) return;
    setState(() => _err = null);
    try {
      final r = await widget.rest.vscreenLaunch(cmp);
      if (!mounted) return;
      if (r['ok'] == false) {
        setState(() => _err = (r['error'] ?? '启动应用失败').toString());
        return;
      }
      await Future<void>.delayed(const Duration(milliseconds: 1500));
      _updateShot();
    } catch (e) {
      if (mounted) setState(() => _err = '启动应用失败：$e');
    }
  }

  /// 输入文字到虚拟屏当前焦点
  Future<void> _sendText() async {
    final t = _text.text;
    if (t.isEmpty) return;
    setState(() => _err = null);
    try {
      await widget.rest.vscreenText(t);
      if (!mounted) return;
      if (_text.text == t) _text.clear();
      await Future<void>.delayed(const Duration(milliseconds: 500));
      _updateShot();
    } catch (e) {
      if (mounted) setState(() => _err = '输入文字失败：$e');
    }
  }

  // 只在手势确认为点按后，按已绘制截图的实际大小换算。滚动和画面之外不会发请求。
  Future<void> _tap(TapUpDetails d, Size size, double dw, double dh) async {
    if (_busy || !_ready || size.isEmpty || !size.isFinite || !size.contains(d.localPosition)) return;
    final x = (d.localPosition.dx * dw / size.width).floor();
    final y = (d.localPosition.dy * dh / size.height).floor();
    setState(() => _tapInfo = '点按 ($x, $y)');
    try {
      await widget.rest.vscreenTap(x, y);
      _updateShot();
    } catch (e) {
      if (mounted && _ready) setState(() => _tapInfo = '点按失败：$e');
    }
  }

  @override
  Widget build(BuildContext context) {
    final s = _st ?? const {};
    final dw = (s['width'] as num?)?.toDouble() ?? 0;
    final dh = (s['height'] as num?)?.toDouble() ?? 0;
    final canControl = !_busy && _ready;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        wbRow('状态', s['running'] == true ? '运行中' : '未启动',
            tone: s['running'] == true ? Wb.ok : Wb.dim),
        if (s['running'] == true)
          wbRow('显示器',
              'displayId=${s['displayId'] ?? -1}'
              '${(s['displayId'] as num? ?? -1) < 0 ? '（服务在跑但还没建屏）' : ''}',
              tone: ((s['displayId'] as num? ?? -1) < 0) ? Wb.warn : Wb.dim),
        wbRow('身份', '${s['level'] ?? '-'}'),
        wbRow('分辨率', '${dw.toInt()} × ${dh.toInt()} @${s['dpi'] ?? '-'}'),
        if (_err != null) wbRow('错误', _err!, tone: Wb.err),
        if (s['priv'] != true)
          Padding(
            padding: const EdgeInsets.only(top: 6),
            child: Text(
                '虚拟屏需要特权通道才能建屏：root、Shizuku（root 模式）或已连上的无线 ADB，'
                '任选其一即可。可在「运行环境」里查看当前通道。',
                style: TextStyle(
                    color: Wb.warn.withValues(alpha: 0.95), fontSize: 10.5, height: 1.5)),
          ),
        Wrap(children: [
          wbBtn('启动', _busy || _ready ? null : () => _refresh(start: true), primary: true),
          wbBtn('停止', _busy || s['running'] != true ? null : () => _refresh(start: false)),
          wbBtn(_ready ? '刷新截图' : '刷新状态', _busy ? null : () => _refresh()),
        ]),
        const SizedBox(height: 6),
        Wrap(children: [
          wbBtn('返回', canControl ? () => _key('BACK') : null),
          wbBtn('主页', canControl ? () => _key('HOME') : null),
          wbBtn('任务', canControl ? () => _key('APP_SWITCH') : null),
        ]),
        const SizedBox(height: 10),
        Text('启动应用',
            style: TextStyle(color: Wb.text, fontSize: 12, fontWeight: FontWeight.w600)),
        const SizedBox(height: 6),
        Row(children: [
          Expanded(
            child: wbInput(_cmp, 'com.android.settings/.Settings'),
          ),
          wbBtn('启动应用', canControl ? _launch : null),
        ]),
        const SizedBox(height: 10),
        Text('输入文字',
            style: TextStyle(color: Wb.text, fontSize: 12, fontWeight: FontWeight.w600)),
        const SizedBox(height: 6),
        Row(children: [
          Expanded(
            child: wbInput(_text, '要输入的内容'),
          ),
          wbBtn('输入', canControl ? _sendText : null),
        ]),
        if (_shot != null && _ready) ...[
          const SizedBox(height: 10),
          Text(_tapInfo ?? '点画面任意位置 = 在虚拟屏上点一下',
              style: TextStyle(color: Wb.dim, fontSize: 11)),
          const SizedBox(height: 6),
          Center(
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxHeight: 460),
              child: AspectRatio(
                aspectRatio: dw / dh,
                child: ClipRRect(
                  borderRadius: BorderRadius.circular(8),
                  child: Image.network(
                    _shot!,
                    headers: widget.rest.imageHeaders,
                    fit: BoxFit.fill,
                    frameBuilder: (imageContext, child, frame, _) {
                      if (frame == null) return const Center(child: CircularProgressIndicator());
                      return GestureDetector(
                        onTapUp: canControl
                            ? (d) => _tap(d, imageContext.size!, dw, dh)
                            : null,
                        child: child,
                      );
                    },
                    errorBuilder: (_, _, _) => Center(
                      child: Text('截不到图，请刷新截图', style: TextStyle(color: Wb.dim, fontSize: 12)),
                    ),
                  ),
                ),
              ),
            ),
          ),
        ],
      ],
    );
  }
}

// ============================================================ 环境

class EnvPanel extends StatefulWidget {
  const EnvPanel(
      {super.key,
      required this.env,
      required this.onRestart,
      this.onEnv,
      this.rest});
  final Map<dynamic, dynamic>? env;
  final Future<void> Function() onRestart;
  /// 定时刷新时把新状态回调给外层
  final void Function(Map<String, dynamic>)? onEnv;
  /// 本地服务客户端：引擎状态从这里读
  final WbRest? rest;

  @override
  State<EnvPanel> createState() => _EnvPanelState();
}

class _EnvPanelState extends State<EnvPanel> with WidgetsBindingObserver {
  bool _busy = false;
  Map<String, dynamic> _perm = const {};
  /// 本地一份环境状态：切换特权通道后立刻刷新，不用等外层回传
  Map<String, dynamic> _env = const {};

  /// OpenAI 兼容网关的接入信息（base_url / api_key）
  Map<String, dynamic> _openai = const {};

  /// 启动方式的中文名
  static const _modeCn = {
    'auto': '自动',
    'root': 'root',
    'shizuku': 'Shizuku',
    'adb': '无线ADB',
    'app': '应用自身',
  };

  Timer? _timer;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _loadPerm();
    _loadOpenai();
    // 环境状态是启动瞬间的快照（那时引擎还没起来），
    // 面板开着的时候定时刷新，免得一直显示"引擎未运行"。
    _timer = Timer.periodic(const Duration(seconds: 3), (_) => _loadEnv());
  }

  /// 读 OpenAI 兼容网关的接入信息
  Future<void> _loadOpenai() async {
    try {
      final m = await _native.invokeMethod<Map>('openaiInfo');
      if (!mounted) return;
      setState(() => _openai = m == null ? const {} : Map<String, dynamic>.from(m));
    } catch (_) {
      // 通道不可用就不显示这一节
    }
  }

  /// 复制到剪贴板 + 提示
  Future<void> _copy(String label, String text) async {
    if (text.isEmpty) return;
    await Clipboard.setData(ClipboardData(text: text));
    if (!mounted) return;
    ScaffoldMessenger.of(context)
        .showSnackBar(SnackBar(content: Text('已复制$label')));
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _timer?.cancel();
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      _loadPerm();
      _loadEnv();
    }
  }

  Future<void> _loadEnv() async {
    try {
      // 引擎状态从本地服务的 /_env 读（那里在独立线程探测，不会被主线程网络限制打断）
      final rest = widget.rest;
      if (rest == null) return;
      final m = await rest.envJson();
      if (!mounted || m.isEmpty) return;
      setState(() {
        _env = m;
        widget.onEnv?.call(m);
      });
    } catch (_) {}
  }

  /// 切换启动方式（特权通道）
  Future<void> _setMode(String mode) async {
    final rest = widget.rest;
    if (rest == null) return;
    setState(() => _busy = true);
    try {
      final m = await rest.envMode(mode);
      if (!mounted) return;
      setState(() {
        if (m.isNotEmpty) {
          _env = m;
          widget.onEnv?.call(m);
        }
      });
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
            const SnackBar(content: Text('已切换，重启引擎后生效')));
      }
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context)
            .showSnackBar(SnackBar(content: Text('切换失败：$e')));
      }
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  /// 启用 root：会弹 Magisk 授权框，要用户点允许
  Future<void> _enableRoot() async {
    final rest = widget.rest;
    if (rest == null) return;
    setState(() => _busy = true);
    try {
      final m = await rest.envEnableRoot();
      if (!mounted) return;
      final ok = m['ok'] != false;
      setState(() {
        if (m.isNotEmpty) {
          _env = m;
          widget.onEnv?.call(m);
        }
      });
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(SnackBar(
            content: Text(ok
                ? '已拿到 root，重启引擎后生效'
                : '${m['error'] ?? '没拿到 root，可能没装 su 或授权被拒绝'}')));
      }
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context)
            .showSnackBar(SnackBar(content: Text('启用 root 失败：$e')));
      }
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _askShizuku() async {
    final rest = widget.rest;
    if (rest == null) return;
    try {
      await rest.envShizukuRequest();
      await Future<void>.delayed(const Duration(seconds: 2));
      await _loadEnv();
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context)
            .showSnackBar(SnackBar(content: Text('授权请求失败：$e')));
      }
    }
  }

  Future<void> _openShizuku() async {
    final rest = widget.rest;
    if (rest == null) return;
    try {
      await rest.envShizukuOpen();
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context)
            .showSnackBar(SnackBar(content: Text('打不开 Shizuku：$e')));
      }
    }
  }

  Future<void> _loadPerm() async {
    try {
      final m = await _native.invokeMethod<Map>('permStatus');
      if (!mounted) return;
      setState(() => _perm = m == null ? const {} : Map<String, dynamic>.from(m));
    } catch (_) {
      // 通道不可用时就不显示这一节
    }
  }

  Future<void> _askPerm(String name) async {
    try {
      await _native.invokeMethod('requestPerm', {'name': name});
      await Future<void>.delayed(const Duration(seconds: 1));
      await _loadPerm();
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context)
            .showSnackBar(SnackBar(content: Text('申请失败：$e')));
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final e = _env.isNotEmpty ? _env : (widget.env ?? const {});
    final sz = e['shizuku'] is Map ? e['shizuku'] as Map : const {};
    final mode = (e['mode'] ?? 'auto').toString();
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        wbRow('特权通道', '${e['privName'] ?? e['levelName'] ?? '-'}'),
        wbRow('引擎', e['engineUp'] == true ? '运行中' : '未运行',
            tone: e['engineUp'] == true ? Wb.ok : Wb.warn),
        wbRow('无线 ADB',
            (e['adbConnected'] == true ||
                    (e['adb'] is Map && (e['adb'] as Map)['connected'] == true))
                ? '已连接'
                : '未连接'),
        wbRow('本地服务', '127.0.0.1:${e['port'] ?? '-'}'),
        wbRow('会话', '${e['acpSession'] ?? '未建'}', mono: true),
        wbRow('HOME', '${e['home'] ?? '-'}', mono: true),
        if ((e['engineError'] ?? '').toString().isNotEmpty)
          wbRow('引擎错误', '${e['engineError']}', tone: Wb.err),
        Wrap(children: [
          wbBtn('重启引擎', _busy
              ? null
              : () async {
                  setState(() => _busy = true);
                  try {
                    await widget.onRestart();
                  } finally {
                    if (mounted) setState(() => _busy = false);
                  }
                },
              primary: true),
          wbBtn('Web 控制台口令', _busy ? null : () async {
            final generate = await showDialog<bool>(
              context: context,
              builder: (dialog) => AlertDialog(
                title: const Text('本机 Web 控制台'),
                content: Text('在本机浏览器打开 http://127.0.0.1:${e['port']}/，按提示粘贴口令。'
                    '口令可访问会话并操作手机，请勿分享。\n\n'
                    '新口令有效期为 30 分钟。生成后旧口令会立即失效。'),
                actions: [
                  TextButton(onPressed: () => Navigator.pop(dialog, false), child: const Text('关闭')),
                  TextButton(onPressed: () => Navigator.pop(dialog, true), child: const Text('生成并复制')),
                ],
              ),
            );
            if (generate != true || !context.mounted) return;
            setState(() => _busy = true);
            try {
              final key = await _native.invokeMethod<String>('webKey');
              if (key == null || key.isEmpty) throw StateError('口令为空');
              await _copy('控制台口令，有效期 30 分钟', key);
            } catch (_) {
              if (context.mounted) {
                ScaffoldMessenger.of(context).showSnackBar(
                  const SnackBar(content: Text('无法生成或复制口令，请重试')),
                );
              }
            } finally {
              if (mounted) setState(() => _busy = false);
            }
          }),
          if ((e['level'] ?? 0) == 0)
            wbBtn('启用 root', _busy ? null : _enableRoot),
        ]),
        const SizedBox(height: 14),
        Text('启动方式',
            style: TextStyle(color: Wb.text, fontSize: 12, fontWeight: FontWeight.w600)),
        const SizedBox(height: 8),
        Wrap(
          spacing: 8,
          runSpacing: 8,
          children: [
            for (final m in _modeCn.keys)
              GestureDetector(
                behavior: HitTestBehavior.opaque,
                onTap: _busy ? null : () => _setMode(m),
                child: Container(
                  padding: const EdgeInsets.symmetric(horizontal: 13, vertical: 9),
                  decoration: BoxDecoration(
                    color: mode == m ? Wb.accentSoft : Wb.surface,
                    borderRadius: BorderRadius.circular(Wb.r8),
                    border: Border.all(color: mode == m ? Wb.accent : Wb.line),
                  ),
                  child: Text(_modeCn[m] ?? m,
                      style: TextStyle(
                          color: mode == m ? Wb.accent : Wb.text, fontSize: 11.5)),
                ),
              ),
          ],
        ),
        const SizedBox(height: 6),
        Text('自动 = 先看 Shizuku，再试 root，都没有就用应用自身。'
            '选 root 时会弹 Magisk 授权框，需要点「允许」。切完要重启引擎才生效。',
            style: TextStyle(color: Wb.dim.withValues(alpha: 0.8), fontSize: 10, height: 1.5)),
        if (sz.isNotEmpty) ...[
          const SizedBox(height: 14),
          Text('Shizuku',
              style: TextStyle(color: Wb.text, fontSize: 12, fontWeight: FontWeight.w600)),
          const SizedBox(height: 4),
          wbRow('状态',
              sz['installed'] != true
                  ? '未安装'
                  : sz['granted'] == true
                      ? '已授权（uid ${sz['uid'] ?? '-'}）'
                      : sz['alive'] == true
                          ? '已运行，未授权'
                          : '未连上（服务没启动，或本应用还没被授权）',
              tone: sz['granted'] == true ? Wb.ok : Wb.warn),
          const SizedBox(height: 4),
          Text(
            sz['installed'] != true
                ? '装好后用 root 或无线调试把服务启动，再回这里授权。'
                : sz['granted'] == true
                    ? '服务在跑，可以用了。'
                    : sz['alive'] == true
                        ? '服务在跑，把本应用的授权勾上就能用。'
                        : '打开 Shizuku 应用看服务状态：用「通过 root 启动」或「通过无线调试启动」把它跑起来，'
                            '再回这里点「授权」。授权后要重启本应用，Shizuku 的连接才会建立。',
            style: TextStyle(color: Wb.dim.withValues(alpha: 0.8), fontSize: 10, height: 1.5),
          ),
          const SizedBox(height: 6),
          Wrap(children: [
            if (sz['installed'] == true && sz['alive'] == true && sz['granted'] != true)
              wbBtn('授权', _askShizuku),
            if (sz['installed'] == true && sz['alive'] != true)
              wbBtn('打开 Shizuku', _openShizuku),
            wbBtn('重新检测', _loadEnv),
          ]),
        ],
        if (_openai.isNotEmpty) ...[
          const SizedBox(height: 14),
          Text('AI 大脑接入',
              style: TextStyle(color: Wb.text, fontSize: 12, fontWeight: FontWeight.w600)),
          const SizedBox(height: 4),
          wbRow('base_url', '${_openai['baseUrl'] ?? ''}', mono: true),
          wbRow('api_key', '${_openai['apiKey'] ?? ''}', mono: true),
          const SizedBox(height: 6),
          Wrap(children: [
            wbBtn('复制 base_url',
                () => _copy(' base_url', '${_openai['baseUrl'] ?? ''}')),
            wbBtn('复制 api_key',
                () => _copy(' api_key', '${_openai['apiKey'] ?? ''}')),
            wbBtn('复制整段配置', () {
              final u = '${_openai['baseUrl'] ?? ''}';
              final k = '${_openai['apiKey'] ?? ''}';
              _copy('接入配置', 'base_url=$u\napi_key=$k');
            }),
          ]),
          const SizedBox(height: 6),
          Text('在 twoyi（Mobilerun）的「大脑 → 自定义 OpenAI」里填上面两行，'
              '它就能直接用本机的 WorkBuddy 账号和模型。'
              '接口是 OpenAI Chat Completions：GET /v1/models、POST /v1/chat/completions（支持 stream）。',
              style: TextStyle(color: Wb.dim.withValues(alpha: 0.8), fontSize: 10, height: 1.5)),
        ],
        if (_perm.isNotEmpty) ...[
          const SizedBox(height: 14),
          Text('系统权限',
              style: TextStyle(color: Wb.text, fontSize: 12, fontWeight: FontWeight.w600)),
          const SizedBox(height: 4),
          wbRow('访问网络', _perm['network'] == true ? '已授予（安装时自动）' : '未授予',
              tone: _perm['network'] == true ? Wb.ok : Wb.warn),
          wbRow('外部存储', _perm['allFiles'] == true ? '已开启（可读写整卡）' : '未开启（只能写应用目录）',
              tone: _perm['allFiles'] == true ? Wb.ok : Wb.warn),
          wbRow('通知', _perm['notification'] == true ? '已授权' : '未授权',
              tone: _perm['notification'] == true ? Wb.ok : Wb.warn),
          const SizedBox(height: 6),
          Wrap(children: [
            if (_perm['allFiles'] != true)
              wbBtn('开所有文件访问', () => _askPerm('allFiles')),
            if (_perm['notification'] != true)
              wbBtn('申请通知', () => _askPerm('notification')),
            wbBtn('刷新权限', () {
              _loadPerm();
              _loadEnv();
            }),
          ]),
          const SizedBox(height: 6),
          Text('Android 13 起普通存储权限不再弹窗，真正决定能不能写 /sdcard 的是「所有文件访问」，'
              '它只能在系统设置里开（点按钮跳设置页，回来再点刷新）。',
              style: TextStyle(color: Wb.dim.withValues(alpha: 0.8), fontSize: 10, height: 1.5)),
        ],
      ],
    );
  }
}

/// 输入区附件芯片
class AttachChip {
  AttachChip({required this.name, required this.path, this.isImage = false, this.bytes});
  final String name;
  final String path;
  final bool isImage;
  final Uint8List? bytes;
}


// ============================================================ 用量统计

/// 积分消耗统计：今日 / 近 7 天 / 总计 + 按模型明细 + 最近记录。
///
/// 数据是本地流水（每轮记一条，存在 SharedPreferences 的 usage.log），
/// 引擎没有提供跨会话的用量查询接口，只能自己攒。换手机/清数据会归零，
/// 这一点在面板里写清楚，别让人误以为"官方账单"。
class UsagePanel extends StatelessWidget {
  const UsagePanel({super.key, required this.usage});

  final List<Map<String, dynamic>> usage;

  static DateTime _at(Map<String, dynamic> r) =>
      DateTime.fromMillisecondsSinceEpoch((r['t'] as num?)?.toInt() ?? 0);

  static double _c(Map<String, dynamic> r) => (r['c'] as num?)?.toDouble() ?? 0;

  @override
  Widget build(BuildContext context) {
    final now = DateTime.now();
    final todayStart = DateTime(now.year, now.month, now.day);
    final weekStart = todayStart.subtract(const Duration(days: 6));

    var today = 0.0;
    var week = 0.0;
    var all = 0.0;
    final byModel = <String, List<double>>{}; // modelId -> [积分, 次数]
    for (final r in usage) {
      final c = _c(r);
      final t = _at(r);
      all += c;
      if (!t.isBefore(weekStart)) week += c;
      if (!t.isBefore(todayStart)) today += c;
      final m = (r['m'] ?? '').toString();
      final key = m.isEmpty ? '未记录' : m;
      final e = byModel.putIfAbsent(key, () => [0, 0]);
      e[0] += c;
      e[1] += 1;
    }

    Widget stat(String label, double v, {Color? color}) => Expanded(
          child: Container(
            padding: const EdgeInsets.symmetric(vertical: 12, horizontal: 10),
            decoration: BoxDecoration(
              color: Wb.surface,
              borderRadius: BorderRadius.circular(Wb.r12),
              border: Border.all(color: Wb.line),
            ),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(label, style: TextStyle(color: Wb.dim, fontSize: 10.5)),
                const SizedBox(height: 4),
                Text(fmtCredits(v),
                    style: TextStyle(
                        color: color ?? Wb.text,
                        fontSize: 17,
                        fontWeight: FontWeight.w600)),
              ],
            ),
          ),
        );

    final models = byModel.entries.toList()
      ..sort((a, b) => b.value[0].compareTo(a.value[0]));
    final recent = usage.reversed.take(20).toList();

    return ListView(
      shrinkWrap: true,
      padding: const EdgeInsets.fromLTRB(16, 4, 16, 20),
      children: [
        Row(children: [
          stat('今日', today, color: Wb.accent),
          const SizedBox(width: 8),
          stat('近 7 天', week),
          const SizedBox(width: 8),
          stat('总计', all),
        ]),
        const SizedBox(height: 6),
        Text('共 ${usage.length} 轮对话 · 数据只存在本机，清数据会归零',
            style: TextStyle(color: Wb.dim.withValues(alpha: 0.8), fontSize: 10)),
        const SizedBox(height: 16),
        if (models.isNotEmpty) ...[
          Text('按模型', style: TextStyle(color: Wb.text, fontSize: 12, fontWeight: FontWeight.w600)),
          const SizedBox(height: 6),
          for (final e in models) ...[
            Padding(
              padding: const EdgeInsets.symmetric(vertical: 5),
              child: Row(
                children: [
                  Expanded(
                    child: Text(e.key,
                        style: TextStyle(color: Wb.text, fontSize: 12),
                        overflow: TextOverflow.ellipsis),
                  ),
                  Text('${e.value[1].toInt()} 轮',
                      style: TextStyle(color: Wb.dim, fontSize: 10.5)),
                  const SizedBox(width: 10),
                  Text(fmtCredits(e.value[0]),
                      style: TextStyle(color: Wb.accent, fontSize: 12)),
                ],
              ),
            ),
          ],
          const SizedBox(height: 12),
        ],
        if (recent.isNotEmpty) ...[
          Text('最近', style: TextStyle(color: Wb.text, fontSize: 12, fontWeight: FontWeight.w600)),
          const SizedBox(height: 6),
          for (final r in recent)
            Padding(
              padding: const EdgeInsets.symmetric(vertical: 4),
              child: Row(
                children: [
                  Expanded(
                    child: Text(_fmtTime(_at(r)),
                        style: TextStyle(color: Wb.dim, fontSize: 10.5)),
                  ),
                  Expanded(
                    child: Text((r['m'] ?? '').toString(),
                        style: TextStyle(color: Wb.dim, fontSize: 10.5),
                        overflow: TextOverflow.ellipsis),
                  ),
                  Text(fmtCredits(_c(r)),
                      style: TextStyle(color: Wb.text, fontSize: 11)),
                ],
              ),
            ),
        ] else
          Padding(
            padding: const EdgeInsets.only(top: 20),
            child: Center(
              child: Text('还没有用量记录', style: TextStyle(color: Wb.dim, fontSize: 12)),
            ),
          ),
      ],
    );
  }

  static String _fmtTime(DateTime t) {
    String two(int v) => v.toString().padLeft(2, '0');
    return '${two(t.month)}-${two(t.day)} ${two(t.hour)}:${two(t.minute)}';
  }
}

// ============================================================ 外观

/// 六套主题色 + 明暗三档，选完立刻生效并写进本地。
///
/// 必须是 StatefulWidget：这个面板挂在 Navigator 的 overlay 上，
/// 外面 wbRepaint() 只重建 WbApp 的子树，不会重新执行这里的 builder，
/// 不自己 setState 的话点了打勾不动，看着像没生效。
class AppearancePanel extends StatefulWidget {
  const AppearancePanel({super.key});

  @override
  State<AppearancePanel> createState() => _AppearancePanelState();
}

class _AppearancePanelState extends State<AppearancePanel> {
  static const _modeCN = {'system': '跟随系统', 'light': '浅色', 'dark': '深色'};

  bool get _sysDark =>
      WidgetsBinding.instance.platformDispatcher.platformBrightness == Brightness.dark;

  void _pickAccent(String id) {
    setState(() {
      Wb.accentId = id;
      Wb.applyBrightness(systemDark: _sysDark); // 立刻按新主题重算明暗
    });
    kvSet('ui.accent', id);
    wbRepaint();
  }

  void _pickMode(String mode) {
    setState(() {
      Wb.mode = mode;
      Wb.applyBrightness(systemDark: _sysDark);
    });
    kvSet('ui.mode', mode);
    wbRepaint();
  }

  @override
  Widget build(BuildContext context) {
    return ListView(
      shrinkWrap: true,
      padding: const EdgeInsets.fromLTRB(16, 4, 16, 16),
      children: [
        Text('主题色', style: TextStyle(color: Wb.text, fontSize: 12, fontWeight: FontWeight.w600)),
        const SizedBox(height: 10),
        Wrap(
          spacing: 10,
          runSpacing: 12,
          children: [
            for (final a in wbAccents)
              GestureDetector(
                behavior: HitTestBehavior.opaque,
                onTap: () => _pickAccent(a.id),
                child: Padding(
                  padding: const EdgeInsets.symmetric(horizontal: 2, vertical: 2),
                  child: Column(
                    children: [
                      Container(
                        width: 44,
                        height: 44,
                        decoration: BoxDecoration(
                          color: Wb.isDark ? a.dark : a.light,
                          shape: BoxShape.circle,
                          border: Border.all(
                            color: Wb.accentId == a.id ? Wb.text : Colors.transparent,
                            width: 2,
                          ),
                        ),
                        child: Wb.accentId == a.id
                            ? Icon(Icons.check,
                                size: 18,
                                color: Wb.isDark ? const Color(0xFF0D1117) : Colors.white)
                            : null,
                      ),
                      const SizedBox(height: 5),
                      Text(a.name,
                          style: TextStyle(
                              color: Wb.accentId == a.id ? Wb.text : Wb.dim, fontSize: 10.5)),
                    ],
                  ),
                ),
              ),
          ],
        ),
        const SizedBox(height: 20),
        Text('明暗', style: TextStyle(color: Wb.text, fontSize: 12, fontWeight: FontWeight.w600)),
        const SizedBox(height: 8),
        Row(
          children: [
            for (final k in ['system', 'light', 'dark'])
              Expanded(
                child: GestureDetector(
                  behavior: HitTestBehavior.opaque,
                  onTap: () => _pickMode(k),
                  child: Container(
                    margin: const EdgeInsets.only(right: 8),
                    padding: const EdgeInsets.symmetric(vertical: 12),
                    alignment: Alignment.center,
                    decoration: BoxDecoration(
                      color: Wb.mode == k ? Wb.accentSoft : Wb.surface,
                      borderRadius: BorderRadius.circular(Wb.r8),
                      border: Border.all(color: Wb.mode == k ? Wb.accent : Wb.line),
                    ),
                    child: Text(_modeCN[k]!,
                        style: TextStyle(
                            color: Wb.mode == k ? Wb.accent : Wb.dim, fontSize: 11.5)),
                  ),
                ),
              ),
          ],
        ),
        const SizedBox(height: 14),
        Text('浅色主题下部分页面的分隔线对比度会弱一些，这是按深色优先调的，后续再细修。',
            style: TextStyle(color: Wb.dim.withValues(alpha: 0.8), fontSize: 10, height: 1.5)),
      ],
    );
  }
}

// ============================================================ 模型与参数（权限模式）

/// 引擎下发的配置项里，「权限模式」这一组的显示名。
///
/// 值取自引擎的 configOptions.options[].value，引擎那边给的是英文，
/// 这里翻成中文；引擎没给就原样显示，不猜。
const Map<String, String> kModeCn = {
  'default': '每次询问',
  'acceptEdits': '自动接受改文件',
  'plan': '只读规划',
  'auto': '智能判断',
  'dontAsk': '不再询问',
  'bypassPermissions': '全部放行',
  'fullAccess': '完全控制',
  'delegate': '交给上级会话',
};

const Map<String, String> kThoughtCn = {
  'minimal': '最少',
  'low': '低',
  'medium': '中',
  'high': '高',
  'xhigh': '很高',
  'max': '最大',
  'enabled': '模型默认',
  'disabled': '关闭',
};

const Map<String, String> kSandboxCn = {
  'true': '沙箱环境',
  'false': '本机环境',
};

/// 「模型与参数」面板：权限模式、思考深度、沙箱、多任务。
///
/// 数据来自引擎 session/new 下发的 configOptions，
/// 改动通过 session/set_config_option 下发（configId + value）。
class ConfigPanel extends StatefulWidget {
  const ConfigPanel({
    super.key,
    required this.options,
    required this.values,
    required this.onSet,
  });

  /// 引擎给的配置项数组：[{id, currentValue, options:[{value,name,description}]}]
  final List<Map<String, dynamic>> options;

  /// 当前值：configId -> value
  final Map<String, dynamic> values;

  /// 选中后回调，由外层去下发；返回 false 表示下发失败，面板会回退选中态
  final Future<bool> Function(String configId, Object value) onSet;

  @override
  State<ConfigPanel> createState() => _ConfigPanelState();
}

class _ConfigPanelState extends State<ConfigPanel> {
  /// 本地选中态。
  ///
  /// ★ 这个面板挂在 Navigator 的 overlay 上，外层的 setState 不会重建它，
  ///   所以选中态必须自己存一份；外层只负责把值下发给引擎。
  final Map<String, dynamic> _local = {};

  /// 组标题：configId -> 显示名
  static const _sections = {
    'mode': 'agent 操作权限',
    'thought_level': '思考深度',
    'sandbox': '运行环境',
    'multitask': '并行任务',
  };

  dynamic _cur(String id) {
    if (_local.containsKey(id)) return _local[id];
    if (widget.values.containsKey(id)) return widget.values[id];
    for (final o in widget.options) {
      if ((o['id'] ?? '') == id) return o['currentValue'];
    }
    return null;
  }

  String _label(String id, Object? v) {
    final s = v?.toString() ?? '';
    if (id == 'mode') return kModeCn[s] ?? s;
    if (id == 'thought_level') return kThoughtCn[s] ?? s;
    if (id == 'sandbox') return kSandboxCn[s] ?? s;
    return s;
  }

  Future<void> _pick(String id, Object v) async {
    // ★ 不能写成 setState(() => widget.onSet(...))：
    //   回调里再 setState 会抛 "setState() called during build"，
    //   结果是点击看着没反应、请求根本没发出去。
    setState(() => _local[id] = v);
    final ok = await widget.onSet(id, v);
    if (!ok && mounted) {
      setState(() => _local.remove(id));
    }
  }

  @override
  Widget build(BuildContext context) {
    final groups = <String, Map<String, dynamic>>{};
    for (final o in widget.options) {
      final id = (o['id'] ?? '').toString();
      if (id.isEmpty) continue;
      groups[id] = o;
    }

    // ★ 这里必须用 Column 而不是 ListView：
    //   wbSheet 外层已经套了 SingleChildScrollView，
    //   再套 ListView 就是嵌套滚动，列表拿到无界高度，滚不动也显示不全。
    return Padding(
      padding: const EdgeInsets.fromLTRB(16, 4, 16, 16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          for (final id in _sections.keys)
            if (groups[id] != null) ..._section(id, groups[id]!),
          if (groups.isEmpty)
            Padding(
              padding: const EdgeInsets.only(top: 24),
              child: Center(
                child: Text('引擎还没下发配置项，先建一个会话',
                    style: TextStyle(color: Wb.dim, fontSize: 12)),
              ),
            ),
        ],
      ),
    );
  }

  List<Widget> _section(String id, Map<String, dynamic> o) {
    final opts = (o['options'] as List?) ?? const [];
    final cur = _cur(id);
    final isBool = opts.isEmpty || opts.first is bool;
    final title = _sections[id] ?? id;

    // ★ 不能写成 `if (isBool) ... else for (...)`：
    //   Dart 的 collection-if 的 else 分支里不允许再放 collection-for，
    //   解析器会把循环体的 { } 当成 set literal，编译直接报错。
    //   所以先在普通代码里把 widget 列表造好，再展开进 collection。
    final items = <Widget>[];

    if (isBool) {
      items.add(SwitchListTile(
        contentPadding: EdgeInsets.zero,
        dense: true,
        title: Text('启用', style: TextStyle(color: Wb.text, fontSize: 12.5)),
        value: cur == true,
        onChanged: (v) => _pick(id, v),
      ));
    } else {
      for (final it in opts) {
        final v = it is Map ? it['value'] : it;
        final name =
            it is Map ? (it['name'] ?? it['value']).toString() : it.toString();
        final on = cur?.toString() == v?.toString();
        // ★ 权限模式和思考深度的英文说明很长，在手机上会把行撑得极高
        //   （1.5.x 也是不显示这两项的说明），这里只保留短说明。
        final rawDesc = it is Map ? (it['description'] ?? '').toString() : '';
        final desc = (id == 'mode' || id == 'thought_level') ? '' : rawDesc;
        items.add(InkWell(
          onTap: () => _pick(id, v ?? ''),
          child: Container(
            padding: const EdgeInsets.symmetric(vertical: 9, horizontal: 10),
            decoration: BoxDecoration(
              color: on ? Wb.accentSoft : Colors.transparent,
              borderRadius: BorderRadius.circular(Wb.r8),
              border: Border(
                  bottom: BorderSide(color: Wb.line.withValues(alpha: 0.5))),
            ),
            child: Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(_label(id, v),
                          style: TextStyle(
                              color: on ? Wb.accent : Wb.text,
                              fontSize: 13,
                              fontWeight:
                                  on ? FontWeight.w600 : FontWeight.w400)),
                      if (name.isNotEmpty && name != _label(id, v))
                        Padding(
                          padding: const EdgeInsets.only(top: 2),
                          child: Text(name,
                              style: TextStyle(
                                  color: Wb.dim.withValues(alpha: 0.75),
                                  fontSize: 10.5)),
                        ),
                      if (desc.isNotEmpty)
                        Padding(
                          padding: const EdgeInsets.only(top: 3),
                          child: Text(desc,
                              style: TextStyle(
                                  color: Wb.dim.withValues(alpha: 0.8),
                                  fontSize: 10,
                                  height: 1.45)),
                        ),
                    ],
                  ),
                ),
                if (on) Icon(Icons.check, size: 17, color: Wb.accent),
              ],
            ),
          ),
        ));
      }
    }

    return [
      Padding(
        padding: const EdgeInsets.only(top: 12, bottom: 6),
        child: Row(
          children: [
            Text(title,
                style: TextStyle(
                    color: Wb.text, fontSize: 12.5, fontWeight: FontWeight.w600)),
            const Spacer(),
            if (id == 'mode')
              Text('决定 agent 动手前要不要问你',
                  style: TextStyle(
                      color: Wb.dim.withValues(alpha: 0.8), fontSize: 10)),
          ],
        ),
      ),
      ...items,
    ];
  }
}

// ============================================================ 可用命令与技能

/// 引擎推送的可用命令（available_commands_update）。
///
/// 每项：{name, description, input?:{hint}, _meta?:{type:'skill', source, isBuiltIn}}
/// name 不带前导斜杠（引擎推的时候去掉了），执行时要补回 /。
class CommandsPanel extends StatelessWidget {
  const CommandsPanel({super.key, required this.commands, required this.onRun});

  final List<Map<String, dynamic>> commands;

  /// 点击某个命令：回调参数是命令名（不带斜杠）
  final void Function(String name) onRun;

  @override
  Widget build(BuildContext context) {
    if (commands.isEmpty) {
      return Padding(
        padding: const EdgeInsets.fromLTRB(16, 20, 16, 24),
        child: Column(
          children: [
            Icon(Icons.terminal_outlined, size: 26, color: Wb.dim),
            const SizedBox(height: 10),
            Text('引擎还没推送命令清单',
                style: TextStyle(color: Wb.text, fontSize: 12.5)),
            const SizedBox(height: 4),
            Text('新建一个会话后引擎会推 available_commands_update，\n'
                '这里会列出 agent 能用的全部命令和技能。',
                textAlign: TextAlign.center,
                style: TextStyle(
                    color: Wb.dim.withValues(alpha: 0.85), fontSize: 10.5, height: 1.5)),
          ],
        ),
      );
    }

    final skills = commands.where((c) {
      final m = c['_meta'];
      return m is Map && m['type'] == 'skill';
    }).toList();
    final plain = commands.where((c) {
      final m = c['_meta'];
      return !(m is Map && m['type'] == 'skill');
    }).toList();

    // 同上：外层已有 SingleChildScrollView，这里用 Column 不要再套 ListView
    return Padding(
      padding: const EdgeInsets.fromLTRB(16, 4, 16, 16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
        Padding(
          padding: const EdgeInsets.only(bottom: 8),
          child: Text('共 ${commands.length} 项 · 点一下直接发给引擎',
              style: TextStyle(color: Wb.dim.withValues(alpha: 0.85), fontSize: 10.5)),
        ),
        if (plain.isNotEmpty) ...[
          Text('命令',
              style: TextStyle(
                  color: Wb.text, fontSize: 12, fontWeight: FontWeight.w600)),
          const SizedBox(height: 4),
          for (final c in plain) _row(c),
          const SizedBox(height: 12),
        ],
        if (skills.isNotEmpty) ...[
          Text('技能',
              style: TextStyle(
                  color: Wb.text, fontSize: 12, fontWeight: FontWeight.w600)),
          const SizedBox(height: 4),
          for (final c in skills) _row(c),
        ],
        ],
      ),
    );
  }

  Widget _row(Map<String, dynamic> c) {
    final name = (c['name'] ?? '').toString();
    final desc = (c['description'] ?? '').toString();
    final meta = c['_meta'];
    final src = meta is Map ? (meta['source'] ?? '').toString() : '';
    final builtin = meta is Map && meta['isBuiltIn'] == true;
    final hint = c['input'] is Map
        ? (c['input']['hint'] ?? '').toString()
        : '';
    return InkWell(
      onTap: () => onRun(name),
      child: Container(
        padding: const EdgeInsets.symmetric(vertical: 9, horizontal: 10),
        decoration: BoxDecoration(
          border: Border(bottom: BorderSide(color: Wb.line.withValues(alpha: 0.5))),
        ),
        child: Row(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Row(
                    children: [
                      Text('/$name',
                          style: TextStyle(
                              color: Wb.accent,
                              fontSize: 12.5,
                              fontWeight: FontWeight.w600)),
                      if (builtin) ...[
                        const SizedBox(width: 6),
                        Text('内置',
                            style: TextStyle(
                                color: Wb.dim.withValues(alpha: 0.8), fontSize: 9.5)),
                      ],
                      if (src.isNotEmpty) ...[
                        const SizedBox(width: 6),
                        Flexible(
                          child: Text(src,
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                              style: TextStyle(
                                  color: Wb.dim.withValues(alpha: 0.7), fontSize: 9.5)),
                        ),
                      ],
                    ],
                  ),
                  if (desc.isNotEmpty)
                    Padding(
                      padding: const EdgeInsets.only(top: 3),
                      child: Text(desc,
                          style: TextStyle(
                              color: Wb.text.withValues(alpha: 0.75),
                              fontSize: 11,
                              height: 1.45)),
                    ),
                  if (hint.isNotEmpty)
                    Padding(
                      padding: const EdgeInsets.only(top: 2),
                      child: Text('参数：$hint',
                          style: TextStyle(
                              color: Wb.dim.withValues(alpha: 0.75), fontSize: 10)),
                    ),
                ],
              ),
            ),
            Icon(Icons.north_east, size: 15, color: Wb.dim),
          ],
        ),
      ),
    );
  }
}

// ============================================================ 连接器

/// 可折叠区块：标题行 + 展开内容
///
/// 连接器面板用它在「按应用折叠 → 应用内再分块」的层级里做展开收起。
class _Fold extends StatelessWidget {
  const _Fold({
    required this.title,
    required this.open,
    required this.onToggle,
    this.badge,
    this.badgeColor,
    this.child,
  });

  final String title;
  final bool open;
  final VoidCallback onToggle;
  final String? badge;
  final Color? badgeColor;
  final Widget? child;

  @override
  Widget build(BuildContext context) {
    return Container(
      margin: const EdgeInsets.only(bottom: 8),
      decoration: BoxDecoration(
        color: Wb.c0,
        borderRadius: BorderRadius.circular(10),
        border: Border.all(color: Wb.line),
      ),
      clipBehavior: Clip.antiAlias,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          InkWell(
            onTap: onToggle,
            child: Padding(
              padding: const EdgeInsets.fromLTRB(10, 10, 12, 10),
              child: Row(
                children: [
                  Icon(open ? Icons.expand_more : Icons.chevron_right,
                      size: 18, color: Wb.dim),
                  const SizedBox(width: 4),
                  Expanded(
                    child: Text(title,
                        style: TextStyle(
                            color: Wb.text,
                            fontSize: 13.5,
                            fontWeight: FontWeight.w600)),
                  ),
                  if (badge != null)
                    Text(badge!,
                        style: TextStyle(
                            color: badgeColor ?? Wb.dim, fontSize: 11)),
                ],
              ),
            ),
          ),
          if (open && child != null)
            Padding(
              padding: const EdgeInsets.fromLTRB(12, 0, 12, 12),
              child: child!,
            ),
        ],
      ),
    );
  }
}

/// 连接器面板（目前只有飞书）
///
/// 机制：把飞书能力做成 MCP 服务端，App 建会话时注入给引擎。
/// 所以「改了配置要新建对话才生效」—— 会话创建时工具列表就固定了。
class ConnectorPanel extends StatefulWidget {
  const ConnectorPanel({super.key, required this.rest, this.onEngineRestarted});
  final WbRest rest;

  /// 引擎重启成功后回调 —— 上层在这里把当前会话换成新的，
  /// 这样新工具才会出现在下一轮对话里。
  final Future<void> Function()? onEngineRestarted;

  @override
  State<ConnectorPanel> createState() => _ConnectorPanelState();
}

class _ConnectorPanelState extends State<ConnectorPanel> with WidgetsBindingObserver {
  bool _awaitingOAuth = false;
  Map<String, dynamic> _st = const {};
  Map<String, dynamic> _test = const {};
  bool _busy = false;
  String? _err;

  final _appId = TextEditingController();
  final _secret = TextEditingController();
  final _token = TextEditingController();
  final _scope = TextEditingController();
  final _redirect = TextEditingController();
  /// 兜底：redirect_uri 白名单没配好时，手动粘贴回调链接
  final _code = TextEditingController();
  bool _showManual = false;
  /// 正在重启引擎让新配置生效
  bool _applying = false;
  /// 折叠状态：外层按应用，内层分「飞书自建应用」和「本人授权」两块
  bool _appOpen = true;
  bool _secAppOpen = true;
  bool _secAuthOpen = false;
  /// App ID 输入框的占位提示。存过的真实值只以打码形式出现在这里 ——
  /// 早期版本把打码串回填进输入框，用户直接点保存就把 App ID 写坏了，
  /// 飞书随后回「client_id 请求不合法」。现在绝不回填。
  String _appIdHint = 'cli_xxxxxxxxxxxxxxxx';

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _reload();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed && _awaitingOAuth && !_busy) {
      _awaitingOAuth = false;
      _reload();
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _appId.dispose();
    _secret.dispose();
    _token.dispose();
    _scope.dispose();
    _redirect.dispose();
    _code.dispose();
    super.dispose();
  }

  // 返回授权页时只刷新未编辑的字段。打码的 App ID 永远只作提示。
  void _updateStatus(Map<String, dynamic> result, {bool reset = false}) {
    if (result['ok'] == false || result['feishu'] is! Map) {
      throw WbRestError('${result['error'] ?? '未能读取飞书配置'}');
    }
    final f = (result['feishu'] as Map).cast<String, dynamic>();
    setState(() {
      if (reset || _redirect.text == (_st['redirectUri'] ?? '')) {
        _redirect.text = (f['redirectUri'] ?? '').toString();
      }
      if (reset || _scope.text == (_st['scope'] ?? '')) {
        _scope.text = (f['scope'] ?? '').toString();
      }
      if (reset) {
        _appId.clear();
        _secret.clear();
        _token.clear();
      }
      final masked = (f['appIdMask'] ?? f['appId'] ?? '').toString();
      _appIdHint = masked.isEmpty ? 'cli_xxxxxxxxxxxxxxxx' : '$masked（留空保留）';
      _st = f;
      _err = null;
      _test = const {};
    });
  }

  Future<void> _refresh() async {
    final result = await widget.rest.connectorStatus();
    if (mounted) _updateStatus(result);
  }

  Future<void> _reload() async {
    if (_busy) return;
    setState(() => _busy = true);
    try {
      await _refresh();
    } catch (e) {
      if (mounted) setState(() => _err = '$e');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _save({bool enable = true}) async {
    setState(() {
      _busy = true;
      _err = null;
    });
    try {
      if (!enable) {
        final result = await widget.rest.connectorOff();
        if (!mounted) return;
        _awaitingOAuth = false;
        _updateStatus(result);
        ScaffoldMessenger.of(context).showSnackBar(const SnackBar(
          content: Text('已关闭飞书连接器，已保存的配置和凭证仍保留'),
          duration: Duration(seconds: 3),
        ));
        return;
      }
      final r = await _persistCredentials(activate: true);
      if (!mounted) return;
      // ★ 改凭证不用重启引擎、不用新建会话，下一条消息直接生效。
      //
      //   原因（已实测确认）：
      //     · 工具列表是固定的 16 个 feishu_*，不随凭证变化；
      //     · 凭证在服务端是**每次调用现读**的（直读 SharedPreferences，
      //       tenant token 缓存还带 key 校验，换凭证会自动失效重取）；
      //     · 引擎每轮请求都会重新 listTools。
      //
      //   唯一需要重启的是**首次接入**：引擎启动时读一次 .mcp.json 就永久缓存，
      //   第一次把连接器加进去时它还看不见，得重启一次让它认。
      //   这个判据由服务端给（needRestart），前端不自己猜。
      final needRestart = r['needRestart'] == true;
      if (!needRestart) {
        ScaffoldMessenger.of(context).showSnackBar(const SnackBar(
          content: Text('已保存并启用 —— 下一条消息就生效，不用重启也不用新建对话'),
          duration: Duration(seconds: 4),
        ));
        return;
      }
      // 首次接入：重启引擎让它认下这个 MCP server（只重启引擎，不动 App）
      await _applyNow('已保存并启用飞书连接器');
    } catch (e) {
      if (mounted) setState(() => _err = '$e');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  /// 重启引擎，让它认下这个 MCP server。
  ///
  /// 只在**首次接入**时需要（引擎的 MCP 配置是启动时读一次就永久缓存的，
  /// 第一次把连接器写进 .mcp.json 时它还看不见）。
  /// 之后改凭证不需要走这里 —— 凭证每次调用现读，下一条消息就生效。
  ///
  /// 只重启引擎进程，不动 App：对话界面、输入框、当前会话都还在。
  Future<void> _applyNow(String saved) async {
    // 引擎重启后即使用户已经关闭面板，也要恢复主界面会话。
    final rest = widget.rest;
    final onEngineRestarted = widget.onEngineRestarted;
    final messenger = ScaffoldMessenger.of(context);
    setState(() => _applying = true);
    var message = '$saved。引擎未就绪，请到「运行环境」点「重启引擎」。';
    try {
      await rest.restartEngine();
      final deadline = DateTime.now().add(const Duration(seconds: 40));
      while (DateTime.now().isBefore(deadline)) {
        await Future<void>.delayed(const Duration(milliseconds: 800));
        try {
          final env = await rest.envJson();
          if (env['engineUp'] != true) continue;
        } catch (_) {
          // 只重试状态查询，避免反复发起会话握手。
          continue;
        }
        message = '$saved。引擎已启动，会话未恢复，请在侧栏点「重连引擎」。';
        await onEngineRestarted?.call();
        message = '$saved。首次接入已自动重启引擎。';
        break;
      }
    } catch (_) {
      // 保留当前步骤的恢复提示。
    } finally {
      if (mounted) setState(() => _applying = false);
      if (messenger.mounted) {
        messenger.showSnackBar(SnackBar(
          content: Text(message),
          duration: const Duration(seconds: 6),
        ));
      }
    }
  }

  Future<void> _clear() async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (dialog) => AlertDialog(
        title: const Text('清除飞书凭证？'),
        content: const Text('将关闭连接器，删除本机保存的应用凭证、本人授权、权限范围和回调地址。'
            '下次需要重新配置。只想暂停使用时，请选「关闭连接器」。'),
        actions: [
          TextButton(onPressed: () => Navigator.pop(dialog, false), child: const Text('取消')),
          TextButton(
            onPressed: () => Navigator.pop(dialog, true),
            child: Text('确认清除', style: TextStyle(color: Wb.err)),
          ),
        ],
      ),
    );
    if (confirmed != true || !mounted || _busy) return;
    setState(() {
      _busy = true;
      _err = null;
    });
    try {
      final result = await widget.rest.connectorClear();
      if (!mounted) return;
      _updateStatus(result, reset: true);
      _code.clear();
      _awaitingOAuth = false;
      _showManual = false;
      ScaffoldMessenger.of(context).showSnackBar(const SnackBar(
        content: Text('已清除全部飞书凭证'),
        duration: Duration(seconds: 3),
      ));
    } catch (e) {
      if (mounted) setState(() => _err = '$e');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _copyText(String t) async {
    if (t.isEmpty) return;
    await Clipboard.setData(ClipboardData(text: t));
    if (!mounted) return;
    ScaffoldMessenger.of(context).showSnackBar(SnackBar(
      content: Text('已复制：$t'),
      duration: const Duration(seconds: 3),
    ));
  }

  Future<void> _openPortal(String page) async {
    try {
      await widget.rest.connectorOpenPortal(page);
    } catch (e) {
      if (mounted) setState(() => _err = '$e');
    }
  }

  // 保存、测试与浏览器授权共用一套表单。只有明确点击启用才改变开关。
  Future<Map<String, dynamic>> _persistCredentials({bool activate = false}) async {
    final id = _appId.text.trim();
    final secret = _secret.text.trim();
    final token = _token.text.trim();
    final scope = _scope.text.trim();
    final redirect = _redirect.text.trim();
    if (id.isEmpty && (_st['appIdMask'] ?? _st['appId'] ?? '').toString().isEmpty) {
      throw WbRestError('请先填写飞书 App ID');
    }
    if (secret.isEmpty && _st['hasSecret'] != true) {
      throw WbRestError('请先填写飞书 App Secret');
    }
    final scopeChanged = scope != (_st['scope'] ?? '');
    final redirectChanged = redirect != (_st['redirectUri'] ?? '');
    if (!activate && id.isEmpty && secret.isEmpty && token.isEmpty &&
        !scopeChanged && !redirectChanged) {
      return const {};
    }
    final result = await widget.rest.connectorSave(
      appId: id,
      appSecret: secret,
      userToken: token,
      scope: scopeChanged ? scope : null,
      redirect: redirectChanged ? redirect : null,
      enable: activate || _st['enabled'] == true,
    );
    if (mounted) _updateStatus(result, reset: true);
    return result;
  }

  Future<void> _testConn() async {
    setState(() {
      _busy = true;
      _err = null;
      _test = const {};
    });
    try {
      await _persistCredentials();
      if (!mounted) return;
      final r = await widget.rest.connectorTest();
      if (mounted) setState(() => _test = r);
    } catch (e) {
      if (mounted) setState(() => _err = '$e');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  /// 拉起飞书授权页（App 会打开系统浏览器，授权后自动跳回本机网关）
  Future<void> _oauth() async {
    setState(() {
      _busy = true;
      _err = null;
    });
    try {
      await _persistCredentials();
      if (!mounted) return;
      final r = await widget.rest.connectorOauthStart();
      if (!mounted) return;
      if (r['ok'] != true) {
        setState(() => _err = '${r['error'] ?? '打开授权页失败'}');
      } else {
        _awaitingOAuth = true;
        ScaffoldMessenger.of(context).showSnackBar(const SnackBar(
          content: Text('已打开浏览器，授权完成后切回 App，面板会自动刷新'),
          duration: Duration(seconds: 5),
        ));
      }
    } catch (e) {
      if (mounted) setState(() => _err = '$e');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _oauthManual() async {
    final c = _code.text.trim();
    if (c.isEmpty) return;
    setState(() {
      _busy = true;
      _err = null;
    });
    try {
      final r = await widget.rest.connectorOauthManual(c);
      if (!mounted) return;
      if (r['ok'] == true) {
        _code.clear();
        _awaitingOAuth = false;
        setState(() => _showManual = false);
        await _refresh();
        if (!mounted) return;
        if (_st['enabled'] != true) {
          ScaffoldMessenger.of(context).showSnackBar(const SnackBar(
            content: Text('授权成功。点击「保存并启用」后即可使用飞书工具。'),
          ));
          return;
        }
        // ★ 授权换的是 token，不是工具 —— 工具早就注册好了，
        //   token 在服务端每次调用现读。所以**不需要重启引擎、不需要新建会话**。
        //   只有「引擎压根还没认这个 MCP server」（首次接入）才需要重启。
        final needRestart = _st['engineRegistered'] != true;
        String who = (r['name'] ?? '').toString().isEmpty ? '已切换为你本人身份' : r['name'];
        if (!needRestart) {
          ScaffoldMessenger.of(context).showSnackBar(SnackBar(
            content: Text('授权成功：$who —— 下一条消息就生效'),
            duration: const Duration(seconds: 4),
          ));
          return;
        }
        await _applyNow('授权成功：$who');
      } else {
        setState(() => _err = '${r['error'] ?? '授权码无效'}');
      }
    } catch (e) {
      if (mounted) setState(() => _err = '$e');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _oauthLogout() async {
    setState(() {
      _busy = true;
      _err = null;
    });
    try {
      await widget.rest.connectorOauthLogout();
      if (!mounted) return;
      _awaitingOAuth = false;
      _token.clear();
      _code.clear();
      await _refresh();
    } catch (e) {
      if (mounted) setState(() => _err = '$e');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Widget _field(TextEditingController c, String label, String hint,
      {bool obscure = false}) {
    return Padding(
      padding: const EdgeInsets.only(bottom: 10),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(label,
              style: TextStyle(color: Wb.dim, fontSize: 11.5)),
          const SizedBox(height: 4),
          TextField(
            controller: c,
            readOnly: _busy,
            obscureText: obscure,
            style: TextStyle(color: Wb.text, fontSize: 13),
            decoration: InputDecoration(
              hintText: hint,
              hintStyle: TextStyle(color: Wb.dim, fontSize: 12),
              isDense: true,
              filled: true,
              fillColor: Wb.c0,
              contentPadding:
                  const EdgeInsets.symmetric(horizontal: 10, vertical: 11),
              border: OutlineInputBorder(
                borderRadius: BorderRadius.circular(8),
                borderSide: BorderSide(color: Wb.line),
              ),
              enabledBorder: OutlineInputBorder(
                borderRadius: BorderRadius.circular(8),
                borderSide: BorderSide(color: Wb.line),
              ),
              focusedBorder: OutlineInputBorder(
                borderRadius: BorderRadius.circular(8),
                borderSide: BorderSide(color: Wb.accent),
              ),
            ),
          ),
        ],
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final on = _st['enabled'] == true;
    final ready = _st['ready'] == true;
    final isUser = (_st['identity'] ?? 'tenant') == 'user';
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        // ── 外层：按应用折叠（目前只有飞书） ──
        _Fold(
          title: '飞书',
          badge: on ? '已启用' : '未启用',
          badgeColor: on ? Wb.ok : Wb.dim,
          open: _appOpen,
          onToggle: () => setState(() => _appOpen = !_appOpen),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              if (_st.isNotEmpty) ...[
                wbRow(
                    '身份',
                    isUser
                        ? ('你本人（${(_st['userName'] ?? '').toString().isEmpty ? '已授权' : _st['userName']}）')
                        : '机器人（应用身份）',
                    tone: isUser ? Wb.ok : Wb.dim),
                if ((_st['mcpUrl'] ?? '').toString().isNotEmpty)
                  wbRow('MCP 端点', (_st['mcpUrl'] ?? '').toString()),
                wbRow('App ID', (_st['appId'] ?? '').toString().isEmpty
                    ? '（未填）'
                    : (_st['appId'] ?? '').toString()),
                wbRow('Secret', _st['hasSecret'] == true ? '已保存' : '（未填）'),
                wbRow('工具', '${_st['tools'] ?? 9} 个（消息/群 · 云文档 · 多维表格）'),
                if ((_st['redirectUri'] ?? '').toString().isNotEmpty)
                  Padding(
                    padding: const EdgeInsets.symmetric(vertical: 4),
                    child: Row(
                      children: [
                        SizedBox(
                            width: 82,
                            child: Text('重定向地址',
                                style: TextStyle(color: Wb.dim, fontSize: 12))),
                        Expanded(
                          child: Text((_st['redirectUri'] ?? '').toString(),
                              style: TextStyle(
                                  color: Wb.text,
                                  fontSize: 12,
                                  height: 1.45)),
                        ),
                        // 一键复制：这条地址要原样粘进开放平台的白名单
                        InkWell(
                          onTap: _busy
                              ? null
                              : () => _copyText((_st['redirectUri'] ?? '').toString()),
                          child: Padding(
                            padding: const EdgeInsets.only(left: 8),
                            child: Icon(Icons.copy_rounded,
                                size: 15, color: Wb.dim),
                          ),
                        ),
                      ],
                    ),
                  ),
                if ((_st['lastOauthError'] ?? '').toString().isNotEmpty)
                  Padding(
                    padding: const EdgeInsets.only(top: 6),
                    child: Text('上次授权失败：${(_st['lastOauthError'] ?? '')}',
                        style: TextStyle(color: Wb.err, fontSize: 11, height: 1.45)),
                  ),
                if ((_st['appIdProblem'] ?? '').toString().isNotEmpty)
                  Padding(
                    padding: const EdgeInsets.only(top: 6),
                    child: Text((_st['appIdProblem'] ?? '').toString(),
                        style: TextStyle(color: Wb.err, fontSize: 11, height: 1.45)),
                  ),
                if (!ready)
                  Padding(
                    padding: const EdgeInsets.only(top: 6),
                    child: Text('填好 App ID 与 App Secret 才能启用。',
                        style: TextStyle(color: Wb.warn, fontSize: 11)),
                  ),
              ],
              if (isUser && !on)
                Text('本人授权已保存，点击「保存并启用」后即可使用。',
                    style: TextStyle(color: Wb.warn, fontSize: 12)),
              if (_err != null) wbRow('错误', _err!, tone: Wb.err),
              wbBtn('刷新状态', _busy ? null : _reload),
              const SizedBox(height: 8),

              // ── 内层 ①：飞书自建应用 ──
              _Fold(
                title: '飞书自建应用',
                badge: ready ? '已配置' : '未配置',
                badgeColor: ready ? Wb.ok : Wb.dim,
                open: _secAppOpen,
                onToggle: () => setState(() => _secAppOpen = !_secAppOpen),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      '① 在开放平台建一个企业自建应用 ② 复制 App ID / App Secret 填到下面'
                      ' ③ 把上面那条「重定向地址」加进白名单（端口要一字不差）',
                      style: TextStyle(color: Wb.dim, fontSize: 10.5, height: 1.5),
                    ),
                    const SizedBox(height: 6),
                    Wrap(spacing: 8, runSpacing: 6, children: [
                      wbBtn('打开开放平台', _busy ? null : () => _openPortal('list')),
                      wbBtn('凭证与基础信息', _busy ? null : () => _openPortal('baseinfo')),
                    ]),
                    const SizedBox(height: 10),
                    _field(_appId, 'App ID', _appIdHint),
                    _field(_secret, 'App Secret', _st['hasSecret'] == true
                        ? '已保存，留空保留' : '填写后保存（不会回显）',
                        obscure: true),
                    _field(_scope, '授权 scope',
                        '去开放平台「权限管理」里抄各权限的「权限标识」，空格分隔；留空用默认'),
                    _field(_redirect, '白名单里的重定向地址（可选）',
                        '留空恢复当前本机回调地址'),
                    Text('测试和授权会先保存修改，保持连接器当前开关状态。',
                        style: TextStyle(color: Wb.dim, fontSize: 11)),
                    Wrap(children: [
                      wbBtn('保存并启用', _busy ? null : () => _save(), primary: true),
                      wbBtn('测试连接', _busy ? null : _testConn),
                      wbBtn('关闭连接器', _busy || !on ? null : () => _save(enable: false)),
                    ]),
                    TextButton(
                      onPressed: _busy ? null : _clear,
                      child: Text('清除凭证', style: TextStyle(color: Wb.err)),
                    ),
                    if (_applying)
                      Padding(
                        padding: const EdgeInsets.only(top: 10),
                        child: Row(children: [
                          const SizedBox(
                              width: 14,
                              height: 14,
                              child: CircularProgressIndicator(strokeWidth: 2)),
                          const SizedBox(width: 10),
                          Expanded(
                            child: Text('正在重启引擎让新配置生效…',
                                style: TextStyle(color: Wb.dim, fontSize: 11.5)),
                          ),
                        ]),
                      ),
                  ],
                ),
              ),
              const SizedBox(height: 8),

              // ── 内层 ②：本人授权 ──
              _Fold(
                title: '本人授权',
                badge: isUser ? '已授权' : '未授权',
                badgeColor: isUser ? Wb.ok : Wb.dim,
                open: _secAuthOpen,
                onToggle: () => setState(() => _secAuthOpen = !_secAuthOpen),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      isUser
                          ? '当前以你本人身份调用，能读你个人的云文档、以你的名义发消息。'
                          : '不授权时是机器人身份：只能访问被拉进群的资源。'
                              '授权后能读你个人的云文档、以你的名义发消息。',
                      style: TextStyle(color: Wb.dim, fontSize: 11, height: 1.5),
                    ),
                    const SizedBox(height: 8),
                    Wrap(spacing: 8, runSpacing: 8, children: [
                      wbBtn('用飞书账号授权', _busy ? null : _oauth),
                      if (isUser) wbBtn('退出授权', _busy ? null : _oauthLogout),
                      wbBtn(_showManual ? '收起手动粘贴' : '手动粘贴回调链接',
                          _busy ? null : () async => setState(() => _showManual = !_showManual)),
                    ]),
                    if (_showManual) ...[
                      const SizedBox(height: 8),
                      Text(
                        '如果浏览器授权后无法打开本机回调页，'
                        '请粘贴地址栏中含 code 和 state 的完整链接。发起授权后 5 分钟内有效。',
                        style: TextStyle(color: Wb.warn, fontSize: 10.5, height: 1.5),
                      ),
                      const SizedBox(height: 6),
                      Row(children: [
                        Expanded(child: wbInput(_code, '粘贴完整回调链接')),
                        wbBtn('提交', _busy ? null : _oauthManual),
                      ]),
                    ],
                    const SizedBox(height: 10),
                    _field(_token, '用户 Token（可选）',
                        '留空保留现有身份，退出授权可切回机器人', obscure: true),
                  ],
                ),
              ),
            ],
          ),
        ),
        if (_test.isNotEmpty) ...[
          const SizedBox(height: 10),
          Container(
            width: double.infinity,
            padding: const EdgeInsets.all(10),
            decoration: BoxDecoration(
              color: Wb.c0,
              borderRadius: BorderRadius.circular(8),
              border: Border.all(
                  color: _test['ok'] == true ? Wb.ok : Wb.err),
            ),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(_test['ok'] == true ? '连接正常' : '连接失败',
                    style: TextStyle(
                        color: _test['ok'] == true ? Wb.ok : Wb.err,
                        fontSize: 12,
                        fontWeight: FontWeight.w600)),
                const SizedBox(height: 4),
                Text(
                  _test['ok'] == true
                      ? '身份：${_test['identity'] ?? '-'}\n'
                          '机器人所在群：${_test['chats'] ?? 0} 个'
                          '${_test['warn'] == null ? '' : '\n\n${_test['warn']}'}'
                      : '${_test['error'] ?? '未知错误'}',
                  style: TextStyle(color: Wb.text, fontSize: 11.5, height: 1.5),
                ),
              ],
            ),
          ),
        ],
        const SizedBox(height: 10),
        Text(
          '说明\n'
          '· 走 MCP：把飞书 16 个能力包成工具交给 AI，它能自己决定什么时候发消息、读写文档和表格。\n'
          '· ★ 改完凭证下一条消息就生效，不用重启也不用新建对话（首次接入会自动重启一次引擎）。\n'
          '· 工具调用是自动授权的，不会弹确认框，所以 AI 会连着做多步。\n'
          '· 应用身份需要：开放平台开 im:chat:readonly / im:message / docx:document / bitable:app 等权限，并发布应用版本；机器人要先被拉进群。\n'
          '· 凭证只存在本机 App 私有目录，不上传。',
          style: TextStyle(color: Wb.dim, fontSize: 10.5, height: 1.6),
        ),
      ],
    );
  }
}
