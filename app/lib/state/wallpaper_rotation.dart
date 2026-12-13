// 壁纸自动更换的驱动：定时表、前台判定、切换聊天框。换图本身在
// CustomWallpaperController.rotate()（lib/state/wallpaper_state.dart），这里只管「什么时候」。
//
// 表只在前台走：切到后台就停，回前台重新计时 —— 换背景只在看得见的时候有意义，也省电。
// 没有后台任务，不申请任何权限。

import 'dart:async';

import 'package:flutter/gestures.dart' show GestureBinding, PointerDownEvent, PointerEvent, PointerMoveEvent;
import 'package:flutter/widgets.dart' show WidgetsBinding;
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../wallpaper/wallpaper_pool.dart';
import 'wallpaper_state.dart';

/// 「手在动」的门：手指按下或滑动之后的一小段内算忙，这期间不换壁纸 ——
/// 免得一次烘焙正好压在你正滑动的帧上。手指抬起后滑行还会有余势，所以留了余量。
abstract final class WallpaperTouchGate {
  static DateTime? _last;
  static const hold = Duration(milliseconds: 800);

  static void note() => _last = DateTime.now();

  static bool get busy {
    final at = _last;
    return at != null && DateTime.now().difference(at) < hold;
  }
}

/// 由 [DshApp] 持有：设置变了调 [sync]，前后台切换调 [setForeground]，当前会话变了调
/// [onSessionChanged]。
class WallpaperRotationOwner {
  WallpaperRotationOwner(this._ref) {
    // 全局指针路由：不碰任何 widget 树，按下/滑动都能收到。
    GestureBinding.instance.pointerRouter.addGlobalRoute(_onPointer);
  }

  final Ref _ref;

  void _onPointer(PointerEvent event) {
    if (event is PointerDownEvent || event is PointerMoveEvent) WallpaperTouchGate.note();
  }

  Timer? _timer;
  Timer? _chatTimer;

  /// 表对的是哪个间隔（秒）；间隔变了才重建。
  int? _forSeconds;

  WallpaperPool _pool = const WallpaperPool();
  bool _foreground = true;

  /// 池的设置变了（启动时读到、设置页改了）：按需起表或停表。
  void sync(WallpaperPool? pool) {
    _pool = pool ?? const WallpaperPool();
    _apply();
  }

  /// 前后台切换。
  void setForeground(bool foreground) {
    if (_foreground == foreground) return;
    _foreground = foreground;
    _apply();
  }

  /// 切换了聊天框。开着这一档才换。
  ///
  /// 「切话题换壁纸」优先于「手在动就不换」：切话题那一下本身就是一次点击，会把
  /// 手势门设成忙碌，如果照常让门拦，这一档就永远被自己的点击挡掉。所以这里绕过门，
  /// 只留 180ms 让页面切换先起步，避免和切页动画抢同一帧。
  void onSessionChanged() {
    if (!_pool.has(WallpaperPoolTrigger.chat)) return;
    _chatTimer?.cancel();
    _chatTimer = Timer(
      const Duration(milliseconds: 180),
      () => unawaited(_rotate(ignoreTouch: true)),
    );
  }

  void _apply() {
    final wanted = _foreground && _pool.has(WallpaperPoolTrigger.interval);
    if (!wanted) {
      _timer?.cancel();
      _timer = null;
      _forSeconds = null;
      return;
    }
    if (_timer != null && _forSeconds == _pool.seconds) return;
    _timer?.cancel();
    _forSeconds = _pool.seconds;
    _timer = Timer.periodic(Duration(seconds: _pool.seconds), (_) => unawaited(_rotate()));
  }

  /// 换一张；池没设好、文件夹空、图都读不出来时什么也不做（rotate 自己判断）。
  ///
  /// 输入法弹着的时候这一拍跳过：换壁纸要在主 isolate 上烘焙一整张新图，正好和
  /// 输入法的动画、聊天页重建抢同一帧，是「开合键盘时掉帧」最容易撞上的组合。
  /// 让一拍就够 —— 下一拍（池的间隔）会照常换。
  Future<void> _rotate({bool ignoreTouch = false}) async {
    // 键盘弹着让过这一拍（换图要和输入法动画抢帧）；手在按/滑也让过 ——
    // 除非是「切话题」这一档，它优先于手势门。
    if (_imeOpen()) return;
    if (!ignoreTouch && WallpaperTouchGate.busy) return;
    final notifier = _ref.read(customWallpaperProvider.notifier);
    final changed = await notifier.rotate();
    if (!changed) return;
    // 换完再预烘焙下一张：等这一帧画完，且确认手已经离开屏幕。
    // 切话题那一档换完时手还按着（门是忙的），所以这里最多等四次再烘。
    _schedulePrepare(notifier);
  }

  /// 等手离开屏幕再预烘焙；连等四次（每次 500ms）还没空就算了，下一拍轮换会补上。
  void _schedulePrepare(CustomWallpaperController notifier) {
    var tries = 0;
    void attempt() {
      if (_imeOpen() || WallpaperTouchGate.busy) {
        if (++tries < 4) Timer(const Duration(milliseconds: 500), attempt);
        return;
      }
      unawaited(notifier.prepareNext());
    }

    Timer(const Duration(milliseconds: 500), attempt);
  }

  static bool _imeOpen() {
    try {
      final views = WidgetsBinding.instance.platformDispatcher.views;
      return views.isNotEmpty && views.first.viewInsets.bottom > 0;
    } catch (_) {
      return false;
    }
  }

  void dispose() {
    _timer?.cancel();
    _timer = null;
    _chatTimer?.cancel();
    _chatTimer = null;
    GestureBinding.instance.pointerRouter.removeGlobalRoute(_onPointer);
  }
}

final wallpaperRotationProvider = Provider<WallpaperRotationOwner>((ref) {
  final owner = WallpaperRotationOwner(ref);
  ref.onDispose(owner.dispose);
  return owner;
});
