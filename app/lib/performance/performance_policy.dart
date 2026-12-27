/// A default profile, not a benchmark score. Android owns the classification.
enum DeviceTier { low, medium, high }

enum PerformanceMode { auto, full, light }

class PerformanceSnapshot {
  const PerformanceSnapshot({
    this.sequence = -1,
    this.device = const {},
    this.thermal = const {},
    this.loaded = false,
    this.available = false,
  });

  factory PerformanceSnapshot.fromMap(Map<Object?, Object?> raw) {
    Map<String, Object?> section(Object? value) => value is Map
        ? {
            for (final entry in value.entries)
              if (entry.key is String) entry.key as String: entry.value,
          }
        : const {};
    return PerformanceSnapshot(
      sequence: (raw['sequence'] as num?)?.toInt() ?? 0,
      device: section(raw['device']),
      thermal: section(raw['thermal']),
      loaded: raw['device'] is Map,
      available: true,
    );
  }

  final int sequence;
  final Map<String, Object?> device;
  final Map<String, Object?> thermal;
  final bool loaded;
  final bool available;

  DeviceTier get tier => DeviceTier.values.asNameMap()[device['tier']] ?? DeviceTier.medium;
  bool get thermalLightweight => thermal['lightweight'] == true;

  Map<String, Object?> toMap() => {'available': available, 'loaded': loaded, 'device': device, 'thermal': thermal};
}

/// 屏幕刷新率(设置 → 性能)。有些系统把第三方 App 默认压在 60Hz;App 一旦声明
/// 自己管刷新率,系统就会把开关显示成「应用内设置」——所以这里必须真的给用户一个
/// 选择,包括「跟随系统」把决定权还回去。
enum RefreshRateMode {
  /// 动画、滚动、流式输出时用屏幕最高刷新率;停下来交回系统。
  auto,

  /// 一直用最高刷新率。
  max,

  /// 不声明偏好,完全由系统的刷新率设置决定。
  system,
}

/// Null per-feature values mean "use the current profile". Defaults are never persisted.
class PerformancePrefs {
  const PerformancePrefs({
    this.mode = PerformanceMode.auto,
    this.blur,
    this.animations,
    this.fluid,
    this.progressiveBlur,
    this.textShimmer,
    this.textScramble,
    this.dynamicToolbar,
    this.thinkingOrb,
    this.streamedReveal,
    this.thinkingTicker,
    this.stallDot,
    this.listFollow,
    this.activityWhale,
    this.statusDot,
    this.progressHalo,
    this.skeleton,
    this.refreshRate = RefreshRateMode.auto,
    this.frameCache = true,
    this.loaded = false,
  });

  final PerformanceMode mode;
  final bool? blur;
  final bool? animations;

  /// 灵动动效(见 `AppMotion.fluid`)。
  final bool? fluid;

  /// 渐进边缘模糊(见 `AppMotion.progressiveBlur`)。
  final bool? progressiveBlur;

  /// 思考与执行状态文字扫光(见 `AppMotion.textShimmer`)。
  final bool? textShimmer;

  /// 标题与状态切换字符解码出场(见 `AppMotion.textScramble`,默认关闭)。
  final bool? textScramble;

  /// 弹出与展开工具栏弹簧动效(见 `AppMotion.dynamicToolbar`)。
  final bool? dynamicToolbar;
  final bool? thinkingOrb;
  final bool? streamedReveal;
  final bool? thinkingTicker;
  final bool? stallDot;
  final bool? listFollow;
  final bool? activityWhale;
  final bool? statusDot;
  final bool? progressHalo;
  final bool? skeleton;
  final RefreshRateMode refreshRate;

  /// HarmonyOS's engine holds back one frame to smooth rate changes, at slightly more touch
  /// delay. A switch because the difference can only be judged on a device.
  final bool frameCache;
  final bool loaded;

  /// Whether any per-effect override is active instead of following the profile.
  bool get hasEffectOverrides =>
      blur != null ||
      animations != null ||
      fluid != null ||
      progressiveBlur != null ||
      textShimmer != null ||
      textScramble != null ||
      dynamicToolbar != null ||
      thinkingOrb != null ||
      streamedReveal != null ||
      thinkingTicker != null ||
      stallDot != null ||
      listFollow != null ||
      activityWhale != null ||
      statusDot != null ||
      progressHalo != null ||
      skeleton != null;

  PerformancePrefs copyWith({
    PerformanceMode? mode,
    bool? blur,
    bool? animations,
    bool? fluid,
    bool? progressiveBlur,
    bool? textShimmer,
    bool? textScramble,
    bool? dynamicToolbar,
    bool? thinkingOrb,
    bool? streamedReveal,
    bool? thinkingTicker,
    bool? stallDot,
    bool? listFollow,
    bool? activityWhale,
    bool? statusDot,
    bool? progressHalo,
    bool? skeleton,
    RefreshRateMode? refreshRate,
    bool? frameCache,
    bool? loaded,
    bool resetEffects = false,
  }) => PerformancePrefs(
    mode: mode ?? this.mode,
    blur: resetEffects ? null : blur ?? this.blur,
    animations: resetEffects ? null : animations ?? this.animations,
    fluid: resetEffects ? null : fluid ?? this.fluid,
    progressiveBlur: resetEffects ? null : progressiveBlur ?? this.progressiveBlur,
    textShimmer: resetEffects ? null : textShimmer ?? this.textShimmer,
    textScramble: resetEffects ? null : textScramble ?? this.textScramble,
    dynamicToolbar: resetEffects ? null : dynamicToolbar ?? this.dynamicToolbar,
    thinkingOrb: resetEffects ? null : thinkingOrb ?? this.thinkingOrb,
    streamedReveal: resetEffects ? null : streamedReveal ?? this.streamedReveal,
    thinkingTicker: resetEffects ? null : thinkingTicker ?? this.thinkingTicker,
    stallDot: resetEffects ? null : stallDot ?? this.stallDot,
    listFollow: resetEffects ? null : listFollow ?? this.listFollow,
    activityWhale: resetEffects ? null : activityWhale ?? this.activityWhale,
    statusDot: resetEffects ? null : statusDot ?? this.statusDot,
    progressHalo: resetEffects ? null : progressHalo ?? this.progressHalo,
    skeleton: resetEffects ? null : skeleton ?? this.skeleton,
    refreshRate: refreshRate ?? this.refreshRate,
    frameCache: frameCache ?? this.frameCache,
    loaded: loaded ?? this.loaded,
  );
}

class PerformanceDefaults {
  const PerformanceDefaults({
    required this.lightweight,
    required this.blur,
    required this.reduceMotion,
    required this.fluidMotion,
    this.progressiveBlur = false,
    this.textShimmer = false,
    this.textScramble = false,
    this.dynamicToolbar = false,
    this.thinkingOrb = false,
    this.streamedReveal = false,
    this.thinkingTicker = false,
    this.stallDot = false,
    this.listFollow = false,
    this.activityWhale = true,
    this.statusDot = true,
    this.progressHalo = true,
    this.skeleton = true,
    required this.petEnabled,
    required this.autoStartLocal,
    required this.recommendRemote,
  });

  factory PerformanceDefaults.resolve(PerformanceSnapshot snapshot, PerformancePrefs prefs) {
    final light =
        snapshot.thermalLightweight ||
        switch (prefs.mode) {
          PerformanceMode.auto => snapshot.tier == DeviceTier.low,
          PerformanceMode.full => false,
          PerformanceMode.light => true,
        };
    final blur = prefs.blur ?? !light;
    final reduceMotion = !(prefs.animations ?? !light);
    final fluid = !reduceMotion && (prefs.fluid ?? !light);
    return PerformanceDefaults(
      lightweight: light,
      blur: blur,
      reduceMotion: reduceMotion,
      fluidMotion: fluid,
      progressiveBlur: blur && !reduceMotion && (prefs.progressiveBlur ?? !light),
      textShimmer: !reduceMotion && (prefs.textShimmer ?? !light),
      textScramble: !reduceMotion && (prefs.textScramble ?? false),
      dynamicToolbar: !reduceMotion && (prefs.dynamicToolbar ?? !light),
      thinkingOrb: !reduceMotion && (prefs.thinkingOrb ?? !light),
      streamedReveal: !reduceMotion && (prefs.streamedReveal ?? fluid),
      thinkingTicker: !reduceMotion && (prefs.thinkingTicker ?? fluid),
      stallDot: !reduceMotion && (prefs.stallDot ?? fluid),
      listFollow: !reduceMotion && (prefs.listFollow ?? fluid),
      // 这四处原本不受灵动档控制，默认保持开启，只提供关闭能力。
      activityWhale: !reduceMotion && (prefs.activityWhale ?? true),
      statusDot: !reduceMotion && (prefs.statusDot ?? true),
      progressHalo: !reduceMotion && (prefs.progressHalo ?? true),
      skeleton: !reduceMotion && (prefs.skeleton ?? true),
      petEnabled: !light,
      autoStartLocal: !light,
      recommendRemote: light || snapshot.tier == DeviceTier.low,
    );
  }

  final bool lightweight;
  final bool blur;
  final bool reduceMotion;

  /// 灵动档:动效没关,且用户选了或当前档位默认开(低端机、发热时默认关)。
  final bool fluidMotion;

  /// 渐进边缘模糊:模糊与动效都未关时按档位或覆盖生效。
  final bool progressiveBlur;

  /// 思考与执行状态文字扫光。
  final bool textShimmer;

  /// 标题与状态切换字符解码出场(默认关闭,保留原效果)。
  final bool textScramble;

  /// 弹出与展开工具栏弹簧过渡。
  final bool dynamicToolbar;
  final bool thinkingOrb;
  final bool streamedReveal;
  final bool thinkingTicker;
  final bool stallDot;
  final bool listFollow;
  final bool activityWhale;
  final bool statusDot;
  final bool progressHalo;
  final bool skeleton;
  final bool petEnabled;
  final bool autoStartLocal;
  final bool recommendRemote;

  /// Reserved for 7b. No tier opts into extra background residency by default.
  bool get keepEngineInBackground => false;

  Map<String, Object?> toMap() => {
    'lightweight': lightweight,
    'blur': blur,
    'reduceMotion': reduceMotion,
    'fluidMotion': fluidMotion,
    'progressiveBlur': progressiveBlur,
    'textShimmer': textShimmer,
    'textScramble': textScramble,
    'dynamicToolbar': dynamicToolbar,
    'thinkingOrb': thinkingOrb,
    'streamedReveal': streamedReveal,
    'thinkingTicker': thinkingTicker,
    'stallDot': stallDot,
    'listFollow': listFollow,
    'activityWhale': activityWhale,
    'statusDot': statusDot,
    'progressHalo': progressHalo,
    'skeleton': skeleton,
    'petEnabledDefault': petEnabled,
    'autoStartLocalDefault': autoStartLocal,
    'recommendRemote': recommendRemote,
    'keepEngineInBackgroundDefault': keepEngineInBackground,
  };
}
