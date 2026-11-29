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

  /// Navigation bar size reported by the host activity while it is visible.
  /// Some vendor builds do not dispatch the inset back to Flutter when the bar
  /// hides, so the push mode uses this value instead of the window inset.
  static final ValueNotifier<double> revealedInset = ValueNotifier<double>(0);

  static bool hasReportedInset = false;
  static bool _listening = false;

  static void _ensureListener() {
    if (_listening) return;
    _listening = true;
    _channel.setMethodCallHandler((call) async {
      if (call.method == 'navigationBarInset') {
        hasReportedInset = true;
        revealedInset.value = (call.arguments as num?)?.toDouble() ?? 0;
      }
    });
  }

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
    _ensureListener();
    mode.value = value;
    revealedInset.value = 0;
    hasReportedInset = false;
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
    hasReportedInset = true;
    revealedInset.value = 0;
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
        // on a tap there. In the other modes any touch on the app hides a
        // revealed bar right away; taps that landed on a control still reach
        // that control because the listener does not claim the pointer.
        // Keeping this wrapper in always mode avoids re-inflating the navigator
        // when switching between always and overlay.
        //
        // The non transient system bar behavior used by push also reports the
        // bar inset while the bar is visible. Overlay keeps the content edge
        // to edge by clearing that bottom inset, so the bar slides over the
        // interface instead of moving it.
        final media = MediaQuery.of(context);
        final content = mode == NavigationBarMode.push
            ? _PushContentInset(child: child!)
            : _HideBarOnTouch(
                enabled: mode != NavigationBarMode.always,
                child: MediaQuery(
                  data: mode == NavigationBarMode.overlay
                      ? media.copyWith(
                          padding: media.padding.copyWith(bottom: 0),
                        )
                      : media,
                  child: child!,
                ),
              );
        // The swipe that reveals the hidden bar starts in the bottom edge
        // gesture area and is also delivered to the app, which would scroll
        // the content underneath it. Claiming upward drags in that band keeps
        // the reveal from moving the interface; taps and downward drags are
        // left to the content. Upward drags that start inside the band are
        // deliberately not delivered to the content either.
        //
        // With gesture navigation the system also uses the left and right
        // edges for the back gesture, so inward horizontal drags starting
        // there are claimed in the same way. Those bands are only added when
        // the system reports a side gesture inset; with three button
        // navigation horizontal swipes from the edge keep working.
        final insets = MediaQuery.systemGestureInsetsOf(context);
        final bottomEdgeHeight = math.max(
          _minimumBottomEdgeHeight,
          insets.bottom,
        );
        final leftEdgeWidth = insets.left > 0
            ? math.max(_minimumSideEdgeWidth, insets.left)
            : 0.0;
        final rightEdgeWidth = insets.right > 0
            ? math.max(_minimumSideEdgeWidth, insets.right)
            : 0.0;
        return Stack(
          fit: StackFit.expand,
          children: [
            content,
            if (mode != NavigationBarMode.always)
              Positioned(
                left: 0,
                right: 0,
                bottom: 0,
                height: bottomEdgeHeight,
                child: const _EdgeDragBlocker(
                  gesture: _EdgeGesture.bottomReveal,
                ),
              ),
            if (leftEdgeWidth > 0)
              Positioned(
                top: 0,
                bottom: 0,
                left: 0,
                width: leftEdgeWidth,
                child: const _EdgeDragBlocker(gesture: _EdgeGesture.leftBack),
              ),
            if (rightEdgeWidth > 0)
              Positioned(
                top: 0,
                bottom: 0,
                right: 0,
                width: rightEdgeWidth,
                child: const _EdgeDragBlocker(gesture: _EdgeGesture.rightBack),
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

/// Height of the band at the bottom of the screen that belongs to the system
/// navigation bar. Touches there are left to the system instead of hiding the
/// bar from the app.
const double _minimumBottomBarTouchHeight = 48;

/// Minimum width of the left and right edge bands. They are only used when the
/// system reports a side gesture inset, which happens with gesture navigation.
const double _minimumSideEdgeWidth = 24;

/// The system edge gesture a blocker claims.
enum _EdgeGesture { bottomReveal, leftBack, rightBack }

class _EdgeDragBlocker extends StatelessWidget {
  const _EdgeDragBlocker({required this.gesture});

  final _EdgeGesture gesture;

  @override
  Widget build(BuildContext context) {
    final settings = MediaQuery.maybeGestureSettingsOf(context);
    final gestures = switch (gesture) {
      _EdgeGesture.bottomReveal => _upwardDragGestures(settings),
      _EdgeGesture.leftBack => _horizontalDragGestures(settings, right: true),
      _EdgeGesture.rightBack => _horizontalDragGestures(settings, right: false),
    };
    return RawGestureDetector(
      behavior: HitTestBehavior.translucent,
      excludeFromSemantics: true,
      gestures: gestures,
      child: const SizedBox.expand(),
    );
  }
}

Map<Type, GestureRecognizerFactory> _upwardDragGestures(
  DeviceGestureSettings? settings,
) {
  return <Type, GestureRecognizerFactory>{
    _UpwardDragGestureRecognizer:
        GestureRecognizerFactoryWithHandlers<_UpwardDragGestureRecognizer>(
      () => _UpwardDragGestureRecognizer(),
      (instance) => instance
        ..gestureSettings = settings
        ..onStart = (_) {},
    ),
  };
}

Map<Type, GestureRecognizerFactory> _horizontalDragGestures(
  DeviceGestureSettings? settings, {
  required bool right,
}) {
  return <Type, GestureRecognizerFactory>{
    _DirectionalHorizontalDragGestureRecognizer:
        GestureRecognizerFactoryWithHandlers<
            _DirectionalHorizontalDragGestureRecognizer>(
      () => _DirectionalHorizontalDragGestureRecognizer(right: right),
      (instance) => instance
        ..gestureSettings = settings
        ..onStart = (_) {},
    ),
  };
}

/// A vertical drag that only wins the arena when the pointer moves towards the
/// top of the screen, which is the direction of the swipe that reveals the
/// hidden navigation bar.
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

/// A horizontal drag that only wins the arena when the pointer moves towards
/// the requested side.
class _DirectionalHorizontalDragGestureRecognizer
    extends HorizontalDragGestureRecognizer {
  _DirectionalHorizontalDragGestureRecognizer({required this.right});

  final bool right;

  @override
  bool hasSufficientGlobalDistanceToAccept(
    PointerDeviceKind pointerDeviceKind,
    double? deviceTouchSlop,
  ) {
    if (right ? globalDistanceMoved <= 0 : globalDistanceMoved >= 0) {
      return false;
    }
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
  void initState() {
    super.initState();
    SystemNavigationBar.revealedInset.addListener(_onInsetChanged);
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _updateAutoHide();
  }

  void _onInsetChanged() {
    _updateAutoHide();
  }

  double get _targetInset {
    final media = MediaQuery.of(context);
    if (media.viewInsets.bottom > 0) return media.padding.bottom;
    if (SystemNavigationBar.hasReportedInset) {
      return SystemNavigationBar.revealedInset.value;
    }
    return media.padding.bottom;
  }

  void _updateAutoHide() {
    final inset = _targetInset;
    _barVisible = inset > 0;
    if (inset <= 0) {
      _autoHideTimer?.cancel();
      _autoHideTimer = null;
    } else {
      _autoHideTimer ??= Timer(_autoHideDelay, _hideNavigationBar);
    }
    if (mounted) setState(() {});
  }

  void _hideNavigationBar() {
    _autoHideTimer = null;
    unawaited(SystemNavigationBar.hide());
  }

  /// Any touch hides a revealed bar right away. The listener does not claim
  /// the pointer, so the control underneath still receives the tap.
  void _hideBarOnTouch() {
    if (!_barVisible) return;
    _autoHideTimer?.cancel();
    _autoHideTimer = null;
    unawaited(SystemNavigationBar.hide());
  }

  @override
  void dispose() {
    SystemNavigationBar.revealedInset.removeListener(_onInsetChanged);
    _autoHideTimer?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final media = MediaQuery.of(context);
    return _HideBarOnTouch(
      onTouch: _hideBarOnTouch,
      child: TweenAnimationBuilder<double>(
        tween: Tween<double>(end: _targetInset),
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

/// Hides a revealed navigation bar on any touch above the system bar area. The
/// listener does not claim the pointer, so the control underneath still
/// receives the tap. Touches in the bottom edge band are ignored because they
/// belong to the swipe that reveals the bar or to the bar window itself.
/// Hiding an already hidden bar is a no-op; push mode passes [onTouch] so it
/// can also cancel its auto hide timer.
class _HideBarOnTouch extends StatelessWidget {
  const _HideBarOnTouch({
    required this.child,
    this.onTouch,
    this.enabled = true,
  });

  final Widget child;
  final VoidCallback? onTouch;
  final bool enabled;

  static void _hideBar() {
    unawaited(SystemNavigationBar.hide());
  }

  @override
  Widget build(BuildContext context) {
    final media = MediaQuery.of(context);
    final bottomGuard = math.max(
      _minimumBottomBarTouchHeight,
      math.max(media.padding.bottom, media.systemGestureInsets.bottom),
    );
    return Listener(
      behavior: HitTestBehavior.translucent,
      onPointerDown: enabled
          ? (event) {
              if (event.position.dy >= media.size.height - bottomGuard) return;
              (onTouch ?? _hideBar)();
            }
          : null,
      child: child,
    );
  }
}
