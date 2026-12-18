# 掌上 Win2000 — Win2000VM / Windows 2000 in your pocket

<div align="center">

**一个 APK，装下完整的 Windows 2000。 / Windows 2000 in a single APK.**

无需联网 · 无需电脑 · 无需 Root · 开箱即用
No network · No PC · No root · Ready out of the box

`minSdk 26` · `targetSdk 28` · `arm64-v8a` · 内置 QEMU i386 + 中文 Win2000 镜像 / QEMU i386 + Chinese Win2000 image

[简体中文](#简体中文) | [English](#english)

</div>

---

<!-- ------------------------------ 简体中文 ------------------------------ -->

## 简体中文

Win2000VM 把一台精简配置的 Windows 2000（简体中文版）虚拟机完整打包进单个安卓应用：
首次启动自动释放运行库与磁盘镜像，之后即可在手机上直接启动 QEMU、通过内置 RFB 客户端
原生渲染 Windows 桌面，并用悬浮菜单、自绘键盘与系统输入法操作这台"口袋里的老电脑"。

- **单 APK 分发**：系统镜像、QEMU 运行库全部内置，安装后完全离线运行
- **原生性能**：ARM 上直接运行 i386 QEMU（MTTCG 多线程 TCG），RFB 帧缓冲直绘 `SurfaceView`
- **完整性校验**：镜像 SHA256 + 大小双校验，bionic zstd `--long=27` 解压，损坏即拒绝启动

### 系统要求

| 项目 | 最低要求 | 建议配置 |
|---|---|---|
| 系统版本 | Android 8.0（API 26） | Android 12+（API 31+） |
| CPU 架构 | arm64-v8a | 骁龙 8 系 / 天玑 8 系及以上 |
| 内存 | 4 GB（可用 ≥ 2 GB） | 8 GB+ |
| 存储 | 3 GB 可用空间 | 6 GB+ |
| 低内存设备 | — | 自动启用兼容方案，无需手动干预 |

### 双方案对比

应用内置两套启动方案，可在悬浮菜单「系统」中切换，**切换后立即自动重启虚拟机生效**；
系统探测到低内存设备（`isLowRamDevice`）会自动固定为兼容方案。

| 维度 | 性能方案（PERFORMANCE） | 兼容方案（COMPAT） |
|---|---|---|
| 适用场景 | 旗舰/次旗舰机型，追求速度 | 老设备 / 低内存手机，追求能跑 |
| vCPU / 内存 | `-smp 2 -m 512` | `-smp 2 -m 384` |
| TB 缓存 | `tb-size=512` | `tb-size=128` |
| TCG 线程 | MTTCG 多线程（`thread=multi`） | 单线程 TCG |
| 绑核策略 | 三态大核绑定（按同簇/频率自动识别，异常退全绑） | 小核绑定（异常退全绑） |
| RFB 传输 | 32bpp | 16bpp（带宽减半，host 端展开） |
| 实测参考 | 稳态 RSS ≈ 191 MB，启动更快 | 稳态 RSS ≈ 181 MB，CPU ≈ 18% |

> vCPU 固定为 2 是实测结论：3 vCPU 时第三个核心零 tick，徒增调度开销；两档对齐后
> 切换方案不会触发 guest 设备树重新枚举，重启更快更稳。

### 功能亮点

- **悬浮菜单**：ColorOS 风格分段面板（常用 / 控制 / 系统），可拖动、可收起、可持久化位置
- **三键盘入口，互斥不打架**：应用内自绘 QWERTY 键盘、系统输入法（悬浮态不挤压画面）、
  点 guest 输入框自动唤起系统输入法；开启其一自动收起其他
- **中文输入**：系统输入法直打中文（UTF-32 → X11 keysym 编码转发）
- **触控两种模式**：直接触摸 / 触控板（相对移动、轻点、长按右键、双指滚轮），灵敏度可调
- **画面适配**：自动 / 等比 / 铺满三模式，横竖屏自动检测，双指缩放平移
- **后台保活**：前台服务 + WakeLock（绑定 QEMU 进程生死）+ 电池白名单引导 +
  START_STICKY 补拉 + 国产 ROM 自启动引导（合并式首次引导卡片）
- **数据安全**：重置基线固定为出厂干净镜像；启动/停止/重置全程幂等锁，
  杜绝并发撕裂 qcow2；快照恢复先问用户再动磁盘
- **性能面板**：实时 CPU / FPS / 线程数采样展示于常驻通知

### 构建与运行

```bash
# 环境：Android Gradle Plugin 9.x（内置 Kotlin）、Gradle 9.x、JDK 17+、Android SDK 36+
git clone https://github.com/a-yuanwei/win2000-pocket.git
cd win2000-pocket
# 新建 local.properties 指向你的 SDK：
echo "sdk.dir=/path/to/android-sdk" > local.properties
./gradlew :app:assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

> 本仓库不含磁盘镜像与 QEMU 运行库（见下方"运行时资产"）。构建通过后，需自行准备
> `app/src/main/assets/disk.qcow2.zst`（Windows 2000 镜像压缩包）与
> `app/src/main/assets/q/`（bionic 版 QEMU i386 运行库），否则应用首次启动时
> 资产校验不通过。

### 运行时资产

| 资产 | 说明 | 获取方式 |
|---|---|---|
| `disk.qcow2.zst` | Windows 2000 简体中文磁盘镜像（zstd 压缩，约 376 MB） | 自备镜像后 `zstd -19 disk.qcow2 -o disk.qcow2.zst --long=27` 压缩 |
| `q/` | Termux bionic 版 QEMU i386 11.x 运行库（`lib/`、`share/`、`zt/`） | 从 Termux 打包 qemu-system-i386 及依赖闭包 |
| `q-runtime.tar.zst` | 上表 `q/` 目录的打包（约 21 MB） | 见 Release 附件，解压到 `app/src/main/assets/q/` |

<details>
<summary><b>为什么必须用 bionic 版 QEMU？</b></summary>

安卓应用进程域受 seccomp 限制，glibc 版 QEMU 在其中会触发 `SIGSYS 159` 直接被杀。
Termux 的 bionic 构建针对应用域可用；且可执行文件必须落在 `filesDir/vm`（应用私有目录），
`/sdcard` 与 `/sdcard/Android/data` 均为 noexec。解压必须用随包的 bionic zstd
（`--long=27`），系统 zstd 默认窗口大小不匹配会得到"解压成功但哈希不符"的假象。

</details>

### 使用注意

| 事项 | 说明 |
|---|---|
| 首次启动 | 释放约 1 GB 运行库与镜像，需等待 1–2 分钟，属正常现象 |
| 后台常驻 | 请允许电池优化白名单；小米/OPPO/vivo 等还需允许自启动，否则锁屏后可能被冻结 |
| 性能预期 | i386 全动态翻译无硬件加速，流畅度约为真机 Windows 的低配水平，适合轻量使用与怀旧 |
| 发热与耗电 | 长时间运行会持续占用 CPU，建议充电使用并留意机身温度 |
| Windows 授权 | Windows 2000 及其镜像的授权归微软所有，请自行确认合法持有授权；本项目仅提供运行框架 |
| 停止与重置 | 悬浮菜单「系统」中停止/重置；重置恢复为出厂干净镜像，用户数据不保留 |

<details>
<summary><b>首次进入系统的默认账号</b></summary>

停在"按 Ctrl-Alt-Del 开始"画面时：用户名 `Administrator`，密码为空，回车即可进入桌面。

</details>

<details>
<summary><b>架构一览</b></summary>

```
app/src/main/java/com/yg/win2k/
├── MainActivity.kt      UI 组装、启动流程、横竖屏三态、双方案切换与持久化
├── VncSurfaceView.kt    RFB 渲染、Fit/Fill 缩放、双指手势、触控板/直接触摸
├── RfbClient.kt         RFB 3.8 客户端（None/Raw/Cursor/DesktopSize、16bpp、断链重连）
├── FloatingDock.kt      悬浮分段菜单（可拖动/收起/持久化）
├── FloatingKeyboard.kt  应用内自绘 QWERTY 键盘（粘滞修饰键）
├── AutoShowListener.kt  guest 密码框自动唤起系统输入法（UDP 通知监听）
├── AssetsInstaller.kt   资产释放、SHA256 校验、bionic zstd 解压
├── QemuLauncher.kt      QEMU 进程管理（幂等启动、绑核、双方案命令行）
├── Profile.kt           性能/兼容双方案定义与低内存探测
├── VmOps.kt             VM 全局互斥锁（磁盘/进程操作防撕裂）
├── BootService.kt       前台保活服务 + 常驻通知 + sticky 补拉
├── BootReceiver.kt      开机/应用更新自恢复
├── KeepAlive.kt         WakeLock/WifiLock + 电池白名单
├── AutostartGuide.kt    国产 ROM 自启动引导
├── GuideDialog.kt       首次引导合并卡片（电池白名单 + 自启动）
├── ScreenFit.kt         适配纯计算
└── PerfCollector.kt     性能采样
```

</details>

## 许可证

本项目代码部分以 [MIT License](LICENSE) 发布。Windows 2000 操作系统镜像、QEMU 运行库等
运行时资产不在本仓库内，其版权归各自权利人所有。

---

<!-- ------------------------------ ENGLISH ------------------------------ -->

## English

Win2000VM packs a full Windows 2000 (Simplified Chinese edition) virtual machine into a single
Android app: on first launch it auto-extracts the runtime and disk image, then boots QEMU right
on your phone and renders the Windows desktop natively through a built-in RFB client — driven
by a floating dock, an on-screen keyboard and the system IME.

- **Single APK**: OS image + QEMU runtime built in, fully offline after install
- **Native speed**: i386 QEMU with MTTCG multi-threaded TCG on ARM; RFB framebuffer drawn
  directly onto a `SurfaceView`
- **Integrity checks**: image SHA256 + size verified, bionic zstd `--long=27` extraction,
  corrupted assets are rejected before boot

### System Requirements

| Item | Minimum | Recommended |
|---|---|---|
| OS | Android 8.0 (API 26) | Android 12+ (API 31+) |
| CPU | arm64-v8a | Snapdragon 8 / Dimensity 8 series or better |
| RAM | 4 GB (≥ 2 GB free) | 8 GB+ |
| Storage | 3 GB free | 6 GB+ |
| Low-RAM devices | — | Compatibility profile auto-selected |

### Two Launch Profiles

Two built-in profiles, switchable in the floating dock (System group). **Switching restarts the
VM instantly**; low-RAM devices (`isLowRamDevice`) are locked to Compatibility automatically.

| Dimension | Performance | Compatibility |
|---|---|---|
| Target | Flagship phones, speed | Older / low-RAM phones, runnability |
| vCPU / RAM | `-smp 2 -m 512` | `-smp 2 -m 384` |
| TB cache | `tb-size=512` | `tb-size=128` |
| TCG threads | MTTCG (`thread=multi`) | Single-threaded TCG |
| Core pinning | Dynamic big-core pinning (3-state cluster/frequency detection) | Little-core pinning |
| RFB transport | 32bpp | 16bpp (halved bandwidth, expanded on host) |
| Measured | RSS ≈ 191 MB, faster boot | RSS ≈ 181 MB, CPU ≈ 18% |

> vCPU is fixed at 2 by measurement: a 3rd vCPU showed zero ticks; aligning both profiles avoids
> guest device-tree re-enumeration when switching.

### Highlights

- **Floating dock**: ColorOS-style segmented panel (Frequent / Control / System), draggable,
  collapsible, position persisted
- **Three exclusive keyboard entries**: on-screen QWERTY, floating system IME (no layout
  squeeze), or auto-raise IME by tapping a guest input box — opening one closes the others
- **Chinese input**: system IME types Chinese directly (UTF-32 → X11 keysym forwarding)
- **Two touch modes**: direct touch / trackpad (relative motion, tap, long-press right click,
  two-finger scroll), adjustable sensitivity
- **Display fit**: auto / fit / fill, portrait–landscape auto detection, pinch zoom & pan
- **Keep-alive**: foreground service + WakeLock (bound to QEMU process lifetime) + battery
  whitelist guide + START_STICKY relaunch + Chinese-ROM autostart guide (merged first-run card)
- **Data safety**: reset always restores the factory-clean image; idempotent locks around
  start/stop/reset; snapshot restore asks before touching the disk
- **Perf panel**: live CPU / FPS / thread count in the persistent notification

### Build & Run

```bash
# Requirements: Android Gradle Plugin 9.x (built-in Kotlin), Gradle 9.x, JDK 17+, SDK 36+
git clone https://github.com/a-yuanwei/win2000-pocket.git
cd win2000-pocket
echo "sdk.dir=/path/to/android-sdk" > local.properties
./gradlew :app:assembleDebug
# Output: app/build/outputs/apk/debug/app-debug.apk
```

> The repo ships without the disk image and QEMU runtime (see "Runtime assets" below). After a
> successful build you must provide `app/src/main/assets/disk.qcow2.zst` and
> `app/src/main/assets/q/` yourself, or asset validation will fail on first launch.

### Runtime Assets

| Asset | Description | How to get |
|---|---|---|
| `disk.qcow2.zst` | Windows 2000 zh-CN disk image (zstd, ~376 MB) | Compress your own: `zstd -19 disk.qcow2 -o disk.qcow2.zst --long=27` |
| `q/` | Termux bionic QEMU i386 11.x runtime (`lib/`, `share/`, `zt/`) | Package qemu-system-i386 from Termux with its dependency closure |
| `q-runtime.tar.zst` | The `q/` directory packaged (~21 MB) | Grab from the Release attachments, extract into `app/src/main/assets/q/` |

<details>
<summary><b>Why must QEMU be the bionic build?</b></summary>

Android app processes run under seccomp; glibc builds get killed by `SIGSYS 159`. Termux's
bionic build works inside the app domain. Executables must live under `filesDir/vm` (app-private;
`/sdcard` is noexec) and extraction must use the bundled bionic zstd with `--long=27` — the
system zstd's default window yields a "decrypted fine but hash mismatch" trap.

</details>

### Usage Notes

| Topic | Note |
|---|---|
| First launch | Extracts ~1 GB of assets, wait 1–2 minutes — normal |
| Background life | Allow battery-optimization whitelist; Xiaomi/OPPO/vivo also need Autostart allowed, or the OS may freeze the VM when locked |
| Expectations | Full dynamic translation without hardware accel — think "low-spec PC"; great for retro apps, light use |
| Heat & battery | Sustained CPU load; charge while using and watch temperatures |
| Windows license | Windows 2000 and its image are Microsoft's property; ensure you hold a valid license. This project only ships a runtime framework |
| Stop & reset | Floating dock → System; reset restores the factory image, user data is wiped |

<details>
<summary><b>Default account</b></summary>

At the "Press Ctrl-Alt-Del to begin" screen: user `Administrator`, empty password, just press Enter.

</details>

<details>
<summary><b>Architecture</b></summary>

```
app/src/main/java/com/yg/win2k/
├── MainActivity.kt      UI assembly, boot flow, orientation 3-state, dual profiles
├── VncSurfaceView.kt    RFB rendering, Fit/Fill scaling, pinch gestures, touch modes
├── RfbClient.kt         RFB 3.8 client (None/Raw/Cursor/DesktopSize, 16bpp, auto-reconnect)
├── FloatingDock.kt      Floating segmented dock (drag/collapse/persist)
├── FloatingKeyboard.kt  On-screen QWERTY keyboard (sticky modifiers)
├── AutoShowListener.kt  Auto-raise system IME on guest password boxes (UDP notify)
├── AssetsInstaller.kt   Asset extraction, SHA256 verify, bionic zstd
├── QemuLauncher.kt      QEMU process mgmt (idempotent start, pinning, profile cmdline)
├── Profile.kt           Performance/Compatibility definitions + low-RAM probe
├── VmOps.kt             Global VM mutex (disk/process tear protection)
├── BootService.kt       Foreground keep-alive + notification + sticky relaunch
├── BootReceiver.kt      Boot / package-replaced restore
├── KeepAlive.kt         WakeLock/WifiLock + battery whitelist
├── AutostartGuide.kt    Chinese-ROM autostart guide
├── GuideDialog.kt       Merged first-run guide card (battery + autostart)
├── ScreenFit.kt         Fit math
└── PerfCollector.kt     Perf sampling
```

</details>

## License

Code released under the [MIT License](LICENSE). The Windows 2000 OS image and QEMU runtime are
not part of this repository; their rights belong to their respective owners.

---

<div align="center">

*从 5.25 英寸软盘的时代，到你的口袋里。 / From the 5.25-inch floppy era, to your pocket.*

</div>
