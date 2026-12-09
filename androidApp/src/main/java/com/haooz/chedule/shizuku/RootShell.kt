package com.haooz.chedule.shizuku

import com.haooz.chedule.data.platform.NexioLog
import com.topjohnwu.superuser.Shell
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Root 命令执行后端（libsu）—— 性能优化版。
 *
 * 相比旧版的改动：
 *  1) 去掉 init() 预热：不再常驻 su 进程，改为首次真正需要时惰性创建（省电关键）
 *  2) isAvailable() 缓存结果：刷新链/对账反复调用时不再每次查 PATH
 *  3) 去掉 `timeout Ns sh -c '...'` 包装：每命令少 fork 两次进程
 *  4) 用 enqueue()+Future.get(timeout) 实现真正的命令超时
 */
object RootShell {
    private const val TAG = "RootShell"
    const val PROCESS_WAIT_TIMEOUT_SECONDS = 60L
    const val RINGER_WAIT_TIMEOUT_SECONDS = 3L

    /** 缓存 root 判定；只在第一次真正需要时计算。false 不缓存，因为可能是 shell 尚未就绪。 */
    @Volatile
    private var cachedAvailable: Boolean? = null

    /** 非阻塞；不触发 su 创建。 */
    fun isAvailable(): Boolean {
        cachedAvailable?.let { return it }
        val result = try {
            Shell.getCachedShell()?.isRoot == true ||
                Shell.isAppGrantedRoot() == true
        } catch (e: Throwable) {
            NexioLog.d(TAG, "root 判定失败: ${e.message}", e)
            false
        }
        if (result) cachedAvailable = true
        return result
    }

    /** 不再预热；保留方法签名避免调用方改动。 */
    fun preheat(callback: ((Boolean) -> Unit)? = null) {
        callback?.invoke(isAvailable())
    }

    /**
     * 阻塞获取 root shell，仅在 IO 线程调用。
     * 首次调用会创建 su 进程；之后 libsu 会复用缓存的主 shell。
     */
    private fun rootShell(): Shell? = try {
        Shell.getShell().takeIf { it.isRoot }
    } catch (e: Throwable) {
        NexioLog.d(TAG, "获取 root shell 失败: ${e.message}", e)
        null
    }

    /** 执行命令；无额外 fork，单条命令直接交给 root shell。 */
    fun exec(
        vararg commands: String,
        timeoutSeconds: Long = PROCESS_WAIT_TIMEOUT_SECONDS,
    ): Pair<Int, String> {
        if (commands.isEmpty()) return 0 to ""
        val shell = rootShell() ?: return -1 to "root unavailable"
        val stdout = mutableListOf<String>()
        val stderr = mutableListOf<String>()
        return try {
            val future = shell.newJob()
                .add(*commands)
                .to(stdout, stderr)
                .enqueue()
            val result = future.get(timeoutSeconds, TimeUnit.SECONDS)
            val output = (stdout + stderr).joinToString("\n").trim()
            result.code to output
        } catch (e: Throwable) {
            NexioLog.e(TAG, "root 命令执行失败: ${commands.joinToString(" ")}", e)
            -1 to (e.message ?: "root exec error")
        }
    }

    /**
     * 静默安装：用 Job.add(InputStream) 把 APK 字节流喂给 pm 的 stdin。
     */
    fun installApk(apkPath: String): Pair<Boolean, String> {
        val shell = rootShell() ?: return false to "root unavailable"
        val file = File(apkPath)
        if (!file.exists()) return false to "APK 不存在: $apkPath"
        return try {
            val stdout = mutableListOf<String>()
            val stderr = mutableListOf<String>()
            val result = shell.newJob()
                .add("pm install -r -S ${file.length()}")
                .add(file.inputStream())
                .to(stdout, stderr)
                .exec()
            val output = (stdout + stderr).joinToString("\n").trim()
            val ok = result.isSuccess && output.contains("Success", ignoreCase = true)
            ok to (if (ok) "静默安装成功" else "exit=${result.code}, ${output.take(300)}")
        } catch (e: Throwable) {
            NexioLog.e(TAG, "root 静默安装失败", e)
            false to (e.message ?: "root install error")
        }
    }
}
