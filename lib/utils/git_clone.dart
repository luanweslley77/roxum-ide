import 'dart:io';
import 'dart:math';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:path/path.dart' as path;

// Reserved by the native clone service for unpublished attempts.
const cloneStagingDirectoryName = '.roxum-clone-tmp';
const clonePathUnavailable = 'This path is reserved for an unfinished clone.';

class ClonePathLease {
  const ClonePathLease._(this._id);

  final int? _id;

  Future<void> release() async {
    if (_id == null) return;
    // Release is idempotent; retry if the channel lost a reply. Activity
    // teardown also drops its leases when the channel disappears entirely.
    for (var attempt = 0; attempt < 2; attempt++) {
      try {
        await GitClone._channel.invokeMethod<void>('releasePaths', {'lease': _id});
        return;
      } on MissingPluginException {
        return;
      } on PlatformException {
        // Retry once using the same lease ID.
      }
    }
    debugPrint('Could not release clone path access');
  }
}

class CloneResult {
  const CloneResult({required this.path, required this.existing});

  final String path;
  final bool existing;
}

/// One native clone request. Null is the result of an accepted cancellation.
class GitClone {
  GitClone(String location, String url, void Function(double) onProgress) {
    result = _start(location, url, onProgress);
  }

  static const _channel = MethodChannel('roxum/git_clone');
  static final _progress = const EventChannel('roxum/git_clone/progress')
      .receiveBroadcastStream();
  static final _random = Random.secure();
  static final _blocked = ValueNotifier<List<String>>([]);
  static ValueListenable<List<String>> get visibility => _blocked;

  static Future<void> watchVisibility() async {
    if (!Platform.isAndroid) return;
    const EventChannel('roxum/git_clone/visibility').receiveBroadcastStream().listen(
      (event) => _blocked.value = (event as List).cast<String>(),
      onError: (Object _) => debugPrint('Clone visibility updates are unavailable'),
    );
    try {
      _blocked.value = await _channel.invokeListMethod<String>('blockedPaths') ?? [];
    } on MissingPluginException {
      // No native clone channel.
    }
  }

  static bool isHidden(String location) {
    final normalized = path.normalize(path.absolute(location)).toLowerCase();
    if (path.split(normalized).contains(cloneStagingDirectoryName)) return true;
    bool matches(String candidate) => _blocked.value.any((target) {
      final prefix = target.toLowerCase();
      return candidate == prefix || candidate.startsWith('$prefix/');
    });
    if (matches(normalized)) return true;
    if (_blocked.value.isEmpty) return false;
    try {
      return matches(File(location).resolveSymbolicLinksSync().toLowerCase());
    } on FileSystemException {
      return false;
    }
  }

  static Future<Set<String>> visiblePaths(Iterable<String> paths) async {
    final requested = paths.where((location) => !isHidden(location)).toList();
    if (!Platform.isAndroid || requested.isEmpty) return requested.toSet();
    final visible = await _channel.invokeListMethod<String>(
      'visiblePaths', {'paths': requested},
    );
    return (visible ?? []).toSet();
  }

  /// Holds off compatibility publication for these paths until released.
  static Future<ClonePathLease?> acquirePaths(List<String> paths) async {
    if (paths.any(isHidden)) return null;
    if (!Platform.isAndroid) return const ClonePathLease._(null);
    try {
      final id = await _channel.invokeMethod<int>('acquirePaths', {'paths': paths});
      return id == null ? null : ClonePathLease._(id);
    } on PlatformException {
      return null;
    } on MissingPluginException {
      return null;
    }
  }

  final _id = List.generate(4, (_) => _random.nextInt(1 << 32)).join('-');
  late final Future<CloneResult?> result;

  static Future<void> discardAbandoned(String location) async {
    try {
      await _channel.invokeMethod<void>('discardAbandoned', {'location': location});
    } on MissingPluginException {
      // No native cleanup channel is available.
    } on PlatformException {
      debugPrint('Could not request clone staging cleanup');
    }
  }

  Future<void> cancel() async {
    try {
      await _channel.invokeMethod<bool>('cancel', {'id': _id});
    } on PlatformException {
      debugPrint('Could not request clone cancellation');
    }
  }

  Future<CloneResult?> _start(
    String location,
    String url,
    void Function(double) onProgress,
  ) async {
    final subscription = _progress.listen((event) {
      if (event is Map && event['id'] == _id) {
        onProgress(event['progress'] as double);
      }
    }, onError: (Object _) => debugPrint('Clone progress is unavailable'));
    try {
      final response = await _channel.invokeMapMethod<String, dynamic>(
        'clone',
        {'id': _id, 'location': location, 'url': url},
      );
      if (response == null) return null;
      return CloneResult(
        path: response['path'] as String,
        existing: response['existing'] as bool,
      );
    } finally {
      await subscription.cancel();
    }
  }
}
