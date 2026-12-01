import 'package:flutter/material.dart';

/// Bright, clean green theme: white bars and cards on a pale green-grey ground,
/// green only for actions and progress.
class FoodifyColors {
  static const green = Color(0xff1f7a4d);
  static const greenSoft = Color(0xffddf1e4);
  static const ground = Color(0xfff4f7f5);
  static const line = Color(0xffe1e7e3);
  static const ink = Color(0xff17201b);
  static const muted = Color(0xff5d6b63);
  static const warn = Color(0xffa8621a);
  static const warnSoft = Color(0xfffbefdf);
  static const bad = Color(0xffb3392f);
  static const badSoft = Color(0xfffbe6e3);
}

ThemeData buildFoodifyTheme() {
  final scheme =
      ColorScheme.fromSeed(
        seedColor: FoodifyColors.green,
        brightness: Brightness.light,
      ).copyWith(
        primary: FoodifyColors.green,
        onPrimary: Colors.white,
        primaryContainer: FoodifyColors.greenSoft,
        onPrimaryContainer: const Color(0xff0e3d26),
        surface: Colors.white,
        onSurface: FoodifyColors.ink,
        onSurfaceVariant: FoodifyColors.muted,
        outlineVariant: FoodifyColors.line,
        error: FoodifyColors.bad,
      );
  final base = ThemeData(useMaterial3: true, colorScheme: scheme);
  final text = base.textTheme.apply(
    bodyColor: FoodifyColors.ink,
    displayColor: FoodifyColors.ink,
  );
  const radius = BorderRadius.all(Radius.circular(14));
  const buttonSize = Size.fromHeight(50);
  return base.copyWith(
    scaffoldBackgroundColor: FoodifyColors.ground,
    textTheme: text.copyWith(
      titleLarge: text.titleLarge?.copyWith(
        fontWeight: FontWeight.w700,
        fontSize: 20,
      ),
      titleMedium: text.titleMedium?.copyWith(fontWeight: FontWeight.w700),
      bodySmall: text.bodySmall?.copyWith(color: FoodifyColors.muted),
    ),
    appBarTheme: AppBarTheme(
      backgroundColor: Colors.white,
      foregroundColor: FoodifyColors.ink,
      surfaceTintColor: Colors.transparent,
      elevation: 0,
      scrolledUnderElevation: 0.5,
      titleTextStyle: text.titleLarge?.copyWith(
        fontWeight: FontWeight.w700,
        fontSize: 19,
        color: FoodifyColors.ink,
      ),
      shape: const Border(bottom: BorderSide(color: FoodifyColors.line)),
    ),
    cardTheme: const CardThemeData(
      color: Colors.white,
      surfaceTintColor: Colors.transparent,
      elevation: 0,
      margin: EdgeInsets.symmetric(vertical: 6),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.all(Radius.circular(16)),
        side: BorderSide(color: FoodifyColors.line),
      ),
    ),
    filledButtonTheme: FilledButtonThemeData(
      style: FilledButton.styleFrom(
        minimumSize: buttonSize,
        shape: const RoundedRectangleBorder(borderRadius: radius),
        textStyle: const TextStyle(fontWeight: FontWeight.w700, fontSize: 15),
      ),
    ),
    outlinedButtonTheme: OutlinedButtonThemeData(
      style: OutlinedButton.styleFrom(
        minimumSize: buttonSize,
        shape: const RoundedRectangleBorder(borderRadius: radius),
        side: const BorderSide(color: FoodifyColors.line),
        foregroundColor: FoodifyColors.green,
        textStyle: const TextStyle(fontWeight: FontWeight.w600, fontSize: 15),
      ),
    ),
    textButtonTheme: TextButtonThemeData(
      style: TextButton.styleFrom(foregroundColor: FoodifyColors.green),
    ),
    floatingActionButtonTheme: const FloatingActionButtonThemeData(
      backgroundColor: FoodifyColors.green,
      foregroundColor: Colors.white,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.all(Radius.circular(18)),
      ),
    ),
    inputDecorationTheme: const InputDecorationTheme(
      filled: true,
      fillColor: Colors.white,
      border: OutlineInputBorder(
        borderRadius: BorderRadius.all(Radius.circular(12)),
        borderSide: BorderSide(color: FoodifyColors.line),
      ),
      enabledBorder: OutlineInputBorder(
        borderRadius: BorderRadius.all(Radius.circular(12)),
        borderSide: BorderSide(color: FoodifyColors.line),
      ),
    ),
    chipTheme: base.chipTheme.copyWith(
      shape: const StadiumBorder(side: BorderSide(color: FoodifyColors.line)),
      backgroundColor: Colors.white,
    ),
    expansionTileTheme: const ExpansionTileThemeData(
      shape: Border(),
      collapsedShape: Border(),
      tilePadding: EdgeInsets.zero,
    ),
    dividerTheme: const DividerThemeData(color: FoodifyColors.line, space: 1),
    snackBarTheme: const SnackBarThemeData(behavior: SnackBarBehavior.floating),
    progressIndicatorTheme: const ProgressIndicatorThemeData(
      color: FoodifyColors.green,
      linearTrackColor: FoodifyColors.greenSoft,
    ),
  );
}

/// Small rounded status label (e.g. 완료 / 분석 중 / 확인 필요).
class StatusPill extends StatelessWidget {
  const StatusPill(this.text, {super.key, this.tone = PillTone.ok});
  final String text;
  final PillTone tone;
  @override
  Widget build(BuildContext context) {
    final (bg, fg) = switch (tone) {
      PillTone.ok => (FoodifyColors.greenSoft, FoodifyColors.green),
      PillTone.warn => (FoodifyColors.warnSoft, FoodifyColors.warn),
      PillTone.bad => (FoodifyColors.badSoft, FoodifyColors.bad),
      PillTone.neutral => (FoodifyColors.ground, FoodifyColors.muted),
    };
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 3),
      decoration: BoxDecoration(
        color: bg,
        borderRadius: BorderRadius.circular(99),
      ),
      child: Text(
        text,
        style: TextStyle(color: fg, fontSize: 12, fontWeight: FontWeight.w600),
      ),
    );
  }
}

enum PillTone { ok, warn, bad, neutral }

/// Section heading used above groups of cards.
class SectionTitle extends StatelessWidget {
  const SectionTitle(this.text, {super.key, this.trailing});
  final String text;
  final Widget? trailing;
  @override
  Widget build(BuildContext context) => Padding(
    padding: const EdgeInsets.only(top: 12, bottom: 6),
    child: Row(
      children: [
        Expanded(
          child: Text(text, style: Theme.of(context).textTheme.titleMedium),
        ),
        if (trailing != null) trailing!,
      ],
    ),
  );
}
