import 'package:flutter/services.dart';

class ArCapabilities {
  static const _channel = MethodChannel('foodify/ar');
  static Future<Map<String, dynamic>?> captureMeal({
    bool research = false,
  }) async {
    try {
      return await _channel.invokeMapMethod<String, dynamic>('captureMeal', {
        'research': research,
      });
    } on MissingPluginException {
      throw StateError('AR 보조 촬영은 Android 앱에서 사용할 수 있습니다.');
    }
  }
}
