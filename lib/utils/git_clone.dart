import 'dart:async';
import 'dart:io';
import 'dart:math';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

// Reserved by the native clone service for unpublished attempts. The constant
// stays clone-specific; PathAccess registration hides it from shared views.
const cloneStagingDirectoryName = '.roxum-clone-tmp';

/// Extracts the repository folder name from a clone URL, stripping credentials,
/// fragments, queries, trailing separators, and any `.git` suffix.
String extractRepositoryName(String url) {
  var cleaned = url.replaceFirstMapped(
    RegExp(r'^([a-zA-Z][\w+.-]*://)?[^/]*@'),
    (match) => match.group(1) ?? '',
  );
  cleaned = cleaned.split('#').first.split('?').first;
  cleaned = cleaned.replaceFirst(RegExp(r'[/:]+$'), '');
  final repository = cleaned.split(RegExp(r'[:/]')).last;
  if (repository.toLowerCase().endsWith('.git')) {
    return repository.substring(0, repository.length - 4);
  }
  return repository;
}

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
  }) : displayName = _displayName(name, url),
       _id = _newId() {
    result = _start(location, url, onProgress);
  }

  GitClone._adopted(this._id, {required this.displayName, double? progress}) {
    this.progress.value = progress;
    _adopted = true;
    result = Completer<CloneResult?>().future;
  }

  /// Human-readable repository name used by progress surfaces.
  final String displayName;

  static const _channel = MethodChannel('roxum/git_clone');
  static final _progress = const EventChannel(
    'roxum/git_clone/progress',
  ).receiveBroadcastStream();
  static final _random = Random.secure();
  static String _newId() =>
      List.generate(4, (_) => _random.nextInt(1 << 32)).join('-');

  /// The clone currently running in the native service, if any.
  static final ValueNotifier<GitClone?> active = ValueNotifier<GitClone?>(null);

  /// Progress of this clone in the range 0..1, or null before the first report.
  final ValueNotifier<double?> progress = ValueNotifier<double?>(null);

  /// Whether notifications are enabled for the app, or null before it is known.
  static final ValueNotifier<bool?> notificationsEnabled = ValueNotifier<bool?>(
    null,
  );

  static String _displayName(String? name, String url) {
    final typed = name?.trim();
    if (typed != null && typed.isNotEmpty) return typed;
    final repository = extractRepositoryName(url);
    return repository.isEmpty ? 'repository' : repository;
  }

  static Future<void> _updateNotificationsEnabled(
    String method,
    String errorLabel,
  ) async {
    if (!Platform.isAndroid) return;
    try {
      final enabled = await _channel.invokeMethod<bool>(method);
      if (enabled != null) notificationsEnabled.value = enabled;
    } on MissingPluginException {
      notificationsEnabled.value = true;
    } on PlatformException catch (e) {
      debugPrint('$errorLabel: ${e.message}');
    }
  }

  static Future<void> refreshNotificationsEnabled() =>
      _updateNotificationsEnabled(
        'notificationsEnabled',
        'Could not read notification state',
      );

  /// Asks for notification permission the first time only; later calls just
  /// report the current state so Android does not silently ignore the request.
  static Future<void> promptNotificationPermissionIfNew() =>
      _updateNotificationsEnabled(
        'promptNotificationPermissionIfNew',
        'Could not request notification permission',
      );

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

  static Future<Map<String, dynamic>?> _queryActiveClone() async {
    try {
      return await _channel.invokeMapMethod<String, dynamic>('activeClone');
    } on MissingPluginException {
      return null;
    } on PlatformException catch (e) {
      debugPrint('Could not read the active clone: ${e.message}');
      return null;
    }
  }

  /// Reattaches to a clone that kept running natively after the Flutter
  /// engine was recreated (for example after the app task was removed), and
  /// forgets an adopted clone that already finished.
  static Future<void> syncActive() async {
    if (!Platform.isAndroid) return;
    final current = active.value;
    if (current != null) {
      if (current._adopted && await _queryActiveClone() == null) {
        current._releaseAdopted();
      }
      return;
    }
    final info = await _queryActiveClone();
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
    // Subscribe before re-checking activeClone so a terminal event cannot slip
    // between the query and listener registration, while avoiding UI flicker if
    // the clone already finished.
    final subscription = adopted._listenProgress((_) {});
    adopted._adoptedSubscription = subscription;
    if (await _queryActiveClone() == null || active.value != null) {
      adopted._releaseAdopted();
      return;
    }
    active.value = adopted;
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
      await _channel.invokeMethod<void>('discardAbandoned', {
        'location': location,
      });
    } on MissingPluginException {
      // No native cleanup channel is available.
    } on PlatformException {
      debugPrint('Could not request clone staging cleanup');
    }
  }

  Future<void> cancel() async {
    try {
      await _channel.invokeMethod<bool>('cancel', {'id': _id});
    } on MissingPluginException {
      // No native clone channel is available.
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
      final cloneCall = _channel.invokeMapMethod<String, dynamic>('clone', {
        'id': _id,
        'location': location,
        'url': url,
      });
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
