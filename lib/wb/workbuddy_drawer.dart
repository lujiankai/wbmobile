import 'dart:math' as math;

import 'package:flutter/material.dart';

import 'language.dart';
import 'press_scale.dart';
import 'theme.dart';

enum MenuAction {
  newChat,
  chats,
  skills,
  memory,
  commands,
  compact,
  chatLog,
  wirelessDebug,
  virtualDisplay,
  connectors,
  systemPrompt,
  runtime,
  reconnect,
  usage,
  appearance,
  language,
  signOut,
}

enum _Group { chat, devices, engine }

class WorkBuddyDrawer extends StatefulWidget {
  const WorkBuddyDrawer({super.key, required this.onSelect, required this.canSignOut});

  final ValueChanged<MenuAction> onSelect;
  final bool canSignOut;

  @override
  State<WorkBuddyDrawer> createState() => _WorkBuddyDrawerState();
}

class _WorkBuddyDrawerState extends State<WorkBuddyDrawer> {
  _Group? _expanded;

  void _select(MenuAction action) {
    final scaffold = Scaffold.of(context);
    if (!scaffold.isDrawerOpen) return;
    scaffold.closeDrawer();
    widget.onSelect(action);
  }

  @override
  Widget build(BuildContext context) {
    return Drawer(
      width: (MediaQuery.sizeOf(context).width * .87).clamp(0, 344),
      backgroundColor: Wb.c0,
      child: SafeArea(
        child: LayoutBuilder(
          builder: (context, size) {
            return SingleChildScrollView(
              padding: const EdgeInsets.symmetric(horizontal: 14),
              child: ConstrainedBox(
                constraints: BoxConstraints(minHeight: size.maxHeight),
                child: Column(
                  mainAxisAlignment: MainAxisAlignment.spaceBetween,
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    _menu(),
                    if (widget.canSignOut)
                      Padding(
                        padding: const EdgeInsets.only(top: 10, bottom: 8),
                        child: _link(MenuAction.signOut, Icons.logout_rounded, tr.signOut),
                      ),
                  ],
                ),
              ),
            );
          },
        ),
      ),
    );
  }

  Widget _menu() {
    final divider = Divider(height: 21, indent: 10, endIndent: 10, color: Wb.line);
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        _header(),
        Padding(
          padding: const EdgeInsets.symmetric(horizontal: 4),
          child: PressScale(
            scale: .97,
            child: FilledButton.icon(
              style: FilledButton.styleFrom(
                minimumSize: const Size(0, 50),
                shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(16)),
              ),
              onPressed: () => _select(MenuAction.newChat),
              icon: const Icon(Icons.add_rounded, size: 22),
              label: Text(tr.newChat, style: const TextStyle(fontWeight: FontWeight.w600)),
            ),
          ),
        ),
        const SizedBox(height: 14),
        Row(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            _shortcut(MenuAction.chats, tr.chats, Icons.forum_outlined, Wb.accent),
            _shortcut(
              MenuAction.skills,
              tr.skills,
              Icons.bolt_rounded,
              Wb.isDark ? const Color(0xffbda3ff) : const Color(0xff7952cb),
            ),
            _shortcut(
              MenuAction.memory,
              tr.memory,
              Icons.layers_outlined,
              Wb.isDark ? const Color(0xff50d9bb) : const Color(0xff108673),
            ),
          ],
        ),
        divider,
        _group(_Group.chat, Icons.chat_bubble_outline_rounded, tr.drawerChatTools, [
          _link(MenuAction.commands, Icons.terminal_rounded, tr.commands),
          _link(MenuAction.compact, Icons.compress_rounded, tr.compact),
          _link(MenuAction.chatLog, Icons.receipt_long_outlined, tr.chatLog),
          _link(MenuAction.systemPrompt, Icons.article_outlined, tr.systemPrompt),
        ]),
        _group(_Group.devices, Icons.devices_rounded, tr.drawerDevices, [
          _link(MenuAction.wirelessDebug, Icons.usb_rounded, tr.wirelessDebug),
          _link(MenuAction.virtualDisplay, Icons.smartphone_rounded, tr.virtualDisplay),
          _link(MenuAction.connectors, Icons.extension_outlined, tr.connectors),
        ]),
        _group(_Group.engine, Icons.memory_rounded, tr.engine, [
          _link(MenuAction.runtime, Icons.tune_rounded, tr.runtime),
          _link(MenuAction.reconnect, Icons.refresh_rounded, tr.reconnectEngine),
        ]),
        divider,
        _link(MenuAction.usage, Icons.donut_small_outlined, tr.usage),
        _link(
          MenuAction.appearance,
          Icons.palette_outlined,
          tr.appearance,
          trailing: Container(
            width: 14,
            height: 14,
            decoration: BoxDecoration(
              shape: BoxShape.circle,
              color: Wb.accent,
              boxShadow: [BoxShadow(color: Wb.accentSoft, spreadRadius: 3)],
            ),
          ),
        ),
        _link(
          MenuAction.language,
          Icons.translate_rounded,
          tr.language,
          key: const ValueKey('language-menu'),
          trailing: MediaQuery.textScalerOf(context).scale(12.5) > 18
              ? null
              : Text(
                  AppLanguages.names[languages.locale.languageCode]!,
                  style: TextStyle(fontSize: 12.5, color: Wb.dim),
                ),
        ),
      ],
    );
  }

  Widget _header() => Padding(
    padding: const EdgeInsets.fromLTRB(8, 10, 0, 10),
    child: Row(
      children: [
        Icon(Icons.auto_awesome_rounded, size: 23, color: Wb.accent),
        const SizedBox(width: 9),
        Expanded(
          child: FittedBox(
            fit: BoxFit.scaleDown,
            alignment: Alignment.centerLeft,
            child: Text(
              'WorkBuddy',
              style: TextStyle(
                color: Wb.text,
                fontSize: 19,
                fontWeight: FontWeight.bold,
                letterSpacing: -.45,
              ),
            ),
          ),
        ),
        PressScale(
          child: IconButton(
            tooltip: tr.close,
            icon: Icon(Icons.menu_open_rounded, color: Wb.dim, size: 22),
            onPressed: Scaffold.of(context).closeDrawer,
          ),
        ),
      ],
    ),
  );

  Widget _shortcut(MenuAction action, String label, IconData icon, Color tone) {
    return Expanded(
      child: PressScale(
        child: InkWell(
          onTap: () => _select(action),
          borderRadius: BorderRadius.circular(16),
          child: Padding(
            padding: const EdgeInsets.symmetric(vertical: 8, horizontal: 2),
            child: Column(
              children: [
                Container(
                  width: 44,
                  height: 44,
                  decoration: BoxDecoration(
                    color: tone.withValues(alpha: Wb.isDark ? .17 : .10),
                    borderRadius: BorderRadius.circular(15),
                  ),
                  child: Icon(icon, color: tone, size: 23),
                ),
                const SizedBox(height: 7),
                FittedBox(
                  fit: BoxFit.scaleDown,
                  child: Text(
                    label,
                    maxLines: 1,
                    textAlign: TextAlign.center,
                    style: TextStyle(
                      color: Wb.text,
                      fontSize: 13,
                      height: 1.35,
                      fontWeight: FontWeight.w500,
                    ),
                  ),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }

  Widget _link(MenuAction action, IconData icon, String text, {Key? key, Widget? trailing}) => _row(
    key: key,
    icon: icon,
    text: text,
    trailing: trailing,
    muted: action == MenuAction.signOut,
    onTap: () => _select(action),
  );

  Widget _row({
    Key? key,
    required IconData icon,
    required String text,
    required VoidCallback onTap,
    Widget? trailing,
    bool muted = false,
    bool? expanded,
  }) {
    final active = expanded == true;
    return Semantics(
      button: true,
      expanded: expanded,
      child: PressScale(
        scale: .975,
        child: InkWell(
          key: key,
          onTap: onTap,
          borderRadius: BorderRadius.circular(14),
          child: Container(
            constraints: const BoxConstraints(minHeight: 48),
            padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
            child: Row(
              children: [
                Icon(icon, color: active ? Wb.accent : Wb.dim, size: 21),
                const SizedBox(width: 14),
                Expanded(
                  child: Text(
                    text,
                    style: TextStyle(
                      fontSize: 14.5,
                      height: 1.4,
                      fontWeight: active ? FontWeight.w600 : FontWeight.w500,
                      color: muted ? Wb.dim : Wb.text,
                    ),
                  ),
                ),
                if (trailing != null) ...[const SizedBox(width: 6), trailing],
              ],
            ),
          ),
        ),
      ),
    );
  }

  Widget _group(_Group id, IconData icon, String title, List<Widget> links) {
    final open = id == _expanded;
    final motion = !MediaQuery.disableAnimationsOf(context);
    return Builder(
      builder: (section) => TweenAnimationBuilder<double>(
        tween: Tween(end: open ? 1.0 : 0.0),
        duration: motion ? const Duration(milliseconds: 245) : Duration.zero,
        curve: Curves.easeOutCubic,
        onEnd: () {
          // The last animation tick precedes layout. Measure the expanded group afterwards.
          WidgetsBinding.instance.addPostFrameCallback((_) {
            if (!section.mounted || _expanded != id) return;
            Scrollable.ensureVisible(
              section,
              alignmentPolicy: ScrollPositionAlignmentPolicy.keepVisibleAtEnd,
              duration: motion ? const Duration(milliseconds: 155) : Duration.zero,
              curve: Curves.easeOut,
            );
          });
        },
        child: Padding(
          padding: const EdgeInsets.only(left: 22, right: 4, bottom: 6),
          child: DecoratedBox(
            decoration: BoxDecoration(
              border: Border(left: BorderSide(width: 1.5, color: Wb.accentSoft)),
            ),
            child: Padding(
              padding: const EdgeInsets.only(left: 8),
              child: Column(children: links),
            ),
          ),
        ),
        builder: (context, value, child) => DecoratedBox(
          decoration: BoxDecoration(
            color: Color.lerp(Wb.c0, Wb.surface, value),
            borderRadius: BorderRadius.circular(16),
          ),
          child: Column(
            children: [
              _row(
                icon: icon,
                text: title,
                expanded: open,
                onTap: () => setState(() => _expanded = open ? null : id),
                trailing: Transform.rotate(
                  angle: value * math.pi,
                  child: Icon(Icons.expand_more_rounded, size: 22, color: open ? Wb.accent : Wb.dim),
                ),
              ),
              if (value > 0)
                ClipRect(
                  child: Align(
                    heightFactor: value,
                    alignment: Alignment.topCenter,
                    child: IgnorePointer(
                      ignoring: !open,
                      child: Opacity(
                        opacity: value,
                        child: Transform.translate(offset: Offset(0, -8 * (1 - value)), child: child),
                      ),
                    ),
                  ),
                ),
            ],
          ),
        ),
      ),
    );
  }
}
