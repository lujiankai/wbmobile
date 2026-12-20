import 'package:flutter/material.dart';

import 'language.dart';
import 'questions.dart';
import 'theme.dart';

typedef SendAnswers = Future<void> Function(Map<String, dynamic>? answers);

/// One dialog per request. Retain edits until the engine accepts the response.
class QuestionDialog extends StatefulWidget {
  const QuestionDialog({
    super.key,
    required this.questions,
    required this.send,
  });

  final List<AskQuestion> questions;
  final SendAnswers send;

  @override
  State<QuestionDialog> createState() => _QuestionDialogState();
}

class _QuestionDialogState extends State<QuestionDialog> {
  // The same editable elements move into the full scroll view on small screens.
  final _formKey = GlobalKey();
  late final _answers = widget.questions.map(QuestionAnswer.new).toList();
  late final _fields = List.generate(
    _answers.length,
    (_) => TextEditingController(),
  );
  bool _sending = false;
  bool _failed = false;

  @override
  void dispose() {
    for (final field in _fields) {
      field.dispose();
    }
    super.dispose();
  }

  bool get _ready => _answers.isNotEmpty && _answers.every((a) => a.answered);

  Future<void> _submit({bool skip = false}) async {
    if (_sending || (!skip && !_ready)) return;
    final data = skip
        ? null
        : <String, dynamic>{
            for (final answer in _answers) answer.question.id: answer.value,
          };
    FocusScope.of(context).unfocus();
    setState(() {
      _sending = true;
      _failed = false;
    });
    try {
      await widget.send(data);
      // The turn may have ended (e.g. notification stop) during the request.
      if (mounted && ModalRoute.of(context)?.isCurrent == true) {
        Navigator.of(context).pop();
      }
    } catch (_) {
      if (mounted) {
        setState(() {
          _sending = false;
          _failed = true;
        });
      }
    }
  }

  Widget _option(int index, int choice) {
    final answer = _answers[index];
    final option = answer.question.options[choice];
    final checked = answer.selected.contains(choice);
    final multiple = answer.question.multiple;
    final icon = multiple
        ? (checked ? Icons.check_box : Icons.check_box_outline_blank)
        : (checked ? Icons.radio_button_checked : Icons.radio_button_off);
    return Padding(
      padding: const EdgeInsets.only(bottom: 7),
      child: Semantics(
        checked: checked,
        inMutuallyExclusiveGroup: !multiple,
        child: Material(
          color: checked ? Wb.accentSoft : Wb.c0,
          shape: RoundedRectangleBorder(
            borderRadius: BorderRadius.circular(11),
            side: BorderSide(color: checked ? Wb.accent : Wb.line),
          ),
          child: InkWell(
            borderRadius: BorderRadius.circular(11),
            onTap: _sending
                ? null
                : () {
                    FocusScope.of(context).unfocus();
                    setState(() {
                      if (!multiple) _fields[index].clear();
                      answer.choose(choice);
                      _failed = false;
                    });
                  },
            child: ConstrainedBox(
              constraints: const BoxConstraints(minHeight: 46),
              child: Padding(
                padding: const EdgeInsets.symmetric(
                  horizontal: 12,
                  vertical: 10,
                ),
                child: Row(
                  children: [
                    Icon(icon, size: 18, color: checked ? Wb.accent : Wb.dim),
                    const SizedBox(width: 10),
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            option.label,
                            style: TextStyle(
                              color: checked ? Wb.accent : Wb.text,
                              fontSize: 14,
                              fontWeight: FontWeight.w500,
                            ),
                          ),
                          if (option.description.isNotEmpty)
                            Padding(
                              padding: const EdgeInsets.only(top: 3),
                              child: Text(
                                option.description,
                                style: TextStyle(
                                  color: Wb.dim,
                                  fontSize: 12,
                                  height: 1.45,
                                ),
                              ),
                            ),
                        ],
                      ),
                    ),
                  ],
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }

  Widget _question(int i) {
    final answer = _answers[i];
    final question = answer.question;
    final choices = question.options.isNotEmpty;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        if (i > 0) Divider(height: 30, color: Wb.line),
        if (_answers.length > 1 || choices)
          Padding(
            padding: const EdgeInsets.only(bottom: 5),
            child: Text(
              [
                if (_answers.length > 1) tr.questionNumber((i + 1).toString()),
                if (choices) question.multiple ? tr.multipleOrMore : tr.singleOrCustom,
              ].join(' · '),
              style: TextStyle(color: Wb.dim, fontSize: 12),
            ),
          ),
        Text(
          question.text.isEmpty ? tr.questionLabel((i + 1).toString()) : question.text,
          style: TextStyle(
            color: Wb.text,
            fontSize: 15,
            fontWeight: FontWeight.w600,
            height: 1.45,
          ),
        ),
        const SizedBox(height: 12),
        for (var k = 0; k < question.options.length; k++) _option(i, k),
        TextField(
          key: ValueKey('answer-$i'),
          controller: _fields[i],
          readOnly: _sending,
          minLines: 1,
          maxLines: 4,
          keyboardType: TextInputType.multiline,
          textInputAction: TextInputAction.newline,
          style: TextStyle(color: Wb.text, fontSize: 14, height: 1.45),
          decoration: InputDecoration(
            hintText: tr.customAnswer,
            hintStyle: TextStyle(color: Wb.dim, fontSize: 14),
            prefixIcon: Icon(Icons.edit_outlined, size: 18, color: Wb.dim),
            filled: true,
            fillColor: Wb.c0,
            contentPadding: const EdgeInsets.symmetric(
              horizontal: 12,
              vertical: 13,
            ),
            enabledBorder: OutlineInputBorder(
              borderRadius: BorderRadius.circular(11),
              borderSide: BorderSide(color: Wb.line),
            ),
            focusedBorder: OutlineInputBorder(
              borderRadius: BorderRadius.circular(11),
              borderSide: BorderSide(color: Wb.accent, width: 1.5),
            ),
          ),
          onChanged: (text) => setState(() {
            answer.type(text);
            _failed = false;
          }),
        ),
      ],
    );
  }

  @override
  Widget build(BuildContext context) {
    final count = _answers.where((a) => a.answered).length;
    final form = Column(
      key: _formKey,
      mainAxisSize: MainAxisSize.min,
      children: [for (var i = 0; i < _answers.length; i++) _question(i)],
    );
    final header = Padding(
      padding: const EdgeInsets.only(bottom: 14),
      child: Row(
        children: [
          Icon(Icons.chat_bubble_outline, size: 18, color: Wb.accent),
          const SizedBox(width: 9),
          Expanded(
            child: Text(
              tr.answerNeeded,
              style: TextStyle(
                color: Wb.text,
                fontSize: 16,
                fontWeight: FontWeight.w600,
              ),
            ),
          ),
          if (_answers.length > 1)
            Text(
              '$count / ${_answers.length}',
              style: TextStyle(color: Wb.dim, fontSize: 13),
            ),
        ],
      ),
    );
    final footer = Column(
      mainAxisSize: MainAxisSize.min,
      children: [
        if (_failed)
          Padding(
            padding: const EdgeInsets.only(top: 10),
            child: Text(
              tr.answerDeliveryFailed,
              style: TextStyle(color: Wb.err, fontSize: 12),
            ),
          ),
        const SizedBox(height: 10),
        Row(
          children: [
            TextButton(
              onPressed: _sending ? null : () => _submit(skip: true),
              child: Text(tr.skip),
            ),
            const Spacer(),
            FilledButton(
              onPressed: _sending || !_ready ? null : _submit,
              child: _sending
                  ? const SizedBox.square(
                      dimension: 16,
                      child: CircularProgressIndicator(strokeWidth: 2),
                    )
                  : Text(tr.submit),
            ),
          ],
        ),
      ],
    );
    return PopScope(
      canPop: false,
      onPopInvokedWithResult: (popped, _) {
        if (!popped && !_sending) _submit(skip: true);
      },
      child: Dialog(
        insetPadding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
        backgroundColor: Wb.surface,
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(20)),
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 480),
          child: Padding(
            padding: const EdgeInsets.fromLTRB(16, 18, 16, 8),
            child: LayoutBuilder(
              builder: (_, bounds) {
                if (bounds.maxHeight < 230) {
                  return SingleChildScrollView(
                    child: Column(
                      mainAxisSize: MainAxisSize.min,
                      children: [header, form, footer],
                    ),
                  );
                }
                return Column(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    header,
                    Flexible(child: SingleChildScrollView(child: form)),
                    footer,
                  ],
                );
              },
            ),
          ),
        ),
      ),
    );
  }
}
