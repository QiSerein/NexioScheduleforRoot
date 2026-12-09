package com.haooz.chedule.shizuku

import com.haooz.chedule.data.platform.NexioLog
import com.topjohnwu.superuser.Shell
import java.io.File
import java.util.concurrent.TimeUnit

object RootShell {
    private const val TAG = "RootShell"
    const val PROCESS_WAIT_TIMEOUT_SECONDS = 60L
    const val RINGER_WAIT_TIMEOUT_SECONDS = 3L

    /** 已确认拿到 root 时缓存为 true；false 不长期缓存，便于授权后立刻生效。 */
    @Volatile
    private var cachedAvailable: Boolean? = null

    @Volatile
    private var preheating = false

    /**
     * 非阻塞查询 root 状态。
     *
     * shell 尚未创建时会顺带触发一次后台预热，本次仍返回 false，
     * 授权完成后再次查询即为 true。
     */
    fun isAvailable(): Boolean {
        if (cachedAvailable == true) return true
        val cached = runCatching { Shell.getCachedShell() }.getOrNull()
        if (cached != null) {
            val root = cached.isRoot
            cachedAvailable = root
            return root
        }
        ensureShell()
        return cachedAvailable == true
    }

    /** 后台创建 root shell（幂等）。 */
    private fun ensureShell(callback: ((Boolean) -> Unit)? = null) {
        if (preheating) return
        preheating = true
        Shell.getShell { shell ->
            val root = shell.isRoot
            cachedAvailable = root
            preheating = false
            NexioLog.d(TAG, "root shell 就绪: isRoot=$root")
            callback?.invoke(root)
        }
    }

    /** 预热：真正创建 root shell（首次会弹 su 授权）。 */
    fun preheat(callback: ((Boolean) -> Unit)? = null) {
        if (cachedAvailable == true) {
            callback?.invoke(true)
            return
        }
        ensureShell(callback)
    }

    /**
     * 请求 root 授权。
     *
     * 首次授权被拒时 libsu 会缓存一个非 root 的 sh shell，必须关掉才能重建，
     * 否则用户后续在 root 管理器里给了权限也不会生效。
     */
    fun requestPermission(callback: (Boolean) -> Unit) {
        Thread {
            val cached = runCatching { Shell.getCachedShell() }.getOrNull()
            if (cached != null && !cached.isRoot) {
                runCatching { cached.close() }
                cachedAvailable = null
            }
            // 回调由 libsu 切回主线程
            Shell.getShell { shell ->
                val root = shell.isRoot
                cachedAvailable = root
                NexioLog.d(TAG, "requestPermission 结果: isRoot=$root")
                callback(root)
            }
        }.apply {
            isDaemon = true
            name = "root-request"
        }.start()
    }

    /** 阻塞获取 root shell，仅 IO 线程调用。 */
    private fun rootShell(): Shell? = try {
        Shell.getShell().takeIf { it.isRoot }
    } catch (e: Throwable) {
        NexioLog.d(TAG, "获取 root shell 失败: ${e.message}", e)
        null
    }

    /** 执行命令；单条命令直接交给 root shell，不再额外 fork。 */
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

    /** 静默安装：用 Job.add(InputStream) 把 APK 字节流喂给 pm 的 stdin。 */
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
