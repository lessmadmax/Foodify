// Reads only AR diagnostic fields from an already running Flutter debug app.
// Usage: dart capture_ar_debug_state.dart <forwarded-vm-url> <new-output.json>
import 'dart:async';
import 'dart:convert';
import 'dart:io';

Future<void> main(List<String> args) async {
  final output = File(args[1]);
  if (output.existsSync()) throw StateError('Output already exists');
  final uri = Uri.parse(args[0]);
  final socket = await WebSocket.connect(
    uri.replace(scheme: 'ws', path: '${uri.path}ws').toString(),
  );
  var sequence = 0;
  final pending = <String, Completer<Map<String, dynamic>>>{};
  final subscription = socket.listen((raw) {
    final message = jsonDecode(raw as String) as Map<String, dynamic>;
    final request = pending.remove(message['id']);
    if (request != null) {
      if (message.containsKey('error')) {
        request.completeError(StateError('${message['error']}'));
      } else {
        request.complete(Map<String, dynamic>.from(message['result'] as Map));
      }
    }
  });
  Future<Map<String, dynamic>> rpc(
    String method, [
    Map<String, dynamic> params = const {},
  ]) {
    final id = '${++sequence}';
    final completer = Completer<Map<String, dynamic>>();
    pending[id] = completer;
    socket.add(
      jsonEncode({
        'jsonrpc': '2.0',
        'id': id,
        'method': method,
        'params': params,
      }),
    );
    return completer.future.timeout(const Duration(seconds: 20));
  }

  try {
    final vm = await rpc('getVM');
    for (final isolateRef in vm['isolates'] as List) {
      final isolateId = isolateRef['id'];
      final isolate = await rpc('getIsolate', {'isolateId': isolateId});
      for (final libraryRef in isolate['libraries'] as List) {
        if (!(libraryRef['uri'] as String).endsWith('/ar_weight_screen.dart'))
          continue;
        final library = await rpc('getObject', {
          'isolateId': isolateId,
          'objectId': libraryRef['id'],
        });
        final stateClass = (library['classes'] as List).firstWhere(
          (c) => c['name'] == '_ArWeightScreenState',
        );
        final instances = await rpc('getInstances', {
          'isolateId': isolateId,
          'objectId': stateClass['id'],
          'limit': 10,
        });
        Future<dynamic> decode(Map ref) async {
          final kind = ref['kind'];
          if (kind == 'Null') return null;
          if (kind == 'Bool') return ref['valueAsString'] == 'true';
          if (kind == 'Int' || kind == 'Double')
            return num.parse(ref['valueAsString'] as String);
          if (kind == 'String' && ref['valueAsStringIsTruncated'] != true)
            return ref['valueAsString'];
          final obj = await rpc('getObject', {
            'isolateId': isolateId,
            'objectId': ref['id'],
            'offset': 0,
            'count': 1000000,
          });
          if (kind == 'String') return obj['valueAsString'];
          if (obj.containsKey('associations')) {
            final result = <String, dynamic>{};
            for (final entry in obj['associations'] as List) {
              result['${await decode(entry['key'] as Map)}'] = await decode(
                entry['value'] as Map,
              );
            }
            return result;
          }
          if (obj.containsKey('elements'))
            return Future.wait(
              (obj['elements'] as List).map((v) => decode(v as Map)),
            );
          throw StateError('Unsupported diagnostic value: ${obj['kind']}');
        }

        for (final state in instances['instances'] as List) {
          final obj = await rpc('getObject', {
            'isolateId': isolateId,
            'objectId': state['id'],
          });
          final data = <String, dynamic>{};
          for (final field in obj['fields'] as List) {
            final name = field['decl']['name'];
            if ([
              'framePath',
              'foodRegion',
              'vesselReference',
              'preview',
              'message',
            ].contains(name))
              data[name as String] = await decode(field['value'] as Map);
          }
          if (data['foodRegion'] != null) {
            output.parent.createSync(recursive: true);
            output.writeAsStringSync(
              const JsonEncoder.withIndent('  ').convert(data),
            );
            stdout.writeln('Saved live AR state: ${output.path}');
            return;
          }
        }
      }
    }
    throw StateError('No active annotated AR screen found');
  } finally {
    await subscription.cancel();
    await socket.close();
  }
}
