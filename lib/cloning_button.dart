import 'package:material_ui/material_ui.dart';
import 'package:roxum/ui/widgets/clone_status.dart';

class CloningButton extends StatefulWidget {
  const CloningButton({
    super.key,
    required this.idleChild,
    required this.onStart,
    this.style,
  });

  final Widget idleChild;
  final Future<void> Function(void Function(double progress) onProgress) onStart;
  final ButtonStyle? style;

  @override
  State<CloningButton> createState() => _CloningButtonState();
}

class _CloningButtonState extends State<CloningButton> {
  bool _cloning = false;
  double? _progress;

  void _setProgress(double progress) {
    if (!mounted) return;
    setState(() => _progress = progress.clamp(0.0, 1.0));
  }

  Future<void> _start() async {
    if (_cloning) return;
    setState(() {
      _cloning = true;
      _progress = null;
    });
    try {
      await widget.onStart(_setProgress);
    } finally {
      if (mounted) {
        setState(() {
          _cloning = false;
          _progress = null;
        });
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final rawStyle = widget.style;
    final foreground =
        rawStyle?.foregroundColor?.resolve(const <WidgetState>{}) ??
            Theme.of(context).colorScheme.primary;
    final background =
        rawStyle?.backgroundColor?.resolve(const <WidgetState>{});
    // Keep the button filled while it is cloning instead of falling back to
    // the default grey disabled style, which hid the percentage text.
    final busyStyle = _cloning && rawStyle != null
        ? rawStyle.copyWith(
            backgroundColor: background == null
                ? rawStyle.backgroundColor
                : WidgetStatePropertyAll<Color?>(background),
            foregroundColor: WidgetStatePropertyAll<Color?>(foreground),
          )
        : rawStyle;
    return ElevatedButton(
      onPressed: _cloning ? null : _start,
      style: busyStyle,
      child: _cloning
          ? CloneProgressContent(progress: _progress, foreground: foreground)
          : widget.idleChild,
    );
  }
}
