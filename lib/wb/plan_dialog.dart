import 'package:flutter/material.dart';

import 'language.dart';
import 'questions.dart';
import 'theme.dart';

typedef PlanSend = Future<void> Function(Map<String, dynamic> answers);

/// 独立的计划确认卡。决定只能由本地化按钮提交固定值，自由输入只作为调整原文发送。
class PlanDialog extends StatefulWidget {
  const PlanDialog({super.key, required this.question, required this.send});

  final AskQuestion question;
  final PlanSend send;

  @override
  State<PlanDialog> createState() => _PlanDialogState();
}

class _PlanDialogState extends State<PlanDialog> {
  static const _kApprove = 'wb:plan:approve';
  static const _kDelegate = 'wb:plan:delegate';
  static const _kPause = 'wb:plan:pause';
  static const _kAdjust = 'wb:plan:adjust';

  final _adjust = TextEditingController();
  bool _sent = false;
  bool _adjusting = false;
  bool _failed = false;

  @override
  void dispose() {
    _adjust.dispose();
    super.dispose();
  }

  Future<void> _submit(String value) async {
    if (_sent) return;
    setState(() {
      _sent = true;
      _failed = false;
    });
    try {
      await widget.send(<String, dynamic>{widget.question.id: value});
      if (mounted && ModalRoute.of(context)?.isCurrent == true) {
        Navigator.of(context).pop();
      }
    } catch (_) {
      if (mounted) {
        setState(() {
          _sent = false;
          _failed = true;
        });
      }
    }
  }

  Widget _button(String label, VoidCallback? onTap, {bool primary = false}) {
    final child = Text(label, style: const TextStyle(fontSize: 13));
    if (primary) {
      return FilledButton(
        onPressed: _sent ? null : onTap,
        style: FilledButton.styleFrom(
          padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
          minimumSize: const Size(0, 40),
          shape: RoundedRectangleBorder(
            borderRadius: BorderRadius.circular(10),
          ),
        ),
        child: child,
      );
    }
    return OutlinedButton(
      onPressed: _sent ? null : onTap,
      style: OutlinedButton.styleFrom(
        foregroundColor: Wb.text,
        side: BorderSide(color: Wb.line),
        padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
        minimumSize: const Size(0, 40),
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(10)),
      ),
      child: child,
    );
  }

  @override
  Widget build(BuildContext context) {
    final q = widget.question;
    final plan = q.text.trim().isEmpty ? tr.planCardTitle : q.text.trim();
    return PopScope(
      canPop: false,
      child: AlertDialog(
        insetPadding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
        scrollable: true,
        backgroundColor: Wb.surface,
        titlePadding: const EdgeInsets.fromLTRB(20, 18, 20, 8),
        title: Row(
          children: [
            Icon(Icons.fact_check_outlined, color: Wb.accent, size: 20),
            const SizedBox(width: 8),
            Expanded(
              child: Text(
                tr.planCardTitle,
                style: TextStyle(
                  color: Wb.text,
                  fontSize: 15.5,
                  fontWeight: FontWeight.w700,
                ),
              ),
            ),
          ],
        ),
        contentPadding: const EdgeInsets.fromLTRB(20, 2, 20, 8),
        content: ConstrainedBox(
          constraints: BoxConstraints(
            maxHeight: MediaQuery.sizeOf(context).height * .52,
          ),
          child: SingleChildScrollView(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Container(
                  width: double.maxFinite,
                  padding: const EdgeInsets.all(11),
                  decoration: BoxDecoration(
                    color: Wb.surfaceHi,
                    borderRadius: BorderRadius.circular(10),
                    border: Border.all(color: Wb.line),
                  ),
                  child: SelectableText(
                    plan,
                    style: TextStyle(
                      color: Wb.text,
                      fontSize: 12.5,
                      height: 1.55,
                    ),
                  ),
                ),
                const SizedBox(height: 8),
                Text(
                  tr.planNote,
                  style: TextStyle(color: Wb.dim, fontSize: 11, height: 1.45),
                ),
                if (_adjusting) ...[
                  const SizedBox(height: 10),
                  TextField(
                    controller: _adjust,
                    autofocus: true,
                    enabled: !_sent,
                    minLines: 2,
                    maxLines: 5,
                    maxLength: 2000,
                    style: TextStyle(
                      color: Wb.text,
                      fontSize: 12.5,
                      height: 1.45,
                    ),
                    decoration: InputDecoration(
                      hintText: tr.planAdjustHint,
                      hintStyle: TextStyle(color: Wb.dim, fontSize: 12),
                      counterText: '',
                      border: OutlineInputBorder(
                        borderRadius: BorderRadius.circular(10),
                      ),
                      isDense: true,
                    ),
                  ),
                  const SizedBox(height: 6),
                  Align(
                    alignment: Alignment.centerRight,
                    child: FilledButton(
                      onPressed: _sent
                          ? null
                          : () {
                              final text = _adjust.text.replaceAll(
                                '\r\n',
                                '\n',
                              );
                              _submit(
                                text.trim().isEmpty
                                    ? _kAdjust
                                    : '$_kAdjust\n$text',
                              );
                            },
                      style: FilledButton.styleFrom(
                        padding: const EdgeInsets.symmetric(
                          horizontal: 14,
                          vertical: 9,
                        ),
                        minimumSize: const Size(0, 38),
                        shape: RoundedRectangleBorder(
                          borderRadius: BorderRadius.circular(10),
                        ),
                      ),
                      child: Text(
                        tr.planSubmitAdjust,
                        style: const TextStyle(fontSize: 12.5),
                      ),
                    ),
                  ),
                ],
                if (_failed) ...[
                  const SizedBox(height: 8),
                  Text(
                    tr.planSendFailed,
                    style: TextStyle(color: Wb.err, fontSize: 11.5),
                  ),
                ],
              ],
            ),
          ),
        ),
        actionsPadding: const EdgeInsets.fromLTRB(14, 0, 14, 14),
        actions: [
          Wrap(
            spacing: 8,
            runSpacing: 6,
            alignment: WrapAlignment.end,
            children: [
              _button(tr.planPause, () => _submit(_kPause)),
              if (_adjusting)
                _button(tr.cancel, () => setState(() => _adjusting = false))
              else ...[
                _button(tr.planAdjust, () => setState(() => _adjusting = true)),
                _button(tr.planDelegate, () => _submit(_kDelegate)),
                _button(
                  tr.planApprove,
                  () => _submit(_kApprove),
                  primary: true,
                ),
              ],
            ],
          ),
        ],
      ),
    );
  }
}
