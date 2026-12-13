import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:foodify/features/ar_weight_screen.dart';
import 'package:foodify/features/vessel_screen.dart';

void main() {
  for (final empty in [false, true]) {
    for (final failed in [false, true]) {
      testWidgets(
        'capture ${empty ? 'vessel' : 'food'} ${failed ? 'quality failure' : 'cancel'} never loads saved sessions',
        (tester) async {
          const ar = MethodChannel('foodify/ar');
          const research = MethodChannel('foodify/ar_research');
          final calls = <String>[];
          tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(ar, (
            call,
          ) async {
            expect(
              call.arguments['purpose'],
              empty ? 'empty_vessel' : 'food_measurement',
            );
            if (failed) {
              throw PlatformException(
                code: 'AR_CAPTURE_QUALITY',
                message: '[FLOOR_POINT_COUNT] 바닥 관측점 부족',
              );
            }
            return null;
          });
          tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
            research,
            (call) async {
              calls.add(call.method);
              throw StateError('No old session or frame may be loaded');
            },
          );
          addTearDown(() {
            tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
              ar,
              null,
            );
            tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
              research,
              null,
            );
          });
          await tester.pumpWidget(
            ProviderScope(
              child: MaterialApp(
                home: empty
                    ? const VesselScanScreen()
                    : const ArWeightScreen(foodName: '음식'),
              ),
            ),
          );
          final dynamic state = tester.state(
            empty ? find.byType(VesselScanScreen) : find.byType(ArWeightScreen),
          );
          await state.run(() async {
            await state.capture();
          });
          await tester.pumpAndSettle();
          expect(calls, isEmpty);
          expect(state.preview, isNull);
          if (failed) expect(state.message, contains('FLOOR_POINT_COUNT'));
          expect(tester.takeException(), isNull);
        },
      );
    }
  }
}
