import 'dart:convert';

import 'package:flutter/material.dart';

import '../main.dart' show kvGet, kvSet;
import 'memory.dart';
import 'rest.dart';
import 'sheets.dart' show wbBtn, wbTag;
import 'theme.dart';

/// 智能记忆的全部界面：
///   · MemoryRefBar        输入框上方的引用预览条（“将引用 N 条 · 预计 X token”）
///   · showMemRefSheet     展开看内容 / 命中原因 / 移除单条 / 本次不用 / 切项目
///   · showMemoryEditDialog 新建 / 编辑 / 长按消息“记住”
///   · MemoryCenterPanel   记忆中心（搜索、分类、范围、固定、停用、回收站、导入、导出、旧文件入口）

const Map<String, String> kMemTypeCn = {
  'core': '核心',
  'pref': '偏好',
  'project': '项目',
  'exp': '经验',
  'short': '短期',
};

String memScopeCn(String scope, String projectName) =>
    scope == 'project' ? (projectName.isEmpty ? '项目' : '项目 · $projectName') : '本账号';

String _fmtTime(int ms) {
  if (ms <= 0) return '';
  final d = DateTime.fromMillisecondsSinceEpoch(ms);
  final now = DateTime.now();
  final diff = now.difference(d);
  if (diff.inMinutes < 1) return '刚刚';
  if (diff.inHours < 1) return '${diff.inMinutes} 分钟前';
  if (diff.inDays < 1) return '${diff.inHours} 小时前';
  if (diff.inDays < 30) return '${diff.inDays} 天前';
  return '${d.year}-${d.month.toString().padLeft(2, '0')}-${d.day.toString().padLeft(2, '0')}';
}

BoxDecoration _cardDeco() => BoxDecoration(
      color: Wb.surface,
      borderRadius: BorderRadius.circular(Wb.r12),
      border: Border.all(color: Wb.line),
    );

// ============================================================ 引用预览条

class MemoryRefBar extends StatelessWidget {
  const MemoryRefBar({
    super.key,
    required this.count,
    required this.tokens,
    required this.onOpen,
  });

  final int count;
  final int tokens;
  final VoidCallback onOpen;

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: const EdgeInsets.only(bottom: 6),
      child: Container(
        padding: const EdgeInsets.fromLTRB(10, 5, 4, 5),
        decoration: BoxDecoration(
          color: Wb.accentSoft,
          borderRadius: BorderRadius.circular(Wb.r8),
          border: Border.all(color: Wb.accent.withValues(alpha: 0.28)),
        ),
        child: Row(
          children: [
            Icon(Icons.psychology_outlined, size: 14, color: Wb.accent),
            const SizedBox(width: 6),
            Expanded(
              child: GestureDetector(
                behavior: HitTestBehavior.opaque,
                onTap: onOpen,
                child: Text(
                  tokens > 0 ? '将引用 $count 条 · 预计 $tokens token' : '已选 $count 条 · 等待重新估算',
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(color: Wb.accent, fontSize: 11.5, fontWeight: FontWeight.w500),
                ),
              ),
            ),
            TextButton(
              onPressed: onOpen,
              style: TextButton.styleFrom(
                minimumSize: const Size(0, 28),
                padding: const EdgeInsets.symmetric(horizontal: 8),
                tapTargetSize: MaterialTapTargetSize.shrinkWrap,
              ),
              child: Text('查看', style: TextStyle(fontSize: 11.5, color: Wb.accent)),
            ),
          ],
        ),
      ),
    );
  }
}

/// 展开：每条记忆的内容、预计 token、命中原因；可移除单条、本次不用、切当前项目。
Future<void> showMemRefSheet(
  BuildContext context, {
  required MemSelection sel,
  required String projectName,
  required ValueChanged<String> onRemove,
  required VoidCallback onSkipTurn,
  required VoidCallback onPickProject,
}) {
  return showModalBottomSheet<void>(
    context: context,
    backgroundColor: Wb.c0,
    isScrollControlled: true,
    shape: const RoundedRectangleBorder(borderRadius: BorderRadius.vertical(top: Radius.circular(16))),
    builder: (ctx) => _MemRefSheet(
      sel: sel,
      projectName: projectName,
      onRemove: onRemove,
      onSkipTurn: onSkipTurn,
      onPickProject: onPickProject,
    ),
  );
}

class _MemRefSheet extends StatefulWidget {
  const _MemRefSheet({
    required this.sel,
    required this.projectName,
    required this.onRemove,
    required this.onSkipTurn,
    required this.onPickProject,
  });

  final MemSelection sel;
  final String projectName;
  final ValueChanged<String> onRemove;
  final VoidCallback onSkipTurn;
  final VoidCallback onPickProject;

  @override
  State<_MemRefSheet> createState() => _MemRefSheetState();
}

class _MemRefSheetState extends State<_MemRefSheet> {
  late List<MemPick> _items;

  @override
  void initState() {
    super.initState();
    _items = List<MemPick>.from(widget.sel.items);
  }

  @override
  Widget build(BuildContext context) {
    return SafeArea(
      child: ConstrainedBox(
        constraints: BoxConstraints(maxHeight: MediaQuery.of(context).size.height * 0.8),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Padding(
              padding: const EdgeInsets.fromLTRB(16, 14, 8, 6),
              child: Row(
                children: [
                  Expanded(
                    child: Text('本次将引用的记忆',
                        style: TextStyle(color: Wb.text, fontSize: 14, fontWeight: FontWeight.w600)),
                  ),
                  IconButton(
                    onPressed: () => Navigator.of(context).pop(),
                    icon: Icon(Icons.close, size: 18, color: Wb.dim),
                  ),
                ],
              ),
            ),
            Flexible(
              child: SingleChildScrollView(
                padding: const EdgeInsets.fromLTRB(16, 0, 16, 16),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      '本轮选中的内容会发给模型并随会话保留。上下文压缩前，普通记忆按版本去重，旧文件按片段去重，累计上限约 1000 token。',
                      style: TextStyle(color: Wb.dim, fontSize: 10.5, height: 1.5),
                    ),
                    const SizedBox(height: 8),
                    for (final it in _items)
                      Container(
                        margin: const EdgeInsets.only(bottom: 8),
                        padding: const EdgeInsets.fromLTRB(10, 8, 4, 8),
                        decoration: _cardDeco(),
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Row(
                              crossAxisAlignment: CrossAxisAlignment.start,
                              children: [
                                Padding(
                                  padding: const EdgeInsets.only(top: 1),
                                  child: wbTag(kMemTypeCn[it.type] ?? it.type, color: Wb.accent),
                                ),
                                const SizedBox(width: 4),
                                Expanded(
                                  child: Text(it.summary,
                                      style: TextStyle(color: Wb.text, fontSize: 12.5, height: 1.45)),
                                ),
                                IconButton(
                                  tooltip: '移除这条',
                                  visualDensity: VisualDensity.compact,
                                  icon: Icon(Icons.close, size: 16, color: Wb.dim),
                                  onPressed: () {
                                    widget.onRemove(it.id);
                                    setState(() => _items.removeWhere((e) => e.id == it.id));
                                  },
                                ),
                              ],
                            ),
                            const SizedBox(height: 4),
                            Wrap(
                              spacing: 6,
                              runSpacing: 4,
                              crossAxisAlignment: WrapCrossAlignment.center,
                              children: [
                                Text('本条约 ${it.tokens} token',
                                    style: TextStyle(color: Wb.dim, fontSize: 10.5)),
                                for (final r in it.reasons)
                                  Text('· $r', style: TextStyle(color: Wb.dim, fontSize: 10.5)),
                              ],
                            ),
                          ],
                        ),
                      ),
                  if (_items.length == widget.sel.items.length && widget.sel.block.isNotEmpty)
                    ExpansionTile(
                      tilePadding: EdgeInsets.zero,
                      title: Text('查看实际发送的记忆内容', style: TextStyle(color: Wb.text, fontSize: 12)),
                      children: [
                        SelectableText(widget.sel.block, style: TextStyle(color: Wb.dim, fontSize: 11.5)),
                      ],
                    ),
                  const SizedBox(height: 4),
                    Row(
                      children: [
                        Expanded(
                          child: Text(
                            '当前项目：${widget.projectName.isEmpty ? '未选择（只查本账号通用记忆）' : widget.projectName}',
                            style: TextStyle(color: Wb.dim, fontSize: 11.5),
                          ),
                        ),
                        TextButton(
                          onPressed: () {
                            Navigator.of(context).pop();
                            widget.onPickProject();
                          },
                          child: const Text('切换项目', style: TextStyle(fontSize: 12)),
                        ),
                      ],
                    ),
                    const SizedBox(height: 4),
                    Row(
                      children: [
                        Expanded(
                          child: Text(
                        '本轮可以跳过追加和学习。此前写入的内容仍在会话里。', 
                            style: TextStyle(color: Wb.dim, fontSize: 10.5, height: 1.4),
                          ),
                        ),
                        TextButton(
                          onPressed: () {
                            Navigator.of(context).pop();
                            widget.onSkipTurn();
                          },
                          child: Text('本次不追加、不学习', style: TextStyle(color: Wb.warn, fontSize: 12)),
                        ),
                      ],
                    ),
                  ],
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }
}

// ============================================================ 新建 / 编辑 / 记住

Future<bool> showMemoryEditDialog(
  BuildContext context, {
  required String ownerId,
  required String projectId,
  required String projectName,
  Map<String, dynamic>? existing,
  String prefillSummary = '',
  String prefillBody = '',
  String prefillSource = 'manual',
  String sourceSession = '',
  String sourceTurn = '',
}) async {
  final r = await showDialog<bool>(
    context: context,
    builder: (ctx) => _MemoryEditDialog(
      ownerId: ownerId,
      projectId: projectId,
      projectName: projectName,
      existing: existing,
      prefillSummary: prefillSummary,
      prefillBody: prefillBody,
      prefillSource: prefillSource,
      sourceSession: sourceSession,
      sourceTurn: sourceTurn,
    ),
  );
  return r == true;
}

class _MemoryEditDialog extends StatefulWidget {
  const _MemoryEditDialog({
    required this.ownerId,
    required this.projectId,
    required this.projectName,
    this.existing,
    this.prefillSummary = '',
    this.prefillBody = '',
    this.prefillSource = 'manual',
    this.sourceSession = '',
    this.sourceTurn = '',
  });

  final String ownerId;
  final String projectId;
  final String projectName;
  final Map<String, dynamic>? existing;
  final String prefillSummary;
  final String prefillBody;
  final String prefillSource;
  final String sourceSession;
  final String sourceTurn;

  @override
  State<_MemoryEditDialog> createState() => _MemoryEditDialogState();
}

class _MemoryEditDialogState extends State<_MemoryEditDialog> {
  late final TextEditingController _summary;
  late final TextEditingController _body;
  late final TextEditingController _tags;
  late final TextEditingController _factKey;
  // 经验记忆字段：目标 / 前置条件 / 语义步骤 / 成功判据 / 适用包名与版本
  late final TextEditingController _goal;
  late final TextEditingController _precond;
  late final TextEditingController _steps;
  late final TextEditingController _success;
  late final TextEditingController _appPkg;
  late final TextEditingController _appVer;
  late String _type = 'pref';
  late String _scope = 'user';
  bool _expiryEdited = false;
  int _expireDays = 0; // 0 = 永不
  bool _pinned = false;
  bool _busy = false;
  String _err = '';

  @override
  void initState() {
    super.initState();
    final e = widget.existing;
    _summary = TextEditingController(text: e == null ? widget.prefillSummary : (e['summary'] ?? '').toString());
    _body = TextEditingController(text: e == null ? widget.prefillBody : (e['body'] ?? '').toString());
    _tags = TextEditingController(text: e == null ? '' : (e['tags'] ?? '').toString());
    _factKey = TextEditingController(text: e == null ? '' : (e['factKey'] ?? '').toString());
    _goal = TextEditingController(text: e == null ? '' : (e['goal'] ?? '').toString());
    _precond = TextEditingController(text: e == null ? '' : (e['preconditions'] ?? '').toString());
    _steps = TextEditingController(text: e == null ? '' : (e['steps'] ?? '').toString());
    _success = TextEditingController(text: e == null ? '' : (e['successCriteria'] ?? '').toString());
    _appPkg = TextEditingController(text: e == null ? '' : (e['appPackage'] ?? '').toString());
    _appVer = TextEditingController(text: e == null ? '' : (e['appVersion'] ?? '').toString());
    if (e != null) {
      _type = (e['type'] ?? 'pref').toString();
      _scope = (e['scope'] ?? 'user').toString();
      _pinned = (e['pinned'] ?? 0) == 1;
      final exp = (e['expiresAt'] as num?)?.toInt() ?? 0;
      if (exp > 0) {
        final days = ((exp - DateTime.now().millisecondsSinceEpoch) / 86400000).ceil();
        _expireDays = days <= 7 ? 7 : (days <= 30 ? 30 : 90);
      }
    }
  }

  @override
  void dispose() {
    _summary.dispose();
    _body.dispose();
    _tags.dispose();
    _factKey.dispose();
    _goal.dispose();
    _precond.dispose();
    _steps.dispose();
    _success.dispose();
    _appPkg.dispose();
    _appVer.dispose();
    super.dispose();
  }

  Future<void> _save() async {
    final summary = _summary.text.trim();
    if (summary.isEmpty) {
      setState(() => _err = '摘要不能为空');
      return;
    }
    if (_scope == 'project' && widget.projectId.isEmpty) {
      setState(() => _err = '还没选择当前项目（去记忆中心顶部选一个）');
      return;
    }
    final now = DateTime.now().millisecondsSinceEpoch;
    final item = <String, dynamic>{
      'owner': widget.ownerId,
      'id': widget.existing == null ? '' : (widget.existing!['id'] ?? '').toString(),
      if (widget.existing?['revision'] != null) 'revision': widget.existing!['revision'],
      'summary': summary,
      'body': _body.text.trim(),
      'tags': _tags.text.trim(),
      'factKey': _factKey.text.trim(),
      'type': _type,
      'scope': _scope,
      if (_scope == 'project') 'projectId': widget.projectId,
      'pinned': _pinned ? 1 : 0,
      'expiresAt': !_expiryEdited && widget.existing != null
          ? (widget.existing!['expiresAt'] ?? 0)
          : (_expireDays <= 0 ? 0 : now + _expireDays * 86400000),
      'source': widget.existing == null ? widget.prefillSource : 'manual',
      'sourceSession': widget.existing == null ? widget.sourceSession : '',
      'sourceTurn': widget.existing == null ? widget.sourceTurn : '',
      'goal': _goal.text.trim(),
      'preconditions': _precond.text.trim(),
      'steps': _steps.text.trim(),
      'successCriteria': _success.text.trim(),
      'appPackage': _appPkg.text.trim(),
      'appVersion': _appVer.text.trim(),
      // 正在编辑「待确认」候选：保存即确认转正
      if ((widget.existing?['state'] ?? '') == 'pending') 'confirm': true,
      if ((widget.existing?['state'] ?? '') == 'pending') 'reason': 'confirm',
    };
    setState(() {
      _busy = true;
      _err = '';
    });
    try {
      var r = await MemApi.save(item);
      if (r['conflict'] == true && mounted) {
        final ex = r['existing'] is Map ? Map<String, dynamic>.from(r['existing'] as Map) : const {};
        final ok = await showDialog<bool>(
          context: context,
          builder: (ctx) => AlertDialog(
            backgroundColor: Wb.surface,
            title: Text('已存在同一事实键', style: TextStyle(color: Wb.text, fontSize: 14)),
            content: Text(
              '「${_factKey.text.trim()}」已被占用：\n${ex['summary'] ?? ''}\n\n要用新内容覆盖旧值吗？（旧版本会留在历史里）',
              style: TextStyle(color: Wb.dim, fontSize: 12.5, height: 1.5),
            ),
            actions: [
              TextButton(onPressed: () => Navigator.pop(ctx, false), child: const Text('取消')),
              FilledButton(onPressed: () => Navigator.pop(ctx, true), child: const Text('覆盖更新')),
            ],
          ),
        );
        if (ok != true) {
          if (mounted) setState(() => _busy = false);
          return;
        }
        r = await MemApi.save(item, force: true);
      }
      if (!mounted) return;
      if (r['ok'] == true) {
        Navigator.of(context).pop(true);
      } else {
        setState(() {
          _busy = false;
          _err = (r['error'] ?? '保存失败').toString();
        });
      }
    } catch (e) {
      if (mounted) {
        setState(() {
          _busy = false;
          _err = '保存失败：$e';
        });
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final editing = widget.existing != null;
    return AlertDialog(
      backgroundColor: Wb.surface,
      title: Text(editing ? '编辑记忆' : '记住一条', style: TextStyle(color: Wb.text, fontSize: 14)),
      content: SizedBox(
        width: double.maxFinite,
        child: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              TextField(
                controller: _summary,
                minLines: 2,
                maxLines: 4,
                style: TextStyle(color: Wb.text, fontSize: 13),
                decoration: _deco('摘要（会被注入给模型的那句话）'),
              ),
              const SizedBox(height: 8),
              TextField(
                controller: _body,
                minLines: 2,
                maxLines: 5,
                style: TextStyle(color: Wb.text, fontSize: 12.5),
                decoration: _deco('正文 / 备注（不默认注入，只存本机）'),
              ),
              const SizedBox(height: 8),
              TextField(
                controller: _tags,
                style: TextStyle(color: Wb.text, fontSize: 12.5),
                decoration: _deco('标签，逗号分隔（如：打包,ARM64）'),
              ),
              const SizedBox(height: 8),
              TextField(
                controller: _factKey,
                style: TextStyle(color: Wb.text, fontSize: 12.5),
                decoration: _deco('事实键（可选，如 build.target_abi；同范围唯一）'),
              ),
              if (_type == 'exp') ...[
                const SizedBox(height: 8),
                Text('经验字段（只对「经验」类型显示；执行前请核对当前界面与版本）',
                    style: TextStyle(color: Wb.dim, fontSize: 11)),
                const SizedBox(height: 4),
                TextField(
                  controller: _goal,
                  style: TextStyle(color: Wb.text, fontSize: 12.5),
                  decoration: _deco('目标（要做成什么事）'),
                ),
                const SizedBox(height: 8),
                TextField(
                  controller: _precond,
                  style: TextStyle(color: Wb.text, fontSize: 12.5),
                  decoration: _deco('前置条件（在什么界面/状态下）'),
                ),
                const SizedBox(height: 8),
                TextField(
                  controller: _steps,
                  minLines: 3,
                  maxLines: 6,
                  style: TextStyle(color: Wb.text, fontSize: 12.5),
                  decoration: _deco('语义步骤（一行一步；不要写固定点击坐标，界面变了要重新识别）'),
                ),
                const SizedBox(height: 8),
                TextField(
                  controller: _success,
                  style: TextStyle(color: Wb.text, fontSize: 12.5),
                  decoration: _deco('成功判据（怎么算做成）'),
                ),
                const SizedBox(height: 8),
                Row(
                  children: [
                    Expanded(
                      child: TextField(
                        controller: _appPkg,
                        style: TextStyle(color: Wb.text, fontSize: 12.5),
                        decoration: _deco('应用包名（可选）'),
                      ),
                    ),
                    const SizedBox(width: 8),
                    SizedBox(
                      width: 96,
                      child: TextField(
                        controller: _appVer,
                        style: TextStyle(color: Wb.text, fontSize: 12.5),
                        decoration: _deco('版本'),
                      ),
                    ),
                  ],
                ),
              ],
              const SizedBox(height: 10),
              Text('类型', style: TextStyle(color: Wb.dim, fontSize: 11)),
              const SizedBox(height: 4),
              Wrap(
                spacing: 6,
                runSpacing: 4,
                children: [
                  for (final e in kMemTypeCn.entries)
                    ChoiceChip(
                      label: Text(e.value, style: const TextStyle(fontSize: 11.5)),
                      selected: _type == e.key,
                      onSelected: (_) => setState(() => _type = e.key),
                    ),
                ],
              ),
              const SizedBox(height: 10),
              Text('作用范围', style: TextStyle(color: Wb.dim, fontSize: 11)),
              const SizedBox(height: 4),
              Wrap(
                spacing: 6,
                runSpacing: 4,
                children: [
                  ChoiceChip(
                    label: const Text('本账号', style: TextStyle(fontSize: 11.5)),
                    selected: _scope == 'user',
                    onSelected: (_) => setState(() => _scope = 'user'),
                  ),
                  ChoiceChip(
                    label: Text(
                      widget.projectId.isEmpty
                          ? '项目（未选择）'
                          : memScopeCn('project', widget.projectName.isEmpty ? widget.projectId : widget.projectName),
                      style: const TextStyle(fontSize: 11.5),
                    ),
                    selected: _scope == 'project',
                    onSelected: widget.projectId.isEmpty ? null : (_) => setState(() => _scope = 'project'),
                  ),
                ],
              ),
              const SizedBox(height: 10),
              Row(
                children: [
                  Text('有效期', style: TextStyle(color: Wb.dim, fontSize: 11)),
                  const SizedBox(width: 10),
                  DropdownButton<int>(
                    value: _expireDays,
                    dropdownColor: Wb.surface,
                    style: TextStyle(color: Wb.text, fontSize: 12),
                    items: const [
                      DropdownMenuItem(value: 0, child: Text('永久')),
                      DropdownMenuItem(value: 7, child: Text('7 天')),
                      DropdownMenuItem(value: 30, child: Text('30 天')),
                      DropdownMenuItem(value: 90, child: Text('90 天')),
                    ],
                    onChanged: (v) => setState(() {
                      _expiryEdited = true;
                      _expireDays = v ?? 0;
                    }),
                  ),
                  const Spacer(),
                  Text('置顶', style: TextStyle(color: Wb.dim, fontSize: 11)),
                  Switch(
                    value: _pinned,
                    onChanged: (v) => setState(() => _pinned = v),
                  ),
                ],
              ),
              if (_err.isNotEmpty)
                Padding(
                  padding: const EdgeInsets.only(top: 4),
                  child: Text(_err, style: TextStyle(color: Wb.err, fontSize: 11.5)),
                ),
            ],
          ),
        ),
      ),
      actions: [
        TextButton(
          onPressed: _busy ? null : () => Navigator.of(context).pop(false),
          child: const Text('取消'),
        ),
        FilledButton(
          onPressed: _busy ? null : _save,
          child: Text(_busy ? '保存中…' : '保存'),
        ),
      ],
    );
  }

  InputDecoration _deco(String hint) => InputDecoration(
        hintText: hint,
        hintStyle: TextStyle(color: Wb.dim, fontSize: 11.5),
        isDense: true,
        filled: true,
        fillColor: Wb.c0,
        contentPadding: const EdgeInsets.symmetric(horizontal: 10, vertical: 8),
        border: OutlineInputBorder(
          borderRadius: BorderRadius.circular(8),
          borderSide: BorderSide(color: Wb.line),
        ),
        enabledBorder: OutlineInputBorder(
          borderRadius: BorderRadius.circular(8),
          borderSide: BorderSide(color: Wb.line),
        ),
      );
}

// ============================================================ 记忆中心

class MemoryCenterPanel extends StatefulWidget {
  const MemoryCenterPanel({
    super.key,
    required this.rest,
    required this.ownerId,
    required this.sessionId,
    required this.projectId,
    required this.projectName,
    required this.enabled,
    required this.onEnabledChanged,
    required this.onProjectChanged,
    this.onChanged,
    this.onRunExp,
  });

  final WbRest rest;
  final String? ownerId;
  final String? sessionId;
  final String projectId;
  final String projectName;
  final bool enabled;
  final ValueChanged<bool> onEnabledChanged;
  final void Function(String id, String name) onProjectChanged;
  final VoidCallback? onChanged;

  /// 点「按这条经验执行」：把一段执行指令交回聊天页去发送
  final void Function(String id, String prompt)? onRunExp;

  @override
  State<MemoryCenterPanel> createState() => _MemoryCenterPanelState();
}

class _MemoryCenterPanelState extends State<MemoryCenterPanel> {
  final _search = TextEditingController();
  String _type = 'all';
  String _scope = 'all'; // all | user | project | trash
  List<Map<String, dynamic>>? _items;
  int _trashCount = 0;
  int _pendingCount = 0;
  String _err = '';
  bool _loading = false;
  Map<String, String> _projects = const {};
  int _projectVersion = 0;
  bool _changingProject = false;
  int _listVersion = 0;
  late String _curProjectId = widget.projectId;
  late String _curProjectName = widget.projectName;

  List<Map<String, dynamic>>? _legacy;
  String _legacyErr = '';

  bool _legacyHintShown = false;

  @override
  void initState() {
    super.initState();
    _reloadProjects();
    _reload();
    _loadLegacy();
    _firstRunHint();
  }

  @override
  void didUpdateWidget(covariant MemoryCenterPanel oldWidget) {
    super.didUpdateWidget(oldWidget);
    final ownerChanged = oldWidget.ownerId != widget.ownerId;
    if (!ownerChanged && oldWidget.sessionId == widget.sessionId &&
        oldWidget.projectId == widget.projectId && oldWidget.projectName == widget.projectName) {
      return;
    }
    _curProjectId = widget.projectId;
    _curProjectName = widget.projectName;
    _changingProject = false;
    _items = null;
    _trashCount = _pendingCount = 0;
    _err = '';
    if (ownerChanged) {
      _projects = const {};
      _search.clear();
      _legacyHintShown = false;
      _firstRunHint();
    }
    _reloadProjects();
    _reload();
  }

  /// 首次升级进记忆中心：只读扫描旧版 Markdown，数量/来源预览后由用户决定要不要导入。
  Future<void> _firstRunHint() async {
    final owner = widget.ownerId;
    if (owner == null || owner.isEmpty) return;
    if (_legacyHintShown) return;
    _legacyHintShown = true;
    try {
      final seen = await kvGet('memory.legacyScanned.$owner');
      if (seen == '1' || !mounted || owner != widget.ownerId) return;
      final scan = await MemApi.legacyScan(owner);
      if (!mounted || owner != widget.ownerId) return;
      await kvSet('memory.legacyScanned.$owner', '1');
      final items = ((scan['items'] as List?) ?? const []).whereType<Map>().toList();
      final pendingItems = items.where((e) => e['imported'] != true).toList();
      if (pendingItems.isEmpty || !mounted || owner != widget.ownerId) return;
      final scopes = <String>{};
      for (final e in pendingItems) {
        final s = (e['scope'] ?? '').toString();
        scopes.add(s == 'global' ? '全局' : '项目 ${s.replaceFirst('project:', '')}');
      }
      final totalBytes =
          pendingItems.fold<int>(0, (a, e) => a + ((e['bytes'] as num?)?.toInt() ?? 0));
      final go = await showDialog<bool>(
        context: context,
        builder: (ctx) => AlertDialog(
          backgroundColor: Wb.surface,
          title: Text('发现旧版记忆文件', style: TextStyle(color: Wb.text, fontSize: 14)),
          content: Text(
            '只读扫描到 ${pendingItems.length} 个还没导入的 Markdown 记忆文件（来源：${scopes.join('、')}，合计约 ${((totalBytes + 1023) ~/ 1024)} KB）。\n\n原文件保留不动；由你挑要导入的条目，并选择归属到本账号还是当前项目。',
            style: TextStyle(color: Wb.dim, fontSize: 12.5, height: 1.5),
          ),
          actions: [
            TextButton(onPressed: () => Navigator.pop(ctx, false), child: const Text('稍后')),
            FilledButton(onPressed: () => Navigator.pop(ctx, true), child: const Text('去看看')),
          ],
        ),
      );
      if (go == true && mounted && owner == widget.ownerId) await _importLegacy();
    } catch (_) {}
  }

  @override
  void dispose() {
    _search.dispose();
    super.dispose();
  }

  void _toast(String s) {
    if (!mounted) return;
    ScaffoldMessenger.of(context)
      ..hideCurrentSnackBar()
      ..showSnackBar(SnackBar(content: Text(s)));
  }

  Future<void> _reload() async {
    if (!mounted) return;
    final version = ++_listVersion;
    final owner = widget.ownerId;
    if (owner == null || owner.isEmpty) {
      setState(() {
        _items = const [];
        _loading = false;
        _trashCount = 0;
        _pendingCount = 0;
        _err = '未识别账号：请先登录 WorkBuddy 账号';
      });
      return;
    }
    setState(() => _loading = true);
    try {
      final r = await MemApi.list(
        owner: owner,
        projectId: _curProjectId,
        query: _search.text.trim(),
        type: _type,
        scope: _scope,
      );
      if (!mounted || version != _listVersion) return;
      final list = ((r['items'] as List?) ?? const [])
          .whereType<Map>()
          .map((e) => Map<String, dynamic>.from(e))
          .toList();
      setState(() {
        _items = list;
        _trashCount = (r['trashCount'] as num?)?.toInt() ?? 0;
        _pendingCount = (r['pendingCount'] as num?)?.toInt() ?? 0;
        _err = '';
        _loading = false;
      });
    } catch (e) {
      if (mounted && version == _listVersion) {
        setState(() {
          _err = '$e';
          _loading = false;
        });
      }
    }
  }

  Future<void> _loadLegacy() async {
    try {
      final j = await widget.rest.memoryList();
      final l = (j is List ? j : const [])
          .whereType<Map>()
          .map((e) => Map<String, dynamic>.from(e))
          .toList();
      if (mounted) {
        setState(() {
          _legacy = l;
          _legacyErr = '';
        });
      }
    } catch (e) {
      if (mounted) {
        setState(() {
          _legacy = const [];
          _legacyErr = '$e';
        });
      }
    }
  }

  Future<bool> _reloadProjects({bool interactive = false}) async {
    final version = ++_projectVersion;
    final owner = widget.ownerId;
    if (owner == null || owner.isEmpty) return false;
    try {
      final projects = await MemApi.projects(owner);
      if (!mounted || version != _projectVersion) return false;
      setState(() => _projects = projects);
      return true;
    } catch (_) {
      // 名称暂不可用时，仍允许查看记忆，显示条目自己的项目 ID。
      if (interactive && mounted && version == _projectVersion) _toast('未能读取项目列表，请重试');
      return false;
    }
  }

  Future<void> _changeProject(String id, String name) async {
    final version = ++_projectVersion;
    final owner = widget.ownerId;
    final sid = widget.sessionId;
    if (owner == null || sid == null) {
      _toast('会话还没连上，稍后再试');
      return;
    }
    setState(() => _changingProject = true);
    final Map<String, dynamic> r;
    try {
      r = await MemApi.setProject(sessionId: sid, owner: owner, projectId: id);
    } catch (_) {
      if (mounted && version == _projectVersion) _toast('切换项目失败，请重试');
      return;
    } finally {
      if (mounted && version == _projectVersion) setState(() => _changingProject = false);
    }
    if (!mounted || version != _projectVersion) return;
    if (r['ok'] != true) {
      _toast((r['error'] ?? '切换失败').toString());
      return;
    }
    setState(() {
      _curProjectId = id;
      _curProjectName = name;
      if (_scope == 'project') _items = null;
      if (id.isNotEmpty) _projects = {..._projects, id: name};
    });
    widget.onProjectChanged(id, name);
    _reload();
  }

  Future<void> _pickProject() async {
    if (_changingProject) return;
    final owner = widget.ownerId;
    if (owner == null || owner.isEmpty || widget.sessionId == null) {
      _toast('会话还没连上，稍后再试');
      return;
    }
    final loaded = await _reloadProjects(interactive: true);
    if (!loaded || !mounted || owner != widget.ownerId) return;
    final version = _projectVersion;
    final picked = await showModalBottomSheet<Map<String, dynamic>>(
      context: context,
      backgroundColor: Wb.c0,
      isScrollControlled: true,
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, setLocal) {
          final ctl = TextEditingController();
          return SafeArea(
            child: Padding(
              padding: EdgeInsets.only(bottom: MediaQuery.of(ctx).viewInsets.bottom),
              child: SingleChildScrollView(
                padding: const EdgeInsets.fromLTRB(16, 14, 16, 16),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Text('当前项目（与会话绑定）',
                        style: TextStyle(color: Wb.text, fontSize: 14, fontWeight: FontWeight.w600)),
                    const SizedBox(height: 4),
                    Text('未选择时只查本账号通用记忆；项目记忆只在其绑定的会话里生效。',
                        style: TextStyle(color: Wb.dim, fontSize: 11)),
                    const SizedBox(height: 8),
                    ListTile(
                      dense: true,
                      contentPadding: EdgeInsets.zero,
                      leading: Icon(Icons.close,
                          size: 18, color: _curProjectId.isEmpty ? Wb.accent : Wb.dim),
                      title: Text('不选择项目', style: TextStyle(color: Wb.text, fontSize: 13)),
                      onTap: () => Navigator.pop(ctx, {'id': '', 'name': ''}),
                    ),
                    for (final p in _projects.entries)
                      ListTile(
                        dense: true,
                        contentPadding: EdgeInsets.zero,
                        leading: Icon(Icons.folder_outlined,
                            size: 18,
                            color: p.key == _curProjectId ? Wb.accent : Wb.dim),
                        title: Text(p.value,
                            style: TextStyle(color: Wb.text, fontSize: 13)),
                        onTap: () => Navigator.pop(ctx, {'id': p.key, 'name': p.value}),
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
                            if (name.isEmpty || !mounted || version != _projectVersion) return;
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
          );
        },
      ),
    );
    if (picked == null || !mounted || version != _projectVersion) return;
    await _changeProject(
      (picked['id'] ?? '').toString(),
      (picked['name'] ?? '').toString(),
    );
  }

  Future<void> _create() async {
    final owner = widget.ownerId;
    if (owner == null || owner.isEmpty) {
      _toast('未识别账号，不能保存记忆');
      return;
    }
    final ok = await showMemoryEditDialog(
      context,
      ownerId: owner,
      projectId: _curProjectId,
      projectName: _curProjectName,
    );
    if (ok) {
      _toast('已保存');
      _reload();
      widget.onChanged?.call();
    }
  }

  String _editingProject(Map<String, dynamic> m) =>
      m['scope'] == 'project' ? (m['projectId'] ?? '').toString() : _curProjectId;

  String _editingProjectName(Map<String, dynamic> m) {
    final id = _editingProject(m);
    if (id.isEmpty) return '';
    return _projects[id] ?? (id == _curProjectId && _curProjectName.isNotEmpty ? _curProjectName : id);
  }

  Future<void> _edit(Map<String, dynamic> m) async {
    final owner = widget.ownerId;
    if (owner == null) return;
    final ok = await showMemoryEditDialog(
      context,
      ownerId: owner,
      projectId: _editingProject(m),
      projectName: _editingProjectName(m),
      existing: m,
    );
    if (ok) {
      _toast('已保存');
      _reload();
      widget.onChanged?.call();
    }
  }

  Future<void> _togglePin(Map<String, dynamic> m) async {
    final owner = widget.ownerId;
    if (owner == null) return;
    final cur = (m['pinned'] ?? 0) == 1;
    await MemApi.pin(id: (m['id'] ?? '').toString(), owner: owner, pinned: !cur);
    _reload();
    widget.onChanged?.call();
  }

  Future<void> _toggleState(Map<String, dynamic> m) async {
    final owner = widget.ownerId;
    if (owner == null) return;
    final cur = (m['state'] ?? 'active').toString();
    await MemApi.setState(
      id: (m['id'] ?? '').toString(),
      owner: owner,
      state: cur == 'active' ? 'disabled' : 'active',
    );
    _reload();
    widget.onChanged?.call();
  }

  Future<void> _toTrash(Map<String, dynamic> m) async {
    final owner = widget.ownerId;
    if (owner == null) return;
    final ok = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        backgroundColor: Wb.surface,
        title: Text('移到回收站', style: TextStyle(color: Wb.text, fontSize: 14)),
        content: Text('「${m['summary'] ?? ''}」\n移到回收站后不再被引用，可以恢复。',
            style: TextStyle(color: Wb.dim, fontSize: 12.5)),
        actions: [
          TextButton(onPressed: () => Navigator.pop(ctx, false), child: const Text('取消')),
          TextButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: Text('移入回收站', style: TextStyle(color: Wb.err)),
          ),
        ],
      ),
    );
    if (ok != true) return;
    final r = await MemApi.trash(id: (m['id'] ?? '').toString(), owner: owner);
    if (r['ok'] != true) {
      _toast('删除失败：${r['error'] ?? '未知错误'}');
    }
    _reload();
    widget.onChanged?.call();
  }

  Future<void> _restore(Map<String, dynamic> m) async {
    final owner = widget.ownerId;
    if (owner == null) return;
    final r = await MemApi.restore(id: (m['id'] ?? '').toString(), owner: owner);
    if (r['ok'] != true) {
      _toast((r['error'] ?? '恢复失败').toString());
    }
    _reload();
    widget.onChanged?.call();
  }

  Future<void> _purge(Map<String, dynamic> m) async {
    final owner = widget.ownerId;
    if (owner == null) return;
    final ok = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        backgroundColor: Wb.surface,
        title: Text('彻底删除', style: TextStyle(color: Wb.text, fontSize: 14)),
        content: Text('「${m['summary'] ?? ''}」将被永久删除，不能恢复。',
            style: TextStyle(color: Wb.dim, fontSize: 12.5)),
        actions: [
          TextButton(onPressed: () => Navigator.pop(ctx, false), child: const Text('取消')),
          TextButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: Text('彻底删除', style: TextStyle(color: Wb.err)),
          ),
        ],
      ),
    );
    if (ok != true) return;
    await MemApi.purge(id: (m['id'] ?? '').toString(), owner: owner);
    _reload();
    widget.onChanged?.call();
  }

  Future<void> _export() async {
    final owner = widget.ownerId;
    if (owner == null) return;
    try {
      final r = await MemApi.exportAll(owner);
      final j = (r['json'] ?? '').toString();
      if (j.isEmpty) {
        _toast('没有可导出的记忆');
        return;
      }
      final list = (jsonDecode(j)['items'] as List?) ?? const [];
      if (!mounted) return;
      await showDialog<void>(
        context: context,
        builder: (ctx) => AlertDialog(
          backgroundColor: Wb.surface,
          title: Text('导出记忆 · ${list.length} 条', style: TextStyle(color: Wb.text, fontSize: 14)),
          content: SizedBox(
            width: double.maxFinite,
            height: 320,
            child: SingleChildScrollView(
              child: SelectableText(j, style: TextStyle(color: Wb.text, fontSize: 10.5, fontFamily: 'monospace')),
            ),
          ),
          actions: [
            TextButton(onPressed: () => Navigator.pop(ctx), child: const Text('关闭')),
          ],
        ),
      );
    } catch (e) {
      _toast('导出失败：$e');
    }
  }

  Future<void> _importLegacy() async {
    final owner = widget.ownerId;
    if (owner == null || owner.isEmpty) {
      _toast('未识别账号，不能导入');
      return;
    }
    Map<String, dynamic> scan;
    try {
      scan = await MemApi.legacyScan(owner);
    } catch (e) {
      _toast('扫描旧记忆失败：$e');
      return;
    }
    final entries = ((scan['items'] as List?) ?? const [])
        .whereType<Map>()
        .map((e) => Map<String, dynamic>.from(e))
        .toList();
    if (entries.isEmpty) {
      _toast('没有找到旧版 Markdown 记忆文件');
      return;
    }
    if (!mounted) return;
    final checked = <String>{}; // path
    var bulkScope = _curProjectId.isEmpty ? 'user' : 'project';
    final picked = await showDialog<List<Map<String, dynamic>>>(
      context: context,
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, setLocal) => AlertDialog(
          backgroundColor: Wb.surface,
          title: Text('导入旧版记忆文件', style: TextStyle(color: Wb.text, fontSize: 14)),
          content: SizedBox(
            width: double.maxFinite,
            height: 400,
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text('保留原文件，按来源和内容去重。每份文件每轮最多引用一个相关正文片段。',
                    style: TextStyle(color: Wb.dim, fontSize: 11, height: 1.4)),
                const SizedBox(height: 6),
                Wrap(
                  spacing: 6,
                  children: [
                    ChoiceChip(
                      label: const Text('导入到本账号', style: TextStyle(fontSize: 11)),
                      selected: bulkScope == 'user',
                      onSelected: (_) => setLocal(() => bulkScope = 'user'),
                    ),
                    ChoiceChip(
                      label: Text(_curProjectName.isEmpty ? '导入到当前项目（未选）' : '导入到项目 · $_curProjectName',
                          style: const TextStyle(fontSize: 11)),
                      selected: bulkScope == 'project',
                      onSelected: _curProjectId.isEmpty ? null : (_) => setLocal(() => bulkScope = 'project'),
                    ),
                  ],
                ),
                const SizedBox(height: 6),
                Expanded(
                  child: ListView(
                    children: [
                      for (final e in entries)
                        CheckboxListTile(
                          dense: true,
                          contentPadding: EdgeInsets.zero,
                          value: checked.contains(e['path']),
                          onChanged: e['oversized'] == true || e['imported'] == true ? null : (v) {
                            setLocal(() {
                              if (v == true) {
                                checked.add(e['path'].toString());
                              } else {
                                checked.remove(e['path'].toString());
                              }
                            });
                          },
                          title: Text(
                            '${e['name']}  ·  ${e['scope']}  ·  ${e['bytes']} 字节'
                            '${e['oversized'] == true ? '  ·  文件过大，已跳过' : ''}${e['imported'] == true ? '  ·  已导入' : ''}',
                            style: TextStyle(color: Wb.text, fontSize: 12),
                          ),
                          subtitle: Text(
                            (e['preview'] ?? '').toString(),
                            maxLines: 2,
                            overflow: TextOverflow.ellipsis,
                            style: TextStyle(color: Wb.dim, fontSize: 10.5),
                          ),
                        ),
                    ],
                  ),
                ),
              ],
            ),
          ),
          actions: [
            TextButton(onPressed: () => Navigator.pop(ctx), child: const Text('取消')),
            FilledButton(
              onPressed: checked.isEmpty
                  ? null
                  : () {
                      final picks = <Map<String, dynamic>>[];
                      for (final e in entries) {
                        if (!checked.contains(e['path'])) continue;
                        picks.add({
          'path': e['path'],
          'hash': e['hash'],
                          'scope': bulkScope,
                          'projectId': bulkScope == 'project' ? _curProjectId : '',
                          'name': e['name'],
                        });
                      }
                      Navigator.pop(ctx, picks);
                    },
              child: Text('导入所选（${checked.length}）'),
            ),
          ],
        ),
      ),
    );
    if (picked == null || picked.isEmpty) return;
    try {
      final r = await MemApi.legacyImport(owner: owner, projectId: _curProjectId, picks: picked);
      _toast('导入 ${r['imported'] ?? 0} 条，跳过 ${r['skipped'] ?? 0} 条（重复、文件变动、敏感内容或读取失败）');
      _reload();
      widget.onChanged?.call();
    } catch (e) {
      _toast('导入失败：$e');
    }
  }

  @override
  Widget build(BuildContext context) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        // 总开关
        Container(
          padding: const EdgeInsets.fromLTRB(10, 4, 4, 4),
          decoration: _cardDeco(),
          child: Row(
            children: [
              Icon(Icons.psychology_outlined, size: 18, color: widget.enabled ? Wb.accent : Wb.dim),
              const SizedBox(width: 8),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text('智能记忆（本机）', style: TextStyle(color: Wb.text, fontSize: 13)),
                    Text(
                      widget.enabled
                          ? '相关记忆会随消息发给模型并保留在会话中。自动学习只生成待确认候选。' 
                          : '本机智能记忆已关闭。引擎仍可使用原生记忆，已有历史会保留。',
                      style: TextStyle(color: Wb.dim, fontSize: 10.5, height: 1.4),
                    ),
                  ],
                ),
              ),
              Switch(value: widget.enabled, onChanged: (value) {
                Navigator.of(context).pop();
                widget.onEnabledChanged(value);
              }),
            ],
          ),
        ),
        const SizedBox(height: 8),
        // 当前项目
        Row(
          children: [
            Icon(Icons.folder_outlined, size: 15, color: Wb.dim),
            const SizedBox(width: 4),
            Expanded(
              child: Text(
                '当前项目：${_curProjectName.isEmpty ? '未选择（只查本账号通用记忆）' : _curProjectName}',
                style: TextStyle(color: Wb.text, fontSize: 12),
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
              ),
            ),
            TextButton(
              onPressed: _changingProject ? null : _pickProject,
              child: const Text('选择/新建', style: TextStyle(fontSize: 11.5)),
            ),
          ],
        ),
        // 搜索
        TextField(
          controller: _search,
          style: TextStyle(color: Wb.text, fontSize: 13),
          decoration: InputDecoration(
            hintText: '搜索记忆（关键词 / 标签 / 事实键）',
            hintStyle: TextStyle(color: Wb.dim, fontSize: 12),
            prefixIcon: Icon(Icons.search, size: 18, color: Wb.dim),
            isDense: true,
            filled: true,
            fillColor: Wb.surface,
            contentPadding: const EdgeInsets.symmetric(horizontal: 10, vertical: 10),
            border: OutlineInputBorder(borderRadius: BorderRadius.circular(8), borderSide: BorderSide(color: Wb.line)),
            enabledBorder: OutlineInputBorder(borderRadius: BorderRadius.circular(8), borderSide: BorderSide(color: Wb.line)),
          ),
          onChanged: (_) => _reload(),
        ),
        const SizedBox(height: 8),
        // 范围筛选
        Wrap(
          spacing: 6,
          runSpacing: 4,
          children: [
            for (final e in <List<String>>[
              ['all', '全部'],
              ['pending', _pendingCount > 0 ? '待确认 $_pendingCount' : '待确认'],
              ['user', '本账号'],
              ['project', _curProjectId.isEmpty ? '全部项目' : '当前项目'],
              ['trash', '回收站'],
            ])
              ChoiceChip(
                label: Text(e[1], style: const TextStyle(fontSize: 11)),
                selected: _scope == e[0],
                onSelected: (_) {
                  setState(() => _scope = e[0]);
                  _reload();
                },
              ),
          ],
        ),
        const SizedBox(height: 4),
        // 类型筛选
        Wrap(
          spacing: 6,
          runSpacing: 4,
          children: [
            ChoiceChip(
              label: const Text('所有类型', style: TextStyle(fontSize: 11)),
              selected: _type == 'all',
              onSelected: (_) {
                setState(() => _type = 'all');
                _reload();
              },
            ),
            for (final e in kMemTypeCn.entries)
              ChoiceChip(
                label: Text(e.value, style: const TextStyle(fontSize: 11)),
                selected: _type == e.key,
                onSelected: (_) {
                  setState(() => _type = e.key);
                  _reload();
                },
              ),
          ],
        ),
        const SizedBox(height: 8),
        Row(
          children: [
            wbBtn('新建记忆', _create, primary: true),
            wbBtn('导入旧文件', _importLegacy),
            wbBtn('导出', _export),
          ],
        ),
        const SizedBox(height: 2),
        Text(
          '共 ${_items?.length ?? 0} 条'
          '${_pendingCount > 0 ? ' · 待确认 $_pendingCount 条' : ''}'
          '${_trashCount > 0 ? ' · 回收站 $_trashCount 条' : ''}'
          '${_loading ? ' · 读取中…' : ''}',
          style: TextStyle(color: Wb.dim, fontSize: 10.5),
        ),
        const SizedBox(height: 6),
        if (_err.isNotEmpty)
          Text(_err, style: TextStyle(color: Wb.err, fontSize: 12)),
        if (_items != null && _items!.isEmpty && _err.isEmpty)
          Padding(
            padding: const EdgeInsets.symmetric(vertical: 10),
            child: Text(
              _scope == 'trash'
                  ? '回收站是空的'
                  : _scope == 'pending'
                      ? '没有待确认的候选。说「以后…」「记住…」、纠正上一轮，或在操作成功后说「好了」，会自动生成候选到这里。'
                      : '还没有记忆。可以点「新建记忆」、长按聊天消息「记住」，或从旧版 Markdown 导入。',
              style: TextStyle(color: Wb.dim, fontSize: 12, height: 1.5),
            ),
          ),
        for (final m in _items ?? const <Map<String, dynamic>>[]) _row(m),
        const SizedBox(height: 14),
        _legacySection(),
      ],
    );
  }

  // ---------------------------------------------------------- 待确认候选（自动学习）

  Widget _pendingRow(Map<String, dynamic> m) {
    final type = (m['type'] ?? 'pref').toString();
    final scope = (m['scope'] ?? 'user').toString();
    final reason = (m['candidateReason'] ?? '').toString();
    int hits = 1;
    try {
      final ev = m['evidence'];
      if (ev is String && ev.isNotEmpty) {
        final j = jsonDecode(ev);
        if (j is Map && j['hits'] is num) hits = (j['hits'] as num).toInt();
      }
    } catch (_) {}
    final sub = <String>[
      kMemTypeCn[type] ?? type,
      memScopeCn(scope, _editingProjectName(m)),
      if (reason.isNotEmpty) reason,
      if (hits > 1) '出现 $hits 次',
    ].join(' · ');
    return Container(
      margin: const EdgeInsets.only(bottom: 6),
      decoration: _cardDeco(),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          ListTile(
            dense: true,
            contentPadding: const EdgeInsets.fromLTRB(10, 2, 4, 0),
            title: Text(
              (m['summary'] ?? '').toString(),
              maxLines: 3,
              overflow: TextOverflow.ellipsis,
              style: TextStyle(color: Wb.text, fontSize: 12.5, height: 1.4),
            ),
            subtitle: Text(sub, style: TextStyle(color: Wb.dim, fontSize: 10.5)),
            onTap: () => _editCandidate(m),
          ),
          Padding(
            padding: const EdgeInsets.only(left: 4, bottom: 2),
            child: Row(
              children: [
                TextButton(
                  onPressed: () => _confirmCandidate(m),
                  child: Text('确认保存', style: TextStyle(color: Wb.accent, fontSize: 12)),
                ),
                TextButton(
                  onPressed: () => _editCandidate(m),
                  child: Text('编辑', style: TextStyle(color: Wb.dim, fontSize: 12)),
                ),
                TextButton(
                  onPressed: () => _rejectCandidate(m),
                  child: Text('忽略', style: TextStyle(color: Wb.dim, fontSize: 12)),
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }

  Map<String, dynamic> _candidatePayload(Map<String, dynamic> m) => <String, dynamic>{
        'owner': widget.ownerId,
        'id': (m['id'] ?? '').toString(),
        if (m['revision'] != null) 'revision': m['revision'],
        'summary': m['summary'] ?? '',
        'body': m['body'] ?? '',
        'tags': m['tags'] ?? '',
        'factKey': m['factKey'] ?? '',
        'type': m['type'] ?? 'pref',
        'scope': m['scope'] ?? 'user',
        if ((m['projectId'] ?? '').toString().isNotEmpty) 'projectId': m['projectId'],
        'pinned': m['pinned'] ?? 0,
        'expiresAt': m['expiresAt'] ?? 0,
        'source': 'auto',
        'goal': m['goal'] ?? '',
        'preconditions': m['preconditions'] ?? '',
        'steps': m['steps'] ?? '',
        'successCriteria': m['successCriteria'] ?? '',
        'appPackage': m['appPackage'] ?? '',
        'appVersion': m['appVersion'] ?? '',
        'confirm': true,
        'reason': 'confirm',
      };

  Future<void> _confirmCandidate(Map<String, dynamic> m) async {
    final owner = widget.ownerId;
    if (owner == null) return;
    try {
      final r = await MemApi.save(_candidatePayload(m));
      if (!mounted || owner != widget.ownerId) return;
      if (r['ok'] == true) {
        _toast('已确认保存');
        _reload();
        widget.onChanged?.call();
      } else {
        _toast((r['error'] ?? '确认失败').toString());
      }
    } catch (e) {
      _toast('确认失败：$e');
    }
  }

  Future<void> _editCandidate(Map<String, dynamic> m) async {
    final owner = widget.ownerId;
    if (owner == null) return;
    final ok = await showMemoryEditDialog(
      context,
      ownerId: owner,
      projectId: _editingProject(m),
      projectName: _editingProjectName(m),
      existing: m,
    );
    if (ok) {
      _toast('已确认保存');
      _reload();
      widget.onChanged?.call();
    }
  }

  Future<void> _rejectCandidate(Map<String, dynamic> m) async {
    final owner = widget.ownerId;
    if (owner == null) return;
    try {
      final r = await MemApi.reject(id: (m['id'] ?? '').toString(), owner: owner);
      if (!mounted) return;
      if (r['ok'] == true) {
        _toast('已忽略这条候选');
        _reload();
      } else {
        _toast('忽略失败');
      }
    } catch (e) {
      _toast('忽略失败：$e');
    }
  }

  /// 按这条经验执行：把「先重新识别当前界面」的执行指令交回聊天页，由 Agent 逐步操作
  void _runExp(Map<String, dynamic> m) {
    final cb = widget.onRunExp;
    if (cb == null) return;
    if (!widget.enabled || m['state'] != 'active') {
      _toast('请先开启智能记忆并启用这条经验');
      return;
    }
    if (m['scope'] == 'project' && m['projectId'] != _curProjectId) {
      _toast('请在对应项目的新会话里使用这条经验');
      return;
    }
    final id = (m['id'] ?? '').toString();
    final goal = (m['goal'] ?? '').toString().trim().isNotEmpty
        ? (m['goal'] ?? '').toString().trim()
        : (m['summary'] ?? '').toString().trim();
    final prompt = '按经验记忆 #$id 执行：$goal\n（先重新识别当前界面再按步骤操作；完成后按成功判据自查并回报结果）';
    Navigator.of(context).pop();
    cb(id, prompt);
  }

  Future<void> _verifyExp(Map<String, dynamic> m, bool ok) async {
    final owner = widget.ownerId;
    if (owner == null) return;
    try {
      final r = await MemApi.verifyExp(id: (m['id'] ?? '').toString(), owner: owner, ok: ok);
      if (!mounted) return;
      if (r['ok'] != true) {
        _toast((r['error'] ?? '操作失败').toString());
        return;
      }
      if (ok) {
        _toast('已记为验证成功（累计成功 ${r['successCount'] ?? 0} 次）');
      } else if ((r['state'] ?? '') == 'disabled') {
        _toast('连续失败 ${r['failCount'] ?? 3} 次，已自动停用，请复核步骤');
      } else {
        _toast('已记为验证失败（连续失败 ${r['failCount'] ?? 1} 次）');
      }
      _reload();
    } catch (e) {
      _toast('操作失败：$e');
    }
  }

  Widget _row(Map<String, dynamic> m) {
    if ((m['state'] ?? '') == 'pending') return _pendingRow(m);
    final trashed = (m['state'] ?? '') == 'trashed';
    final disabled = (m['state'] ?? '') == 'disabled';
    final pinned = (m['pinned'] ?? 0) == 1;
    final type = (m['type'] ?? 'pref').toString();
    final scope = (m['scope'] ?? 'user').toString();
    final factKey = (m['factKey'] ?? '').toString();
    final updated = (m['updatedAt'] as num?)?.toInt() ?? 0;
    final expires = (m['expiresAt'] as num?)?.toInt() ?? 0;
    final expired = expires > 0 && expires < DateTime.now().millisecondsSinceEpoch;
    final src = (m['source'] ?? 'manual').toString();
    final srcCn = src == 'chat'
        ? '来自聊天'
        : src == 'legacy'
            ? '旧文件导入'
            : src == 'import'
                ? '导入'
                : '手动';
    final sub = <String>[
      kMemTypeCn[type] ?? type,
      memScopeCn(scope, _editingProjectName(m)),
      if (factKey.isNotEmpty) factKey,
      if (updated > 0) _fmtTime(updated),
      srcCn,
      if (expires > 0) expired ? '已过期' : '有效至 ${_fmtTime(expires).replaceAll('前', '')}',
      if (type == 'exp' && ((m['successCount'] ?? 0) != 0 || (m['failCount'] ?? 0) != 0))
        '成功 ${m['successCount'] ?? 0} · 连续失败 ${m['failCount'] ?? 0}',
      if ((m['reviewNote'] ?? '').toString().isNotEmpty) (m['reviewNote'] ?? '').toString(),
      if (disabled) '已停用',
      if (pinned) '已置顶',
    ].join(' · ');
    return Container(
      margin: const EdgeInsets.only(bottom: 6),
      decoration: _cardDeco(),
      child: ListTile(
        dense: true,
        contentPadding: const EdgeInsets.fromLTRB(10, 2, 4, 2),
        title: Text(
          (m['summary'] ?? '').toString(),
          maxLines: 2,
          overflow: TextOverflow.ellipsis,
          style: TextStyle(
            color: trashed || disabled ? Wb.dim : Wb.text,
            fontSize: 12.5,
            height: 1.4,
          ),
        ),
        subtitle: Text(sub, style: TextStyle(color: Wb.dim, fontSize: 10.5)),
        onTap: trashed ? null : () => _edit(m),
        trailing: PopupMenuButton<String>(
          icon: Icon(Icons.more_vert, size: 17, color: Wb.dim),
          padding: EdgeInsets.zero,
          onSelected: (v) {
            if (v == 'edit') _edit(m);
            if (v == 'pin') _togglePin(m);
            if (v == 'state') _toggleState(m);
            if (v == 'trash') _toTrash(m);
            if (v == 'restore') _restore(m);
            if (v == 'purge') _purge(m);
            if (v == 'runExp') _runExp(m);
            if (v == 'expOk') _verifyExp(m, true);
            if (v == 'expFail') _verifyExp(m, false);
          },
          itemBuilder: (_) => trashed
              ? const [
                  PopupMenuItem(value: 'restore', child: Text('恢复', style: TextStyle(fontSize: 12.5))),
                  PopupMenuItem(value: 'purge', child: Text('彻底删除', style: TextStyle(fontSize: 12.5))),
                ]
              : [
                  const PopupMenuItem(value: 'edit', child: Text('编辑', style: TextStyle(fontSize: 12.5))),
                  if (type == 'exp') ...[
                    const PopupMenuItem(value: 'runExp', child: Text('填入经验，确认后发送', style: TextStyle(fontSize: 12.5))),
                    const PopupMenuItem(value: 'expOk', child: Text('验证成功', style: TextStyle(fontSize: 12.5))),
                    const PopupMenuItem(value: 'expFail', child: Text('验证失败', style: TextStyle(fontSize: 12.5))),
                  ],
                  PopupMenuItem(
                      value: 'pin',
                      child: Text(pinned ? '取消固定' : '固定', style: const TextStyle(fontSize: 12.5))),
                  PopupMenuItem(
                      value: 'state',
                      child: Text(disabled ? '启用' : '停用',
                          style: const TextStyle(fontSize: 12.5))),
                  const PopupMenuItem(value: 'trash', child: Text('移到回收站', style: TextStyle(fontSize: 12.5))),
                ],
        ),
      ),
    );
  }

  // ---------------------------------------------------------- 旧版 Markdown 文件（原入口）

  Widget _legacySection() {
    return Theme(
      data: Theme.of(context).copyWith(dividerColor: Colors.transparent),
      child: ExpansionTile(
        tilePadding: EdgeInsets.zero,
        childrenPadding: EdgeInsets.zero,
        dense: true,
        title: Text('旧版 Markdown 记忆（原文件入口）',
            style: TextStyle(color: Wb.dim, fontSize: 12, fontWeight: FontWeight.w500)),
        children: [
          Row(
            children: [
              wbBtn('新建 md', _legacyCreate),
              wbBtn('刷新', _loadLegacy),
            ],
          ),
          if (_legacyErr.isNotEmpty)
            Padding(
              padding: const EdgeInsets.only(bottom: 6),
              child: Text('读不到旧记忆：$_legacyErr', style: TextStyle(color: Wb.err, fontSize: 11.5)),
            )
          else if (_legacy == null)
            Text('读取中…', style: TextStyle(color: Wb.dim, fontSize: 11.5))
          else if (_legacy!.isEmpty)
            Text('还没有旧版记忆文件', style: TextStyle(color: Wb.dim, fontSize: 11.5))
          else
            for (final m in _legacy!)
              ListTile(
                dense: true,
                contentPadding: EdgeInsets.zero,
                title: Text((m['f'] ?? m['name'] ?? '').toString(),
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(color: Wb.text, fontSize: 12, fontFamily: 'monospace')),
                subtitle: Text('${(m['bytes'] ?? 0)} 字节 · ${m['scope'] ?? ''}',
                    style: TextStyle(color: Wb.dim, fontSize: 10.5)),
                trailing: IconButton(
                  icon: Icon(Icons.delete_outline, size: 17, color: Wb.dim),
                  onPressed: () => _legacyDelete((m['f'] ?? '').toString(), (m['name'] ?? '').toString()),
                ),
                onTap: () => _legacyEdit((m['f'] ?? '').toString(), (m['name'] ?? '').toString()),
              ),
        ],
      ),
    );
  }

  Future<void> _legacyCreate() async {
    final name = TextEditingController(text: '新记忆.md');
    final proj = (_legacy ?? const <Map<String, dynamic>>[])
        .map((e) => (e['scope'] ?? '').toString())
        .firstWhere((s) => s.startsWith('project/'), orElse: () => '');
    var useProject = proj.isNotEmpty;
    final ok = await showDialog<bool>(
      context: context,
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, setLocal) => AlertDialog(
          backgroundColor: Wb.surface,
          title: Text('新建记忆文件', style: TextStyle(color: Wb.text, fontSize: 14)),
          content: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              TextField(
                controller: name,
                style: TextStyle(color: Wb.text, fontSize: 13),
                decoration: const InputDecoration(hintText: '文件名，必须以 .md 结尾'),
              ),
              if (proj.isNotEmpty)
                CheckboxListTile(
                  dense: true,
                  contentPadding: EdgeInsets.zero,
                  value: useProject,
                  activeColor: Wb.accent,
                  onChanged: (v) => setLocal(() => useProject = v == true),
                  title: Text('放进已有项目目录（$proj）', style: TextStyle(color: Wb.text, fontSize: 12)),
                  subtitle: Text('不勾写进全局目录', style: TextStyle(color: Wb.dim, fontSize: 10.5)),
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
    final f = useProject && proj.isNotEmpty ? '$proj/$n' : 'global/$n';
    try {
      await widget.rest.saveMemory(f, '# $n\n\n');
      await _loadLegacy();
      _toast('已创建 $f');
    } catch (e) {
      _toast('创建失败：$e');
    }
  }

  Future<void> _legacyDelete(String f, String name) async {
    final ok = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        backgroundColor: Wb.surface,
        title: Text('删除记忆文件', style: TextStyle(color: Wb.text, fontSize: 14)),
        content: Text('删除 $name？不能恢复。', style: TextStyle(color: Wb.dim, fontSize: 12.5)),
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
      await _loadLegacy();
      _toast('已删除');
    } catch (e) {
      _toast('删除失败：$e');
    }
  }

  Future<void> _legacyEdit(String f, String name) async {
    final ctl = TextEditingController();
    var loaded = false;
    var loadErr = '';
    try {
      ctl.text = await widget.rest.memoryText(f);
      loaded = true;
    } catch (e) {
      loadErr = '$e';
    }
    if (!mounted) return;
    await showDialog<void>(
      context: context,
      builder: (ctx) => AlertDialog(
        backgroundColor: Wb.surface,
        title: Text(name, style: TextStyle(color: Wb.text, fontSize: 14)),
        content: SizedBox(
          width: double.maxFinite,
          height: 360,
          child: Column(
            children: [
              if (!loaded)
                Padding(
                  padding: const EdgeInsets.only(bottom: 6),
                  child: Text('读取失败，已禁止保存以免把原文件写空：$loadErr',
                      style: TextStyle(color: Wb.err, fontSize: 11.5)),
                ),
              Expanded(
                child: TextField(
                  controller: ctl,
                  enabled: loaded,
                  maxLines: null,
                  expands: true,
                  style: TextStyle(color: Wb.text, fontSize: 12.5, height: 1.55),
                  decoration: const InputDecoration(border: InputBorder.none),
                ),
              ),
            ],
          ),
        ),
        actions: [
          TextButton(onPressed: () => Navigator.pop(ctx), child: const Text('取消')),
          TextButton(
            onPressed: loaded
                ? () async {
                    try {
                      await widget.rest.saveMemory(f, ctl.text, overwrite: true);
                      if (ctx.mounted) Navigator.pop(ctx);
                      _toast('已保存');
                      await _loadLegacy();
                    } catch (e) {
                      if (ctx.mounted) Navigator.pop(ctx);
                      _toast('保存失败：$e');
                    }
                  }
                : null,
            child: const Text('保存'),
          ),
        ],
      ),
    );
  }
}
