package dev.scenelite.monitor

import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 常驻 su 会话（Magisk / KernelSU / APatch 通用）。
 * 所有命令串行执行；超时会关闭会话，下次自动重开。
 */
object RootShell {
    private const val EOF = "\u0000EOF"
    private var proc: Process? = null
    private var stdin: OutputStream? = null
    private var queue: LinkedBlockingQueue<String>? = null
    private var failUntil = 0L

    /** null = 未检测；true = 已获得 root；false = 失败 */
    @Volatile var ok: Boolean? = null
        private set

    private fun alive(): Boolean = proc?.isAlive == true

    @Synchronized
    private fun open(): Boolean {
        if (alive()) return true
        close()
        if (System.currentTimeMillis() < failUntil) return false
        return try {
            val p = ProcessBuilder("su").redirectErrorStream(true).start()
            val q = LinkedBlockingQueue<String>()
            Thread({
                try {
                    p.inputStream.bufferedReader().forEachLine { q.put(it) }
                } catch (_: Exception) {
                }
                q.put(EOF)
            }, "root-shell-reader").apply { isDaemon = true; start() }
            proc = p
            stdin = p.outputStream
            queue = q
            true
        } catch (_: Exception) {
            failUntil = System.currentTimeMillis() + 8000
            ok = false
            false
        }
    }

    @Synchronized
    fun close() {
        try { stdin?.close() } catch (_: Exception) {}
        try { proc?.destroy() } catch (_: Exception) {}
        proc = null; stdin = null; queue = null
    }

    /** 执行一段 shell，返回 stdout+stderr；失败/无 root/超时返回 null。 */
    @Synchronized
    fun run(cmd: String, timeoutMs: Long = 5000): String? {
        val fresh = !alive()
        if (!open()) return null
        val q = queue ?: return null
        val out = stdin ?: return null
        val marker = "__SL_END_" + System.nanoTime() + "__"
        try {
            out.write((cmd + "\necho\necho " + marker + "\n").toByteArray())
            out.flush()
        } catch (_: Exception) {
            fail(); return null
        }
        // 第一次启动 su 时，管理器可能弹出授权对话框，给更长时间
        val deadline = System.currentTimeMillis() + (if (fresh) maxOf(timeoutMs, 30000L) else timeoutMs)
        val sb = StringBuilder()
        while (true) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) { fail(); return null }
            val line = q.poll(left, TimeUnit.MILLISECONDS)
            if (line == null || line == EOF) { fail(); return null }
            if (line.contains(marker)) break
            sb.append(line).append('\n')
        }
        ok = true
        return sb.toString()
    }

    private fun fail() {
        close()
        failUntil = System.currentTimeMillis() + 8000
        ok = false
    }

    /** 重新检测 root。 */
    fun check(): Boolean {
        failUntil = 0
        val r = run("id", 30000)
        return r?.contains("uid=0") == true
    }
}
