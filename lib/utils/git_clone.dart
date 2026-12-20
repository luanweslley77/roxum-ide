import 'dart:async';
import 'dart:io';
import 'dart:math';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:path/path.dart' as path;

// Reserved by the native clone service for unpublished attempts.
const cloneStagingDirectoryName = '.roxum-clone-tmp';
const clonePathUnavailable = 'This path is reserved for an unfinished clone.';

/// Accepts the GitHub links people usually copy (repository pages, branch or
/// file pages, pull requests, links without a scheme, SSH clone links) and
/// turns them into the canonical HTTPS clone URL. Other URLs pass through.
String normalizeCloneUrl(String input) {
  var value = input.trim();
  final lower = value.toLowerCase();
  if (lower.startsWith('github.com/') || lower.startsWith('www.github.com/')) {
    value = 'https://$value';
  }
  final ssh = RegExp(
    r'^git@github\.com:([^/\s]+)/([^/\s]+?)(?:\.git)?/?$',
    caseSensitive: false,
  ).firstMatch(value);
  if (ssh != null) {
    return _githubCloneUrl(ssh.group(1)!, ssh.group(2)!) ?? value;
  }
  final uri = Uri.tryParse(value);
  if (uri != null) {
    final scheme = uri.scheme.toLowerCase();
    final host = uri.host.toLowerCase();
    final isGithub = host == 'github.com' || host == 'www.github.com';
    if (isGithub &&
        ((scheme == 'https' || scheme == 'http') && uri.userInfo.isEmpty ||
            scheme == 'ssh')) {
      final segments = uri.pathSegments.where((s) => s.isNotEmpty).toList();
      if (segments.length >= 2) {
        final normalized = _githubCloneUrl(segments[0], segments[1]);
        if (normalized != null) return normalized;
      }
    }
  }
  return value;
}

String? _githubCloneUrl(String owner, String repository) {
  var name = repository;
  if (name.toLowerCase().endsWith('.git')) {
    name = name.substring(0, name.length - 4);
  }
  if (owner.isEmpty || name.isEmpty) return null;
  return 'https://github.com/$owner/$name.git';
}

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
  GitClone(
    String location,
    String url,
    void Function(double) onProgress, {
    String? name,
  })  : displayName = _displayName(name, url),
        _id = _newId() {
    result = _start(location, url, onProgress);
  }

  GitClone._adopted(
    this._id, {
    required this.displayName,
    double? progress,
  }) {
    this.progress.value = progress;
    _adopted = true;
    active.value = this;
    _adoptedSubscription = _listenProgress((_) {});
    result = Completer<CloneResult?>().future;
  }

  /// Human-readable repository name used by progress surfaces.
  final String displayName;

  static const _channel = MethodChannel('roxum/git_clone');
  static final _progress = const EventChannel('roxum/git_clone/progress')
      .receiveBroadcastStream();
  static final _random = Random.secure();
  static String _newId() =>
      List.generate(4, (_) => _random.nextInt(1 << 32)).join('-');
  static final _blocked = ValueNotifier<List<String>>([]);
  static ValueListenable<List<String>> get visibility => _blocked;

  /// The clone currently running in the native service, if any.
  static final ValueNotifier<GitClone?> active = ValueNotifier<GitClone?>(null);

  /// Progress of this clone in the range 0..1, or null before the first report.
  final ValueNotifier<double?> progress = ValueNotifier<double?>(null);

  /// Whether notifications are enabled for the app, or null before it is known.
  static final ValueNotifier<bool?> notificationsEnabled =
      ValueNotifier<bool?>(null);

  static String _displayName(String? name, String url) {
    final typed = name?.trim();
    if (typed != null && typed.isNotEmpty) return typed;
    var cleaned = url.replaceFirstMapped(
      RegExp(r'^([a-zA-Z][\w+.-]*://)?[^/]*@'),
      (match) => match.group(1) ?? '',
    );
    cleaned = cleaned.split('#').first.split('?').first;
    cleaned = cleaned.replaceFirst(RegExp(r'[/:]+$'), '');
    final parts = cleaned.split(RegExp(r'[:/]'));
    var repository = parts.last;
    if (repository.endsWith('.git')) {
      repository = repository.substring(0, repository.length - 4);
    }
    return repository.isEmpty ? 'repository' : repository;
  }

  static Future<void> refreshNotificationsEnabled() async {
    if (!Platform.isAndroid) return;
    try {
      final enabled = await _channel.invokeMethod<bool>('notificationsEnabled');
      if (enabled != null) notificationsEnabled.value = enabled;
    } on MissingPluginException {
      notificationsEnabled.value = true;
    } on PlatformException catch (e) {
      debugPrint('Could not read notification state: ${e.message}');
    }
  }

  /// Asks for notification permission the first time only; later calls just
  /// report the current state so Android does not silently ignore the request.
  static Future<void> promptNotificationPermissionIfNew() async {
    if (!Platform.isAndroid) return;
    try {
      final enabled = await _channel.invokeMethod<bool>(
        'promptNotificationPermissionIfNew',
      );
      if (enabled != null) notificationsEnabled.value = enabled;
    } on MissingPluginException {
      notificationsEnabled.value = true;
    } on PlatformException catch (e) {
      debugPrint('Could not request notification permission: ${e.message}');
    }
  }

  static Future<void> openNotificationSettings() async {
    if (!Platform.isAndroid) return;
    try {
      await _channel.invokeMethod<void>('openNotificationSettings');
    } on MissingPluginException {
      // No native notification settings channel.
    } on PlatformException catch (e) {
      debugPrint('Could not open notification settings: ${e.message}');
    }
  }

  /// Reattaches to a clone that kept running natively after the Flutter
  /// engine was recreated (for example after the app task was removed), and
  /// forgets an adopted clone that already finished.
  static Future<void> syncActive() async {
    if (!Platform.isAndroid) return;
    final current = active.value;
    if (current != null) {
      if (!current._adopted) return;
      try {
        final info = await _channel.invokeMapMethod<String, dynamic>('activeClone');
        if (info == null) current._releaseAdopted();
      } on MissingPluginException {
        // No native clone channel.
      } on PlatformException catch (e) {
        debugPrint('Could not read the active clone: ${e.message}');
      }
      return;
    }
    try {
      final info = await _channel.invokeMapMethod<String, dynamic>('activeClone');
      if (info == null || active.value != null) return;
      final id = info['id'] as String?;
      if (id == null || id.isEmpty) return;
      final name = info['name'] as String?;
      final percent = (info['percent'] as num?)?.toDouble();
      final adopted = GitClone._adopted(
        id,
        displayName: name == null || name.trim().isEmpty ? 'repository' : name,
        progress: percent == null ? null : (percent / 100.0).clamp(0.0, 1.0),
      );
      // The listener above is registered before this query; if the clone
      // already finished, the query sees it gone and we discard the adoption.
      final stillActive = await _channel.invokeMapMethod<String, dynamic>('activeClone');
      if (stillActive == null) adopted._releaseAdopted();
    } on MissingPluginException {
      // No native clone channel.
    } on PlatformException catch (e) {
      debugPrint('Could not read the active clone: ${e.message}');
    }
  }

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

  final String _id;
  bool _adopted = false;
  StreamSubscription<dynamic>? _adoptedSubscription;
  late final Future<CloneResult?> result;

  void _releaseAdopted() {
    _adoptedSubscription?.cancel();
    _adoptedSubscription = null;
    if (identical(active.value, this)) active.value = null;
  }

  StreamSubscription<dynamic> _listenProgress(
    void Function(double) onProgress,
  ) {
    return _progress.listen((event) {
      if (event is Map && event['id'] == _id) {
        final value = (event['progress'] as num).toDouble();
        if (value < 0) {
          if (_adopted) _releaseAdopted();
          return;
        }
        final clamped = value.clamp(0.0, 1.0);
        progress.value = clamped;
        onProgress(clamped);
      }
    }, onError: (Object _) => debugPrint('Clone progress is unavailable'));
  }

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
    if (active.value != null) {
      throw PlatformException(
        code: 'CLONE_FAILED',
        message: 'Another clone is already running',
      );
    }
    active.value = this;
    progress.value = null;
    final subscription = _listenProgress(onProgress);
    try {
      final cloneCall = _channel.invokeMapMethod<String, dynamic>(
        'clone',
        {'id': _id, 'location': location, 'url': url},
      );
      unawaited(promptNotificationPermissionIfNew());
      final response = await cloneCall;
      if (response == null) return null;
      progress.value = 1.0;
      return CloneResult(
        path: response['path'] as String,
        existing: response['existing'] as bool,
      );
    } finally {
      await subscription.cancel();
      if (identical(active.value, this)) active.value = null;
    }
  }
}
