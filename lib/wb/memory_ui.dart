import 'dart:convert';

import 'package:flutter/material.dart';

import '../main.dart' show kvGet, kvSet;
import 'language.dart';
import 'memory.dart';
import 'native_messages.dart';
import 'rest.dart';
import 'sheets.dart' show wbBtn, wbTag;
import 'theme.dart';

/// 智能记忆的全部界面：
///   · MemoryRefBar        输入框上方的引用预览条（“将引用 N 条 · 预计 X token”）
///   · showMemRefSheet     展开看内容 / 命中原因 / 移除单条 / 本次不用 / 切项目
///   · showMemoryEditDialog 新建 / 编辑 / 长按消息“记住”
///   · MemoryCenterPanel   记忆中心（搜索、分类、范围、固定、停用、回收站、导入、导出、旧文件入口）

Map<String, String> get memoryTypeLabels => {
  'core': tr.core,
  'pref': tr.preference,
  'project': tr.project,
  'exp': tr.procedure,
  'short': tr.shortTerm,
};

String memoryScopeLabel(String scope, String projectName) =>
    scope == 'project' ? (projectName.isEmpty ? tr.project : tr.projectLabel(projectName.toString())) : tr.accountScope;

String _fmtTime(int ms) {
  if (ms <= 0) return '';
  final d = DateTime.fromMillisecondsSinceEpoch(ms);
  final now = DateTime.now();
  final diff = now.difference(d);
  if (diff.inMinutes < 1) return tr.justNow;
  if (diff.inHours < 1) return tr.minutesAgo(diff.inMinutes.toString());
  if (diff.inDays < 1) return tr.hoursAgo(diff.inHours.toString());
  if (diff.inDays < 30) return tr.daysAgo(diff.inDays.toString());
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
    this.previousCount = 0,
    this.hasRepeat = false,
    this.canRepeat = true,
    required this.tokens,
    required this.onOpen,
  });

  final int count;
  final int previousCount;
  final bool hasRepeat;
  final bool canRepeat;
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
                  count == 0
                      ? tr.usedBefore(previousCount.toString(), canRepeat ? tr.noRepeat : tr.lowBudget)
                      : tokens > 0
                          ? tr.willUse(count.toString(), hasRepeat ? tr.includesRepeat : '', tokens.toString())
                          : tr.waitingEstimate(count.toString()),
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
              child: Text(count == 0 && canRepeat ? tr.reuse : tr.view, style: TextStyle(fontSize: 11.5, color: Wb.accent)),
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
  bool busy = false,
  ValueChanged<String>? onRepeat,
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
      busy: busy,
      onRepeat: onRepeat,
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
    required this.busy,
    required this.onRepeat,
    required this.onSkipTurn,
    required this.onPickProject,
  });

  final MemSelection sel;
  final String projectName;
  final ValueChanged<String> onRemove;
  final bool busy;
  final ValueChanged<String>? onRepeat;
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
                    child: Text(_items.isEmpty ? tr.previousMemories : tr.selectedMemories,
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
                      tr.referenceHelp(widget.sel.remaining.toString()),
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
                                  child: wbTag(memoryTypeLabels[it.type] ?? it.type, color: Wb.accent),
                                ),
                                const SizedBox(width: 4),
                                Expanded(
                                  child: Text(it.summary,
                                      style: TextStyle(color: Wb.text, fontSize: 12.5, height: 1.45)),
                                ),
                                IconButton(
                                  tooltip: tr.removeReference,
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
                                Text(tr.itemTokenCost(it.repeated ? tr.reusePrefix : '', it.tokens.toString()),
                                    style: TextStyle(color: Wb.dim, fontSize: 10.5)),
                                for (final r in it.reasons)
                                  Text('· ${memoryReason(r)}', style: TextStyle(color: Wb.dim, fontSize: 10.5)),
                              ],
                            ),
                          ],
                        ),
                      ),
                  if (widget.sel.previous.isNotEmpty && widget.onRepeat != null) ...[
                    Text(widget.busy ? tr.reusePaused : tr.reuseCostHelp,
                        style: TextStyle(color: Wb.dim, fontSize: 11.5)),
                    for (final it in widget.sel.previous)
                      ListTile(
                        dense: true,
                        contentPadding: EdgeInsets.zero,
                        title: Text(it.summary, style: TextStyle(color: Wb.text, fontSize: 12.5)),
                        subtitle: Text(tr.standaloneCost(it.repeatCost.toString())),
                        trailing: TextButton(
                          onPressed: widget.busy || widget.sel.remaining < it.repeatCost ? null : () {
                            Navigator.of(context).pop();
                            widget.onRepeat!(it.id);
                          },
                          child: Text(widget.sel.remaining < it.repeatCost ? tr.noBudget : tr.reuse),
                        ),
                      ),
                  ],
                  if (_items.length == widget.sel.items.length && widget.sel.block.isNotEmpty)
                    ExpansionTile(
                      tilePadding: EdgeInsets.zero,
                      title: Text(tr.viewMemoryPayload, style: TextStyle(color: Wb.text, fontSize: 12)),
                      children: [
                        SelectableText(widget.sel.block, style: TextStyle(color: Wb.dim, fontSize: 11.5)),
                      ],
                    ),
                  const SizedBox(height: 4),
                    Row(
                      children: [
                        Expanded(
                          child: Text(
                            tr.currentProject((widget.projectName.isEmpty ? tr.accountOnly : widget.projectName).toString()),
                            style: TextStyle(color: Wb.dim, fontSize: 11.5),
                          ),
                        ),
                        TextButton(
                          onPressed: () {
                            Navigator.of(context).pop();
                            widget.onPickProject();
                          },
                          child: Text(tr.changeProject, style: TextStyle(fontSize: 12)),
                        ),
                      ],
                    ),
                    const SizedBox(height: 4),
                    Row(
                      children: [
                        Expanded(
                          child: Text(
                        tr.skipHelp,
                            style: TextStyle(color: Wb.dim, fontSize: 10.5, height: 1.4),
                          ),
                        ),
                        TextButton(
                          onPressed: () {
                            Navigator.of(context).pop();
                            widget.onSkipTurn();
                          },
                          child: Text(tr.skipMemory, style: TextStyle(color: Wb.warn, fontSize: 12)),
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
  bool _shareBody = false;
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
      _shareBody = e['shareBody'] == true;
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
      setState(() => _err = tr.summaryRequired);
      return;
    }
    if (_scope == 'project' && widget.projectId.isEmpty) {
      setState(() => _err = tr.chooseProjectFirst);
      return;
    }
    final now = DateTime.now().millisecondsSinceEpoch;
    final item = <String, dynamic>{
      'owner': widget.ownerId,
      'id': widget.existing == null ? '' : (widget.existing!['id'] ?? '').toString(),
      if (widget.existing?['revision'] != null) 'revision': widget.existing!['revision'],
      'summary': summary,
      'body': _body.text.trim(),
      'shareBody': _type != 'exp' && _shareBody,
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
            title: Text(tr.factKeyExists, style: TextStyle(color: Wb.text, fontSize: 14)),
            content: Text(
              tr.replaceFact(_factKey.text.trim(), (ex['summary'] ?? '').toString()),
              style: TextStyle(color: Wb.dim, fontSize: 12.5, height: 1.5),
            ),
            actions: [
              TextButton(onPressed: () => Navigator.pop(ctx, false), child: Text(tr.cancel)),
              FilledButton(onPressed: () => Navigator.pop(ctx, true), child: Text(tr.overwrite)),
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
          _err = (r['error'] ?? tr.saveFailed).toString();
        });
      }
    } catch (e) {
      if (mounted) {
        setState(() {
          _busy = false;
          _err = tr.saveFailedDetails(e.toString());
        });
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final editing = widget.existing != null;
    return AlertDialog(
      backgroundColor: Wb.surface,
      title: Text(editing ? tr.editMemory : tr.addMemory, style: TextStyle(color: Wb.text, fontSize: 14)),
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
                decoration: _deco(tr.memorySummary),
              ),
              const SizedBox(height: 8),
              TextField(
                controller: _body,
                minLines: 2,
                maxLines: 5,
                style: TextStyle(color: Wb.text, fontSize: 12.5),
                decoration: _deco(_type != 'exp' && _shareBody ? tr.sharedBody : tr.privateBody),
              ),
              if (_type != 'exp')
                SwitchListTile.adaptive(
                  contentPadding: EdgeInsets.zero,
                  dense: true,
                  title: Text(tr.allowExcerpts),
                  subtitle: Text(tr.allowExcerptsHint),
                  value: _shareBody,
                  onChanged: _busy ? null : (v) => setState(() => _shareBody = v),
                ),
              const SizedBox(height: 8),
              TextField(
                controller: _tags,
                style: TextStyle(color: Wb.text, fontSize: 12.5),
                decoration: _deco(tr.tagsHint),
              ),
              const SizedBox(height: 8),
              TextField(
                controller: _factKey,
                style: TextStyle(color: Wb.text, fontSize: 12.5),
                decoration: _deco(tr.factKeyHint),
              ),
              if (_type == 'exp') ...[
                const SizedBox(height: 8),
                Text(tr.procedureHelp,
                    style: TextStyle(color: Wb.dim, fontSize: 11)),
                const SizedBox(height: 4),
                TextField(
                  controller: _goal,
                  style: TextStyle(color: Wb.text, fontSize: 12.5),
                  decoration: _deco(tr.procedureGoal),
                ),
                const SizedBox(height: 8),
                TextField(
                  controller: _precond,
                  style: TextStyle(color: Wb.text, fontSize: 12.5),
                  decoration: _deco(tr.preconditions),
                ),
                const SizedBox(height: 8),
                TextField(
                  controller: _steps,
                  minLines: 3,
                  maxLines: 6,
                  style: TextStyle(color: Wb.text, fontSize: 12.5),
                  decoration: _deco(tr.procedureSteps),
                ),
                const SizedBox(height: 8),
                TextField(
                  controller: _success,
                  style: TextStyle(color: Wb.text, fontSize: 12.5),
                  decoration: _deco(tr.successCriteria),
                ),
                const SizedBox(height: 8),
                Row(
                  children: [
                    Expanded(
                      child: TextField(
                        controller: _appPkg,
                        style: TextStyle(color: Wb.text, fontSize: 12.5),
                        decoration: _deco(tr.optionalPackage),
                      ),
                    ),
                    const SizedBox(width: 8),
                    SizedBox(
                      width: 96,
                      child: TextField(
                        controller: _appVer,
                        style: TextStyle(color: Wb.text, fontSize: 12.5),
                        decoration: _deco(tr.version),
                      ),
                    ),
                  ],
                ),
              ],
              const SizedBox(height: 10),
              Text(tr.type, style: TextStyle(color: Wb.dim, fontSize: 11)),
              const SizedBox(height: 4),
              Wrap(
                spacing: 6,
                runSpacing: 4,
                children: [
                  for (final e in memoryTypeLabels.entries)
                    ChoiceChip(
                      label: Text(e.value, style: const TextStyle(fontSize: 11.5)),
                      selected: _type == e.key,
                      onSelected: (_) => setState(() => _type = e.key),
                    ),
                ],
              ),
              const SizedBox(height: 10),
              Text(tr.scope, style: TextStyle(color: Wb.dim, fontSize: 11)),
              const SizedBox(height: 4),
              Wrap(
                spacing: 6,
                runSpacing: 4,
                children: [
                  ChoiceChip(
                    label: Text(tr.accountScope, style: TextStyle(fontSize: 11.5)),
                    selected: _scope == 'user',
                    onSelected: (_) => setState(() => _scope = 'user'),
                  ),
                  ChoiceChip(
                    label: Text(
                      widget.projectId.isEmpty
                          ? tr.projectUnset
                          : memoryScopeLabel('project', widget.projectName.isEmpty ? widget.projectId : widget.projectName),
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
                  Text(tr.expiry, style: TextStyle(color: Wb.dim, fontSize: 11)),
                  const SizedBox(width: 10),
                  Expanded(child: DropdownButton<int>(
                    isExpanded: true,
                    value: _expireDays,
                    dropdownColor: Wb.surface,
                    style: TextStyle(color: Wb.text, fontSize: 12),
                    items: [
                      DropdownMenuItem(value: 0, child: Text(tr.neverExpires)),
                      DropdownMenuItem(value: 7, child: Text(tr.sevenDays)),
                      DropdownMenuItem(value: 30, child: Text(tr.thirtyDays)),
                      DropdownMenuItem(value: 90, child: Text(tr.ninetyDays)),
                    ],
                    onChanged: (v) => setState(() {
                      _expiryEdited = true;
                      _expireDays = v ?? 0;
                    }),
                  )),
                ],
              ),
              Row(
                children: [
                  const Spacer(),
                  Text(tr.pin, style: TextStyle(color: Wb.dim, fontSize: 11)),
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
          child: Text(tr.cancel),
        ),
        FilledButton(
          onPressed: _busy ? null : _save,
          child: Text(_busy ? tr.saving : tr.save),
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
        scopes.add(s == 'global' ? tr.globalScope : tr.namedProject((s.replaceFirst('project:', '')).toString()));
      }
      final totalBytes =
          pendingItems.fold<int>(0, (a, e) => a + ((e['bytes'] as num?)?.toInt() ?? 0));
      final go = await showDialog<bool>(
        context: context,
        builder: (ctx) => AlertDialog(
          backgroundColor: Wb.surface,
          title: Text(tr.legacyFound, style: TextStyle(color: Wb.text, fontSize: 14)),
          content: Text(
            tr.legacyFoundInfo(pendingItems.length.toString(), scopes.join(tr.listSeparator), (((totalBytes + 1023) ~/ 1024)).toString()),
            style: TextStyle(color: Wb.dim, fontSize: 12.5, height: 1.5),
          ),
          actions: [
            TextButton(onPressed: () => Navigator.pop(ctx, false), child: Text(tr.later)),
            FilledButton(onPressed: () => Navigator.pop(ctx, true), child: Text(tr.reviewFiles)),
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
        _err = tr.signInRequired;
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
      if (interactive && mounted && version == _projectVersion) _toast(tr.projectsLoadFailed);
      return false;
    }
  }

  Future<void> _changeProject(String id, String name) async {
    final version = ++_projectVersion;
    final owner = widget.ownerId;
    final sid = widget.sessionId;
    if (owner == null || sid == null) {
      _toast(tr.chatNotReady);
      return;
    }
    setState(() => _changingProject = true);
    final Map<String, dynamic> r;
    try {
      r = await MemApi.setProject(sessionId: sid, owner: owner, projectId: id);
    } catch (_) {
      if (mounted && version == _projectVersion) _toast(tr.projectSwitchRetry);
      return;
    } finally {
      if (mounted && version == _projectVersion) setState(() => _changingProject = false);
    }
    if (!mounted || version != _projectVersion) return;
    if (r['ok'] != true) {
      _toast((r['error'] ?? tr.switchError).toString());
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
      _toast(tr.chatNotReady);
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
                    Text(tr.chatProject,
                        style: TextStyle(color: Wb.text, fontSize: 14, fontWeight: FontWeight.w600)),
                    const SizedBox(height: 4),
                    Text(tr.projectScopeInfo,
                        style: TextStyle(color: Wb.dim, fontSize: 11)),
                    const SizedBox(height: 8),
                    ListTile(
                      dense: true,
                      contentPadding: EdgeInsets.zero,
                      leading: Icon(Icons.close,
                          size: 18, color: _curProjectId.isEmpty ? Wb.accent : Wb.dim),
                      title: Text(tr.noProject, style: TextStyle(color: Wb.text, fontSize: 13)),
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
                            if (name.isEmpty || !mounted || version != _projectVersion) return;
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
      _toast(tr.noAccountSave);
      return;
    }
    final ok = await showMemoryEditDialog(
      context,
      ownerId: owner,
      projectId: _curProjectId,
      projectName: _curProjectName,
    );
    if (ok) {
      _toast(tr.saved);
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
      _toast(tr.saved);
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
        title: Text(tr.moveToTrash, style: TextStyle(color: Wb.text, fontSize: 14)),
        content: Text(tr.trashDescription((m['summary'] ?? '').toString()),
            style: TextStyle(color: Wb.dim, fontSize: 12.5)),
        actions: [
          TextButton(onPressed: () => Navigator.pop(ctx, false), child: Text(tr.cancel)),
          TextButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: Text(tr.trashAction, style: TextStyle(color: Wb.err)),
          ),
        ],
      ),
    );
    if (ok != true) return;
    final r = await MemApi.trash(id: (m['id'] ?? '').toString(), owner: owner);
    if (r['ok'] != true) {
      _toast(tr.deleteFailedDetails((r['error'] ?? tr.unknownError).toString()));
    }
    _reload();
    widget.onChanged?.call();
  }

  Future<void> _restore(Map<String, dynamic> m) async {
    final owner = widget.ownerId;
    if (owner == null) return;
    final r = await MemApi.restore(id: (m['id'] ?? '').toString(), owner: owner);
    if (r['ok'] != true) {
      _toast((r['error'] ?? tr.restoreFailed).toString());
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
        title: Text(tr.deleteForever, style: TextStyle(color: Wb.text, fontSize: 14)),
        content: Text(tr.deleteIrreversible((m['summary'] ?? '').toString()),
            style: TextStyle(color: Wb.dim, fontSize: 12.5)),
        actions: [
          TextButton(onPressed: () => Navigator.pop(ctx, false), child: Text(tr.cancel)),
          TextButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: Text(tr.deleteForever, style: TextStyle(color: Wb.err)),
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
        _toast(tr.noMemoriesToExport);
        return;
      }
      final list = (jsonDecode(j)['items'] as List?) ?? const [];
      if (!mounted) return;
      await showDialog<void>(
        context: context,
        builder: (ctx) => AlertDialog(
          backgroundColor: Wb.surface,
          title: Text(tr.memoryExport(list.length.toString()), style: TextStyle(color: Wb.text, fontSize: 14)),
          content: SizedBox(
            width: double.maxFinite,
            height: 320,
            child: SingleChildScrollView(
              child: SelectableText(j, style: TextStyle(color: Wb.text, fontSize: 10.5, fontFamily: 'monospace')),
            ),
          ),
          actions: [
            TextButton(onPressed: () => Navigator.pop(ctx), child: Text(tr.close)),
          ],
        ),
      );
    } catch (e) {
      _toast(tr.exportFailed(e.toString()));
    }
  }

  Future<void> _importLegacy() async {
    final owner = widget.ownerId;
    if (owner == null || owner.isEmpty) {
      _toast(tr.signInToImport);
      return;
    }
    Map<String, dynamic> scan;
    try {
      scan = await MemApi.legacyScan(owner);
    } catch (e) {
      _toast(tr.legacyScanFailed(e.toString()));
      return;
    }
    final entries = ((scan['items'] as List?) ?? const [])
        .whereType<Map>()
        .map((e) => Map<String, dynamic>.from(e))
        .toList();
    if (entries.isEmpty) {
      _toast(tr.noLegacyFiles);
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
          title: Text(tr.importLegacy, style: TextStyle(color: Wb.text, fontSize: 14)),
          content: SizedBox(
            width: double.maxFinite,
            height: 400,
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(tr.legacyDetails,
                    style: TextStyle(color: Wb.dim, fontSize: 11, height: 1.4)),
                const SizedBox(height: 6),
                Wrap(
                  spacing: 6,
                  children: [
                    ChoiceChip(
                      label: Text(tr.importAccount, style: TextStyle(fontSize: 11)),
                      selected: bulkScope == 'user',
                      onSelected: (_) => setLocal(() => bulkScope = 'user'),
                    ),
                    ChoiceChip(
                      label: Text(_curProjectName.isEmpty ? tr.importNoProject : tr.importProject(_curProjectName.toString()),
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
                            tr.legacyFileInfo(
                              e['name'].toString(),
                              e['scope'].toString(),
                              e['bytes'].toString(),
                              e['oversized'] == true ? tr.tooLargeSkipped : '',
                              e['imported'] == true ? tr.imported : '',
                            ),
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
            TextButton(onPressed: () => Navigator.pop(ctx), child: Text(tr.cancel)),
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
              child: Text(tr.importSelected(checked.length.toString())),
            ),
          ],
        ),
      ),
    );
    if (picked == null || picked.isEmpty) return;
    try {
      final r = await MemApi.legacyImport(owner: owner, projectId: _curProjectId, picks: picked);
      _toast(tr.importSummary((r['imported'] ?? 0).toString(), (r['skipped'] ?? 0).toString()));
      _reload();
      widget.onChanged?.call();
    } catch (e) {
      _toast(tr.importFailed(e.toString()));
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
                    Text(tr.smartMemoryLocal, style: TextStyle(color: Wb.text, fontSize: 13)),
                    Text(
                      widget.enabled
                          ? tr.smartMemoryInfo
                          : tr.smartMemoryOff,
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
                tr.currentProject((_curProjectName.isEmpty ? tr.accountOnly : _curProjectName).toString()),
                style: TextStyle(color: Wb.text, fontSize: 12),
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
              ),
            ),
            TextButton(
              onPressed: _changingProject ? null : _pickProject,
              child: Text(tr.selectCreate, style: TextStyle(fontSize: 11.5)),
            ),
          ],
        ),
        // 搜索
        TextField(
          controller: _search,
          style: TextStyle(color: Wb.text, fontSize: 13),
          decoration: InputDecoration(
            hintText: tr.searchMemory,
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
              ['all', tr.all],
              ['pending', _pendingCount > 0 ? tr.pendingCount(_pendingCount.toString()) : tr.pending],
              ['user', tr.accountScope],
              ['project', _curProjectId.isEmpty ? tr.allProjects : tr.currentProjectOnly],
              ['trash', tr.trash],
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
              label: Text(tr.allTypes, style: TextStyle(fontSize: 11)),
              selected: _type == 'all',
              onSelected: (_) {
                setState(() => _type = 'all');
                _reload();
              },
            ),
            for (final e in memoryTypeLabels.entries)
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
        Wrap(
          children: [
            wbBtn(tr.newMemory, _create, primary: true),
            wbBtn(tr.importOld, _importLegacy),
            wbBtn(tr.exportAction, _export),
          ],
        ),
        const SizedBox(height: 2),
        Text(
          tr.memoryCounts(
            (_items?.length ?? 0).toString(),
            _pendingCount > 0 ? tr.pendingSuffix(_pendingCount.toString()) : '',
            _trashCount > 0 ? tr.trashSuffix(_trashCount.toString()) : '',
            _loading ? tr.loadingSuffix : '',
          ),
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
                  ? tr.trashEmpty
                  : _scope == 'pending'
                      ? tr.noSuggestions
                      : tr.noMemories,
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
    final reason = memoryReason((m['candidateReason'] ?? '').toString());
    int hits = 1;
    try {
      final ev = m['evidence'];
      if (ev is String && ev.isNotEmpty) {
        final j = jsonDecode(ev);
        if (j is Map && j['hits'] is num) hits = (j['hits'] as num).toInt();
      }
    } catch (_) {}
    final sub = <String>[
      memoryTypeLabels[type] ?? type,
      memoryScopeLabel(scope, _editingProjectName(m)),
      if (reason.isNotEmpty) reason,
      if (hits > 1) tr.timesSeen(hits.toString()),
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
            child: Wrap(
              children: [
                TextButton(
                  onPressed: () => _confirmCandidate(m),
                  child: Text(tr.approveAndSave, style: TextStyle(color: Wb.accent, fontSize: 12)),
                ),
                TextButton(
                  onPressed: () => _editCandidate(m),
                  child: Text(tr.edit, style: TextStyle(color: Wb.dim, fontSize: 12)),
                ),
                TextButton(
                  onPressed: () => _rejectCandidate(m),
                  child: Text(tr.ignore, style: TextStyle(color: Wb.dim, fontSize: 12)),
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
        _toast(tr.approvedSaved);
        _reload();
        widget.onChanged?.call();
      } else {
        _toast((r['error'] ?? tr.approvalFailed).toString());
      }
    } catch (e) {
      _toast(tr.approvalError(e.toString()));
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
      _toast(tr.approvedSaved);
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
        _toast(tr.suggestionIgnored);
        _reload();
      } else {
        _toast(tr.ignoreFailed);
      }
    } catch (e) {
      _toast(tr.ignoreError(e.toString()));
    }
  }

  /// 按这条经验执行：把「先重新识别当前界面」的执行指令交回聊天页，由 Agent 逐步操作
  void _runExp(Map<String, dynamic> m) {
    final cb = widget.onRunExp;
    if (cb == null) return;
    if (!widget.enabled || m['state'] != 'active') {
      _toast(tr.enableProcedureFirst);
      return;
    }
    if (m['scope'] == 'project' && m['projectId'] != _curProjectId) {
      _toast(tr.procedureNeedsProject);
      return;
    }
    final id = (m['id'] ?? '').toString();
    final goal = (m['goal'] ?? '').toString().trim().isNotEmpty
        ? (m['goal'] ?? '').toString().trim()
        : (m['summary'] ?? '').toString().trim();
    final prompt = tr.procedureDraft(id, goal);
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
        _toast((r['error'] ?? tr.actionFailed).toString());
        return;
      }
      if (ok) {
        _toast(tr.verifiedOk((r['successCount'] ?? 0).toString()));
      } else if ((r['state'] ?? '') == 'disabled') {
        _toast(tr.autoDisabled((r['failCount'] ?? 3).toString()));
      } else {
        _toast(tr.verifiedFailed((r['failCount'] ?? 1).toString()));
      }
      _reload();
    } catch (e) {
      _toast(tr.actionError(e.toString()));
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
    final sourceLabel = src == 'chat'
        ? tr.fromChat
        : src == 'legacy'
            ? tr.fromLegacy
            : src == 'import'
                ? tr.importAction
                : tr.manual;
    final sub = <String>[
      memoryTypeLabels[type] ?? type,
      memoryScopeLabel(scope, _editingProjectName(m)),
      if (factKey.isNotEmpty) factKey,
      if (updated > 0) _fmtTime(updated),
      sourceLabel,
      if (expires > 0) expired ? tr.expired : tr.validUntil(MaterialLocalizations.of(context).formatMediumDate(DateTime.fromMillisecondsSinceEpoch(expires))),
      if (type == 'exp' && ((m['successCount'] ?? 0) != 0 || (m['failCount'] ?? 0) != 0))
        tr.successStats((m['successCount'] ?? 0).toString(), (m['failCount'] ?? 0).toString()),
      if ((m['reviewNote'] ?? '').toString().isNotEmpty) (m['reviewNote'] ?? '').toString(),
      if (disabled) tr.disabled,
      if (pinned) tr.pinned,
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
              ? [
                  PopupMenuItem(value: 'restore', child: Text(tr.restore, style: TextStyle(fontSize: 12.5))),
                  PopupMenuItem(value: 'purge', child: Text(tr.deleteForever, style: TextStyle(fontSize: 12.5))),
                ]
              : [
                  PopupMenuItem(value: 'edit', child: Text(tr.edit, style: TextStyle(fontSize: 12.5))),
                  if (type == 'exp') ...[
                    PopupMenuItem(value: 'runExp', child: Text(tr.fillProcedure, style: TextStyle(fontSize: 12.5))),
                    PopupMenuItem(value: 'expOk', child: Text(tr.verified, style: TextStyle(fontSize: 12.5))),
                    PopupMenuItem(value: 'expFail', child: Text(tr.verificationFailed, style: TextStyle(fontSize: 12.5))),
                  ],
                  PopupMenuItem(
                      value: 'pin',
                      child: Text(pinned ? tr.unpin : tr.pinAction, style: const TextStyle(fontSize: 12.5))),
                  PopupMenuItem(
                      value: 'state',
                      child: Text(disabled ? tr.enable : tr.disable,
                          style: const TextStyle(fontSize: 12.5))),
                  PopupMenuItem(value: 'trash', child: Text(tr.moveToTrash, style: TextStyle(fontSize: 12.5))),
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
        title: Text(tr.legacyFiles,
            style: TextStyle(color: Wb.dim, fontSize: 12, fontWeight: FontWeight.w500)),
        children: [
          Row(
            children: [
              wbBtn(tr.newMarkdown, _legacyCreate),
              wbBtn(tr.refresh, _loadLegacy),
            ],
          ),
          if (_legacyErr.isNotEmpty)
            Padding(
              padding: const EdgeInsets.only(bottom: 6),
              child: Text(tr.oldMemoryError(_legacyErr.toString()), style: TextStyle(color: Wb.err, fontSize: 11.5)),
            )
          else if (_legacy == null)
            Text(tr.loading, style: TextStyle(color: Wb.dim, fontSize: 11.5))
          else if (_legacy!.isEmpty)
            Text(tr.legacyEmpty, style: TextStyle(color: Wb.dim, fontSize: 11.5))
          else
            for (final m in _legacy!)
              ListTile(
                dense: true,
                contentPadding: EdgeInsets.zero,
                title: Text((m['f'] ?? m['name'] ?? '').toString(),
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(color: Wb.text, fontSize: 12, fontFamily: 'monospace')),
                subtitle: Text(tr.fileByteCount(((m['bytes'] ?? 0)).toString(), (m['scope'] ?? '').toString()),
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
    final name = TextEditingController(text: tr.newMemoryFileName);
    final proj = (_legacy ?? const <Map<String, dynamic>>[])
        .map((e) => (e['scope'] ?? '').toString())
        .firstWhere((s) => s.startsWith('project/'), orElse: () => '');
    var useProject = proj.isNotEmpty;
    final ok = await showDialog<bool>(
      context: context,
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, setLocal) => AlertDialog(
          backgroundColor: Wb.surface,
          title: Text(tr.newMemoryFile, style: TextStyle(color: Wb.text, fontSize: 14)),
          content: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              TextField(
                controller: name,
                style: TextStyle(color: Wb.text, fontSize: 13),
                decoration: InputDecoration(hintText: tr.markdownNameHint),
              ),
              if (proj.isNotEmpty)
                CheckboxListTile(
                  dense: true,
                  contentPadding: EdgeInsets.zero,
                  value: useProject,
                  activeColor: Wb.accent,
                  onChanged: (v) => setLocal(() => useProject = v == true),
                  title: Text(tr.saveInProjectFolder(proj.toString()), style: TextStyle(color: Wb.text, fontSize: 12)),
                  subtitle: Text(tr.globalFolderHint, style: TextStyle(color: Wb.dim, fontSize: 10.5)),
                ),
            ],
          ),
          actions: [
            TextButton(onPressed: () => Navigator.pop(ctx, false), child: Text(tr.cancel)),
            FilledButton(onPressed: () => Navigator.pop(ctx, true), child: Text(tr.createAction)),
          ],
        ),
      ),
    );
    if (ok != true) return;
    var n = name.text.trim();
    if (!n.endsWith('.md')) n = '$n.md';
    if (n.contains('/') || n.contains('..')) {
      _toast(tr.invalidFileName);
      return;
    }
    final f = useProject && proj.isNotEmpty ? '$proj/$n' : 'global/$n';
    try {
      await widget.rest.saveMemory(f, '# $n\n\n');
      await _loadLegacy();
      _toast(tr.fileCreated(f.toString()));
    } catch (e) {
      _toast(tr.creationFailed(e.toString()));
    }
  }

  Future<void> _legacyDelete(String f, String name) async {
    final ok = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        backgroundColor: Wb.surface,
        title: Text(tr.deleteMemoryFile, style: TextStyle(color: Wb.text, fontSize: 14)),
        content: Text(tr.deleteFileConfirm(name.toString()), style: TextStyle(color: Wb.dim, fontSize: 12.5)),
        actions: [
          TextButton(onPressed: () => Navigator.pop(ctx, false), child: Text(tr.cancel)),
          TextButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: Text(tr.delete, style: TextStyle(color: Wb.err)),
          ),
        ],
      ),
    );
    if (ok != true) return;
    try {
      await widget.rest.deleteMemory(f);
      await _loadLegacy();
      _toast(tr.deleted);
    } catch (e) {
      _toast(tr.deleteFailedDetails(e.toString()));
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
                  child: Text(tr.readFailedNoSave(loadErr.toString()),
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
          TextButton(onPressed: () => Navigator.pop(ctx), child: Text(tr.cancel)),
          TextButton(
            onPressed: loaded
                ? () async {
                    try {
                      await widget.rest.saveMemory(f, ctl.text, overwrite: true);
                      if (ctx.mounted) Navigator.pop(ctx);
                      _toast(tr.saved);
                      await _loadLegacy();
                    } catch (e) {
                      if (ctx.mounted) Navigator.pop(ctx);
                      _toast(tr.saveFailedDetails(e.toString()));
                    }
                  }
                : null,
            child: Text(tr.save),
          ),
        ],
      ),
    );
  }
}
