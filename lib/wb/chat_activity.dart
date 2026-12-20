import 'dart:convert';
import 'package:flutter/material.dart';

import 'language.dart';
import 'memory.dart';
import 'theme.dart';

typedef Activity = Map<String, dynamic>;

// No prompts, answers or memory text. Resolve titles only at the user's request.
class ChatActivity {
  final records = <Activity>[];
  final pins = <String>{};
  final opened = <String, int>{};

  void restore(String? raw) {
    records.clear();
    opened.clear();
    pins.clear();
    if (raw == null) return;
    try {
      final data = jsonDecode(raw) as Map;
      pins.addAll((data['pins'] as List).whereType<String>());
      opened.addAll(Map<String, int>.from(data['opened']));
      for (final row in (data['rows'] as List).whereType<Activity>()) {
        if (row['sid'] is String &&
            row['t'] is int &&
            (row['c'] == null || row['c'] is num)) {
          records.add(row);
        }
      }
    } on Object {
      records.clear();
      opened.clear();
      pins.clear();
    }
  }

  String encode() =>
      jsonEncode({'pins': pins.toList(), 'opened': opened, 'rows': records});

  void touch(String sid) {
    opened.remove(sid);
    opened[sid] = DateTime.now().millisecondsSinceEpoch;
    if (opened.length > 1000) opened.remove(opened.keys.first);
  }

  void remove(String sid) {
    pins.remove(sid);
    opened.remove(sid);
    records.removeWhere((r) => r['sid'] == sid);
  }

  Iterable<Activity> forChat(String sid) =>
      records.reversed.where((r) => r['sid'] == sid);

  double total(String sid) =>
      forChat(sid).fold<double>(0, (n, r) => n + (r['c'] as num? ?? 0));

  bool add(Activity entry) {
    final existing = forChat(entry['sid'])
        .where(
          (r) =>
              (entry['turnId'] != null && entry['turnId'] == r['turnId']) ||
              (entry['request'] != null && entry['request'] == r['request']) ||
              (entry['message'] != null && entry['message'] == r['message']),
        )
        .firstOrNull;
    if (existing != null) {
      existing.addAll(entry);
      return false;
    }
    records.add(entry);
    if (records.length > 2000) records.removeAt(0);
    return true;
  }
}

String shortDate(BuildContext context, int ms) {
  final date = DateTime.fromMillisecondsSinceEpoch(ms);
  final local = MaterialLocalizations.of(context);
  return '${local.formatShortDate(date)} ${local.formatTimeOfDay(TimeOfDay.fromDateTime(date), alwaysUse24HourFormat: MediaQuery.alwaysUse24HourFormatOf(context))}';
}

class MemoryReceipt extends StatefulWidget {
  const MemoryReceipt({super.key, required this.entry, required this.owner});
  final Activity entry;
  final String owner;
  @override
  State<MemoryReceipt> createState() => _MemoryReceiptState();
}

class _MemoryReceiptState extends State<MemoryReceipt> {
  late Future<Activity> _load;
  @override
  void initState() {
    super.initState();
    _load = _get();
  }

  Future<Activity> _get() async {
    if (widget.entry['skip'] == true) return {};
    final r = await MemApi.call('receipt', {
      'owner': widget.owner,
      'projectId': widget.entry['project'] ?? '',
      'sessionId': widget.entry['sid'],
      'turnId': widget.entry['turnId'],
      'omitted': widget.entry['omitted'] ?? [],
    }).timeout(const Duration(seconds: 4));
    if (r['items'] is! List || r['error'] != null) throw StateError('receipt');
    return r;
  }

  @override
  Widget build(BuildContext context) {
    if (widget.entry['skip'] == true) return Text(tr.memoryInactiveTurn);
    return FutureBuilder<Activity>(
      future: _load,
      builder: (ctx, snapshot) {
        if (snapshot.hasError) {
          return TextButton.icon(
            onPressed: () => setState(() => _load = _get()),
            icon: const Icon(Icons.refresh),
            label: Text(tr.retry),
          );
        }
        if (!snapshot.hasData) return const LinearProgressIndicator();
        final data = snapshot.data!;
        final items = (data['items'] as List).whereType<Map>();
        final groups = {
          'injected': tr.memoryAuto,
          'repeated': tr.reuse,
          'tool_search': tr.memoryToolSearch,
          'tool_read': tr.memoryToolRead,
          'omitted': tr.memoryOmitted,
        };
        return Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Text(
              tr.receiptTokens((data['tokens'] ?? 0).toString()),
              style: TextStyle(color: Wb.accent),
            ),
            if (items.isEmpty)
              Padding(
                padding: const EdgeInsets.only(top: 12),
                child: Text(tr.memoryNoHits),
              ),
            for (final group in groups.entries)
              if (items.any((r) => r['kind'] == group.key)) ...[
                const SizedBox(height: 14),
                Text(
                  group.value,
                  style: const TextStyle(fontWeight: FontWeight.w600),
                ),
                for (final it in items.where((r) => r['kind'] == group.key))
                  Padding(
                    padding: const EdgeInsets.only(top: 5),
                    child: Text('• ${it["summary"] ?? tr.memoryRedacted}'),
                  ),
              ],
            if ((data['pending'] ?? 0) > 0)
              Padding(
                padding: const EdgeInsets.only(top: 14),
                child: Text(
                  tr.pendingThisTurn(data['pending'].toString()),
                  style: TextStyle(color: Wb.accent),
                ),
              ),
            const SizedBox(height: 12),
          ],
        );
      },
    );
  }
}

class TaskClock extends StatefulWidget {
  const TaskClock({super.key, required this.started, required this.last});
  final DateTime started, last;
  @override
  State<TaskClock> createState() => _TaskClockState();
}

class _TaskClockState extends State<TaskClock> {
  late final _ticks = Stream<int>.periodic(
    const Duration(seconds: 1),
    (i) => i,
  );
  @override
  Widget build(BuildContext context) => StreamBuilder<int>(
    stream: _ticks,
    builder: (ctx, _) {
      final now = DateTime.now();
      final elapsed = now.difference(widget.started).inSeconds.clamp(0, 999999);
      final idle = now.difference(widget.last).inSeconds;
      final clock =
          '${elapsed ~/ 60}:${(elapsed % 60).toString().padLeft(2, "0")}';
      final label = idle >= 30
          ? '$clock · ${tr.timeWaiting(idle.toString())}'
          : clock;
      return Tooltip(
        message: label,
        child: Text(
          label,
          style: TextStyle(color: idle >= 30 ? Wb.warn : Wb.dim, fontSize: 11),
          maxLines: idle >= 30 ? 2 : 1,
          overflow: TextOverflow.ellipsis,
        ),
      );
    },
  );
}
