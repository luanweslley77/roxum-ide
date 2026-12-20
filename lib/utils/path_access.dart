import 'dart:async';
import 'dart:io';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:path/path.dart' as path;

const String pathAccessUnavailable = 'This path is currently unavailable.';

/// Holds off background publication for a path until [release] is called.
class PathLease {
  const PathLease._(this._id);

  final int? _id;

  Future<void> release() async {
    if (_id == null) return;
    // Release is idempotent; retry if the channel lost a reply. Activity
    // teardown also drops its leases when the channel disappears entirely.
    for (var attempt = 0; attempt < 2; attempt++) {
      try {
        await PathAccess._channel.invokeMethod<void>('releasePaths', {
          'lease': _id,
        });
        return;
      } on MissingPluginException {
        return;
      } on PlatformException {
        // Retry once using the same lease ID.
      }
    }
    debugPrint('Could not release path access');
  }
}

/// Shared visibility, lease and reservation helpers for workspace paths.
class PathAccess {
  PathAccess._();

  static const MethodChannel _channel = MethodChannel('roxum/path_access');
  static final ValueNotifier<List<String>> _blocked =
      ValueNotifier<List<String>>([]);
  static final Set<String> _hiddenSegments = <String>{};
  static final Set<String> _hiddenPrefixes = <String>{};
  static StreamSubscription<dynamic>? _visibilitySubscription;

  static ValueListenable<List<String>> get visibility => _blocked;

  static void registerHiddenSegment(String segment) {
    _hiddenSegments.add(segment.toLowerCase());
  }

  static void registerHiddenPrefix(String prefix) {
    _hiddenPrefixes.add(prefix.toLowerCase());
  }

  static bool _isHiddenSegment(String part) {
    final lower = part.toLowerCase();
    return _hiddenSegments.contains(lower) ||
        _hiddenPrefixes.any(lower.startsWith);
  }

  static Future<void> watchVisibility() async {
    if (!Platform.isAndroid) return;
    _visibilitySubscription ??=
        const EventChannel('roxum/path_access/visibility')
            .receiveBroadcastStream()
            .listen(
              (event) => _blocked.value = (event as List).cast<String>(),
              onError: (Object _) =>
                  debugPrint('Path access visibility updates are unavailable'),
            );
    try {
      _blocked.value =
          await _channel.invokeListMethod<String>('blockedPaths') ?? [];
    } on MissingPluginException {
      debugPrint('Path access channel is unavailable');
    }
  }

  static bool isHidden(String location) {
    final normalized = path.normalize(path.absolute(location)).toLowerCase();
    if (path.split(normalized).any(_isHiddenSegment)) return true;
    bool matches(String candidate) => _blocked.value.any((target) {
      final prefix = target.toLowerCase().replaceFirst(RegExp(r'/+$'), '');
      return prefix.isNotEmpty &&
          (candidate == prefix || candidate.startsWith('$prefix/'));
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
    final visible = await _channel.invokeListMethod<String>('visiblePaths', {
      'paths': requested,
    });
    return (visible ?? []).toSet();
  }

  /// Holds off background publication for these paths until released.
  static Future<PathLease?> acquirePaths(List<String> paths) async {
    if (paths.any(isHidden)) return null;
    if (!Platform.isAndroid) return const PathLease._(null);
    try {
      final id = await _channel.invokeMethod<int>('acquirePaths', {
        'paths': paths,
      });
      return id == null ? null : PathLease._(id);
    } on PlatformException {
      return null;
    } on MissingPluginException {
      return null;
    }
  }
}
