import 'dart:async';
import 'dart:io';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

// Reserved by the native folder import service for unpublished imports.
const String folderImportStagingPrefix = '.roxum-import-tmp-';

/// Live state of a SAF folder import running in the Android service.
class FolderImportProgress {
  const FolderImportProgress({
    required this.name,
    required this.progress,
    this.items = 0,
    this.copiedBytes = 0,
    this.copying = false,
  });

  final String name;

  /// Fraction in `0..1`, or null while the total size is still unknown.
  final double? progress;

  /// Entries discovered while preparing, or processed while copying.
  final int items;

  /// Bytes copied so far, used when the provider has no known total.
  final int copiedBytes;

  /// True during a one-pass copy whose total size is unknown.
  final bool copying;
}

String formatShortBytes(int bytes) {
  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  var value = bytes.toDouble();
  var unit = 0;
  while (value >= 1024 && unit < units.length - 1) {
    value /= 1024;
    unit++;
  }
  return unit == 0 ? '$bytes B' : '${value.toStringAsFixed(1)} ${units[unit]}';
}

/// Tracks folder imports over the native event stream and cancels them.
class FolderImport {
  FolderImport._();

  static const MethodChannel _channel = MethodChannel('roxum/saf');
  static const EventChannel _events = EventChannel(
    'roxum/folder_import/events',
  );
  static final ValueNotifier<FolderImportProgress?> active =
      ValueNotifier<FolderImportProgress?>(null);
  static StreamSubscription<dynamic>? _subscription;

  /// Keeps one progress subscription alive for the app session, so returning
  /// to Home still shows an import that started earlier.
  static void ensureListening() {
    if (!Platform.isAndroid || _subscription != null) return;
    _subscription = _events.receiveBroadcastStream().listen(
      _onEvent,
      onError: (Object error) {
        debugPrint('Folder import progress stream failed: $error');
      },
    );
  }

  static void _onEvent(dynamic event) {
    if (event is! Map) return;
    final state = event['state'];
    if (state == 'running') {
      final copied = (event['copied'] as num?)?.toInt() ?? 0;
      final total = (event['total'] as num?)?.toInt() ?? 0;
      active.value = FolderImportProgress(
        name: (event['name'] as String?) ?? '',
        progress: total > 0
            ? (copied / total).clamp(0.0, 1.0).toDouble()
            : null,
        items: (event['items'] as num?)?.toInt() ?? 0,
        copiedBytes: copied,
        copying: total < 0,
      );
    } else if (state == 'done') {
      active.value = null;
    }
  }

  static void clear() {
    active.value = null;
  }

  static Future<void> cancel() async {
    if (!Platform.isAndroid) return;
    try {
      await _channel.invokeMethod<void>('cancelFolderImport');
    } on MissingPluginException {
      // Older Android builds have no folder import service.
    } on PlatformException catch (e) {
      debugPrint('Could not cancel folder import: ${e.message}');
    }
  }
}
