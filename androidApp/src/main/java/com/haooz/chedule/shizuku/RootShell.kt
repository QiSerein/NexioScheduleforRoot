package com.haooz.chedule.shizuku

import com.haooz.chedule.data.platform.NexioLog
import com.topjohnwu.superuser.Shell
import java.io.File

/**
 * Root 命令执行后端（libsu）。
 *
 * 整个 fork 只依赖本对象执行 su 命令；对外保持与上游 ShizukuManager 相同的
 * “是否可用 / 是否已授权” 语义，这样调用方（超级岛、上课勿扰、静默安装）无需改动接口。
 *
 * libsu 的主 shell 由 [preheat]（ShizukuManager.init）在后台预热；命令执行侧
 * 再按需 [rootShell] 获取，保证后台闹钟链路拿到的是已就绪的 root shell。
 */
object RootShell {
    private const val TAG = "RootShell"

    /** 与上游一致：shell 命令等待上限（秒）。 */
    const val PROCESS_WAIT_TIMEOUT_SECONDS = 60L

    /** 切铃声走后台闹钟链路，卡住比失败更糟。 */
    const val RINGER_WAIT_TIMEOUT_SECONDS = 3L

    /**
     * 是否已经拿到 root shell（非阻塞）。
     *
     * 这个函数会被 UI 线程调用（超级岛测试按钮、更新安装入口），而 libsu 的
     * Shell.getShell() 会阻塞等待 su 授权弹窗，绝不能在 UI 线程调用。
     * root shell 由 [preheat] 或 [requestPermission] 在后台创建并缓存。
     */
    fun isAvailable(): Boolean = try {
        Shell.getCachedShell()?.isRoot == true ||
            // 设备已 root（Magisk/KernelSU 会放置 su），只是主 shell 还没在后台创建完
            Shell.isAppGrantedRoot() == true
    } catch (e: Throwable) {
        NexioLog.d(TAG, "Root shell 不可用: ${e.message}", e)
        false
    }

    /**
     * 在后台预热 root shell（首次会弹 su 授权）。
     * 由 ShizukuManager.init() 调用；回调在主线程。
     */
    fun preheat(callback: ((Boolean) -> Unit)? = null) {
        Shell.getShell { shell -> callback?.invoke(shell.isRoot) }
    }

    /** 阻塞获取 root shell；只允许在 IO 线程调用。 */
    private fun rootShell(): Shell? = try {
        Shell.getShell().takeIf { it.isRoot }
    } catch (e: Throwable) {
        NexioLog.d(TAG, "获取 root shell 失败: ${e.message}", e)
        null
    }

    /**
     * 通过 root shell 执行命令。
     *
     * @param commands 命令（不含 su 前缀，libsu 已在 root shell 中）
     * @param timeoutSeconds 超时；用 `timeout` 命令限制每条命令的执行时间。
     * @return Pair(退出码, 合并后的 stdout+stderr)。退出码 -1 表示 root 不可用或执行异常。
     */
    fun exec(
        vararg commands: String,
        timeoutSeconds: Long = PROCESS_WAIT_TIMEOUT_SECONDS,
    ): Pair<Int, String> {
        val shell = rootShell() ?: return -1 to "root unavailable"
        return try {
            val wrapped = commands.map { cmd ->
                "timeout ${timeoutSeconds}s sh -c ${shellQuote(cmd)}"
            }
            val stdout = mutableListOf<String>()
            val stderr = mutableListOf<String>()
            val result = shell.newJob().add(*wrapped.toTypedArray()).to(stdout, stderr).exec()
            val output = (stdout + stderr).joinToString("\n").trim()
            result.code to output
        } catch (e: Throwable) {
            NexioLog.e(TAG, "Root 命令执行失败", e)
            -1 to (e.message ?: "root exec error")
        }
    }

    /**
     * 通过 root 静默安装 APK（等效 `pm install -r`）。
     *
     * 采用 libsu 的 Job.add(InputStream) 把 APK 字节流直接喂给 pm 的 stdin，
     * 避免 shell 读不到 App 私有目录，也不需要把整包写进命令行。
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
            NexioLog.e(TAG, "Root 静默安装失败", e)
            false to (e.message ?: "root install error")
        }
    }

    private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"
}
