package com.yg.win2k

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.content.res.AssetManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Date
import java.util.Properties
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 虚拟机路径配置。释放流程结束后写入 <vm>/vm.properties，供无 Context 的调用方按路径读取。
 *
 * 目录一律位于 app 私有目录 filesDir/vm（/data/user/0/com.yg.win2k/files/vm）：
 * Android 10+ 的 noexec 只针对 /sdcard 等外部存储，app 自己的 filesDir 允许 exec，
 * 而 /sdcard/Android/data/... 是 noexec，loader 无法从那里运行 qemu/zstd。
 */
data class VmConfig(
    /** 释放根目录：filesDir/vm */
    val vmDir: String,
    /** qemu 目录：filesDir/vm/q（也是 QEMU 进程的 cwd，mod/ 相对路径依赖它） */
    val qDir: String,
    /** qemu-system-i386 可执行文件绝对路径 */
    val qemuBin: String,
    /** ld-linux-aarch64.so.1 loader 绝对路径 */
    val loader: String,
    /** zstd 可执行文件绝对路径 */
    val zstdBin: String,
    /** qemu 的 -L 目录：filesDir/vm/q/share */
    val shareDir: String,
    /** qemu 模块目录：filesDir/vm/q/mod（二进制已补丁为相对 "mod"） */
    val modDir: String,
    /** qemu 共享库目录：filesDir/vm/q/lib */
    val libDir: String,
    /** Win2000 磁盘：filesDir/vm/disk.qcow2 */
    val diskImage: String,
    /** 磁盘压缩包：filesDir/vm/disk.qcow2.zst */
    val diskZst: String,
    /** QEMU stdout/stderr 日志：filesDir/vm/qemu.log */
    val qemuLog: String,
    /** VNC 监听地址（仅 127.0.0.1） */
    val vncHost: String,
    /** VNC display 号（5 → 端口 5905，避开 5900/5901） */
    val vncDisplay: Int,
    /** VNC TCP 端口 */
    val vncPort: Int,
    /** assets 版本号，与 ASSET_VERSION 不一致时触发整批重拷 */
    val assetVersion: Int
)

/**
 * 首次启动资源释放器。
 *
 * 工作流程（install() 同步执行，建议在后台线程调用；回调统一 post 到主线程）：
 *   1. ASSETS_COPY：把 assets/q/ 整棵目录树与 assets/disk.qcow2.zst 拷到 filesDir/vm，
 *      每个文件配一个 <name>.g<generation>.ready 标记（记录字节数），
 *      标记命中且大小一致就跳过，实现断点/已存在跳过。
 *   2. VERIFY：流式 SHA-256 校验 disk.qcow2.zst == SHA256_ZST。
 *   3. UNZSTD：用 sh 通过 ld-linux 加载 assets 里的 zstd，解压到 disk.qcow2.part，
 *      成功后 mv 成 disk.qcow2（不能直接 exec zstd：它的 ELF 解释器是 /lib/ld-linux-aarch64.so.1，
 *      在 Android 上不存在，必须显式用 loader 启动）。
 *   4. VERIFY：流式 SHA-256 校验 disk.qcow2 == SHA256_DISK，写 disk.g<gen>.ready 标记。
 *   5. READY：路径写入 <vm>/vm.properties。
 *
 * 版本机制：<vm>/.assets.version 里存 assetsVersion 与 generation。
 * assetsVersion 变化 → generation 自增 1，旧的 .ready 标记全部作废（文件名带代次），
 * 从而强制重新释放，同时不会误把旧版本文件当成就绪。
 *
 * 全部是普通线程 + Handler，没有协程。
 */
object AssetsInstaller {
    private const val TAG = "AssetsInstaller"

    // ---- onProgress(stage, percent) 的 stage 取值 ----
    const val STAGE_ASSETS_COPY = "ASSETS_COPY"
    const val STAGE_UNZSTD = "UNZSTD"
    const val STAGE_VERIFY = "VERIFY"
    const val STAGE_READY = "READY"
    /** ERROR 时 percent 固定为 -1，同时回调 onError(message) */
    const val STAGE_ERROR = "ERROR"

    /** assets 布局 / 内容版本。改动 assets 打包内容时 +1，会触发全部重新释放。 */
    const val ASSET_VERSION = 6

    const val Q_ASSET_DIR = "q"
    const val DISK_ASSET = "disk.qcow2.zst"
    const val DISK_FILE = "disk.qcow2"

    /** disk.qcow2.zst 的 SHA-256（压缩包完整性） */
    const val SHA256_ZST = "92d3f92e5647803a5ad98b16308e03f76143fbf739691dcad887accfdcbda107"
    /** 解压后 disk.qcow2 的 SHA-256 */
    const val SHA256_DISK = "76583d338d95d3c6c16a1911f4689e97787d76b0ae17303518d2b8e1b3ff0033"
    /** 解压后 disk.qcow2 预期字节数（zstd 帧头解析失败时的兜底） */
    const val EXPECTED_DISK_SIZE = 1_058_996_224L

    private const val VERSION_FILE = ".assets.version"
    private const val MARKER_DIR = ".ready"
    private const val CONFIG_NAME = "vm.properties"
    private const val UNZSTD_LOG = "unzstd.log"

    /** 解压并校验通过后是否删除 ~370MB 的 disk.qcow2.zst。默认保留（便于重建/复验）。 */
    @Volatile
    var keepZstAfterInstall: Boolean = true

    /** 最近一次 install() 失败的原因；成功时清空。 */
    @Volatile
    var lastError: String? = null
        private set

    /** install() 是否正在执行（防重入）。 */
    val isInstalling: Boolean
        get() = installing.get()

    private val installing = AtomicBoolean(false)

    /** 主线程 Handler：所有进度/错误回调都在主线程触发。 */
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    /**
     * 进度回调。stage 为上面 STAGE_* 常量，percent 0..100（ERROR 时为 -1）。
     * onError 有默认空实现，只关心进度的调用方可只写 onProgress。
     */
    fun interface ProgressListener {
        fun onProgress(stage: String, percent: Int)
        fun onError(message: String) {}
    }

    // ------------------------------------------------------------ 路径 / 配置

    /** 释放根目录：filesDir/vm（可执行）。不要用外部存储的 Android/data。 */
    @JvmStatic
    fun vmDir(context: Context): File = File(context.applicationContext.filesDir, "vm")

    /** 按当前 filesDir 推导出的默认配置（不读盘）。 */
    @JvmStatic
    fun defaultConfig(context: Context): VmConfig {
        val vm = vmDir(context)
        val q = File(vm, Q_ASSET_DIR)
        val lib = File(q, "lib")
        return VmConfig(
            vmDir = vm.absolutePath,
            qDir = q.absolutePath,
            qemuBin = File(q, "qemu-system-i386").absolutePath,
            loader = File(lib, "ld-linux-aarch64.so.1").absolutePath,
            zstdBin = File(q, "zt/zstd").absolutePath,
            shareDir = File(q, "share").absolutePath,
            modDir = File(q, "mod").absolutePath,
            libDir = lib.absolutePath,
            diskImage = File(vm, DISK_FILE).absolutePath,
            diskZst = File(vm, DISK_ASSET).absolutePath,
            qemuLog = File(vm, "qemu.log").absolutePath,
            vncHost = "127.0.0.1",
            vncDisplay = QemuLauncher.VNC_DISPLAY,
            vncPort = QemuLauncher.VNC_PORT,
            assetVersion = ASSET_VERSION
        )
    }

    /** 配置文件路径：<vm>/vm.properties。 */
    @JvmStatic
    fun configFile(context: Context): File = File(vmDir(context), CONFIG_NAME)

    /** 把路径配置写入 <vm>/vm.properties（utf-8 纯文本 properties）。 */
    @JvmStatic
    @JvmOverloads
    fun saveConfig(context: Context, config: VmConfig = defaultConfig(context)) {
        val dir = File(config.vmDir)
        if (!dir.isDirectory) dir.mkdirs()
        val p = Properties()
        p["vm.dir"] = config.vmDir
        p["q.dir"] = config.qDir
        p["qemu.bin"] = config.qemuBin
        p["qemu.loader"] = config.loader
        p["qemu.zstd"] = config.zstdBin
        p["qemu.share"] = config.shareDir
        p["qemu.mod"] = config.modDir
        p["qemu.lib"] = config.libDir
        p["disk.image"] = config.diskImage
        p["disk.zst"] = config.diskZst
        p["qemu.log"] = config.qemuLog
        p["vnc.host"] = config.vncHost
        p["vnc.display"] = config.vncDisplay.toString()
        p["vnc.port"] = config.vncPort.toString()
        p["assets.version"] = config.assetVersion.toString()
        p["updatedAt"] = Date().toString()
        try {
            FileOutputStream(configFile(context)).use { p.store(it, "win2k vm paths") }
        } catch (t: Throwable) {
            Log.w(TAG, "写入配置失败: ${t.message}")
        }
    }

    /**
     * 读取路径配置：优先 <vm>/vm.properties；缺失/损坏/与当前 filesDir 不符时回退默认值。
     * 安装前也可调用（拿到的是按 filesDir 推导的路径）。
     */
    @JvmStatic
    fun loadConfig(context: Context): VmConfig {
        val def = defaultConfig(context)
        val f = configFile(context)
        if (!f.isFile) return def
        val p = Properties()
        try {
            FileInputStream(f).use { p.load(it) }
        } catch (t: Throwable) {
            Log.w(TAG, "读取配置失败，使用默认路径: ${t.message}")
            return def
        }
        if (p.getProperty("vm.dir") != def.vmDir) return def
        return VmConfig(
            vmDir = def.vmDir,
            qDir = p.getProperty("q.dir", def.qDir),
            qemuBin = p.getProperty("qemu.bin", def.qemuBin),
            loader = p.getProperty("qemu.loader", def.loader),
            zstdBin = p.getProperty("qemu.zstd", def.zstdBin),
            shareDir = p.getProperty("qemu.share", def.shareDir),
            modDir = p.getProperty("qemu.mod", def.modDir),
            libDir = p.getProperty("qemu.lib", def.libDir),
            diskImage = p.getProperty("disk.image", def.diskImage),
            diskZst = p.getProperty("disk.zst", def.diskZst),
            qemuLog = p.getProperty("qemu.log", def.qemuLog),
            vncHost = p.getProperty("vnc.host", def.vncHost),
            vncDisplay = p.getProperty("vnc.display", def.vncDisplay.toString()).toIntOrNull() ?: def.vncDisplay,
            vncPort = p.getProperty("vnc.port", def.vncPort.toString()).toIntOrNull() ?: def.vncPort,
            assetVersion = p.getProperty("assets.version", def.assetVersion.toString()).toIntOrNull() ?: def.assetVersion
        )
    }

    // ------------------------------------------------------------ 对外查询

    /** 是否已释放完毕且校验通过（qemu/loader/zstd 存在 + disk 的 .ready 标记与当前代次匹配）。 */
    @JvmStatic
    fun isReady(context: Context): Boolean {
        val vm = vmDir(context)
        val vf = File(vm, VERSION_FILE)
        if (!vf.isFile) return false
        val p = Properties()
        try {
            FileInputStream(vf).use { p.load(it) }
        } catch (_: Throwable) {
            return false
        }
        val ver = p.getProperty("assetsVersion", "0").toIntOrNull() ?: 0
        if (ver != ASSET_VERSION) return false
        val gen = p.getProperty("generation", "1").toIntOrNull() ?: 1
        val cfg = defaultConfig(context)
        if (!File(cfg.qemuBin).isFile || !File(cfg.zstdBin).isFile) return false
        return isDiskReady(vm, File(vm, MARKER_DIR), "g$gen")
    }

    /** 流式计算文件 SHA-256（十六进制小写）。可传 onProgress 拿 0..100 进度。 */
    @JvmStatic
    @JvmOverloads
    fun sha256File(file: File, onProgress: ((Int) -> Unit)? = null): String {
        val md = MessageDigest.getInstance("SHA-256")
        val total = file.length().coerceAtLeast(1L)
        val buf = ByteArray(1 shl 20)
        var read = 0L
        var lastPct = -1
        FileInputStream(file).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
                read += n
                if (onProgress != null) {
                    val pct = ((read * 100L) / total).toInt().coerceIn(0, 100)
                    if (pct != lastPct) {
                        onProgress(pct)
                        lastPct = pct
                    }
                }
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** 单独校验磁盘镜像（整盘 1GB 读一遍，约几秒）。 */
    @JvmStatic
    fun verifyDisk(context: Context): Boolean {
        val f = File(vmDir(context), DISK_FILE)
        if (!f.isFile) return false
        return try {
            sha256File(f) == SHA256_DISK
        } catch (t: Throwable) {
            Log.w(TAG, "verifyDisk 失败: ${t.message}")
            false
        }
    }

    /** 单独校验压缩包。 */
    @JvmStatic
    fun verifyZst(context: Context): Boolean {
        val f = File(vmDir(context), DISK_ASSET)
        if (!f.isFile) return false
        return try {
            sha256File(f) == SHA256_ZST
        } catch (t: Throwable) {
            Log.w(TAG, "verifyZst 失败: ${t.message}")
            false
        }
    }

    /** 手动删除 disk.qcow2.zst（释放 ~370MB），保留可重建的磁盘镜像。下次启动会重新从 APK 拷出。 */
    @JvmStatic
    fun deleteZst(context: Context): Boolean {
        val vm = vmDir(context)
        val gen = currentGenTag(vm) ?: return File(vm, DISK_ASSET).delete()
        val ok = File(vm, DISK_ASSET).delete()
        markerFile(File(vm, MARKER_DIR), "zst", gen).delete()
        return ok
    }

    // ------------------------------------------------------------ 主流程

    /**
     * 释放 + 校验（同步、阻塞）。成功返回 true；失败返回 false 并设置 [lastError]，
     * 同时回调 onProgress(ERROR, -1) 与 onError(message)。
     *
     * 回调线程：不论 install() 在哪个线程调用，onProgress/onError 都投递到主线程（已在主线程则直接调用）。
     * 同一时刻只允许一个 install()；重复调用返回 false。
     */
    @JvmStatic
    @JvmOverloads
    fun install(context: Context, listener: ProgressListener? = null): Boolean {
        if (!installing.compareAndSet(false, true)) {
            Log.w(TAG, "install() 已在进行中，忽略重复调用")
            return false
        }
        val app = context.applicationContext
        lastError = null
        val vm = vmDir(app)
        try {
            if (!vm.isDirectory && !vm.mkdirs()) throw IOException("创建目录失败: $vm")
            val cfg = defaultConfig(app)
            saveConfig(app, cfg) // 先落一份路径配置，后续阶段/外部工具都能读到

            val markers = File(vm, MARKER_DIR)
            if (!markers.isDirectory && !markers.mkdirs()) throw IOException("创建标记目录失败: $markers")

            // 版本号 + generation（递增代次，隔离旧 .ready 标记）
            val genTag = readOrBumpVersion(vm)
            val diskFile = File(vm, DISK_FILE)

            // ---------- 1. ASSETS_COPY ----------
            emit(listener, STAGE_ASSETS_COPY, 0)
            copyQTree(app, vm, markers, genTag, listener) // 进度 0..15

            var needExtract = true
            if (isDiskReady(vm, markers, genTag)) {
                // 上次已解压且标记匹配当前版本：跳过 zst 拷贝、解压、哈希
                Log.i(TAG, "disk.qcow2 已就绪（$genTag），跳过拷贝/解压")
                needExtract = false
                emit(listener, STAGE_ASSETS_COPY, 100)
            } else if (diskFile.isFile && diskFile.length() == EXPECTED_DISK_SIZE) {
                // 镜像在但标记丢失：完整校验一次，通过则补标记，省掉解压
                emit(listener, STAGE_VERIFY, 0)
                val sha = sha256File(diskFile) { pct -> emit(listener, STAGE_VERIFY, pct) }
                if (sha == SHA256_DISK) {
                    writeDiskMarker(markers, genTag, sha, diskFile.length())
                    needExtract = false
                    emit(listener, STAGE_VERIFY, 100)
                    emit(listener, STAGE_ASSETS_COPY, 100)
                } else {
                    Log.w(TAG, "已有 disk.qcow2 校验不通过（$sha），重新解压")
                }
            }

            if (needExtract) {
                // zst 拷贝（15..100，支持 .part 断点续拷）
                copyDiskZst(app, vm, markers, genTag, listener, force = false)

                // 校验 zst
                val zst = File(vm, DISK_ASSET)
                emit(listener, STAGE_VERIFY, 0)
                var zstSha = sha256File(zst) { pct -> emit(listener, STAGE_VERIFY, pct) }
                if (zstSha != SHA256_ZST) {
                    // 可能是断点续拷到了损坏的旧 .part：重拷一次再校验
                    Log.w(TAG, "zst 校验失败（$zstSha），强制重新拷贝")
                    deleteMarker(markers, "zst", genTag)
                    copyDiskZst(app, vm, markers, genTag, listener, force = true)
                    emit(listener, STAGE_VERIFY, 0)
                    zstSha = sha256File(zst) { pct -> emit(listener, STAGE_VERIFY, pct) }
                    if (zstSha != SHA256_ZST) throw IOException("disk.qcow2.zst sha256 不匹配: $zstSha")
                }
                emit(listener, STAGE_VERIFY, 100)

                // ---------- 2. UNZSTD ----------
                unzstd(app, vm, listener)

                // ---------- 3. VERIFY disk ----------
                emit(listener, STAGE_VERIFY, 0)
                val sha = sha256File(diskFile) { pct -> emit(listener, STAGE_VERIFY, pct) }
                if (sha != SHA256_DISK) {
                    diskFile.delete()
                    throw IOException("disk.qcow2 sha256 不匹配: $sha")
                }
                writeDiskMarker(markers, genTag, sha, diskFile.length())
                emit(listener, STAGE_VERIFY, 100)
            }

            if (!keepZstAfterInstall) {
                File(vm, DISK_ASSET).delete()
                deleteMarker(markers, "zst", genTag)
            }

            saveConfig(app, cfg)
            emit(listener, STAGE_READY, 100)
            return true
        } catch (t: Throwable) {
            val msg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
            lastError = msg
            Log.e(TAG, "释放/校验失败: $msg", t)
            emitError(listener, msg)
            return false
        } finally {
            installing.set(false)
        }
    }

    /** 在独立线程里执行 [install]（"assets-install"）。返回线程对象，可 join。 */
    @JvmStatic
    @JvmOverloads
    fun installAsync(context: Context, listener: ProgressListener? = null): Thread {
        val app = context.applicationContext
        val t = Thread({ install(app, listener) }, "assets-install")
        t.start()
        return t
    }

    // ------------------------------------------------------------ 进度分发

    private fun emit(l: ProgressListener?, stage: String, percent: Int) {
        if (l == null) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            l.onProgress(stage, percent)
        } else {
            mainHandler.post { l.onProgress(stage, percent) }
        }
    }

    private fun emitError(l: ProgressListener?, msg: String) {
        if (l == null) return
        val run = Runnable {
            l.onProgress(STAGE_ERROR, -1)
            l.onError(msg)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run.run() else mainHandler.post(run)
    }

    // ------------------------------------------------------------ 版本 / 标记

    private fun readOrBumpVersion(vm: File): String {
        val f = File(vm, VERSION_FILE)
        var ver = 0
        var gen = 1
        if (f.isFile) {
            val p = Properties()
            try {
                FileInputStream(f).use { p.load(it) }
            } catch (_: Throwable) {
            }
            ver = p.getProperty("assetsVersion", "0").toIntOrNull() ?: 0
            gen = p.getProperty("generation", "1").toIntOrNull() ?: 1
        }
        if (ver != ASSET_VERSION) {
            gen = if (f.isFile) gen + 1 else 1
            ver = ASSET_VERSION
            val p = Properties()
            p["assetsVersion"] = ver.toString()
            p["generation"] = gen.toString()
            p["updatedAt"] = Date().toString()
            try {
                FileOutputStream(f).use { p.store(it, "win2k assets version / ready generation") }
            } catch (t: Throwable) {
                throw IOException("写入版本文件失败: ${t.message}", t)
            }
            // 清理上一代 .ready 标记，避免目录无限增长
            val markers = File(vm, MARKER_DIR)
            markers.listFiles()?.forEach { child ->
                if (!child.name.endsWith(".g$gen.ready")) child.delete()
            }
            Log.i(TAG, "assets 版本变化 → generation=$gen，旧标记已作废")
        }
        return "g$gen"
    }

    private fun currentGenTag(vm: File): String? {
        val f = File(vm, VERSION_FILE)
        if (!f.isFile) return null
        val p = Properties()
        try {
            FileInputStream(f).use { p.load(it) }
        } catch (_: Throwable) {
            return null
        }
        val gen = p.getProperty("generation", "1").toIntOrNull() ?: 1
        return "g$gen"
    }

    /** 标记文件名：key 里的 '/' 换成 '_'，名字里带代次 gN 与 .ready 后缀。 */
    private fun markerFile(markersDir: File, key: String, genTag: String): File =
        File(markersDir, "${key.replace('/', '_')}.$genTag.ready")

    private fun deleteMarker(markersDir: File, key: String, genTag: String) {
        markerFile(markersDir, key, genTag).delete()
    }

    private fun diskMarker(markersDir: File, genTag: String): File =
        markerFile(markersDir, "disk", genTag)

    private fun writeDiskMarker(markersDir: File, genTag: String, sha: String, size: Long) {
        diskMarker(markersDir, genTag).writeText("$sha $size")
    }

    /** disk.qcow2 存在、长度与标记一致、sha 与当前版本一致 → 视为已就绪。 */
    private fun isDiskReady(vm: File, markersDir: File, genTag: String): Boolean {
        val disk = File(vm, DISK_FILE)
        if (!disk.isFile) return false
        val m = diskMarker(markersDir, genTag)
        if (!m.isFile) return false
        val parts = try {
            m.readText().trim().split(Regex("\\s+"))
        } catch (_: Throwable) {
            return false
        }
        if (parts.size != 2 || parts[0] != SHA256_DISK) return false
        // Win2000 运行中 qcow2 会增长，不再要求长度相等；只要求文件存在且非空，
        // 以免正常使用后下次启动误判“未就绪”重装并覆盖用户数据。
        return disk.isFile && disk.length() > 0
    }

    // ------------------------------------------------------------ 拷贝 q/ 目录树

    /** 递归列出 assets 下某目录的所有文件（非目录叶子）的相对路径，形如 "q/lib/libc.so.6"。 */
    private fun listAssets(am: AssetManager, root: String): List<String> {
        val out = ArrayList<String>()
        val stack = ArrayDeque<String>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val dir = stack.removeLast()
            val children = try {
                am.list(dir)
            } catch (_: Throwable) {
                null
            } ?: continue
            for (c in children) {
                val path = if (dir.isEmpty()) c else "$dir/$c"
                val sub = try {
                    am.list(path)
                } catch (_: Throwable) {
                    null
                }
                if (sub != null && sub.isNotEmpty()) stack.addLast(path) else out.add(path)
            }
        }
        return out
    }

    /** 拷贝 q/ 目录树；已存在且尺寸与标记一致的跳过。进度映射到 ASSETS_COPY 0..15。 */
    private fun copyQTree(
        app: Context,
        vm: File,
        markers: File,
        genTag: String,
        listener: ProgressListener?
    ) {
        val am = app.assets
        val assets = listAssets(am, Q_ASSET_DIR).sorted()
        if (assets.isEmpty()) throw IOException("APK assets 缺少 $Q_ASSET_DIR/ 目录")
        val total = assets.size
        var done = 0
        var lastPct = -1
        for (rel in assets) {
            val relInQ = rel.removePrefix("$Q_ASSET_DIR/")
            val dest = File(File(vm, Q_ASSET_DIR), relInQ)
            val mk = markerFile(markers, rel, genTag)
            val reused = dest.isFile && mk.isFile &&
                runCatching { mk.readText().trim().toLongOrNull() }.getOrNull() == dest.length()
            if (!reused) {
                copyAssetToFile(am, rel, dest)
                setAssetMode(dest, rel)
                mk.writeText(dest.length().toString())
            }
            done++
            val pct = (done * 15 / total).coerceIn(0, 15)
            if (pct != lastPct) {
                emit(listener, STAGE_ASSETS_COPY, pct)
                lastPct = pct
            }
        }
    }

    /** 拷贝单个 asset 到目标文件（先写 .part 再改名）。 */
    private fun copyAssetToFile(am: AssetManager, assetPath: String, dest: File) {
        val parent = dest.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            throw IOException("mkdirs 失败: $parent")
        }
        val part = File(parent, dest.name + ".part")
        part.delete()
        am.open(assetPath, AssetManager.ACCESS_STREAMING).use { input ->
            FileOutputStream(part).use { output ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    output.write(buf, 0, n)
                }
                output.flush()
            }
        }
        if (dest.exists() && !dest.delete()) throw IOException("无法删除旧文件: $dest")
        if (!part.renameTo(dest)) {
            part.copyTo(dest, overwrite = true)
            part.delete()
        }
    }

    /** qemu-system-i386、zstd、ld-linux 以及 q/lib 下所有共享库都给 +x（0755）。 */
    private fun isExecutableAsset(assetPath: String): Boolean {
        if (assetPath == "q/qemu-system-i386" || assetPath == "q/zstd" || assetPath == "q/zt/zstd") return true
        if (assetPath == "q/lib/ld-linux-aarch64.so.1") return true
        if (assetPath.startsWith("q/lib/") || assetPath.startsWith("q/zt/lib/")) {
            val name = assetPath.substringAfterLast('/')
            return name.contains(".so")
        }
        return false
    }

    /** 设置文件权限：可执行 → 0755（r-xr-xr-x + owner w），其余 → 0644。 */
    private fun setAssetMode(f: File, assetPath: String) {
        val exec = isExecutableAsset(assetPath)
        f.setReadable(true, false)
        f.setWritable(true, true)
        f.setExecutable(exec, false)
    }

    // ------------------------------------------------------------ 拷贝 disk.qcow2.zst（支持断点续拷）

    /**
     * 拷贝 disk.qcow2.zst。进度映射到 ASSETS_COPY 15..100。
     * - 已存在且 .ready 标记长度匹配 → 直接跳过；
     * - 资产未压缩（build.gradle 已对 zst 设 noCompress）→ openFd 拿到 APK 内偏移与长度，
     *   若 .part 已有一部分则从该偏移续拷；
     * - openFd 失败（万一被压缩）→ 退回整段重拷。
     */
    private fun copyDiskZst(
        app: Context,
        vm: File,
        markers: File,
        genTag: String,
        listener: ProgressListener?,
        force: Boolean
    ) {
        val dest = File(vm, DISK_ASSET)
        val mk = markerFile(markers, "zst", genTag)
        val part = File(vm, DISK_ASSET + ".part")
        if (!force && dest.isFile && mk.isFile &&
            runCatching { mk.readText().trim().toLongOrNull() }.getOrNull() == dest.length()
        ) {
            emit(listener, STAGE_ASSETS_COPY, 100)
            return
        }

        val am = app.assets
        var afd: AssetFileDescriptor? = null
        var total = -1L
        try {
            afd = am.openFd(DISK_ASSET)
            total = afd.length
        } catch (_: Throwable) {
            afd = null
        }

        try {
            if (afd != null && total > 0) {
                if (force) part.delete()
                var existing = if (part.isFile) part.length() else 0L
                if (existing > total) {
                    part.delete()
                    existing = 0L
                }
                // 续拷失败（skip 没走完或读错位）→ 丢掉 .part 整段重拷，确保结果正确
                var resumeOk = true
                if (existing > 0) {
                    val fis = afd.createInputStream()
                    try {
                        var toSkip = existing
                        while (toSkip > 0) {
                            val s = fis.skip(toSkip)
                            if (s <= 0) break
                            toSkip -= s
                        }
                        if (toSkip > 0) resumeOk = false
                        if (resumeOk) {
                            FileOutputStream(part, true).use { out ->
                                var copied = existing
                                val buf = ByteArray(1 shl 20)
                                var lastPct = -1
                                while (true) {
                                    val n = fis.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                    copied += n
                                    val pct = 15 + ((copied * 85L) / total).toInt().coerceIn(0, 84)
                                    if (pct != lastPct) {
                                        emit(listener, STAGE_ASSETS_COPY, pct)
                                        lastPct = pct
                                    }
                                }
                                out.flush()
                            }
                        }
                    } finally {
                        try {
                            fis.close()
                        } catch (_: Throwable) {
                        }
                    }
                }
                if (!resumeOk || existing == 0L) {
                    if (existing > 0) part.delete()
                    val fis = afd.createInputStream()
                    try {
                        FileOutputStream(part, false).use { out ->
                            var copied = 0L
                            val buf = ByteArray(1 shl 20)
                            var lastPct = -1
                            while (true) {
                                val n = fis.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                copied += n
                                val pct = 15 + ((copied * 85L) / total).toInt().coerceIn(0, 84)
                                if (pct != lastPct) {
                                    emit(listener, STAGE_ASSETS_COPY, pct)
                                    lastPct = pct
                                }
                            }
                            out.flush()
                        }
                    } finally {
                        try {
                            fis.close()
                        } catch (_: Throwable) {
                        }
                    }
                }
            } else {
                // 压缩资产无法 seek：整段重拷
                part.delete()
                am.open(DISK_ASSET, AssetManager.ACCESS_STREAMING).use { input ->
                    FileOutputStream(part).use { out ->
                        val buf = ByteArray(1 shl 20)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                        }
                        out.flush()
                    }
                }
                emit(listener, STAGE_ASSETS_COPY, 99)
            }

            if (dest.exists() && !dest.delete()) throw IOException("无法删除旧 $dest")
            if (!part.renameTo(dest)) {
                part.copyTo(dest, overwrite = true)
                part.delete()
            }
            mk.writeText(dest.length().toString())
            emit(listener, STAGE_ASSETS_COPY, 100)
        } finally {
            try {
                afd?.close()
            } catch (_: Throwable) {
            }
        }
    }

    // ------------------------------------------------------------ 解压 zstd

    /**
     * 通过 /system/bin/sh 启动：
     *   cd <vm> && LD_LIBRARY_PATH=<vm>/q/lib <vm>/q/lib/ld-linux-aarch64.so.1 --library-path <vm>/q/lib \
     *     <vm>/q/zstd -d --long=27 -T4 -f disk.qcow2.zst -o disk.qcow2.part && mv disk.qcow2.part disk.qcow2
     *
     * 关键点：zstd 二进制不能直接 exec（解释器 /lib/ld-linux-aarch64.so.1 不存在），
     * 必须由系统自带的 sh 拉起，再让 sh exec 我们拷出来的 loader，由 loader 加载 zstd 与 q/lib 里的依赖。
     * 进度用 disk.qcow2.part 的文件大小 / zstd 帧头里的 content size 估算。
     */
    private fun unzstd(app: Context, vm: File, listener: ProgressListener?) {
        val qDir = File(vm, Q_ASSET_DIR)
        val libDir = File(qDir, "lib")
        val zstdDir = File(qDir, "zt")
        val zstd = File(zstdDir, "zstd")
        val zstdLib = File(zstdDir, "lib")
        if (!zstd.isFile) throw IOException("缺少 zstd: $zstd")

        val zst = File(vm, DISK_ASSET)
        if (!zst.isFile) throw IOException("缺少压缩包: $zst")
        val part = File(vm, DISK_FILE + ".part")
        val finalDisk = File(vm, DISK_FILE)
        val log = File(vm, UNZSTD_LOG)

        part.delete() // 之前的半成品一律丢弃

        // Termux 版 zstd 是 bionic 链接（interpreter /system/bin/linker64），可直接 exec，
        // 不依赖 glibc loader；app 域 seccomp 对 glibc 二进制会 SIGSYS（rc=159）。
        // v1.28 / C6：保留 -T4 不改行为。实测 bionic zstd 未编多线程，设备日志报
        // "decompression does not support multi-threading"，即实际单线程解压；-T4 仅作无害占位，
        // 换用支持多线程的 zstd 构建后自动生效。
        val cmd = "cd ${sq(vm.absolutePath)} && " +
            "LD_LIBRARY_PATH=${sq(zstdLib.absolutePath)} " +
            "${sq(zstd.absolutePath)} " +
            "-d --long=27 -T4 -f ${sq(zst.name)} -o ${sq(part.name)} && " +
            "mv -f ${sq(part.name)} ${sq(finalDisk.name)}"

        val expected = expectedDiskSize(zst)
        appendLog(log, "\n[unzstd ${Date()}] $cmd\n")

        // 关键：先写一个脚本文件再让 /system/bin/sh 执行它（app 域直接 -c 会撞 seccomp 159）
        val script = File(vm, "unzstd.sh")
        script.writeText("#!/system/bin/sh\n" + cmd + "\n")
        script.setExecutable(true, false)
        val pb = ProcessBuilder("/system/bin/sh", script.absolutePath)
        pb.directory(vm)
        pb.environment()["LD_LIBRARY_PATH"] = libDir.absolutePath
        pb.redirectErrorStream(true)
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(log))

        emit(listener, STAGE_UNZSTD, 0)
        val proc: Process = try {
            pb.start()
        } catch (t: Throwable) {
            throw IOException("无法启动解压进程: ${t.message}", t)
        }

        var lastPct = -1
        try {
            while (!proc.waitFor(300, TimeUnit.MILLISECONDS)) {
                val cur = when {
                    part.isFile -> part.length()
                    finalDisk.isFile -> finalDisk.length()
                    else -> 0L
                }
                val pct = if (expected > 0) ((cur * 100L) / expected).toInt().coerceIn(0, 100) else 0
                if (pct != lastPct) {
                    emit(listener, STAGE_UNZSTD, pct)
                    lastPct = pct
                }
            }
        } catch (e: InterruptedException) {
            proc.destroy()
            Thread.currentThread().interrupt()
            throw IOException("解压被中断", e)
        }
        val rc = proc.exitValue()
        if (rc != 0) throw IOException("zstd 解压失败 rc=$rc（详见 $log）")
        if (!finalDisk.isFile) throw IOException("解压完成但未找到 $finalDisk")
        emit(listener, STAGE_UNZSTD, 100)
    }

    /** zstd 帧头里解析出的解压后大小；解析失败回退 [EXPECTED_DISK_SIZE]。 */
    @JvmStatic
    fun expectedDiskSize(zst: File): Long {
        val v = parseZstdContentSize(zst)
        return if (v > 0) v else EXPECTED_DISK_SIZE
    }

    /**
     * 解析 zstd 帧头 Frame_Content_Size（RFC 8878）：
     * 4 字节魔数 + 1 字节 FHD；Single_Segment=0 时再跟 1 字节 Window_Descriptor；
     * 然后按 Dictionary_ID_flag 跳 0/1/2/4 字节；最后按 FCS_flag 读 1/2/4/8 字节。
     */
    private fun parseZstdContentSize(file: File): Long {
        try {
            val head = ByteArray(32)
            val n = FileInputStream(file).use { it.read(head) }
            if (n < 6) return -1
            val magic = (head[0].toInt() and 0xFF) or
                ((head[1].toInt() and 0xFF) shl 8) or
                ((head[2].toInt() and 0xFF) shl 16) or
                ((head[3].toInt() and 0xFF) shl 24)
            if (magic != 0xFD2FB528.toInt()) return -1
            val fhd = head[4].toInt() and 0xFF
            val fcsFlag = (fhd ushr 6) and 3
            val single = (fhd ushr 5) and 1
            val didFlag = fhd and 3
            var off = 5
            if (single == 0) off += 1 // Window_Descriptor 恒 1 字节
            off += when (didFlag) {
                1 -> 1
                2 -> 2
                3 -> 4
                else -> 0
            }
            return when (fcsFlag) {
                0 -> if (single == 1) {
                    if (off + 1 > n) return -1
                    head[off].toLong() and 0xFF
                } else {
                    return -1 // 没有 content size
                }

                1 -> {
                    if (off + 2 > n) return -1
                    ((head[off].toLong() and 0xFF) or
                        ((head[off + 1].toLong() and 0xFF) shl 8)) + 256L
                }

                2 -> {
                    if (off + 4 > n) return -1
                    (head[off].toLong() and 0xFF) or
                        ((head[off + 1].toLong() and 0xFF) shl 8) or
                        ((head[off + 2].toLong() and 0xFF) shl 16) or
                        ((head[off + 3].toLong() and 0xFF) shl 24)
                }

                else -> {
                    if (off + 8 > n) return -1
                    var v = 0L
                    for (i in 0 until 8) {
                        v = v or ((head[off + i].toLong() and 0xFF) shl (8 * i))
                    }
                    v
                }
            }
        } catch (_: Throwable) {
            return -1
        }
    }

    // ------------------------------------------------------------ 小工具

    /** 单引号 shell 转义。 */
    private fun sq(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private fun appendLog(file: File, text: String) {
        try {
            file.appendText(text)
        } catch (_: Throwable) {
        }
    }
}
