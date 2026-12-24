// 壁纸池：一个文件夹里的多张图片，随机挑一张当壁纸（lib/state/wallpaper_state.dart 的
// CustomWallpaperController.rotate）。设置和 CustomWallpaper 一样存 shared_preferences 的一条
// JSON；图片留在用户自己的文件夹里。
//
// 两条取图方式：
//  - 检查（默认）：把挑中的那一张交给 WallpaperImport.keep()，走原有的导入（拷贝、15 MB 上限、
//    PNG / JPEG / WebP、取边缘色、保留观感）。
//  - 不检查（direct）：原图直接当壁纸，不拷贝、不按大小和格式拦，取景用原样模式。
//
// 观感整套存在池里，换下一张照样沿用：模糊 / 提亮 / 压暗 / 压黑 / 铺满还是整图 / 文字保护。
// 设一次管到底，换图不会把它们打回默认。

import 'dart:async' show unawaited;
import 'dart:convert';
import 'dart:io';
import 'dart:math';
import 'dart:ui' show Brightness;

import 'package:flutter/foundation.dart' show compute;
import 'package:path_provider/path_provider.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'custom_wallpaper.dart';

/// 什么时候自动换一张；可以同时开着几个。
enum WallpaperPoolTrigger {
  /// 每次启动 App。
  launch,

  /// 切换聊天框（当前会话变了）。
  chat,

  /// 到时间。
  interval,
}

/// 壁纸文件夹、自动更换的时机与间隔、上一张（随机时避开它）、以及两条取图/画法开关。
class WallpaperPool {
  const WallpaperPool({
    this.directory = '',
    this.triggers = const <WallpaperPoolTrigger>{},
    this.seconds = defaultSeconds,
    this.last = '',
    this.queue = const <String>[],
    this.direct = false,
    this.contain = false,
    this.darken = 0,
    this.guard = WallpaperGuard.auto,
    this.doubleTap = false,
    this.favorites = const <String>{},
    this.onlyFavorites = false,
    this.textShadow = 0,
    this.blur,
    this.lighten,
    this.dim,
  });

  static const prefsKey = 'wallpaper_pool';

  /// 定时换的间隔（秒），3 秒到 10 分钟，拖动滑块自己调。
  static const minSeconds = 3;
  static const maxSeconds = 600;
  static const defaultSeconds = 30;

  /// 一次最多认这么多张：几万张图的文件夹不整个读进来。
  static const maxImages = 5000;

  /// 挑中的图读不出来（太大、坏了）时，最多再试几张。
  static const maxAttempts = 5;

  /// 认的后缀，走检查那条路时用（和导入一致：PNG、JPEG、WebP）。
  static const extensions = {'.png', '.jpg', '.jpeg', '.webp'};

  final String directory;
  final Set<WallpaperPoolTrigger> triggers;

  /// 定时换的间隔（秒）。
  final int seconds;

  /// 上一次挑中的原图路径。
  final String last;

  /// 洗牌袋的剩余队列：这一轮还没放过的图。空 = 该重新洗一副。
  final List<String> queue;

  /// 不检查：原图直接当壁纸，不拷贝、不按大小和格式拦（认不出的格式解码不出来才跳过）。
  final bool direct;

  /// 铺满（cover）还是整图（contain）。
  final bool contain;

  /// 压黑：0–1，不管浅色深色都往黑压。
  final double darken;

  /// 文字保护：auto（叠纱 + 调文字色）/ textOnly（只调文字色）/ off。
  final WallpaperGuard guard;

  /// 双击首页 / 对话换下一张。
  final bool doubleTap;

  /// 收藏的图片路径：只轮换收藏时，随机范围缩到这里。
  final Set<String> favorites;

  /// 只轮换收藏的那几张。
  final bool onlyFavorites;

  /// 文字阴影：0 关 / 1 轻 / 2 强。壁纸在时给文字加一点阴影，深色照片上更清楚。
  final int textShadow;

  /// 观感：模糊、浅色提亮、深色压暗。null 表示还没调过（用 App 默认值）。
  /// 存在池里，所以换下一张时沿用同一套 —— 不会每换一张就回到默认。
  final double? blur;
  final double? lighten;
  final double? dim;

  bool has(WallpaperPoolTrigger trigger) => triggers.contains(trigger);

  WallpaperPool copyWith({
    String? directory,
    Set<WallpaperPoolTrigger>? triggers,
    int? seconds,
    String? last,
    List<String>? queue,
    bool? direct,
    bool? contain,
    double? darken,
    WallpaperGuard? guard,
    bool? doubleTap,
    Set<String>? favorites,
    bool? onlyFavorites,
    int? textShadow,
    double? blur,
    double? lighten,
    double? dim,
  }) =>
      WallpaperPool(
        directory: directory ?? this.directory,
        triggers: triggers ?? this.triggers,
        seconds: seconds ?? this.seconds,
        last: last ?? this.last,
        queue: queue ?? this.queue,
        direct: direct ?? this.direct,
        contain: contain ?? this.contain,
        darken: darken ?? this.darken,
        guard: guard ?? this.guard,
        doubleTap: doubleTap ?? this.doubleTap,
        favorites: favorites ?? this.favorites,
        onlyFavorites: onlyFavorites ?? this.onlyFavorites,
        textShadow: (textShadow ?? this.textShadow).clamp(0, 2),
        blur: blur ?? this.blur,
        lighten: lighten ?? this.lighten,
        dim: dim ?? this.dim,
      );

  /// [trigger] 开着或关掉。
  WallpaperPool toggled(WallpaperPoolTrigger trigger, bool on) {
    final next = {...triggers};
    if (on) {
      next.add(trigger);
    } else {
      next.remove(trigger);
    }
    return copyWith(triggers: next);
  }

  /// 间隔改成 [value] 秒（夹在 3 秒到 10 分钟之间）。
  WallpaperPool withSeconds(int value) => copyWith(seconds: value.clamp(minSeconds, maxSeconds));

  /// 记住这一套观感（换图时沿用）。
  WallpaperPool withLook({double? blur, double? lighten, double? dim}) =>
      copyWith(blur: blur, lighten: lighten, dim: dim);

  /// [brightness] 那一档的色调；没调过返回 null。
  double? toneFor(Brightness brightness) => brightness == Brightness.dark ? dim : lighten;

  Map<String, Object?> toJson() => {
    'directory': directory,
    'triggers': [for (final trigger in triggers) trigger.name],
    'seconds': seconds,
    'last': last,
    'queue': queue,
    'direct': direct,
    'contain': contain,
    'darken': darken,
    'guard': guard.name,
    'doubleTap': doubleTap,
    'favorites': favorites.toList(),
    'onlyFavorites': onlyFavorites,
    'textShadow': textShadow,
    'blur': ?blur,
    'lighten': ?lighten,
    'dim': ?dim,
  };

  static WallpaperPool fromJson(Object? raw) {
    if (raw is! Map) return const WallpaperPool();
    final directory = raw['directory'];
    final triggers = raw['triggers'];
    final seconds = raw['seconds'];
    final last = raw['last'];
    return WallpaperPool(
      directory: directory is String ? directory : '',
      triggers: triggers is List
          ? {
              for (final name in triggers)
                ...WallpaperPoolTrigger.values.where((trigger) => trigger.name == name),
            }
          : const <WallpaperPoolTrigger>{},
      seconds: seconds is int && seconds >= minSeconds && seconds <= maxSeconds ? seconds : defaultSeconds,
      last: last is String ? last : '',
      queue: raw['queue'] is List
          ? [for (final path in (raw['queue']! as List)) if (path is String && path.isNotEmpty) path]
          : const <String>[],
      direct: raw['direct'] == true,
      contain: raw['contain'] == true,
      darken: _unit(raw['darken']) ?? 0,
      doubleTap: raw['doubleTap'] == true,
      favorites: raw['favorites'] is List
          ? {
              for (final path in (raw['favorites']! as List))
                if (path is String && path.isNotEmpty) path,
            }
          : const <String>{},
      onlyFavorites: raw['onlyFavorites'] == true,
      textShadow: raw['textShadow'] is int ? (raw['textShadow']! as int).clamp(0, 2) : 0,
      // 旧数据里没有 guard：direct（直接用原图）那档本来是「不盖纱」，所以升级后仍旧 off，
      // 不要因为多了这个字段就把纱盖回去。
      guard: switch (raw['guard']) {
        false => WallpaperGuard.off,
        true => WallpaperGuard.auto,
        final String name => WallpaperGuard.values.asNameMap()[name] ?? WallpaperGuard.auto,
        _ => raw['direct'] == true ? WallpaperGuard.off : WallpaperGuard.auto,
      },
      blur: _unit(raw['blur']),
      lighten: _unit(raw['lighten']),
      dim: _unit(raw['dim']),
    );
  }

  /// 0–1 的浮点，坏值当没设置。
  static double? _unit(Object? value) {
    if (value is! num || !value.isFinite) return null;
    return value.toDouble().clamp(0.0, 1.0);
  }

  /// 存着的那份；没有、坏了就当没设置过。
  static Future<WallpaperPool> load([SharedPreferences? prefs]) async {
    try {
      final store = prefs ?? await SharedPreferences.getInstance();
      final stored = store.getString(prefsKey);
      if (stored == null) return const WallpaperPool();
      return fromJson(jsonDecode(stored));
    } catch (_) {
      return const WallpaperPool();
    }
  }

  static Future<void> save(WallpaperPool pool) async {
    final prefs = await SharedPreferences.getInstance();
    await prefs.setString(prefsKey, jsonEncode(pool.toJson()));
  }

  /// 列目录的结果缓存：同一文件夹 30 秒内不重复遍历。切换聊天框时每次都走一遍文件系统
  /// 会让界面掉帧（几千张图就是几千次 stat），缓存 + 后台 isolate 之后切屏不卡。
  static final Map<String, (DateTime, List<String>)> _cache = {};
  static const _cacheTtl = Duration(seconds: 90);

  /// 缓存最多留这么多条（每个文件夹一条），免得换过很多目录后一直堆着。
  static const _cacheLimit = 8;

  /// 目录清单落盘：冷启动时不必把几千个文件重扫一遍（扫描本身在后台 isolate，
  /// 这里省的是「第一次列举要等」的那点延迟）。有效期 30 分钟：往文件夹里新放的照片
  /// 最多半小时后就能被看到。
  static const _diskTtl = Duration(minutes: 30);
  static bool _coldRead = false;

  static Future<File?> _diskFile() async {
    try {
      final support = await getApplicationSupportDirectory();
      return File('${support.path}/wallpaper_scan.json');
    } catch (_) {
      return null;
    }
  }

  /// 冷启动第一次列举时读一次；同一进程里之后只认内存缓存。
  static Future<List<String>?> _readDisk(String directory, bool onlyPictures) async {
    if (_coldRead) return null;
    final file = await _diskFile();
    if (file == null || !file.existsSync()) return null;
    try {
      final raw = jsonDecode(await file.readAsString());
      if (raw is! Map) return null;
      final at = raw['at'];
      final stamp = at is int ? DateTime.fromMillisecondsSinceEpoch(at) : null;
      if (stamp == null || DateTime.now().difference(stamp) > _diskTtl) return null;
      if (raw['dir'] != directory || raw['only'] != onlyPictures) return null;
      final images = raw['images'];
      if (images is! List) return null;
      final list = [for (final path in images) if (path is String) path];
      _coldRead = true;
      return list;
    } catch (_) {
      return null;
    }
  }

  static Future<void> _writeDisk(String directory, bool onlyPictures, List<String> images) async {
    final file = await _diskFile();
    if (file == null) return;
    try {
      await file.writeAsString(
        jsonEncode({
          'at': DateTime.now().millisecondsSinceEpoch,
          'dir': directory,
          'only': onlyPictures,
          'images': images,
        }),
        flush: true,
      );
    } catch (_) {
      // 落盘失败不影响功能：下次照常重扫。
    }
  }

  static List<String>? _cached(String key) {
    final hit = _cache[key];
    if (hit == null) return null;
    if (DateTime.now().difference(hit.$1) > _cacheTtl) {
      _cache.remove(key);
      return null;
    }
    return hit.$2;
  }

  static void _remember(String key, List<String> images) {
    if (_cache.length >= _cacheLimit) {
      // 先清过期的，还满就丢最早那条。
      _cache.removeWhere((_, hit) => DateTime.now().difference(hit.$1) > _cacheTtl);
      if (_cache.length >= _cacheLimit) _cache.remove(_cache.keys.first);
    }
    _cache[key] = (DateTime.now(), images);
  }

  /// [directory] 里（含子文件夹）能当壁纸的图片。排序让每次列举的顺序一样 —— 顺序不定的话
  /// 「随机」会退化成「跟着文件系统的返回顺序走」。不检查那条路用的是 [allImages]。
  static Future<List<String>> images(String directory, {int limit = maxImages}) async {
    if (directory.isEmpty) return const [];
    final key = 'img|$directory|$limit';
    final cached = _cached(key);
    if (cached != null) return cached;
    if (limit == maxImages) {
      final fromDisk = await _readDisk(directory, true);
      if (fromDisk != null && fromDisk.isNotEmpty) {
        _remember(key, fromDisk);
        return fromDisk;
      }
    }
    // 文件遍历放到后台 isolate：不占 UI 线程，切换聊天框时不会掉帧。
    final found = await _scan((directory, limit, true));
    _remember(key, found);
    if (limit == maxImages) unawaited(_writeDisk(directory, true, found));
    return found;
  }

  /// 不检查那条路用的列举：不管后缀，只要是文件就收（认不出的格式在解码时会被跳过）。
  static Future<List<String>> allImages(String directory, {int limit = maxImages}) async {
    if (directory.isEmpty) return const [];
    final key = 'all|$directory|$limit';
    final cached = _cached(key);
    if (cached != null) return cached;
    if (limit == maxImages) {
      final fromDisk = await _readDisk(directory, false);
      if (fromDisk != null && fromDisk.isNotEmpty) {
        _remember(key, fromDisk);
        return fromDisk;
      }
    }
    final found = await _scan((directory, limit, false));
    _remember(key, found);
    if (limit == maxImages) unawaited(_writeDisk(directory, false, found));
    return found;
  }

  /// 实际的遍历（在后台 isolate 里跑）。[onlyPictures] 为真时只收 PNG / JPEG / WebP。
  static Future<List<String>> _scan((String, int, bool) job) async {
    final (directory, limit, onlyPictures) = job;
    try {
      if (!Directory(directory).existsSync()) return const [];
      return await compute(_scanSync, job);
    } catch (_) {
      return const [];
    }
  }

  /// [compute] 的入口：必须顶格、只接一个参数，才能被送进后台 isolate。
  static List<String> _scanSync((String, int, bool) job) {
    final (directory, limit, onlyPictures) = job;
    final found = <String>[];
    try {
      for (final entity in Directory(directory).listSync(recursive: true, followLinks: false)) {
        if (entity is! File) continue;
        if (onlyPictures && !extensions.contains(extensionOf(entity.path))) continue;
        found.add(entity.path);
        if (found.length >= limit) break;
      }
    } catch (_) {
      return const [];
    }
    found.sort();
    return found;
  }

  /// [path] 的小写后缀（含点）；没有后缀时空串。
  static String extensionOf(String path) {
    final name = path.split('/').last;
    final dot = name.lastIndexOf('.');
    return dot <= 0 ? '' : name.substring(dot).toLowerCase();
  }

  /// 随机挑一张，避开 [current]（连着两次同一张很出戏）；只有一张时就用那一张。
  /// 洗牌袋：一轮里每张恰好出现一次。返回（这一张, 剩下的队列）。
  /// 队列空了就按当前目录重新洗一副（只有一张时不用避让）。
  static (String?, List<String>) next(
    List<String> images,
    List<String> queue,
    String? current, {
    Random? random,
  }) {
    if (images.isEmpty) return (null, const <String>[]);
    final known = images.toSet();
    final pending = [for (final path in queue) if (known.contains(path)) path];
    final rand = random ?? Random();
    if (pending.isEmpty) {
      final deck = [...images]..shuffle(rand);
      if (deck.length > 1 && current != null && deck.first == current) {
        final swap = 1 + rand.nextInt(deck.length - 1);
        final head = deck[0];
        deck[0] = deck[swap];
        deck[swap] = head;
      }
      return (deck.first, deck.sublist(1));
    }
    return (pending.first, pending.sublist(1));
  }

  static String? pick(List<String> images, String? current, {Random? random}) {
    if (images.isEmpty) return null;
    final choices = images.length > 1 && current != null ? images.where((path) => path != current).toList() : images;
    final from = choices.isEmpty ? images : choices;
    return from[(random ?? Random()).nextInt(from.length)];
  }
}
