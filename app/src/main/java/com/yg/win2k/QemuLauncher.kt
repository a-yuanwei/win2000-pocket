package com.yg.win2k

import android.content.Context
import android.os.Process as AProcess
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.util.Date
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * QEMU 进程管理：启动 / 停止 / 存活检测。
 *
 * 启动命令（真机已验证）：
 *   /system/bin/sh -c "exec taskset 0f <vm>/q/lib/ld-linux-aarch64.so.1 --library-path <vm>/q/lib \
 *       <vm>/q/qemu-system-i386 -L <vm>/q/share -machine pc,hpet=off -smp 4 -m 512 \
 *       -accel tcg,thread=multi,tb-size=256 -cpu core2duo -device cirrus-vga -vnc 127.0.0.1:5 \
 *       -device rtl8139,netdev=n0 -netdev user,id=n0,net=10.0.2.0/24,host=10.0.2.2,dns=10.0.2.3 \
 *       -drive file=<vm>/disk.qcow2,format=qcow2,if=ide,index=0,media=disk,cache=writeback \
 *       -usb -device usb-tablet -k en-us"
 *
 * 要点：
 *  - QEMU 的 ELF 解释器是 /lib/ld-linux-aarch64.so.1（Android 上不存在），不能直接 exec 二进制，
 *    必须由系统 /system/bin/sh 通过我们释放出来的 loader 显式加载。
 *  - taskset 的 Android toybox 语法是 `taskset <mask> <cmd>`（没有 -c）；0f = CPU0..3。
 *  - qemu-system-i386 内的模块搜索路径已被补丁成相对 "mod"，所以进程 cwd 必须是 <vm>/q
 *    （mod/accel-tcg-x86_64.so 就在它下面），同时 -L 给绝对路径 <vm>/q/share。
 *  - 环境变量 LD_LIBRARY_PATH=<vm>/q/lib；loader 的 --library-path 也指向同一目录。
 *  - stdout/stderr 追加进 <vm>/qemu.log；日志里的 CPUID 警告属正常。
 *  - VNC 监听 127.0.0.1:5905（display :5，避开 5900/5901）。
 *
 * 全部是普通线程 + Handler，没有协程。
 */
object QemuLauncher {
    private const val TAG = "QemuLauncher"

    /** VNC display 号：5 → TCP 5905 */
    const val VNC_DISPLAY = 5

    /** VNC TCP 端口（= 5900 + VNC_DISPLAY） */
    const val VNC_PORT = 5900 + VNC_DISPLAY

    /** 停止时 SIGTERM 后等待进程退出的时间（让 Win2000 正常关机） */
    private const val STOP_WAIT_MS = 3000L

    /** 强制 SIGKILL 后再等的时间 */
    private const val KILL_WAIT_MS = 1000L

    private val lock = Any()

    /**
     * F3：全局启动幂等标志。BootService sticky 重建、Activity startFlow
     * 三方都判 !isRunning() 后可能同时进 start()；若不做原子决策，后到者执行 killStrayOwnQemu()
     * 会把先到者刚起的 QEMU 当残留杀掉。用 CAS 保证同一时刻只有一个进入启动临界区，
     * 其他方立即返回 false（调用方据此跳过，不重试、不 kill）。
     */
    private val starting = AtomicBoolean(false)

    /** 是否有线程正在启动 QEMU（供调用方做"已在启动则跳过"判断）。 */
    @JvmStatic
    fun isStarting(): Boolean = starting.get()

    @Volatile
    private var process: Process? = null

    @Volatile
    private var pid: Int = -1

    @Volatile
    private var startedAtMs: Long = 0L

    /** 最近一次启动失败的原因；成功启动后清空。 */
    @Volatile
    var lastError: String? = null
        private set

    /**
     * v1.28 / N5：可区分的启动失败原因。
     * - 真正启动失败（缺文件 / pb.start 抛异常）→ 设具体原因；
     * - CAS 跳过（另一路正在启动）或"已在运行"跳过 → 置 null。
     * 调用方据此区分"真失败"与"他人正在启动"，避免误报"虚拟机启动失败"死界面。
     */
    @Volatile
    var lastStartError: String? = null
        private set

    /** 上一次 QEMU 退出码（由等待线程写入）；正常 SIGTERM 退出一般为 0 或 143。 */
    @Volatile
    var lastExitCode: Int = Int.MIN_VALUE
        private set

    /** 当前 QEMU 进程 pid；未运行时为 -1。 */
    @JvmStatic
    fun getPid(): Int = if (isRunning()) pid else -1

    /** 启动时刻（System.currentTimeMillis，毫秒）；未启动为 0。 */
    @JvmStatic
    fun getStartedAtMs(): Long = startedAtMs

    /** 是否在运行（Process.isAlive）。 */
    @JvmStatic
    fun isRunning(): Boolean {
        val p = process ?: return false
        return try {
            p.isAlive
        } catch (_: Throwable) {
            false
        }
    }

    /** 当前 QEMU Process 对象（供调试/取流），未运行时 null。 */
    @JvmStatic
    fun getProcess(): Process? = process

    // ------------------------------------------------------------ 命令拼装

    /**
     * v1.29 / 1c：读取各逻辑核的 cpufreq/cpuinfo_max_freq（kHz），按 cpu 编号升序。
     * 任何解析异常 / 空结果返回空列表，由调用方走保守回退。
     */
    private fun readCoreFreqs(): List<Long> = try {
        val dirs = java.io.File("/sys/devices/system/cpu")
            .listFiles { f -> f.name.matches(Regex("cpu\\d+")) }
            ?.sortedBy { it.name.removePrefix("cpu").toIntOrNull() ?: Int.MAX_VALUE }
        if (dirs.isNullOrEmpty()) emptyList() else dirs.map { f ->
            java.io.File(f, "cpufreq/cpuinfo_max_freq").readText().trim().toLongOrNull() ?: 0L
        }
    } catch (_: Throwable) {
        emptyList()
    }

    /**
     * v1.29 / 1c：动态大核绑核掩码（PERFORMANCE 档）。
     * 三态逻辑（按"次高不同频率"是否接近最高频判同簇）：
     *  - 取 max=最高频，second=严格小于 max 的最大频率（次高不同档）；
     *  - 若 second/max > 0.85（同簇 / 全同频，如全 A55）→ 绑 ≥max*0.85 的核心（≈全绑）；
     *  - 否则（大小核差异明显）→ 同样绑 ≥max*0.85 的核心（只绑最高频那一档：K90 2 大核 / 天玑8100 4 大核）。
     *  两态用同一 0.85 容差，second 判定用于标识"同簇"语义；绑定集合天然满足三用例。
     * 异常 / 空结果一律 "0f"。
     */
    @JvmStatic
    fun bigCoreMask(): String = try {
        val freqs = readCoreFreqs()
        val max = freqs.maxOrNull() ?: 0L
        if (freqs.isEmpty() || max <= 0L) "0f" else {
            val second = freqs.filter { it < max }.maxOrNull() ?: max
            val sameCluster = second.toDouble() / max.toDouble() > 0.85
            val threshold = max * 85 / 100 // 0.85 容差：只纳入最高频那一档
            var mask = 0
            freqs.forEachIndexed { idx, hz ->
                if (hz >= threshold && idx < 32) mask = mask or (1 shl idx)
            }
            if (mask == 0) "0f" else {
                Log.i(TAG, "bigCoreMask: max=$max second=$second sameCluster=$sameCluster mask=${Integer.toHexString(mask)}")
                Integer.toHexString(mask)
            }
        }
    } catch (_: Throwable) {
        "0f"
    }

    /**
     * v1.29 / 1b：COMPAT 小核绑核掩码。取最低频 min，绑 ≤min*1.2 的核心（最低频那一档小核），
     * 意图：让 QEMU 落小核，大核留给宿主 UI / 渲染。异常 / 空结果退回 "03"（前 2 核）。
     */
    @JvmStatic
    fun compatSmallCoreMask(): String = try {
        val freqs = readCoreFreqs()
        val min = freqs.filter { it > 0L }.minOrNull() ?: 0L
        if (freqs.isEmpty() || min <= 0L) "03" else {
            val threshold = min * 120 / 100 // min*1.2
            var mask = 0
            freqs.forEachIndexed { idx, hz ->
                if (hz > 0L && hz <= threshold && idx < 32) mask = mask or (1 shl idx)
            }
            if (mask == 0) "03" else {
                Log.i(TAG, "compatSmallCoreMask: min=$min mask=${Integer.toHexString(mask)}")
                Integer.toHexString(mask)
            }
        }
    } catch (_: Throwable) {
        "03"
    }

    /** v1.28 / D3：COMPAT 固定回退掩码（异常时 compatSmallCoreMask 用），前 2 核。 */
    private const val COMPAT_MASK = "03"

    /** 用当前路径配置拼出 /system/bin/sh -c 的完整命令（纯函数，方便测试/日志）。 */
    @JvmStatic
    fun buildShellCommand(cfg: VmConfig): String = buildShellCommand(cfg, Profile.COMPAT)

    /**
     * v1.28 / D3 双方案：仅 smp / memory / tb-size / 绑核掩码四项随 profile 变化；
     * 资产、磁盘、网络、显示、CPU 型号等参数保持与 v1.27 完全一致。
     */
    @JvmStatic
    fun buildShellCommand(cfg: VmConfig, profile: Profile): String {
        // Termux bionic 版 QEMU 11.1.4：Android linker64 直接加载，无需 glibc loader
        val qemu = sq(cfg.qemuBin)
        val share = sq(cfg.shareDir)
        val disk = sq(cfg.diskImage)
        // v1.29 / 1a：COMPAT 重配为 smp2 / m384 / tb128 / 单线程 TCG；PERFORMANCE 仅 smp 4→2，其余参数不变。
        val (mask, smp, mem, tb, accel) = when (profile) {
            // v1.29：PERFORMANCE smp 4→2——实测 4 vCPU 中 3 个近零 tick，2 vCPU 减线程争抢；
            // Win2000 NT 内核动态识别核数，无 HAL 重装风险。tb-size/memory/thread=multi/大核绑核均不变。
            Profile.PERFORMANCE -> arrayOf(bigCoreMask(), "2", "512", "512", "tcg,thread=multi")
            Profile.COMPAT -> arrayOf(compatSmallCoreMask(), "2", "384", "128", "tcg")
        }
        return "exec taskset $mask $qemu " +
            "-L $share " +
            "-machine pc,hpet=off -smp $smp -m $mem " +
            "-accel $accel,tb-size=$tb -cpu core2duo " +
            "-device cirrus-vga -vnc ${cfg.vncHost}:${cfg.vncDisplay} " +
            "-device rtl8139,netdev=n0 " +
            "-netdev user,id=n0,net=10.0.2.0/24,host=10.0.2.2,dns=10.0.2.3 " +
            "-drive file=$disk,format=qcow2,if=ide,index=0,media=disk,cache=writeback " +
            "-usb -device usb-tablet -k en-us"
    }

    /**
     * 启动 QEMU。成功返回 true 并记录 pid；失败返回 false，原因写入 [lastError]。
     *
     * 会先停掉本应用之前留下的 QEMU（自己跟踪的进程 + /proc 里残留的 qemu-system-i386），
     * 再启动新进程。同步阻塞一小会儿（拉进程、清旧进程），不要在 UI 线程直接调用。
     */
    @JvmStatic
    fun start(context: Context): Boolean {
        // F3：三方并发只有一方拿到启动权；其余立即返回，绝不进临界区执行 killStray。
        if (!starting.compareAndSet(false, true)) {
            // v1.28 / N5：CAS 未拿到启动权＝他人正在启动，非真失败
            lastStartError = null
            Log.i(TAG, "QEMU start skipped: another start in progress (F3 idempotency)")
            return false
        }
        try {
            return synchronized(lock) {
                lastError = null
                lastStartError = null
                // 拿到启动权后再确认一次：可能前一个持有者刚起完，这里就不必再起。
                if (isRunning()) {
                    Log.i(TAG, "QEMU start skipped: already running")
                    lastStartError = null
                    return@synchronized true
                }
                val app = context.applicationContext
                val cfg = AssetsInstaller.loadConfig(app)

                // 先清理旧进程：跟踪中的优雅停，残留的强杀。持有 starting 锁，
                // 其他方的 start 不会并发进来，杀不到"刚起的"进程。
                if (pid > 0) stopInternal()
                killStrayOwnQemu()

                // 必要文件检查
                val missing = listOf(cfg.qemuBin, cfg.shareDir, cfg.diskImage)
                    .firstOrNull { !File(it).exists() }
                if (missing != null) {
                    lastError = "缺少运行文件: $missing（请确认 AssetsInstaller.install 已完成）"
                    lastStartError = lastError  // v1.28 / N5：真失败
                    Log.e(TAG, lastError!!)
                    return@synchronized false
                }

                val log = File(cfg.qemuLog)
                log.parentFile?.let { if (!it.isDirectory) it.mkdirs() }
                try {
                    log.appendText("\n===== QEMU start ${Date()} =====\n")
                } catch (_: Throwable) {
                }

                // v1.28 / D3：读取用户选择的启动方案（未选则探测默认），只影响 smp/绑核/tb/内存
                val profile = ProfileStore.get(app) ?: Profile.detectDefaults(app)
                val cmd = buildShellCommand(cfg, profile)
                Log.i(TAG, "profile=$profile cmd=$cmd")
                val pb = ProcessBuilder("/system/bin/sh", "-c", cmd)
                pb.directory(File(cfg.qDir))
                pb.environment()["LD_LIBRARY_PATH"] = cfg.libDir
                pb.redirectErrorStream(true)
                pb.redirectOutput(ProcessBuilder.Redirect.appendTo(log))
                // stdin 不重定向到管道，避免意外写；保持默认（继承，app 进程下为 /dev/null 风格）

                try {
                    val p = pb.start()
                    process = p
                    pid = nativePid(p)
                    startedAtMs = System.currentTimeMillis()
                    lastExitCode = Int.MIN_VALUE
                    lastStartError = null  // v1.28 / N5：启动成功，清空上次失败
                    // v1.28 / N1：WakeLock 绑定 QEMU 进程生死——start 成功后 acquire
                    try { KeepAlive.acquire(app) } catch (_: Throwable) {}
                    Log.i(TAG, "QEMU 已启动 pid=$pid vnc=${cfg.vncHost}:${cfg.vncPort}")
                    startWatcher(p, pid)
                    true
                } catch (t: Throwable) {
                    lastError = "启动 QEMU 失败: ${t.message ?: t.javaClass.simpleName}"
                    lastStartError = lastError  // v1.28 / N5：真失败
                    Log.e(TAG, lastError!!, t)
                    process = null
                    pid = -1
                    startedAtMs = 0L
                    false
                }
            }
        } finally {
            starting.set(false)
        }
    }

    /**
     * 优雅停止：destroy()（SIGTERM，让 Win2000 正常关机，QEMU 收到后退出），
     * 等 3 秒仍未退出则 destroyForcibly()（SIGKILL），再等 1 秒；
     * 最后扫一遍 /proc 清掉本应用残留的 qemu-system-i386。
     */
    @JvmStatic
    fun stop() {
        synchronized(lock) {
            stopInternal()
            killStrayOwnQemu()
        }
    }

    /** 立即强杀（不等优雅关机）。 */
    @JvmStatic
    fun kill() {
        synchronized(lock) {
            val p = process
            try {
                p?.destroyForcibly()
            } catch (_: Throwable) {
            }
            try {
                p?.waitFor(KILL_WAIT_MS, TimeUnit.MILLISECONDS)
            } catch (_: Throwable) {
            }
            process = null
            pid = -1
            startedAtMs = 0L
            // v1.28 / N1：kill 不经 stopInternal，单独补齐 WakeLock 释放（release 幂等）
            try { KeepAlive.release() } catch (_: Throwable) {}
            killStrayOwnQemu()
        }
    }

    // ------------------------------------------------------------ 内部实现

    private fun stopInternal() {
        val p = process
        if (p != null) {
            try {
                if (p.isAlive) {
                    p.destroy()
                    if (!p.waitFor(STOP_WAIT_MS, TimeUnit.MILLISECONDS)) {
                        p.destroyForcibly()
                        try {
                            p.waitFor(KILL_WAIT_MS, TimeUnit.MILLISECONDS)
                        } catch (_: InterruptedException) {
                        }
                    }
                }
            } catch (e: InterruptedException) {
                try {
                    p.destroyForcibly()
                } catch (_: Throwable) {
                }
                Thread.currentThread().interrupt()
            } catch (t: Throwable) {
                Log.w(TAG, "停止 QEMU 进程异常: ${t.message}")
            }
        }
        process = null
        pid = -1
        startedAtMs = 0L
        // v1.28 / N1：主动停机（stop/start 清理旧进程）也走这里，释放绑定进程的 WakeLock。
        // watcher 的自然退出分支因 process 已被置 null 不会 release，故在此补齐；release 幂等。
        try { KeepAlive.release() } catch (_: Throwable) {}
    }

    /** 等待线程：记录退出码并清理与本进程对应的状态。 */
    private fun startWatcher(p: Process, expectedPid: Int) {
        val t = Thread({
            var code = Int.MIN_VALUE
            try {
                code = p.waitFor()
            } catch (_: InterruptedException) {
            } catch (_: Throwable) {
            }
            lastExitCode = code
            synchronized(lock) {
                if (process === p) {
                    Log.i(TAG, "QEMU 已退出 pid=$expectedPid code=$code")
                    process = null
                    pid = -1
                    startedAtMs = 0L
                    // v1.28 / N1：WakeLock 绑定 QEMU 进程生死——确认退出即 release，
                    // 天然覆盖 Activity 关闭、服务重建等所有停机路径
                    try { KeepAlive.release() } catch (_: Throwable) {}
                }
            }
        }, "qemu-wait")
        t.isDaemon = true
        t.start()
    }

    /** 尝试从 Process 拿 pid：java.lang.Process.pid() 在 API 26+ 可用（minSdk 26，直接调用）。 */
    private fun nativePid(p: Process): Int = try {
        val m = p.javaClass.getMethod("pid")
        (m.invoke(p) as Long).toInt()
    } catch (_: Throwable) {
        try {
            val f = p.javaClass.getDeclaredField("pid")
            f.isAccessible = true
            f.getInt(p)
        } catch (_: Throwable) { -1 }
    }

    /**
     * 扫 /proc 找出本应用残留的 qemu-system-i386 进程。
     * 命令行匹配 "qemu-system-i386"：经 sh → taskset → loader 后同一 pid 的 cmdline 里仍保留该串。
     * 只杀当前 uid 能杀的进程（Android 内核会拒绝跨 uid 的 kill），并且跳过自己。
     */
    private fun killStrayOwnQemu() {
        val myPid = AProcess.myPid()
        val myUid = AProcess.myUid()
        val hits = ArrayList<Int>()
        try {
            val dirs = File("/proc").listFiles() ?: return
            for (f in dirs) {
                if (!f.isDirectory) continue
                val p = f.name.toIntOrNull() ?: continue
                if (p == myPid) continue
                val cmd = readCmdline(p) ?: continue
                if (!cmd.contains("qemu-system-i386")) continue
                if (!isSameUid(p, myUid)) continue
                hits.add(p)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "扫描 /proc 失败: ${t.message}")
            return
        }
        for (h in hits) {
            Log.i(TAG, "清理残留 QEMU 进程 pid=$h")
            try {
                AProcess.killProcess(h)
            } catch (_: Throwable) {
            }
        }
        if (hits.isNotEmpty()) {
            try {
                Thread.sleep(150)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun readCmdline(p: Int): String? {
        return try {
            FileInputStream("/proc/$p/cmdline").use { input ->
                val b = ByteArray(1024)
                val n = input.read(b)
                if (n <= 0) null else String(b, 0, n, Charsets.UTF_8).replace('\u0000', ' ')
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun isSameUid(p: Int, uid: Int): Boolean {
        return try {
            val status = File("/proc/$p/status").readText()
            for (line in status.lineSequence()) {
                if (line.startsWith("Uid:")) {
                    val parts = line.substringAfter("Uid:").trim().split(Regex("\\s+"))
                    return parts.firstOrNull()?.toIntOrNull() == uid
                }
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    /** shell 单引号转义。 */
    private fun sq(s: String): String = "'" + s.replace("'", "'\\''") + "'"
}
