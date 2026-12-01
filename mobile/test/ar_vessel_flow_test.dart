import 'dart:convert';
import 'dart:io';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:foodify/core/api.dart';
import 'package:foodify/features/ar_weight_screen.dart';

class _VesselApi extends Api {
  int detections = 0;
  bool unavailable = false;
  final requests = <String>[];
  @override
  Future<dynamic> request(String method, String path, {dynamic data}) async {
    requests.add(path);
    if (path == '/ar/vessel') {
      detections++;
      if (unavailable) throw StateError('offline');
      return {
        'vesselType': 'flat_plate',
        'confidence': 'high',
        'usable': true,
        'internalDepthCm': .8,
        'rimPoints': [
          [.1, .1],
          [.9, .1],
          [.9, .9],
          [.1, .9],
        ],
      };
    }
    if (path == '/ar/preview') {
      return {
        'areaCm2': data['areaCm2'],
        'heightCm': data['heightCm'],
        'distanceMm': data['distanceMm'],
        'grams': 20.0,
        'volumeMl': 30.0,
        'densityGroupLabel': '분류',
        'densityGPerMl': .7,
      };
    }
    throw StateError('Unexpected request: $path');
  }
}

void main() {
  testWidgets('기준면 실패 코드와 수치를 줄바꿈 그대로 표시', (tester) async {
    await tester.pumpWidget(
      const MaterialApp(home: ArWeightScreen(foodName: '음식')),
    );
    const detail =
        '그릇 기준면 측정 실패 [RIM_POINT_COUNT]\n'
        '깊이 점 0개·테두리 0/24곳\n'
        '현재 특징점 3개·2/24곳(최종 필요: 12개 이상·15곳 이상).';
    final dynamic state = tester.state(find.byType(ArWeightScreen));
    await state.run(() async {
      throw PlatformException(code: 'AR_RESEARCH_FAILED', message: detail);
    });
    await tester.pumpAndSettle();
    // Summary and action first; the full codes and counts are folded.
    expect(find.text('그릇 테두리 높이를 재지 못했어요.'), findsOneWidget);
    expect(find.text(detail), findsNothing);
    await tester.tap(find.text('자세히 보기'));
    await tester.pumpAndSettle();
    expect(find.text(detail), findsOneWidget);
    expect(tester.takeException(), isNull);
  });
  for (final scenario in [
    'success',
    'multiview',
    'offline',
    'noBoundary',
    'noHeight',
    'notApplied',
  ]) {
    final unavailable = scenario == 'offline';
    final noScale = unavailable || scenario == 'noBoundary';
    testWidgets('접시 깊이 산술 경로·캐시·LLM 높이 대체 금지 $scenario', (tester) async {
      tester.view.physicalSize = const Size(1000, 2400);
      tester.view.devicePixelRatio = 1;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);
      final temp = Directory.systemTemp.createTempSync('foodify-vessel-');
      final file = File('${temp.path}/analysis.png');
      file.writeAsBytesSync(
        base64Decode(
          'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=',
        ),
      );
      addTearDown(() {
        // Windows image decoding may still hold the temporary file at teardown.
        try {
          temp.deleteSync(recursive: true);
        } on FileSystemException {
          /* OS temp cleanup */
        }
      });
      final calls = <Map>[];
      var segmentCalls = 0;
      final api = _VesselApi()..unavailable = unavailable;
      const ar = MethodChannel('foodify/ar');
      const research = MethodChannel('foodify/ar_research');
      tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
        ar,
        (_) async => {'path': file.path},
      );
      tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(research, (
        call,
      ) async {
        switch (call.method) {
          case 'prepare':
            return {
              'framePath': temp.path,
              'imagePath': file.path,
              'imageWidth': 640,
              'imageHeight': 480,
              'imageFingerprint': 'image',
              'frameFingerprint': 'frame',
            };
          case 'prepareSegment':
            return {};
          case 'segmentPoints':
            return {
              'foodPolygons': [
                [
                  [.4, .4],
                  [.6, .4],
                  [.6, .6],
                  [.4, .6],
                ],
              ],
              'source': 'tap_sam',
              'pieces': 1,
            };
          case 'estimate':
            return {'volumeMl': null};
          case 'segmentVessel':
            segmentCalls++;
            return {
              'found': scenario != 'noBoundary',
              'boundarySource': 'mobile_sam_outer_boundary',
              'rimPoints': [
                [.2, .2],
                [.5, .1],
                [.8, .2],
                [.9, .5],
                [.8, .8],
                [.5, .9],
                [.2, .8],
                [.1, .5],
              ],
            };
          case 'scale':
            final input = Map.from(call.arguments as Map);
            calls.add(input);
            return {
              'areaCm2': 20.0,
              'measuredHeightCm': scenario == 'noHeight' ? null : 1.5,
              'measuredHeightSource': scenario == 'multiview'
                  ? 'MULTIVIEW'
                  : 'DEPTH',
              'measuredHeightSamples': 30,
              'distanceMm': 308.0,
              'vesselReference': {
                'applied': scenario != 'notApplied',
                'vesselType': 'flat_plate',
              },
            };
        }
        throw StateError(call.method);
      });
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
        MaterialApp(
          home: ArWeightScreen(foodName: '밥', api: api),
        ),
      );
      final dynamic state = tester.state(find.byType(ArWeightScreen));
      await tester.runAsync(() async {
        await state.capture();
        await state.addTap(const Offset(320, 240), const Size(640, 480));
        await state.confirmRegion();
      });
      await tester.pumpAndSettle();
      expect(api.detections, 1);
      expect(calls.length, noScale ? 0 : 1);
      if (!noScale) {
        expect(
          (calls.single['vesselReference'] as Map)['boundarySource'],
          'mobile_sam_outer_boundary',
        );
        expect(
          (calls.single['vesselReference'] as Map)['rimPoints'],
          hasLength(8),
        );
      }
      expect(find.textContaining('접시 영역 직접'), findsNothing);
      expect(find.textContaining('flat_plate'), findsNothing);
      if (scenario == 'success' || scenario == 'multiview') {
        expect(state.height['heightCm'], 1.5);
        expect(
          state.height['heightMethod'],
          scenario == 'multiview' ? 'MULTIVIEW' : 'DEPTH',
        );
        if (scenario == 'multiview') {
          expect(find.textContaining('사진 복원점'), findsOneWidget);
        }
        expect(api.requests.where((p) => p == '/ar/preview'), hasLength(1));
      } else {
        expect(state.height, isNull);
        expect(api.requests, isNot(contains('/ar/preview')));
        expect(state.heightError, isNotEmpty);
        final reason = switch (scenario) {
          'offline' => '그릇 종류',
          'noBoundary' => '그릇 경계',
          'noHeight' => '음식 표면',
          _ => '바닥 위치',
        };
        expect(state.heightError, contains(reason));
      }
      await tester.runAsync(() async => await state.estimate());
      await tester.pumpAndSettle();
      // A failed classification request (offline/budget) is retried; a result is cached.
      expect(api.detections, scenario == 'offline' ? 2 : 1);
      expect(calls.length, noScale ? 0 : 2);
      expect(segmentCalls, unavailable ? 0 : 1);
      if (!noScale) {
        final changed = Map<String, dynamic>.from(
          calls.first['foodRegion'] as Map,
        );
        changed['foodPolygons'] = [
          [
            [.41, .41],
            [.59, .41],
            [.59, .59],
            [.41, .59],
          ],
        ];
        state.foodRegion = changed;
        await tester.runAsync(() async => await state.estimate());
        await tester.pumpAndSettle();
        expect(api.detections, 1);
        expect(segmentCalls, 2);
      }
      await tester.runAsync(() async {
        await state.capture();
        await state.addTap(const Offset(320, 240), const Size(640, 480));
        await state.confirmRegion();
      });
      await tester.pumpAndSettle();
      // New capture: one more classification (offline already retried once above).
      expect(api.detections, scenario == 'offline' ? 3 : 2);
      expect(api.requests, isNot(contains('/ar/height')));
      expect(tester.takeException(), isNull);
    });
  }
}
