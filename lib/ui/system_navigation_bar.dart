import 'dart:async';
import 'dart:math' as math;

import 'package:flutter/foundation.dart';
import 'package:flutter/gestures.dart';
import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';

/// How the Android navigation bar behaves while the app is in the foreground.
enum NavigationBarMode {
  /// Hidden until the user swipes from the bottom edge, then it slides over
  /// the interface.
  overlay('Overlay'),

  /// Hidden until the user swipes from the bottom edge; the interface moves
  /// up to leave room for the bar.
  push('Push content up'),

  /// Always visible below the interface.
  always('Always visible');

  const NavigationBarMode(this.label);

  final String label;

  static NavigationBarMode fromName(Object? name) {
    return switch (name) {
      'push' => NavigationBarMode.push,
      'always' => NavigationBarMode.always,
      _ => NavigationBarMode.overlay,
    };
  }
}

class SystemNavigationBar {
  SystemNavigationBar._();

  static const MethodChannel _channel = MethodChannel('roxum/system_ui');

  static final ValueNotifier<NavigationBarMode> mode =
      ValueNotifier(NavigationBarMode.overlay);

  static bool get _isAndroid =>
      !kIsWeb && defaultTargetPlatform == TargetPlatform.android;

  /// Applies the navigation bar mode on Android. Flutter cannot express a
  /// visible status bar together with a hidden navigation bar that only
  /// appears on an edge swipe, so the host activity owns the system bars. On
  /// other platforms the caller keeps using the Flutter system chrome API.
  static Future<void> configure(
    NavigationBarMode value, {
    bool keepVisibleWithKeyboard = false,
  }) async {
    mode.value = value;
    if (!_isAndroid) return;
    await _channel.invokeMethod<void>('setNavigationBarMode', {
      'mode': value.name,
      'keepVisibleWithKeyboard': keepVisibleWithKeyboard,
    });
  }

  /// Tells the activity whether the keyboard is open, so it can keep the
  /// navigation bar visible while typing when that option is enabled.
  static Future<void> setKeyboardVisible(bool visible) async {
    if (!_isAndroid) return;
    await _channel.invokeMethod<void>('setKeyboardVisible', {
      'visible': visible,
    });
  }

  /// Hides the navigation bar again after it was revealed by an edge swipe.
  static Future<void> hide() async {
    if (!_isAndroid) return;
    await _channel.invokeMethod<void>('hideNavigationBar');
  }
}

/// Applies the bottom inset of the Android navigation bar to the interface.
///
/// In [NavigationBarMode.overlay] and [NavigationBarMode.always] the system
/// reports the inset and this widget does nothing. In
/// [NavigationBarMode.push] the bar is hidden by default but reports its inset
/// when the user reveals it, so the inset is animated here and the interface
/// moves up instead of being covered. The bar is hidden again after a short
/// delay so the interface returns to the full height.
class SystemNavigationBarInset extends StatefulWidget {
  const SystemNavigationBarInset({super.key, required this.child});

  final Widget child;

  @override
  State<SystemNavigationBarInset> createState() =>
      _SystemNavigationBarInsetState();
}

class _SystemNavigationBarInsetState extends State<SystemNavigationBarInset> {
  bool? _keyboardVisible;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final visible = MediaQuery.viewInsetsOf(context).bottom > 0;
    if (visible == _keyboardVisible) return;
    _keyboardVisible = visible;
    unawaited(SystemNavigationBar.setKeyboardVisible(visible));
  }

  @override
  Widget build(BuildContext context) {
    return ValueListenableBuilder<NavigationBarMode>(
      valueListenable: SystemNavigationBar.mode,
      builder: (context, mode, child) {
        // The bar cannot be hidden in always mode, so there is nothing to do
        // on a tap there. In the other modes an empty tap hides a revealed
        // bar, while a tap on a control is handled by that control and leaves
        // the bar to its normal timeout. Keeping this wrapper in always mode
        // avoids re-inflating the navigator when switching between always and
        // overlay.
        final content = mode == NavigationBarMode.push
            ? _PushContentInset(child: child!)
            : _HideBarOnEmptyTap(
                enabled: mode != NavigationBarMode.always,
                child: child!,
              );
        // The swipe that reveals the hidden bar starts in the bottom edge
        // gesture area and is also delivered to the app, which would scroll
        // the content underneath it. Claiming upward drags in that band keeps
        // the reveal from moving the interface; taps and downward drags are
        // left to the content. Upward drags that start inside the band are
        // deliberately not delivered to the content either.
        final edgeHeight = math.max(
          _minimumBottomEdgeHeight,
          MediaQuery.systemGestureInsetsOf(context).bottom,
        );
        return Stack(
          fit: StackFit.expand,
          children: [
            content,
            if (mode != NavigationBarMode.always)
              Positioned(
                left: 0,
                right: 0,
                bottom: 0,
                height: edgeHeight,
                child: const _EdgeDragBlocker(),
              ),
          ],
        );
      },
      child: widget.child,
    );
  }
}

/// Minimum height of the bottom edge band in which Android starts the swipe
/// that reveals a hidden navigation bar. Devices that report a larger system
/// gesture inset use that value instead.
const double _minimumBottomEdgeHeight = 24;

class _EdgeDragBlocker extends StatelessWidget {
  const _EdgeDragBlocker();

  @override
  Widget build(BuildContext context) {
    final settings = MediaQuery.maybeGestureSettingsOf(context);
    return RawGestureDetector(
      behavior: HitTestBehavior.translucent,
      excludeFromSemantics: true,
      gestures: <Type, GestureRecognizerFactory>{
        _UpwardDragGestureRecognizer:
            GestureRecognizerFactoryWithHandlers<_UpwardDragGestureRecognizer>(
          () => _UpwardDragGestureRecognizer(),
          (instance) => instance
            ..gestureSettings = settings
            ..onStart = (_) {},
        ),
      },
      child: const SizedBox.expand(),
    );
  }
}

/// A vertical drag that only wins the arena when the pointer moves towards the
/// top of the screen. The bottom edge swipe that reveals the navigation bar is
/// upward, so downward drags that start near the bottom keep scrolling the
/// content as usual.
class _UpwardDragGestureRecognizer extends VerticalDragGestureRecognizer {
  @override
  bool hasSufficientGlobalDistanceToAccept(
    PointerDeviceKind pointerDeviceKind,
    double? deviceTouchSlop,
  ) {
    if (globalDistanceMoved >= 0) return false;
    return super.hasSufficientGlobalDistanceToAccept(
      pointerDeviceKind,
      deviceTouchSlop,
    );
  }
}

class _PushContentInset extends StatefulWidget {
  const _PushContentInset({required this.child});

  final Widget child;

  @override
  State<_PushContentInset> createState() => _PushContentInsetState();
}

class _PushContentInsetState extends State<_PushContentInset> {
  static const Duration _animationDuration = Duration(milliseconds: 250);
  static const Duration _autoHideDelay = Duration(seconds: 3);

  Timer? _autoHideTimer;
  bool _barVisible = false;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final bottom = MediaQuery.paddingOf(context).bottom;
    _barVisible = bottom > 0;
    if (bottom <= 0) {
      _autoHideTimer?.cancel();
      _autoHideTimer = null;
      return;
    }
    _autoHideTimer ??= Timer(_autoHideDelay, _hideNavigationBar);
  }

  void _hideNavigationBar() {
    _autoHideTimer = null;
    unawaited(SystemNavigationBar.hide());
  }

  /// The gesture arena only hands a tap to this detector when no descendant
  /// control claimed it. Empty taps hide the bar right away; taps that reached
  /// a button, tile or field are left to the normal auto hide timeout.
  void _hideBarOnEmptyTap() {
    if (!_barVisible) return;
    _autoHideTimer?.cancel();
    _autoHideTimer = null;
    unawaited(SystemNavigationBar.hide());
  }

  @override
  void dispose() {
    _autoHideTimer?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final media = MediaQuery.of(context);
    return _HideBarOnEmptyTap(
      onEmptyTap: _hideBarOnEmptyTap,
      child: TweenAnimationBuilder<double>(
        tween: Tween<double>(end: media.padding.bottom),
        duration: _animationDuration,
        curve: Curves.easeOutCubic,
        builder: (context, bottom, child) {
          return MediaQuery(
            data: media.copyWith(
              padding: media.padding.copyWith(bottom: bottom),
            ),
            child: child!,
          );
        },
        child: widget.child,
      ),
    );
  }
}

/// Hides a revealed navigation bar on taps that no control handled. The bar is
/// transient in overlay mode, so the app cannot tell from the insets whether it
/// is on screen; hiding an already hidden bar is a no-op. Push mode passes
/// [onEmptyTap] so it can also cancel its auto hide timer.
class _HideBarOnEmptyTap extends StatelessWidget {
  const _HideBarOnEmptyTap({
    required this.child,
    this.onEmptyTap,
    this.enabled = true,
  });

  final Widget child;
  final VoidCallback? onEmptyTap;
  final bool enabled;

  static void _hideBar() {
    unawaited(SystemNavigationBar.hide());
  }

  @override
  Widget build(BuildContext context) {
    return GestureDetector(
      behavior: HitTestBehavior.translucent,
      excludeFromSemantics: true,
      onTap: enabled ? (onEmptyTap ?? _hideBar) : null,
      child: child,
    );
  }
}
