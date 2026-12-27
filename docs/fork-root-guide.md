# 从上游 1.7.0 改造出本 fork：完整补丁说明

本文是可操作的改造清单：拿到与分叉点相同的上游树，按本文逐处修改，就能得到与本仓库 `main` 一致的代码。

- **基线**：上游 `main` 的 `6c668d481`（2026-12-07）。它位于 tag **v1.7.0**（`68de249c`，2026-12-06）之后 105 个提交
- **从 v1.7.0 tag 开始**：先合入 `v1.7.0..6c668d4` 这 105 个提交，再按本文改；直接在 tag 上改，上游文件的上下文与行号都对不上
- **本 fork 相对基线**：**73 个文件**，新增 19、修改 54、删除 0，合计 +5846 / −670
- **来源**：三档终端权限与插件描述翻译移植自 [ghjicb/dsh-Go](https://github.com/ghjicb/dsh-Go)；Root 后端、chroot 引擎、Runtime 与 CI 改动为本仓库所作
- **建议做法**：新增文件整份抄；修改文件按「改动点」逐处改。文末附完整文件清单

---

## 0. 一句话架构

上游的 `android_shell` 走「App → 独立 shell 守护进程（ADB / Shizuku）→ 执行」，单条命令受 **2048 字节 / 60 秒**约束，每条命令原生确认。

本 fork 在这条链路之外增加了第二条后端，并把引擎启动方式扩成四级：

```
android_shell（上游）
  App → 守护进程（ADB / Shizuku）→ sh
        2048 B / 60 s，逐条确认

android_shell（本 fork 增加 root backend）
  App → ShellGuard.judge → su -c → 输出写临时文件 → 读回
        8192 B / 120 s，逐条确认；三档决定放行范围

引擎启动（本 fork）
  chroot → tawcroot → direct → proot
  前者失败自动降级；safe 恢复模式直接走 proot
```

chroot 这条路里，**root 只做两件事**：`mount --bind` 和 `chroot(2)`。进入 rootfs 后立刻用 `setpriv` 降到 App 的 uid（保留其附加组），否则 PhoneBridge 的 `SO_PEERCRED` 校验不过，引擎能起来但所有手机工具都不可用。

---

## 1. 环境准备

| 组件 | 版本 | 说明 |
|---|---|---|
| Flutter | **3.47.7** | Dart 3.13.x，`app/pubspec.yaml` 要求 `^3.13.4` |
| JDK | **17** | Gradle 9.3 需要 17+；CI 用 Temurin 17 |
| Gradle | **9.3.1** | wrapper 已固定 |
| AGP | **9.1.0** | `app/android/settings.gradle.kts` |
| Android SDK | 36 | build-tools 36.0.0 |
| NDK | 28.x | 编译 tawcroot / runtime |
| Node.js | **24.23.0** | 由 `runtime/build-runtime.sh` 打进 rootfs |
| Python | 3.12.x | rootfs 内，`build-runtime.sh` 的 pin 表管理 |
| 内存 | **≥ 8 GB** | Gradle 建议 `-Xmx1800m` + 单 worker，否则 daemon 易被 OOM 杀 |

---

## 2. 权限模型层

### 2.1 `app/android/.../phone/ShellGuard.kt`（新增，539 行）

三档权限的核心判定，纯 Kotlin、无 Android 依赖，便于单测。

```kotlin
enum class ShellMode(val key: String) { ORIGINAL("original"), SAFE("safe"), FULL("full") }

sealed class ShellVerdict {
    object Allow : ShellVerdict()
    class Deny(val reason: String) : ShellVerdict()
    class Confirm(val reason: String, val script: String?) : ShellVerdict()
}

object ShellGuard {
    fun judge(mode: ShellMode, command: String, allowed: Set<String>, sdcardAllowed: Boolean): ShellVerdict
}
```

判定顺序（`judge` 内部）：

1. `ORIGINAL` 直接 Deny；`FULL` 允许任意命令（仍由上层逐条确认）。
2. 空命令、控制字符、超长命令 Deny。
3. `LOCKED` 组（包管理、`su` 相关等）在 `SAFE` 下整组 Deny。
4. `SCRIPTS`（`sh -c`、`eval` 等）在 `SAFE` 下返回 `Confirm`，由用户当次决定。
5. 命令按 `;`、`&&`、`||`、管道、重定向切段，逐段检查；`FORBIDDEN`（`pivot_root`、`reboot`、`shutdown`、`halt` 等）永久 Deny。
6. 路径参数先做 `..` 归一化与 `canonicalPath`，再判断是否落在 `APP_PRIVATE`、`BASE_ROOTS` 或只读的相册目录（`DCIM`、`Pictures`、`Movies`）。
7. `SAFE` 下命令必须在用户勾选的 `allowed` 集合里；写操作只允许 `Download` 与 `/data/local/tmp`（`sdcardAllowed` 打开后放宽到整个 `/sdcard`）。

> **来源**：档位模型、判定逻辑与设置页移植自 [ghjicb/dsh-Go](https://github.com/ghjicb/dsh-Go)。本仓库保留了白名单、路径规则与只读目录，未纳入该仓库后续加入的 92 个敏感应用清单。

### 2.2 `app/android/.../phone/shell/RootShellExecutor.kt`（新增，578 行）

实现上游的 `PhoneShellExecutor` 接口，作为 `AndroidShellController` 的第三种 backend。

- **状态**：`mode` / `allowed` / `sdcardAllowed` / `authorized` / `suPath` / `recent`，与设置页共用 `dsh_phone` 这份 SharedPreferences
- **授权**：`authorize()` 只跑固定的 `id -u` 探针，不执行模型命令；首次授权等待上限 **120 秒**，成功标准是 `uid == 0`
- **执行**：`execute()` 先过 `ShellGuard.judge`，再拼一条 `su -c` 脚本，经 `RootProcess.launchRedirected` 把输出写进临时文件后读回（避免管道 64 KiB 缓冲阻塞）
- **取消**：`cancel(ownerId)` / `cancelAll()`，按 `/proc` 父子关系先杀子再杀父
- **错误码**：`rootOriginalMode`、`rootNotAuthorized`、`rootDenied`、`rootTimeout`、`suMissing`
- **记录**：最近 100 条真实命令，供设置页展示

### 2.3 `app/android/.../runtime/SuPath.kt`（新增，153 行）

`su` 不一定在 `/system/bin`：

- 候选顺序覆盖 `/system/bin/su`、`/system/xbin/su`、`/sbin/su`、`/debug_ramdisk/su`、`/product/bin/su` 等
- 每个候选先用 `command -v` 解析真实路径，再跑 `id -u` 确认返回 0
- 兼容 KernelSU / SukiSU / APatch 的虚拟路径（`exists()` 为假、授权后可用）与 Magisk 30.3+ 把 `su` 注入 PATH 首项
- 解析结果缓存在 `dsh-root-shell-v1`，下次直接复用；停止引擎时不会重新等 120 秒授权

### 2.4 `background/RootProcess.kt`（修改，+16 行）

- 增加 `pid()`、`waitFor(timeoutMs)`、`exitValue()`
- 新增 `launchRedirected(command, output)`：工作目录固定为输出文件所在目录，stdout/stderr 重定向到文件，stdin 接 `/dev/null`

---

## 3. 协议与上限

### 3.1 `phone/shell/ShellProtocol.kt`

| 常量 | 上游 | 本 fork |
|---|---|---|
| `MAX_TIMEOUT_MS` | 60 000 | 60 000（ADB / Shizuku 仍用） |
| `MAX_COMMAND_BYTES` | 2048 | 2048 |
| `ROOT_MAX_TIMEOUT_MS` | — | **120 000** |
| `ROOT_MAX_COMMAND_BYTES` | — | **8 × 1024** |

新增 `timeoutError(timeoutMs, max)` 与 `commandError(command, maxBytes)` 的可变上限重载，供 Controller 按 backend 传入不同限制。

### 3.2 `phone/PhoneAndroidShell.kt`（修改，17 行）

- 参数解析层放宽到最宽边界（8 KiB / 120 s），因为它看不到 backend；真正的收窄在 `AndroidShellController` 里按 backend 做
- 允许模型附带无害的 `description` 键（只接受这一个额外键，`backend`/`uid` 等仍不可伪造）
- 身份校验增加 `backend == "root" && uid == 0`

### 3.3 `phone/shell/ShellLink.kt`（修改，12 行）

`probe()`、`call()` 增加 `timeoutMs` 参数，默认仍为 `ShellProtocol.RPC_TIMEOUT_MS`；Root 探测可以传更长的预算。

### 3.4 `phone/PhoneCore.kt`（修改，3 行）

`ANDROID_SHELL` 的工具预算从 120 秒提到 **300 秒**：Root 可能先在 `su` 弹窗里等 120 秒，再跑 120 秒命令。

---

## 4. Controller 与通道

### 4.1 `phone/shell/AndroidShellController.kt`（修改，+58 行）

- backend 合法值从 `{adb, shizuku}` 扩到 `{adb, shizuku, root}`
- 持有 `RootShellExecutor(this.context, onChanged)`
- `status()`：
  - `ready` 对 root 看 `mode != original`，不再要求 `ShellLink`
  - `uid` 对 root 固定报 0
  - 增加 `root` 子对象（mode / allowed / sdcardAllowed / authorized / suPath / commands / recent）
- `status()` 里的 `maxTimeoutMs` / `maxCommandBytes` 按 backend 返回 120 s / 8 KiB 或 60 s / 2048
- 新增 `setRootShellMode`、`setRootShellAllowedCommands`、`setRootShellSdcardAllowed`、`requestRootAuthorization`
- 选择 Root 但仍是原版档时，启动探测返回 `rootOriginalMode`
- 切 backend 时顺带 `root.cancelAll()`

### 4.2 `phone/PhonePlugin.kt`（修改，+42 行）

新增 IPC 方法，全部校验参数键集合，避免夹带：

| 方法 | 参数 | 作用 |
|---|---|---|
| `setRootShellMode` | `mode: original\|safe\|full` | 切档 |
| `setRootShellAllowedCommands` | `commands: string[]` | 保存该档勾选 |
| `setRootShellSdcardAllowed` | `on: bool` | 允许写整个 `/sdcard` |
| `requestRootShellAuthorization` | 无 | 触发一次 `su` 授权 |
| `setShellMode` / `setAllowedCommands` / `setSdcardAllowed` | 同上 | 设置页走 PhoneControl 的旧通道，保持兼容 |

`android_shell` 的启用参数也接受 `backend = "root"`。

### 4.3 `phone/PhoneControl.kt`（修改，+41 行）

- `status` 增加 `shell` 节点：`mode`、`allowed`、`sdcardAllowed`、`commands`
- 读写 `dsh_phone` 里的 `shell_mode`、`shell_safe_allowed`、`shell_full_allowed`、`shell_sdcard_allowed`
- **每档各记各的勾选**：切档不会覆盖另一档的选择
- `sdcardAllowed` 在 `FULL` 档恒为 true

### 4.4 `phone/PhoneToolCatalog.kt`（修改，6 行）

只改 `android_shell` 的说明文字：提到 Root 后端、8192 字节 / 120000 ms，并注明 Shizuku/ADB 仍是 2048 / 60000。

**不新增 `shell` 工具**：工具名与参数 schema 保持不变，避免上游要求的 KV cache 失效。`scripts/check-fork-symbols.sh` 里有一条专门检查「不得出现多余的 shell 工具」。

---

## 5. Flutter 前端

### 5.1 `lib/phone/phone_channel.dart`（修改，+80 行）

- `PhoneShellStatus`：`mode`、`allowed`、`sdcardAllowed`、`commands`
- `PhoneShellCommand`：命令清单条目
- 状态解析增加 `root` 子对象
- 方法：`setShellMode`、`setAllowedCommands`、`setSdcardAllowed`、`requestRootAuthorization`、`setRootShellMode`、`setRootShellAllowedCommands`、`setRootShellSdcardAllowed`

`lib/phone/android_shell_channel.dart` 同步增加 backend `root`、`requestRootAuthorization` 与错误码映射（`rootDenied`、`rootTimeout`、`suMissing`、`rootOriginalMode`）。

> 这两个文件必须与 Kotlin 侧一起改：少了方法名，Flutter 编译期就会报错，不是运行时才出问题。

### 5.2 `lib/state/phone_state.dart`（修改，+52 行）

`setShellMode`、`setAllowedCommands`、`setSdcardAllowed`：先乐观更新 UI，再 `refreshStatus()` 拉服务端真值（切档会连带改变 `sdcardAllowed` 与默认勾选）。

### 5.3 `lib/ui/phone/shell_permissions_page.dart`（新增，450 行）

设置页主体：

- 三张档位卡（原版 / 进阶 / 高危），切到高危弹一次风险确认
- 「额外设置」：聊天页显示胶囊、展开命令清单、允许读写整个 `/sdcard`
- 命令清单按分组展示，进阶模式下锁死的组整组置灰
- 最近记录 100 条

### 5.4 入口

- `lib/ui/settings/settings_screen.dart`（+12 行）：设置 › 权限区加「终端权限」入口，右侧显示当前档位
- `lib/ui/features/permission_page.dart`（+15 行）：手机卡片里加入口
- `lib/ui/phone/android_shell_page.dart`（+61 行）：backend 选择加 Root，Root 授权按钮与错误码文案；另加「显示会话权限胶囊」开关

### 5.5 胶囊

| 文件 | 作用 |
|---|---|
| `lib/ui/chat/dock/root_pill.dart`（新增，78 行） | 输入条上方胶囊：原版隐藏、进阶黄色「终端 · 进阶」、高危红色「终端 · 高危」，点击进设置 |
| `lib/state/chat_pills_state.dart`（新增，35 行） | 终端胶囊显示开关，持久化到 SharedPreferences |
| `lib/state/session_pill_state.dart`（新增，36 行） | 「完全权限」会话胶囊的独立开关 |
| `lib/ui/chat/dock/chat_dock.dart`（+24 行） | `RootDockSlot`：原版档必须传 `child: null`，不能靠 `RootPill` 自己返回 `SizedBox.shrink()`，否则 DockSlot 仍会加底部间距，宠物悬空 |
| `lib/ui/chat/chat_screen.dart`（+53 行） | 挂载胶囊；只读条包一层 `PetPerch`（`PerchKind.composer`），宠物不再悬空 |

### 5.6 文案

`app/lib/l10n/app_zh.arb`、`app_en.arb`、`parts/phone_*.arb` 增加 `phoneChrootEngine`、`phoneChrootHint`、`phoneChrootUnavailable` 等键；`gen/` 下的五个生成文件同步更新。

---

## 6. chroot 启动引擎（实验）

这是 1.7.0 线新增的最大一块，也是「重启引擎后终端打不开」那组修复所在。

### 6.1 设计

```
su -c chroot-launch.sh <appPid>
  ├─ 卸载上一轮残留（子挂载先、父挂载后，全部 umount -l）
  ├─ 逐项 bind：/dev /proc /sys /system /apex /sdcard /storage
  ├─ /dev 的每个子挂载单独 flat bind（不用 --rbind）
  ├─ devpts / proc 自检，缺失就重建
  ├─ 写 rootfs 的 passwd/group，映射 App uid 与附加组
  ├─ chroot rootfs + env -i + setpriv --reuid/--regid --groups
  ├─ 子进程 oom_score_adj=0，写 pid + starttime
  └─ watchdog 5 秒轮询 App 是否还活着；退出时 EXIT trap 全量 umount
```

### 6.2 涉及文件

| 文件 | 改动 |
|---|---|
| `runtime/ChrootLaunch.kt` | 新增，516 行：可用性探测、脚本生成、`killGuest` |
| `runtime/DshProcess.kt` | +140 行：启动优先级、chroot 分支、失败降级 |
| `runtime/RuntimeController.kt` | +139 行：开关状态、停止闸门、启动失败记忆 |
| `runtime/RuntimePlugin.kt` | +8 行：`setChrootEngine` IPC |
| `lib/runtime/runtime_bridge.dart` | +15 行：三个状态字段与 `setChrootEngine` |
| `lib/ui/settings/direct_engine_settings.dart` | +29 行：开关与不可用提示 |

### 6.3 可用性与优先级

`ChrootLaunch.unavailable(rootfs)` 返回第一个不满足的条件：

| 返回值 | 条件 |
|---|---|
| `chrootNoSu` | PATH 上没有 `su` |
| `chrootNoChroot` | 没有 `chroot` 命令 |
| `chrootNoSetpriv` | rootfs 内没有 `/usr/bin/setpriv` |

启动优先级在 `DshProcess.start()` 里：

```
chroot > tawcroot > direct > proot
```

- 默认在设备支持时开启 chroot（除非用户已打开直接启动）
- 某次启动若 chroot 没能让 DSH 起来，记下 `chrootEngineFailedRuntime`，该 runtime 版本下次直接用 tawcroot
- `safe` 恢复模式一律回到 proot
- 三个开关互斥；切换必须停引擎

### 6.4 启动脚本怎么生成

`ChrootLaunch.prepare()` 的输入是上游已经展开占位符的 PRoot argv（`-b host:guest ... /usr/bin/env -i ...`），输出一个 `Plan`：

```kotlin
data class Plan(
    val argv: List<String>,          // su -c "sh chroot-launch.sh <appPid>"
    val environment: Map<String, String>,
    val cwd: String,
    val launchScript: File,
    val cleanupScript: File,
    val guestPidFile: File,
)
```

解析要点：

1. 只保留落在 `/dev`、`/proc`、`/sys`、`/system`、`/apex`、`/sdcard`、`/storage` 的 bind；rootfs 内部的 bind 与 `/dev/null` 跳过
2. 每个目标先 `mkdir -p`、`chmod 755`（强制停止过的上一轮可能留下 mode 000 的空目录）、`umount -l`，再 `mount -o bind`
3. `/dev` 的子挂载从 `/proc/self/mounts` 实时枚举（Android 13 有 devpts / binderfs / cgroup / usb-ffs，各 ROM 不同），逐个 flat bind；子挂载失败只告警，不中断启动
4. 所有挂载目标记进 `mounted`，供 trap 逆序卸载

### 6.5 终端打不开的修复（重点）

只重启引擎（App 进程还在）时，上一轮 guest 可能没完全回收，或它的 lazy umount 还没完成。此时：

- 新的 bind 叠在旧挂载上，看到的是旧的、常常为空的子树
- `/dev/pts` 没有 `ptmx` 节点，guest 只有 `/dev/ptmx` 这个字符设备却没有 devpts 支撑
- node-pty 打开 PTY 时报 **ENODEV** → 终端起不来

对应三层修复：

```sh
# 1) 挂载前先清残留：子挂载先、父挂载后
umount -l '<rootfs>/dev/pts' 2>/dev/null || :
umount -l '<rootfs>/dev'     2>/dev/null || :
# ...

# 2) devpts 自检自愈：没有 ptmx 就重建一个 devpts
if [ ! -c '<rootfs>/dev/pts/ptmx' ]; then
  umount -l '<rootfs>/dev/pts' 2>/dev/null || :
  mount -t devpts -o gid=5,mode=620,ptmxmode=666 devpts '<rootfs>/dev/pts' \
    2>/dev/null && mounted="<rootfs>/dev/pts $mounted" \
    || echo '[chroot] devpts fallback failed' >&2
fi

# 3) /proc 同样自检：bind 成功但树是空的，会让 /proc/self/oom_score_adj 失败
if [ ! -d '<rootfs>/proc/self' ]; then
  umount -l '<rootfs>/proc' 2>/dev/null || :
  mount -t proc proc '<rootfs>/proc' 2>/dev/null || echo '[chroot] proc fallback failed' >&2
fi
```

另外两条约束：

- **全部用 `umount -l`**：`/dev` 带着 15 个子挂载，普通 `umount` 返回 EBUSY，整棵子树（含 devpts）都留在原地
- **顺序不能反**：必须先 bind `/dev`，再 bind `/dev/pts`；反过来会被 `/dev` 的 bind 覆盖

### 6.6 身份映射

guest 以 App uid 运行（PhoneBridge 用 `SO_PEERCRED` 对比 `myUid`），但原版 rootfs 里没有这个账号：

- bash 解析不了 `\u`，提示 `I have no name!`
- Debian 的 `/etc/bash.bashrc` 调 `groups`，每个 Android gid 打一行 `cannot find name for group ID`

`chroot-identity.sh` 在 chroot 前以 root 运行，幂等写入：

- `/etc/passwd`：确保只有一条 `dsh` 行，uid 与当前 App uid 一致
- `/etc/group`：给主 gid 和每个附加 gid 补 `aid_<gid>`，不重复

`setpriv` 用 `--groups=<逗号分隔>` 而不是 `--clear-groups`：Android 的 `AID_INET (3003)` 是附加组，清掉后 guest 里 `bind()` 会 EACCES。

### 6.7 三层生命周期

| 层 | 机制 |
|---|---|
| 1. watchdog | 启动脚本记录 App pid 与 starttime，每 5 秒检查一次；App 没了就按 starttime 校验 guest 没有被 PID 复用，再 `kill -9` |
| 2. oom_score_adj | guest 内先把 `oom_score_adj` 置 0（Magisk 下 root 会是 -1000），watchdog 失效时 LMK 仍能回收 |
| 3. pid 文件 | root 写 `chroot-guest.pid`（pid + starttime）到 App 私有目录，rootfs 的 pid 文件清理不会误删 |

### 6.8 停止：一个 root shell 出一个结论

`ChrootLaunch.killGuest()` 不再由 App 去读 `/proc`（untrusted_app 读不到 magiskd 会话里的进程，EACCES 会被误判成「已退出」，于是从来没杀，下一次启动就起了第二个引擎）。它把读 stat、校验 starttime、kill、轮询、清理全部放进**一个 root 脚本**，只回一行 `VERDICT:<state>`：

| VERDICT | 含义 | 是否清理挂载 |
|---|---|---|
| `gone` | pid 槽已空 | 是 |
| `reused` | starttime 不符，PID 被复用 | 是（不杀） |
| `killed` | 已杀且 `/proc` 消失 | 是 |
| `still` | 杀不掉 | **否**（活着的 guest 还在用这些挂载） |
| `timeout` | root 脚本 30 秒没返回 | 否 |

`su` 路径没有缓存时直接返回失败，不会为了停止去等 120 秒授权。

### 6.9 停止 / 启动竞态

`RuntimeController`：

- `stopInFlight`（`@Volatile`）：停止开始到 umount 结束之间，新的 start 直接拒绝/排队，避免「stop 还没卸完，start 已经 bind」
- 停止后 `check(p.awaitExit(15_000))`：15 秒内没退干净就报 `runtime stop incomplete; retry reset after cleanup`，不继续往下走
- `DshProcess` 的 `chroot` 分支不依赖 Java 的 `Process` 句柄（`su` 会 fork 给 magiskd 后立刻退出），一律走 pid 文件

### 6.10 设置页

`direct_engine_settings.dart` 增加「chroot 启动（实验）」开关：

- 设备不支持时置灰，副标题显示 `phoneChrootUnavailable`
- 引擎运行中不能切，提示先停止
- 文案明确「默认开启」「chroot → tawcroot → proot」「root 只负责挂载与 chroot」

### 6.11 测试

`ChrootLaunchTest.kt` 11 个用例，覆盖本轮修复：

```
devIsBoundFlatAndItsChildrenExplicitly
devptsIsVerifiedAndRebuiltWhenMissing
procIsVerifiedAndRebuiltWhenEmpty
leftoversAreUnmountedBeforeTheFirstBind
bindFailuresAreReportedInsteadOfSwallowed
devChildrenAreUnmountedBeforeDev
otherRootsStayPlainBinds
everyUnmountIsLazyIncludingTheExitTrap
identityIsMappedBeforeTheGuestStarts
identityScriptIsKeyedOnTheUidAndNamesEveryGroup
everyGeneratedScriptIsExecutable
```

### 6.12 限制

- 必须有 root（Magisk / KernelSU / APatch），且设备内核允许 `chroot`
- 依赖 rootfs 内的 `setpriv`；没有就退回 tawcroot / proot
- 只处理 bind 挂载，不做 cgroup / namespace 隔离，不是安全沙箱
- 部分 ROM 的 toybox `--rbind` 行为不一致，因此全部改成了 flat bind，挂载项会变多

---

## 7. Runtime 更新

### 7.1 `runtime/build-runtime.sh`（修改，6 行）

```sh
NODE_VERSION="${NODE_VERSION:-24.23.0}"

PIN=(
  [node-v24.23.0-linux-arm64.tar.xz]=2887a787e600588c0bac69748f8544b5627aff1e6957634225e6f59940297d7b
  [node-v24.23.0-linux-x64.tar.xz]=2fc22187ff0f84142061112bb34fa8e1f5161172f0735b8aa98ba45917fa2369
)
```

- 两个架构都固定 sha256，来源为 `nodejs.org/dist/v24.23.0/SHASUMS256.txt`，并与 npmmirror 镜像交叉核对
- `.github/workflows/ci.yml`、`goldens.yml` 的 `NODE_VERSION` 同步改为 24.23.0
- `THIRD_PARTY_NOTICES.md`、`app/lib/ui/common/third_party_licenses.dart` 的版本号同步

### 7.2 `runtime/locks/ubuntu-noble-{arm64,amd64}.json`

重新解析 noble 24.04.5 的 27 个包：`ca-certificates`、`tzdata`、`openssl`、`git`、`perl`、`krb5`、`libsasl2`、`libssh`、`libexpat`、`libnghttp2`、`libbrotli` 等。

### 7.3 `runtime/RuntimeUpgradeCompatibility.kt`（修改，+28 行）

- 不再用 `baseId`（含 deb pin 与 Python 哈希）判等：日常系统包更新会误伤
- 新增 `sameBaseRelease()`，只比 Ubuntu 的 `major.minor`：24.04.5 → 24.04.6 放行，24.04 → 26.04 仍拒绝
- Python 补丁差异不再阻断升级（`EngineUpgrade` 保留 `/opt/python` 与用户的 site-packages）

---

## 8. 构建与 CI

### 8.1 `app/android/app/build.gradle.kts`（+5 行）

```kotlin
val chrootTest = providers.gradleProperty("chrootTestPackage").orNull == "true"
check(!(chrootTest && (sideBuild || runBuild))) { ... }

val variantSuffix = when {
    chrootTest -> ".chroot"
    runBuild -> ".run"
    sideBuild -> ".test"
    else -> ""
}
```

- 包名 `.chroot`，应用名带「chroot测试」，可与正式包共存
- **不是功能开关**：没有 BuildConfig 条件编译，代码完全一样
- 构建：`./gradlew assembleRelease -PchrootTestPackage=true`

### 8.2 签名

`app/android/key.properties` 指向自己的 jks；CI 从 secrets 还原：

| Secret | 内容 |
|---|---|
| `ANDROID_KEYSTORE_BASE64` | jks 的 base64 |
| `ANDROID_KEYSTORE_PASSWORD` | store 口令 |
| `ANDROID_KEY_ALIAS` | 别名 |
| `ANDROID_KEY_PASSWORD` | key 口令 |
| `ANDROID_DEBUG_KEYSTORE_BASE64` | debug 包用的同一把 key |

`RELEASE_*` 命名也兼容。缺 keystore 时构建仍成功，但会退回 runner 临时生成的 debug key，**装不上已有安装**。

### 8.3 `.github/workflows/release-apk.yml`（重写）

- `runs-on: ${{ vars.RELEASE_RUNNER || 'ubuntu-24.04' }}`：没有自托管 runner 时跑 GitHub 托管机
- hosted 上显式装 Flutter 3.47.7、Temurin 17；删 dotnet/ghc/swift/模拟器腾磁盘
- 输入：`version`（必填）、`upload_release`、`include_debug`、`chroot_test`
- 产物：`dsh-go-<ver>-arm64.apk`、`…-debug.apk`、`…-chroot.apk`、`SHA256SUMS`
- chroot 包只作为 run artifact，不进 Release
- runtime 产物（`runtime/out`，约 149 MB）按内容哈希缓存：键覆盖 `runtime/**` 与三个 app 资源路径，命中就跳过组装，只校验 rootfs 大小与 4 个 jniLib
- 下载物（`runtime/.cache`）单独缓存，因此组装本身约 2–5 分钟；超时 120 分钟，余量留给 Flutter SDK 与 Gradle 冷启动

### 8.4 触发方式

| 工作流 | 改动 |
|---|---|
| `ci.yml` | 删 `push`，只留 `pull_request` + `workflow_dispatch`；Node 24.23.0；`checks` 先跑 `check-fork-symbols.sh`，去掉 iOS 回归 job |
| `goldens.yml` | Node 24.23.0 |
| `ios-compile.yml`、`ios-guest.yml`、`ios-ui-tour.yml` | 删 `push`，只留手动（`ios-compile` 保留 `workflow_call`） |
| `ohos-compile.yml` | 删 `push`，只留手动 + `workflow_call` |
| `sync-upstream.yml` | 新增：`safe` / `prefer-fork` 两种策略 + `dry_run`；合并后跑符号检查，失败即 abort |

### 8.5 `scripts/check-fork-symbols.sh`（新增，48 行）

合并上游后检查 21 个必需符号 + 1 个可选符号：ShellGuard、RootShellExecutor、AndroidShellController 的 root 分支、PhoneControl、PhoneToolCatalog、phone_channel、phone_state、RootPill、ShellPermissionsPage、PluginTranslator，以及它们是否真的挂到 `chat_dock`、`settings_screen`、`plugin_detail_sheet`、只读条上。

---

## 9. 测试与验证

| 测试文件 | 用例数 | 覆盖 |
|---|---|---|
| `ChrootLaunchTest.kt` | 11 | chroot 脚本生成、devpts/proc 自愈、卸载顺序、身份映射 |
| `ShellGuardTest.kt` | 7 | 三档判定、路径规则、脚本确认 |
| `RootCommandAdmissionTest.kt` | 4 | root 准入与拒绝原因 |
| `SuPathTest.kt` | 2 | 候选解析与缓存 |
| `PhoneAndroidShellTest.kt` | 24 | 参数解析、backend 身份校验（含 root） |
| `RootBackendTest.kt` | 18 | Root 后端状态机 |
| `ShellProtocolTest.kt` | 8 | 上限与错误信息 |
| `RuntimeUpgradeCompatibilityTest.kt` | 14 | major.minor 放行/拒绝 |

```bash
cd app/android
./gradlew testArm64DebugUnitTest
```

---

## 10. 完整改动清单

### 新增（19）

| 行数 | 文件 |
|---:|---|
| 539 | `app/android/.../phone/ShellGuard.kt` |
| 578 | `app/android/.../phone/shell/RootShellExecutor.kt` |
| 516 | `app/android/.../runtime/ChrootLaunch.kt` |
| 153 | `app/android/.../runtime/SuPath.kt` |
| 133 | `app/android/.../test/.../ShellGuardTest.kt` |
| 148 | `app/android/.../test/.../RootCommandAdmissionTest.kt` |
| 167 | `app/android/.../test/.../ChrootLaunchTest.kt` |
| 28 | `app/android/.../test/.../SuPathTest.kt` |
| 450 | `app/lib/ui/phone/shell_permissions_page.dart` |
| 371 | `app/lib/ui/plugins/plugin_translate.dart` |
| 78 | `app/lib/ui/chat/dock/root_pill.dart` |
| 35 | `app/lib/state/chat_pills_state.dart` |
| 36 | `app/lib/state/session_pill_state.dart` |
| 48 | `scripts/check-fork-symbols.sh` |
| 57 | `scripts/patch-readonly-perch.py` |
| 77 | `scripts/patch-settings.py` |
| 202 | `.github/workflows/sync-upstream.yml` |
| — | `app/test/share/goldens/card_long_light.png` |
| 638 | `docs/fork-root-guide.md` |

> 两个 `scripts/patch-*.py` 是 1.6.x 的「合并后注射」方案。1.7.0 已把设置入口与 `PetPerch` 写进源码，构建链路不再调用它们；保留仅作历史参考。

### 修改（54）

**权限与协议**

```
app/android/.../phone/PhoneAndroidShell.kt               +17
app/android/.../phone/PhoneControl.kt                    +41
app/android/.../phone/PhoneCore.kt                        +3
app/android/.../phone/PhonePlugin.kt                     +42
app/android/.../phone/PhoneToolCatalog.kt                 +6
app/android/.../phone/background/RootProcess.kt          +16
app/android/.../phone/shell/AndroidShellController.kt    +58
app/android/.../phone/shell/ShellLink.kt                 +12
app/android/.../phone/shell/ShellProtocol.kt             +19
```

**Runtime**

```
app/android/.../runtime/DshProcess.kt                       +140
app/android/.../runtime/RuntimeController.kt                +139
app/android/.../runtime/RuntimePlugin.kt                      +8
app/android/.../runtime/RuntimeUpgradeCompatibility.kt       +28
runtime/build-runtime.sh                                      +6
runtime/locks/ubuntu-noble-amd64.json                        +42
runtime/locks/ubuntu-noble-arm64.json                       +174
```

**Flutter**

```
app/lib/l10n/app_en.arb                         +5
app/lib/l10n/app_zh.arb                         +5
app/lib/l10n/gen/app_localizations.dart        +18
app/lib/l10n/gen/app_localizations_en.dart     +10
app/lib/l10n/gen/app_localizations_zh.dart     +10
app/lib/l10n/parts/phone_en.arb                 +5
app/lib/l10n/parts/phone_zh.arb                 +5
app/lib/main.dart                              +11
app/lib/phone/android_shell_channel.dart       +90
app/lib/phone/phone_channel.dart               +80
app/lib/runtime/runtime_bridge.dart            +15
app/lib/state/phone_state.dart                 +52
app/lib/ui/chat/chat_screen.dart               +53
app/lib/ui/chat/dock/chat_dock.dart            +24
app/lib/ui/common/third_party_licenses.dart     +2
app/lib/ui/features/permission_page.dart       +15
app/lib/ui/phone/android_shell_page.dart       +61
app/lib/ui/plugins/plugin_detail_sheet.dart    +13
app/lib/ui/plugins/plugin_inventory_page.dart   +7
app/lib/ui/settings/diagnostics_page.dart       +1
app/lib/ui/settings/direct_engine_settings.dart +29
app/lib/ui/settings/settings_screen.dart       +12
app/lib/update/update_config.dart               +4
```

**构建、测试与文档**

```
app/android/app/build.gradle.kts                                +5
app/android/.../test/.../PhoneAndroidShellTest.kt             修改
app/android/.../test/.../RootBackendTest.kt                   修改
app/android/.../test/.../ShellProtocolTest.kt                 修改
app/android/.../test/.../RuntimeUpgradeCompatibilityTest.kt   修改
.github/workflows/ci.yml
.github/workflows/goldens.yml
.github/workflows/ios-compile.yml
.github/workflows/ios-guest.yml
.github/workflows/ios-ui-tour.yml
.github/workflows/ohos-compile.yml
.github/workflows/release-apk.yml
README.md / README.en.md / THIRD_PARTY_NOTICES.md
```

---

## 11. 注意

- **顺序**：先做第 2–4 节的 Android 侧（ShellGuard → RootShellExecutor → 协议 → Controller → IPC），再做第 5 节 Flutter 侧。`phone_channel.dart` 与 Kotlin 侧的方法名必须严格一致，否则 `flutter build` 直接失败。
- **chroot 是增量**：不做第 6 节也能得到可用的 Root 版，只是引擎仍走 tawcroot / proot；做了才需要在真机上验证 PTY、手机工具和停止/重启。
- **别把 `--rbind` 加回来**：toybox 0.8.6 会返回 0 却只 bind 一层，这是「终端打不开」的根因之一。
- **改完先跑**：`bash scripts/check-fork-symbols.sh`，再跑 `testArm64DebugUnitTest`。
- **本文是说明，不是可直接 `git apply` 的 patch**：上游同名文件在持续变化，按「改动点」理解后再改，比套用固定 diff 稳。
