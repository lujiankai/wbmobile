import 'package:flutter_test/flutter_test.dart';

import 'package:wbmobile/wb/memory.dart';

MemSelection _sel({
  int inputVersion = 0,
  String sessionId = 's1',
  String ownerId = 'u1',
  String projectId = '',
  List<MemPick>? items,
  int totalTokens = 60,
  String block = '<system-reminder data-role="memory">x</system-reminder>',
}) {
  return MemSelection(
    inputVersion: inputVersion,
    sessionId: sessionId,
    ownerId: ownerId,
    projectId: projectId,
    items: items ??
        [
          MemPick(
            id: 'm1',
            revision: 1,
            type: 'pref',
            scope: 'user',
            projectId: '',
            factKey: 'build.target_abi',
            summary: '以后打包只要 ARM64',
            tokens: 20,
            score: 4.5,
            reasons: const ['关键词：打包'],
          ),
        ],
    totalTokens: totalTokens,
    block: block,
    remaining: 940,
    gen: 0,
  );
}

void main() {
  test('MemPick.fromJson 解析原生返回的条目', () {
    final p = MemPick.fromJson({
      'id': 'm_1',
      'revision': 3,
      'type': 'pref',
      'scope': 'user',
      'projectId': '',
      'factKey': 'build.target_abi',
      'summary': '打包只要 ARM64',
      'tokens': 18,
      'score': 6.5,
      'reasons': ['关键词：打包', '已置顶'],
    });
    expect(p.id, 'm_1');
    expect(p.revision, 3);
    expect(p.summary, '打包只要 ARM64');
    expect(p.tokens, 18);
    expect(p.reasons, ['关键词：打包', '已置顶']);
  });

  test('MemSelection.fromJson 绑定输入版本/会话/账号/项目', () {
    final s = MemSelection.fromJson(
      {
        'items': [
          {'id': 'm1', 'revision': 2, 'type': 'pref', 'summary': 'x', 'tokens': 10, 'reasons': []}
        ],
        'totalTokens': 70,
        'block': '<system-reminder data-role="memory">x</system-reminder>',
        'remaining': 930,
        'gen': 0,
      },
      inputVersion: 7,
      sessionId: 's1',
      ownerId: 'u1',
      projectId: 'p1',
    );
    expect(s.items.length, 1);
    expect(s.totalTokens, 70);
    expect(s.stillValid(inputVersion: 7, sessionId: 's1', ownerId: 'u1', projectId: 'p1'), isTrue);
    expect(s.stillValid(inputVersion: 8, sessionId: 's1', ownerId: 'u1', projectId: 'p1'), isFalse);
    expect(s.stillValid(inputVersion: 7, sessionId: 's2', ownerId: 'u1', projectId: 'p1'), isFalse);
    expect(s.stillValid(inputVersion: 7, sessionId: 's1', ownerId: 'u2', projectId: 'p1'), isFalse);
    expect(s.stillValid(inputVersion: 7, sessionId: 's1', ownerId: 'u1', projectId: 'p2'), isFalse);
  });

  test('迟到结果（输入已变）会被 accept 丢弃', () {
    final d = MemDraft()
      ..sessionId = 's1'
      ..ownerId = 'u1';
    d.inputChanged(); // version 1
    final stale = _sel(inputVersion: 0, sessionId: 's1', ownerId: 'u1');
    expect(d.accept(stale), isFalse);
    expect(d.selection, isNull);

    final fresh = _sel(inputVersion: 1, sessionId: 's1', ownerId: 'u1');
    expect(d.accept(fresh), isTrue);
    expect(d.selection, isNotNull);
  });

  test('切会话 / 切账号 / 切项目后，旧预览一律作废', () {
    final d = MemDraft()
      ..sessionId = 's1'
      ..ownerId = 'u1';
    final s = _sel(inputVersion: d.inputVersion, sessionId: 's1', ownerId: 'u1');
    expect(d.accept(s), isTrue);

    d.reset(sessionId: 's2', ownerId: 'u1');
    expect(d.selection, isNull);
    expect(d.accept(s), isFalse, reason: '旧会话的预览不能再用');

    d.sessionId = 's1';
    d.reset(sessionId: 's1', ownerId: 'u2');
    expect(d.accept(s), isFalse, reason: '换账号后旧 owner 的预览作废');

    final d2 = MemDraft()
      ..sessionId = 's1'
      ..ownerId = 'u1'
      ..projectId = 'p1';
    expect(d2.accept(_sel(inputVersion: d2.inputVersion, sessionId: 's1', ownerId: 'u1', projectId: 'p1')), isTrue);
    d2.projectChanged('p2');
    expect(d2.selection, isNull);
    expect(d2.accept(_sel(inputVersion: d2.inputVersion, sessionId: 's1', ownerId: 'u1', projectId: 'p1')), isFalse);
  });

  test('移除单条后不会再被悄悄加回来；excluded 跨输入变化保留', () {
    final d = MemDraft()
      ..sessionId = 's1'
      ..ownerId = 'u1';
    final s = _sel(
      inputVersion: d.inputVersion,
      sessionId: 's1',
      ownerId: 'u1',
      items: [
        MemPick(id: 'a', revision: 1, type: 'pref', scope: 'user', projectId: '', factKey: '', summary: 'A', tokens: 10, score: 4, reasons: const []),
        MemPick(id: 'b', revision: 1, type: 'pref', scope: 'user', projectId: '', factKey: '', summary: 'B', tokens: 10, score: 3, reasons: const []),
      ],
    );
    expect(d.accept(s), isTrue);
    d.removeItem('a');
    expect(d.excluded.contains('a'), isTrue);
    expect(d.selection!.items.map((e) => e.id).toList(), ['b']);
    expect(d.selection!.block, isEmpty);
    expect(d.selection!.totalTokens, 0, reason: '单条费用之和不含整个注入块的说明');
    expect(d.accept(s), isFalse, reason: '迟到的估算不能覆盖刚修改的预览');
    final refreshed = _sel(inputVersion: d.inputVersion, items: [s.items.last], totalTokens: 48);
    expect(d.accept(refreshed), isTrue);
    expect(d.selection!.totalTokens, 48);

    d.inputChanged(); // 用户继续打字
    expect(d.selection, isNull);
    expect(d.excluded.contains('a'), isTrue, reason: 'excluded 必须留着，刷新时带上');
    expect(d.accept(s), isFalse, reason: '旧版本的预览作废');
    d.inputChanged(); // 模拟用户想把 a 加回来也不行：只能刷新后由原生按 excluded 重新选
    expect(d.excluded.contains('a'), isTrue);
  });

  test('本次不用：清掉预览且 blocked；恢复后允许再预览', () {
    final d = MemDraft()
      ..sessionId = 's1'
      ..ownerId = 'u1';
    expect(d.accept(_sel(inputVersion: d.inputVersion, sessionId: 's1', ownerId: 'u1')), isTrue);
    d.skipThisTurn();
    expect(d.skipTurn, isTrue);
    expect(d.selection, isNull);
    d.allowThisTurn();
    expect(d.skipTurn, isFalse);
  });

  test('否定指令判定：间隔词也能识别，日常词不误判', () {
    for (final t in const [
      '不要把刚才说的记下来', '别把我说的记住', '我不希望你记住这件事',
      '千万别把我刚才说的记下来', '这段对话不要保存到记忆里', '下次别用记忆回答我',
      '这次不要使用智能记忆，打包应用', '禁止将对话写入记忆', '别再查询我的记忆了',
      "Please don't remember this", 'Skip memory', '이 내용은 기억하지 마세요',
    ]) {
      expect(privateMemoryTurn(t), isTrue, reason: t);
    }
    for (final t in const [
      '请记住：每次只编译 ARM64', '特别记录一下这个实验的结果', '别人记住的方法挺好的',
      '别的功能要记住', '识别一下界面', '不要用旧版本', '我不得不记住这个密码',
      'Remember: Use Dark Mode', '',
    ]) {
      expect(privateMemoryTurn(t), isFalse, reason: t);
    }
  });

  test('reset 清空 excluded / skipTurn', () {
    final d = MemDraft()
      ..sessionId = 's1'
      ..ownerId = 'u1';
    d.excluded.add('x');
    d.skipTurn = true;
    d.reset(sessionId: 's2', ownerId: 'u1');
    expect(d.excluded, isEmpty);
    expect(d.skipTurn, isFalse);
  });
}
