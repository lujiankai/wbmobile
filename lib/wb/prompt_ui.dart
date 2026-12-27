import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'language.dart';
import 'theme.dart';

/// 系统提示词管理：默认 / 追加 / 替换三模式、预设编辑切换、Token 估算、查看实际生效提示词。
class PromptPanel extends StatefulWidget {
  const PromptPanel({super.key});

  @override
  State<PromptPanel> createState() => _PromptPanelState();
}

class _PromptPanelState extends State<PromptPanel> {
  static const _bridge = MethodChannel('wb/bridge');

  Map<String, dynamic>? _state;
  String? _err;
  bool _busy = false;
  String _lastSaveError = '';

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _applyState(String? raw) async {
    if (raw == null || raw.isEmpty) throw StateError('empty');
    final v = jsonDecode(raw);
    if (v is! Map) throw StateError('bad state');
    if (!mounted) return;
    setState(() {
      _state = Map<String, dynamic>.from(v);
      _err = null;
    });
  }

  Future<void> _load() async {
    setState(() {
      _err = null;
      _busy = true;
    });
    try {
      final out = await _bridge.invokeMethod<String>('promptState');
      await _applyState(out);
    } catch (e) {
      if (mounted) setState(() => _err = '$e');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  List<Map<String, dynamic>> get _presets {
    final list = _state?['presets'];
    if (list is! List) return const [];
    return list.whereType<Map>().map((e) => Map<String, dynamic>.from(e)).toList();
  }

  Future<bool> _saveConfig(String mode, String activeId, List<Map<String, dynamic>> presets) async {
    if (_busy) return false;
    setState(() => _busy = true);
    try {
      final cfg = jsonEncode({
        if (_state?.containsKey('scope') == true) 'scope': _state!['scope'],
        'mode': mode,
        'active': activeId,
        'presets': presets
            .map((p) => {
                  'id': (p['id'] ?? '').toString(),
                  'name': (p['name'] ?? '').toString(),
                  'content': (p['content'] ?? '').toString(),
                })
            .toList(),
      });
      final out = await _bridge.invokeMethod<String>('promptSave', {'config': cfg});
      if (out == null || out.isEmpty) throw StateError('empty response');
      final decoded = jsonDecode(out);
      if (decoded is! Map) throw StateError('bad response');
      if (decoded['ok'] != true) {
        throw StateError((decoded['error'] ?? '').toString().isEmpty
            ? 'save failed'
            : decoded['error'].toString());
      }
      await _applyState(out);
      _toast(tr.promptSaved);
      return true;
    } on PlatformException catch (e) {
      _lastSaveError = _friendly(e);
      _toast(tr.promptSaveFailed(_lastSaveError));
      return false;
    } catch (e) {
      final detail = e is StateError ? e.message : '$e';
      _lastSaveError = detail.isEmpty ? '$e' : detail;
      _toast(tr.promptSaveFailed(_lastSaveError));
      return false;
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _resetDefault() async {
    if (_busy) return;
    final ok = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        backgroundColor: Wb.surface,
        title: Text(tr.promptRestoreDefault, style: TextStyle(color: Wb.text, fontSize: 14)),
        content: Text(tr.promptRestoreConfirm, style: TextStyle(color: Wb.dim, fontSize: 12.5, height: 1.5)),
        actions: [
          TextButton(onPressed: () => Navigator.pop(ctx, false), child: Text(tr.cancel)),
          FilledButton(onPressed: () => Navigator.pop(ctx, true), child: Text(tr.promptRestoreDefault)),
        ],
      ),
    );
    if (ok != true || !mounted) return;
    setState(() => _busy = true);
    try {
      final out = await _bridge.invokeMethod<String>('promptReset', {'scope': _state?['scope']});
      if (out == null || out.isEmpty) throw StateError('empty response');
      final decoded = jsonDecode(out);
      if (decoded is! Map) throw StateError('bad response');
      if (decoded['ok'] != true) {
        throw StateError((decoded['error'] ?? '').toString());
      }
      await _applyState(out);
      _toast(tr.promptRestored);
    } catch (e) {
      _toast(tr.promptSaveFailed(_friendly(e)));
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  String _friendly(Object e) {
    if (e is PlatformException) {
      final m = e.message;
      if (m != null && m.isNotEmpty) return m;
      return e.code;
    }
    return '$e';
  }

  void _toast(String text) {
    if (!mounted) return;
    ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(text)));
  }

  Future<void> _setMode(String mode) async {
    final s = _state;
    if (s == null || _busy) return;
    final active = (s['activePresetId'] ?? '').toString();
    if (mode != 'default' && active.isEmpty) {
      _toast(tr.promptPickPresetFirst);
      return;
    }
    if (mode == (s['mode'] ?? 'default').toString()) return;
    await _saveConfig(mode, active, _presets);
  }

  Future<void> _selectPreset(Map<String, dynamic> preset) async {
    final s = _state;
    if (s == null || _busy) return;
    final id = (preset['id'] ?? '').toString();
    if (id.isEmpty) return;
    var mode = (s['mode'] ?? 'default').toString();
    if (mode == 'default') mode = 'append';
    await _saveConfig(mode, id, _presets);
  }

  Future<void> _editPreset(Map<String, dynamic>? existing,
      {String? initialName, String? initialContent, String? modeOnSave}) async {
    final creating = existing == null;
    if (creating && _presets.length >= 20) {
      _toast(tr.promptPresetLimit);
      return;
    }
    var prefillName = existing == null ? (initialName ?? '') : (existing['name'] ?? '').toString();
    var prefillContent = existing == null ? (initialContent ?? '') : (existing['content'] ?? '').toString();
    String? carryError;
    while (true) {
      final result = await showDialog<Map<String, String>>(
        context: context,
        barrierDismissible: false,
        builder: (_) => _PresetEditorDialog(
          creating: creating,
          initialName: prefillName,
          initialContent: prefillContent,
          initialError: carryError,
          busy: _busy,
        ),
      );
      if (result == null) return;
      final n = result['name'] ?? '';
      final c = result['content'] ?? '';
      if (n.isEmpty) {
        _toast(tr.promptNameRequired);
        return;
      }
      if (c.trim().isEmpty) {
        _toast(tr.promptContentRequired);
        return;
      }
      final list = _presets.map((e) => Map<String, dynamic>.from(e)).toList();
      var active = (_state?['activePresetId'] ?? '').toString();
      var mode = (_state?['mode'] ?? 'default').toString();
      if (creating) {
        final id = 'p_${DateTime.now().microsecondsSinceEpoch.toRadixString(36)}';
        list.add({'id': id, 'name': n, 'content': c});
        active = id;
        if (modeOnSave != null) {
          mode = modeOnSave;
        } else if (mode == 'default') {
          mode = 'append';
        }
      } else {
        final id = (existing['id'] ?? '').toString();
        for (var i = 0; i < list.length; i++) {
          if ((list[i]['id'] ?? '').toString() == id) {
            list[i] = {'id': id, 'name': n, 'content': c};
          }
        }
      }
      final ok = await _saveConfig(mode, active, list);
      if (ok) return;
      // 保存失败：保留草稿并重新打开编辑框，显示错误供重试或复制内容。
      prefillName = n;
      prefillContent = c;
      carryError = _lastSaveError.isEmpty ? tr.promptSaveFailed('') : _lastSaveError;
      if (!mounted) return;
    }
  }

  Future<void> _copyDefaultAsPreset() async {
    final def = (_state?['defaultBehavior'] ?? '').toString();
    if (def.trim().isEmpty) return;
    await _editPreset(null,
        initialName: tr.promptDefaultCopyName,
        initialContent: def,
        modeOnSave: 'replace');
  }

  Future<void> _deletePreset(Map<String, dynamic> preset) async {
    if (_busy) return;
    final id = (preset['id'] ?? '').toString();
    final name = (preset['name'] ?? '').toString();
    final ok = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        backgroundColor: Wb.surface,
        title: Text(tr.promptDelete, style: TextStyle(color: Wb.text, fontSize: 14)),
        content: Text(tr.promptDeleteConfirm(name), style: TextStyle(color: Wb.dim, fontSize: 12.5)),
        actions: [
          TextButton(onPressed: () => Navigator.pop(ctx, false), child: Text(tr.cancel)),
          TextButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: Text(tr.delete, style: TextStyle(color: Wb.err)),
          ),
        ],
      ),
    );
    if (ok != true || !mounted) return;
    final list = _presets.where((p) => (p['id'] ?? '').toString() != id).toList();
    var active = (_state?['activePresetId'] ?? '').toString();
    var mode = (_state?['mode'] ?? 'default').toString();
    if (active == id) {
      active = '';
      if (mode != 'default') mode = 'default';
    }
    await _saveConfig(mode, active, list);
  }

  Future<void> _showPreview() async {
    final s = _state;
    if (s == null) return;
    final text = (s['effectivePrompt'] ?? '').toString();
    if (text.isEmpty) {
      await showDialog<void>(
        context: context,
        builder: (ctx) => AlertDialog(
          backgroundColor: Wb.surface,
          content: Text(tr.promptPreviewMissing,
              style: TextStyle(color: Wb.dim, fontSize: 12.5, height: 1.5)),
          actions: [
            TextButton(onPressed: () => Navigator.pop(ctx), child: Text(tr.close)),
          ],
        ),
      );
      return;
    }
    await showDialog<void>(
      context: context,
      builder: (ctx) => AlertDialog(
        backgroundColor: Wb.surface,
        titlePadding: const EdgeInsets.fromLTRB(18, 14, 8, 0),
        title: Row(
          children: [
            Expanded(
              child: Text(tr.promptPreviewTitle,
                  style: TextStyle(color: Wb.text, fontSize: 14, fontWeight: FontWeight.w600)),
            ),
            IconButton(
              tooltip: tr.promptCopy,
              icon: Icon(Icons.copy_rounded, size: 18, color: Wb.dim),
              onPressed: () async {
                await Clipboard.setData(ClipboardData(text: text));
                _toast(tr.promptCopied);
              },
            ),
          ],
        ),
        content: SizedBox(
          width: double.maxFinite,
          height: MediaQuery.sizeOf(ctx).height * 0.6,
          child: Container(
            padding: const EdgeInsets.all(10),
            decoration: BoxDecoration(
              color: Wb.c0,
              borderRadius: BorderRadius.circular(10),
              border: Border.all(color: Wb.line),
            ),
            child: SingleChildScrollView(
              child: SelectableText(
                text,
                style: TextStyle(color: Wb.text, fontSize: 11.5, height: 1.55, fontFamily: 'monospace'),
              ),
            ),
          ),
        ),
        actions: [
          TextButton(onPressed: () => Navigator.pop(ctx), child: Text(tr.close)),
        ],
      ),
    );
  }

  static int _estimateTokens(String s) {
    if (s.isEmpty) return 0;
    var cjk = 0, other = 0;
    for (final r in s.runes) {
      final isCjk = (r >= 0x4E00 && r <= 0x9FFF) ||
          (r >= 0x3400 && r <= 0x4DBF) ||
          (r >= 0x3000 && r <= 0x303F) ||
          (r >= 0xFF00 && r <= 0xFFEF) ||
          (r >= 0x3040 && r <= 0x30FF) ||
          (r >= 0xAC00 && r <= 0xD7AF);
      if (isCjk) {
        cjk++;
      } else {
        other++;
      }
    }
    final v = cjk + other / 4.0;
    return v < 1 ? 1 : v.ceil();
  }

  Widget _modeButton(String key, String label, String current) {
    final on = key == current;
    return Expanded(
      child: GestureDetector(
        behavior: HitTestBehavior.opaque,
        onTap: _busy ? null : () => _setMode(key),
        child: Container(
          margin: const EdgeInsets.only(right: 8),
          padding: const EdgeInsets.symmetric(vertical: 9),
          alignment: Alignment.center,
          decoration: BoxDecoration(
            color: on ? Wb.accentSoft : Wb.surfaceHi,
            borderRadius: BorderRadius.circular(Wb.r8),
            border: Border.all(color: on ? Wb.accent : Wb.line),
          ),
          child: Text(
            label,
            style: TextStyle(
              color: on ? Wb.accent : Wb.text,
              fontSize: 12.5,
              fontWeight: on ? FontWeight.w600 : FontWeight.w400,
            ),
          ),
        ),
      ),
    );
  }

  Widget _modeHelp(String mode) {
    switch (mode) {
      case 'append':
        return Text(tr.promptModeHelpAppend,
            style: TextStyle(color: Wb.dim, fontSize: 11, height: 1.5));
      case 'replace':
        return Text(tr.promptModeHelpReplace,
            style: TextStyle(color: Wb.dim, fontSize: 11, height: 1.5));
      default:
        return Text(tr.promptModeHelpDefault,
            style: TextStyle(color: Wb.dim, fontSize: 11, height: 1.5));
    }
  }

  @override
  Widget build(BuildContext context) {
    if (_err != null && _state == null) {
      return Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(tr.promptLoadFailed(_err.toString()),
              style: TextStyle(color: Wb.err, fontSize: 12)),
          const SizedBox(height: 8),
          FilledButton(onPressed: _busy ? null : _load, child: Text(tr.promptRetry)),
        ],
      );
    }
    final s = _state;
    if (s == null) {
      return Padding(
        padding: const EdgeInsets.symmetric(vertical: 24),
        child: Center(child: Text(tr.loading, style: TextStyle(color: Wb.dim, fontSize: 12))),
      );
    }
    final mode = (s['mode'] ?? 'default').toString();
    final active = (s['activePresetId'] ?? '').toString();
    final layers = s['layers'] is Map ? Map<String, dynamic>.from(s['layers'] as Map) : const <String, dynamic>{};
    final totalTokens = (s['effectiveTokens'] ?? 0).toString();
    final totalChars = (s['effectiveChars'] ?? 0).toString();
    final envAt = (s['envUpdatedAt'] ?? '').toString();
    final levelName = (s['levelName'] ?? '-').toString();
    final memoryOn = s['memoryEnabled'] == true;
    final presets = _presets;

    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(tr.promptIntro, style: TextStyle(color: Wb.dim, fontSize: 11.5, height: 1.5)),
        const SizedBox(height: 4),
        Text(tr.promptScopeNote, style: TextStyle(color: Wb.dim, fontSize: 11, height: 1.5)),
        if (s['accountScoped'] == true) ...[
          const SizedBox(height: 4),
          Text(tr.promptAccountScoped, style: TextStyle(color: Wb.dim, fontSize: 11, height: 1.5)),
        ],
        if (s['fileMatchesConfig'] == false) ...[
          const SizedBox(height: 6),
          Text(tr.promptPreviewOutdated, style: TextStyle(color: Wb.err, fontSize: 11.5, height: 1.5)),
        ],
        const SizedBox(height: 12),
        Text(tr.promptMode,
            style: TextStyle(color: Wb.text, fontSize: 12, fontWeight: FontWeight.w600)),
        const SizedBox(height: 8),
        Row(
          children: [
            _modeButton('default', tr.promptModeDefault, mode),
            _modeButton('append', tr.promptModeAppend, mode),
            _modeButton('replace', tr.promptModeReplace, mode),
          ],
        ),
        const SizedBox(height: 6),
        _modeHelp(mode),
        const SizedBox(height: 12),
        Container(
          width: double.infinity,
          padding: const EdgeInsets.all(11),
          decoration: BoxDecoration(
            color: Wb.surfaceHi,
            borderRadius: BorderRadius.circular(10),
            border: Border.all(color: Wb.line),
          ),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  Icon(Icons.token_outlined, size: 15, color: Wb.accent),
                  const SizedBox(width: 5),
                  Expanded(
                    child: Text(tr.promptTokens(totalTokens, totalChars),
                        style: TextStyle(color: Wb.text, fontSize: 12.5, fontWeight: FontWeight.w600)),
                  ),
                ],
              ),
              const SizedBox(height: 6),
              Wrap(
                spacing: 6,
                runSpacing: 6,
                children: [
                  for (final e in {
                    'core': tr.promptLayerCore,
                    'tools': tr.promptLayerTools,
                    'env': tr.promptLayerEnv,
                    'memory': tr.promptLayerMemory,
                    'behavior': tr.promptLayerBehavior,
                  }.entries)
                    Container(
                      padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
                      decoration: BoxDecoration(
                        color: Wb.accent.withValues(alpha: .09),
                        borderRadius: BorderRadius.circular(5),
                      ),
                      child: Text('${e.value} ${layers[e.key] ?? 0}',
                          style: TextStyle(color: Wb.dim, fontSize: 10)),
                    ),
                ],
              ),
              const SizedBox(height: 7),
              Text('${tr.promptPrivilege(levelName)} · ${memoryOn ? tr.promptMemoryOn : tr.promptMemoryOff}',
                  style: TextStyle(color: Wb.dim, fontSize: 10.5)),
              if (envAt.isNotEmpty)
                Padding(
                  padding: const EdgeInsets.only(top: 3),
                  child: Text(tr.promptEnvUpdated(envAt),
                      style: TextStyle(color: Wb.dim, fontSize: 10.5)),
                ),
            ],
          ),
        ),
        const SizedBox(height: 8),
        if (mode == 'default')
          Padding(
            padding: const EdgeInsets.only(bottom: 6),
            child: OutlinedButton.icon(
              onPressed: _busy ? null : _copyDefaultAsPreset,
              icon: const Icon(Icons.copy_all_outlined, size: 16),
              label: Text(tr.promptCopyDefault, style: const TextStyle(fontSize: 12)),
              style: OutlinedButton.styleFrom(
                foregroundColor: Wb.accent,
                side: BorderSide(color: Wb.accent.withValues(alpha: .5)),
                padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
                minimumSize: const Size(0, 34),
                shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(9)),
              ),
            ),
          ),
        Wrap(
          children: [
            FilledButton(
              onPressed: _busy ? null : _showPreview,
              style: FilledButton.styleFrom(
                backgroundColor: Wb.accent,
                foregroundColor: Colors.white,
                padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 8),
                minimumSize: const Size(0, 34),
                textStyle: const TextStyle(fontSize: 12.5),
                shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(9)),
              ),
              child: Text(tr.promptPreview),
            ),
            const SizedBox(width: 8),
            FilledButton(
              onPressed: _busy ? null : _resetDefault,
              style: FilledButton.styleFrom(
                backgroundColor: Wb.surfaceHi,
                foregroundColor: Wb.text,
                padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 8),
                minimumSize: const Size(0, 34),
                textStyle: const TextStyle(fontSize: 12.5),
                shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(9)),
              ),
              child: Text(tr.promptRestoreDefault),
            ),
          ],
        ),
        const SizedBox(height: 14),
        Row(
          children: [
            Expanded(
              child: Text(tr.promptPresets,
                  style: TextStyle(color: Wb.text, fontSize: 12, fontWeight: FontWeight.w600)),
            ),
            TextButton.icon(
              onPressed: _busy ? null : () => _editPreset(null),
              icon: const Icon(Icons.add, size: 16),
              label: Text(tr.promptNewPreset, style: const TextStyle(fontSize: 12)),
            ),
          ],
        ),
        if (presets.isEmpty)
          Padding(
            padding: const EdgeInsets.symmetric(vertical: 8),
            child: Text(tr.promptNoPresets, style: TextStyle(color: Wb.dim, fontSize: 11.5)),
          )
        else ...[
          Text(tr.promptSelectionHint, style: TextStyle(color: Wb.dim, fontSize: 10.5, height: 1.4)),
          const SizedBox(height: 6),
          for (final p in presets) _presetRow(p, active, mode),
        ],
      ],
    );
  }

  Widget _presetRow(Map<String, dynamic> p, String active, String mode) {
    final id = (p['id'] ?? '').toString();
    final on = id == active && id.isNotEmpty;
    final tokens = (p['tokens'] ?? _estimateTokens((p['content'] ?? '').toString())).toString();
    return Container(
      margin: const EdgeInsets.only(bottom: 8),
      decoration: BoxDecoration(
        color: on ? Wb.accentSoft : Wb.surfaceHi,
        borderRadius: BorderRadius.circular(10),
        border: Border.all(color: on ? Wb.accent : Wb.line),
      ),
      child: ListTile(
        dense: true,
        contentPadding: const EdgeInsets.only(left: 11, right: 2),
        onTap: _busy ? null : () => _selectPreset(p),
        title: Row(
          children: [
            Expanded(
              child: Text((p['name'] ?? '').toString(),
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(
                      color: on ? Wb.accent : Wb.text,
                      fontSize: 12.5,
                      fontWeight: on ? FontWeight.w600 : FontWeight.w400)),
            ),
            if (on)
              Padding(
                padding: const EdgeInsets.only(left: 4),
                child: Text(tr.promptActive, style: TextStyle(color: Wb.accent, fontSize: 10)),
              ),
          ],
        ),
        subtitle: Text(tr.promptTokens(tokens, ((p['content'] ?? '').toString().length).toString()),
            style: TextStyle(color: Wb.dim, fontSize: 10.5)),
        trailing: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            IconButton(
              tooltip: tr.promptEditPreset,
              icon: Icon(Icons.edit_outlined, size: 17, color: Wb.dim),
              onPressed: _busy ? null : () => _editPreset(p),
            ),
            IconButton(
              tooltip: tr.promptDelete,
              icon: Icon(Icons.delete_outline, size: 17, color: Wb.dim),
              onPressed: _busy ? null : () => _deletePreset(p),
            ),
          ],
        ),
      ),
    );
  }
}


/// 预设编辑弹窗：控制器由弹窗自身持有并在路由完全移除后释放，避免关闭动画期间被提前 dispose。
class _PresetEditorDialog extends StatefulWidget {
  const _PresetEditorDialog({
    required this.creating,
    required this.initialName,
    required this.initialContent,
    required this.initialError,
    required this.busy,
  });

  final bool creating;
  final String initialName;
  final String initialContent;
  final String? initialError;
  final bool busy;

  @override
  State<_PresetEditorDialog> createState() => _PresetEditorDialogState();
}

class _PresetEditorDialogState extends State<_PresetEditorDialog> {
  late final TextEditingController _name;
  late final TextEditingController _body;
  String? _error;

  @override
  void initState() {
    super.initState();
    _name = TextEditingController(text: widget.initialName);
    _body = TextEditingController(text: widget.initialContent);
    _error = widget.initialError;
  }

  @override
  void dispose() {
    _name.dispose();
    _body.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final tokens = _PromptPanelState._estimateTokens(_body.text);
    return AlertDialog(
      backgroundColor: Wb.surface,
      title: Text(widget.creating ? tr.promptNewPreset : tr.promptEditPreset,
          style: TextStyle(color: Wb.text, fontSize: 14)),
      content: SizedBox(
        width: double.maxFinite,
        child: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              TextField(
                controller: _name,
                enabled: !widget.busy,
                maxLength: 60,
                style: TextStyle(color: Wb.text, fontSize: 13),
                decoration: InputDecoration(
                  labelText: tr.promptPresetName,
                  hintText: tr.promptPresetNameHint,
                  counterText: '',
                  labelStyle: TextStyle(color: Wb.dim, fontSize: 12),
                  hintStyle: TextStyle(color: Wb.dim, fontSize: 12),
                ),
              ),
              const SizedBox(height: 8),
              TextField(
                controller: _body,
                enabled: !widget.busy,
                maxLines: 8,
                minLines: 5,
                maxLength: 20000,
                onChanged: (_) => setState(() {}),
                style: TextStyle(color: Wb.text, fontSize: 12.5, height: 1.5),
                decoration: InputDecoration(
                  labelText: tr.promptPresetContent,
                  hintText: tr.promptPresetContentHint,
                  alignLabelWithHint: true,
                  labelStyle: TextStyle(color: Wb.dim, fontSize: 12),
                  hintStyle: TextStyle(color: Wb.dim, fontSize: 12),
                ),
              ),
              Text(tr.promptTokens(tokens.toString(), _body.text.length.toString()),
                  style: TextStyle(color: Wb.dim, fontSize: 11)),
              if (_error != null)
                Padding(
                  padding: const EdgeInsets.only(top: 4),
                  child: Text(_error!, style: TextStyle(color: Wb.err, fontSize: 11.5)),
                ),
            ],
          ),
        ),
      ),
      actions: [
        TextButton(
            onPressed: widget.busy ? null : () => Navigator.pop(context),
            child: Text(tr.cancel)),
        FilledButton(
          onPressed: widget.busy
              ? null
              : () {
                  String? err;
                  if (_name.text.trim().isEmpty) {
                    err = tr.promptNameRequired;
                  } else if (_body.text.trim().isEmpty) {
                    err = tr.promptContentRequired;
                  }
                  if (err != null) {
                    setState(() => _error = err);
                    return;
                  }
                  Navigator.pop(context, {
                    'name': _name.text.trim(),
                    'content': _body.text.replaceAll('\r\n', '\n'),
                  });
                },
          child: Text(tr.save),
        ),
      ],
    );
  }
}
