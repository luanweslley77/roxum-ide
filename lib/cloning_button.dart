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
    final resolved = filledProgressButtonStyle(
      context,
      widget.style,
      busy: _cloning,
    );
    return ElevatedButton(
      onPressed: _cloning ? null : _start,
      style: resolved.style,
      child: _cloning
          ? CloneProgressContent(
              progress: _progress,
              foreground: resolved.foreground,
            )
          : widget.idleChild,
    );
  }
}
