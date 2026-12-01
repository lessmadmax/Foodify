import 'package:flutter_test/flutter_test.dart';
import 'package:foodify/features/ar_weight_screen.dart';

void main() {
  test('등록 그릇이 맞으면 이름과 측정 깊이를 표시', () {
    final note = ArWeightScreenNotes.vesselNote({
      'registeredVesselName': '꽃무늬 국그릇',
      'internalDepthCm': 3.69,
    });
    expect(note, '내 그릇: 꽃무늬 국그릇 (측정 깊이 3.7 cm)');
  });

  test('맞는 등록 그릇이 없으면 기본 깊이와 이유를 표시', () {
    final note = ArWeightScreenNotes.vesselNote({
      'internalDepthCm': 3.0,
      'registeredMatch': {'reason': 'no_size_match'},
    });
    expect(note, contains('그릇 종류별 기본 깊이 3.0 cm'));
    expect(note, contains('크기가 맞는 등록 그릇 없음'));
  });
}
