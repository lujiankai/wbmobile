import 'dart:convert';

import 'package:flutter/material.dart';

import 'theme.dart';

/// ACP 的 kind 表示含义，optionId 只用于原样回传，二者不一定相同。
class PermissionChoice {
  PermissionChoice(this.id, this.kind, [this.name = '']);
  final String id;
  final String kind;
  final String name;

  static List<PermissionChoice> fromAcp(Object? options) {
    if (options is! List) return const [];
    final choices = <PermissionChoice>[];
    final ids = <String>{};
    for (final option in options.whereType<Map>()) {
      final id = option['optionId'];
      if (id is! String || id.isEmpty || !ids.add(id)) continue;
      final kind = (option['kind'] ?? id).toString();
      choices.add(
        PermissionChoice(id, kind, (option['name'] ?? '').toString()),
      );
    }
    return choices;
  }

  String get label => switch (kind) {
    'allow_once' || 'allow' => '允许一次',
    'reject_once' || 'deny' || 'reject' => '拒绝',
    'allow_always' || 'allowAll' => '始终允许',
    'reject_always' => '始终拒绝',
    'rejectAndExitPlan' => '拒绝并退出计划',
    _ => name.isNotEmpty ? name : id,
  };

  bool get once => kind == 'allow_once' || kind == 'allow';
  bool get lasting =>
      kind == 'allow_always' || kind == 'allowAll' || kind == 'reject_always';
}

class ToolPermissionSheet extends StatefulWidget {
  const ToolPermissionSheet({
    super.key,
    required this.title,
    required this.details,
    required this.choices,
  });

  final String title;
  final Object? details;
  final List<PermissionChoice> choices;

  @override
  State<ToolPermissionSheet> createState() => _ToolPermissionSheetState();
}

class _ToolPermissionSheetState extends State<ToolPermissionSheet> {
  PermissionChoice? _confirm;

  @override
  Widget build(BuildContext context) {
    final details = widget.details;
    final input = details is Map || details is List
        ? const JsonEncoder.withIndent('  ').convert(details)
        : details?.toString() ?? '';
    final options = [...widget.choices]
      ..sort((a, b) {
        int order(PermissionChoice o) => o.once ? 0 : (o.lasting ? 2 : 1);
        return order(a).compareTo(order(b));
      });
    final confirm = _confirm;
    return SafeArea(
      child: SingleChildScrollView(
        padding: const EdgeInsets.fromLTRB(18, 18, 18, 12),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Row(
              children: [
                Icon(Icons.shield_outlined, size: 19, color: Wb.warn),
                const SizedBox(width: 8),
                Text(
                  '需要授权',
                  style: TextStyle(
                    color: Wb.text,
                    fontSize: 16,
                    fontWeight: FontWeight.w600,
                  ),
                ),
              ],
            ),
            const SizedBox(height: 10),
            Text(widget.title, style: TextStyle(color: Wb.text, fontSize: 14)),
            if (input.isNotEmpty) ...[
              const SizedBox(height: 10),
              Container(
                constraints: BoxConstraints(
                  maxHeight: MediaQuery.sizeOf(context).height * .32,
                ),
                padding: const EdgeInsets.all(10),
                decoration: BoxDecoration(
                  color: Wb.surface,
                  borderRadius: BorderRadius.circular(8),
                ),
                child: SingleChildScrollView(
                  child: SelectableText(
                    input,
                    style: TextStyle(color: Wb.dim, fontSize: 12, height: 1.45),
                  ),
                ),
              ),
            ],
            const SizedBox(height: 12),
            if (confirm != null) ...[
              Text(
                '确认「${confirm.label}」？引擎可能记住这次选择，后续同类操作将不再询问。',
                style: TextStyle(color: Wb.warn, fontSize: 13),
              ),
              FilledButton(
                onPressed: () => Navigator.pop(context, confirm.id),
                child: Text('确认${confirm.label}'),
              ),
              TextButton(
                onPressed: () => setState(() => _confirm = null),
                child: const Text('返回'),
              ),
            ] else ...[
              for (final option in options)
                if (option.once)
                  FilledButton(
                    onPressed: () => Navigator.pop(context, option.id),
                    child: Text(option.label),
                  )
                else
                  OutlinedButton(
                    onPressed: () {
                      if (option.lasting) {
                        setState(() => _confirm = option);
                      } else {
                        Navigator.pop(context, option.id);
                      }
                    },
                    child: Text(option.label),
                  ),
              if (!options.any(
                (o) => o.kind == 'deny' || o.kind == 'reject_once',
              ))
                TextButton(
                  onPressed: () => Navigator.pop(context),
                  child: const Text('取消操作'),
                ),
            ],
          ],
        ),
      ),
    );
  }
}
