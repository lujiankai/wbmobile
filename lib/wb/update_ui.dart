import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'language.dart';
import 'theme.dart';

const _bridge = MethodChannel('wb/bridge');

/// 记录用户选择“跳过这个版本”的 versionCode；出现更高 versionCode 时会再次提示。
const updateSkippedKey = 'update.skippedCode';

/// 延迟返回的更新信息：先保存，等没有模态框且应用在前台时再提示一次。
Map<String, dynamic>? _pendingUpdate;
String _pendingCode = '';

bool get hasPendingUpdate => _pendingUpdate != null;

bool _canShowNow(BuildContext context) {
  if (!context.mounted) return false;
  final route = ModalRoute.of(context);
  if (route != null && !route.isCurrent) return false;
  final state = WidgetsBinding.instance.lifecycleState;
  if (state != null && state != AppLifecycleState.resumed) return false;
  return true;
}

/// 打开应用时调用：请求原生检查 GitHub Release，有新版本且未被跳过时弹出提示。
/// 无网络、接口失败或返回异常都静默忽略，不打扰使用。
/// 如果此时用户正在回答计划/权限弹窗，先存起来，等弹窗结束再提示。
Future<void> checkAndPromptUpdate(BuildContext context, {bool Function()? idle}) async {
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
    if (!_canShowNow(context) || idle?.call() == false) {
      _pendingUpdate = info;
      _pendingCode = code;
      return;
    }
    await showUpdateDialog(context, info, code);
  } catch (_) {
    // 更新检查是附加能力，任何异常都不影响正常启动。
  }
}

/// 权限/计划决定等模态框结束后调用：如果期间检查到了新版本，此时再提示一次。
Future<void> maybeShowPendingUpdate(BuildContext context) async {
  final info = _pendingUpdate;
  final code = _pendingCode;
  if (info == null || code.isEmpty) return;
  if (!_canShowNow(context)) return;
  _pendingUpdate = null;
  _pendingCode = '';
  await showUpdateDialog(context, info, code);
}

Future<void> _openUrl(String url) async {
  await _bridge.invokeMethod('openUpdateUrl', {'url': url});
}

Future<void> _showOpenFailed(BuildContext context, String url, String releaseUrl) async {
  final action = await showDialog<String>(
    context: context,
    builder: (ctx) => AlertDialog(
      backgroundColor: Wb.surface,
      title: Text(tr.updateOpenFailed, style: TextStyle(color: Wb.text, fontSize: 14)),
      content: Text(url, style: TextStyle(color: Wb.dim, fontSize: 12)),
      actions: [
        TextButton(
          onPressed: () async {
            try {
              await Clipboard.setData(ClipboardData(text: url));
              if (ctx.mounted) ScaffoldMessenger.of(ctx).showSnackBar(SnackBar(content: Text(tr.updateCopied)));
            } catch (_) {}
            if (ctx.mounted) Navigator.pop(ctx);
          },
          child: Text(tr.updateCopyLink),
        ),
        if (releaseUrl.isNotEmpty)
          TextButton(
            onPressed: () => Navigator.pop(ctx, 'release'),
            child: Text(tr.updateReleasePage),
          ),
        FilledButton(
          onPressed: () => Navigator.pop(ctx, 'retry'),
          child: Text(tr.updateRetry),
        ),
      ],
    ),
  );
  if (action == 'retry') {
    try {
      await _openUrl(url);
    } catch (_) {
      if (context.mounted) await _showOpenFailed(context, url, releaseUrl);
    }
  } else if (action == 'release' && releaseUrl.isNotEmpty) {
    try {
      await _openUrl(releaseUrl);
    } catch (_) {}
  }
}

Future<void> showUpdateDialog(
    BuildContext context, Map<String, dynamic> info, String code) async {
  if (!context.mounted) return;
  final versionName = (info['versionName'] ?? '').toString().trim();
  final notes = (info['notes'] ?? '').toString().trim();
  final downloadUrl = (info['downloadUrl'] ?? '').toString().trim();
  final releaseUrl = (info['htmlUrl'] ?? '').toString().trim();
  {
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
      if (downloadUrl.isEmpty) {
        if (context.mounted) await _showOpenFailed(context, downloadUrl, releaseUrl);
        return;
      }
      try {
        await _openUrl(downloadUrl);
      } catch (_) {
        if (context.mounted) await _showOpenFailed(context, downloadUrl, releaseUrl);
      }
    }
  }
}
