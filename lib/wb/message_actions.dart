import 'package:flutter/gestures.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'language.dart';
import 'theme.dart';

const _channel = MethodChannel('wb/bridge');

Future<void> messageAction(
  BuildContext context,
  String operation,
  String text,
) async {
  try {
    if (operation == 'copy') {
      await Clipboard.setData(ClipboardData(text: text));
      if (context.mounted) {
        ScaffoldMessenger.of(context)
          ..hideCurrentSnackBar()
          ..showSnackBar(
            SnackBar(
              content: Text(tr.copiedItem('')),
              duration: const Duration(seconds: 1),
            ),
          );
      }
    } else {
      await _channel.invokeMethod<bool>(operation, {'text': text});
    }
  } on PlatformException {
    if (context.mounted) {
      ScaffoldMessenger.of(
        context,
      ).showSnackBar(SnackBar(content: Text(tr.uiFailed)));
    }
  }
}

Uri? chatLink(String raw) {
  if (raw.length > 4096 || RegExp(r'[\s\\\x00-\x1f\x7f]').hasMatch(raw)) {
    return null;
  }
  final link = Uri.tryParse(raw);
  if (link == null ||
      (link.scheme != 'https' && link.scheme != 'http') ||
      link.host.isEmpty ||
      link.userInfo.isNotEmpty ||
      link.authority.contains('@')) {
    return null;
  }
  return link;
}

Future<void> confirmLink(BuildContext context, Uri url) async {
  final action = await showDialog<String>(
    context: context,
    builder: (ctx) => AlertDialog(
      title: Text(tr.visitWebsite),
      scrollable: true,
      content: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(
            url.host,
            style: const TextStyle(fontWeight: FontWeight.bold),
            textDirection: TextDirection.ltr,
          ),
          const SizedBox(height: 8),
          SelectableText(url.toString(), textDirection: TextDirection.ltr),
        ],
      ),
      actions: [
        TextButton(onPressed: () => Navigator.pop(ctx), child: Text(tr.cancel)),
        TextButton(
          onPressed: () => Navigator.pop(ctx, 'copy'),
          child: Text(tr.copyAddress),
        ),
        FilledButton(
          onPressed: () => Navigator.pop(ctx, 'openChatLink'),
          child: Text(tr.open),
        ),
      ],
    ),
  );
  if (context.mounted && action != null) {
    await messageAction(context, action, url.toString());
  }
}

class ChatLinkSpan extends TextSpan {
  const ChatLinkSpan(this.url, {required super.text, required super.style});
  final Uri url;
}

/// Expose the same actions for a selected paragraph, link or code block.
class MessageSelection extends InheritedWidget {
  const MessageSelection({
    super.key,
    required this.remember,
    required this.menu,
    required super.child,
  });
  final ValueChanged<String> remember;
  final VoidCallback menu;
  @override
  bool updateShouldNotify(MessageSelection oldWidget) =>
      oldWidget.menu != menu || oldWidget.remember != remember;

  static Widget toolbar(BuildContext ctx, EditableTextState state) {
    final actions = ctx.getInheritedWidgetOfExactType<MessageSelection>();
    if (actions == null) {
      return AdaptiveTextSelectionToolbar.editableText(
        editableTextState: state,
      );
    }
    return selectionToolbar(ctx, state, actions.remember, actions.menu);
  }
}

Widget chatRich(TextSpan span, {required TextStyle style}) {
  if (span.children?.any((s) => s is ChatLinkSpan) != true) {
    return SelectableText.rich(
      span,
      style: style,
      contextMenuBuilder: MessageSelection.toolbar,
    );
  }
  return _LinkedText(span, style);
}

// Only the mounted paragraph owns recognizers, including during streaming updates.
class _LinkedText extends StatefulWidget {
  const _LinkedText(this.span, this.style);
  final TextSpan span;
  final TextStyle style;
  @override
  State<_LinkedText> createState() => _LinkedTextState();
}

class _LinkedTextState extends State<_LinkedText> {
  String _selected = '';
  final _taps = <Uri, TapGestureRecognizer>{};
  @override
  void dispose() {
    for (final tap in _taps.values) {
      tap.dispose();
    }
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final spans = widget.span.children!;
    final links = spans.whereType<ChatLinkSpan>().map((s) => s.url).toSet();
    for (final url in _taps.keys.toSet().difference(links)) {
      _taps.remove(url)?.dispose();
    }
    final actions = context
        .dependOnInheritedWidgetOfExactType<MessageSelection>();
    return SelectionArea(
      onSelectionChanged: (value) => _selected = value?.plainText ?? '',
      contextMenuBuilder: (ctx, state) {
        final text = _selected;
        return AdaptiveTextSelectionToolbar.buttonItems(
          anchors: state.contextMenuAnchors,
          buttonItems: [
            if (actions != null && text.trim().isNotEmpty)
              ContextMenuButtonItem(
                label: tr.saveSelection,
                onPressed: () {
                  state.hideToolbar();
                  actions.remember(text);
                },
              ),
            if (actions != null)
              ContextMenuButtonItem(
                label: tr.msgMenu,
                onPressed: () {
                  state.hideToolbar();
                  actions.menu();
                },
              ),
            ...state.contextMenuButtonItems,
          ],
        );
      },
      child: Text.rich(
        TextSpan(
          children: [
            for (final span in spans)
              if (span is ChatLinkSpan)
                TextSpan(
                  text: span.text,
                  style: span.style,
                  mouseCursor: SystemMouseCursors.click,
                  recognizer: _taps.putIfAbsent(
                    span.url,
                    () =>
                        TapGestureRecognizer()
                          ..onTap = () => confirmLink(context, span.url),
                  ),
                )
              else
                span,
          ],
        ),
        style: widget.style,
      ),
    );
  }
}

Widget selectionToolbar(
  BuildContext context,
  EditableTextState state,
  ValueChanged<String> remember,
  VoidCallback menu,
) {
  final value = state.textEditingValue;
  final selected = value.selection.isValid
      ? value.selection.textInside(value.text)
      : '';
  return AdaptiveTextSelectionToolbar.buttonItems(
    anchors: state.contextMenuAnchors,
    buttonItems: [
      if (selected.trim().isNotEmpty)
        ContextMenuButtonItem(
          label: tr.saveSelection,
          onPressed: () {
            state.hideToolbar();
            remember(selected);
          },
        ),
      ContextMenuButtonItem(
        label: tr.msgMenu,
        onPressed: () {
          state.hideToolbar();
          menu();
        },
      ),
      ...state.contextMenuButtonItems,
    ],
  );
}

Future<String?> chooseMessageAction(
  BuildContext context, {
  required bool user,
}) {
  return showModalBottomSheet<String>(
    context: context,
    showDragHandle: true,
    backgroundColor: Wb.surface,
    isScrollControlled: true,
    builder: (ctx) => SafeArea(
      child: ConstrainedBox(
        constraints: BoxConstraints(
          maxHeight: MediaQuery.sizeOf(ctx).height * .72,
        ),
        child: ListView(
          shrinkWrap: true,
          children: [
            for (final item in [
              ('copy', Icons.copy_outlined, tr.copyAllText),
              ('select', Icons.text_fields, tr.selectMessage),
              ('edit', Icons.edit_outlined, tr.editAgain),
              ('remember', Icons.psychology_outlined, tr.saveMessage),
              ('shareMessage', Icons.share_outlined, tr.shareMessage),
              if (!user) ('source', Icons.code, tr.copySource),
            ])
              ListTile(
                leading: Icon(item.$2),
                title: Text(item.$3),
                onTap: () => Navigator.pop(ctx, item.$1),
              ),
          ],
        ),
      ),
    ),
  );
}
