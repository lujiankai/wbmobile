/// Model-supplied text is kept separate from app labels. A translation of the
/// UI must never change the keys or values used by the engine.
class QuestionOption {
  const QuestionOption(this.label, this.value, this.description);
  final String label;
  final String value;
  final String description;

  static QuestionOption? parse(Object? raw) {
    final data = raw is Map ? raw : const {};
    final value = raw is Map ? raw['value'] ?? raw['label'] ?? raw['id'] : raw;
    final label = (data['label'] ?? value ?? '').toString().trim();
    if (value == null || label.isEmpty || value.toString().trim().isEmpty) {
      return null;
    }
    final description = (data['description'] ?? '').toString().trim();
    return QuestionOption(
      label,
      value.toString(),
      description == label ? '' : description,
    );
  }
}

class AskQuestion {
  const AskQuestion({
    required this.id,
    required this.text,
    required this.header,
    required this.options,
    required this.multiple,
  });

  final String id;
  final String text;
  final String header;
  final List<QuestionOption> options;
  final bool multiple;

  /// App 渲染的独立计划卡：模型必须用固定 header 提交计划，选项标签不参与决定。
  bool get isPlan => header.trim() == 'WB_PLAN';

  static List<AskQuestion> parse(Object? raw) {
    if (raw is! List) return const [];
    final result = <AskQuestion>[];
    // The engine registers aliases in order. A later id can shadow an
    // earlier alias, including an automatically generated q_<index>.
    final owner = <String, int>{};
    for (var i = 0; i < raw.length; i++) {
      final item = raw[i];
      if (item is! Map) continue;
      if (item['id'] is String) owner[item['id']] = i;
      owner['q_$i'] = i;
    }
    for (var i = 0; i < raw.length; i++) {
      final item = raw[i];
      if (item is! Map) continue;
      final sourceId = item['id'];
      final fallback = 'q_$i';
      final id =
          sourceId is String &&
              sourceId.trim().isNotEmpty &&
              owner[sourceId] == i
          ? sourceId
          : owner[fallback] == i
          ? fallback
          : (item['question'] ?? fallback).toString();
      final options = item['options'] ?? item['answers'];
      final text = (item['question'] ?? '').toString().trim();
      result.add(
        AskQuestion(
          id: id,
          text: text.isEmpty ? (item['header'] ?? '').toString().trim() : text,
          header: (item['header'] ?? '').toString().trim(),
          options: options is List
              ? options
                    .map(QuestionOption.parse)
                    .whereType<QuestionOption>()
                    .toList()
              : const [],
          multiple: item['multiSelect'] == true,
        ),
      );
    }
    return result;
  }
}

/// Form data belongs only to this request. No shared chat draft or storage.
class QuestionAnswer {
  QuestionAnswer(this.question);

  final AskQuestion question;
  final selected = <int>{};
  String _text = '';

  void type(String text) {
    _text = text.trim();
    if (!question.multiple && _text.isNotEmpty) selected.clear();
  }

  void choose(int index) {
    if (question.multiple) {
      if (!selected.remove(index)) selected.add(index);
    } else {
      selected
        ..clear()
        ..add(index);
      _text = '';
    }
  }

  bool get answered => selected.isNotEmpty || _text.isNotEmpty;

  Object? get value {
    if (!answered) return null;
    if (!question.multiple) {
      return _text.isNotEmpty ? _text : question.options[selected.single].value;
    }
    return <String>{
      for (var i = 0; i < question.options.length; i++)
        if (selected.contains(i)) question.options[i].value,
      if (_text.isNotEmpty) _text,
    }.toList();
  }
}
