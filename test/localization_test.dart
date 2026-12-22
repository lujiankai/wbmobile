import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:wbmobile/l10n/generated/app_localizations.dart';
import 'package:wbmobile/wb/language.dart';
import 'package:wbmobile/wb/native_messages.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  tearDown(() => languages.apply(AppLanguages.system, const [Locale('zh')]));

  test('app and native catalogs have matching keys and placeholders in all four languages', () {
    final expected = AppLanguages.names.keys.toSet();
    expect(AppLocalizations.supportedLocales.map((l) => l.languageCode).toSet(), expected);
    Map<String, List<String>>? base;
    Map<String, List<String>>? baseNative;
    List<String> parameters(String text, RegExp regex) =>
        (regex.allMatches(text).map((m) => m[0]!).toList()..sort());
    for (final code in expected) {
      final data = jsonDecode(File('lib/l10n/app_$code.arb').readAsStringSync()) as Map;
      expect(data['@@locale'], code);
      final values = <String, List<String>>{};
      for (final key in data.keys.cast<String>().where((key) => !key.startsWith('@'))) {
        final value = data[key] as String;
        expect(value, isNotEmpty, reason: '$key in $code');
        values[key] = parameters(value, RegExp(r'\{p\d+\}'));
      }
      base ??= values;
      expect(values, equals(base), reason: code);

      final suffix = code == 'en' ? '' : '-$code';
      final xml = File('android/app/src/main/res/values$suffix/strings.xml').readAsStringSync();
      final nativeValues = <String, List<String>>{};
      for (final match in RegExp(r'<string name="([^"]+)">([^<]*)</string>').allMatches(xml)) {
        final key = match[1]!;
        expect(match[2], isNotEmpty, reason: '$key in $code');
        expect(nativeValues, isNot(contains(key)));
        nativeValues[key] = parameters(match[2]!, RegExp(r'%\d+\$[sd]'));
      }
      expect(
        nativeValues.keys,
        containsAll(['stop_turn', 'stage_question', 'stage_permission', 'pair_code']),
      );
      baseNative ??= nativeValues;
      expect(nativeValues, equals(baseNative), reason: 'Android $code');
    }
  });

  test('uses supported locales in order with English fallback and Simplified Chinese for zh', () {
    expect(AppLanguages.resolve('unknown', const [Locale('fr'), Locale('ko', 'KR')]), const Locale('ko'));
    expect(AppLanguages.resolve('system', const [Locale('zh', 'TW')]), const Locale('zh'));
    expect(AppLanguages.resolve('ja', const [Locale('en')]), const Locale('ja'));
    expect(AppLanguages.resolve(null, const []), const Locale('en'));
    expect(AppLanguages.resolve(null, const [Locale('es')]), const Locale('en'));
  });

  testWidgets('saved language survives a cold start, a failed save keeps the previous locale', (
    tester,
  ) async {
    final messenger = tester.binding.defaultBinaryMessenger;
    const channel = MethodChannel('wb/bridge');
    String? saved;
    var fail = false;
    messenger.setMockMethodCallHandler(channel, (call) async {
      expect(call.arguments['key'], AppLanguages.key);
      if (call.method == 'kvGet') return saved;
      expect(call.method, 'kvSet');
      if (fail) throw PlatformException(code: 'SAVE_FAILED');
      saved = call.arguments['value'] as String;
      return true;
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
    tester.platformDispatcher.localesTestValue = const [Locale('ko')];
    addTearDown(tester.platformDispatcher.clearLocalesTestValue);
    final first = AppLanguages();
    await first.restore();
    expect(first.locale, const Locale('ko'));
    expect(await first.select('ja'), isTrue);
    final reopened = AppLanguages();
    await reopened.restore();
    expect(reopened.choice, 'ja');
    expect(reopened.locale, const Locale('ja'));
    fail = true;
    expect(await reopened.select('en'), isFalse);
    expect(await reopened.select('xx'), isFalse);
    expect(reopened.locale, const Locale('ja'));
    expect(saved, 'ja');
    fail = false;
    expect(await reopened.select(AppLanguages.system), isTrue);
    expect(reopened.locale, const Locale('ko'));
    first.dispose();
    reopened.dispose();
  });

  test('only fixed statuses are localized and matching words keep their original spelling', () {
    for (final code in const ['en', 'ja', 'ko']) {
      languages.apply(code, const []);
      expect(memoryReason('关键词：ARM64、编译'), tr.reasonTerms('ARM64${tr.listSeparator}编译'));
      expect(memoryReason('标签命中'), tr.reasonTag);
      expect(memoryReason('重复偏好（第 4 次出现）'), tr.reasonSeen('4'));
      expect(nativeMessage('这条事实键已被另一条记忆占用'), tr.duplicateFact);
      expect(nativeMessage('请求失败（HTTP 503），请重新连接后重试'), tr.failureHttp('503'));
      expect(nativeMessage('用户原文 · ABC 123'), '用户原文 · ABC 123');
      expect(nativeMessage('记忆范围不符'), tr.memoryScopeMismatch);
      expect(nativeMessage('缺少账号、经验或结果'), tr.missingVerifyInput);
      expect(nativeMessage('未知操作：dumpAll'), tr.unknownMemoryAction('dumpAll'));
      expect(memoryReason('Some project note'), 'Some project note');
    }
  });
}
