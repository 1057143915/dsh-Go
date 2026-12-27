import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../l10n/l10n.dart';
import '../../runtime/runtime_bridge.dart';
import '../../runtime/runtime_state.dart';
import '../common/brief_notice.dart';
import '../phone/trace/phone_trace_page.dart';
import 'settings_widgets.dart';

/// Direct launch (off by default), tawcroot launch (on by default) and the experimental
/// chroot launch (off by default), at most one on; a change applies only after a deliberate
/// engine stop/start.
class DirectEngineSettings extends ConsumerStatefulWidget {
  const DirectEngineSettings({super.key});

  @override
  ConsumerState<DirectEngineSettings> createState() => _DirectEngineSettingsState();
}

class _DirectEngineSettingsState extends ConsumerState<DirectEngineSettings> {
  bool _saving = false;

  @override
  Widget build(BuildContext context) {
    final runtime = ref.watch(localRuntimeProvider);
    final status = runtime.status;
    final l10n = context.l10n;
    final stopped = !status.phase.isBusy && status.phase != RuntimePhase.running;
    final enabled =
        runtime.loaded && stopped && !_saving && (status.directEngineAvailable || status.directEngineEnabled);
    // Safe mode launches compatibly by design: not a sign the runtime needs it.
    // After Direct failed to launch, native reports the switch off until the
    // user turns it on again (a new try).
    final fallback = status.directEngineFallbackReason;
    final directFailed = fallback == 'directFailed';
    final activeKnown =
        status.chrootEngineActive || status.tawcEngineActive || status.directEngineActive;
    final chrootFallback = status.chrootEngineEnabled &&
        (fallback == 'chrootNoSu' ||
            fallback == 'chrootUnsupported' ||
            fallback == 'chrootFailed' ||
            (status.phase == RuntimePhase.running && !status.chrootEngineActive));
    // A tawcroot start's fallback is the tawcroot switch's to explain.
    final runtimeNeedsCompatible =
        (status.directEngineEnabled || (activeKnown && status.directEngineActive)) &&
        fallback != null &&
        fallback != 'safeRecovery' &&
        !directFailed &&
        !fallback.startsWith('tawcroot') &&
        !fallback.startsWith('chroot');
    final tawcFailed = fallback == 'tawcrootFailed';
    final tawcEnabled =
        runtime.loaded && stopped && !_saving && (status.tawcEngineAvailable || status.tawcEngineEnabled);
    final chrootEnabled =
        runtime.loaded && stopped && !_saving && (status.chrootEngineAvailable || status.chrootEngineEnabled);
    final chrootHint = chrootFallback
        ? l10n.phoneDirectCompatibleHint
        : !status.chrootEngineAvailable
        ? l10n.phoneChrootUnavailable
        : !stopped
        ? l10n.phoneDirectStopFirst
        : l10n.phoneChrootHint;
    final rootEnabled =
        runtime.loaded && stopped && !_saving && status.rootEngineAvailable && status.chrootEngineEnabled;
    final rootFallback = chrootFallback ||
        (status.rootEngineEnabled && status.phase == RuntimePhase.running && !status.rootEngineActive);
    final rootHint = !status.rootEngineAvailable
        ? l10n.phoneRootUnavailable
        : !status.chrootEngineEnabled
        ? l10n.phoneRootNeedsChroot
        : rootFallback
        ? l10n.phoneDirectCompatibleHint
        : l10n.phoneRootHint;
    final tawcHint = !status.tawcEngineAvailable
        ? l10n.phoneTawcUnavailable
        : tawcFailed && !status.tawcEngineEnabled
        ? l10n.phoneTawcFailedHint
        : status.tawcEngineEnabled && fallback != null && fallback != 'safeRecovery'
        ? l10n.phoneDirectCompatibleHint
        : !stopped
        ? l10n.phoneDirectStopFirst
        : status.inSafeMode
        ? l10n.phoneDirectSafeHint
        : l10n.phoneTawcHint;
    final hint = !status.directEngineAvailable
        ? l10n.phoneDirectNeedsRuntime
        : directFailed && !status.directEngineEnabled
        ? l10n.phoneDirectFailedHint
        : runtimeNeedsCompatible
        ? l10n.phoneDirectCompatibleHint
        : !stopped
        ? l10n.phoneDirectStopFirst
        : status.inSafeMode
        ? l10n.phoneDirectSafeHint
        : l10n.phoneDirectHint;

    return SettingsSection(
      title: l10n.phoneDeveloperOptions,
      children: [
        SettingsTile(
          title: '${l10n.phoneControlTitle} · ${l10n.activityTraceTitle}',
          onTap: () => Navigator.of(context).push(MaterialPageRoute<void>(builder: (_) => const PhoneTracePage())),
        ),
        // Only after a direct launch failed: a fallback already runs compatibly
        // and the switch's hint says so.
        if (status.directEngineEnabled && status.launchSelectedMode == 'direct' && status.launchFailureReason != null)
          SettingsTile(
            title: l10n.phoneReturnCompatible,
            subtitle: stopped ? null : l10n.phoneDirectStopFirst,
            onTap: enabled ? () => _change(false) : null,
          ),
        SettingsSwitchTile(
          key: const ValueKey('direct-engine'),
          title: l10n.phoneDirectEngine,
          subtitle: hint,
          value: activeKnown ? status.directEngineActive : status.directEngineEnabled,
          onChanged: enabled ? _change : null,
        ),
        SettingsSwitchTile(
          key: const ValueKey('tawc-engine'),
          title: l10n.phoneTawcEngine,
          subtitle: tawcHint,
          value: activeKnown ? status.tawcEngineActive : status.tawcEngineEnabled,
          onChanged: tawcEnabled ? _changeTawc : null,
        ),
        SettingsSwitchTile(
          key: const ValueKey('chroot-engine'),
          title: l10n.phoneChrootEngine,
          subtitle: chrootHint,
          value: activeKnown ? status.chrootEngineActive : status.chrootEngineEnabled,
          onChanged: chrootEnabled ? _changeChroot : null,
        ),
        SettingsSwitchTile(
          key: const ValueKey('root-engine'),
          title: l10n.phoneRootEngine,
          subtitle: rootHint,
          value: status.rootEngineEnabled && status.rootEngineAvailable && status.chrootEngineEnabled && !rootFallback,
          onChanged: rootEnabled ? _changeRoot : null,
        ),
      ],
    );
  }

  Future<void> _changeRoot(bool value) async {
    setState(() => _saving = true);
    try {
      await ref.read(runtimeBridgeProvider).setRootEngine(value);
    } catch (_) {
      if (mounted) showBriefNotice(context, context.l10n.phoneDirectChangeFailed);
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }

  Future<void> _changeTawc(bool value) async {
    setState(() => _saving = true);
    try {
      await ref.read(runtimeBridgeProvider).setTawcEngine(value);
    } catch (_) {
      if (mounted) showBriefNotice(context, context.l10n.phoneDirectChangeFailed);
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }

  Future<void> _changeChroot(bool value) async {
    setState(() => _saving = true);
    try {
      await ref.read(runtimeBridgeProvider).setChrootEngine(value);
    } catch (_) {
      if (mounted) showBriefNotice(context, context.l10n.phoneDirectChangeFailed);
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }

  Future<void> _change(bool value) async {
    setState(() => _saving = true);
    try {
      await ref.read(runtimeBridgeProvider).setDirectEngine(value);
    } catch (_) {
      if (mounted) showBriefNotice(context, context.l10n.phoneDirectChangeFailed);
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }
}
