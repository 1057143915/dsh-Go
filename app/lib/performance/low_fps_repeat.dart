// SPDX-FileCopyrightText: 2026 CikeSeven
// SPDX-License-Identifier: MIT
// See THIRD_PARTY_NOTICES.md.

import 'dart:async';

import 'package:flutter/animation.dart';

/// 以固定低帧率推进一个 [AnimationController]，不让它挂在 vsync 上。
///
/// 为什么不直接用 `controller.repeat()`：`AnimationController.repeat()` 内部是一个
/// 活跃的 [Ticker]，而活跃的 Ticker 会让 `SchedulerBinding` **每一帧**都请求新帧
/// （`scheduleFrame`），哪怕回调里什么都不画。于是屏幕合成端始终看得到一条连续的
/// 帧流，LTPO/ARR 就会把面板顶到 120Hz —— App 侧再投票 60Hz 也没用。
///
/// 这里改成 [Timer.periodic] 按固定间隔直接写 `controller.value`：每次赋值只标脏
/// 一帧，帧与帧之间是空档，合成端有机会降频。视觉上是"低帧率动效"，呼吸、脉冲、
/// 依次扫光这类缓慢循环看不出来（30fps 以下才勉强可辨）。
///
/// 默认 40ms ≈ 25fps。想更省电可以用 50ms（20fps）。
class LowFpsRepeat {
  LowFpsRepeat(
    this.controller, {
    this.period = const Duration(milliseconds: 40),
    this.pingPong = true,
    bool enabled = true,
  }) {
    _enabled = enabled;
    if (_enabled) _start();
  }

  final AnimationController controller;

  /// 每帧间隔。
  final Duration period;

  /// true = 0→1→0 往返（`repeat(reverse: true)`）；false = 0→1 后跳回（`repeat()`）。
  final bool pingPong;

  Timer? _timer;

  /// 周期内相位 0→1。用累加而不是真实时钟：测试里 Timer 走假时钟，
  /// Stopwatch 不会。
  double _phase = 0;
  bool _enabled = true;

  bool get enabled => _enabled;

  /// 跟随 `TickerMode` / 减少动效开关：关掉就停在当前相位，不产生任何帧。
  void setEnabled(bool value) {
    if (value == _enabled) return;
    _enabled = value;
    if (value) {
      _start();
    } else {
      _stop();
    }
  }

  void _start() {
    if (_timer != null) return;
    controller.stop();
    _timer = Timer.periodic(period, (_) => _step());
    _step();
  }

  void _stop() {
    _timer?.cancel();
    _timer = null;
  }

  void _step() {
    final duration = controller.duration;
    if (duration == null || duration.inMicroseconds <= 0) return;
    final cycle = duration.inMicroseconds * (pingPong ? 2 : 1);
    _phase = (_phase + period.inMicroseconds / cycle) % 1;
    final value = pingPong ? (_phase < 0.5 ? _phase * 2 : 2 - _phase * 2) : _phase;
    controller.value = value.clamp(0.0, 1.0);
  }

  void dispose() => _stop();
}
