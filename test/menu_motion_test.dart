import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:wbmobile/wb/language.dart';
import 'package:wbmobile/wb/press_scale.dart';
import 'package:wbmobile/wb/workbuddy_drawer.dart';

void main() {
  testWidgets('tap fires on release, drag cancels, scale always recovers', (tester) async {
    var taps = 0;
    await tester.pumpWidget(
      MaterialApp(
        home: Material(
          child: Center(
            child: PressScale(
              child: TextButton(onPressed: () => taps++, child: const Text('Press')),
            ),
          ),
        ),
      ),
    );
    final target = find.byType(PressScale);
    double scale() => tester
        .widget<ScaleTransition>(
          find.descendant(of: target, matching: find.byType(ScaleTransition)).first,
        )
        .scale
        .value;
    final gesture = await tester.startGesture(tester.getCenter(target));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 90));
    expect(scale(), lessThan(1));
    await gesture.moveBy(const Offset(0, 100));
    await tester.pumpAndSettle();
    expect(scale(), 1);
    await gesture.up();
    expect(taps, 0);
    await tester.tap(target);
    expect(taps, 1);
    await tester.pumpAndSettle();
    expect(scale(), 1);
  });

  testWidgets('reduced motion, narrow screens and large text keep drawer actions reachable', (
    tester,
  ) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(320, 540);
    addTearDown(tester.view.reset);
    addTearDown(() => languages.apply(AppLanguages.system, const [Locale('zh')]));
    for (final code in AppLanguages.names.keys) {
      languages.apply(code, const []);
      final scaffold = GlobalKey<ScaffoldState>();
      final actions = <MenuAction>[];
      await tester.pumpWidget(
        MaterialApp(
          home: MediaQuery(
            data: const MediaQueryData(
              size: Size(320, 540),
              disableAnimations: true,
              textScaler: TextScaler.linear(1.7),
            ),
            child: Scaffold(
              key: scaffold,
              drawer: WorkBuddyDrawer(canSignOut: false, onSelect: actions.add),
            ),
          ),
        ),
      );
      scaffold.currentState!.openDrawer();
      await tester.pumpAndSettle();
      expect(find.text(tr.signOut), findsNothing);
      final devices = find.text(tr.drawerDevices);
      await tester.ensureVisible(devices);
      await tester.pumpAndSettle();
      await tester.tap(devices);
      await tester.pump();
      await tester.pump();
      expect(find.text(tr.connectors).hitTestable(), findsOneWidget, reason: code);
      await tester.tap(find.text(tr.connectors));
      await tester.pumpAndSettle();
      expect(actions, [MenuAction.connectors]);
      expect(scaffold.currentState!.isDrawerOpen, isFalse);
    }
  });
}
