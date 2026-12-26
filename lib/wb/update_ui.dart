import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'language.dart';
import 'theme.dart';

const _bridge = MethodChannel('wb/bridge');

/// 记录用户选择“跳过这个版本”的 versionCode；出现更高 versionCode 时会再次提示。
const updateSkippedKey = 'update.skippedCode';

/// 打开应用时调用：请求原生检查 GitHub Release，有新版本且未被跳过时弹出提示。
/// 无网络、接口失败或返回异常都静默忽略，不打扰使用。
Future<void> checkAndPromptUpdate(BuildContext context) async {
  try {
    final raw = await _bridge.invokeMethod<String>('checkUpdate', {
      'lang': languages.locale.languageCode,
    });
    if (raw == null || raw.isEmpty) return;
    final decoded = jsonDecode(raw);
    if (decoded is! Map || decoded['hasUpdate'] != true) return;
    final info = Map<String, dynamic>.from(decoded);
    final code = (info['versionCode'] ?? '').toString().trim();
    if (code.isEmpty) return;
    String? skipped;
    try {
      skipped = await _bridge.invokeMethod<String>('kvGet', {'key': updateSkippedKey});
    } catch (_) {}
    if (skipped == code) return;
    if (!context.mounted) return;
    await showUpdateDialog(context, info, code);
  } catch (_) {
    // 更新检查是附加能力，任何异常都不影响正常启动。
  }
}

Future<void> showUpdateDialog(
    BuildContext context, Map<String, dynamic> info, String code) async {
  final versionName = (info['versionName'] ?? '').toString().trim();
  final notes = (info['notes'] ?? '').toString().trim();
  final downloadUrl = (info['downloadUrl'] ?? '').toString().trim();
  final selection = await showDialog<String>(
    context: context,
    builder: (ctx) => AlertDialog(
      titlePadding: const EdgeInsets.fromLTRB(22, 20, 22, 8),
      title: Row(
        children: [
          Icon(Icons.system_update_alt_rounded, color: Wb.accent, size: 20),
          const SizedBox(width: 8),
          Expanded(
            child: Text(
              tr.updateTitle(versionName.isEmpty ? '?' : versionName),
              style: TextStyle(
                  fontSize: 16.5, fontWeight: FontWeight.w700, color: Wb.text),
            ),
          ),
        ],
      ),
      contentPadding: const EdgeInsets.fromLTRB(22, 4, 22, 8),
      content: ConstrainedBox(
        constraints: BoxConstraints(maxHeight: MediaQuery.sizeOf(ctx).height * .5),
        child: SingleChildScrollView(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(tr.updateNotes,
                  style: TextStyle(
                      color: Wb.text,
                      fontSize: 13.5,
                      fontWeight: FontWeight.w600)),
              const SizedBox(height: 6),
              Text(notes.isEmpty ? tr.updateNoNotes : notes,
                  style: TextStyle(color: Wb.dim, fontSize: 12.5, height: 1.55)),
              const SizedBox(height: 10),
              Text(tr.updateHint,
                  style: TextStyle(color: Wb.dim, fontSize: 11.5, height: 1.45)),
            ],
          ),
        ),
      ),
      actionsPadding: const EdgeInsets.fromLTRB(12, 0, 12, 10),
      actions: [
        TextButton(
            onPressed: () => Navigator.pop(ctx, 'later'),
            child: Text(tr.updateLater)),
        TextButton(
            onPressed: () => Navigator.pop(ctx, 'skip'),
            child: Text(tr.updateSkip)),
        FilledButton(
            onPressed: () => Navigator.pop(ctx, 'update'),
            child: Text(tr.updateNow)),
      ],
    ),
  );
  if (selection == 'skip') {
    try {
      await _bridge.invokeMethod(
          'kvSet', {'key': updateSkippedKey, 'value': code});
    } catch (_) {}
  } else if (selection == 'update') {
    if (downloadUrl.isEmpty) return;
    try {
      await _bridge.invokeMethod('openUpdateUrl', {'url': downloadUrl});
    } catch (_) {}
  }
}
