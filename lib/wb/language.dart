import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../l10n/generated/app_localizations.dart';
import 'theme.dart';

/// Shared by the UI, status messages and background channel callbacks.
/// Only app-owned text uses this catalog. Never translate conversation content.
final languages = AppLanguages();
AppLocalizations get tr => languages.strings;

class AppLanguages extends ChangeNotifier {
  static const _bridge = MethodChannel('wb/bridge');
  static const key = 'ui.language';
  static const system = 'system';
  static const names = {'zh': '简体中文', 'en': 'English', 'ja': '日本語', 'ko': '한국어'};

  String choice = system;
  Locale locale = const Locale('zh');
  AppLocalizations strings = lookupAppLocalizations(const Locale('zh'));

  static Locale resolve(String? value, List<Locale> locales) {
    if (names.containsKey(value)) return Locale(value!);
    for (final candidate in locales) {
      if (names.containsKey(candidate.languageCode)) return Locale(candidate.languageCode);
    }
    return const Locale('en');
  }

  void apply(String? value, List<Locale> locales) {
    final next = names.containsKey(value) ? value! : system;
    final resolved = resolve(next, locales);
    if (next == choice && resolved == locale) return;
    choice = next;
    locale = resolved;
    strings = lookupAppLocalizations(resolved);
    notifyListeners();
  }

  Future<void> restore() async {
    String? saved;
    try {
      saved = await _bridge.invokeMethod<String>('kvGet', {'key': key});
    } on PlatformException {
      // If storage is unavailable the UI still opens in a supported language.
    } on MissingPluginException {
      // This can happen in a Flutter preview without an Android bridge.
    }
    apply(saved, WidgetsBinding.instance.platformDispatcher.locales);
  }

  Future<bool> select(String next) async {
    if (next == choice) return true;
    if (next != system && !names.containsKey(next)) return false;
    try {
      final saved = await _bridge.invokeMethod<bool>('kvSet', {'key': key, 'value': next});
      if (saved != true) return false;
      apply(next, WidgetsBinding.instance.platformDispatcher.locales);
      return true;
    } on PlatformException {
      return false;
    } on MissingPluginException {
      return false;
    }
  }
}

Future<void> showLanguagePicker(BuildContext context) async {
  final selection = await showModalBottomSheet<String>(
    context: context,
    isScrollControlled: true,
    backgroundColor: Wb.c0,
    showDragHandle: true,
    builder: (ctx) => SafeArea(
      child: ConstrainedBox(
        constraints: BoxConstraints(maxHeight: MediaQuery.sizeOf(ctx).height * .8),
        child: ListView(
          shrinkWrap: true,
          padding: const EdgeInsets.fromLTRB(8, 0, 8, 16),
          children: [
            ListTile(
              leading: Icon(Icons.translate, color: Wb.accent),
              title: Text(
                tr.language,
                style: TextStyle(color: Wb.text, fontWeight: FontWeight.w600),
              ),
              subtitle: Text(tr.languageScope, style: TextStyle(color: Wb.dim, fontSize: 12)),
            ),
            Divider(color: Wb.line, indent: 14, endIndent: 14),
            for (final option in {AppLanguages.system: tr.followSystem, ...AppLanguages.names}.entries)
              Semantics(
                selected: option.key == languages.choice,
                child: ListTile(
                  key: ValueKey('language-${option.key}'),
                  selected: option.key == languages.choice,
                  selectedColor: Wb.accent,
                  selectedTileColor: Wb.accent.withValues(alpha: .08),
                  shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(12)),
                  title: Text(option.value),
                  trailing: option.key == languages.choice ? const Icon(Icons.check) : null,
                  onTap: () => Navigator.of(ctx).pop(option.key),
                ),
              ),
          ],
        ),
      ),
    ),
  );
  if (selection == null) return;
  final saved = await languages.select(selection);
  if (!saved && context.mounted) {
    ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(tr.languageSaveFailed)));
  }
}
