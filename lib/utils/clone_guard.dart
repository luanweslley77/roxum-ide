import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

/// Staging directory. Clones are serialized by the modal UI, so one fixed name
/// is enough and makes orphan cleanup a single well-known path.
const String cloneStagingName = '.roxum-clone-tmp';

/// Owns everything that keeps a `git clone` alive in the background: the
/// service handshake, the job-control wrapper that puts git in its own process
/// group, and the exit classification. Callers never see pids or signals.
class CloneGuard {
  CloneGuard._();

  static const MethodChannel _channel = MethodChannel('roxum/git_clone');

  /// Starts the foreground service and waits until it can protect the clone.
  ///
  /// A start the service never answers is reclaimed by the service itself
  /// after a timeout, so this never tears down a session it cannot prove is its
  /// own. A null answer means the channel itself timed out: the service may
  /// have reached the foreground without us learning, so it is released here.
  static Future<CloneGuard> begin(String label) async {
    final started = await _invoke<bool>('startCloneService', {'repository': label});
    if (started == true) return CloneGuard._();
    if (started == null) await _invoke<void>('stopCloneService');
    throw Exception('git clone stopped: the background service is unavailable');
  }

  /// Starts git as its own process-group leader. `set -m` is the only moment
  /// setpgid is permitted, and the group is what lets one signal reach every
  /// helper git forks. The wrapper prints git's pid on stdout; git's own stdout
  /// is discarded and progress keeps flowing on stderr.
  ///
  /// [onStderr] is attached before the pid is awaited, so a full stderr pipe
  /// can never block git while the handshake is in flight.
  Future<Process> spawn({
    required String gitPath,
    required String workingDirectory,
    required List<String> arguments,
    required Map<String, String> environment,
    required void Function(Stream<List<int>>) onStderr,
  }) async {
    final process = await Process.start(
      '/system/bin/sh',
      ['-c', _wrapperScript, 'roxum-git', gitPath, ...arguments],
      workingDirectory: workingDirectory,
      environment: environment,
    );
    onStderr(process.stderr);

    final pid = int.tryParse((await _pidLine(process)).trim());
    if (pid == null || pid <= 1) {
      await _abortWrapper(process, 'git did not start');
    }

    final attach = await _invoke<Map<dynamic, dynamic>>('setClonePid', {'pid': pid});
    if (attach == null) {
      await _abortWrapper(process, 'the background service could not be reached');
    }
    final state = attach['state'] as String?;
    if (state == 'owned') return process;

    // A clone can finish before the service reads /proc: git may have succeeded,
    // or failed for a reason only its exit code explains. Hand it back so the
    // caller classifies it instead of reporting a process-group failure.
    if (await _alreadyExited(process)) return process;

    final startTime = (attach['startTime'] as num?)?.toInt() ?? 0;
    if (startTime > 0) await _terminate(pid, startTime);
    await _abortWrapper(process, _refusalMessage(state));
  }

  /// Takes down a clone the service does not own.
  ///
  /// With no verified group id, the wrapper's trap is the only handle left: it
  /// SIGKILLs the group, which the wrapper's own death cannot do. Waiting for
  /// the shell to exit keeps the caller from releasing the service while git is
  /// still being signalled.
  Future<Never> _abortWrapper(Process process, String reason) async {
    process.kill(ProcessSignal.sigterm);
    await process.exitCode.timeout(const Duration(seconds: 2), onTimeout: () => -1);
    throw Exception('git clone stopped: $reason');
  }

  /// True when the clone already ended on its own, which means the pid the
  /// service could not read no longer exists rather than being unsafe.
  static Future<bool> _alreadyExited(Process process) async {
    try {
      await process.exitCode.timeout(const Duration(milliseconds: 200));
      return true;
    } on TimeoutException {
      return false;
    }
  }

  /// Throws unless git exited successfully. A non-zero exit is explained with
  /// the service's reason when the service is what ended the clone.
  Future<void> checkSuccess(int exitCode) async {
    if (exitCode == 0) return;
    final aborted = await _invoke<bool>('consumeCloneAborted');
    throw Exception(
      aborted == true
          ? 'git clone stopped: background execution ended'
          : 'git clone failed with exit code $exitCode',
    );
  }

  /// Waits for git to exit, bounded so a failed group kill cannot hang the
  /// caller forever. The service owns escalation; this is only a last resort.
  Future<int> waitForExit(Process process) => process.exitCode.timeout(
    const Duration(hours: 6),
    onTimeout: () =>
        throw Exception('git clone stopped: the clone did not finish in time'),
  );

  /// Ends a process the service declined to own. A missing identity is refused
  /// natively, so nothing is signalled unless the pid is provably the same one.
  ///
  /// A false answer is not fatal: the wrapper's trap still forwards the signal
  /// to the group, so it is only worth a log.
  Future<void> _terminate(int pid, int startTime) async {
    final handled = await _invoke<bool>('terminateClonePid', {
      'pid': pid,
      'startTime': startTime,
    });
    if (handled != true) {
      debugPrint('Clone service could not end pid $pid; the wrapper handles it');
    }
  }

  /// Mirrors progress onto the notification; failures are not fatal.
  Future<void> progress(double value) async {
    await _invoke<void>('updateCloneProgress', {'progress': value.clamp(0.0, 1.0)});
  }

  /// Releases the service. Safe to call more than once.
  Future<void> end() async => _invoke<void>('stopCloneService');

  /// First stdout line, or '' when the wrapper said nothing in time.
  static Future<String> _pidLine(Process process) async {
    try {
      return await process.stdout
          .transform(const SystemEncoding().decoder)
          .transform(const LineSplitter())
          .first
          .timeout(const Duration(seconds: 5));
    } catch (e) {
      debugPrint('Clone wrapper did not report a pid: $e');
      return '';
    }
  }

  static Future<T?> _invoke<T>(String method, [
    Map<String, Object?> arguments = const {},
  ]) async {
    try {
      return await _channel
          .invokeMethod<T>(method, arguments)
          .timeout(const Duration(seconds: 5), onTimeout: () => null);
    } catch (e) {
      debugPrint('Clone channel "$method" failed: $e');
      return null;
    }
  }

  /// Explains a refusal in the terms of the check that failed. Only the
  /// process-group case is the user's business; the rest are internal faults.
  static String _refusalMessage(String? state) => switch (state) {
    'notGroupLeader' =>
      'git is not running in its own process group, so the clone could not '
          'be protected',
    'notGit' => 'the service found an unrelated process instead of git',
    'alreadyAttached' => 'another clone is already running',
    'invalidPid' => 'git stopped before the clone could be protected',
    'unverifiable' => 'the clone process could not be verified',
    'serviceGone' => 'the background service ended',
    _ => 'the clone could not be protected',
  };

  /// A direct SIGTERM only reaches the wrapper, so the trap forwards it to the
  /// group. The trap is armed before the pid is printed: the caller may kill
  /// the wrapper as soon as it can read the pid, and a signal with no trap
  /// would kill only the shell and orphan the git group.
  ///
  /// The forwarding signal is SIGKILL because the clone is always being
  /// abandoned here, and an unreaped child keeps its pid and group id
  /// allocated, so the id cannot have been recycled. The trailing `exit $?`
  /// propagates git's own exit code on the normal path.
  static const String _wrapperScript =
      'set -m; '
      '"\$@" >/dev/null & child=\$!; '
      'trap \'kill -KILL -- -"\$child" 2>/dev/null; exit 143\' TERM INT HUP; '
      'printf "%s\\n" "\$child"; '
      'wait "\$child"; exit \$?';
}
