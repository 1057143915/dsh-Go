import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:dsh_client/dsh_client.dart';
import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../../state/connection_state.dart';
import '../../state/provider_keys.dart';
import '../../state/providers_state.dart';
import '../../state/settings_state.dart';
import '../theme/app_icons.dart';

/// 一次翻译的结果：成功带译文，失败带能看懂的原因。
class TranslationOutcome {
  const TranslationOutcome.ok(String this.text) : error = null;
  const TranslationOutcome.fail(String this.error) : text = null;

  final String? text;
  final String? error;

  bool get isOk => text != null;
}

/// 一次翻译要打到哪儿：哪个端点、哪个模型、用什么 key。
///
/// 不再写死 DeepSeek：优先用本机引擎在「设置 → 模型」里配好的自定义 provider，
/// 只有那里什么都没有时才回退到 DeepSeek 官方 + 设置页里那个 key。
class TranslatorTarget {
  const TranslatorTarget({
    required this.baseUrl,
    required this.model,
    this.apiKey = '',
    this.headers = const {},
  });

  final String baseUrl;
  final String model;
  final String apiKey;
  final Map<String, String> headers;

  String get host => Uri.tryParse(baseUrl)?.host ?? baseUrl;

  /// OpenAI 兼容端点的对话路径。Base URL 可能带 `/v1`，也可能不带。
  Uri get endpoint =>
      Uri.parse('${baseUrl.replaceAll(RegExp(r'/+$'), '')}/chat/completions');

  bool get hasKey => apiKey.isNotEmpty;
}

/// 插件描述的机器翻译。
///
/// 默认走**本手机**引擎里用户配的模型（OpenAI 兼容协议）和手机本地钥匙串里的 key，
/// 不受当前聊天切到远程主机影响；本机没有可用自定义 provider 时回退到 DeepSeek 官方接口 + 设置页的 DeepSeek key。
/// 结果按「插件 + 语言」缓存在 SharedPreferences 里，同一段说明只翻一次。
class PluginTranslator {
  const PluginTranslator();

  static const _prefPrefix = 'plugin_tr_';

  static String _cacheKey(String key, String lang) => '$_prefPrefix${lang}_$key';

  /// 读缓存；没有返回 null。
  Future<String?> cached(String key, String lang) async {
    final prefs = await SharedPreferences.getInstance();
    final hit = prefs.getString(_cacheKey(key, lang));
    return (hit == null || hit.isEmpty) ? null : hit;
  }

  Future<void> _save(String key, String lang, String text) async {
    final prefs = await SharedPreferences.getInstance();
    await prefs.setString(_cacheKey(key, lang), text);
  }

  /// 翻一段文本。失败不抛，返回带原因的结果。
  Future<TranslationOutcome> translate({
    required String key,
    required String text,
    required String lang,
    required TranslatorTarget target,
  }) async {
    final trimmed = text.trim();
    if (trimmed.isEmpty) return const TranslationOutcome.fail('这段说明是空的');
    final hit = await cached(key, lang);
    if (hit != null) return TranslationOutcome.ok(hit);

    final out = await _request(trimmed, lang, target);
    if (out.isOk) await _save(key, lang, out.text!);
    return out;
  }

  Future<TranslationOutcome> _request(
    String text,
    String lang,
    TranslatorTarget target,
  ) async {
    final want = switch (lang) {
      'en' => 'English',
      _ => 'Simplified Chinese',
    };
    final client = HttpClient()
      ..connectionTimeout = const Duration(seconds: 12)
      ..idleTimeout = const Duration(seconds: 3);
    try {
      final req = await client.postUrl(target.endpoint);
      // 自己编码成 UTF-8 字节再 add()：不碰 IOSink.encoding。
      // 先设 headers 再改 encoding 会抛 Bad state: IOSink encoding is not mutable。
      final payload = utf8.encode(jsonEncode({
        'model': target.model,
        'temperature': 0,
        'stream': false,
        'messages': [
          {
            'role': 'system',
            'content': 'You translate app/plugin descriptions. Translate into $want. '
                'Keep code, paths, URLs and product names unchanged. '
                'Output only the translation, no preamble.',
          },
          {'role': 'user', 'content': text},
        ],
      }));
      req.headers
        ..set(HttpHeaders.contentTypeHeader, 'application/json; charset=utf-8')
        ..set(HttpHeaders.contentLengthHeader, '${payload.length}');
      if (target.hasKey) {
        req.headers.set(HttpHeaders.authorizationHeader, 'Bearer ${target.apiKey}');
      }
      // 自定义头最后写：网关常要求自己的鉴权头，让它覆盖上面那个。
      for (final entry in target.headers.entries) {
        req.headers.set(entry.key, entry.value);
      }
      req.add(payload);
      final res = await req.close().timeout(const Duration(seconds: 50));
      final body = await res.transform(utf8.decoder).join().timeout(const Duration(seconds: 50));
      if (res.statusCode != 200) {
        final snippet = body.length > 240 ? '${body.substring(0, 240)}…' : body;
        return TranslationOutcome.fail('HTTP ${res.statusCode}（${target.model}）：$snippet');
      }
      final decoded = jsonDecode(body);
      if (decoded is! Map) {
        return const TranslationOutcome.fail('接口返回的不是 JSON 对象');
      }
      final choices = decoded['choices'];
      if (choices is! List || choices.isEmpty) {
        return const TranslationOutcome.fail('接口没有返回 choices');
      }
      final message = (choices.first as Map)['message'];
      if (message is! Map) {
        return const TranslationOutcome.fail('接口没有返回 message');
      }
      final content = message['content'];
      if (content is! String || content.trim().isEmpty) {
        return const TranslationOutcome.fail('接口返回了空译文');
      }
      return TranslationOutcome.ok(content.trim());
    } on SocketException catch (e) {
      return TranslationOutcome.fail('连不上 ${target.host}（${e.osError?.message ?? e.message}）');
    } on TimeoutException {
      return TranslationOutcome.fail('请求超时（${target.host} 没在 50 秒内回）');
    } on HandshakeException catch (e) {
      return TranslationOutcome.fail('TLS 握手失败（${e.message}）');
    } catch (e) {
      return TranslationOutcome.fail('$e');
    } finally {
      client.close(force: true);
    }
  }
}

final pluginTranslatorProvider = Provider<PluginTranslator>((ref) => const PluginTranslator());

/// 从本机 provider 列表里挑翻译端点：只配本机 `vault` 里的 key，避免把别的 key 发去别的端点。
/// 优先本机默认模型所在的 provider（且列表里含该模型），否则取第一个可用 provider 的首个模型。
TranslatorTarget? pickLocalTranslatorTarget(
  List<ProviderProfile> profiles,
  Map<String, String> vault, {
  String? preferredRoute,
  String? preferredModel,
}) {
  TranslatorTarget? targetFor(ProviderProfile p, String? model) {
    // 订阅型 route 不是用户可用的自定义端点。
    if (isSubscriptionRoute(p)) return null;
    // 只支持 OpenAI Chat Completions 协议；Anthropic / Responses 不发。
    if (p.protocol != ProviderApi.openaiCompletions) return null;
    final base = (p.baseUrl ?? '').trim();
    if (base.isEmpty || p.models.isEmpty) return null;
    // 本地端点（Ollama、LM Studio）本来就不要 key。
    final keyless = (p.apiKeyEnv ?? '').trim().isEmpty;
    final key = (vault[p.route] ?? '').trim();
    if (key.isEmpty && !keyless) return null;
    final modelId = model != null && p.models.any((m) => m.id == model) ? model : p.models.first.id;
    return TranslatorTarget(
      baseUrl: base,
      model: modelId,
      apiKey: key,
      headers: p.headers,
    );
  }

  if (preferredRoute != null && preferredRoute.isNotEmpty) {
    for (final p in profiles) {
      if (p.route != preferredRoute) continue;
      final hit = targetFor(p, preferredModel);
      if (hit != null) return hit;
      break;
    }
  }
  for (final p in profiles) {
    final hit = targetFor(p, null);
    if (hit != null) return hit;
  }
  return null;
}

/// 一段可翻译的说明文字：默认显示原文，右上角一个「翻译」入口，
/// 点开后就地换成译文，并给出「原文 / 译文」切换。
class TranslatableDescription extends ConsumerStatefulWidget {
  const TranslatableDescription({
    super.key,
    required this.text,
    required this.cacheKey,
    this.style,
  });

  final String text;

  /// 缓存键，用「插件 id + 版本」之类稳定值。
  final String cacheKey;
  final TextStyle? style;

  @override
  ConsumerState<TranslatableDescription> createState() => _TranslatableDescriptionState();
}

class _TranslatableDescriptionState extends ConsumerState<TranslatableDescription> {
  String? _translated;
  String? _error;
  bool _showingTranslation = false;
  bool _loading = false;
  bool _failed = false;

  @override
  void initState() {
    super.initState();
    // 翻过就记住：这次进来如果缓存里已经有译文，直接显示译文。
    WidgetsBinding.instance.addPostFrameCallback((_) => _restore());
  }

  Future<void> _restore() async {
    if (!mounted) return;
    final hit = await ref.read(pluginTranslatorProvider).cached(widget.cacheKey, _lang);
    if (!mounted || hit == null || hit.isEmpty) return;
    setState(() {
      _translated = hit;
      _showingTranslation = true;
    });
  }

  String get _lang {
    final code = Localizations.localeOf(context).languageCode;
    return code == 'en' ? 'en' : 'zh';
  }

  /// 找一个能用的模型：先看**本机**引擎的 provider，再看 DeepSeek 官方 key。
  /// `ProviderKeyVault` 只存本机 provider 的 key（Web 端建的 provider 可能没副本，跳过即可）。
  Future<(TranslatorTarget?, String?)> _resolveTarget() async {
    final client = ref.read(localConnectionProvider).value?.client;
    if (client != null) {
      try {
        final settings = await client.providerSettings();
        if (settings != null) {
          final vault = await ref.read(providerKeyVaultProvider).readAll();
          String? preferredRoute, preferredModel;
          try {
            final value = (await client.describeSettings()).namespaces['agent-default-model']?.value;
            if (value?['provider'] is String) preferredRoute = value!['provider'] as String;
            if (value?['model'] is String) preferredModel = value!['model'] as String;
          } catch (_) {
            // 默认模型读不到时退回第一个可用的本机 provider。
          }
          final target = pickLocalTranslatorTarget(
            settings.profiles,
            vault,
            preferredRoute: preferredRoute,
            preferredModel: preferredModel,
          );
          if (target != null) return (target, null);
        }
      } catch (_) {
        // 本机引擎没连上或读配置失败：走下面的回退。
      }
    }
    final legacy = ref.read(settingsProvider).apiKey.trim();
    if (legacy.isNotEmpty) {
      return (
        TranslatorTarget(
          baseUrl: 'https://api.deepseek.com',
          model: 'deepseek-chat',
          apiKey: legacy,
        ),
        null,
      );
    }
    return (
      null,
      '没有可用的模型：先在「设置 → 模型」里配一个 OpenAI 兼容的 provider，'
          '或在同一页填一个 DeepSeek key',
    );
  }

  Future<void> _toggle() async {
    if (_showingTranslation) {
      setState(() => _showingTranslation = false);
      return;
    }
    if (_translated != null) {
      setState(() => _showingTranslation = true);
      return;
    }
    setState(() {
      _loading = true;
      _failed = false;
      _error = null;
    });
    final (target, why) = await _resolveTarget();
    if (!mounted) return;
    if (target == null) {
      setState(() {
        _loading = false;
        _failed = true;
        _error = why;
      });
      return;
    }
    final out = await ref.read(pluginTranslatorProvider).translate(
          key: widget.cacheKey,
          text: widget.text,
          lang: _lang,
          target: target,
        );
    if (!mounted) return;
    setState(() {
      _loading = false;
      _translated = out.text;
      _error = out.error;
      _showingTranslation = out.isOk;
      _failed = !out.isOk;
    });
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final body = _showingTranslation && _translated != null ? _translated! : widget.text;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(
          children: [
            if (_showingTranslation)
              TextButton.icon(
                onPressed: _loading ? null : _toggle,
                icon: const Icon(AppIcons.restart, size: 16),
                label: const Text('原文'),
                style: TextButton.styleFrom(
                  padding: const EdgeInsets.symmetric(horizontal: 8),
                  visualDensity: VisualDensity.compact,
                ),
              )
            else
              TextButton.icon(
                onPressed: _loading ? null : _toggle,
                icon: _loading
                    ? const SizedBox(
                        width: 14,
                        height: 14,
                        child: CircularProgressIndicator(strokeWidth: 2),
                      )
                    : const Icon(AppIcons.translate, size: 16),
                label: Text(_loading ? '翻译中' : (_failed ? '翻译失败，重试' : '翻译')),
                style: TextButton.styleFrom(
                  padding: const EdgeInsets.symmetric(horizontal: 8),
                  visualDensity: VisualDensity.compact,
                ),
              ),
            if (_showingTranslation) ...[
              const SizedBox(width: 4),
              Text('机器翻译',
                  style: theme.textTheme.labelSmall?.copyWith(color: theme.colorScheme.outline)),
            ],
          ],
        ),
        if (_failed && _error != null) ...[
          const SizedBox(height: 2),
          SelectableText(
            _error!,
            style: theme.textTheme.bodySmall?.copyWith(color: theme.colorScheme.error),
          ),
        ],
        SelectableText(body,
            style: widget.style ?? theme.textTheme.bodyMedium?.copyWith(height: 1.7)),
      ],
    );
  }
}
