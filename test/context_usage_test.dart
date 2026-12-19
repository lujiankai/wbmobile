import 'package:flutter_test/flutter_test.dart';
import 'package:wbmobile/wb/context_usage.dart';

void main() {
  test('只接受有效上下文快照，使用真实阈值并限制百分比', () {
    int? percent(Object? used, Object? size) =>
        contextPercent({'used': used, 'size': size});
    expect(percent(null, 100), isNull);
    expect(percent(2, null), isNull);
    expect(percent(-1, 100), isNull);
    expect(percent(0, 0), isNull);
    expect(percent(0, 100), 0);
    expect(percent(699, 1000), 69);
    expect(percent(700, 1000), 70);
    expect(percent(899, 1000), 89);
    expect(percent(900, 1000), 90);
    expect(percent(110, 100), 100);
  });

  test('收起轻提示不会屏蔽更高等级，降回安全范围后恢复提醒', () {
    final first = ContextUsage()..report(70);
    final second = ContextUsage()..report(70);
    first.dismiss();
    first.report(89);
    expect(first.visible, isFalse);
    expect(second.visible, isTrue);
    first.report(90);
    expect(first.visible, isTrue);
    first.dismiss();
    first.report(98);
    expect(first.visible, isFalse);
    first.report(68);
    first.report(70);
    expect(first.visible, isTrue);
  });

  test('只认完整的内部摘要，不将普通回复中的示例当成压缩结果', () {
    final tracker = CompactTracker();
    expect(tracker.consume({}, '<summary>普通内容</summary>'), isFalse);
    expect(tracker.consume({}, '<cb_summary> </cb_summary>'), isTrue);
    expect(tracker.succeeded, isFalse);
    expect(tracker.consume({'messageId': 'a'}, '<cb_summary>部分'), isTrue);
    expect(tracker.consume({'messageId': 'b'}, '另一条正常回复'), isFalse);
    expect(tracker.succeeded, isFalse);
    tracker.consume({'messageId': 'a'}, '摘要</cb_summary>');
    expect(tracker.succeeded, isTrue);
    tracker.onInfo({'codebuddy.ai/compact-limit-reached': true});
    expect(tracker.succeeded, isFalse);
  });
}
