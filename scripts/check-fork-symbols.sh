#!/usr/bin/env bash
# 合并上游后检查 fork 的功能代码还在。CI 里跑，缺一个就失败。
set -uo pipefail
fail=0
check() {
  local file=$1 sym=$2
  if [ ! -f "$file" ]; then echo "MISSING FILE $file"; fail=1; return; fi
  grep -qF "$sym" "$file" || { echo "MISSING SYMBOL '$sym' in $file"; fail=1; }
}
K=app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/phone
R=app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/root
check $K/PhoneControl.kt 'shell.execute(ownerId, command, timeoutMs, live, confirm)'
check $K/PhoneToolCatalog.kt 'const val ANDROID_SHELL'
if grep -qF 'const val SHELL = "shell"' "$K/PhoneToolCatalog.kt" || grep -qF '            SHELL,' "$K/PhoneToolCatalog.kt"; then
  echo 'UNEXPECTED extra shell tool: Android Shell must reuse android_shell'
  fail=1
fi
# 上游插件门控 Root 子系统（main 的 Root 能力完全跟随上游）
check $R/RootAccessGate.kt 'class RootAccessGate'
check $R/RootController.kt 'class RootController'
check $R/RootController.kt 'unlockWithoutPlugin'
check app/lib/root/root_channel.dart 'setUnlockWithoutPlugin'
check $R/RootHostMain.kt 'object RootHostMain'
check $R/RootPtyManager.kt 'class RootPtyManager'
check $K/shell/ShellRootBackend.kt 'class ShellRootBackend'
check app/lib/state/root_state.dart 'localRootUnlockedProvider'
# chroot 启动引擎与 su 路径解析（KSU/Magisk/APatch 全靠 SuPath 的候选表）
check app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/ChrootLaunch.kt 'object ChrootLaunch'
check app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/ChrootLaunch.kt 'SuPath.cached'
check app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/SuPath.kt 'object SuPath'
check app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/SuPath.kt '/data/adb/ksu/bin/su'
# 会话胶囊开关（独立功能，与已移除的终端档位胶囊无关）
check app/lib/state/session_pill_state.dart 'sessionPillVisibleProvider'
check app/lib/state/session_pill_state.dart 'class SessionPillNotifier'
check app/lib/ui/plugins/plugin_translate.dart 'class PluginTranslator'
check app/lib/ui/plugins/plugin_translate.dart 'class TranslatableDescription'
# 引用关系：翻译被真正挂到详情页
check app/lib/ui/plugins/plugin_detail_sheet.dart 'plugin_translate.dart'
# 只读条也挂在 PetPerch 上（由 patch-readonly-perch.py 注射，宠物不再悬空）
check app/lib/ui/chat/chat_screen.dart 'PerchKind.composer, child: ReadOnlyBar'
# update_config 是上游文件，仓库完整树里必有；本地 16 文件备份里缺
check_optional() {
  local file=$1 sym=$2
  [ -f "$file" ] || return 0
  grep -qF "$sym" "$file" || { echo "MISSING SYMBOL '$sym' in $file"; fail=1; }
}
# update_config 的 updateRepo 由 build-apk.yml 在构建时按 GITHUB_REPOSITORY
# 重写，源码里是上游的值属正常。这里只确认常量还在，具体值交给构建期的 grep。
check_optional app/lib/update/update_config.dart "const updateRepo = "
# ShellProtocol.kt 两个增量常量：Root 后端独立的命令字节/超时上限（上游同文件但值不同）
check $K/shell/ShellProtocol.kt 'ROOT_MAX_TIMEOUT_MS'
check $K/shell/ShellProtocol.kt 'ROOT_MAX_COMMAND_BYTES'
# chroot 降级链的关键竞态保护：RuntimeController 停/起不并行、DshProcess 不依赖 Java Process 句柄
check app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/RuntimeController.kt 'stopInFlight'
check app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/DshProcess.kt 'chroot'
# stage pin：Companion stage contracts 的 Node 测试硬编码 SHA（上游也有但值不同，漂了就 fail-closed）
check tooling/companion/replay-model-corpus.mjs 'defaultStageSha256'
# 30fps 动效：定时稀疏帧的驱动器，以及 9 个独立开关的键/入口
check app/lib/performance/low_fps_repeat.dart 'class LowFpsRepeat'
check app/lib/performance/performance_state.dart "performance.thinking_orb"
check app/lib/performance/performance_state.dart "performance.thinking_ticker"
check app/lib/performance/performance_state.dart "performance.streamed_reveal"
check app/lib/performance/performance_state.dart "performance.stall_dot"
check app/lib/performance/performance_state.dart "performance.list_follow"
check app/lib/performance/performance_state.dart "performance.activity_whale"
check app/lib/performance/performance_state.dart "performance.status_dot"
check app/lib/performance/performance_state.dart "performance.progress_halo"
check app/lib/performance/performance_state.dart "performance.skeleton"
check app/lib/ui/theme/motion.dart 'bool thinkingOrb('
check app/lib/ui/theme/motion.dart 'bool thinkingTicker('
check app/lib/ui/chat/widgets/thinking_pill.dart 'Timer.periodic(const Duration(milliseconds: 33)'
check app/lib/ui/settings/performance_page.dart 'performanceSkeleton'
# 融合：LowFpsRepeat 必须仍在实际驱动环境动效（换成 controller.repeat() 就会每帧 scheduleFrame，
# 帧流不断 → LTPO 无法降频，省电失效）。守定义之外还要守用法。
check app/lib/ui/chat/widgets/assistant_message.dart 'LowFpsRepeat(_breath'
check app/lib/ui/common/status_dot.dart 'LowFpsRepeat(pulse)'
check app/lib/ui/chat/dsh_ui/dsh_ui_skeleton.dart 'LowFpsRepeat(_pulse'
# 融合：PassiveMotionHandle 标记环境帧，RefreshRateService 才不会为它们申请最高刷新率。
check app/lib/performance/refresh_rate.dart 'class PassiveMotionHandle'
check app/lib/ui/common/status_dot.dart 'PassiveMotionHandle'
check app/lib/ui/common/streaming_cursor.dart 'PassiveMotionHandle'
check app/lib/ui/chat/widgets/whale_tail.dart 'PassiveMotionHandle'
# 上游 1.9.2 新增的刷新率/帧缓存开关
check app/lib/performance/performance_state.dart "performance.refresh_rate"
check app/lib/performance/performance_state.dart "performance.frame_cache"
# root 引擎：chroot 内以 uid 0 运行引擎（rootMode 关掉 setpriv 降权），由设置页开关控制
check app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/ChrootLaunch.kt 'rootMode'
check app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/ChrootLaunch.kt 'if (!rootMode)'
check app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/ChrootLaunch.kt 'ANDROID_TOOLS'
check app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/ChrootLaunch.kt 'chroot /proc/1/root'
check app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/DshProcess.kt 'rootMode = rootEngine'
check app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/DshProcess.kt 'rootEngine: Boolean'
check app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/RuntimeController.kt 'rootEngineEnabled'
check app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/RuntimeController.kt 'K_ROOT_ENGINE'
# rootfs 权限自愈（任何启动模式前修复 exec 位/凭据/tmp 权限；按 runtime 版本打 stamp）
check app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/RootfsSelfHeal.kt 'object RootfsSelfHeal'
check app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/RootfsSelfHeal.kt 'fun interface Chmod'
check app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/RootfsSelfHeal.kt 'fun reclaim('
check app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/RootfsSelfHeal.kt 'fun resetTmp('
check app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/RootfsSelfHeal.kt '.selfheal-'
# 自愈被真正接进启动链（DshProcess 启动前调用）
check app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/DshProcess.kt 'RootfsSelfHeal.run('
if [ $fail -ne 0 ]; then echo "FORK FEATURES MISSING"; exit 1; fi
echo "fork features intact"
