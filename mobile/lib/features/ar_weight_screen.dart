import 'dart:convert';
import 'dart:io';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import '../core/api.dart';
import '../core/ar_capabilities.dart';
import '../core/theme.dart';
import 'food_region_screen.dart';

/// Meal-flow AR weight (area × height, M12): capture → user taps the food and
/// MobileSAM cuts the outline on the device → user confirms → on-device plate
/// vessel type → stored internal depth + observed rim/food surface → mean height
/// and top-view area → grams = area × height × category density.
/// Missing vessel/geometry stops calculation; AI does not replace food height.
/// Returns the AREA_HEIGHT
/// measurement; the server recomputes the weight on save.
class ArWeightScreen extends StatefulWidget {
  const ArWeightScreen({
    super.key,
    required this.foodName,
    this.foodId,
    this.api,
  });
  final String foodName;
  final String? foodId;

  /// Server API for the height/weight preview; null = no weight preview.
  final Api? api;
  @override
  State<ArWeightScreen> createState() => _ArWeightScreenState();
}

class _ArWeightScreenState extends State<ArWeightScreen> {
  static const channel = MethodChannel('foodify/ar_research');
  Map<String, dynamic>? preview, foodRegion, baseRegion;

  /// Area × height result: on-device scale + server height/weight preview.
  Map<String, dynamic>? scale, height;
  Map<String, dynamic>? vesselReference;
  Map<String, dynamic>? vesselClassification;

  /// Member's registered vessels (GET /vessels), loaded once per screen.
  List<dynamic>? registeredVessels;
  String? vesselRegionKey;
  bool vesselAttempted = false;
  String heightError = '';
  String? framePath;
  String message = '';
  bool busy = false;

  Future<void> run(Future<void> Function() task) async {
    if (busy) return;
    setState(() {
      busy = true;
      message = '';
    });
    try {
      await task();
    } catch (e) {
      if (mounted) {
        setState(
          () => message = e is PlatformException
              ? e.message ?? e.code
              : e.toString(),
        );
      }
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  Future<void> capture() async {
    String? frame;
    try {
      final captured = await ArCapabilities.captureMeal(research: true);
      final path = captured?['path'];
      if (path is String) frame = File(path).parent.path;
    } catch (_) {
      // Export quality gate failed: fall back to the best frame of the newest session below.
    }
    frame ??= await bestFrameOfLatestSession();
    if (frame == null) {
      throw StateError('AR 촬영 자료를 확인하지 못했습니다. 밝은 곳에서 다시 촬영해 주세요.');
    }
    final data = Map<String, dynamic>.from(
      await channel.invokeMethod('prepare', {'framePath': frame}) as Map,
    );
    if (!mounted) return;
    setState(() {
      framePath = data['framePath'] as String;
      preview = data;
      foodRegion = null;
      baseRegion = null;
      vesselReference = null;
      vesselClassification = null;
      vesselRegionKey = null;
      vesselAttempted = false;
      scale = null;
      height = null;
      heightError = '';
      taps.clear();
      excludeMode = false;
      tapNote = '사진에서 음식을 눌러 주세요. 여러 조각이면 2~3곳을 누르면 전체가 잡힙니다.';
    });
    // Encode the photo for segmentation ahead of the first tap (about 1 s on the S23).
    channel.invokeMethod('prepareSegment', {'framePath': framePath}).catchError(
      (Object e) {
        debugPrint('MobileSAM prepare failed: $e');
        return null;
      },
    );
  }

  /// Tap points on the photo: [u, v, label], label 1 = food, 0 = not food.
  final List<List<num>> taps = [];
  bool excludeMode = false, segmenting = false;
  String tapNote = '';

  /// Each tap re-cuts the food with MobileSAM (all taps so far). The result is
  /// only a draft: volume waits until the user confirms it.
  Future<void> addTap(Offset position, Size size) async {
    if (busy || segmenting || preview == null) return;
    final u = (position.dx / size.width).clamp(0.0, 1.0);
    final v = (position.dy / size.height).clamp(0.0, 1.0);
    if (taps.length >= 20) {
      setState(() => tapNote = '점은 20개까지 찍을 수 있습니다. 점을 지우고 다시 눌러 주세요.');
      return;
    }
    setState(() => taps.add([u, v, excludeMode ? 0 : 1]));
    await segment();
  }

  Future<void> segment() async {
    if (!taps.any((t) => t[2] == 1)) {
      setState(() {
        foodRegion = null;
        scale = null;
        height = null;
        tapNote = '음식 부분을 한 곳 이상 눌러 주세요.';
      });
      return;
    }
    setState(() {
      segmenting = true;
      tapNote = '음식 경계를 따는 중…';
    });
    try {
      final cut = Map<String, dynamic>.from(
        await channel.invokeMethod('segmentPoints', {
              'framePath': framePath,
              'points': taps,
            })
            as Map,
      );
      if (!mounted) return;
      setState(() {
        foodRegion = {
          'schemaVersion': 1,
          'imageFingerprint': preview!['imageFingerprint'],
          'imageWidth': preview!['imageWidth'],
          'imageHeight': preview!['imageHeight'],
          'coordinateSpace': 'cpu_image_normalized',
          'frameFingerprint': preview!['frameFingerprint'],
          'foodPolygons': cut['foodPolygons'],
          'source': cut['source'],
          'reviewed': false,
          'volumeValidated': false,
        };
        scale = null;
        height = null;
        heightError = '';
        tapNote = tapResultNote(cut);
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        taps.removeLast();
        tapNote =
            '자르기 실패: ${e is PlatformException ? e.message ?? e.code : e}. 다른 곳을 누르거나 음식 영역을 직접 지정해 주세요.';
      });
    } finally {
      if (mounted) setState(() => segmenting = false);
    }
  }

  Future<void> undoTap() async {
    if (taps.isEmpty) return;
    setState(() => taps.removeLast());
    await segment();
  }

  void clearTaps() => setState(() {
    taps.clear();
    foodRegion = null;
    scale = null;
    height = null;
    tapNote = '사진에서 음식을 눌러 주세요. 여러 조각이면 2~3곳을 누르면 전체가 잡힙니다.';
  });

  /// Explains the cut after a tap.
  static String tapResultNote(Map<String, dynamic> cut) {
    final pieces = (cut['pieces'] as num? ?? 1).toInt();
    return '초록 선이 음식과 맞는지 확인해 주세요${pieces > 1 ? '(조각 $pieces개)' : ''}. '
        '빠진 조각이 있으면 그 조각을 더 누르고, 잘못 잡힌 곳은 "제외"를 켜고 누르세요.';
  }

  /// Volume is computed only for an outline the user confirmed or drew.
  bool get confirmed => foodRegion?['reviewed'] == true;

  Future<void> confirmRegion() async {
    setState(() {
      foodRegion = {...foodRegion!, 'reviewed': true};
    });
    await estimate();
  }

  Future<String?> bestFrameOfLatestSession() async {
    final sessions = (await channel.invokeMethod('sessions') as List)
        .map((e) => Map<String, dynamic>.from(e as Map))
        .toList();
    if (sessions.isEmpty) return null;
    final frames =
        (await channel.invokeMethod('frames', {'session': sessions.first['id']})
                as List)
            .map((e) => Map<String, dynamic>.from(e as Map))
            .toList();
    if (frames.isEmpty) return null;
    frames.sort(
      (a, b) => ((b['confidentFraction'] as num?) ?? 0).compareTo(
        (a['confidentFraction'] as num?) ?? 0,
      ),
    );
    return frames.first['path'] as String;
  }

  Future<void> editRegion(bool base) async {
    final data = await Navigator.push<Map<String, dynamic>>(
      context,
      MaterialPageRoute(
        builder: (_) => FoodRegionScreen(
          path: preview!['imagePath'] as String,
          initial: base ? baseRegion : foodRegion,
          title: base ? '접시 영역 지정' : '음식 영역 지정',
          guidance: base
              ? '음식을 포함한 평평한 접시 영역을 지정하세요. 음식 부분은 자동으로 제외됩니다.'
              : '${widget.foodName}의 테두리를 따라 점을 찍으세요.',
        ),
      ),
    );
    if (data != null && mounted) {
      setState(() {
        final value = data['clear'] == true ? null : data;
        if (base) {
          baseRegion = value;
        } else {
          foodRegion = value;
          taps.clear(); // a drawn outline replaces the tap cut
        }
      });
      // A drawn outline counts as confirmed (reviewed=true): recompute right away.
      if (confirmed) await estimate();
    }
  }

  Future<void> detectVessel() async {
    if (widget.api == null) return;
    final frame = framePath;
    if (!vesselAttempted) {
      vesselAttempted = true;
      try {
        final bytes = await File(preview!['imagePath'] as String).readAsBytes();
        final answer = Map<String, dynamic>.from(
          await widget.api!.request(
                'POST',
                '/ar/vessel',
                data: {
                  'foodName': widget.foodName,
                  'imageBase64': base64Encode(bytes),
                },
              )
              as Map,
        );
        if (!mounted || framePath != frame) return;
        vesselClassification = answer;
      } catch (e) {
        if (!mounted || framePath != frame) return;
        // A failed request (budget, network) is retried on the next calculation.
        vesselAttempted = false;
        vesselClassification = {
          'usable': false,
          'vesselType': 'unknown',
          'reason': 'classification_unavailable',
          'error': errorText(e),
        };
      }
    }
    if (!mounted || framePath != frame) return;
    final classification = vesselClassification ?? const <String, dynamic>{};
    // Registered vessels let the rim be measured even without a confident AI type.
    final hasRegistered = (registeredVessels ?? const []).isNotEmpty;
    if (classification['usable'] != true && !hasRegistered) {
      vesselReference = {
        ...classification,
        'usable': false,
        'rimPoints': const [],
      };
      return;
    }
    final key = '$frame|${jsonEncode(foodRegion?['foodPolygons'])}';
    if (vesselRegionKey == key) return;
    try {
      final boundary = Map<String, dynamic>.from(
        await channel.invokeMethod('segmentVessel', {
              'framePath': frame,
              'foodRegion': foodRegion,
            })
            as Map,
      );
      if (!mounted || framePath != frame) return;
      vesselReference = {
        ...classification,
        if (classification['usable'] != true) ...{
          'vesselType': 'unknown',
          'confidence': 'low',
        },
        ...boundary,
        'rimPoints': boundary['rimPoints'] ?? const [],
        'usable':
            boundary['found'] == true &&
            boundary['boundarySource'] == 'mobile_sam_outer_boundary',
      };
      vesselRegionKey = key;
    } catch (_) {
      if (mounted && framePath == frame) {
        vesselReference = {
          ...classification,
          'usable': false,
          'rimPoints': const [],
          'reason': 'segmentation_unavailable',
        };
      }
    }
  }

  Future<void> estimate() async {
    setState(() {
      scale = null;
      height = null;
      heightError = '';
    });
    if (registeredVessels == null && widget.api != null) {
      try {
        registeredVessels =
            await widget.api!.request('GET', '/vessels') as List;
      } catch (_) {
        registeredVessels = const []; // no list: category default depth
      }
    }
    if (!mounted) return;
    await detectVessel();
    if (!mounted) return;
    if (vesselReference?['usable'] != true) {
      final classified = vesselClassification?['usable'] == true;
      final boundaryTried = vesselReference?['found'] == false;
      final rejections = (vesselReference?['rejections'] as List?) ?? const [];
      setState(
        () => heightError = boundaryTried
            ? '그릇 경계를 찾지 못했습니다. 후보 ${vesselReference?['candidateCount'] ?? '-'}개 모두 검사 탈락:\n'
                  '${rejections.join('\n')}\n중량을 계산하지 않았습니다. 그릇 전체가 보이게, 그림자가 적은 곳에서 다시 촬영해 주세요.'
            : classified || (registeredVessels ?? const []).isNotEmpty
            ? '그릇 경계를 확인하지 못해 접시 깊이를 적용할 수 없습니다. 중량을 계산하지 않았습니다.'
            : vesselClassification?['error'] is String
            ? '그릇 종류 판별 요청 실패: ${vesselClassification!['error']} 중량을 계산하지 않았습니다. 잠시 후 ③을 다시 눌러 주세요.'
            : '그릇 종류를 확실히 확인하지 못해 접시 깊이를 정할 수 없습니다. 그릇 전체가 보이게 다시 촬영해 주세요.',
      );
      return;
    }
    final region = {
      'framePath': framePath,
      'foodName': widget.foodName,
      'registeredVessels': registeredVessels ?? const [],
      'foodRegion': foodRegion,
      'baseRegion': baseRegion,
      if (vesselReference != null) 'vesselReference': vesselReference,
    };
    final measured = Map<String, dynamic>.from(
      await channel.invokeMethod('scale', region) as Map,
    );
    if (!mounted) return;
    if ((measured['vesselReference'] as Map?)?['applied'] != true) {
      setState(
        () => heightError =
            '접시 깊이를 적용한 바닥 위치를 확인하지 못했습니다. 다른 기준면으로 대신 계산하지 않습니다.',
      );
      return;
    }
    setState(() => scale = measured);
    final measuredHeight = measured['measuredHeightCm'];
    if (measuredHeight is! num ||
        !measuredHeight.isFinite ||
        measuredHeight <= 0) {
      setState(
        () => heightError =
            '접시 깊이로 바닥 위치는 추정했지만 음식 표면의 높이를 확보하지 못했습니다. 음식 높이와 중량을 임의로 추정하지 않았습니다.',
      );
      return;
    }
    final api = widget.api;
    if (api == null) {
      setState(() => heightError = '서버에 연결되지 않아 밀도와 중량을 계산할 수 없습니다.');
      return;
    }
    // The vessel depth locates the bottom; AR samples locate the food surface.
    // /ar/preview is arithmetic only. Never request an LLM height as a fallback.
    try {
      final answer = Map<String, dynamic>.from(
        await api.request(
              'POST',
              '/ar/preview',
              data: {
                'foodName': widget.foodName,
                'foodId': widget.foodId ?? '',
                'areaCm2': measured['areaCm2'],
                'heightCm': measuredHeight,
                'distanceMm': measured['distanceMm'],
              },
            )
            as Map,
      );
      answer['heightMethod'] = measured['measuredHeightSource'];
      answer['heightSampleCount'] = measured['measuredHeightSamples'];
      if (mounted) setState(() => height = answer);
    } catch (e) {
      debugPrint('AR preview request failed: $e');
      if (mounted) {
        setState(() => heightError = '예상 중량 계산 실패: ${errorText(e)}');
      }
    }
  }

  /// Explains a distance taken from ARCore feature points instead of plate depth (white bowls/desks).
  static String? distanceSourceNote(Object? source) => switch (source) {
    'feature_points_plate' => '접시 면 깊이가 부족해 주변 특징점으로 거리를 쟀습니다.',
    'feature_points_food' =>
      '음식 위 특징점으로 거리를 쟀습니다. 음식 윗면 기준이라 면적이 조금 작게 나올 수 있습니다.',
    'multiview_rim_default_depth' =>
      '여러 사진으로 접시 기준면을 복원하고 그릇 종류별 기본 깊이로 바닥을 추정했습니다.',
    'multiview_rim_registered_depth' =>
      '여러 사진으로 접시 기준면을 복원하고 등록한 그릇의 측정 깊이로 바닥을 추정했습니다.',
    'vessel_rim_registered_depth' => '등록한 그릇의 측정 깊이로 바닥을 추정했습니다.',
    _ => null,
  };

  /// Surface observations are relative to a bottom estimated from category depth.
  String heightLabel(Map<String, dynamic> h) => switch (h['heightMethod']) {
    'DEPTH' =>
      '접시 깊이 기준 평균 높이 ${fixed(h['heightCm'], 2)} cm (표면 깊이 ${h['heightSampleCount'] ?? '-'}점)',
    'FEATURE_POINTS' =>
      '접시 깊이 기준 평균 높이 ${fixed(h['heightCm'], 2)} cm (표면 특징점 ${h['heightSampleCount'] ?? '-'}개)',
    'MULTIVIEW' =>
      '접시 깊이 기준 평균 높이 ${fixed(h['heightCm'], 2)} cm (사진 복원점 ${h['heightSampleCount'] ?? '-'}개)',
    _ => '평균 높이 ${fixed(h['heightCm'], 2)} cm',
  };

  String fixed(Object? value, int digits) =>
      value is num ? value.toStringAsFixed(digits) : '-';

  int get step => preview == null
      ? 0
      : !confirmed
      ? 1
      : 2;

  @override
  Widget build(BuildContext context) => Scaffold(
    appBar: AppBar(title: const Text('AR 중량 측정')),
    body: ListView(
      padding: const EdgeInsets.fromLTRB(16, 12, 16, 32),
      children: [
        Text(widget.foodName, style: Theme.of(context).textTheme.titleLarge),
        const SizedBox(height: 12),
        StepBar(step: step),
        const SizedBox(height: 12),
        Text(switch (step) {
          0 => '그릇 전체가 보이게 바로 위에서, 5초 동안 휴대폰을 좌우로 천천히 움직이며 찍어 주세요.',
          1 => '사진에서 음식을 누르면 윤곽이 잡혀요. 흩어진 음식은 2~3곳을 눌러 주세요.',
          _ => '위에서 본 면적 × 평균 높이 × 음식 밀도로 계산한 실험값이에요.',
        }, style: Theme.of(context).textTheme.bodySmall),
        if (busy) ...[
          const SizedBox(height: 8),
          const LinearProgressIndicator(),
        ],
        if (message.isNotEmpty) ProblemBox(text: message),
        const SizedBox(height: 12),
        FilledButton.icon(
          onPressed: busy ? null : () => run(capture),
          icon: const Icon(Icons.camera_alt),
          label: Text(preview == null ? '① AR 촬영' : '① 다시 촬영'),
        ),
        if (preview != null) ...[
          const SizedBox(height: 12),
          ClipRRect(
            borderRadius: BorderRadius.circular(16),
            child: AspectRatio(
              aspectRatio:
                  ((preview!['imageWidth'] as num?) ?? 4) /
                  ((preview!['imageHeight'] as num?) ?? 3),
              child: LayoutBuilder(
                builder: (context, box) => GestureDetector(
                  key: const ValueKey('ar-photo-tap'),
                  onTapUp: (d) => addTap(d.localPosition, box.biggest),
                  child: Stack(
                    fit: StackFit.expand,
                    children: [
                      Image.file(
                        File(preview!['imagePath'] as String),
                        fit: BoxFit.fill,
                      ),
                      CustomPaint(
                        painter: _RegionPainter(
                          foodRegion?['foodPolygons'] as List? ?? const [],
                          taps: List.of(taps),
                        ),
                      ),
                      if (segmenting)
                        const Center(child: CircularProgressIndicator()),
                    ],
                  ),
                ),
              ),
            ),
          ),
          const SizedBox(height: 8),
          Wrap(
            spacing: 8,
            runSpacing: 4,
            crossAxisAlignment: WrapCrossAlignment.center,
            children: [
              SegmentedButton<bool>(
                showSelectedIcon: false,
                segments: const [
                  ButtonSegment(
                    value: false,
                    label: Text('음식'),
                    icon: Icon(Icons.add_circle_outline),
                  ),
                  ButtonSegment(
                    value: true,
                    label: Text('제외'),
                    icon: Icon(Icons.remove_circle_outline),
                  ),
                ],
                selected: {excludeMode},
                onSelectionChanged: (v) =>
                    setState(() => excludeMode = v.first),
              ),
              TextButton(
                onPressed: busy || segmenting || taps.isEmpty ? null : undoTap,
                child: const Text('마지막 점 취소'),
              ),
              TextButton(
                onPressed: busy || segmenting || taps.isEmpty
                    ? null
                    : clearTaps,
                child: const Text('점 모두 지우기'),
              ),
            ],
          ),
          if (tapNote.isNotEmpty)
            Padding(
              padding: const EdgeInsets.symmetric(vertical: 4),
              child: Text(
                tapNote,
                style: Theme.of(context).textTheme.bodySmall,
              ),
            ),
          const SizedBox(height: 8),
          if (foodRegion != null && !confirmed)
            FilledButton.icon(
              onPressed: busy ? null : () => run(confirmRegion),
              icon: const Icon(Icons.check),
              label: const Text('윤곽이 맞아요 (중량 계산)'),
            ),
          if (confirmed)
            const Padding(
              padding: EdgeInsets.only(bottom: 8),
              child: Row(
                children: [
                  Icon(
                    Icons.check_circle,
                    color: FoodifyColors.green,
                    size: 18,
                  ),
                  SizedBox(width: 6),
                  Text(
                    '음식 윤곽 확인됨',
                    style: TextStyle(
                      color: FoodifyColors.green,
                      fontWeight: FontWeight.w600,
                    ),
                  ),
                ],
              ),
            ),
          Row(
            children: [
              Expanded(
                child: OutlinedButton(
                  onPressed: busy ? null : () => run(() => editRegion(false)),
                  child: Text(
                    foodRegion == null ? '② 음식 영역 직접 지정' : '② 음식 영역 직접 수정',
                  ),
                ),
              ),
              const SizedBox(width: 8),
              Expanded(
                child: FilledButton.tonal(
                  style: FilledButton.styleFrom(
                    minimumSize: const Size.fromHeight(50),
                  ),
                  onPressed: busy || !confirmed ? null : () => run(estimate),
                  child: const Text('③ 중량 다시 계산'),
                ),
              ),
            ],
          ),
        ],
        if (busy && confirmed && scale != null && height == null)
          const Padding(
            padding: EdgeInsets.only(top: 12),
            child: Text('예상 중량을 계산하는 중…'),
          ),
        if (heightError.isNotEmpty) ProblemBox(text: heightError),
        if (scale != null || height != null) ...[
          const SizedBox(height: 12),
          Card(
            child: Padding(
              padding: const EdgeInsets.all(18),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  if (height != null) ...[
                    Text('예상 중량', style: Theme.of(context).textTheme.bodySmall),
                    Text(
                      '예상 중량: ${fixed(height!['grams'], 1)} g',
                      style: Theme.of(context).textTheme.headlineSmall
                          ?.copyWith(fontWeight: FontWeight.w800),
                    ),
                    const SizedBox(height: 6),
                    Text(
                      '면적 ${fixed(height!['areaCm2'], 1)} cm² × ${heightLabel(height!)} '
                      '= ${fixed(height!['volumeMl'], 1)} mL × ${height!['densityGroupLabel']} 밀도 ${height!['densityGPerMl']} g/mL'
                      '${height!['majorCategory'] == null ? '' : ' (DB 분류: ${height!['majorCategory']})'}',
                      style: Theme.of(context).textTheme.bodySmall,
                    ),
                    const SizedBox(height: 10),
                  ],
                  if (scale != null) ...[
                    Text(
                      ArWeightScreenNotes.vesselNote(
                        scale!['vesselReference'] as Map?,
                      ),
                      style: const TextStyle(fontWeight: FontWeight.w600),
                    ),
                    Text(
                      '음식 면적 ${fixed(scale!['areaCm2'], 1)} cm² · 접시까지 ${fixed((scale!['distanceMm'] as num?)?.toDouble() == null ? null : (scale!['distanceMm'] as num) / 10, 1)} cm',
                      style: Theme.of(context).textTheme.bodySmall,
                    ),
                    if (distanceSourceNote(scale!['distanceSource'])
                        case final note?)
                      Text(note, style: Theme.of(context).textTheme.bodySmall),
                  ],
                  if (height != null) ...[
                    const SizedBox(height: 14),
                    FilledButton(
                      onPressed: busy
                          ? null
                          : () => Navigator.pop(context, {
                              'method': 'AREA_HEIGHT',
                              'areaCm2': height!['areaCm2'],
                              'heightCm': height!['heightCm'],
                              'heightSamples':
                                  height!['heightSamples'] ?? const [],
                              'heightMethod': height!['heightMethod'] ?? 'AI',
                              if (height!['heightSampleCount'] is int)
                                'heightSampleCount':
                                    height!['heightSampleCount'],
                              'distanceMm': height!['distanceMm'],
                              if (scale?['vesselReference'] != null)
                                'vesselReference': scale!['vesselReference'],
                              'qualityHold':
                                  (scale?['vesselReference']
                                      as Map?)?['applied'] ==
                                  true,
                              'holdReasons':
                                  (scale?['vesselReference']
                                          as Map?)?['applied'] ==
                                      true
                                  ? [
                                      (scale?['vesselReference']
                                                  as Map?)?['registeredVesselId'] !=
                                              null
                                          ? '등록 그릇의 측정 깊이로 바닥을 근사한 미검증 측정값'
                                          : '기본 깊이로 기준면을 근사한 미검증 측정값',
                                    ]
                                  : const <String>[],
                            }),
                      child: const Text('이 중량 적용'),
                    ),
                  ],
                ],
              ),
            ),
          ),
        ],
      ],
    ),
  );
}

/// 촬영 → 윤곽 → 결과 progress.
class StepBar extends StatelessWidget {
  const StepBar({super.key, required this.step});
  final int step;
  @override
  Widget build(BuildContext context) => Row(
    children: [
      for (final (i, label) in const ['촬영', '음식 윤곽', '결과'].indexed) ...[
        if (i > 0)
          Expanded(
            child: Container(
              height: 2,
              color: i <= step ? FoodifyColors.green : FoodifyColors.line,
            ),
          ),
        Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            CircleAvatar(
              radius: 13,
              backgroundColor: i <= step
                  ? FoodifyColors.green
                  : FoodifyColors.line,
              foregroundColor: i <= step ? Colors.white : FoodifyColors.muted,
              child: i < step
                  ? const Icon(Icons.check, size: 16)
                  : Text(
                      '${i + 1}',
                      style: const TextStyle(
                        fontSize: 12,
                        fontWeight: FontWeight.w700,
                      ),
                    ),
            ),
            const SizedBox(height: 4),
            Text(
              label,
              style: TextStyle(
                fontSize: 12,
                fontWeight: i == step ? FontWeight.w700 : FontWeight.w400,
                color: i <= step ? FoodifyColors.ink : FoodifyColors.muted,
              ),
            ),
          ],
        ),
      ],
    ],
  );
}

/// A measurement failure: one-line summary and what to do, full detail folded.
class ProblemBox extends StatelessWidget {
  const ProblemBox({super.key, required this.text});
  final String text;

  static (String, String?) summary(String text) {
    final code = RegExp(r'\[([A-Z_]+)\]').firstMatch(text)?.group(1);
    const retake = '그릇 전체가 보이게, 휴대폰을 좌우로 천천히 움직이며 다시 촬영해 주세요.';
    return switch (code) {
      'AR_AND_MULTIVIEW_FAILED' ||
      'NO_VALID_CANDIDATE' ||
      'RIM_POINT_COUNT' ||
      'RIM_POINT_SPREAD' ||
      'RIM_PLANE_QUALITY' ||
      'RIM_PLANE_SPREAD' ||
      'RIM_PLANE_FIT' ||
      'MULTIVIEW_PLANE_STABILITY' => ('그릇 테두리 높이를 재지 못했어요.', retake),
      'REGISTERED_NO_MATCH' => (
        '그릇 종류를 확인하지 못했고 등록한 그릇과도 맞지 않아요.',
        '내 그릇에 등록했는지 확인하거나 다시 촬영해 주세요.',
      ),
      'FOOD_OUTSIDE_RIM' => ('음식 윤곽이 그릇 밖으로 나갔어요.', '음식 윤곽을 다시 잡아 주세요.'),
      'FOOD_BELOW_BOTTOM' => (
        '추정한 그릇 바닥이 실제와 맞지 않아요.',
        '내 그릇에 이 그릇을 등록하면 정확해져요.',
      ),
      'AR_TRACKING' => ('촬영 중 위치 추적이 끊겼어요.', retake),
      'RIM_SHAPE' ||
      'RIM_AREA' ||
      'RIM_CONVEXITY' ||
      'RIM_COORDINATES' => ('그릇 경계 모양을 확인하지 못했어요.', retake),
      'VESSEL_DISTANCE' => (
        '측정 거리가 범위를 벗어났어요.',
        '그릇에서 30~60cm 거리에서 다시 촬영해 주세요.',
      ),
      _ => (text.split('\n').first, null),
    };
  }

  @override
  Widget build(BuildContext context) {
    final (title, hint) = summary(text);
    final hasDetail = text.trim() != title.trim();
    return Container(
      margin: const EdgeInsets.only(top: 12),
      padding: const EdgeInsets.fromLTRB(14, 12, 14, 4),
      decoration: BoxDecoration(
        color: FoodifyColors.badSoft,
        borderRadius: BorderRadius.circular(14),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              const Icon(
                Icons.error_outline,
                color: FoodifyColors.bad,
                size: 20,
              ),
              const SizedBox(width: 8),
              Expanded(
                child: Text(
                  title,
                  style: const TextStyle(
                    color: FoodifyColors.bad,
                    fontWeight: FontWeight.w700,
                  ),
                ),
              ),
            ],
          ),
          if (hint != null)
            Padding(
              padding: const EdgeInsets.only(left: 28, top: 4),
              child: Text(hint),
            ),
          if (hasDetail)
            ExpansionTile(
              tilePadding: const EdgeInsets.only(left: 28),
              dense: true,
              title: const Text('자세히 보기', style: TextStyle(fontSize: 13)),
              childrenPadding: const EdgeInsets.only(left: 28, bottom: 10),
              expandedCrossAxisAlignment: CrossAxisAlignment.start,
              children: [
                SelectableText(
                  text,
                  style: Theme.of(context).textTheme.bodySmall,
                ),
              ],
            )
          else
            const SizedBox(height: 8),
        ],
      ),
    );
  }
}

/// Draws the food outline (image-normalized polygons) over the AR photo.
class _RegionPainter extends CustomPainter {
  _RegionPainter(this.polygons, {this.taps = const []});
  final List polygons;

  /// Tap points [u, v, label]: red = food, blue = not food.
  final List<List<num>> taps;
  @override
  void paint(Canvas canvas, Size size) {
    for (final t in taps) {
      final center = Offset(t[0] * size.width, t[1] * size.height);
      canvas
        ..drawCircle(center, 7, Paint()..color = Colors.white)
        ..drawCircle(
          center,
          5,
          Paint()..color = t[2] == 1 ? Colors.redAccent : Colors.blueAccent,
        );
    }
    final stroke = Paint()
      ..color = Colors.greenAccent
      ..style = PaintingStyle.stroke
      ..strokeWidth = 2.5;
    final fill = Paint()..color = Colors.greenAccent.withValues(alpha: 0.18);
    for (final polygon in polygons) {
      final points = [
        for (final p in polygon as List)
          Offset(
            ((p as List)[0] as num).toDouble() * size.width,
            (p[1] as num).toDouble() * size.height,
          ),
      ];
      if (points.length < 3) continue;
      final path = Path()..addPolygon(points, true);
      canvas
        ..drawPath(path, fill)
        ..drawPath(path, stroke);
    }
  }

  @override
  bool shouldRepaint(_RegionPainter old) =>
      old.polygons != polygons ||
      old.taps.length != taps.length ||
      old.taps != taps;
}

/// Text helpers of the AR weight screen (kept public for tests).
class ArWeightScreenNotes {
  /// Which depth located the bottom: a registered vessel or the category default.
  static String vesselNote(Map? ref) {
    if (ref == null) return '';
    final depth = ref['internalDepthCm'];
    final depthText = depth is num ? '${depth.toStringAsFixed(1)} cm' : '-';
    if (ref['registeredVesselName'] != null) {
      return '내 그릇: ${ref['registeredVesselName']} (측정 깊이 $depthText)';
    }
    final reason = (ref['registeredMatch'] as Map?)?['reason'];
    final why = switch (reason) {
      'no_registered_vessels' => '등록된 그릇 없음',
      'no_size_match' => '크기가 맞는 등록 그릇 없음',
      'appearance_mismatch' => '테두리 색이 맞는 등록 그릇 없음',
      'ambiguous' => '비슷한 등록 그릇이 여러 개',
      _ => null,
    };
    return '그릇 종류별 기본 깊이 $depthText 사용${why == null ? '' : ' ($why)'} · 대략값';
  }
}
