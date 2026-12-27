> ## ⚠️ 这是原版的修改版本
>
本仓库是**个人 fork**：跟随上游至 **v2.3.3**（上游 `pubspec.yaml` 为 `2.3.3+1`），核心改动包括 **chroot 启动引擎与真 root 引擎模式（实验）**、**Root 免宿主插件解锁开关**、**Android Shell 上限放宽与确认调整**、**AI 防变砖黑名单（覆盖 `android_shell` 与 `bash`）**、**低帧率动效**与**启动回退/自愈**，以及构建与守卫 CI。其中**插件描述自动翻译**移植自 [ghjicb/dsh-Go](https://github.com/ghjicb/dsh-Go)，上游同步与守卫机制、文末免责声明文案也源自/参考该仓库（详见致谢）。**默认 Release 只提供正式包，不默认提供测试包。**
>
> **安装包下载（本仓库发布页）：[Releases 发布页](https://github.com/believe3071/dsh-Go/releases)（[最新正式版直达](https://github.com/believe3071/dsh-Go/releases/latest)）**
>
> **AI 防变砖黑名单始终生效（无开关），不受「始终免确认」豁免；但它只针对写盘/分区等特定危险操作，不是 Root 沙箱，防不了所有变体命令或隐私读取。**
>
> **仅供测试与学习使用。请勿安装在存有重要数据、或你唯一的手机上。**
>
> 👉 **原版在这里：[ccch1mneyyy/dsh-Go](https://github.com/ccch1mneyyy/dsh-Go)**

---

# DSH Go（个人 fork）

把 [DeepSeek Harness](https://github.com/deepseek-ai/deepseek-harness) 装进口袋：在手机上运行 DSH 引擎与 Ubuntu 环境，通过聊天界面使用 AI。

**第三方修改版本，非原版。** 原项目由 [ccch1mneyyy](https://github.com/ccch1mneyyy) 维护。本仓库基于上游同步维护，改动集中在 chroot / root 引擎与回退链、Root 解锁门禁、Android Shell 参数与确认、AI 防变砖黑名单、低帧率动效以及构建/同步 CI；插件描述自动翻译移植自 [ghjicb/dsh-Go](https://github.com/ghjicb/dsh-Go)；同步上游与防丢守卫机制及免责声明文案也源自该仓库，并按本仓库情况做了改写。

<p align="center">
  <picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/pet-girl-typing-zh-dark.gif"><img src="docs/assets/pet-girl-typing-zh-light.gif" width="168" alt="鲸娘 敲代码"></picture> <picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/pet-girl-happy-zh-dark.gif"><img src="docs/assets/pet-girl-happy-zh-light.gif" width="168" alt="鲸娘 完成"></picture> <picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/pet-girl-notification-zh-dark.gif"><img src="docs/assets/pet-girl-notification-zh-light.gif" width="168" alt="鲸娘 等你确认"></picture> <picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/pet-girl-sleeping-zh-dark.gif"><img src="docs/assets/pet-girl-sleeping-zh-light.gif" width="168" alt="鲸娘 睡觉"></picture>
  <br><sub>互动动画：<a href="https://github.com/wp3171216237">淡定吃糖</a></sub>
</p>

## 这个 fork 改了什么

>
> 下列条目按当前 HEAD 相对 `upstream/main`（分叉基点 `9a2c6fe1f`）的实际代码差异与提交记录核对整理；上游已有的能力会明确标注为上游能力。

### 1. Android Shell（`android_shell`）：放宽上限与确认逻辑

Android Shell 及 `shizuku` / `adb` / `root` 三种后端（含 `ShellRootBackend`）**均为上游已有**。AI 通过上游自带的 `android_shell` 工具调用，本 fork **不新增额外的 `shell` 工具**（保持工具名与参数 schema 不变，避免 KV cache 失效）。`ShellRootBackend` 经 `RootProcess.startSu` 拉起常驻的 `AndroidShellMain` root 宿主，命令在宿主内以 Android `sh` 执行，不继承 Ubuntu 工作目录与环境变量。

本 fork 的实际改动：

- **三后端统一放宽上限**（`ShellProtocol.kt`，commit `bf51e782e`）：

  | 项 | 本 fork | 上游 |
  |---|---|---|
  | 单条命令超时上限 | **120000 ms**（默认仍为 30000 ms） | 60000 ms |
  | 命令长度上限 | **8192 字节** | 2048 字节 |
  | 单条命令输出上限 | **128 KiB** | 64 KiB |

  `android_shell` 工具的预算与描述同步放宽（工具描述为「最多 8192 字节」「100–120000」）。
- **普通命令确认可被「始终免确认」豁免**（commit `98d0e1d0c`）：在 `PhoneAndroidShell` 中，当授权策略 `confirmMode == ALWAYS`（始终免确认）时，普通命令直接放行不弹卡。未开启始终免确认时：若已有该 `backend` 与 `uid` 组合的「本轮允许」授权（grant key 为 `android-shell:<backend>:<uid>`）则直接放行；否则弹普通确认卡（带「本轮允许」按钮，允许一次只放行本条）。`android_shell` 自身逻辑并不直接按 `ConfirmMode.TASK` 放行，「本轮允许」来自卡片按钮写入的 grant。
- **AI 防变砖黑名单**挂在上述普通确认检查之前，不受「始终免确认」或本轮 grant 豁免（详见第 10 节）。手动在 App 终端界面输入的命令不经过这层 AI 拦截。

### 2. Root 子系统：免宿主 Root 插件解锁开关（上游基建 + 本 fork 门禁改动）

上游已有完整的插件门控 Root 子系统（`RootAccessGate`、`RootController`、`RootHostMain`、`RootPtyManager` 等）。本 fork 在其上做了以下改动（`RootAccessGate.kt` / `RootController.kt` 净差异）：

- **新增「无需宿主 Root 插件解锁 Root」开关**（`unlockWithoutPlugin`）：在 Root 设置中开启后，即使扫描磁盘没有发现宿主 Root 插件，门禁也判定为解锁；但 `RuntimeController` 报告的 runtime 阻断项仍会强制锁定。关闭该开关或撤销授权会触发级联回收。
- **授权不再隐式开启 Root bridge**：`authorize()` 只置授权状态，Root bridge 保持需在 Root 设置中手动开启的 opt-in 状态。
- Root 设置里当 provider 列表为空时回退显示本地解锁来源（commit `9265a3489`）。

### 3. `chroot` 启动引擎、su 路径解析与自动回退链

新增 `ChrootLaunch.kt`、`SuPath.kt`、`RootfsSelfHeal.kt`，并大幅扩展 `RuntimeController` 与 `DshProcess`（对应 `scripts/check-fork-symbols.sh` 重点守卫项）：

- **chroot 启动方式**：以 root 执行 `chroot /proc/1/root` 等挂载准备进入引擎环境；非 root 模式下用 `setpriv` 降回 App uid 并保留网络附加组。`SuPath` 提供 KernelSU / Magisk / APatch 常见 `su` 路径候选（含 `/data/adb/ksu/bin/su` 等）。
- **默认回退链与手动优先**：未手动指定时按 **chroot → tawcroot → proot** 尝试并在失败时自动回退（`RuntimeController.chrootEngine` 注释与逻辑）；用户手动选择启动方式后以用户选择优先，切到 `tawcroot` 或 `direct` 会同步解除「引擎以 root 运行」开关（`K_ROOT_ENGINE`）。设置页「启动方式」开关在自动回退运行时显示实际生效的模式（commit `69469e4ff`）；撤权后的回退按用户偏好走 tawcroot（commit `29eff76af`）。
- **rootfs 自愈与属主/链接清理**（`RootfsSelfHeal` 及 `TawcrootLinks` 等改动）：修复 root 运行留下的权限问题（如 `bin` 目录 755、`credentials.yaml` 600、`/tmp` 1777 sticky 与入口可执行位探测、stamp 绑定 runtime 版本）；清理 root 属主或不可读的插件链接，避免毒化 tawcroot 安装与 chroot 启动；root 模式退出时把 root 属主文件归还 App uid；凭据文件属主不可读时支持无 root 改名备份自救（commit `f4100946a`、`29eff76af` 等）。

### 4. 真 root 引擎模式（实验，`rootMode` / `rootEngine`）

- 仅在 **chroot** 启动下生效（设置页「引擎以 root 身份运行」开关）：启动时跳过 `setpriv` 降权，引擎以真实 `uid 0` 运行。`PhoneBridge` 与 `SiwcStoreBridge` 接受 `uid 0` 的 guest 连接（鉴权仍靠每次启动的 token / HMAC secret，不依赖 `SO_PEERCRED`）。
- **写入 9 个 Android CLI 包装脚本**：在 root 模式下向 guest 的 `/usr/local/bin` 写入 `am`、`pm`、`input`、`dumpsys`、`settings`、`cmd`、`svc`、`getprop`、`logcat` 九个包装器，内部通过 `chroot /proc/1/root` 调真 Android 二进制（避开单独 bind `/linkerconfig` 或 `/apex` 带来的冻屏风险）；stamp 匹配时不重复写入。
- 托管环境提示模板中加入精简的 Root 自检指引（commit `aada9b16a`）。
- 启动性能优化：批量挂载、精简 `/dev` 子挂载、跳过不必要的凭据 `chmod`、watchdog 不占用启动管道以免延迟 `onExit`（commit `bd2a1c781`、`fbcf74dfe`）。

### 5. `chroot` 独立测试包（仅手动构建自测，默认不提供）

本 fork **默认发布产物只有正式包，不提供测试包下载**。仓库里另有一个仅供手动触发编译自测的工作流 `.github/workflows/build-chroot.yml`，它构建包名为 `io.github.ccch1mneyyy.dsh_app.chroot` 的测试包，可与主包 `io.github.ccch1mneyyy.dsh_app` 并存、互不覆盖；`build-chroot.yml` 输入只有 `version` 和可选的 `build_number`，产物只作为 workflow artifact 留存，**不发布到 GitHub Release**。

正式出包工作流 `release-apk.yml` 的 `side` 输入默认也是 `false`（只出正式包），只有手动显式设为 `true` 时才会额外构建 `*.test` 测试包。

### 6. 低帧率动效（30fps 稀疏帧驱动 + 9 个独立开关）

- 新增 `app/lib/performance/low_fps_repeat.dart` 的 `LowFpsRepeat`：用 `Timer.periodic` 定时产出稀疏帧代替连续 `controller.repeat()`，降低静态缓慢动效的绘制负载；配合上游 `PassiveMotionHandle` / `RefreshRateService`（标记 `streaming_cursor`、`status_dot`、`whale_tail` 等被动动效，避免为它们申请最高刷新率）实现省电叠加（commit `f6e7ed000`、`efb079de8` 及 `ccb485498`）。
- 设置 › 性能页提供 **9 个独立开关**（键名均在 `performance_state.dart`）：`thinking_orb`、`thinking_ticker`、`streamed_reveal`、`stall_dot`、`list_follow`、`activity_whale`、`status_dot`、`progress_halo`、`skeleton`。

### 7. 插件描述自动翻译与只读条挂载

- **插件描述自动翻译**（`plugin_translate.dart`，移植自 [ghjicb/dsh-Go](https://github.com/ghjicb/dsh-Go)，挂载于插件详情页）：优先使用用户配置的 OpenAI 兼容 Provider，无可用配置回退 DeepSeek，支持缓存和原文/译文切换。本 fork 将其提供方与密钥读取限定在**手机本地 providers 与 vault keys**，避免与活跃远程主机的模型列表混配（commit `9265a3489`、`6f59b71b4`）。
- **只读输入条挂载位置**：通过 `scripts/patch-readonly-perch.py` 将 `ReadOnlyBar` 以 `PerchKind.composer` 挂到 `PetPerch` 上，避免只读提示条脱离桌宠悬浮层。

### 8. 源码守卫测试与 fork 功能保护

- `ProcessLaunchGuardTest` 白名单管理：`RootProcess.kt` 的 `ProcessBuilder` 构造受数量与重定向方式约束；本 fork 为 BL 解锁状态只读探测在 `BrickGuardService.kt` 中新增的固定 `su -c cat /proc/bootconfig …` 启动命令也已登记进白名单。
- `scripts/check-fork-symbols.sh`（fork 功能守卫脚本）：这套「同步上游工作流 + 符号守卫脚本」的组合机制源自 [ghjicb/dsh-Go](https://github.com/ghjicb/dsh-Go) 的同名脚本与同步流程（本仓库将同步流程改写为手动触发的合并、加入 `safe` / `prefer-fork` 策略，守卫项换成本仓库自身的符号清单，未沿用其 `fork-protected-files.txt` 清单与 issue/邮件通知流程）。当前在 CI（`ci.yml` 与单独的 `fork-gate.yml`）以及手动同步上游工作流中检查关键 fork 文件和符号是否还在，并拒绝 `PhoneToolCatalog` 出现独立的 `shell` 工具。检查清单覆盖 chroot 启动与回退、`rootMode` 与启动包装器、`RootfsSelfHeal`、Root 解锁门禁开关、插件翻译和低帧率动效等当前在维护的改动。
- **三档终端权限已主动放弃**：早期曾移植自 ghjicb 的「三档终端权限（原版 / 进阶 / 高危，`ShellGuard`）」后来由本仓库**主动放弃**并移除，当前 App 与工具链均不提供三档模式。仓库里残留的 `scripts/patch-settings.py`（注入已不存在的 `shell_permissions_page.dart`）只是尚未清理的历史脚本，不被任何 CI 或构建工作流调用。

### 9. 构建、更新与 CI 工作流改动

- **应用内更新指向 fork 自身**：`app/lib/update/update_config.dart` 里的 `updateRepo` 在源码中已直接设为 `believe3071/dsh-Go`（同步上游时若该常量被改回上游需恢复）；正式非 side 包发布时用 `release_assets.py` 生成并上传 `update.json`（`side=true` 包不生成）；发布工作流拒绝改动已发布的 Release（commit `f0e522b3f`、`4dd3ba48a`、`9265a3489`）。
- **触发与单任务运行**：`ci.yml` 关闭 push 自动触发，仅在 PR 或手动 `workflow_dispatch` 时运行；手动运行支持 `job` 输入单独跑某一个 lane（如 `job=android`、`job=runtime`）。新增 `targeted.yml`（按指定路径或输入定向跑测试/analyze）与 `fork-gate.yml`。
- **手动上游同步**：`sync-upstream.yml`（手动触发）支持 `upstream_repo`（默认 `ccch1mneyyy/dsh-Go`）、`strategy`（`safe` 冲突即停 / `prefer-fork`（`git merge -X ours`，重叠 hunk 取 fork 一侧；modify/delete 与 rename 冲突仍停下交人处理））、`dry_run` 输入；合并后运行 `scripts/check-fork-symbols.sh` 失败即中止，同步过程中保留 fork 自己的 workflows。

### 10. AI 防变砖黑名单（覆盖 `android_shell` 与 `bash`）

针对 Root 环境下模型直接持有 root 的风险，对 AI 调用的 **`android_shell` 和 `bash` 两个工具**统一执行底层拦截（`android_shell` 走原生 `BrickGuard.kt`，`bash` 通过补丁在引擎侧判定并经 PhoneBridge 调 App 弹同一张卡）；**App 内手动打开的 Root 终端不受限制**。规则**始终生效、无独立开关**，即使开启「始终免确认」也会硬拦或强制弹卡。bash 端在 App 无法弹窗、桥接不可用、用户未批准或超时（60 秒）时一律按拒绝处理（fail-closed，exit 126，不执行命令）。

**一律硬拒（不弹确认卡，直接返回 `brickGuardBlocked` / exit 126）**

| 规则 | 拦截内容 |
|---|---|
| G1 分区写入与擦除 | 向非 W1 块设备分区（`xbl`/`persist`/`super` 等）`dd`/`tee`/`cp`/重定向写入；对目标执行格式化/擦除命令（`mkfs` 或 `mkfs.<后缀>`，以及 `mke2fs`/`wipefs`/`shred`/`blkdiscard`/`flash_erase`/`nandwrite`）、分区表工具（`sgdisk`/`fdisk`/`sfdisk`/`gdisk`/`parted`）或 `partx` 删除分区（`-d`/`--delete`）；同样识别 `env dd` 等包装前缀，目标节点不存在直接报目标不存在 |
| G2 锁定 BL 保护 | 未解锁 Bootloader（或无法确认已解锁、内核参数来源冲突）时，禁止 AI 向任何块设备分区写入镜像 |
| G3 关键文件与目录 | 写/删 `packages.xml`/`packages.list`、`locksettings.db`、`/metadata`、`/data/property`、`/data/misc`、锁屏 `spblob` 库、Root 管理核心目录、`/system/bin/init`、`linker64` 及校准分区目录；删除其上级目录（如 `rm -rf /data/system`）绕过同样拦截；只读读取放行 |
| G4 核心挂载点 | 对 `/`、`/system`、`/vendor`、`/product` 等核心挂载点执行 `umount`、覆盖挂载或 `mount -o remount,rw` |
| G5 模块目录保护 | 一次性清空整个 `/data/adb/modules`（**单个模块目录内的正常增删、改配置不受影响**） |
| 内置硬拦测试目录 | `/data/adb/modules/硬拦测试` 下的任何写入、创建或删除（含通配符绕过）；只读操作放行 |

**强制弹风险确认卡（只能「允许一次」或「取消」，没有「本轮允许」）**

- 卡片标题固定为「DSH Go · 风险修改确认」，首行用中文标明**操作类型**（新建文件或更新文件时间 / 写入文件内容 / 删除文件或目录 / 移动或重命名文件 / 修改权限或属主 / 刷写分区镜像等），随后列出目标路径与完整命令。
- **W1 七个可刷分区**（`boot`、`init_boot`、`vendor_boot`、`dtbo`、`vbmeta`、`vbmeta_system`、`recovery`，含 `_a`/`_b` 槽位）的镜像写入（`dd of=`、`tee`、`cp`、重定向）：仅在确认 BL 已解锁且目标块设备节点真实存在时弹卡。BL 锁定硬拒，节点不存在直接报目标不存在；`dd if=...` 只读备份分区一律放行不弹卡。
- **内置确认测试目录**：`/data/adb/modules/W1测试` 下的写入、创建、删除等修改一律弹同一张风险确认卡；点「允许一次」后真正执行且不会连弹第二张普通确认卡，点「取消」则不执行。

**路径与命令解析规则**

- 支持 `$VAR`、`${VAR}` 变量路径展开与 `su -c` / `sh -c` 嵌套解包；写目标含 `$()`/反引号等无法静态解析的表达式时按拒绝处理，不猜测路径放行。兼容 bash 工具传入的 `/proc/1/root` 前缀路径。
- 仅在写入目标命中 W1 七个分区时才读取内核参数（`/proc/bootconfig` 与 `/proc/cmdline` 分别解析，互相冲突时按锁定处理）判定 BL 状态并缓存；普通文件操作与非 W1 目标不触发 BL 探测。
- 同一规则由 Kotlin（`BrickGuard.kt`）与 bash 补丁共用一份测试向量（`brick-guard-cases.json`）校验，保证两端判定一致。
- **边界**：这是针对命令行与文件目标的静态防线，**不会读取外部 shell 脚本文件（如 `sh /tmp/x.sh`）的内容，也不展开 `python -c` 等解释器内嵌代码**，更不能防御已解锁 BL 下用户本人在 Root 终端的手动输入；仍需配合确认习惯与系统安全机制使用。

## 能做什么

- **本机运行**：App 内安装 Ubuntu、Node.js 与 DSH，无需另装 Termux
- **远程连接**：SSH / DSH Remote 接电脑或服务器
- **多 Agent 后端**（v2.0.0）：按主机切换 **DSH / Claude Code / Codex / ACP 智能体**（Antigravity、Gemini、OpenCode、Qwen、Goose、Pi、自定义 ACP）；也能从 App 经 SSH 一键部署独立 Agent 主机（无需在电脑装 DSH）
- **蜂巢协作**（v2.1.0）：Agent 之间互问互答（peers/send/wait/read）、共享房间与任务清单、多设备互通；App 内「蜂巢」可视化与回放
- **多语言**（v2.1.0）：界面支持简体中文 / English / 日本語 / Русский / Español / 한국어
- **聊天与工具**：模型切换、图片、语音、工具审批与提问、时间线、流式交互卡片
- **插件与连接器**：插件市场、自定义 MCP 服务器、飞书/钉钉/Notion 等官方连接器
- **通知与灵动岛**：Android 实时更新、小米焦点通知、会话完成/失败提醒
- **手机操控**：读屏、点按、输入；Android Shell 支持 Shizuku / ADB / Root 三种后端（上游自带，本 fork 放宽参数并提供免插件解锁开关）
- **外观与娱乐**：主题、图标、桌宠、伙伴小屋、酒馆、创意工坊

细节与限制见[原项目文档](https://github.com/ccch1mneyyy/dsh-go)。

## 安装

**本仓库只出 Android arm64 包**（x86_64 设备请用[原版](https://github.com/ccch1mneyyy/dsh-go/releases)）。

1. 在 Release 页取正式包 `dsh-go-<version>-arm64.apk`（默认发布只提供正式包；`*-chroot.apk` 或 `*.test` 等测试包不属于默认提供产物，需自行手动跑对应 workflow 构建）
2. **按签名覆盖**：签名相同的旧包可直接覆盖安装、保留数据；不同签名的包（例如官方原版与本 fork 自签包之间）无法直接覆盖，需先卸载再装（卸载会丢数据，务必先备份）
3. **装之前先备份**，本包的行为与原版不同，出问题不可逆

### Android 支持

- **系统**：Android 8.0（API 26）及以上，**仅 arm64**（本仓库不出 32 位 ARM、不出 x86_64；模拟器/平板请用[原版](https://github.com/ccch1mneyyy/dsh-go/releases)）。
- **本机环境**：内置完整 Ubuntu 环境，建议预留约 1 GB 存储；只连电脑上的 DSH 或只用酒馆时无需安装本机环境。
- **手机操控**：无障碍 + Shizuku/ADB（Android 14+ 支持不打扰模式）；Android Shell 支持 Shizuku / ADB / Root 后端（上游自带；本 fork 另有免插件解锁开关与确认逻辑调整）。
- **其他**：App 外悬浮桌宠、应用内 APK 自更新。
- **签名冲突**：装过签名不同的早期测试包或自编译 debug 包时无法覆盖官方版；先导出对话再卸载重装（卸载会清空本机对话与环境）。

### 连接主机

- **SSH**：目标主机开启 SSH 并安装 `@deepseek-ai/dsh`，支持 App 托管启动或直连已有实例。
- **DSH Remote**：无需端口转发，端到端加密，支持账号登录或扫码配对电脑。

### 后台保活

- **Android**：按「设置 › 后台运行」指引关闭电池优化、保留常驻通知并在最近任务中锁定 App（支持小米/vivo/OPPO/华为/荣耀直达跳转）；更强保活可按需开启可选静音音频或后台定位保护（不存不发坐标）。远程连接由独立服务维持。

## 构建与发布

push 到 `main` **不会**自动构建：`ci.yml` 只在 PR 或手动运行，PR Gate 在 fork 里被 GitHub 默认停用。本 fork 只出 Android 包。

本 fork 正式/测试出包有两个独立工作流：

**1. Release APK（`.github/workflows/release-apk.yml`）**

| 输入 | 默认 | 说明 |
|---|---|---|
| `version` | 必填 | 不带 `v`，决定 `versionName` 与文件名 |
| `upload_release` | `false` | 把产物上传到对应 GitHub Release（并生成 `update.json` 清单） |
| `include_debug` | `false` | 额外产出 debug 包 |
| `side` | `false` | 默认 `false` 只出正式包；手动设为 `true` 才会额外产包名为 `*.test` 的测试包（side 包不生成 `update.json`） |
| `build_number` | 空 | 可选，固定 `versionCode` 用 |

**2. Chroot 测试包（`.github/workflows/build-chroot.yml`）**

只输入 `version`（必填）与 `build_number`（可选），产物为包名 `...dsh_app.chroot` 的 `dsh-go-<version>-arm64-chroot.apk`，作为 workflow artifact 下载，不创建 Release。

签名从仓库 secrets 读，`ANDROID_*` 与 `RELEASE_*` 两套命名都认：

| Secret | 内容 |
|---|---|
| `ANDROID_KEYSTORE_BASE64` | keystore 的 base64 |
| `ANDROID_KEYSTORE_PASSWORD` | store 口令 |
| `ANDROID_KEY_ALIAS` | key 别名 |
| `ANDROID_KEY_PASSWORD` | key 口令 |
| `ANDROID_DEBUG_KEYSTORE_BASE64` | debug 包用的 keystore（同一个即可） |

缺 `ANDROID_KEYSTORE_BASE64` 时构建不会失败，但会退化成 runner 现场生成的 debug key——这样出的包**装不上**已有安装，别拿它发版。

runtime 产物按内容哈希缓存：`runtime/**` 与随 rootfs 打包的几个 app 资源没变就直接复用，只有它们变了才重新组装——下载物另有缓存，组装本身约 2–5 分钟。首次运行的时间主要花在 Flutter SDK 与 Gradle 冷启动上。

## 同步上游

Actions → **Sync upstream** → Run workflow。规则是普通 `git merge`：

- fork 独有的新增文件在普通合并中不会自动消失，但**人工解决冲突或整树对齐上游时仍可能改动或丢失 fork 文件**，所以合并后必须跑守卫脚本核对；
- 双方改同一文件的不同位置通常自动合并，但 merge 冲突解决也可能误选上游一侧；
- 因此合并后**必须跑 `scripts/check-fork-symbols.sh` 守卫**。

| 输入 | 说明 |
|---|---|
| `upstream_repo` | 默认 `ccch1mneyyy/dsh-Go` |
| `strategy` | `safe`（默认）冲突即停，`main` 不动；`prefer-fork` 冲突块取 fork 一侧，自动完成 |
| `dry_run` | 只探测并展示会合入什么，不提交不推送 |

合并后都会跑 `scripts/check-fork-symbols.sh`：守卫的关键文件或符号（chroot 启动与回退、`rootMode` 与启动包装器、`RootfsSelfHeal`、Root 门禁开关、插件翻译、低帧率动效等）任一缺失即失败。`prefer-fork` 与 `strategy` 的具体合并行为以 `.github/workflows/sync-upstream.yml` 定义为准。

`modify/delete` 和 `rename/rename` 冲突 `-X ours` 也解不了，会停下来留给人。

建议第一次用 `safe` + `dry_run`，先看现在撞哪些文件。

---

# ⚠️ Root / shell 工具免责声明

## 一、你会承担的风险

### 1. 设备变砖
root 权限下一条命令就能让手机无法开机，例如但不限于：

- 写错块设备（`dd` 目标指到 `boot`、`recovery`、`vbmeta`、分区表）
- 误删 `/system`、`/vendor`、`/data` 下的关键文件
- 修改 `build.prop`、`init.rc`、SELinux 策略
- `mount -o rw,remount /system` 后未恢复只读

砖了之后可能需要电脑线刷、甚至送修。**数据可能永久丢失。** 本 fork 的 AI 防变砖黑名单能挡下一部分常见直写命令，但不能保证覆盖所有变体或脚本内部命令。

### 2. 数据丢失
`rm -rf`、格式化、`pm clear`、覆盖写入，都可能在你没看清内容时执行完。**没有回收站，没有撤销。**

### 3. 隐私暴露
root 能读：

- 全部 App 私有目录（聊天记录、照片缓存、登录态、数据库）
- 剪贴板、通知、账号令牌
- 银行、支付类 App 的本地数据

**这不是"可能"，是"本来就能"。** AI 防变砖黑名单主要拦写盘与分区破坏，**对读取隐私数据不做限制**；在 root 引擎模式下，引擎进程本身甚至直接拥有 uid 0 的读取能力。

### 4. 模型幻觉导致的破坏
生成命令的是大语言模型，它会：

- 自信地给出错误命令
- 在路径、变量、引号上出错
- 误解你的意图
- **没有"这步很危险，我停下"的稳定能力**

**不要把它当成可靠的操作员。** 它每一次"成功"都不保证下一次不出错。

### 5. 账号与平台风险
用一个能 root 的自动化工具去操作社交、电商、游戏等 App，可能触发：

- 平台风控、账号封禁
- 违反用户协议
- 支付纠纷（自动化下单、误购）

**这些后果由账号持有人承担。**

### 6. 保修与合规
- 解锁 BL、root 可能导致**保修失效**
- 部分行业/单位对设备合规有要求，root 后可能不合规
- 使用本工具从事的任何行为，需符合所在地法律法规

---

## 二、免责条款

1. **按"现状"提供，无任何担保。** 不担保可用性、稳定性、安全性、适用于特定目的。
2. **使用即自担风险。** 因使用本仓库代码或构建产物导致的设备损坏、数据丢失、信息泄露、账号封禁、财产损失、人身损害或任何间接损失，作者不承担任何责任。
3. **不对模型行为负责。** `android_shell` 与 `bash` 执行的是模型生成的命令，作者无法控制、无法审计、无法召回。
4. **与原项目的关系。** 本仓库是个人 fork，非原项目发布。上游是 AGPL-3.0 开源项目，按许可证允许任何人修改与再分发；**但这不代表上游作者对本仓库背书、支持或推荐**，本仓库的问题也不由上游负责。
5. **不提供任何技术支持与数据恢复协助。** 出问题请自行解决或寻求专业维修。
6. **随时可能变更或删除。** 本仓库与本文档可在不通知的情况下修改、停止维护或删除。
7. **不得用于非法用途。** 禁止用于未授权访问他人设备、窃取数据、绕过安全机制、实施诈骗等违法行为。

---

## 三、如果你仍然要用，请至少做到

- **不要在主力机上装。** 用备用机、测试机。
- **先备份。** 至少把照片、聊天记录、通讯录导出到别处。
- **不要给支付、银行类 App 配 root。** 它们在 root 环境下风险最高。
- **看不懂的命令不要批准。** 哪怕模型说"这只是只读的"。
- **明确要求"先说明再执行"**，并且真的去读它说的每一步。
- **保留一次可回滚的完整备份**（包括 boot 分区）。
- **用完就收。** 不需要的时候把 root 权限收回去、关掉 root 引擎模式或免确认开关，或者直接卸载。

---

## 四、一句话总结

**这不是一个"更聪明的助手"，这是一个"能单手拆你家房子"的工具。**

它能不能帮到你，取决于你愿不愿意承担它随时可能拆错墙的代价。

如果你只想要一个安稳的手机，**请不要装它。**

---

## 许可证与致谢

- 代码来自 [ccch1mneyyy/dsh-Go](https://github.com/ccch1mneyyy/dsh-Go)，版权归原作者
- 许可证见 [LICENSE](LICENSE)，本 fork 遵循同一许可证
- 本仓库当前维护的 Fork 改动包括：chroot 启动与真 root 引擎模式、启动方式回退链与 rootfs 自愈、Root 免宿主插件解锁开关、Android Shell 上限放宽与确认调整、AI 防变砖黑名单（`android_shell` 与 `bash`）、低帧率动效、插件描述自动翻译、手动自测用的 chroot 测试包构建通道，以及构建/同步/守卫 CI
- **源自 / 参考自 [ghjicb/dsh-Go](https://github.com/ghjicb/dsh-Go) 的内容**（感谢其开源贡献）：
  - **插件描述自动翻译**（`plugin_translate.dart`）：直接移植自该仓库，后改为只读手机本地 providers 与 vault keys。
  - **上游同步与 fork 守卫机制**：`sync-upstream.yml`（上游同步）与 `scripts/check-fork-symbols.sh`（fork 符号守卫）的组合设计源自其同名机制；本仓库已把同步流程改写为手动合并与 `safe`/`prefer-fork` 策略，并换成本仓库自己的守卫符号列表。
  - **早期三档终端权限**：曾移植其「三档权限（`ShellGuard`）」，后由本仓库主动放弃并移除（详见上文第 8 节）。
  - **文末风险免责声明文案**：下文「Root / shell 工具免责声明」章节（风险分类、免责条款与注意事项框架）沿用其 README 的文案结构，仅将涉及的工具名替换为 `android_shell` 并略去结尾段。
- **借鉴了下游作者 [ouy09103-wq](https://github.com/ouy09103-wq/dsh-Go) 的实现**：
  - `BoundedShell` 的思路——命令输出**写临时文件**而不是走管道（管道 64 KiB 缓冲会阻塞子进程，`logcat -d`、`dumpsys`、`find /` 这类大输出会卡死），超时后按 `/proc` 的父子关系**先杀子、再杀父**。
  - 感谢他在 AGPL 下公开这些改动，供后来者参考。
- **非原项目发布；上游未背书、未支持本文档所述改动**
