import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:foodify/core/ar_capabilities.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const channel = MethodChannel('foodify/ar');
  test('AR 식단 촬영은 사진과 측정정보를 반환', () async {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, (call) async {
          expect(call.method, 'captureMeal');
          expect(call.arguments['purpose'], 'photo');
          return {
            'path': '/photo.jpg',
            'captureInfo': '{"method":"ar_assisted_photo"}',
          };
        });
    final result = await ArCapabilities.captureMeal();
    expect(result!['path'], '/photo.jpg');
    expect(result['captureInfo'], contains('ar_assisted_photo'));
  });
  test('AR 촬영 취소는 사진 없이 반환', () async {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, (_) async => null);
    expect(await ArCapabilities.captureMeal(), isNull);
  });
  tearDown(
    () => TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, null),
  );
  test('미지원 플랫폼에서는 안내 오류 반환', () async {
    await expectLater(ArCapabilities.captureMeal(), throwsStateError);
  });
}
