# Foodify

음식 사진 기반 식단 관리 졸업프로젝트. Flutter Android 앱(`mobile/`, Galaxy S23 대상) + Spring Boot 서버(`backend/`, Java 21) + 실험 스크립트(`scripts/`).

## 먼저 읽을 문서
현행 기준 문서는 아래 두 개뿐이다. 날짜가 붙은 실험 보고서는 당시 기록이며 목록은 PROJECT_GUIDE 12장에 있다.
- 프로젝트 안내: [docs/PROJECT_GUIDE.md](docs/PROJECT_GUIDE.md) — 분석 구조·중량·DB 매칭·기능·API·확정 정책·결정 근거·실행 환경·작업 카드(W01~W12)
- 전체 진척: [docs/PROJECT_CHECKLIST.md](docs/PROJECT_CHECKLIST.md) — 99개 항목 + M 영역(M01~M13), 시연·평가 기준
- 결정·진척이 바뀌면 두 문서를 함께 고친다.

## 면담 반영 후 우선 계획 (2026-11-17)

- **12/01 미사용 기능 삭제(사용자 지시)**: 사용자가 쓰지 않는 기능을 지웠다. 앱: AR 실측 기록 화면(로그인·홈 버튼 포함), 설정 개발자 메뉴 전체(AR 지원 확인·AR 깊이 진단·Gemma 기기 내 분석, LiteRT-LM 의존성), AR 중량 화면의 깊이 부피 참고 표시와 기기 쪽 기록·보정·내보내기(`ArCalibration`·`ArDensity` 포함), 분류기 디버그 일괄 평가. 서버: `/ar/food-box`, `/ar/height`, `/feedback`(앱의 피드백은 `/chat` 챗봇), `/photos/{id}`, `/analyses/{id}`와 대응 AI 메서드. DB 테이블·마이그레이션은 유지. 테스트 서버 80·Flutter 58·Kotlin 102 통과.

- **11/27 빈 그릇 등록(현행 경로)**: 설정 '내 그릇'에서 빈 그릇을 한 번 촬영·그릇 안쪽 1회 터치 → 다중 사진으로 바닥 깊이·테두리 지름·테두리 색을 측정해 서버(`user_vessels`)에 저장. 음식 촬영 시 지름±max(6mm,5%)·색 유사도로 자동 매칭되면 그 깊이로 평면 바닥을 근사하고, 아니면 종류별 기본값(국그릇 3.0cm 복귀)과 이유를 표시. 곡면 바닥·벽면 외삽은 폐기(11/26 MULTIVIEW_VOLUME 반복). 시험 그릇 빈 촬영 깊이 37mm로 86g 두 건 92.6/96.0g(+8~12%, 그릇 1개). 사용자가 줄자로 재는 방식이 아니다([기록](docs/EMPTY_BOWL_SCAN_2026-11-27.md)).

- **11/26 다중 사진 기준면 대체 적용·설치**: 기존 AR 기준면/음식 높이가 실패하면 SIFT 대응점과 ARCore 카메라 자세로 복원한 기준면·표면을 사용한다. 저장 접시 깊이로 바닥을 추정하고 기존 산술식으로 계산하며 LLM 높이 대체는 없다. S23 재생에서 기존 86g 촬영의 기준면은 통과했으나 중량은 45.0g으로 정확도 미달이다. 최신 별도 촬영의 일직선 경계점 오판도 수정했고 73.2g 계산(실측 미확인). 관련 Kotlin 64개 통과·APK 설치와 파일 해시 일치 확인, 원본 74개 해시 보존·API 0회([구현·결과](docs/AR_MULTIVIEW_FALLBACK_2026-11-26.md)).

- **11/26 사용자 확정 경로**: LLM 중량 비교는 중단하고 **접시 종류 자동 판별 → 저장된 내부 깊이로 바닥 추정 → 음식 표면과의 높이 차·면적 → 밀도로 산술 중량**으로 진행한다. 식단 AR 화면에서 그릇 미판별·경계 미확보·깊이 미적용은 중단하고, 음식 높이 부족 시 `/ar/height` LLM 대체를 제거했다. 그릇 깊이 자체를 음식 두께로 사용하지 않는다. 기존 AR 기준면 품질 검사는 유지하며 이번 변경이 관측 실패 해결이나 정확도 검증을 뜻하지 않는다. 후속 LLM 비교 계획보다 이 사용자 지시가 우선한다([구현](docs/AR_VESSEL_ARITHMETIC_2026-11-26.md)).

- **11/26 사진/AR 음식별 재집계**: 기존 11건에서 비교 가능 10건 중 AR 개선 1·악화 6·동일 3, 세 음식군 모두 MAE 악화. 사진만도 상대오차 중앙값 113.42%여서 정확한 측정 방식으로 확정하지 않고 실험 기준선으로 둔다. 음식군별 AR 자동 선택 근거 없음. 다음은 검증된 거리·면적만 분리한 대응 실험이며 불안정한 높이·가정 깊이를 섞지 않는다. 새 호출·앱 변경 없음([재집계](docs/AR_WEIGHT_BENEFIT_2026-11-26.md)).

- **11/26 다중 영상 중량 시험 한계**: 실제 제공량은 사용자 확인 **86g**이며 추정 입력에 사용하지 않았다. 표면 적분은 가능하나 숨은 바닥 가정에 따라 32.3/55.2/143.5g 등으로 갈려 단일 결과를 채택하지 않았다. 다중 영상 복원 성공을 중량 정확도 달성으로 취급하지 않으며 사용자에게 모든 그릇 치수 실측을 요구하지 않는다. 앱 미변경·API 0회([시험](docs/MULTIVIEW_VOLUME_2026-11-26.md)).

- **11/26 다중 영상 대안**: 사진 8장·카메라 위치/각도만으로 희소 3D 복원 가능성 확인. 깊이 파일·그릇 치수·정답 중량 입력 없음. 중복 제거 음식 303점, 접시 주변 82점·12구간의 평면 후보는 지지 85.37%·RMSE 2.45mm·기울기 5.11도. 자체 일관성 결과일 뿐 부피·중량 정확도·실제 축척은 미검증이며 앱 미변경([기록](docs/MULTIVIEW_FEASIBILITY_2026-11-26.md)).

- **그릇 지름 실측 요구 금지(11/26)**: 사용자가 모든 접시 지름을 알 수 없어 불가능한 방식이라고 명시했다. 지름 필수 대안은 제외했고 미연결 준비 코드도 제거했다. 그릇별 측정·선택을 사용자에게 요구하거나 AI 추정 치수를 실측으로 취급하지 않는다.

- **11/26 27점 평면 시험 결과**: 6구간/27점을 구간 게이트 없이 직접 적합해도 지지 48.15%·기울기 35.98도로 불안정하다. 1점 제거 시 기준면 중심 거리 변화 최대 158.08mm, 334회 Python/Kotlin 일치·평면 품질 미달 확인. 이 자료를 근거로 8구간 조건을 완화하지 않는다. 앱 미변경·API 0회, 깊이점 품질 원인 분리가 다음([시험](docs/AR_RIM_PLANE_STABILITY_2026-11-26.md)).

- **11/24 결합·원본 선택 적용**: 신뢰도 128 미만 점을 재투영/셀 선택 전 제외. `ArVesselSelector`가 시간 검사를 통과한 원본을 기준 사진에 맞춰 재투영하고 결합 후보와 함께 평가한다. 기존 측정 기준 통과 후 평면 지지 구간·적합률·오차 등으로 선택하며 모두 실패하면 후보별 근거를 표시한다. 선택 출처는 서버에도 제한적으로 저장. 실측 정확도 검증 전([기록](docs/AR_FUSION_SELECTION_2026-11-24.md)).

- **11/23 기준면 진단·경계 띠**: 실패 코드·관측값·필요값을 화면/`FoodifyArVessel` 로그에 표시한다. 테두리 꼭짓점 원형 검색을 경계 전체의 그릇 안쪽 띠(영상 폭 0.8%)로 변경했다. 둘레 12구간 중 8구간 지지, 평면 적합 후에도 12점·8구간 지지를 요구한다. 깊이 신뢰도·점 개수·평면 품질 기준 유지. 관련 Kotlin 45개 통과, 실측 정확도 향상은 미확인([기록](docs/AR_RIM_BAND_2026-11-23.md)).

- **11/19 MobileSAM 그릇 경계로 교체**: AI는 종류만 판별한다. 음식 바깥 자동 점 최대 15조합→MobileSAM 마스크→음식 포함·형태 검사→바깥 경계를 입구 테두리로 간주(바로 위 촬영 가정). 새 프롬프트는 좌표를 요구하지 않으며 native는 SAM 출처 좌표만 보정에 사용한다. 기존 11장 중 후보 9장(그릇 8장 모두 후보, 저울 1장 오검출)이나 보정 시도 6건 모두 AR 지지점 부족으로 중단됐다. 보정 중량 0건, 기기 확보 1/11. 경계 개선을 중량 정확도 개선이라고 보고하지 않는다. 다음은 특징점·깊이를 갖춘 S23 자료에서 관측률 확인이다([검증](docs/SAM_VESSEL_BOUNDARY_2026-11-19.md)).

- **11/18 그릇 연결 실자료 평가 실패**: 기존 11건·새 API 11회로 재생. high 6건 모두 테두리 형상/포함 검사 또는 AR 점 부족으로 보정 중량을 확보하지 못했다. 기기 경로 전체 확보는 자동 기준면 4/11→새 연결 1/11이며, 남은 한 건도 기존 경로의 동일 결과다. 정확도 개선 근거 없음. LLM 직접 좌표가 그릇 밖으로 벗어난 사례가 있어 실제 마스크 기반 경계 검증을 우선한다. 임계값 완화·깊이 변경으로 통과시키지 않는다([평가](docs/AR_VESSEL_REPLAY_2026-11-18.md)). AI 높이 대체는 평가하지 않았다.

- **11/18 그릇 기준면 연결 구현**: `POST /ar/vessel`로 종류·테두리를 촬영당 1회 내부 판별하고 `ArVessel`이 테두리 AR 평면+기본 깊이로 바닥을 근사하여 면적·높이를 다시 계산한다. 그릇 UI는 노출하지 않는다. 불확실 판별은 기존 경로, high 판별 후 테두리 품질 부족은 중단·재촬영 안내. 보정 근거와 미검증 상태를 저장한다. 실제 정확도 향상·S23 설치는 아직 확인하지 않았다([구현·검증](docs/AR_VESSEL_REFERENCE_2026-11-18.md)).

- **11/18 세 조건 비교 완료**: 사용자 별도 승인 후 저울 표시창을 가린 사진 11건으로 ① 사진 API ② 사진+AR 깊이 요약 API 각 3회, 총 66회 실행. 표본별 중량 중앙값 기준 사진 10/11 확보·상대오차 중앙값 113.42%, AR 10/11·146.68%. ③ 기기 측정 면적·높이×밀도 서버 산식 재현은 4/11·72.47%. 그릇 기본값은 제외했다. AR 요약 추가의 개선 근거가 없고 산술식은 확보율이 낮다. 대상 매칭에 사후 수동 검토가 포함되며 독립 검증이 아니다. 다음에는 음식·기준면에 대응하는 깊이·면적 추출과 산술식 실패 원인 개선을 우선한다([기록](docs/THREE_CASE_WEIGHT_2026-11-18.md)). 추가 호출은 하지 않는다.

- **목표**: 깊이 데이터 의존도를 낮추고 그릇 기준면 오류와 음식 높이 오차를 분리한다. 아래는 계획이며 구현 완료를 뜻하지 않는다.
- **근거**: 11/13 동일 105g 전제에서 211.4g → 펼친 후 499.5g. 면적은 186.0 → 184.8cm²로 비슷하나 특징점 높이는 1.80 → 4.29cm로 증가했다. 접시를 별도 인식하지 않고 음식 바깥 띠를 기준면으로 가정하므로 배경 혼입 가능성이 있다. 기준면 오류는 가설이다([평가 기록](docs/AR_WEIGHT_S23_2026-11-13.md)).
- **그릇 기본 깊이 활용**: 사용자 지시에 따라 그릇은 AI가 내부 자동 판별하고 사용자에게 선택·표시를 요구하지 않는다. 면적 치수 수집은 제외하고 임시 내부 깊이(밥그릇 5.8, 평면 접시 0.8, 국그릇 3.0, 깊은 접시 3.5cm)와 출처·판별 결과를 내부 기록한다. 테두리 AR 평면과의 연결은 구현·자동 테스트 완료이며 실측 검증 전이다. 내부 바닥은 평면 근사라 곡면 그릇에서 과대 오차가 남을 수 있다.
- **세 방식 비교**: ① 사진만 LLM에 제공하여 중량 추정 ② 같은 사진과 AR 거리·면적·출처·품질을 LLM에 제공하여 중량 추정 ③ 면적 × 평균 높이 × 식품군 밀도로 산술 계산. 그릇 정보 제공 전후를 별도로 비교한다. 순수 사진 기준선에는 AR·그릇 정보·정답 중량을 제공하지 않으며, 어떤 추정 방식에도 정답 중량은 입력하지 않는다. 현재 기기 높이 우선 경로를 최종 방식으로 확정하지 않는다.
- **평가**: 한 번에 한 종류의 음식. 특정 음식에 한정하지 않고 형태·쌓임·배치·그릇·촬영 조건을 바꾼다. 동일 제공량 자료는 보정/평가 분할을 섞지 않는다. 저울·자 실측, 윤곽·기준면·높이 출처를 남기고 MAE(g), 상대오차 중앙값, 결과 확보율, 반복 편차, 처리 시간·AI 호출량을 보고한다. 실패도 확보율에 포함한다.
- **순서와 범위**: W02 기준면 진단·그릇 정보 및 비교 설계·소규모 예비 비교 → W06 독립 평가 → 방식 선정과 오류 안내 개선. 배포·운영 전환(W08·W09)은 당분간 보류하고 현재 실행 계획에서 제외한다. 상세는 PROJECT_GUIDE 11장과 PROJECT_CHECKLIST를 따른다.
- **11/17 예비 결과**: 승인된 9회 비교에서 사진만 150/null/200g, AR 포함 및 그릇 기본 깊이 추가 각각 중량 0/3 확보. 그릇은 모두 평면 접시로 분류했지만 깊이 개념 혼동이 있어 개선 효과는 미확인. 다음에는 의심 높이를 빼고 거리·면적만 제공하는 조건을 분리한다([결과](docs/VESSEL_WEIGHT_PILOT_2026-11-17.md)). 추가 API 호출은 별도 실행 범위를 정한 뒤 진행한다.

## 현재 구현된 분석 구조 (문서 갱신 2026-11-17, 기기 높이 경로는 11/10 적용)

### AR 중량 = 위에서 본 면적 × 평균 높이 × DB 대분류 밀도 (`method=AREA_HEIGHT`)
1. **촬영** (`ArDiagnosticActivity`): 바로 위(기울기 10° 이내)에서 5초. 프레임마다 깊이·신뢰도·카메라 자세와 함께 **ARCore 특징점**(`point-cloud.f32le` 세계 좌표 m·신뢰도, `point-cloud-ids.i32le`)을 저장한다. 11/09 이전 기록에는 특징점 파일이 없다.
2. **윤곽** (`ar_weight_screen.dart` → 기기 `SamSegmenter`): 사용자가 사진에서 음식을 누르면(음식/제외 점, 최대 20개) MobileSAM이 그 점으로 마스크를 만든다(`segmentPoints`, `source=tap_sam`). 사진 인코딩은 촬영 직후 1회(`prepareSegment`, S23 약 1초), 누를 때마다 디코더만 돈다(약 0.05초). 여러 조각이면 2~3곳을 눌러야 전체가 잡힌다. 떨어진 조각은 조각마다 볼록 다각형(`SamGeometry.polygons`, 최대 30개)이라 빈틈이 면적에서 빠진다. 손으로 그리기(`food_region_screen.dart`)는 예비. **사용자가 "윤곽이 맞아요"를 누르거나 직접 그린 뒤에만 계산한다.**
   - AI 박스(`/ar/food-box`)는 쓰지 않는다. gpt-4o-mini가 사진 가운데의 둥근 좌표를 주는 경향이 있어 위치가 자주 틀렸다(M13, 11/10 S23 설탕 기록).
   - 모델: `mobile/android/app/src/main/assets/mobilesam/` (ONNX 2개 약 45MB는 Git 제외, `manifest.json`의 SHA-256로 첫 사용 시 검증 후 `files/models/mobilesam/`에 복사). 변환: `scripts/export_mobile_sam_android.py`. 전처리는 SamPredictor와 같다(긴 변 1024, 평균·표준편차 정규화, 오른쪽·아래 0 패딩).
3. **접시 종류·바닥·면적** (`ArVesselSelector` → `ArVessel.scale`): 촬영당 AI는 종류만 자동 판별하고 MobileSAM이 바깥 경계를 잡는다. 검사를 통과한 테두리 평면에서 저장 깊이(밥그릇 5.8/평면 접시 0.8/국그릇 3.0/깊은 접시 3.5cm)만큼 아래를 바닥으로 근사한다. 바닥까지 거리·카메라 내부 파라미터·음식 윤곽으로 면적을 구한다. 판별·경계·기준면이 부족하면 다른 기준면으로 전환하지 않고 중단한다.
4. **평균 높이** (`ArVessel.scale`): 음식 표면의 신뢰 깊이(20점·윤곽 30% 이상, `DEPTH`), 부족하면 음식 위 특징점(12점·8×8 영상 격자 4칸 이상, `FEATURE_POINTS`)에서 추정 바닥과의 높이 차를 평균한다. 1mm 이상 유효 높이만 `POST /api/v1/ar/preview`로 보내 산술 중량을 받는다. 높이를 못 구하면 중단하며 `/ar/height`를 호출하지 않는다. 접시 깊이는 대표값으로 실제 접시 실측이 아니고 정확도는 미검증이다.
   - **실측 검증 전에 사용자 결정으로 적용했다.** 기존 기록상 깊이 높이는 필요한 높이보다 2~13배 작았다(얇은 음식·유리 그릇은 중량 과소 가능). 11/13 특징점 높이에서도 큰 과대 오차가 확인되었으며 검증 완료로 취급하지 않는다. 저장 기록의 `heightMethod=DEPTH|FEATURE_POINTS|AI`로 방식별 오차를 모아 비교한다.
5. **저장** (`MealService.applyArMeasurement`): 서버가 `면적 × 높이 × 밀도`로 다시 계산하고 `heightMethod`·`heightSource`·`heightSampleCount`를 기록한다. 깊이 부피는 `depthVolumeMl`로 참고만 한다. 이전 `AR_VOLUME` 기록도 읽는다.
- 밀도: `DensityGroups`(밥 0.73, 면 0.59, 국 1.04, 반찬 0.70, 빵·과자 0.42, 견과 0.63, 음료 1.03, 소스 1.12, 미확인 0.73)
- 중량 오차의 가장 큰 원인은 **높이**다(AI 높이 과대·흔들림: 땅콩 필요 0.3~1.0cm, 응답 1.2~3.6cm). 덮인 비율 질문(108%)과 깊이 부피(89%)는 채택하지 않았다([AREA_OUTLINE_SENSITIVITY](docs/AREA_OUTLINE_SENSITIVITY_2026-11-09.md), [SEGMENTATION_OUTLINE](docs/SEGMENTATION_OUTLINE_2026-11-09.md)).

### 음식 인식 (일반 촬영·갤러리)
- 기기 Food-101 상위 3개 후보 → gpt-4o-mini가 음식명 결정(`OpenAiClient.analyze`, 프롬프트 `v4-category-names`) → 사용자 확인.
- Food-101 1순위 점수가 `app.food-recognition.min-top-score`(기본 0.6, 환경변수 `FOOD_RECOGNITION_MIN_TOP_SCORE`) 미만이면 그 사진의 후보를 프롬프트에서 빼고 "101종 밖일 가능성"을 안내한다(`FoodRecognitionEvidence.forPrompt`). 저장되는 `capture_info`에는 원래 후보가 남는다. 이것만으로 커피땅콩 오인식은 해결되지 않았다(2/15, [W01_CANDIDATE_FILTER](docs/W01_CANDIDATE_FILTER_2026-11-08.md)).
- 프롬프트 v4: 견과·과일·채소·버섯·해조·어패류처럼 비슷한 원재료는 종류가 확실하지 않으면 범주 이름('견과류')으로, 코팅·당·양념이 보이면 이름에 드러내게(커피땅콩) 한다. 조리된 요리는 구체적인 요리명.
- 일반 촬영의 API 중량은 기본값(사용자 수정 전제)이다. 피드백·챗봇은 API를 쓴다.

### 음식 검색 순서 (`FoodService.search` → `FoodCategoryService.fallback`)
1. 이름 정확 일치
2. 원재료 대표식품명 일치: 생것 우선. '말린·볶은·삶은…' 같은 상태 단어를 인식한다. 대분류가 겹치면 항목이 많은 쪽을 고른다.
3. 원재료 대분류 이름 일치: '견과류'·'견과' → 견과 및 종실류 전체 중앙값(`samplePolicy=RAW_MAJOR`, 대표식품별로 생것이 있으면 생것만). '및'으로 묶인 대분류는 단어별로 나누고 '기타'는 뺀다.
4. 음식 범주 추정(이름 끝 일치)
5. 이름 포함 검색
- 원재료로 연결된 음식은 결과 화면에 같은 대분류의 **종류 칩**(`GET /foods/kinds?foodId=`, 항목 수 순 최대 40개, 앱은 8개 + 더 보기)과 **코팅·가공 식품 검색**(`GET /foods?query=…&scope=processed`, 가공식품만 이름 포함)이 나온다. 칩을 누르면 음식명을 칩의 `query`로 바꿔 저장 시 같은 범주로 재계산된다.

## 자주 쓰는 명령
- 서버 테스트: `cd backend; mvn test` (결과 `backend/target/surefire-reports`)
- 서버 빌드·실행: `cd backend; mvn -q package -DskipTests` 후 PowerShell에서 `$env:OPENAI_API_KEY=[Environment]::GetEnvironmentVariable('OPENAI_API_KEY','User'); $env:OPENAI_MODEL='gpt-4o-mini'; java -jar target/foodify-backend-0.0.1-SNAPSHOT.jar --spring.profiles.active=local,demo`. backend 폴더에서 실행해야 H2 파일(`backend/data/foodify.mv.db`)을 이어 쓴다. 상세는 `docs/PROJECT_GUIDE.md` 9장.
  - 에이전트가 백그라운드로 띄운 서버는 **최대 2시간 뒤 자동 종료**된다. 오래 쓸 때는 사용자가 별도 PowerShell 창에서 실행한다.
  - 8080은 공유 자원이다. 재시작 전 사용 중인지 확인하고, 확인용 임시 서버는 `--server.port=8081 --app.worker-enabled=false`로 띄운 뒤 반드시 끈다(H2 파일 잠금).
- 앱 테스트·빌드: `cd mobile; flutter test; flutter build apk --debug --dart-define=API_BASE_URL=http://127.0.0.1:8080/api/v1` (flutter: `C:\flutter_windows_3.29.3-stable\flutter\bin\flutter.bat`). APK는 Food-101·MobileSAM 모델 포함 약 672MB.
- Kotlin 단위 테스트: `cd mobile/android; ./gradlew.bat :app:testDebugUnitTest --tests "*ArVolumeTest*" --tests "*SamGeometryTest*"` (결과: `mobile/build/app/test-results/testDebugUnitTest/`). `-q`로 오래 걸리면 `--console=plain`으로 백그라운드 실행.
- S23 설치: `C:\Users\DELL\AppData\Local\Android\Sdk\platform-tools\adb.exe -s R3CW20JY6JN install --user 0 -r mobile\build\app\outputs\flutter-apk\app-debug.apk` 후 `adb reverse tcp:8080 tcp:8080`. USB 재연결 후 reverse 다시 실행.
- AR 세션 꺼내기: `adb exec-out run-as com.example.foodify tar -C files/ar-diagnostics -cf - <세션ID> > data/private/ar/<새 폴더>/<세션ID>.tar` (Git Bash는 `MSYS_NO_PATHCONV=1`). 화면 캡처는 Git Bash의 `adb exec-out screencap -p > 파일`(PowerShell 리다이렉션은 PNG를 깨뜨린다).
- 로컬 API 확인: `/api/v1/foods` 등은 인증이 필요하다(`GET /foods?query=`). `@test.invalid` 테스트 계정으로 가입해서 쓴다. AI 엔드포인트는 AI 동의(`PUT /me/ai-consent`)도 필요하다(`/ar/preview`는 불필요). 한글 쿼리는 curl 대신 Python `urllib`로 보낸다. 첫 검색은 범주 색인 생성으로 1~2분 걸린다.
- Python: PATH에 없음. `C:\Users\DELL\.cache\codex-runtimes\codex-primary-runtime\dependencies\python\python.exe -X utf8` 사용. MobileSAM·Food-101 PC 실행은 `data/private/mobile-sam/python`·`data/private/food-classifier/python`을 `sys.path`에 넣는다(`scripts/compare_segmentation_outline.py` 참고). `onnx`·`onnxruntime`이 필요하면 스크래치 폴더에 `pip install --target`으로 설치하고 `sys.path` 끝에 붙인다(numpy 충돌 방지).

## 실험 스크립트 (11/08~11/10 추가, 결과는 `data/private/ar/<주제>-<날짜>/`)
- `compare_area_coverage_depth.py`: 덮인 비율 질문·깊이 부피의 윤곽 민감도(Kotlin 재생은 임시 단위 테스트)
- `compare_segmentation_outline.py`, `compare_segmentation_followup.py`: MobileSAM·GrabCut 윤곽, AI 박스 입력, 마스크 기준 높이 재질문
- `export_mobile_sam_android.py`: MobileSAM ONNX 변환
- 임시 코드(측정용 Kotlin 테스트·디버그 인텐트)는 쓰고 나서 지우고, 지운 뒤 `git diff`로 원래 파일이 그대로인지 확인한다.

## 규칙
- **모든 대답은 한국어로 한다.** 진행 안내, 결과 요약, 질문·선택지 문구까지 포함한다.
- `OPENAI_API_KEY`는 Windows 환경변수에 있다. 출력·파일 기록·커밋 금지.
- OpenAI 호출이 수십 회 이상인 실험은 호출 수·예상 비용을 먼저 알리고 승인받는다. AWS 자원 생성도 승인 필요.
- `data/private/`는 Git 제외 자료(AR 원본, API 응답, 평가 결과). 원본은 수정하지 않고 결과는 새 파일로 저장.
- 모델 파일(`assets/food101/*.onnx`, `assets/mobilesam/*.onnx`)은 Git에 올리지 않는다. `manifest.json`만 커밋한다.
- 공식 영양 데이터를 대신하는 가짜 값을 DB에 넣지 않는다. `volumeValidated`는 실측 검증 전 false 유지.
- 작업은 main 브랜치(`C:\Users\DELL\Desktop\Lectures\2026-02\Finalproject\Foodify`)에서만 한다. 별도 작업 브랜치를 만들지 않는다.
- 커밋은 사용자가 요청할 때만 한다. 커밋 전에 `git status`로 범위를 확인하고, 코드와 문서는 나눠서 커밋한다.
- 구현 전에 설계 세부를 사용자에게 묻는다(선택지 + 추천안). 음식별 설계보다 범주 단위 설계를 우선한다. 사용자가 "바로 진행"을 요청하면 기본값을 밝히고 진행하되, 기존 실험 결과가 반대 근거면 먼저 알린다.
- 새 실험은 날짜 붙은 문서(`docs/<주제>_<날짜>.md`, 목적 → 방법 → 결과 → 해석 → 결론 → 한계)로 쓰고 PROJECT_GUIDE 12장 목록에 한 줄 추가한다.
- 문서와 사용자 안내는 한국어로 작성한다.
