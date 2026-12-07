import 'dart:io';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import '../core/api.dart';
import '../core/ar_capabilities.dart';

/// "내 그릇": vessels scanned empty once. Their measured inner depth replaces
/// the category default when a meal photo matches (rim size + rim colour).
class VesselListScreen extends ConsumerStatefulWidget {
  const VesselListScreen({super.key});
  @override
  ConsumerState<VesselListScreen> createState() => _VesselListState();
}

class _VesselListState extends ConsumerState<VesselListScreen> {
  List<Map<String, dynamic>>? vessels;
  String error = '';

  @override
  void initState() {
    super.initState();
    load();
  }

  Future<void> load() async {
    try {
      final list =
          await ref.read(apiProvider).request('GET', '/vessels') as List;
      if (mounted) {
        setState(() {
          vessels = [for (final v in list) Map<String, dynamic>.from(v as Map)];
          error = '';
        });
      }
    } catch (e) {
      if (mounted) setState(() => error = errorText(e));
    }
  }

  Future<void> remove(Map<String, dynamic> v) async {
    final ok = await showDialog<bool>(
      context: context,
      builder: (c) => AlertDialog(
        title: Text('"${v['name']}"을 삭제할까요?'),
        content: const Text('이후 이 그릇은 그릇 종류별 기본 깊이로 계산됩니다.'),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(c, false),
            child: const Text('취소'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(c, true),
            child: const Text('삭제'),
          ),
        ],
      ),
    );
    if (ok != true) return;
    try {
      await ref.read(apiProvider).request('DELETE', '/vessels/${v['id']}');
      await load();
    } catch (e) {
      if (mounted) setState(() => error = errorText(e));
    }
  }

  @override
  Widget build(BuildContext context) => Scaffold(
    appBar: AppBar(title: const Text('내 그릇')),
    floatingActionButton: FloatingActionButton.extended(
      onPressed: () async {
        final saved = await Navigator.push<bool>(
          context,
          MaterialPageRoute(builder: (_) => const VesselScanScreen()),
        );
        if (saved == true) await load();
      },
      icon: const Icon(Icons.add),
      label: const Text('빈 그릇 등록'),
    ),
    body: ListView(
      padding: const EdgeInsets.all(16),
      children: [
        const Text(
          '자주 쓰는 그릇을 비어 있을 때 한 번 촬영하면 안쪽 깊이를 재서 저장합니다. '
          '음식을 담아 AR로 촬영할 때 크기와 테두리 색이 맞으면 저장한 깊이로 중량을 계산하고, '
          '맞는 그릇이 없으면 그릇 종류별 기본값을 씁니다(실측 검증 전 실험 기능).',
        ),
        const SizedBox(height: 12),
        if (error.isNotEmpty)
          Text(error, style: const TextStyle(color: Colors.red)),
        if (vessels == null && error.isEmpty) const LinearProgressIndicator(),
        if (vessels != null && vessels!.isEmpty) const Text('등록된 그릇이 없습니다.'),
        for (final v in vessels ?? const <Map<String, dynamic>>[])
          Card(
            child: ListTile(
              leading: const Icon(Icons.rice_bowl_outlined),
              title: Text('${v['name']}'),
              subtitle: Text(
                '안쪽 깊이 ${cm(v['depthMm'])} cm · 테두리 지름 약 ${cm(v['diameterMm'])} cm',
              ),
              trailing: IconButton(
                tooltip: '삭제',
                icon: const Icon(Icons.delete_outline),
                onPressed: () => remove(v),
              ),
            ),
          ),
      ],
    ),
  );
}

String cm(Object? mm) => mm is num ? (mm / 10).toStringAsFixed(1) : '-';

/// Capture the empty vessel → tap inside it → on-device depth scan → name → save.
class VesselScanScreen extends ConsumerStatefulWidget {
  const VesselScanScreen({super.key});
  @override
  ConsumerState<VesselScanScreen> createState() => _VesselScanState();
}

class _VesselScanState extends ConsumerState<VesselScanScreen> {
  static const channel = MethodChannel('foodify/ar_research');
  Map<String, dynamic>? preview, scan;
  List<num>? tap;
  bool busy = false;
  String message = '';
  final name = TextEditingController();

  @override
  void dispose() {
    name.dispose();
    super.dispose();
  }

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
              : errorText(e),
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
      // Quality gate failed: use the newest session's first frame below.
    }
    if (frame == null) {
      final sessions = await channel.invokeMethod('sessions') as List;
      if (sessions.isNotEmpty) {
        final frames =
            await channel.invokeMethod('frames', {
                  'session': (sessions.first as Map)['id'],
                })
                as List;
        if (frames.isNotEmpty) frame = (frames.first as Map)['path'] as String;
      }
    }
    if (frame == null) throw StateError('촬영 자료를 확인하지 못했습니다. 다시 촬영해 주세요.');
    final data = Map<String, dynamic>.from(
      await channel.invokeMethod('prepare', {'framePath': frame}) as Map,
    );
    if (!mounted) return;
    setState(() {
      preview = data;
      scan = null;
      tap = null;
    });
    channel
        .invokeMethod('prepareSegment', {'framePath': data['framePath']})
        .catchError((Object e) => null);
  }

  Future<void> measure(Offset position, Size size) async {
    if (busy || preview == null) return;
    final point = [
      (position.dx / size.width).clamp(0.0, 1.0),
      (position.dy / size.height).clamp(0.0, 1.0),
    ];
    setState(() {
      tap = point;
      scan = null;
    });
    await run(() async {
      final result = Map<String, dynamic>.from(
        await channel.invokeMethod('scanVessel', {
              'framePath': preview!['framePath'],
              'tap': point,
            })
            as Map,
      );
      if (mounted) setState(() => scan = result);
    });
  }

  Future<void> save() async {
    final s = scan!;
    await ref
        .read(apiProvider)
        .request(
          'POST',
          '/vessels',
          data: {
            'name': name.text.trim(),
            'depthMm': s['depthMm'],
            'diameterMm': s['diameterMm'],
            'appearance': s['appearance'],
            'evidence': {
              for (final k in const [
                'floorPoints',
                'floorSpreadMm',
                'rimSamples',
                'rimSupportedSectors',
                'rimRmseMm',
                'rimInliers',
                'rimTiltDegrees',
                'rimMethod',
                'contourEvidence',
              ])
                k: s[k],
            },
          },
        );
    if (mounted) Navigator.pop(context, true);
  }

  @override
  Widget build(BuildContext context) => Scaffold(
    appBar: AppBar(title: const Text('빈 그릇 등록')),
    body: ListView(
      padding: const EdgeInsets.all(16),
      children: [
        const Text(
          '빈 그릇을 화면 가운데에 두고 바로 위에서 촬영하세요. 5초 동안 휴대폰을 좌우로 10cm 정도 천천히 움직여야 깊이를 잴 수 있습니다. '
          '촬영 후 사진에서 그릇 안쪽을 한 번 누르세요.',
        ),
        const SizedBox(height: 8),
        if (busy) const LinearProgressIndicator(),
        if (message.isNotEmpty)
          Padding(
            padding: const EdgeInsets.symmetric(vertical: 8),
            child: Text(message, style: const TextStyle(color: Colors.red)),
          ),
        FilledButton.icon(
          onPressed: busy ? null : () => run(capture),
          icon: const Icon(Icons.camera_alt),
          label: Text(preview == null ? '① 빈 그릇 촬영' : '① 다시 촬영'),
        ),
        if (preview != null) ...[
          const SizedBox(height: 8),
          SizedBox(
            height: 300,
            child: Center(
              child: AspectRatio(
                aspectRatio:
                    ((preview!['imageWidth'] as num?) ?? 4) /
                    ((preview!['imageHeight'] as num?) ?? 3),
                child: LayoutBuilder(
                  builder: (context, box) => GestureDetector(
                    key: const ValueKey('vessel-photo-tap'),
                    onTapUp: (d) => measure(d.localPosition, box.biggest),
                    child: Stack(
                      fit: StackFit.expand,
                      children: [
                        Image.file(
                          File(preview!['imagePath'] as String),
                          fit: BoxFit.fill,
                        ),
                        CustomPaint(
                          painter: _RimPainter(
                            scan?['rimPoints'] as List? ?? const [],
                            tap,
                          ),
                        ),
                      ],
                    ),
                  ),
                ),
              ),
            ),
          ),
          Text(
            scan == null
                ? '② 사진에서 그릇 안쪽을 누르세요. 깊이를 재는 데 몇 초 걸립니다.'
                : '초록 선이 그릇 테두리와 맞는지 확인하세요. 다르면 그릇 안쪽 다른 곳을 다시 누르세요.',
          ),
        ],
        if (scan != null) ...[
          const SizedBox(height: 8),
          Text(
            '안쪽 깊이 ${cm(scan!['depthMm'])} cm · 테두리 지름 약 ${cm(scan!['diameterMm'])} cm',
            style: Theme.of(context).textTheme.titleMedium,
          ),
          Text(
            '바닥 복원점 ${scan!['floorPoints']}개 · '
            '${scan!['rimMethod'] == 'circle_contour_pose_v1' ? '원형 윤곽 기준면' : '테두리 ${scan!['rimSupportedSectors']}/12구간'}'
            '${scan!['appearance'] == null ? ' · 테두리 색 정보 없음(크기로만 구분)' : ''}',
            style: const TextStyle(fontSize: 12),
          ),
          const SizedBox(height: 8),
          TextField(
            controller: name,
            maxLength: 40,
            decoration: const InputDecoration(labelText: '그릇 이름 (예: 꽃무늬 국그릇)'),
            onChanged: (_) => setState(() {}),
          ),
          FilledButton(
            onPressed: busy || name.text.trim().isEmpty
                ? null
                : () => run(save),
            child: const Text('③ 이 그릇 저장'),
          ),
        ],
      ],
    ),
  );
}

class _RimPainter extends CustomPainter {
  _RimPainter(this.rim, this.tap);
  final List rim;
  final List<num>? tap;
  @override
  void paint(Canvas canvas, Size size) {
    if (tap != null) {
      final c = Offset(tap![0] * size.width, tap![1] * size.height);
      canvas
        ..drawCircle(c, 7, Paint()..color = Colors.white)
        ..drawCircle(c, 5, Paint()..color = Colors.redAccent);
    }
    final points = [
      for (final p in rim)
        Offset(
          ((p as List)[0] as num).toDouble() * size.width,
          (p[1] as num).toDouble() * size.height,
        ),
    ];
    if (points.length < 3) return;
    canvas.drawPath(
      Path()..addPolygon(points, true),
      Paint()
        ..color = Colors.greenAccent
        ..style = PaintingStyle.stroke
        ..strokeWidth = 2.5,
    );
  }

  @override
  bool shouldRepaint(_RimPainter old) => old.rim != rim || old.tap != tap;
}
