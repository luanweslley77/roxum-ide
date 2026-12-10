import 'package:material_ui/material_ui.dart';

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
  double _progress = 0.0;

  void _setProgress(double progress) {
    if (!mounted) return;
    setState(() => _progress = progress.clamp(0.0, 1.0));
  }

  Future<void> _start() async {
    if (_cloning) return;
    setState(() {
      _cloning = true;
      _progress = 0.0;
    });
    try {
      await widget.onStart(_setProgress);
    } finally {
      if (mounted) setState(() => _cloning = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final percentage = (_progress * 100).round();
    return ElevatedButton(
      onPressed: _cloning ? null : _start,
      style: widget.style,
      child: _cloning
          ? Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                SizedBox.square(
                  dimension: 16,
                  child: CircularProgressIndicator(
                    value: _progress,
                    strokeWidth: 2,
                  ),
                ),
                const SizedBox(width: 10),
                Text('$percentage%'),
              ],
            )
          : widget.idleChild,
    );
  }
}
