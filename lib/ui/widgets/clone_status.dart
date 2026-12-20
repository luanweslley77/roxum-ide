import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:material_ui/material_ui.dart';
import 'package:roxum/l10n/app_localizations.dart';
import 'package:roxum/utils/git_clone.dart';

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
  const CloneProgressButton({
    super.key,
    required this.progress,
    this.style,
  });

  final ValueListenable<double?> progress;
  final ButtonStyle? style;

  @override
  Widget build(BuildContext context) {
    final rawStyle = style;
    final foreground =
        rawStyle?.foregroundColor?.resolve(const <WidgetState>{}) ??
            Theme.of(context).colorScheme.primary;
    final background =
        rawStyle?.backgroundColor?.resolve(const <WidgetState>{});
    final baseStyle = rawStyle ?? const ButtonStyle();
    final progressStyle = baseStyle.copyWith(
      backgroundColor: background == null
          ? baseStyle.backgroundColor
          : WidgetStatePropertyAll<Color?>(background),
      foregroundColor: WidgetStatePropertyAll<Color?>(foreground),
    );
    return ValueListenableBuilder<double?>(
      valueListenable: progress,
      builder: (context, value, _) {
        return ElevatedButton(
          onPressed: null,
          style: progressStyle,
          child: CloneProgressContent(
            progress: value,
            foreground: foreground,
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

/// Content of the app-wide banner shown while a clone is running, regardless
/// of whether the notification permission is granted or the clone dialog is
/// still open.
class ActiveCloneBannerContent extends StatelessWidget {
  const ActiveCloneBannerContent({super.key});

  @override
  Widget build(BuildContext context) {
    final l10n = AppLocalizations.of(context)!;
    return ValueListenableBuilder<GitClone?>(
      valueListenable: GitClone.active,
      builder: (context, clone, _) {
        if (clone == null) return const SizedBox.shrink();
        return ValueListenableBuilder<double?>(
          valueListenable: clone.progress,
          builder: (context, progress, _) {
            final percent = ((progress ?? 0) * 100).round().clamp(0, 100).toInt();
            return Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              mainAxisSize: MainAxisSize.min,
              children: [
                Text(
                  l10n.cloningRepositoryName(clone.displayName),
                  style: const TextStyle(fontWeight: FontWeight.w600),
                ),
                const SizedBox(height: 8),
                Row(
                  children: [
                    Expanded(
                      child: ClipRRect(
                        borderRadius: BorderRadius.circular(4),
                        child: LinearProgressIndicator(
                          value: progress,
                          minHeight: 6,
                        ),
                      ),
                    ),
                    const SizedBox(width: 10),
                    Text(
                      '$percent%',
                      style: const TextStyle(fontWeight: FontWeight.w600),
                    ),
                  ],
                ),
              ],
            );
          },
        );
      },
    );
  }
}

/// Actions of the app-wide clone banner: a shortcut to enable notifications
/// when they are off and a cancel button for the running clone.
class ActiveCloneBannerActions extends StatelessWidget {
  const ActiveCloneBannerActions({super.key});

  @override
  Widget build(BuildContext context) {
    final l10n = AppLocalizations.of(context)!;
    return ValueListenableBuilder<GitClone?>(
      valueListenable: GitClone.active,
      builder: (context, clone, _) {
        if (clone == null) return const SizedBox.shrink();
        return ValueListenableBuilder<bool?>(
          valueListenable: GitClone.notificationsEnabled,
          builder: (context, enabled, _) {
            return Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                if (enabled == false)
                  TextButton(
                    onPressed: GitClone.openNotificationSettings,
                    child: Text(l10n.turnOnNotifications),
                  ),
                TextButton(
                  onPressed: () => unawaited(clone.cancel()),
                  child: Text(l10n.cancel),
                ),
              ],
            );
          },
        );
      },
    );
  }
}
