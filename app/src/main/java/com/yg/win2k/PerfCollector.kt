package com.yg.win2k

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 一次性能采样快照（每 2 秒一条）。
 *
 *  - [cpuPercent]：QEMU 进程 CPU 占用，单位是「单核百分比」：
 *      100 = 1 颗核跑满；247 表示用掉 2.47 颗核（-smp 4 时最高约 400）。
 *      由 /proc/<pid>/stat 的 utime+stime 增量按 USER_HZ(100) 折算。
 *  - [threads]：/proc/<pid>/task 目录条目数（QEMU 的线程数）。
 *  - [cores]：本机逻辑核数（Runtime.availableProcessors），供上层算整机占比。
 *  - [fps]：RFB FramebufferUpdate 帧率，由上层传入的帧计数器增量 / Δt 得到。
 *  - [diskMBs]：QEMU 进程磁盘吞吐 MB/s（/proc/<pid>/io 的 read_bytes+write_bytes 增量）；
 *      读不到 io 时为 -1；首条基线样本为 0。
 *  - [uptimeSec]：QEMU 进程已运行秒数（/proc/uptime 与 /proc/<pid>/stat 的 starttime 差值）。
 *  - [memMB]：QEMU 常驻内存 RSS（/proc/<pid>/status 的 VmRSS）；读不到时为 -1。
 */
data class PerfSnapshot(
    val cpuPercent: Float = 0f,
    val threads: Int = 0,
    val cores: Int = 0,
    val fps: Int = 0,
    val diskMBs: Float = -1f,
    val uptimeSec: Long = 0L,
    val memMB: Float = -1f
)

/**
 * 虚拟机性能采集器：专用普通线程每 2 秒采一次 /proc，回调在主线程触发。
 *
 * 典型用法（Host/Activity 侧）：
 *   PerfCollector.start { snap ->
 *       VmState.cpu = snap.cpuPercent
 *       VmState.fps = snap.fps
 *       ...
 *   }
 *   // RfbClient 的 onFrame 里调用 PerfCollector.notifyFrame()（内部是 AtomicLong，任意线程可调）
 *
 * 或者自带帧计数器：
 *   PerfCollector.start(
 *       pidProvider = { QemuLauncher.getPid() },
 *       fpsProvider = { rfbFrameCount.get() },
 *       listener = { snap -> ... }
 *   )
 *
 * 线程模型：一个普通 Thread（"perf-collector"）+ 主线程 Handler；没有协程、没有 HandlerThread。
 * 采样在后台线程做；onSnapshot 一律 post 到主线程（Looper.getMainLooper）。
 * 不依赖 Context；进程 pid 由 pidProvider 每次采样时动态获取（QEMU 重启后自动换基线）。
 */
object PerfCollector {
    private const val TAG = "PerfCollector"

    /** 采样周期（毫秒）。 */
    const val INTERVAL_MS = 2000L

    /** /proc/<pid>/stat 里 utime/stime 的单位：USER_HZ。Linux/arm64 上恒为 100。 */
    private const val CLK_TCK = 100.0

    private val BYTES_PER_MB = 1024.0 * 1024.0

    /** 采样回调（主线程）。 */
    fun interface Listener {
        fun onSnapshot(snapshot: PerfSnapshot)
    }

    private val running = AtomicBoolean(false)
    private val runToken = AtomicInteger(0)
    private val lock = Object()

    private val internalFrames = AtomicLong(0L)

    @Volatile
    private var worker: Thread? = null

    @Volatile
    private var listener: Listener? = null

    @Volatile
    private var lastSnapshot: PerfSnapshot? = null

    @Volatile
    private var lastSampleAtMs: Long = 0L

    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    private val cores: Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

    // ------------------------------------------------------------ 对外 API

    /** 当前是否在采样。 */
    @JvmStatic
    fun isRunning(): Boolean = running.get()

    /** 最近一次成功采样到的快照；还没采过时为 null。 */
    @JvmStatic
    fun lastSnapshot(): PerfSnapshot? = lastSnapshot

    /** 最近一次采样时刻（SystemClock.elapsedRealtime，毫秒）；0 表示还没采过。 */
    @JvmStatic
    fun lastSampleAtMs(): Long = lastSampleAtMs

    /** 内部帧计数器 +1。RfbClient 的 onFrame 回调（网络线程）里直接调用即可。 */
    @JvmStatic
    fun notifyFrame() {
        internalFrames.incrementAndGet()
    }

    /** 直接用内部帧计数器的当前值，供上层做其它统计。 */
    @JvmStatic
    fun frameCount(): Long = internalFrames.get()

    /** 清零内部帧计数器（例如 VNC 重连时）。 */
    @JvmStatic
    fun resetFrames() {
        internalFrames.set(0L)
    }

    /**
     * 最简入口：pid 每次采样时取 [QemuLauncher.getPid]（QEMU 未运行时回调“全零空转快照”），
     * fps 用 [notifyFrame] 维护的内部计数器。
     * 已在运行时返回 false（不会重复起线程）。
     */
    @JvmStatic
    fun start(listener: (PerfSnapshot) -> Unit): Boolean {
        return start(
            pidProvider = { QemuLauncher.getPid() },
            fpsProvider = { internalFrames.get() },
            listener = listener
        )
    }

    /**
     * 固定 pid 的便捷入口（pid 变了不会自动跟随，QEMU 重启后请用 provider 版本或重调 start）。
     */
    @JvmStatic
    fun start(pid: Int, fpsProvider: () -> Long, listener: (PerfSnapshot) -> Unit): Boolean {
        return start({ pid }, fpsProvider, listener)
    }

    /**
     * 完整入口。三个参数都可控：
     *  - [pidProvider]：每次采样前调用，返回 QEMU pid；<=0 表示未运行（回调全零快照）。
     *  - [fpsProvider]：返回单调递增的“累计帧数”（RfbClient 每次 FramebufferUpdate 加 1）。
     *  - [listener]：主线程回调；每次采样一条 PerfSnapshot。
     * 已在运行时返回 false。
     */
    @JvmStatic
    fun start(
        pidProvider: () -> Int,
        fpsProvider: () -> Long,
        listener: (PerfSnapshot) -> Unit
    ): Boolean {
        if (!running.compareAndSet(false, true)) {
            Log.w(TAG, "PerfCollector 已在运行，忽略重复 start")
            return false
        }
        val token = runToken.incrementAndGet()
        this.listener = Listener(listener)
        lastSnapshot = null
        lastSampleAtMs = 0L
        val t = Thread({ loop(token, pidProvider, fpsProvider) }, "perf-collector")
        t.isDaemon = true
        worker = t
        t.start()
        return true
    }

    /** 停止采样并作废尚未投递的回调。 */
    @JvmStatic
    fun stop() {
        if (!running.getAndSet(false)) {
            // 也递增 token，防止 stop 之后仍有人调用 start 前残留的 post
            runToken.incrementAndGet()
            return
        }
        runToken.incrementAndGet()
        synchronized(lock) {
            lock.notifyAll()
        }
        val t = worker
        worker = null
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(300)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    /**
     * 读取全部线程的名字（形如 ["1234 qemu-system-i386", "1235 vcpu0", ...]，按 tid 升序）。
     * 名单长度即线程数；进程不存在/读不到时返回空列表。
     */
    @JvmStatic
    fun listThreads(pid: Int): List<String> {
        if (pid <= 0) return emptyList()
        val taskDir = File("/proc/$pid/task")
        val names = taskDir.list() ?: return emptyList()
        val tids = names.mapNotNull { it.toIntOrNull() }.sorted()
        val out = ArrayList<String>(tids.size)
        for (tid in tids) {
            val name = try {
                File("/proc/$pid/task/$tid/comm").readText().trim()
            } catch (_: Throwable) {
                "?"
            }
            out.add("$tid $name")
        }
        return out
    }

    /** listThreads() 的长度（进程不存在时 0）。 */
    @JvmStatic
    fun threadCount(pid: Int): Int = listThreads(pid).size

    // ------------------------------------------------------------ 采样线程

    private fun loop(token: Int, pidProvider: () -> Int, fpsProvider: () -> Long) {
        var lastPid = -1
        var sampler: Sampler? = null

        while (running.get() && token == runToken.get()) {
            val tickStart = SystemClock.elapsedRealtime()
            val pid = try {
                pidProvider()
            } catch (_: Throwable) {
                -1
            }

            val snap: PerfSnapshot = if (pid <= 0) {
                sampler = null
                lastPid = -1
                PerfSnapshot(cpuPercent = 0f, threads = 0, cores = cores, fps = 0, diskMBs = -1f, uptimeSec = 0L, memMB = -1f)
            } else {
                try {
                    if (pid != lastPid || sampler == null) {
                        // QEMU 换了进程（首次启动 / 重启）：重建基线，避免把两次增量混算
                        sampler = Sampler(pid)
                        lastPid = pid
                    }
                    val now = SystemClock.elapsedRealtime()
                    val frames = try {
                        fpsProvider()
                    } catch (_: Throwable) {
                        0L
                    }
                    sampler!!.sample(now, frames)
                } catch (t: Throwable) {
                    Log.w(TAG, "采样失败 pid=$pid: ${t.message}")
                    PerfSnapshot(cores = cores)
                }
            }

            if (!running.get() || token != runToken.get()) break
            lastSnapshot = snap
            lastSampleAtMs = SystemClock.elapsedRealtime()
            deliver(token, snap)

            // 睡到下一个整周期；stop() 会 notifyAll 立刻唤醒
            val remain = tickStart + INTERVAL_MS - SystemClock.elapsedRealtime()
            if (remain > 0) {
                synchronized(lock) {
                    if (running.get() && token == runToken.get()) {
                        try {
                            lock.wait(remain)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            break
                        }
                    }
                }
            }
        }
    }

    /** 把快照投递到主线程；token 不匹配（已 stop/重启）则丢弃。 */
    private fun deliver(token: Int, snap: PerfSnapshot) {
        val l = listener ?: return
        val run = Runnable {
            if (token == runToken.get() && running.get()) {
                try {
                    l.onSnapshot(snap)
                } catch (t: Throwable) {
                    Log.w(TAG, "onSnapshot 回调异常: ${t.message}")
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run.run() else mainHandler.post(run)
    }

    // ------------------------------------------------------------ 单个 pid 的增量采样器

    private class ProcStat(
        val ticks: Long,        // utime + stime（jiffies）
        val numThreads: Int,
        val startTicks: Long    // 进程启动时刻（自开机起的 jiffies）
    )

    /**
     * 某 pid 的增量采样器：保存上一次的 CPU ticks / IO 字节 / 时间戳 / 帧计数，
     * 下一次调用 sample() 时算增量。首条样本的 cpu/disk/fps 为 0（没有基线）。
     */
    private class Sampler(private val pid: Int) {
        private var prevTicks: Long = -1L
        private var prevIo: Long = -1L
        private var prevTs: Long = -1L
        private var prevFrames: Long = -1L

        fun sample(nowMs: Long, frames: Long): PerfSnapshot {
            val stat = readProcStat(pid)
            val dt = if (prevTs >= 0L) (nowMs - prevTs) / 1000.0 else 0.0

            // ---- CPU%：Δ(utime+stime) / 100 / Δt * 100 = Δjiffies / Δt（单核百分比） ----
            val ticks = stat?.ticks ?: -1L
            val cpuPercent: Float = if (ticks >= 0L && prevTicks >= 0L && dt > 0.0 && ticks >= prevTicks) {
                // 例：Δjiffies=494，Δt=2s → 494/100/2*100 = 247.0 → 2.47 颗核
                (((ticks - prevTicks) / CLK_TCK) / dt * 100.0).toFloat()
            } else {
                0f
            }

            // ---- 磁盘吞吐 MB/s：Δ(read_bytes+write_bytes) / Δt / 1048576 ----
            val io = readIoBytes(pid) // 读不到返回 -1
            val diskMBs: Float = when {
                io < 0L -> -1f
                prevIo >= 0L && dt > 0.0 && io >= prevIo ->
                    (((io - prevIo) / dt) / BYTES_PER_MB).toFloat()
                else -> 0f
            }

            // ---- FPS：Δ帧计数 / Δt ----
            val fps: Int = if (prevFrames >= 0L && dt > 0.0 && frames >= prevFrames) {
                ((frames - prevFrames) / dt).toInt().coerceAtLeast(0)
            } else {
                0
            }

            // ---- 线程数：/proc/pid/task 条目数（回退 stat 字段 num_threads） ----
            val threads = countTaskEntries(pid).takeIf { it > 0 } ?: (stat?.numThreads ?: 0)

            // ---- 内存：VmRSS（KB → MB），读不到回退 statm ----
            val memMB = readMemMB(pid)

            // ---- 运行时长：/proc/uptime - starttime/USER_HZ ----
            val uptimeSec = readUptimeSec(stat?.startTicks ?: -1L)

            // 更新基线
            if (ticks >= 0L) prevTicks = ticks
            if (io >= 0L) prevIo = io
            prevTs = nowMs
            if (frames >= 0L) prevFrames = frames

            return PerfSnapshot(
                cpuPercent = cpuPercent,
                threads = threads,
                cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
                fps = fps,
                diskMBs = diskMBs,
                uptimeSec = uptimeSec,
                memMB = memMB
            )
        }
    }

    // ------------------------------------------------------------ /proc 解析

    /**
     * 解析 /proc/<pid>/stat。
     *
     * 坑：第 2 字段 comm 放在括号里且可能含空格/括号，必须先找最后一个 ')' 再往右数。
     * 从 ')' 后面的第一个字段（state）编号为 0：
     *   state=0, ppid=1, ... utime=11, stime=12, ... num_threads=17, ... starttime=19
     * 对应内核文档的字段号：3、14、15、20、22。
     */
    private fun readProcStat(pid: Int): ProcStat? {
        return try {
            val text = File("/proc/$pid/stat").readText()
            val close = text.lastIndexOf(')')
            if (close < 0 || close + 2 >= text.length) return null
            val rest = text.substring(close + 2).trim()
            if (rest.isEmpty()) return null
            val f = rest.split(Regex("\\s+"))
            if (f.size <= 19) return null
            val utime = f[11].toLongOrNull() ?: return null
            val stime = f[12].toLongOrNull() ?: return null
            val numThreads = f[17].toIntOrNull() ?: 0
            val starttime = f[19].toLongOrNull() ?: -1L
            ProcStat(utime + stime, numThreads, starttime)
        } catch (_: Throwable) {
            null
        }
    }

    /** /proc/<pid>/io 的 read_bytes + write_bytes；读不到（权限/无此文件/进程已退）返回 -1。 */
    private fun readIoBytes(pid: Int): Long {
        return try {
            val text = File("/proc/$pid/io").readText()
            var sum = 0L
            var found = false
            for (line in text.lineSequence()) {
                val v: Long? = when {
                    line.startsWith("read_bytes:") -> line.substringAfter(':').trim().toLongOrNull()
                    line.startsWith("write_bytes:") -> line.substringAfter(':').trim().toLongOrNull()
                    else -> null
                }
                if (v != null) {
                    sum += v
                    found = true
                }
            }
            if (found) sum else -1L
        } catch (_: Throwable) {
            -1L
        }
    }

    /** /proc/<pid>/task 下的条目数；读不到返回 0。 */
    private fun countTaskEntries(pid: Int): Int {
        return try {
            File("/proc/$pid/task").list()?.size ?: 0
        } catch (_: Throwable) {
            0
        }
    }

    /** RSS（MB）：优先 /proc/<pid>/status 的 VmRSS；回退 /proc/<pid>/statm 第 2 字段 × 4KB 页。 */
    private fun readMemMB(pid: Int): Float {
        try {
            for (line in File("/proc/$pid/status").readLines()) {
                if (line.startsWith("VmRSS:")) {
                    val kb = line.substringAfter(':').trim().split(Regex("\\s+")).firstOrNull()?.toLongOrNull()
                    if (kb != null) return (kb / 1024.0).toFloat()
                }
            }
        } catch (_: Throwable) {
            // 落到 statm 回退
        }
        try {
            val parts = File("/proc/$pid/statm").readText().trim().split(Regex("\\s+"))
            if (parts.size >= 2) {
                val pages = parts[1].toLongOrNull() ?: return -1f
                // 常见页大小 4096 字节
                return (pages * 4096.0 / BYTES_PER_MB).toFloat()
            }
        } catch (_: Throwable) {
        }
        return -1f
    }

    /**
     * 进程已运行秒数：/proc/uptime 第一列（开机秒，浮点）减去 starttime / USER_HZ。
     * 拿不到 starttime 或 /proc/uptime 时返回 0。
     */
    private fun readUptimeSec(startTicks: Long): Long {
        if (startTicks < 0L) return 0L
        return try {
            val up = File("/proc/uptime").readText().trim().split(Regex("\\s+")).firstOrNull()
                ?.toDoubleOrNull() ?: return 0L
            val startSec = startTicks / CLK_TCK
            (up - startSec).toLong().coerceAtLeast(0L)
        } catch (_: Throwable) {
            0L
        }
    }
}
