import 'package:flutter/material.dart';

import 'language.dart';

/// 六套主题色（照 dsh-go 的取法：雾蓝 / 黛青 / 暮紫 / 松石 / 琥珀 / 石墨）。
///
/// 每套只定义"强调色"，明暗两种底各一版：深色底上要亮一点才跳得出来，
/// 浅色底上要压深一点才够对比 —— 同一个值两头用必然有一头糊。
class WbAccent {
  const WbAccent(this.id, this.dark, this.light);

  final String id;
  String get name => switch (id) {
    'mist' => tr.mistBlue,
    'daiqing' => tr.indigo,
    'violet' => tr.duskPurple,
    'turquoise' => tr.turquoise,
    'amber' => tr.amber,
    'graphite' => tr.graphite,
    _ => id,
  };
  final Color dark;
  final Color light;
}

const List<WbAccent> wbAccents = [
  WbAccent('mist', Color(0xFF4C8DFF), Color(0xFF2C6BE0)),
  WbAccent('daiqing', Color(0xFF3E9BB5), Color(0xFF1B7C93)),
  WbAccent('violet', Color(0xFFA78BFA), Color(0xFF7A55D6)),
  WbAccent('turquoise', Color(0xFF2DD4A7), Color(0xFF0E9877)),
  WbAccent('amber', Color(0xFFF0A742), Color(0xFFB0740F)),
  WbAccent('graphite', Color(0xFFA3AEBC), Color(0xFF4A5664)),
];

WbAccent wbAccentOf(String id) =>
    wbAccents.firstWhere((a) => a.id == id, orElse: () => wbAccents.first);

/// 底色层：深浅两套，其它颜色（文字、分隔线）都按它推。
class _Base {
  const _Base(this.c0, this.surface, this.surfaceHi, this.line, this.text, this.dim);
  final Color c0;
  final Color surface;
  final Color surfaceHi;
  final Color line;
  final Color text;
  final Color dim;
}

const _darkBase = _Base(
  Color(0xFF0D1117),
  Color(0xFF151A22),
  Color(0xFF1C232D),
  Color(0xFF232B36),
  Color(0xFFE6EDF3),
  Color(0xFF8B949E),
);

const _lightBase = _Base(
  Color(0xFFFFFFFF),
  Color(0xFFF5F7FA),
  Color(0xFFE9EEF4),
  Color(0xFFD5DDE7),
  Color(0xFF1B2027),
  Color(0xFF5F6A76),
);

/// 设计 token：所有页面只从这里取颜色 / 间距 / 圆角。
///
/// 颜色从 const 改成 getter 是有意的：主题要能运行时切。代价是所有
/// `const TextStyle(color: Wb.text)` 都得去掉 const（const 会被编译期缓存，
/// 切主题不会重新求值，颜色就卡住不动）。
class Wb {
  Wb._();

  // ---------------------------------------------------------------- 主题状态

  /// 当前强调色 id
  static String accentId = 'mist';

  /// 当前是否深色（由 mode + 系统亮度合成，见 applyBrightness）
  static bool isDark = true;

  /// 用户选择：system / light / dark
  static String mode = 'system';

  static WbAccent get accentSpec => wbAccentOf(accentId);

  /// 切主题前由 MyApp 调一次：把「用户选择 + 系统亮度」合成实际的明暗。
  static void applyBrightness({required bool systemDark}) {
    switch (mode) {
      case 'light':
        isDark = false;
        break;
      case 'dark':
        isDark = true;
        break;
      default:
        isDark = systemDark;
    }
  }

  static _Base get _b => isDark ? _darkBase : _lightBase;

  // ---------------------------------------------------------------- 底色与层次

  static Color get c0 => _b.c0;
  static Color get surface => _b.surface;
  static Color get surfaceHi => _b.surfaceHi;
  static Color get line => _b.line;

  // ---------------------------------------------------------------- 文字

  static Color get text => _b.text;
  static Color get dim => _b.dim;

  // ---------------------------------------------------------------- 语义色

  static Color get accent => isDark ? accentSpec.dark : accentSpec.light;
  static Color get ok => isDark ? const Color(0xFF3FB950) : const Color(0xFF1A7F37);
  static Color get warn => isDark ? const Color(0xFFD29922) : const Color(0xFF9A6700);
  static Color get err => isDark ? const Color(0xFFF85149) : const Color(0xFFCF222E);

  /// 强调色蒙一层做底（胶囊、选中态）
  static Color get accentSoft => accent.withValues(alpha: isDark ? 0.16 : 0.12);

  // ---------------------------------------------------------------- 间距 / 圆角

  static const gap4 = 4.0;
  static const gap8 = 8.0;
  static const gap12 = 12.0;
  static const gap16 = 16.0;
  static const r8 = 8.0;
  static const r12 = 12.0;
  static const r16 = 16.0;

  // ---------------------------------------------------------------- ThemeData

  static ThemeData get theme {
    final dark = isDark;
    return ThemeData(
      useMaterial3: true,
      brightness: dark ? Brightness.dark : Brightness.light,
      scaffoldBackgroundColor: c0,
      colorScheme: ColorScheme(
        brightness: dark ? Brightness.dark : Brightness.light,
        primary: accent,
        onPrimary: dark ? const Color(0xFF0D1117) : Colors.white,
        secondary: accent,
        onSecondary: dark ? const Color(0xFF0D1117) : Colors.white,
        error: err,
        onError: Colors.white,
        surface: surface,
        onSurface: text,
      ),
      splashFactory: InkSparkle.splashFactory,
      textTheme: TextTheme(
        bodyMedium: TextStyle(color: text, fontSize: 14, height: 1.6),
      ),
      dialogTheme: DialogThemeData(backgroundColor: surface),
      bottomSheetTheme: BottomSheetThemeData(backgroundColor: c0),
      snackBarTheme: SnackBarThemeData(
        backgroundColor: surfaceHi,
        contentTextStyle: TextStyle(color: text, fontSize: 13),
        behavior: SnackBarBehavior.floating,
      ),
      dividerColor: line,
    );
  }
}
