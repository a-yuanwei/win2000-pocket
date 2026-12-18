package com.yg.win2k

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * v1.28 / N4：VM 磁盘与进程的全局互斥门闩。
 *
 * 背景：引擎的启停复位入口此前各持局部锁；MainActivity.closeVm
 * 与 startFlowWithData 的磁盘替换（delete/copyTo/ensureBaseline）不持同一把锁，与之并发时
 * 新 QEMU 可能已在写 disk.qcow2 → qcow2 撕裂。门闩统一提升为全局单例，
 * 所有路径共用同一把锁。
 *
 * 使用约束：锁内只做进程/文件操作，**不得有 UI 线程阻塞调用**（不 postAndWait、不持锁切主线程）。
 * 需要更新 UI 时用 Handler.post 异步投递，不要在块内等待其完成。
 */
object VmOps {
    private val lock = ReentrantLock(true) // 公平锁，避免高并发下某个等待者长期饥饿

    /** 在全局 VM 操作锁内执行 block；可重入（同一线程嵌套调用安全）。 */
    @JvmStatic
    fun <T> withVmOps(block: () -> T): T = lock.withLock(block)
}
