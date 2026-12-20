import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';
import 'package:roxum/l10n/app_localizations.dart';
import 'package:roxum/ui/pages/editor_page.dart';
import 'package:roxum/utils/git_clone.dart';

/// Resolves a disabled button style that keeps its filled colors visible while
/// displaying clone progress and percentage.
({ButtonStyle? style, Color foreground}) filledProgressButtonStyle(
  BuildContext context,
  ButtonStyle? rawStyle, {
  required bool busy,
}) {
  final foreground =
      rawStyle?.foregroundColor?.resolve(const <WidgetState>{}) ??
      Theme.of(context).colorScheme.primary;
  if (!busy) return (style: rawStyle, foreground: foreground);
  final background = rawStyle?.backgroundColor?.resolve(const <WidgetState>{});
  final baseStyle = rawStyle ?? const ButtonStyle();
  return (
    style: baseStyle.copyWith(
      backgroundColor: background == null
          ? baseStyle.backgroundColor
          : WidgetStatePropertyAll<Color?>(background),
      foregroundColor: WidgetStatePropertyAll<Color?>(foreground),
    ),
    foreground: foreground,
  );
}

/// Shared completion and error presentation for clone flows started from Home
/// or the GitHub browser so both behave identically when dismissed mid-clone.
Future<void> presentCloneOutcome({
  required GitClone clone,
  required String repoName,
  required BuildContext originContext,
  required BuildContext surfaceContext,
  required void Function(BuildContext currentContext, String message)
  onErrorDialog,
  bool delayWhenExisting = false,
}) async {
  final l10n = AppLocalizations.of(originContext)!;
  final navigator = Navigator.of(surfaceContext, rootNavigator: true);
  final messenger = ScaffoldMessenger.of(originContext);

  void showMessage(
    String message, {
    Color? backgroundColor,
    SnackBarAction? action,
  }) {
    if (!messenger.mounted) return;
    messenger.showSnackBar(
      SnackBar(
        content: Text(message),
        backgroundColor: backgroundColor,
        action: action,
        duration: Duration(seconds: action == null ? 3 : 6),
      ),
    );
  }

  void openEditor(String projectPath) {
    if (!navigator.mounted) return;
    unawaited(
      navigator.push(
        PageRouteBuilder(
          pageBuilder: (context, animation, secondaryAnimation) => EditorPage(
            rootDir: projectPath,
            isCloned: true,
            isProject: true,
            languageDetails: null,
          ),
          transitionsBuilder: (context, animation, secondaryAnimation, child) {
            return SizeTransition(sizeFactor: animation, child: child);
          },
        ),
      ),
    );
  }

  try {
    final result = await clone.result;
    if (result == null) {
      if (surfaceContext.mounted &&
          ModalRoute.of(surfaceContext)?.isCurrent == true) {
        Navigator.of(surfaceContext).pop();
      }
      showMessage(l10n.cloneCancelled);
      return;
    }

    if (result.existing) {
      showMessage(
        l10n.directoryAlreadyExists(repoName),
        backgroundColor: Colors.orange,
      );
      if (delayWhenExisting) {
        await Future.delayed(const Duration(milliseconds: 500));
      }
    }

    if (surfaceContext.mounted &&
        ModalRoute.of(surfaceContext)?.isCurrent == true) {
      Navigator.of(surfaceContext).pop();
      openEditor(result.path);
      return;
    }
    showMessage(
      l10n.cloneCompleted(repoName),
      action: SnackBarAction(
        label: l10n.openAction,
        onPressed: () => openEditor(result.path),
      ),
    );
  } catch (e) {
    final message = e is PlatformException
        ? e.message ?? l10n.failedToCloneRepo
        : l10n.failedToCloneRepo;
    if (surfaceContext.mounted &&
        ModalRoute.of(surfaceContext)?.isCurrent == true) {
      onErrorDialog(surfaceContext, message);
      return;
    }
    showMessage(message, backgroundColor: Colors.red);
  }
}

/// Spinner (indeterminate until the first progress report) and percentage
/// used inside the cloning buttons and the active clone controls.
class CloneProgressContent extends StatelessWidget {
  const CloneProgressContent({
    super.key,
    required this.progress,
    this.foreground,
  });

  final double? progress;
  final Color? foreground;

  @override
  Widget build(BuildContext context) {
    final color = foreground ?? Theme.of(context).colorScheme.primary;
    final percentage = ((progress ?? 0) * 100).round().clamp(0, 100).toInt();
    return Semantics(
      label: AppLocalizations.of(context)?.cloningRepository,
      value: '$percentage%',
      excludeSemantics: true,
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          SizedBox.square(
            dimension: 18,
            child: CircularProgressIndicator(
              value: progress,
              strokeWidth: 2.4,
              color: color,
              backgroundColor: color.withValues(alpha: 0.25),
            ),
          ),
          const SizedBox(width: 10),
          Text(
            '$percentage%',
            style: TextStyle(color: color, fontWeight: FontWeight.w600),
          ),
        ],
      ),
    );
  }
}

/// Disabled progress button for a clone that is already running (for example a
/// repository details sheet reopened while its clone is active).
class CloneProgressButton extends StatelessWidget {
  const CloneProgressButton({super.key, required this.progress, this.style});

  final ValueListenable<double?> progress;
  final ButtonStyle? style;

  @override
  Widget build(BuildContext context) {
    final resolved = filledProgressButtonStyle(context, style, busy: true);
    return ValueListenableBuilder<double?>(
      valueListenable: progress,
      builder: (context, value, _) {
        return ElevatedButton(
          onPressed: null,
          style: resolved.style,
          child: CloneProgressContent(
            progress: value,
            foreground: resolved.foreground,
          ),
        );
      },
    );
  }
}

/// Inline notice for clone flows when notifications are disabled while a
/// clone is running, with a shortcut to the system notification settings.
class CloneNotificationNotice extends StatelessWidget {
  const CloneNotificationNotice({super.key});

  @override
  Widget build(BuildContext context) {
    return ValueListenableBuilder<GitClone?>(
      valueListenable: GitClone.active,
      builder: (context, active, _) {
        return ValueListenableBuilder<bool?>(
          valueListenable: GitClone.notificationsEnabled,
          builder: (context, enabled, _) {
            if (active == null || enabled != false) {
              return const SizedBox.shrink();
            }
            final l10n = AppLocalizations.of(context)!;
            final scheme = Theme.of(context).colorScheme;
            return Padding(
              padding: const EdgeInsets.only(top: 16, bottom: 8),
              child: Container(
                padding: const EdgeInsets.fromLTRB(12, 8, 4, 8),
                decoration: BoxDecoration(
                  color: scheme.secondaryContainer,
                  borderRadius: BorderRadius.circular(12),
                ),
                child: Row(
                  children: [
                    Icon(
                      Icons.notifications_off_outlined,
                      size: 20,
                      color: scheme.onSecondaryContainer,
                    ),
                    const SizedBox(width: 10),
                    Expanded(
                      child: Text(
                        l10n.cloneNotificationsOff,
                        style: TextStyle(
                          color: scheme.onSecondaryContainer,
                          fontSize: 13,
                          height: 1.3,
                        ),
                      ),
                    ),
                    TextButton(
                      onPressed: GitClone.openNotificationSettings,
                      style: TextButton.styleFrom(
                        foregroundColor: scheme.onSecondaryContainer,
                        padding: const EdgeInsets.symmetric(
                          horizontal: 10,
                          vertical: 6,
                        ),
                        minimumSize: Size.zero,
                        tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                      ),
                      child: Text(
                        l10n.turnOnNotifications,
                        style: const TextStyle(fontWeight: FontWeight.w600),
                      ),
                    ),
                  ],
                ),
              ),
            );
          },
        );
      },
    );
  }
}
