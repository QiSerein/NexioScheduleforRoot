package com.haooz.chedule.shizuku

import android.content.Context
import android.media.AudioManager
import com.haooz.chedule.data.platform.NexioLog
import com.haooz.chedule.i18n.AndroidMiscStr
import com.haooz.chedule.ui.utils.ApiCompat
import java.io.File

object ShizukuManager {
    private const val TAG = "ShizukuManager"
    private const val XMSF_PACKAGE = "com.xiaomi.xmsf"

    /** 缓存 chain3 是否已启用，避免每次发岛通知都重复执行 set-chain3-enabled。 */
    @Volatile
    private var chain3Enabled = false

    @Volatile
    private var initialized = false

    /** Application.onCreate 调用：后台创建 root shell 并缓存授权结果。 */
    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        initialized = true
        RootShell.preheat { granted ->
            NexioLog.d(TAG, "root 预热完成: granted=$granted")
        }
    }

    fun isShizukuRunning(): Boolean = RootShell.isAvailable()
    fun checkSelfPermission(): Boolean = RootShell.isAvailable()

    fun requestPermission(callback: (Boolean) -> Unit) {
        RootShell.requestPermission(callback)
    }

    fun setRingerMode(ringerMode: Int): Boolean {
        val arg = when (ringerMode) {
            AudioManager.RINGER_MODE_NORMAL -> "NORMAL"
            AudioManager.RINGER_MODE_SILENT -> "SILENT"
            AudioManager.RINGER_MODE_VIBRATE -> "VIBRATE"
            else -> return false
        }
        val (code, output) = execAsShell(
            arrayOf("cmd", "audio", "set-ringer-mode", arg),
            RootShell.RINGER_WAIT_TIMEOUT_SECONDS,
        )
        if (code != 0) NexioLog.w(TAG, "set-ringer-mode $arg failed: exit=$code, $output")
        return code == 0
    }

    /**
     * 临时禁止/恢复 XMSF 联网。
     * 只在第一次调用时执行 set-chain3-enabled true，之后缓存，每次仅 1 条命令。
     */
    fun setXmsfNetworkingEnabled(context: Context, enabled: Boolean): Boolean {
        if (!RootShell.isAvailable()) return false
        if (!chain3Enabled) {
            val (chainCode, chainOut) = RootShell.exec("cmd connectivity set-chain3-enabled true")
            if (chainCode == 0) chain3Enabled = true
            else NexioLog.w(TAG, "set-chain3-enabled 失败: $chainOut")
        }
        val action = if (enabled) "true" else "false"
        val (code, output) = RootShell.exec(
            "cmd connectivity set-package-networking-enabled $action $XMSF_PACKAGE"
        )
        if (code != 0) NexioLog.e(TAG, "set-package-networking-enabled $action 失败: $output")
        return code == 0
    }

    fun execAsShell(
        arguments: Array<String>,
        timeoutSeconds: Long = RootShell.PROCESS_WAIT_TIMEOUT_SECONDS,
    ): Pair<Int, String> {
        // 不能先查 RootShell.isAvailable()：后台闹钟冷启动进程时 shell 还在异步预热，
        // 这时 isAvailable() 会立即返回 false，导致带 root 兜底的命令直接失败、只能回前台重试。
        // RootShell.exec 会阻塞等待 Shell.getShell()（应由后台线程调用），并在拿到非 root shell 时返回失败。
        return RootShell.exec(*arguments, timeoutSeconds = timeoutSeconds)
    }

    fun silentInstallApk(context: Context, apkPath: String): Pair<Boolean, String> {
        if (!RootShell.isAvailable()) return false to AndroidMiscStr.shizukuUnavailable()
        val file = File(apkPath)
        if (!file.exists()) return false to AndroidMiscStr.apkNotFoundN(apkPath)
        val (ok, message) = RootShell.installApk(apkPath)
        if (ok) return true to message
        // 自更新时系统可能在安装提交后立刻杀进程，pm 的退出码/输出拿不到；
        // 不能据此判定失败而回退系统安装器（那会因已是最新版本报安装失败）。
        if (isApkVersionInstalled(context, file)) {
            NexioLog.w(TAG, "silentInstallApk reported error but package is already updated: $message")
            return true to AndroidMiscStr.silentInstallSuccess()
        }
        return false to message
    }

    /** 已安装版本号是否已达到 [apkFile] 的版本（判定静默安装是否真的落地）。 */
    private fun isApkVersionInstalled(context: Context, apkFile: File): Boolean = try {
        val pm = context.packageManager
        val installed = pm.getPackageInfo(context.packageName, 0)
        val archive = pm.getPackageArchiveInfo(apkFile.absolutePath, 0)
        archive != null &&
            archive.packageName == context.packageName &&
            ApiCompat.longVersionCode(installed) >= ApiCompat.longVersionCode(archive)
    } catch (_: Exception) {
        false
    }

    fun addBinderDeadListener(listener: Any) {}
    fun removeBinderDeadListener(listener: Any) {}
}
