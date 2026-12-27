// Translator target selection over local profiles + phone-local vault only.

import 'package:dsh_app/ui/plugins/plugin_translate.dart';
import 'package:dsh_client/dsh_client.dart';
import 'package:flutter_test/flutter_test.dart';

ProviderProfile _profile(
  String route, {
  String? api = 'openai-completions',
  String baseUrl = 'https://example.com/v1',
  String? apiKeyEnv = 'KEY',
  List<String> models = const ['m1', 'm2'],
}) {
  return ProviderProfile(
    route: route,
    api: api,
    baseUrl: baseUrl,
    apiKeyEnv: apiKeyEnv,
    models: [for (final id in models) ProviderModelSpec(id: id)],
  );
}

void main() {
  test('prefers the local default model when its route is usable and holds its model', () {
    final profiles = [
      _profile('first', baseUrl: 'https://first.example/v1'),
      _profile('second', baseUrl: 'https://second.example/v1'),
    ];
    final target = pickLocalTranslatorTarget(
      profiles,
      {'first': 'k1', 'second': 'k2'},
      preferredRoute: 'second',
      preferredModel: 'm2',
    );
    expect(target, isNotNull);
    expect(target!.baseUrl, 'https://second.example/v1');
    expect(target.model, 'm2');
    expect(target.apiKey, 'k2');
  });

  test('uses the preferred profile first model when preferred model is absent there', () {
    final target = pickLocalTranslatorTarget(
      [
        _profile('first', baseUrl: 'https://first.example/v1'),
        _profile('second', baseUrl: 'https://second.example/v1'),
      ],
      {'first': 'k1', 'second': 'k2'},
      preferredRoute: 'second',
      preferredModel: 'absent-model',
    );
    expect(target, isNotNull);
    expect(target!.baseUrl, 'https://second.example/v1');
    expect(target.apiKey, 'k2');
    expect(target.model, 'm1');
  });

  test('skips profiles without a local key, wrong protocol, subscription routes and empty models', () {
    final target = pickLocalTranslatorTarget(
      [
        _profile('no-local-key'),
        _profile('anthropic', api: 'anthropic-messages'),
        _profile('openai-codex', apiKeyEnv: null),
        _profile('no-models', models: const []),
        _profile('keyless', apiKeyEnv: '', baseUrl: 'http://127.0.0.1:11434/v1'),
      ],
      {'other-remote-route': 'remote-key'},
    );
    expect(target, isNotNull);
    expect(target!.apiKey, isEmpty);
    expect(target.baseUrl, 'http://127.0.0.1:11434/v1');
  });

  test('returns null when nothing local is usable', () {
    expect(pickLocalTranslatorTarget([_profile('missing-key')], const {}), isNull);
  });
}
