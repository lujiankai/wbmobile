import 'dart:convert';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'language.dart';
import 'questions.dart';
import 'theme.dart';

typedef PlanSend = Future<void> Function(Map<String, dynamic> answers);

class PlanDraft {
  bool readOnly;
  String dir = '',
      calls = '0',
      credits = '0',
      failures = '2',
      idle = '90',
      adjustment = '';
  bool adjusting = false;
  PlanDraft({this.readOnly = false});

  // Only the user-operated switch can restrict the plan to file tools.
  PlanDraft forResume() => PlanDraft(readOnly: readOnly)
    ..dir = dir
    ..calls = calls
    ..credits = credits
    ..failures = failures
    ..idle = idle;

  Map<String, dynamic>? limits() {
    final n = int.tryParse(calls),
        f = int.tryParse(failures),
        seconds = int.tryParse(idle);
    final c = double.tryParse(credits);
    if (n == null ||
        n < 0 ||
        n > 100000 ||
        f == null ||
        f < 1 ||
        f > 99 ||
        seconds == null ||
        seconds < 0 ||
        seconds > 86400 ||
        c == null ||
        !c.isFinite ||
        c < 0 ||
        (readOnly &&
            dir.trim().isNotEmpty &&
            (!dir.trim().startsWith('/') || dir.length > 4096))) {
      return null;
    }
    return {
      'readOnly': readOnly,
      if (readOnly && dir.trim().isNotEmpty) 'dir': dir.trim(),
      if (n > 0) 'maxTools': n,
      if (c > 0) 'maxCredits': c,
      if (f != 2) 'maxFailures': f,
      if (seconds != 90) 'idleSeconds': seconds,
    };
  }
}

class PlanDialog extends StatefulWidget {
  const PlanDialog({
    super.key,
    required this.question,
    required this.send,
    this.draft,
    this.enginePlanOnly = false,
    this.stop,
    this.hide,
  });
  final AskQuestion question;
  final PlanSend send;
  final PlanDraft? draft;
  final bool enginePlanOnly;
  final VoidCallback? stop;
  final VoidCallback? hide;
  @override
  State<PlanDialog> createState() => _PlanDialogState();
}

class _PlanDialogState extends State<PlanDialog> {
  late final draft = widget.draft ?? PlanDraft();
  bool sending = false, failed = false, invalid = false;
  bool expanded = false;
  String? failureReason;
  final _adjustFocus = FocusNode();

  @override
  void initState() {
    super.initState();
    if (draft.adjusting) _focusEditor();
  }

  void _focusEditor() {
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || !draft.adjusting || sending) return;
      _adjustFocus.requestFocus();
    });
  }

  void _edit(bool active) {
    FocusScope.of(context).unfocus();
    setState(() {
      draft.adjusting = active;
      failed = invalid = false;
    });
    if (active) _focusEditor();
  }

  @override
  void dispose() {
    _adjustFocus.dispose();
    super.dispose();
  }

  Future<void> submit(String value) async {
    if (sending) return;
    if (value == 'wb:plan:approve' || value == 'wb:plan:delegate') {
      final settings = draft.limits();
      if (settings == null) {
        setState(() {
          invalid = true;
          expanded = true;
        });
        return;
      }
      value += '\n${jsonEncode(settings)}';
    }
    setState(() {
      sending = true;
      failed = false;
      invalid = false;
    });
    try {
      await widget.send({widget.question.id: value});
      if (mounted && ModalRoute.of(context)?.isCurrent == true) {
        Navigator.of(context).pop();
      }
    } catch (e) {
      if (mounted) {
        setState(() {
          sending = false;
          failed = true;
          final reason = e is PlatformException ? e.message : null;
          failureReason = switch (reason) {
            'WB_PLAN_STALE' => tr.planStale,
            'WB_PLAN_NOT_READY' => tr.planNotReady,
            '引擎尚未接收本次回复' => tr.answerNotReceived,
            _ => null,
          };
        });
      }
    }
  }

  Widget field(
    String label,
    String value,
    ValueChanged<String> change, {
    bool path = false,
  }) => Padding(
    padding: const EdgeInsets.only(top: 10),
    child: TextFormField(
      key: ValueKey(label),
      initialValue: value,
      enabled: !sending,
      keyboardType: path
          ? TextInputType.text
          : const TextInputType.numberWithOptions(decimal: true),
      onChanged: change,
      decoration: InputDecoration(
        labelText: label,
        isDense: true,
        border: const OutlineInputBorder(),
      ),
    ),
  );

  Widget limits() => Column(
    crossAxisAlignment: CrossAxisAlignment.start,
    children: [
      if (draft.readOnly) ...[
        field(tr.planDir, draft.dir, (s) => draft.dir = s, path: true),
      ],
      field(tr.planCallCap, draft.calls, (s) => draft.calls = s),
      field(tr.planCreditCap, draft.credits, (s) => draft.credits = s),
      field(tr.planFailureCap, draft.failures, (s) => draft.failures = s),
      field(tr.planIdleCap, draft.idle, (s) => draft.idle = s),
      const SizedBox(height: 8),
      Text(tr.planBudgetHint, style: TextStyle(color: Wb.dim, fontSize: 12)),
    ],
  );

  @override
  Widget build(BuildContext context) {
    final lang = tr;
    final blank = draft.adjustment.trim().isEmpty;
    final editing = draft.adjusting;
    final typing = editing && MediaQuery.viewInsetsOf(context).bottom > 0;
    final short =
        MediaQuery.sizeOf(context).height -
            MediaQuery.viewInsetsOf(context).bottom <
        350;
    final controls = Wrap(
      spacing: 6,
      runSpacing: 3,
      alignment: WrapAlignment.end,
      children: [
        if (widget.stop != null && (failed || sending))
          TextButton(
            onPressed: widget.stop,
            child: Text(lang.planStopNow, style: TextStyle(color: Wb.err)),
          ),
        if (!sending) ...[
          OutlinedButton(
            onPressed: () => submit('wb:plan:pause'),
            child: Text(lang.planPause),
          ),
          if (editing) ...[
            TextButton(onPressed: () => _edit(false), child: Text(lang.cancel)),
            FilledButton(
              onPressed: blank
                  ? null
                  : () => submit(
                      'wb:plan:adjust\n${draft.adjustment.replaceAll('\r\n', '\n')}',
                    ),
              child: Text(lang.planSubmitAdjust),
            ),
          ] else ...[
            OutlinedButton(
              onPressed: () => _edit(true),
              child: Text(lang.planAdjust),
            ),
            OutlinedButton(
              onPressed: () => submit('wb:plan:delegate'),
              child: Text(lang.planDelegate),
            ),
            FilledButton(
              onPressed: () => submit('wb:plan:approve'),
              child: Text(lang.planApprove),
            ),
          ],
        ],
      ],
    );
    return PopScope(
      canPop: false,
      onPopInvokedWithResult: (didPop, _) {
        if (!didPop && !sending) widget.hide?.call();
      },
      child: Dialog(
        backgroundColor: Wb.surface,
        insetPadding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 500),
          child: Padding(
            padding: const EdgeInsets.fromLTRB(16, 8, 16, 10),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Flexible(
                  child: SingleChildScrollView(
                    key: ValueKey(editing),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Row(
                          children: [
                            Icon(
                              Icons.fact_check_outlined,
                              color: Wb.accent,
                              size: 20,
                            ),
                            const SizedBox(width: 8),
                            Expanded(
                              child: Text(
                                editing ? lang.planAdjust : lang.planCardTitle,
                                style: TextStyle(
                                  fontSize: 16,
                                  color: Wb.text,
                                  fontWeight: FontWeight.bold,
                                ),
                              ),
                            ),
                            if (widget.hide != null)
                              IconButton(
                                tooltip: lang.planHide,
                                onPressed: sending ? null : widget.hide,
                                icon: const Icon(Icons.expand_more),
                              ),
                          ],
                        ),
                        if (!editing)
                          Container(
                            width: double.infinity,
                            padding: const EdgeInsets.all(12),
                            decoration: BoxDecoration(
                              color: Wb.surfaceHi,
                              borderRadius: BorderRadius.circular(12),
                            ),
                            child: SelectableText(
                              widget.question.text.trim(),
                              style: TextStyle(
                                color: Wb.text,
                                fontSize: 13,
                                height: 1.5,
                              ),
                            ),
                          ),
                        if (editing)
                          Padding(
                            padding: const EdgeInsets.only(top: 12),
                            child: TextFormField(
                              key: const ValueKey('plan-adjustment'),
                              initialValue: draft.adjustment,
                              focusNode: _adjustFocus,
                              enabled: !sending,
                              minLines: 2,
                              maxLines: typing ? 3 : 5,
                              maxLength: 2000,
                              onChanged: (value) =>
                                  setState(() => draft.adjustment = value),
                              decoration: InputDecoration(
                                hintText: lang.planAdjustHint,
                                border: const OutlineInputBorder(),
                                counterText: '',
                              ),
                            ),
                          )
                        else ...[
                          const SizedBox(height: 8),
                          Text(
                            lang.planNote,
                            style: TextStyle(color: Wb.dim, fontSize: 12),
                          ),
                          SwitchListTile.adaptive(
                            key: const ValueKey('plan-file-only'),
                            contentPadding: EdgeInsets.zero,
                            dense: true,
                            title: Text(lang.planReadOnly),
                            subtitle: Text(
                              draft.readOnly
                                  ? lang.planReadHint
                                  : lang.planNormalScope,
                              style: TextStyle(color: Wb.dim, fontSize: 12),
                            ),
                            value: draft.readOnly,
                            onChanged: sending
                                ? null
                                : (v) => setState(() {
                                    draft.readOnly = v;
                                    invalid = false;
                                  }),
                          ),
                          if (widget.enginePlanOnly)
                            Text(
                              lang.planEngineOnly,
                              style: TextStyle(color: Wb.warn, fontSize: 12),
                            ),
                          TextButton.icon(
                            onPressed: sending
                                ? null
                                : () => setState(() => expanded = !expanded),
                            icon: Icon(
                              expanded ? Icons.expand_less : Icons.tune,
                              size: 18,
                            ),
                            label: Text(lang.planLimits),
                          ),
                          if (expanded) limits(),
                        ],
                        if (short) controls,
                      ],
                    ),
                  ),
                ),
                if (sending) ...[
                  const LinearProgressIndicator(),
                  Text(lang.planSending),
                ],
                if (failed || invalid)
                  Text(
                    failed
                        ? (failureReason ?? lang.planSendFailed)
                        : lang.planInvalid,
                    style: TextStyle(color: Wb.err, fontSize: 12),
                  ),
                if (!short) controls,
              ],
            ),
          ),
        ),
      ),
    );
  }
}

/// A redirected task is a new user turn. It must not overwrite the composer.
class DirectionDialog extends StatefulWidget {
  const DirectionDialog({
    super.key,
    required this.initial,
    required this.onChanged,
  });
  final String initial;
  final ValueChanged<String> onChanged;
  @override
  State<DirectionDialog> createState() => _DirectionDialogState();
}

class _DirectionDialogState extends State<DirectionDialog> {
  late String text = widget.initial;
  @override
  Widget build(BuildContext context) {
    final short =
        MediaQuery.sizeOf(context).height -
            MediaQuery.viewInsetsOf(context).bottom <
        390;
    return Dialog(
      backgroundColor: Wb.surface,
      insetPadding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
      child: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 500),
        child: SingleChildScrollView(
          padding: const EdgeInsets.fromLTRB(18, 14, 18, 10),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                tr.planChange,
                style: TextStyle(
                  fontSize: 17,
                  fontWeight: FontWeight.bold,
                  color: Wb.text,
                ),
              ),
              if (!short)
                Padding(
                  padding: const EdgeInsets.only(top: 6),
                  child: Text(
                    tr.planDirectionInfo,
                    style: TextStyle(color: Wb.dim, fontSize: 13),
                  ),
                ),
              const SizedBox(height: 12),
              TextFormField(
                key: const ValueKey('plan-direction-input'),
                autofocus: true,
                initialValue: widget.initial,
                minLines: short ? 2 : 3,
                maxLines: short ? 3 : 6,
                maxLength: 2000,
                onChanged: (v) {
                  widget.onChanged(v);
                  setState(() => text = v);
                },
                decoration: InputDecoration(
                  hintText: tr.planDirectionHint,
                  border: const OutlineInputBorder(),
                  counterText: '',
                ),
              ),
              const SizedBox(height: 10),
              Align(
                alignment: Alignment.centerRight,
                child: Wrap(
                  alignment: WrapAlignment.end,
                  spacing: 8,
                  children: [
                    TextButton(
                      onPressed: () => Navigator.pop(context),
                      child: Text(tr.cancel),
                    ),
                    FilledButton(
                      onPressed: text.trim().isEmpty
                          ? null
                          : () => Navigator.pop(context, text.trim()),
                      child: Text(tr.planDirectionSend),
                    ),
                  ],
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }
}
