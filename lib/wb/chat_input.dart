import 'dart:convert';

import 'sheets.dart' show AttachChip;

/// 草稿只保存在本次运行的内存中，文件只保存上传后的引用。
class ChatDraft {
  ChatDraft(this.text, Iterable<AttachChip> files, {
    this.skipMemory = false,
    Map<String, int> repeat = const {},
    Iterable<String> excludedMemories = const [],
    this.experienceId = '',
  }) : repeat = Map.unmodifiable(repeat),
       excludedMemories = Set.unmodifiable(excludedMemories),
       files = List.unmodifiable(files);

  final String text;
  final bool skipMemory;
  final Map<String, int> repeat;
  final Set<String> excludedMemories;
  final String experienceId;
  final List<AttachChip> files;
  bool get isEmpty => text.isEmpty && files.isEmpty;

  // 与 GatewayRequest.BODY_LIMIT 一致。预留 JSON-RPC 包装、会话号和用户标签。
  static const _budget = 4 * 1024 * 1024 - 4096;

  static String mime(String name) {
    switch (name.toLowerCase().split('.').last) {
      case 'png':
        return 'image/png';
      case 'jpg':
      case 'jpeg':
        return 'image/jpeg';
      case 'webp':
        return 'image/webp';
      case 'gif':
        return 'image/gif';
      default:
        return 'application/octet-stream';
    }
  }

  String parts() {
    if (files.isEmpty) return '';
    return jsonEncode([
      for (final a in files)
        if (a.isImage && a.bytes != null)
          {
            'type': 'image',
            'data': base64Encode(a.bytes!),
            'mimeType': mime(a.name),
            '_meta': {'filename': a.name},
          }
        else
          {
            'type': 'resource_link',
            'uri': 'file://${a.path}',
            'name': a.name,
            '_meta': {'path': a.path},
          },
    ]);
  }

  // Android 的 JSONObject 还可能转义 /，尤其是图片里的 Base64 斜线。
  static int _wireSize(String json) =>
      utf8.encode(json).length + '/'.allMatches(json).length;

  int remaining(String encodedParts) =>
      _budget - _wireSize(jsonEncode(text.trim())) - _wireSize(encodedParts);

  bool canInline(AttachChip next) {
    final memory = next.bytes;
    if (memory == null || ((memory.length + 2) ~/ 3) * 4 > _budget) {
      return false;
    }
    final draft = ChatDraft(text, [...files, next]);
    return draft.remaining(draft.parts()) >= 0;
  }
}
