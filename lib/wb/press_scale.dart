import 'package:flutter/gestures.dart';
import 'package:flutter/material.dart';

/// Leaves gestures, focus and accessibility to the wrapped button.
/// A quick tap still completes the press, without delaying the action.
class PressScale extends StatefulWidget {
  const PressScale({super.key, required this.child, this.scale = .92, this.enabled = true});

  final Widget child;
  final double scale;
  final bool enabled;

  @override
  State<PressScale> createState() => _PressScaleState();
}

class _PressScaleState extends State<PressScale> with SingleTickerProviderStateMixin {
  late final AnimationController _press;
  late final CurvedAnimation _curve;

  @override
  void initState() {
    super.initState();
    _press = AnimationController(
      vsync: this,
      duration: const Duration(milliseconds: 75),
      reverseDuration: const Duration(milliseconds: 240),
    );
    _curve = CurvedAnimation(parent: _press, curve: Curves.easeOut, reverseCurve: Curves.easeInBack);
  }

  int? _pointer;
  Offset _origin = Offset.zero;

  void _down(PointerDownEvent event) {
    if (_pointer != null) return;
    _pointer = event.pointer;
    _origin = event.position;
    _press.forward();
  }

  void _release(PointerEvent event) {
    if (event.pointer != _pointer) return;
    _pointer = null;
    if (event is PointerUpEvent) {
      _press.forward().then((_) => _press.reverse());
    } else {
      _press.reverse();
    }
  }

  @override
  void dispose() {
    _curve.dispose();
    _press.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final active = widget.enabled && !MediaQuery.disableAnimationsOf(context);
    return Listener(
      onPointerDown: active ? _down : null,
      onPointerUp: _release,
      onPointerCancel: _release,
      onPointerMove: (event) {
        if ((event.position - _origin).distance > kTouchSlop) _release(event);
      },
      child: ScaleTransition(
        scale: active
            ? Tween(begin: 1.0, end: widget.scale).animate(_curve)
            : const AlwaysStoppedAnimation(1.0),
        child: widget.child,
      ),
    );
  }
}
