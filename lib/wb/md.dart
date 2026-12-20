import 'package:flutter/material.dart';

import 'theme.dart';
import 'message_actions.dart';
import 'language.dart';

/// 轻量 Markdown 渲染器（不依赖第三方包）
///
/// 为什么自己写而不是用 flutter_markdown：
///   1) flutter_markdown 已被官方归档停维，后续无修复；
///   2) 流式场景每来一个 chunk 都要重建整棵 widget 树，官方实现偏重；
///   3) 我们只需要覆盖 AI 回答的常见语法，自己写能把「流式容错」做扎实
///      —— 这是第三方包最难处理的部分（半截 ``` 或半截 ** 会闪）。
///
/// 支持的语法：
///   围栏代码块 ```lang / ~~~ 、标题 #、引用 >、有序/无序列表、分割线、
///   行内代码 `x`、粗体 **x** / __x__、斜体 *x* / _x_、删除线 ~~x~~、链接 [t](u)
///   表格降级为等宽可横滚块（窄屏上比强行排版更好读）
///
/// 设计取舍：
///   - 代码块单独成 widget（可横滚 + 一键复制），其余文本用 SelectableText.rich
///     → 文本仍可长按选择复制，不牺牲可用性
///   - 思考过程不走这里（里面常有 XML / 半截代码，渲染反而更乱）
class WbMd {
  const WbMd._();

  /// 把 markdown 文本切成若干块 widget
  ///
  /// [streaming] 为 true 时做流式容错：未闭合的代码块按「代码块」渲染到底，
  /// 避免闭合符到达前内容先按普通段落闪一下。
  static List<Widget> blocks(
    String src, {
    bool streaming = false,
    double fontSize = 14,
    Color? textColor,
    bool failed = false,
  }) {
    final baseColor = failed ? Wb.err : (textColor ?? Wb.text);
    final base = TextStyle(color: baseColor, fontSize: fontSize, height: 1.62);
    final out = <Widget>[];

    final lines = src.replaceAll('\r\n', '\n').replaceAll('\r', '\n').split('\n');

    // 解析状态
    final para = StringBuffer(); // 累积普通段落
    final code = StringBuffer(); // 累积代码块
    String? codeLang;
    bool inCode = false;
    final quote = <String>[]; // 累积引用
    final table = <String>[]; // 累积表格行

    void flushPara() {
      final t = para.toString().trimRight();
      para.clear();
      if (t.trim().isEmpty) return;
      out.add(_paragraph(t, base, fontSize));
    }

    void flushQuote() {
      if (quote.isEmpty) return;
      final t = quote.join('\n');
      quote.clear();
      out.add(_quote(t, base, fontSize));
    }

    void flushTable() {
      if (table.isEmpty) return;
      final t = table.join('\n');
      table.clear();
      out.add(_codeBlock(t, null, fontSize, dim: true));
    }

    void flushAll() {
      flushPara();
      flushQuote();
      flushTable();
    }

    for (var i = 0; i < lines.length; i++) {
      final line = lines[i];
      final trimmed = line.trimRight();

      // ---------- 代码块内 ----------
      if (inCode) {
        final isFence = RegExp(r'^\s*(```|~~~)').hasMatch(line);
        if (isFence) {
          out.add(_codeBlock(code.toString().trimRight(), codeLang, fontSize));
          code.clear();
          codeLang = null;
          inCode = false;
        } else {
          if (code.isNotEmpty) code.write('\n');
          code.write(line);
        }
        continue;
      }

      // ---------- 代码块开始 ----------
      final fence = RegExp(r'^\s*(```|~~~)(.*)$').firstMatch(line);
      if (fence != null) {
        flushAll();
        inCode = true;
        codeLang = fence.group(2)!.trim();
        if (codeLang.isEmpty) codeLang = null;
        continue;
      }

      // ---------- 空行：段落分隔 ----------
      if (trimmed.trim().isEmpty) {
        flushPara();
        flushQuote();
        flushTable();
        continue;
      }

      // ---------- 表格（| a | b |）----------
      if (trimmed.trimLeft().startsWith('|') && trimmed.trimRight().endsWith('|')) {
        flushPara();
        flushQuote();
        // 分隔行 |---|---| 跳过
        final isSep = RegExp(r'^\s*\|[\s:|-]+\|\s*$').hasMatch(trimmed);
        if (!isSep) table.add(trimmed);
        continue;
      } else if (table.isNotEmpty) {
        flushTable();
      }

      // ---------- 分割线 ----------
      if (RegExp(r'^\s*([-*_])\s*(\1\s*){2,}$').hasMatch(trimmed)) {
        flushAll();
        out.add(Padding(
          padding: const EdgeInsets.symmetric(vertical: 8),
          child: Container(height: 1, color: Wb.line),
        ));
        continue;
      }

      // ---------- 标题 ----------
      final h = RegExp(r'^\s*(#{1,6})\s+(.*)$').firstMatch(line);
      if (h != null) {
        flushAll();
        final level = h.group(1)!.length;
        final size = switch (level) {
          1 => fontSize + 6,
          2 => fontSize + 4,
          3 => fontSize + 2,
          _ => fontSize + 1,
        };
        out.add(Padding(
          padding: EdgeInsets.only(top: level <= 2 ? 10 : 6, bottom: 4),
          child: chatRich(
            TextSpan(
              children: _inline(h.group(2)!.trim(),
                  base.copyWith(
                      fontSize: size,
                      fontWeight: FontWeight.w700,
                      height: 1.35)),
            ),
            style: base,
          ),
        ));
        continue;
      }

      // ---------- 引用 ----------
      final q = RegExp(r'^\s*>\s?(.*)$').firstMatch(line);
      if (q != null) {
        flushPara();
        quote.add(q.group(1)!);
        continue;
      } else if (quote.isNotEmpty) {
        flushQuote();
      }

      // ---------- 列表 ----------
      final li = RegExp(r'^(\s*)([-*+]|\d{1,3}[.)])\s+(.*)$').firstMatch(line);
      if (li != null) {
        flushPara();
        flushQuote();
        final indent = li.group(1)!.length;
        final marker = li.group(2)!;
        final body = li.group(3)!;
        final isOrdered = RegExp(r'^\d').hasMatch(marker);
        out.add(Padding(
          padding: EdgeInsets.only(left: 4.0 + indent * 8.0, bottom: 3),
          child: Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              SizedBox(
                width: isOrdered ? 22 : 14,
                child: Text(isOrdered ? marker : '•',
                    style: base.copyWith(color: Wb.dim, height: 1.62)),
              ),
              Expanded(
                child: chatRich(
                  TextSpan(children: _inline(body, base)),
                  style: base,
                ),
              ),
            ],
          ),
        ));
        continue;
      }

      // ---------- 普通段落行 ----------
      if (para.isNotEmpty) para.write('\n');
      para.write(trimmed);
    }

    // 收尾：流式时未闭合的代码块也要显示出来
    if (inCode) {
      out.add(_codeBlock(code.toString().trimRight(), codeLang, fontSize));
      code.clear();
    }
    flushAll();

    if (out.isEmpty) {
      return [
        SelectableText(src, style: base),
      ];
    }

    // 块之间留一点间距
    final spaced = <Widget>[];
    for (var i = 0; i < out.length; i++) {
      if (i > 0) spaced.add(const SizedBox(height: 6));
      spaced.add(out[i]);
    }
    return spaced;
  }

  // ------------------------------------------------------------------ 段落

  static Widget _paragraph(String text, TextStyle base, double fontSize) {
    return chatRich(
      TextSpan(children: _inline(text, base)),
      style: base,
    );
  }

  static Widget _quote(String text, TextStyle base, double fontSize) {
    return Container(
      margin: const EdgeInsets.symmetric(vertical: 2),
      padding: const EdgeInsets.only(left: 10, top: 2, bottom: 2),
      decoration: BoxDecoration(
        border: Border(left: BorderSide(color: Wb.accent.withValues(alpha: 0.5), width: 3)),
        color: Wb.accent.withValues(alpha: 0.06),
      ),
      child: chatRich(
        TextSpan(
            children: _inline(text, base.copyWith(color: Wb.dim, fontSize: fontSize - 0.5))),
        style: base,
      ),
    );
  }

  // ---------------------------------------------------------------- 代码块

  static Widget _codeBlock(String text, String? lang, double fontSize, {bool dim = false}) {
    final codeStyle = TextStyle(
      color: dim ? Wb.dim : Wb.text,
      fontSize: fontSize - 1.5,
      height: 1.45,
      fontFamily: 'monospace',
      fontFamilyFallback: const ['Roboto Mono', 'Droid Sans Mono', 'Courier New'],
    );
    return Container(
      width: double.infinity,
      margin: const EdgeInsets.symmetric(vertical: 2),
      decoration: BoxDecoration(
        color: Wb.c0,
        borderRadius: BorderRadius.circular(8),
        border: Border.all(color: Wb.line),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          if (!dim) Row(children: [
            const SizedBox(width: 10),
            Expanded(child: Text(lang ?? '', maxLines: 1, overflow: TextOverflow.ellipsis,
                style: TextStyle(color: Wb.dim, fontSize: fontSize - 3, fontFamily: 'monospace'))),
            Builder(builder: (ctx) => IconButton(
              tooltip: tr.copyCode,
              visualDensity: VisualDensity.compact,
              icon: const Icon(Icons.copy_rounded, size: 16),
              onPressed: text.isEmpty ? null : () => messageAction(ctx, 'copy', text),
            )),
          ]),
          Padding(
            padding: EdgeInsets.fromLTRB(10, lang == null || lang.isEmpty ? 8 : 2, 10, 8),
            child: SingleChildScrollView(
              scrollDirection: Axis.horizontal,
              child: SelectableText(text.isEmpty ? ' ' : text, style: codeStyle,contextMenuBuilder:MessageSelection.toolbar),
            ),
          ),
        ],
      ),
    );
  }

  // ---------------------------------------------------------------- 行内

  /// 行内语法 → TextSpan 列表
  ///
  /// 容错：任何一个标记找不到闭合，都退化成普通字符，绝不丢内容。
  static List<InlineSpan> _inline(String text, TextStyle base) {
    final spans = <InlineSpan>[];
    final buf = StringBuffer();

    void flushBuf() {
      if (buf.isEmpty) return;
      spans.add(TextSpan(text: buf.toString(), style: base));
      buf.clear();
    }

    var i = 0;
    while (i < text.length) {
      final c = text[i];

      // 转义
      if (c == r'\' && i + 1 < text.length) {
        buf.write(text[i + 1]);
        i += 2;
        continue;
      }

      // 行内代码 `x`
      if (c == '`') {
        final end = text.indexOf('`', i + 1);
        if (end > i + 1) {
          flushBuf();
          spans.add(TextSpan(
            text: text.substring(i + 1, end),
            style: base.copyWith(
              fontFamily: 'monospace',
              fontFamilyFallback: const ['Roboto Mono', 'Droid Sans Mono', 'Courier New'],
              fontSize: (base.fontSize ?? 14) - 1,
              backgroundColor: Wb.surfaceHi,
              color: Wb.text,
            ),
          ));
          i = end + 1;
          continue;
        }
      }

      // 粗体 **x** / __x__
      if ((c == '*' || c == '_') && i + 1 < text.length && text[i + 1] == c) {
        final mark = c * 2;
        final end = text.indexOf(mark, i + 2);
        if (end > i + 2) {
          flushBuf();
          spans.add(TextSpan(
            text: text.substring(i + 2, end),
            style: base.copyWith(fontWeight: FontWeight.w700),
          ));
          i = end + 2;
          continue;
        }
      }

      // 删除线 ~~x~~
      if (c == '~' && i + 1 < text.length && text[i + 1] == '~') {
        final end = text.indexOf('~~', i + 2);
        if (end > i + 2) {
          flushBuf();
          spans.add(TextSpan(
            text: text.substring(i + 2, end),
            style: base.copyWith(decoration: TextDecoration.lineThrough),
          ));
          i = end + 2;
          continue;
        }
      }

      // 斜体 *x* / _x_
      if (c == '*' || c == '_') {
        final end = text.indexOf(c, i + 1);
        if (end > i + 1) {
          flushBuf();
          spans.add(TextSpan(
            text: text.substring(i + 1, end),
            style: base.copyWith(fontStyle: FontStyle.italic),
          ));
          i = end + 1;
          continue;
        }
      }

      final labelled = c == '[';
      if (labelled || (c == 'h' && (text.startsWith('https://', i) || text.startsWith('http://', i)))) {
        final close = labelled ? text.indexOf('](', i + 1) : -1;
        if (!labelled || close > i + 1) {
          final start = labelled ? close + 2 : i;
          var end = start;
          var nesting = 0;
          while (end < text.length && end - start <= 4096) {
            final ch = text[end];
            if (_boundary.hasMatch(ch)) break;
            if (ch == '(') nesting++;
            if (ch == ')' && nesting-- == 0) break;
            end++;
          }
          if (!labelled) {
            while (end > start && '.,!?;:'.contains(text[end - 1])) { end--; }
          }
          final url = chatLink(text.substring(start, end));
          if (url != null && (!labelled || (end < text.length && text[end] == ')'))) {
            flushBuf();
            spans.add(ChatLinkSpan(url,
              text: labelled ? text.substring(i + 1, close) : text.substring(start, end),
              style: base.copyWith(
                color: Wb.accent,
                decoration: TextDecoration.underline,
                decorationColor: Wb.accent.withValues(alpha: 0.6),
              ),
            ));
            i = labelled ? end + 1 : end;
            continue;
          }
        }
      }

      buf.write(c);
      i++;
    }
    flushBuf();
    if (spans.isEmpty) spans.add(TextSpan(text: text, style: base));
    return spans;
  }

  /// 暴露给单元测试：行内语法解析结果
  @visibleForTesting
  static List<InlineSpan> inlineSpans(String text, TextStyle base) => _inline(text, base);

  /// 判断一段文本是否"像" markdown（决定要不要走富文本渲染）
  ///
  /// 纯文本回答（比如"收到"）走普通 SelectableText 更轻，
  /// 也避免用户看到一堆没被识别的符号。
  static final _boundary = RegExp(r'[\s<>"`\]，。！？、；）】]');

  static String plain(String source) {
    var fenced = false;
    final lines = <String>[];
    for (final line in source.split('\n')) {
      if (RegExp(r'^\s*(```|~~~)').hasMatch(line)) {
        fenced = !fenced;
      } else if (fenced) {
        lines.add(line);
      } else {
        final body = line.replaceFirst(RegExp(r'^#{1,6}\s+'), '');
        lines.add(_inline(body, const TextStyle()).map((s) =>
            s is ChatLinkSpan && s.text != s.url.toString()
                ? '${s.text} (${s.url})' : s.toPlainText()).join());
      }
    }
    return lines.join('\n');
  }

  static bool looksLikeMd(String s) {
    if (s.contains('https://') || s.contains('http://')) return true;
    // ① 块级语法：命中就是 markdown，不看长度
    //   （「# 标题」只有 4 个字，用长度阈值会漏判）
    if (s.contains('```') || s.contains('~~~')) return true;
    if (RegExp(r'^#{1,6}\s', multiLine: true).hasMatch(s)) return true;
    if (RegExp(r'^\s*[-*+]\s+\S', multiLine: true).hasMatch(s)) return true;
    if (RegExp(r'^\s*\d{1,3}[.)]\s+\S', multiLine: true).hasMatch(s)) return true;
    if (RegExp(r'^\s*>\s', multiLine: true).hasMatch(s)) return true;
    if (RegExp(r'^\s*\|.*\|', multiLine: true).hasMatch(s)) return true;

    // ② 行内语法：短文本容易误判（比如就一句「2 * 3」），要求 8 字以上再认
    if (s.length < 8) return false;
    if (RegExp(r'\*\*[^*\n]+\*\*').hasMatch(s)) return true;
    if (RegExp(r'`[^`\n]+`').hasMatch(s)) return true;
    return false;
  }
}
