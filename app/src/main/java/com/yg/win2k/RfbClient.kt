package com.yg.win2k

import android.graphics.Bitmap
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * RFB 3.8 客户端：直连 127.0.0.1:PORT，只协商 Raw + Cursor 编码。
 *
 * 回调 onFrame / onState / onError 都在客户端网络线程（"rfb-net"）上触发，
 * UI 层请自行 post 到主线程。
 *
 * 状态字符串：STATE_CONNECTING / STATE_HANDSHAKE / STATE_CONNECTED / STATE_DISCONNECTED。
 */
class RfbClient(
    private val port: Int,
    private val host: String = "127.0.0.1",
    onFrameInit: ((Bitmap) -> Unit)? = null,
    onStateInit: ((String) -> Unit)? = null,
    onErrorInit: ((String) -> Unit)? = null,
    /** F11：断链后是否自动重连。默认 false 保持既有行为；由调用方（MainActivity）按需开启。 */
    private val autoReconnect: Boolean = false,
    private val reconnectDelayMs: Long = 1500L,
    /**
     * v1.29 / 3a：COMPAT 档专用 16bpp 渲染。默认 false 保持 32bpp 既有行为（逐字节一致）。
     * true 时协商 16bpp(RGB565) 像素格式，网络传输每像素 2 字节（减半），
     * 解码端展开为 0xFFRRGGBB 写入 ARGB_8888 bitmap（不做 RGB_565 bitmap，避免二次量化损失）。
     */
    private val compact16bpp: Boolean = false
) {
    /** 帧就绪回调（网络线程触发；Bitmap 为复用对象，请自行 post 到主线程并尽快拷贝/绘制）。 */
    @Volatile var onFrame: ((Bitmap) -> Unit)? = onFrameInit

    /** 连接状态回调（网络线程触发）。 */
    @Volatile var onState: ((String) -> Unit)? = onStateInit

    /** 错误回调（网络线程触发；仅非主动断开时）。 */
    @Volatile var onError: ((String) -> Unit)? = onErrorInit

    companion object {
        const val STATE_CONNECTING = "connecting"
        const val STATE_HANDSHAKE = "handshake"
        const val STATE_CONNECTED = "connected"
        const val STATE_DISCONNECTED = "disconnected"

        private const val CONNECT_TIMEOUT_MS = 5000
        private const val MAX_FB_SIDE = 8192
        private const val MAX_RECT_PIXELS = 16_000_000L
        private const val MAX_TEXT = 1 shl 20

        private const val MSG_FRAMEBUFFER_UPDATE = 0
        private const val MSG_SET_COLOUR_MAP_ENTRIES = 1
        private const val MSG_BELL = 2
        private const val MSG_SERVER_CUT_TEXT = 3

        private const val ENC_RAW = 0
        private const val ENC_CURSOR = -1
        private const val ENC_CURSOR_STD = -239
        private const val ENC_DESKTOP_SIZE = -223
        private const val ENC_LAST_RECT = -224
    }

    private val runLock = Any()
    private val writeLock = Any()

    @Volatile private var generation = 0
    @Volatile private var running = false
    @Volatile private var connected = false
    @Volatile private var sock: Socket? = null
    @Volatile private var output: DataOutputStream? = null
    private var netThread: Thread? = null
    private var writerThread: Thread? = null

    /**
     * 输入事件队列：UI 线程入队，专用写线程出队发送，避免 NetworkOnMainThreadException。
     * 不设容量上限：每条报文 6–8 字节，丢“最旧”可能丢掉按键抬起/鼠标松开导致端口卡死。
     */
    private val sendQueue = LinkedBlockingQueue<ByteArray>()
    private val writerStarted = AtomicBoolean(false)

    /** 帧缓冲宽（像素），ServerInit 后有效。 */
    @Volatile var width: Int = 0
        private set

    /** 帧缓冲高（像素），ServerInit 后有效。 */
    @Volatile var height: Int = 0
        private set

    @Volatile private var framebuffer: Bitmap? = null

    // 原始矩形复用缓冲，避免每帧分配
    private var pixelBytes = ByteArray(0)
    private var pixelInts = IntArray(0)
    private val scratch = ByteArray(8192)
    /** v1.29 / 3c：每像素字节数——16bpp=2，32bpp=4。供解码/光标/缓冲分配统一使用。 */
    private val bytesPerPixel: Int = if (compact16bpp) 2 else 4

    /** 当前复用的帧位图（ARGB_8888，alpha=0xFF），未连接时可能为 null。 */
    fun getFramebuffer(): Bitmap? = framebuffer

    fun isConnected(): Boolean = connected

    /** 启动网络线程并连接；已连接时重复调用无效果。 */
    fun connect() {
        synchronized(runLock) {
            if (running) return
            generation += 1
            val gen = generation
            running = true
            connected = false
            val t = Thread({ runClient(gen) }, "rfb-net")
            t.isDaemon = true
            netThread = t
            t.start()
        }
    }

    /** 主动断开；网络线程随后回调 STATE_DISCONNECTED，不回调 onError。 */
    fun disconnect() {
        synchronized(runLock) {
            running = false
            connected = false
            sendQueue.clear()
            val s = sock
            sock = null
            try {
                s?.close()
            } catch (_: IOException) {
            }
        }
    }

    /**
     * F11：供调用方显式重连（MainActivity 断链回调里接线）。
     * disconnect 清状态后立即 connect；connect 内部 generation++ 会隔离旧网络线程。
     */
    fun reconnect() {
        disconnect()
        connect()
    }

    // ---------------------------------------------------------------- 发送

    private fun writeLocked(block: (DataOutputStream) -> Unit) {
        val dout = output ?: return
        synchronized(writeLock) {
            try {
                block(dout)
                dout.flush()
            } catch (_: IOException) {
                // 发送失败由读线程随后统一上报
            }
        }
    }

    /** 入队一条原始 RFB 报文（任意线程可调） */
    private fun enqueue(msg: ByteArray) {
        if (!running) return
        sendQueue.offer(msg)
        ensureWriter()
    }

    private fun ensureWriter() {
        if (!writerStarted.compareAndSet(false, true)) return
        val t = Thread({
            try {
                while (running) {
                    val msg = sendQueue.take()
                    if (!running) break
                    writeLocked { d -> d.write(msg) }
                }
            } catch (_: InterruptedException) {
            } finally {
                writerStarted.set(false)
            }
        }, "rfb-writer")
        t.isDaemon = true
        writerThread = t
        t.start()
    }

    /**
     * 发送 PointerEvent(type=5)。x,y 为 guest 屏幕物理 px。
     * buttonMask: bit0=左键, bit1=中键, bit2=右键（0 表示仅移动/松开）。
     */
    fun sendPointer(buttonMask: Int, x: Int, y: Int) {
        val b = java.io.ByteArrayOutputStream(6)
        val d = DataOutputStream(b)
        d.writeByte(5)
        d.writeByte(buttonMask)
        d.writeShort(x)
        d.writeShort(y)
        enqueue(b.toByteArray())
    }

    /** 发送 KeyEvent(type=4)。down=true 为按下，false 为抬起。 */
    fun sendKey(keysym: Int, down: Boolean) {
        val b = java.io.ByteArrayOutputStream(8)
        val d = DataOutputStream(b)
        d.writeByte(4)
        d.writeByte(if (down) 1 else 0)
        d.writeByte(0)
        d.writeByte(0)
        d.writeInt(keysym)
        enqueue(b.toByteArray())
    }

    /** 以 keysym 发一次按下 + 抬起。 */
    fun tapKey(keysym: Int) {
        sendKey(keysym, true)
        sendKey(keysym, false)
    }

    // ---------------------------------------------------------------- 网络线程

    private fun runClient(gen: Int) {
        var error: String? = null
        try {
            onState?.invoke(STATE_CONNECTING)
            val s = Socket()
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            synchronized(runLock) {
                if (gen != generation || !running) {
                    try {
                        s.close()
                    } catch (_: IOException) {
                    }
                    return
                }
                sock = s
            }
            val din = DataInputStream(BufferedInputStream(s.getInputStream(), 1 shl 16))
            val dout = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 1 shl 16))

            onState?.invoke(STATE_HANDSHAKE)
            handshake(din, dout)

            // 像素格式：32bpp / depth24 / little-endian / truecolor / rshift16 gshift8 bshift0
            sendSetPixelFormat(dout)
            // 编码：只用本机实测验证过的 Raw 0 与 Cursor -1
            sendSetEncodings(dout)
            // 首帧：非增量全屏请求
            sendUpdateRequest(dout, incremental = false)

            synchronized(runLock) {
                if (gen != generation || !running) return
                output = dout
                connected = true
            }
            onState?.invoke(STATE_CONNECTED)

            messageLoop(din, dout)
        } catch (e: EOFException) {
            error = "服务器关闭了连接"
        } catch (e: Exception) {
            error = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
        } catch (e: Throwable) {
            error = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
        } finally {
            var s: Socket? = null
            var report = false
            var intentional = false
            synchronized(runLock) {
                if (generation == gen) {
                    report = true
                    intentional = !running
                    connected = false
                    running = false
                    output = null
                    s = sock
                    sock = null
                }
            }
            try {
                s?.close()
            } catch (_: IOException) {
            }
            if (report) {
                if (!intentional && error != null) onError?.invoke(error)
                onState?.invoke(STATE_DISCONNECTED)
                // F11：非主动断开且开启 autoReconnect 时，延迟重连一次。
                // 只在此代仍是最新代时调度，避免旧线程退出触发多余重连；
                // 重连走 connect() 的 generation++，新一轮断链会再次调度，形成有限退避链。
                if (!intentional && autoReconnect) {
                    Thread({
                        try { Thread.sleep(reconnectDelayMs) } catch (_: InterruptedException) { return@Thread }
                        synchronized(runLock) {
                            if (generation != gen || running) return@Thread // 已被新连接取代
                        }
                        connect()
                    }, "rfb-reconnect").apply { isDaemon = true }.start()
                }
            }
        }
    }

    private fun handshake(din: DataInputStream, dout: DataOutputStream) {
        // 1) 12 字节版本 banner
        val banner = ByteArray(12)
        din.readFully(banner)
        val bannerStr = String(banner, Charsets.US_ASCII)
        if (!bannerStr.startsWith("RFB ")) {
            throw IOException("不是 RFB 服务: $bannerStr")
        }

        // 2) 回 RFB 003.008
        dout.write("RFB 003.008\n".toByteArray(Charsets.US_ASCII))
        dout.flush()

        // 3) 安全类型：1 字节个数 + 每个类型 1 字节
        val typeCount = din.readUnsignedByte()
        if (typeCount == 0) {
            val len = readLength(din)
            val reason = readText(din, len)
            throw IOException("服务器拒绝连接: $reason")
        }
        val types = ByteArray(typeCount)
        din.readFully(types)
        var hasNone = false
        for (t in types) {
            if ((t.toInt() and 0xFF) == 1) hasNone = true
        }
        if (!hasNone) {
            throw IOException(
                "服务器未提供 None 安全类型: " +
                    types.joinToString(",") { ((it.toInt() and 0xFF)).toString() }
            )
        }

        // 4) 选择 None = 1
        dout.writeByte(1)
        dout.flush()

        // 5) 4 字节认证结果（0 成功）
        val authResult = din.readInt()
        if (authResult != 0) {
            var reason = ""
            try {
                val len = readLength(din)
                reason = readText(din, len)
            } catch (_: IOException) {
            }
            throw IOException("认证失败: $reason")
        }

        // 6) shared-flag = 1
        dout.writeByte(1)
        dout.flush()

        // 7) ServerInit: 宽2 高2 PixelFormat16 nameLen4 name
        val fbWidth = din.readUnsignedShort()
        val fbHeight = din.readUnsignedShort()
        val pf = ByteArray(16)
        din.readFully(pf)
        val nameLen = readLength(din)
        // 名字必须整段读完，否则流错位
        val nameBytes = ByteArray(nameLen)
        if (nameLen > 0) din.readFully(nameBytes)

        if (fbWidth <= 0 || fbHeight <= 0 || fbWidth > MAX_FB_SIDE || fbHeight > MAX_FB_SIDE) {
            throw IOException("帧缓冲尺寸异常: ${fbWidth}x${fbHeight}")
        }
        val bmp = Bitmap.createBitmap(fbWidth, fbHeight, Bitmap.Config.ARGB_8888)
        bmp.setHasAlpha(false)
        framebuffer = bmp
        width = fbWidth
        height = fbHeight
    }

    private fun sendSetPixelFormat(dout: DataOutputStream) {
        synchronized(writeLock) {
            dout.writeByte(0) // SetPixelFormat
            dout.writeByte(0); dout.writeByte(0); dout.writeByte(0) // padding
            // v1.29 / 3b：COMPAT 16bpp=rgb565 布局；PERFORMANCE 保持 32bpp（逐字节同 v1.28）
            if (compact16bpp) {
                dout.writeByte(16) // bits-per-pixel
                dout.writeByte(16) // depth
                dout.writeByte(0) // big-endian-flag = 0（little-endian，不变）
                dout.writeByte(1) // true-colour-flag
                dout.writeShort(31) // red-max
                dout.writeShort(63) // green-max
                dout.writeShort(31) // blue-max
                dout.writeByte(11) // red-shift
                dout.writeByte(5) // green-shift
                dout.writeByte(0) // blue-shift
            } else {
                dout.writeByte(32) // bits-per-pixel
                dout.writeByte(24) // depth
                dout.writeByte(0) // big-endian-flag = 0（little-endian）
                dout.writeByte(1) // true-colour-flag
                dout.writeShort(255) // red-max
                dout.writeShort(255) // green-max
                dout.writeShort(255) // blue-max
                dout.writeByte(16) // red-shift
                dout.writeByte(8) // green-shift
                dout.writeByte(0) // blue-shift
            }
            dout.writeByte(0); dout.writeByte(0); dout.writeByte(0) // padding
            dout.flush()
        }
    }

    private fun sendSetEncodings(dout: DataOutputStream) {
        synchronized(writeLock) {
            dout.writeByte(2) // SetEncodings
            dout.writeByte(0) // padding
            dout.writeShort(3)
            dout.writeInt(ENC_RAW) // 0 Raw
            dout.writeInt(ENC_CURSOR) // -1 Cursor（本机实测）
            // DesktopSize 伪编码：Windows 2000 启动时是 720x400/640x480，进入桌面切 1024x768，
            // 不声明支持就永远收不到 resize 通知，画面会被按旧尺寸放大。
            dout.writeInt(ENC_DESKTOP_SIZE)
            dout.flush()
        }
    }

    private fun sendUpdateRequest(dout: DataOutputStream, incremental: Boolean) {
        synchronized(writeLock) {
            dout.writeByte(3) // FramebufferUpdateRequest
            dout.writeByte(if (incremental) 1 else 0)
            dout.writeShort(0)
            dout.writeShort(0)
            dout.writeShort(width)
            dout.writeShort(height)
            dout.flush()
        }
    }

    private fun messageLoop(din: DataInputStream, dout: DataOutputStream) {
        while (running) {
            val type = din.readUnsignedByte()
            when (type) {
                MSG_FRAMEBUFFER_UPDATE -> handleFramebufferUpdate(din, dout)
                MSG_SET_COLOUR_MAP_ENTRIES -> {
                    din.readUnsignedByte() // padding
                    din.readUnsignedShort() // first-colour
                    val n = din.readUnsignedShort()
                    skipFully(din, n * 6L)
                }
                MSG_BELL -> {
                    // 忽略
                }
                MSG_SERVER_CUT_TEXT -> {
                    din.readFully(ByteArray(3)) // padding
                    val len = din.readInt().toLong() and 0xFFFFFFFFL
                    if (len > 64L * 1024 * 1024) throw IOException("ServerCutText 过大: $len")
                    skipFully(din, len)
                }
                else -> throw IOException("未知服务器消息类型: $type")
            }
        }
    }

    private fun handleFramebufferUpdate(din: DataInputStream, dout: DataOutputStream) {
        din.readUnsignedByte() // padding
        val rects = din.readUnsignedShort()
        var dirty = false
        var i = 0
        while (i < rects) {
            i++
            val rx = din.readUnsignedShort()
            val ry = din.readUnsignedShort()
            val rw = din.readUnsignedShort()
            val rh = din.readUnsignedShort()
            val enc = din.readInt()
            when (enc) {
                ENC_RAW -> {
                    readRawRect(din, rx, ry, rw, rh)
                    dirty = true
                }
                ENC_CURSOR -> {
                    readCursorRect(din, rw, rh, 0)
                }
                ENC_CURSOR_STD -> {
                    // -239：矩形头后先跟 2 个 short 热点坐标
                    readCursorRect(din, rw, rh, 4)
                }
                ENC_DESKTOP_SIZE -> {
                    resizeFramebuffer(rw, rh)
                    dirty = true
                }
                ENC_LAST_RECT -> {
                    i = rects
                }
                else -> throw IOException("不支持的编码类型: $enc")
            }
        }
        if (dirty) {
            val bmp = framebuffer
            if (bmp != null) onFrame?.invoke(bmp)
        } else {
            // 只有光标/空更新：避免服务端立刻回空包造成忙循环
            try {
                Thread.sleep(16)
            } catch (_: InterruptedException) {
                return
            }
        }
        if (running) sendUpdateRequest(dout, incremental = true)
    }

    /** enc=0 原始像素：读入整块 w*h*bpp 字节，转换后写入复用 Bitmap。 */
    private fun readRawRect(din: DataInputStream, rx: Int, ry: Int, rw: Int, rh: Int) {
        if (rw <= 0 || rh <= 0) return
        val countLong = rw.toLong() * rh.toLong()
        if (countLong > MAX_RECT_PIXELS) throw IOException("矩形过大: ${rw}x${rh}")
        val count = countLong.toInt()
        ensureBuffers(count)
        val dst = pixelInts
        if (compact16bpp) {
            // v1.29 / 3c：16bpp rgb565 小端 u16 → 展开为 0xFFRRGGBB。
            // r=(v>>11)&31 → r*255/31；g=(v>>5)&63 → g*255/63；b=v&31 → b*255/31。
            // bitmap 仍 ARGB_8888（避免 RGB_565 setPixels 二次量化）；网络字节数减半的收益 > 展开 CPU 开销。
            din.readFully(pixelBytes, 0, count * 2)
            var i = 0
            while (i < count) {
                val lo = pixelBytes[i * 2].toInt() and 0xFF
                val hi = pixelBytes[i * 2 + 1].toInt() and 0xFF
                val v = lo or (hi shl 8) // 小端 u16
                val r = ((v ushr 11) and 0x1F) * 255 / 31
                val g = ((v ushr 5) and 0x3F) * 255 / 63
                val b = (v and 0x1F) * 255 / 31
                dst[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                i++
            }
        } else {
            din.readFully(pixelBytes, 0, count * 4)
            // 实测（/root/workspace/q1/rfbprobe.py + rfb.ppm 对齐 native1.png）：
            // 服务端按 rshift16/gshift8/bshift0 + little-endian 发包，字节流是 B,G,R,X，
            // 即小端 int = 0xAARRGGBB，与 Android ARGB_8888 的通道位正好一致。
            // AB-06：小端 int 直接批量读入 IntArray（B,G,R,X → 0xAARRGGBB 与 ARGB_8888 通道位一致）。
            // framebuffer 已 setHasAlpha(false)，alpha 字节不参与绘制，省去逐像素重排循环。
            java.nio.ByteBuffer.wrap(pixelBytes, 0, count * 4)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .asIntBuffer()
                .get(dst, 0, count)
        }

        val bmp = framebuffer ?: return
        val fbw = bmp.width
        val fbh = bmp.height
        val x0 = maxOf(rx, 0)
        val y0 = maxOf(ry, 0)
        val x1 = minOf(rx + rw, fbw)
        val y1 = minOf(ry + rh, fbh)
        if (x1 <= x0 || y1 <= y0) return
        val cw = x1 - x0
        val ch = y1 - y0
        val offset = (y0 - ry) * rw + (x0 - rx)
        bmp.setPixels(dst, offset, rw, x0, y0, cw, ch)
    }

    /**
     * 光标伪编码：可选的 hotspot（-239 有 4 字节）+ w*h*bpp 像素 + ((w+7)/8)*h 掩码行，
     * 全部读完即丢弃（光标由系统层叠层绘制，不并入帧缓冲）。
     * v1.29 / 3e：像素段按服务端 bpp 读——16bpp 时 w*h*2，掩码行公式不变。
     */
    private fun readCursorRect(din: DataInputStream, rw: Int, rh: Int, leading: Int) {
        if (leading > 0) skipFully(din, leading.toLong())
        if (rw <= 0 || rh <= 0) return
        val countLong = rw.toLong() * rh.toLong()
        if (countLong > MAX_RECT_PIXELS) throw IOException("光标过大: ${rw}x${rh}")
        // v1.29 / 3e：光标像素字节数随协商 bpp 变化（16bpp=2 / 32bpp=4）
        skipFully(din, countLong * bytesPerPixel.toLong())
        val maskRow = (rw + 7) / 8
        skipFully(din, maskRow.toLong() * rh)
    }

    private fun resizeFramebuffer(w: Int, h: Int) {
        if (w <= 0 || h <= 0 || w > MAX_FB_SIDE || h > MAX_FB_SIDE) {
            throw IOException("帧缓冲尺寸异常: ${w}x${h}")
        }
        if (w == width && h == height && framebuffer != null) return
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setHasAlpha(false)
        framebuffer = bmp
        width = w
        height = h
    }

    private fun ensureBuffers(pixelCount: Int) {
        if (pixelInts.size < pixelCount) {
            pixelInts = IntArray(pixelCount)
            // v1.29 / 3c：pixelBytes 按 bpp 分配（16bpp=2 / 32bpp=4），pixelInts 仍 IntArray 不变
            pixelBytes = ByteArray(pixelCount * bytesPerPixel)
        }
    }

    private fun readLength(din: DataInputStream): Int {
        val len = din.readInt()
        if (len < 0 || len > MAX_TEXT) throw IOException("文本长度异常: $len")
        return len
    }

    private fun readText(din: DataInputStream, len: Int): String {
        if (len <= 0) return ""
        val b = ByteArray(len)
        din.readFully(b)
        return String(b, Charsets.UTF_8)
    }

    private fun skipFully(din: DataInputStream, n: Long) {
        var left = n
        val buf = scratch
        while (left > 0) {
            val chunk = min(left, buf.size.toLong()).toInt()
            din.readFully(buf, 0, chunk)
            left -= chunk
        }
    }
}
