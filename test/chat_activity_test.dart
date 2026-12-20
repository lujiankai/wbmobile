import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:wbmobile/wb/chat_activity.dart';
import 'package:wbmobile/wb/language.dart';
import 'package:wbmobile/wb/md.dart';
import 'package:wbmobile/wb/message_actions.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  test('only absolute web links without credentials are eligible', () {
    for (final bad in [
      'javascript:run()',
      'file:///file',
      'intent://item',
      'content://private',
      '//example.com',
      'https://user@example.org',
      'https://',
      'http://a\\evil',
      'https://a b',
    ]) {
      expect(chatLink(bad), isNull, reason: bad);
    }
    expect(chatLink('https://example.org/foo?query=2')?.host, 'example.org');
    expect(WbMd.looksLikeMd('[Guide](https://example.org)'), isTrue);
    final links = WbMd.inlineSpans(
      '[Guide](https://example.org/a_(b)) https://example.org/about。 `https://example.org/code`',
      const TextStyle(),
    ).whereType<ChatLinkSpan>().toList();
    expect(links.map((e) => e.url.toString()), [
      'https://example.org/a_(b)',
      'https://example.org/about',
    ]);
    expect(WbMd.plain('Use `app`'), 'Use app');
    expect(
      WbMd.plain('**See** [Guide](https://example.org)'),
      'See Guide (https://example.org)',
    );
    expect(WbMd.plain('```dart\n**literal**\n```'), '**literal**');
  });

  testWidgets('tap link, confirm destination, copy or open explicitly', (
    t,
  ) async {
    final ops = <MethodCall>[];
    final messenger = t.binding.defaultBinaryMessenger;
    const bridge = MethodChannel('wb/bridge');
    messenger.setMockMethodCallHandler(bridge, (call) async {
      ops.add(call);
      return true;
    });
    addTearDown(() => messenger.setMockMethodCallHandler(bridge, null));
    final copies = <String>[];
    messenger.setMockMethodCallHandler(SystemChannels.platform, (call) async {
      if (call.method == 'Clipboard.setData') {
        copies.add(call.arguments['text']);
      }
      return null;
    });
    addTearDown(
      () => messenger.setMockMethodCallHandler(SystemChannels.platform, null),
    );
    await t.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: Column(
            children: WbMd.blocks(
              '[Guide](https://example.org/guide)\n\n```sh\necho ok\n```',
            ),
          ),
        ),
      ),
    );
    final link = find.text('Guide', findRichText: true);
    await t.tap(link);
    await t.pumpAndSettle();
    expect(ops, isEmpty);
    expect(find.text('example.org'), findsOneWidget);
    await t.tap(find.text(tr.copyAddress));
    await t.pumpAndSettle();
    expect(copies.single, 'https://example.org/guide');
    await t.tap(link);
    await t.pumpAndSettle();
    await t.tap(find.text(tr.open));
    await t.pumpAndSettle();
    expect(ops.single.method, 'openChatLink');
    expect(ops.single.arguments['text'], 'https://example.org/guide');
    await t.tap(find.byTooltip(tr.copyCode));
    await t.pumpAndSettle();
    expect(copies.last, 'echo ok');
  });

  test(
    'receipt history deduplicates per chat, forgets deleted chat, tolerates invalid metadata',
    () {
      final index = ChatActivity();
      expect(index.add({'sid': 's', 'request': 'req', 't': 1, 'c': 2}), isTrue);
      expect(
        index.add({'sid': 's', 'request': 'req', 't': 1, 'c': 3.5}),
        isFalse,
      );
      expect(index.add({'sid': 'b', 'request': 'req', 't': 1, 'c': 2}), isTrue);
      index.touch('s');
      index.pins.add('s');
      final copy = ChatActivity()..restore(index.encode());
      expect(copy.total('s'), 3.5);
      expect(copy.total('b'), 2);
      copy.remove('s');
      expect(copy.pins, isEmpty);
      expect(copy.opened, isEmpty);
      expect(copy.total('s'), 0);
      copy.restore('bad-json');
      expect(copy.records, isEmpty);
    },
  );

  testWidgets('progress distinguishes elapsed time from idle time', (t) async {
    final now = DateTime.now();
    await t.pumpWidget(
      MaterialApp(
        home: TaskClock(
          started: now.subtract(const Duration(seconds: 83)),
          last: now.subtract(const Duration(seconds: 42)),
        ),
      ),
    );
    expect(find.textContaining(tr.timeWaiting('42')), findsOneWidget);
    await t.pumpWidget(
      MaterialApp(
        home: TaskClock(
          started: now.subtract(const Duration(seconds: 83)),
          last: now,
        ),
      ),
    );
    expect(find.text('1:23'), findsOneWidget);
  });
}
