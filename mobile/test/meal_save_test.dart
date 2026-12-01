import 'dart:async';
import 'dart:convert';
import 'package:dio/dio.dart';
import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:foodify/core/api.dart';
import 'package:foodify/core/meal_review.dart';
import 'package:foodify/features/screens.dart';

Map<String, dynamic> record({
  int version = 1,
  bool complete = false,
  double grams = 100,
}) => {
  'id': 'meal-test',
  'version': version,
  'status': complete ? 'COMPLETE' : 'INCOMPLETE',
  'analyses': [
    {'error_code': 'USER_REVIEW_REQUIRED'},
  ],
  'items': [
    <String, dynamic>{
      'name': '시험 음식',
      'grams': grams,
      'weightEstimate': {
        'lowerGrams': grams * 0.8,
        'upperGrams': grams * 1.2,
        'assumptions': ['보통 크기 1개로 가정'],
      },
      'foodId': 'food',
      'confirmed': complete,
      'status': complete ? 'COMPLETE' : 'NEEDS_REVIEW',
      'nutrition': {'kcal': grams * 2, 'carbs': 30, 'protein': 10, 'fat': 5},
      'source': <String, dynamic>{
        'basis_unit': 'g',
        'searchable': true,
        'kcal': 200,
        'carbs': 30,
        'protein': 10,
        'fat': 5,
        'source': '시험 자료',
      },
    },
  ],
};

class MealApi extends Api {
  Map<String, dynamic>? readRecord;
  int gets = 0, patches = 0;
  dynamic payload;
  Completer<dynamic>? slowRead;
  final write = Completer<dynamic>();
  List<Map<String, dynamic>> kinds = [];
  final foodRequests = <String>[];
  @override
  Future<dynamic> request(String method, String path, {dynamic data}) async {
    if (method == 'GET' && path.startsWith('/foods')) {
      foodRequests.add(path);
      if (path.startsWith('/foods/kinds')) return {'kinds': kinds};
      return [];
    }
    if (method == 'GET') {
      gets++;
      if (gets > 1 && slowRead != null) return slowRead!.future;
      return jsonDecode(jsonEncode(readRecord ?? record()));
    }
    if (method == 'PATCH') {
      patches++;
      payload = data;
      return write.future;
    }
    throw StateError('Unexpected request');
  }
}

Future<void> mountMeal(WidgetTester tester, MealApi api) async {
  tester.view.physicalSize = const Size(1000, 2400);
  tester.view.devicePixelRatio = 1;
  addTearDown(tester.view.resetPhysicalSize);
  addTearDown(tester.view.resetDevicePixelRatio);
  addTearDown(() async => tester.pumpWidget(const SizedBox.shrink()));
  await tester.pumpWidget(
    ProviderScope(
      overrides: [apiProvider.overrideWithValue(api)],
      child: const MaterialApp(home: MealScreen(id: 'meal-test')),
    ),
  );
  await tester.pumpAndSettle();
  await tester.tap(find.text('섭취 정보 직접 수정').first);
  await tester.pumpAndSettle();
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  test('음식명 및 식단 제목은 저장된 이름을 사용하고 빈 이름은 안내', () {
    expect(foodDisplayName({'name': ' 불고기버거 '}), '불고기버거');
    expect(foodDisplayName({'name': ' '}), '음식명 확인 필요');
    expect(foodDisplayName({}), '음식명 확인 필요');
    expect(mealDisplayName([]), '분석할 식단');
    expect(
      mealDisplayName([
        {'name': '밥'},
        {'name': '김치'},
      ]),
      '밥, 김치',
    );
  });
  testWidgets('음식명 표시, 중량·설명과 내부 ID 숨김, 계산 근거는 펼쳐서 확인', (tester) async {
    final api = MealApi();
    await mountMeal(tester, api);
    expect(find.text('시험 음식'), findsOneWidget);
    expect(find.text('음식 1'), findsNothing);
    expect(find.textContaining('DB 항목:'), findsNothing);
    expect(find.text('음식 변경'), findsOneWidget);
    expect(find.textContaining('자료원: 시험 자료'), findsNothing);
    expect(find.textContaining('보통 크기 1개로 가정'), findsNothing);
    final inputs = tester.widgetList<EditableText>(find.byType(EditableText));
    expect(inputs.every((input) => input.controller.text.isEmpty), isTrue);
    expect(find.text('200.0 kcal'), findsNWidgets(2));
    await tester.tap(find.text('계산 근거 보기'));
    await tester.pumpAndSettle();
    expect(find.textContaining('자료원: 시험 자료'), findsOneWidget);
  });
  testWidgets('미연결 음식은 후보 선택과 저장으로 보정', (tester) async {
    // Ordinary manual selection continues to update the displayed name.
    final data = record();
    final item = data['items'][0];
    item['foodId'] = '';
    item['nutrition'] = null;
    item['source'] = null;
    item['candidates'] = [
      {
        'id': 'chosen',
        'name': '후보 음식',
        'manufacturer': '시험 제조사',
        'basis_unit': 'g',
        'basis_grams': 100,
        'source': '공공 자료',
        'kcal': 200,
        'carbs': 30,
        'protein': 10,
        'fat': 5,
      },
    ];
    final api = MealApi()..readRecord = data;
    await mountMeal(tester, api);
    expect(find.textContaining('이 음식이 맞나요?'), findsOneWidget);
    await tester.tap(find.text('후보 음식 · 시험 제조사'));
    await tester.pumpAndSettle();
    expect(find.text('후보 음식'), findsOneWidget);
    expect(find.textContaining('이 음식이 맞나요?'), findsNothing);
    await tester.ensureVisible(find.text('수정 저장 · 영양 재계산'));
    await tester.tap(find.text('수정 저장 · 영양 재계산'));
    await tester.pump();
    expect(api.payload['items'][0]['foodId'], 'chosen');
    expect(api.payload['items'][0]['grams'], 100);
    api.write.complete(record(complete: true));
    await tester.pumpAndSettle();
  });
  testWidgets('대체 영양정보 안내와 원래 음식명 표시', (tester) async {
    final data = record(complete: true);
    data['items'][0]['name'] = '무청김치';
    data['items'][0]['source']['fallbackNotice'] =
        '김치류 대체 영양정보(배추김치)를 적용한 참고 추정값입니다.';
    await mountMeal(tester, MealApi()..readRecord = data);
    expect(find.text('무청김치'), findsOneWidget);
    expect(find.textContaining('김치류 대체 영양정보'), findsOneWidget);
    expect(find.text('200.0 kcal'), findsNWidgets(2));
  });
  testWidgets('원재료는 같은 분류의 종류 칩으로 바꾸고 저장', (tester) async {
    Map<String, dynamic> kind(String name, int kcal) => {
      'query': name,
      'food': {
        'id': 'category:$name',
        'name': name,
        'matchType': 'CATEGORY_FALLBACK',
        'basis_unit': 'g',
        'basis_grams': 100,
        'searchable': true,
        'kcal': kcal,
        'carbs': 20,
        'protein': 20,
        'fat': 50,
        'source': '공공 영양 DB',
      },
    };
    final data = record(complete: true);
    data['items'][0]['name'] = '아몬드';
    data['items'][0]['foodId'] = 'category:아몬드';
    final api = MealApi()
      ..readRecord = data
      ..kinds = [
        kind('땅콩', 562),
        for (var n = 1; n <= 9; n++) kind('견과$n', 500),
      ];
    await mountMeal(tester, api);
    expect(
      api.foodRequests,
      contains(
        '/foods/kinds?foodId=${Uri.encodeQueryComponent('category:아몬드')}',
      ),
    );
    expect(find.textContaining('종류가 다르면 골라 주세요'), findsOneWidget);
    expect(find.text('견과9'), findsNothing);
    await tester.ensureVisible(find.text('더 보기 (2)'));
    await tester.tap(find.text('더 보기 (2)'));
    await tester.pumpAndSettle();
    expect(find.text('견과9'), findsOneWidget);
    await tester.tap(find.text('땅콩'));
    await tester.pumpAndSettle();
    expect(find.text('땅콩'), findsWidgets);
    expect(find.text('아몬드'), findsNothing);
    await tester.ensureVisible(find.text('수정 저장 · 영양 재계산'));
    await tester.tap(find.text('수정 저장 · 영양 재계산'));
    await tester.pump();
    expect(api.payload['items'][0]['name'], '땅콩');
    expect(api.payload['items'][0]['foodId'], 'category:땅콩');
    api.write.complete(record(complete: true));
    await tester.pumpAndSettle();
  });
  testWidgets('코팅·가공 식품 찾기는 가공식품 범위로 검색', (tester) async {
    final data = record(complete: true);
    data['items'][0]['name'] = '땅콩';
    data['items'][0]['foodId'] = 'category:땅콩';
    final api = MealApi()
      ..readRecord = data
      ..kinds = [
        {
          'query': '아몬드',
          'food': {'id': 'category:아몬드', 'name': '아몬드'},
        },
      ];
    await mountMeal(tester, api);
    await tester.ensureVisible(find.text('코팅·가공 식품에서 찾기'));
    await tester.tap(find.text('코팅·가공 식품에서 찾기'));
    await tester.pumpAndSettle();
    expect(find.text('코팅·가공 식품 검색'), findsOneWidget);
    await tester.enterText(find.byType(TextField).last, '커피땅콩');
    await tester.tap(find.text('검색'));
    await tester.pumpAndSettle();
    expect(
      api.foodRequests.last,
      '/foods?query=${Uri.encodeQueryComponent('커피땅콩')}&scope=processed',
    );
  });
  testWidgets('요리 등 종류가 없는 음식은 칩을 표시하지 않음', (tester) async {
    await mountMeal(tester, MealApi());
    expect(find.textContaining('종류가 다르면 골라 주세요'), findsNothing);
    expect(find.text('코팅·가공 식품에서 찾기'), findsNothing);
  });
  test('AR 높이 출처 표시: 깊이·특징점 측정과 AI(이전 기록 포함)', () {
    expect(measuredHeightName({'heightMethod': 'DEPTH'}), '깊이 측정 높이');
    expect(measuredHeightName({'heightMethod': 'FEATURE_POINTS'}), '특징점 측정 높이');
    expect(measuredHeightName({'heightMethod': 'AI'}), 'AI 평균 높이');
    expect(measuredHeightName({}), 'AI 평균 높이');
  });
  test('미완료 이유에 빠진 영양소와 확인 체크를 구분', () {
    final item = Map<String, dynamic>.from((record()['items'] as List).first);
    item['source']['fat'] = null;
    final reasons = mealItemIssues(item);
    expect(reasons.any((r) => r.contains('지방')), isTrue);
    expect(reasons.any((r) => r.contains('체크')), isFalse);
    item['grams'] = null;
    item['foodId'] = '';
    expect(mealItemIssues(item).any((r) => r.contains('중량')), isTrue);
    expect(mealItemIssues(item).any((r) => r.contains('음식을 선택')), isTrue);
  });
  test('빈 식단 저장은 완료와 구분', () {
    expect(
      mealSaveSummary({'status': 'INCOMPLETE', 'items': []}),
      contains('음식이 없어'),
    );
  });
  testWidgets('저장 중 표시·중복 클릭 차단·응답 직접 반영', (tester) async {
    final api = MealApi();
    await mountMeal(tester, api);
    await tester.tap(find.text('수정 저장 · 영양 재계산'));
    await tester.pump();
    expect(find.text('저장 및 영양 재계산 중…'), findsOneWidget);
    final button = tester.widget<FilledButton>(
      find.widgetWithText(FilledButton, '저장 및 영양 재계산 중…'),
    );
    expect(button.onPressed, isNull);
    expect(
      tester.widget<TextFormField>(find.byType(TextFormField).first).enabled,
      isFalse,
    );
    api.write.complete(record(version: 2, complete: true, grams: 150));
    await tester.pumpAndSettle();
    expect(api.patches, 1);
    expect(api.gets, 1);
    expect(find.text('300.0 kcal'), findsNWidgets(2));
    expect(find.textContaining('저장 완료 · 영양 재계산 완료'), findsWidgets);
    expect(find.textContaining('참고 추정치가 준비됐습니다'), findsNothing);
  });
  testWidgets('미완료 저장도 성공 및 부족 정보 표시', (tester) async {
    final api = MealApi();
    await mountMeal(tester, api);
    await tester.tap(find.text('수정 저장 · 영양 재계산'));
    await tester.pump();
    final response = record(version: 2);
    final item = (response['items'] as List).first;
    item['nutrition'] = null;
    item['source']['protein'] = null;
    api.write.complete(response);
    await tester.pumpAndSettle();
    expect(find.textContaining('1개 음식의 확인이 필요'), findsWidgets);
    expect(find.textContaining('선택한 음식에 단백질 정보가 없습니다'), findsOneWidget);
  });
  testWidgets('저장 실패 시 입력 유지 및 실패 안내', (tester) async {
    final api = MealApi();
    await mountMeal(tester, api);
    await tester.enterText(find.byType(TextFormField).at(1), '175');
    await tester.tap(find.text('수정 저장 · 영양 재계산'));
    await tester.pump();
    api.write.completeError(
      DioException(requestOptions: RequestOptions(path: '/meals/meal-test')),
    );
    await tester.pumpAndSettle();
    expect(find.textContaining('저장 실패'), findsWidgets);
    expect(api.payload['items'][0]['grams'], 175);
    await tester.ensureVisible(find.text('섭취 정보 직접 수정'));
    if (find.byType(EditableText).evaluate().isEmpty) {
      await tester.tap(find.text('섭취 정보 직접 수정'));
      await tester.pumpAndSettle();
    }
    final input = tester.widget<EditableText>(find.byType(EditableText).at(1));
    expect(double.tryParse(input.controller.text), 175);
    expect(find.text('수정 저장 · 영양 재계산'), findsOneWidget);
  });
  testWidgets('저장 이전의 늦은 조회가 저장 결과를 덮어쓰지 않음', (tester) async {
    final api = MealApi()..slowRead = Completer<dynamic>();
    await mountMeal(tester, api);
    await tester.tap(find.byIcon(Icons.refresh));
    await tester.pump();
    await tester.tap(find.text('수정 저장 · 영양 재계산'));
    await tester.pump();
    api.write.complete(record(version: 2, complete: true, grams: 200));
    await tester.pumpAndSettle();
    api.slowRead!.complete(record());
    await tester.pumpAndSettle();
    expect(find.text('400.0 kcal'), findsNWidgets(2));
    expect(api.gets, 2);
  });
  testWidgets('중량 변경 시 이전 영양값과 확인 상태 해제', (tester) async {
    final api = MealApi();
    await mountMeal(tester, api);
    expect(find.byType(CheckboxListTile), findsNothing);
    expect(find.textContaining('예상 범위:'), findsNothing);
    expect(find.textContaining('보통 크기 1개로 가정'), findsNothing);
    await tester.enterText(find.byType(TextFormField).at(1), '200');
    await tester.pumpAndSettle();
    expect(find.textContaining('참고 추정:'), findsNothing);
    expect(find.textContaining('예상 범위:'), findsNothing);
    expect(find.textContaining('입력값이 변경되었습니다'), findsOneWidget);
  });
}
