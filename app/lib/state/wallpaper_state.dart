// 设置 › 主题 › 壁纸: the user's own wallpaper (lib/wallpaper/custom_wallpaper.dart), whether it's
// the one in use, and the picture baked for the screen it's on.

import 'dart:io';

import 'dart:ui' as ui;
import 'dart:ui' show Brightness;

import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../performance/performance_state.dart';
import '../wallpaper/custom_wallpaper.dart';
import '../wallpaper/wallpaper_import.dart';
import '../wallpaper/wallpaper_pool.dart';
import '../wallpaper/wallpaper_render.dart';

export '../wallpaper/wallpaper_import.dart' show LaunchImportProblem;

final wallpaperImportProvider = Provider<WallpaperImport>((ref) => WallpaperImport());

/// 预烘焙：把池里「下一张」提前解出来烘焙好，轮换时直接上屏，不再当场烘焙。
///
/// 只在「直接用原图」那条路有效：拷副本那条路每次换图都会生成新的副本路径，
/// 键对不上就会自然回落成当场烘焙，不会出错。
abstract final class WallpaperPrebake {
  static const _max = 2;
  static final _images = <String, ui.Image>{};

  static String keyOf(CustomWallpaper w, WallpaperFrame frame) => [
    w.path,
    w.width,
    w.height,
    w.contain,
    w.guard.name,
    w.darken,
    w.blur,
    w.lighten,
    w.dim,
    w.play,
    w.video,
    frame.size.width,
    frame.size.height,
    frame.pixelRatio,
    frame.look.hashCode,
    frame.top,
    frame.bottom,
    frame.lightweight,
    frame.motion,
  ].join('|');

  /// 取走（所有权转移给调用方）。
  static ui.Image? take(String key) => _images.remove(key);

  static void put(String key, ui.Image image) {
    _images.remove(key)?.dispose();
    _images[key] = image;
    while (_images.length > _max) {
      _images.remove(_images.keys.first)?.dispose();
    }
  }

  static void clear() {
    for (final image in _images.values) {
      image.dispose();
    }
    _images.clear();
  }
}

/// 最近一次烘焙用的画面参数：backdrop 每次 build 更新，预烘焙照着它烘。
WallpaperFrame? lastWallpaperFrame;

/// Bakes for the backdrop and the settings' small phones; keeps the last decoded picture.
final wallpaperRendererProvider = Provider<WallpaperRenderer>((ref) {
  final renderer = WallpaperRenderer();
  ref.onDispose(renderer.release);
  return renderer;
});

/// The stored wallpaper (null: none chosen yet, or its file is gone).
final customWallpaperProvider = AsyncNotifierProvider<CustomWallpaperController, CustomWallpaper?>(
  CustomWallpaperController.new,
);

class CustomWallpaperController extends AsyncNotifier<CustomWallpaper?> {
  int _nextPick = 0;
  int _latestAcceptedPick = 0;
  int _useRevision = 0;
  bool _customSelected = true;
  Future<void> _pendingSave = Future.value();

  @override
  Future<CustomWallpaper?> build() => CustomWallpaper.load();

  /// 正在换另一张：同一时刻只解一张，换图期间不叠加。
  bool _rotating = false;
  bool _preparing = false;

  /// 这次启动已经换过一次（launch 那一档只认第一次）。
  bool _rotatedAtLaunch = false;

  /// 刚换过的时间：400 毫秒内的重复触发合并成一次。只挡「同一动作重复触发」，不是冷却。
  static const rotateDebounce = Duration(milliseconds: 400);
  DateTime? _lastRotate;

  /// The system picker; the pick becomes the wallpaper in use. Null when it did, else why not
  /// ([LaunchImportProblem.cancelled] included).
  Future<LaunchImportProblem?> choose() async {
    final pick = ++_nextPick;
    final useAtStart = _useRevision;
    // Read any saved appearance before opening the picker for the first time.
    if (!state.hasValue) await _current;
    final (wallpaper, problem) = await ref.read(wallpaperImportProvider).pick();
    if (wallpaper == null) return problem ?? LaunchImportProblem.unreadable;
    final current = state.value;
    if (pick < _latestAcceptedPick) {
      await WallpaperImport.removeFiles(wallpaper, kept: current);
      return LaunchImportProblem.cancelled;
    }
    _latestAcceptedPick = pick;
    // Keep current appearance, but use the new picture's framing and the new clip's volume.
    final selected = wallpaper.copyWith(
      blur: current?.blur,
      lighten: current?.lighten,
      dim: current?.dim,
      guard: current?.guard,
      play: current?.play,
      on: useAtStart == _useRevision || _customSelected,
    );
    try {
      if (!await _store(selected)) return LaunchImportProblem.unreadable;
    } on Object {
      // The preferences cache may already use the new path; keep both copies.
      return LaunchImportProblem.unreadable;
    }
    // Only now: until the new one is saved, the old file is the one the next launch reads.
    if (current != null) await WallpaperImport.removeFiles(current, kept: selected);
    return null;
  }

  /// The stored wallpaper, once it's read.
  Future<CustomWallpaper?> get _current async {
    if (state.hasValue) return state.value;
    try {
      return await future;
    } catch (_) {
      return null;
    }
  }

  /// The custom one in use (true) or the default backdrop (false); the picture stays either way.
  Future<void> use(bool custom) async {
    // A tap on Default also counts while the first ever import is still running.
    _useRevision++;
    _customSelected = custom;
    final current = state.hasValue ? state.value : await _current;
    if (current == null || current.on == custom) return;
    await _store(current.copyWith(on: custom));
  }

  /// Where the screen sits in the picture.
  Future<void> frame({required double zoom, required double alignX, required double alignY}) async {
    final current = await _current;
    if (current == null) return;
    await _store(
      current.copyWith(
        zoom: zoom.clamp(1.0, CustomWallpaper.maxZoom),
        alignX: alignX.clamp(-1.0, 1.0),
        alignY: alignY.clamp(-1.0, 1.0),
      ),
    );
  }

  Future<void> setBlur(double blur) async {
    final value = blur.clamp(0.0, 1.0);
    // 记进池：下一张换上来还是这个模糊，不会跳回默认。
    await ref.read(wallpaperPoolProvider.notifier).setBlur(value);
    final current = await _current;
    if (current == null || current.blur == value) return;
    await _store(current.copyWith(blur: value));
  }

  /// 提亮 (light mode) or 压暗 (dark mode).
  Future<void> setTone(Brightness brightness, double tone) async {
    final value = tone.clamp(0.0, 1.0);
    // 记进池：换下一张时这一档仍是这个值。
    await ref.read(wallpaperPoolProvider.notifier).setTone(brightness, value);
    final current = await _current;
    if (current == null || current.toneFor(brightness) == value) return;
    await _store(current.withTone(brightness, value));
  }

  /// 整图显示: the whole picture fits the screen, letterboxed on the page's colour.
  Future<void> setContain(bool contain) async {
    await ref.read(wallpaperPoolProvider.notifier).setContain(contain);
    final current = await _current;
    if (current == null || current.contain == contain) return;
    await _store(current.copyWith(contain: contain));
  }

  /// 压黑: black over the picture, whatever the page's brightness.
  Future<void> setDarken(double value) async {
    final clamped = value.clamp(0.0, 1.0);
    await ref.read(wallpaperPoolProvider.notifier).setDarken(clamped);
    final current = await _current;
    if (current == null || current.darken == clamped) return;
    await _store(current.copyWith(darken: clamped));
  }

  /// 文字保护: auto / textOnly / off, and remembered in the pool so a new picture keeps it.
  Future<void> setGuard(WallpaperGuard guard) async {
    await ref.read(wallpaperPoolProvider.notifier).setGuard(guard);
    final current = await _current;
    if (current == null || current.guard == guard) return;
    await _store(current.copyWith(guard: guard));
  }

  /// A clip's sound, 0 (silent) to 1.
  Future<void> setVolume(double volume) async {
    final current = await _current;
    if (current == null || current.volume == volume) return;
    await _store(current.copyWith(volume: volume.clamp(0.0, 1.0)));
  }

  /// 播放动图 / 播放视频, or its first frame only.
  Future<void> setPlay(bool play) async {
    final current = await _current;
    if (current == null || current.play == play) return;
    await _store(current.copyWith(play: play));
  }

  /// 首次把「当前这张」的观感灌进池：老版本只把 blur/lighten/dim 存池，contain / darken /
  /// 文字保护 只在壁纸对象里，换一张就丢。升级后跑一次，让池成为唯一真身。
  Future<void> adoptLookIntoPool() async {
    final current = await _current;
    if (current == null) return;
    final pool = await ref.read(wallpaperPoolProvider.future);
    await ref.read(wallpaperPoolProvider.notifier).adoptFromWallpaper(
      contain: current.contain,
      darken: current.darken,
      guard: current.guard,
      blur: current.blur,
      lighten: current.lighten,
      dim: current.dim,
      onlyIfUnset: pool,
    );
  }

  /// 每次启动: 池开着这一档就换一张。App 起来后调一次，重复调用只算一次。
  Future<void> rotateOnLaunch() async {
    if (_rotatedAtLaunch) return;
    _rotatedAtLaunch = true;
    if ((await ref.read(wallpaperPoolProvider.future)).has(WallpaperPoolTrigger.launch)) await rotate();
  }

  /// 从壁纸池随机换一张。false: 没换（没选文件夹、文件夹里没有能用的图、正在换另一张）。
  /// 没有冷却：每次切聊天框都要真换 —— 旧聊天也换，不是只在新聊天里换。
  Future<bool> rotate({bool force = false}) async {
    final pool = await ref.read(wallpaperPoolProvider.future);
    if (pool.directory.isEmpty || _rotating) return false;
    final now = DateTime.now();
    final since = _lastRotate == null ? null : now.difference(_lastRotate!);
    if (!force && since != null && since < rotateDebounce) return false;
    _rotating = true;
    try {
      // 让切屏动画先走完再解码新图：以前是切换瞬间就同步烘焙一张 1000 万像素的图，
      // 那一帧必掉。
      await Future<void>.delayed(const Duration(milliseconds: 120));
      if (!ref.mounted) return false;
      var images = pool.direct
          ? await WallpaperPool.allImages(pool.directory)
          : await WallpaperPool.images(pool.directory);
      if (pool.onlyFavorites && pool.favorites.isNotEmpty) {
        images = images.where(pool.favorites.contains).toList();
      }
      final previous = await _current;
      // 洗牌袋：一轮里每张只出现一次，放完才重洗 —— 不会再出现「某张反复出现、某张从不出现」。
      var queue = pool.queue;
      for (var attempt = 0; attempt < WallpaperPool.maxAttempts && images.isNotEmpty; attempt++) {
        final (next, rest) = WallpaperPool.next(images, queue, previous?.path);
        if (next == null) break;
        queue = rest;
        final (wallpaper, _) = pool.direct ? await _adoptDirect(next) : await _adopt(next, previous);
        if (wallpaper == null) continue; // 认不出来 / 读不出来: 换下一张再试
        // 观感全套沿用池里那套：模糊 / 提亮 / 压暗 / 压黑 / 铺满还是整图 / 文字保护。
        // 换一张不是回到默认，而是和你上一张一模一样 —— 调一次管到底。
        final blur = pool.blur ?? wallpaper.blur;
        final lighten = pool.lighten ?? wallpaper.lighten;
        final dim = pool.dim ?? wallpaper.dim;
        await _store(
          wallpaper.copyWith(
            guard: pool.guard,
            contain: pool.contain,
            darken: pool.darken,
            blur: blur,
            lighten: lighten,
            dim: dim,
          ),
        );
        await ref.read(wallpaperPoolProvider.notifier).take(next, queue: queue);
        _lastRotate = now;
        return true;
      }
      return false;
    } finally {
      _rotating = false;
    }
  }

  /// 预烘焙下一张：从洗牌袋里取出「下一张」（不消费），直接用原图那条路解出来、
  /// 按当前池的观感烘焙好，放进 [WallpaperPrebake]。轮换时 provider 直接命中，零等待。
  ///
  /// 拷副本那条路不预烘焙：每次换图会生成新的副本路径，键对不上，做了也没用。
  Future<void> prepareNext() async {
    final frame = lastWallpaperFrame;
    if (frame == null || _preparing || _rotating) return;
    final pool = await ref.read(wallpaperPoolProvider.future);
    if (pool.directory.isEmpty || !pool.direct) return;
    _preparing = true;
    ui.Image? baked;
    try {
      var images = await WallpaperPool.allImages(pool.directory);
      if (pool.onlyFavorites && pool.favorites.isNotEmpty) {
        images = images.where(pool.favorites.contains).toList();
      }
      final lightweight = ref.read(performanceDefaultsProvider.select((p) => p.lightweight));
      final on = frame.copyWith(lightweight: lightweight);
      // 双缓冲：连烘两拍，连按两次「换一张」也不会当场烘焙。
      var queue = pool.queue;
      var previous = pool.last;
      for (var ahead = 0; ahead < 2; ahead++) {
        final (path, rest) = WallpaperPool.next(images, queue, previous);
        if (path == null) break;
        queue = rest;
        previous = path;
        final (wallpaper, _) = await _adoptDirect(path);
        if (wallpaper == null) continue;
        final prepared = wallpaper.copyWith(
          guard: pool.guard,
          contain: pool.contain,
          darken: pool.darken,
          blur: pool.blur ?? wallpaper.blur,
          lighten: pool.lighten ?? wallpaper.lighten,
          dim: pool.dim ?? wallpaper.dim,
        );
        baked = await ref.read(wallpaperRendererProvider).bake(
          prepared.copyWith(volume: 0),
          on,
          moving: on.plays(prepared),
        );
        if (baked == null) continue;
        WallpaperPrebake.put(WallpaperPrebake.keyOf(prepared, on), baked);
        baked = null; // 所有权交给缓存
      }
    } catch (_) {
      baked?.dispose();
    } finally {
      _preparing = false;
    }
  }

  /// 池里的一张图走原有的导入（拷贝、认类型、取边缘色、保留观感）。
  Future<(CustomWallpaper?, LaunchImportProblem?)> _adopt(String path, CustomWallpaper? previous) async {
    try {
      return await ref.read(wallpaperImportProvider).keep(File(path).openRead(), previous: previous);
    } catch (_) {
      return (null, LaunchImportProblem.unreadable);
    }
  }

  /// 不检查那条路：原图直接当壁纸，不拷贝、不按大小和格式拦。
  Future<(CustomWallpaper?, LaunchImportProblem?)> _adoptDirect(String path) async {
    final size = await WallpaperImport.dimensions(path);
    if (size == null) return (null, LaunchImportProblem.unreadable);
    return (CustomWallpaper(path: path, width: size.$1, height: size.$2), null);
  }

  Future<bool> _store(CustomWallpaper wallpaper) {
    // Only this preference's disk writes wait. A slower save must not restore an older file path.
    final save = _pendingSave.then((_) => CustomWallpaper.save(wallpaper));
    _pendingSave = save.then<void>((_) {}, onError: (Object _) {});
    state = AsyncData(wallpaper);
    return save;
  }
}

/// The wallpaper baked for [WallpaperFrame]; null: the default backdrop (none chosen, switched
/// off, or the picture can't be read — the page never breaks over it).
final wallpaperImageProvider = FutureProvider.autoDispose.family<ui.Image?, WallpaperFrame>((ref, frame) async {
  final CustomWallpaper? wallpaper;
  try {
    // Volume doesn't change the baked poster: ignore audio-only edits.
    wallpaper = await ref.watch(customWallpaperProvider.selectAsync((w) => w?.copyWith(volume: 0)));
  } catch (_) {
    return null;
  }
  if (wallpaper == null || !wallpaper.on) return null;
  final lightweight = ref.watch(performanceDefaultsProvider.select((p) => p.lightweight));
  final on = frame.copyWith(lightweight: lightweight);
  // 预烘焙命中：换图瞬间零等待。
  final key = WallpaperPrebake.keyOf(wallpaper, on);
  final hit = WallpaperPrebake.take(key);
  if (hit != null) {
    if (!ref.mounted) {
      hit.dispose();
      return null;
    }
    ref.onDispose(hit.dispose);
    return hit;
  }
  final image = await ref.read(wallpaperRendererProvider).bake(wallpaper, on, moving: on.plays(wallpaper));
  if (!ref.mounted) {
    image?.dispose();
    return null;
  }
  if (image != null) ref.onDispose(image.dispose);
  return image;
});

/// Bakes a page's own picture ([sceneImageProvider]); apart from [wallpaperRendererProvider], so
/// the app's wallpaper stays decoded meanwhile.
final _sceneRendererProvider = Provider.autoDispose<WallpaperRenderer>((ref) {
  final renderer = WallpaperRenderer();
  ref.onDispose(renderer.release);
  return renderer;
});

/// A page's own picture (a tavern chat's background, `WallpaperBackdrop.scene`) baked for its
/// frame the way the wallpaper is; null when it can't be read. Always its first frame under the
/// guard's veil, whatever the picture says of itself: its page has no switch for either.
final sceneImageProvider = FutureProvider.autoDispose.family<ui.Image?, (CustomWallpaper, WallpaperFrame)>((
  ref,
  key,
) async {
  final (picture, frame) = key;
  final lightweight = ref.watch(performanceDefaultsProvider.select((p) => p.lightweight));
  final on = frame.copyWith(lightweight: lightweight);
  // A scene is always the veiled one: its page has no switch for this.
  final image = await ref.watch(_sceneRendererProvider).bake(picture.copyWith(guard: WallpaperGuard.auto), on);
  if (!ref.mounted) {
    image?.dispose();
    return null;
  }
  if (image != null) ref.onDispose(image.dispose);
  return image;
});

/// 壁纸池的设置（lib/wallpaper/wallpaper_pool.dart）: 文件夹、自动更换的时机与间隔。
final wallpaperPoolProvider = AsyncNotifierProvider<WallpaperPoolController, WallpaperPool>(
  WallpaperPoolController.new,
);

class WallpaperPoolController extends AsyncNotifier<WallpaperPool> {
  @override
  Future<WallpaperPool> build() => WallpaperPool.load();

  Future<void> setDirectory(String directory) =>
      _update((pool) => pool.copyWith(directory: directory, last: '', queue: const <String>[]));

  Future<void> toggle(WallpaperPoolTrigger trigger, bool on) => _update((pool) => pool.toggled(trigger, on));

  Future<void> setSeconds(int value) => _update((pool) => pool.withSeconds(value));

  Future<void> setBlur(double value) => _update((pool) => pool.copyWith(blur: value.clamp(0.0, 1.0)));

  Future<void> setTone(Brightness brightness, double value) => _update(
    (pool) => brightness == Brightness.dark
        ? pool.copyWith(dim: value.clamp(0.0, 1.0))
        : pool.copyWith(lighten: value.clamp(0.0, 1.0)),
  );

  Future<void> setDirect(bool direct) => _update((pool) => pool.copyWith(direct: direct));

  Future<void> setContain(bool contain) => _update((pool) => pool.copyWith(contain: contain));

  Future<void> setDarken(double value) => _update((pool) => pool.copyWith(darken: value.clamp(0.0, 1.0)));

  Future<void> setGuard(WallpaperGuard guard) => _update((pool) => pool.copyWith(guard: guard));

  /// 把当前壁纸的观感补进池（升级后第一次启动用；池里已有的值不动）。
  Future<void> adoptFromWallpaper({
    required bool contain,
    required double darken,
    required WallpaperGuard guard,
    required double blur,
    required double lighten,
    required double dim,
    required WallpaperPool onlyIfUnset,
  }) => _update(
    (pool) => pool.copyWith(
      contain: pool.contain == onlyIfUnset.contain ? contain : pool.contain,
      darken: pool.darken == onlyIfUnset.darken ? darken : pool.darken,
      guard: pool.guard == onlyIfUnset.guard ? guard : pool.guard,
      blur: pool.blur ?? blur,
      lighten: pool.lighten ?? lighten,
      dim: pool.dim ?? dim,
    ),
  );

  Future<void> setDoubleTap(bool on) => _update((pool) => pool.copyWith(doubleTap: on));

  /// 文字阴影：0 关 / 1 轻 / 2 强。
  Future<void> setTextShadow(int level) =>
      _update((pool) => pool.copyWith(textShadow: level.clamp(0, 2)));

  Future<void> setOnlyFavorites(bool on) => _update((pool) => pool.copyWith(onlyFavorites: on));

  /// 收藏 / 取消收藏当前这张。
  Future<void> toggleFavorite(String path) => _update((pool) {
    final next = {...pool.favorites};
    if (!next.remove(path)) next.add(path);
    return pool.copyWith(favorites: next);
  });

  Future<void> take(String path, {List<String>? queue}) =>
      _update((pool) => pool.copyWith(last: path, queue: queue));

  Future<void> _update(WallpaperPool Function(WallpaperPool) change) async {
    final next = change(await future);
    state = AsyncData(next);
    await WallpaperPool.save(next);
  }
}
