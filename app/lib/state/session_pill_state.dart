import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:shared_preferences/shared_preferences.dart';

/// 「显示会话权限胶囊」开关的持久化键（权限页写入，聊天页读取）。
const String kPrefSessionPill = 'session_perm_pill_visible';

/// 聊天页是否显示「完全权限」/「自动允许中」胶囊（会话权限）。
///
/// 权限页开关改它、聊天页 watch 它——跨页面即时生效，不用重启 App。
/// 关掉这个只管会话权限那几颗，输入条上的生成胶囊照旧。
final sessionPillVisibleProvider =
    NotifierProvider<SessionPillNotifier, bool>(SessionPillNotifier.new);

class SessionPillNotifier extends Notifier<bool> {
  /// 启动时读到的值。main() 在 runApp 之前 preload，首帧就是最终状态。
  static bool _initial = true;

  /// 启动时从本地偏好载入一次；读失败保持默认（显示）。
  static Future<void> preload() async {
    try {
      final p = await SharedPreferences.getInstance();
      _initial = p.getBool(kPrefSessionPill) ?? true;
    } catch (_) {
      // 读不到就按默认值来，不影响聊天。
    }
  }

  @override
  bool build() => _initial;

  void set(bool value) {
    _initial = value;
    state = value;
  }
}
