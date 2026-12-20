import 'package:flutter/material.dart';

import 'acp.dart';
import 'language.dart';
import 'theme.dart';

/// Each update is a snapshot. A cost-only 0/0 event has no context information.
int? contextPercent(Map update) {
  final used = update['used'];
  final size = update['size'];
  if (used is! num ||
      size is! num ||
      !used.isFinite ||
      !size.isFinite ||
      used < 0 ||
      size < 1) {
    return null;
  }
  if (used >= size) return 100;
  return (used * 100 ~/ size).clamp(0, 100);
}

class ContextUsage {
  int percent = 0;
  int _dismissed = 0;

  int get _level => percent >= 90
      ? 90
      : percent >= 70
      ? 70
      : 0;
  bool get visible => _level > _dismissed;

  void dismiss() => _dismissed = _level;

  void report(int value) {
    percent = value;
    if (_level == 0) _dismissed = 0;
  }
}

String chunkText(Object? content) {
  if (content is String) return content;
  if (content is Map) return content['text']?.toString() ?? '';
  if (content is List) return content.map(chunkText).join();
  return '';
}

/// ACP may send a summary in chunks or broadcast the whole snapshot at once.
/// The normal reply after automatic compaction can belong to the same turn.
class CompactTracker {
  static final _complete = RegExp(
    r'<(cb_summary|conversation_history_summary|summary)(?:\s[^>]*)?>([\s\S]*?)</\1>',
  );
  final _chunks = <String, StringBuffer>{};
  bool confirmed = false;
  bool cancelled = false;
  bool get succeeded => confirmed && !cancelled;

  void onInfo(Object? meta) {
    if (meta is Map &&
        (meta['codebuddy.ai/compact-cancelled'] == true ||
            meta['codebuddy.ai/compact-limit-reached'] == true)) {
      cancelled = true;
    }
  }

  /// Returns true only for internal text that must not enter the reply.
  bool consume(Map update, String text, {bool manual = false}) {
    final meta = update['_meta'];
    final info = meta is Map ? meta : const {};
    final id = acpId(update, 'messageId');
    final start = text.trimLeft();
    final tagged =
        info['codebuddy.ai/isCompactInternal'] == true ||
        start.startsWith('<cb_summary>') ||
        start.startsWith('<cb_summary ');
    final opening =
        manual &&
        (start.startsWith('<conversation_history_summary>') ||
            start.startsWith('<summary>'));
    if (!tagged && !opening && !_chunks.containsKey(id)) return false;
    final buffer = _chunks.putIfAbsent(id, StringBuffer.new)..write(text);
    if (text.contains('>')) {
      final full = buffer.toString();
      final match = _complete.firstMatch(full);
      if (match != null) {
        if (match[2]!.replaceAll(RegExp(r'<[^>]+>'), '').trim().isNotEmpty) {
          confirmed = true;
        }
        _chunks.remove(id);
      }
    }
    return true;
  }
}

class ContextNotice extends StatelessWidget {
  const ContextNotice({
    super.key,
    required this.percent,
    required this.onDismiss,
    required this.onCompact,
    required this.onNew,
  });

  final int percent;
  final VoidCallback onDismiss;
  final VoidCallback? onCompact;
  final VoidCallback? onNew;

  @override
  Widget build(BuildContext context) {
    final high = percent >= 90;
    final color = high ? Wb.warn : Wb.accent;
    final actionStyle = TextButton.styleFrom(
      padding: const EdgeInsets.symmetric(horizontal: 6),
      minimumSize: const Size(0, 38),
      tapTargetSize: MaterialTapTargetSize.shrinkWrap,
      textStyle: const TextStyle(fontSize: 12, fontWeight: FontWeight.w600),
    );
    return Container(
      margin: const EdgeInsets.fromLTRB(12, 0, 12, 6),
      padding: const EdgeInsets.only(left: 10),
      decoration: BoxDecoration(
        color: color.withValues(alpha: 0.09),
        borderRadius: BorderRadius.circular(10),
      ),
      child: Row(
        children: [
          Expanded(
            child: Wrap(
              alignment: WrapAlignment.spaceBetween,
              crossAxisAlignment: WrapCrossAlignment.center,
              children: [
                Padding(
                  padding: const EdgeInsets.symmetric(vertical: 6),
                  child: Text(
                    tr.contextUsed(percent.toString()),
                    style: TextStyle(color: color, fontSize: 12),
                  ),
                ),
                if (high)
                  Wrap(
                    children: [
                      TextButton(
                        style: actionStyle,
                        onPressed: onCompact,
                        child: Text(tr.compact),
                      ),
                      TextButton(
                        style: actionStyle,
                        onPressed: onNew,
                        child: Text(tr.newChat),
                      ),
                    ],
                  ),
              ],
            ),
          ),
          IconButton(
            tooltip: tr.dismissContext,
            onPressed: onDismiss,
            constraints: const BoxConstraints.tightFor(width: 40, height: 40),
            icon: Icon(Icons.close, size: 16, color: Wb.dim),
          ),
        ],
      ),
    );
  }
}
