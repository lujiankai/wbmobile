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

  // Reading a balance in another app still needs navigation and screenshots.
  // Only suggest the file whitelist when the task actually concerns files.
  static bool suggestsReadOnly(String text) {
    bool matches(String pattern) =>
        RegExp(pattern, caseSensitive: false).hasMatch(text);
    final files = matches(
      r'文件|目录|路径|文档|报表|日志|/sdcard/|/storage/|\b(files?|folders?|directories|directory|logs?)\b|ファイル|フォルダ|ディレクトリ|파일|폴더|디렉터리',
    );
    final phone = matches(
      r'虚拟屏|主屏|手机界面|支付宝|微信|小程序|点击|点按|截屏|截图|应用内|vscreen|virtual screen|screenshot|tap on|仮想画面|スクリーンショット|가상 화면|스크린샷',
    );
    return files &&
        !phone &&
        matches(r'只读|仅读|仅查看|不修改|不要修改|read[ -]only|読み取りのみ|읽기 전용');
  }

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
      if (readOnly) 'readOnly': true,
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
    this.stop,
    this.hide,
  });
  final AskQuestion question;
  final PlanSend send;
  final PlanDraft? draft;
  final VoidCallback? stop;
  final VoidCallback? hide;
  @override
  State<PlanDialog> createState() => _PlanDialogState();
}

class _PlanDialogState extends State<PlanDialog> {
  late final draft =
      widget.draft ??
      PlanDraft(readOnly: PlanDraft.suggestsReadOnly(widget.question.text));
  bool sending = false, failed = false, invalid = false;
  bool expanded = false;
  String? failureReason;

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
      if (settings.isNotEmpty) value += '\n${jsonEncode(settings)}';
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
      SwitchListTile.adaptive(
        contentPadding: EdgeInsets.zero,
        dense: true,
        title: Text(tr.planReadOnly),
        value: draft.readOnly,
        onChanged: sending ? null : (v) => setState(() => draft.readOnly = v),
      ),
      if (draft.readOnly) ...[
        Text(tr.planReadHint, style: TextStyle(color: Wb.dim, fontSize: 12)),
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
            TextButton(
              onPressed: () => setState(() => draft.adjusting = false),
              child: Text(lang.cancel),
            ),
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
              onPressed: () => setState(() => draft.adjusting = true),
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
                                lang.planCardTitle,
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
                        if (!typing)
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
                              autofocus: true,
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
                          TextButton.icon(
                            onPressed: sending
                                ? null
                                : () => setState(() => expanded = !expanded),
                            icon: Icon(
                              expanded ? Icons.expand_less : Icons.tune,
                              size: 18,
                            ),
                            label: Text(
                              draft.readOnly
                                  ? '${lang.planLimits} · ${lang.planReadOnly}'
                                  : lang.planLimits,
                            ),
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
