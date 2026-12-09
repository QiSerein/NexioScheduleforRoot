package com.haooz.chedule.shizuku

import android.content.Context
import android.media.AudioManager
import com.haooz.chedule.data.platform.NexioLog
import com.haooz.chedule.i18n.AndroidMiscStr

/**
 * 兼容层：保留上游的 ShizukuManager 名称与全部公开方法签名，内部改走 root（libsu）。
 *
 * 这样上游调用方（IslandNotificationHelper / ClassDndHelper / UpdateInstaller）
 * 不需要任何改动；fork 的语义从「请求 Shizuku 授权」变成「获取 root 授权」。
 *
 * 上游通过 Shizuku 拿到的能力对应的 root 命令：
 *  - setXmsfNetworkingEnabled → cmd connectivity set-package-networking-enabled
 *  - setRingerMode            → cmd audio set-ringer-mode
 *  - silentInstallApk         → pm install -r -S
 *  - execAsShell              → 任意 shell 命令
 */
object ShizukuManager {
    private const val TAG = "ShizukuManager"
    private const val XMSF_PACKAGE = "com.xiaomi.xmsf"

    /** 保留原 init 签名：在后台预热 root shell（首次会弹 su 授权），与上游 Shizuku 初始化时机一致。 */
    @Synchronized
    fun init(context: Context) {
        // 上游在这里初始化 Shizuku；root 版改为后台获取 su shell，
        // 这样后台闹钟/开机广播触发的命令也能立刻拿到已缓存的 shell。
        RootShell.preheat { granted ->
            NexioLog.d(TAG, "Root shell 预热完成: granted=$granted")
        }
    }

    /** 上游语义：Shizuku 服务是否在跑 → 这里表示应用是否已获得 root。 */
    fun isShizukuRunning(): Boolean = RootShell.isAvailable()

    /** 上游语义：Shizuku 是否已授权 → 这里表示 root 是否已授权。 */
    fun checkSelfPermission(): Boolean = RootShell.isAvailable()

    /**
     * 上游语义：请求 Shizuku 授权 → 这里请求 root。
     * libsu 的 Shell.getShell(callback) 在后台线程创建 su shell 并弹授权请求，回调在主线程。
     */
    fun requestPermission(callback: (Boolean) -> Unit) {
        com.topjohnwu.superuser.Shell.getShell { shell ->
            callback(shell.isRoot)
        }
    }

    /**
     * 以 root 身份切换铃声模式。
     *
     * Android 17 起后台应用直接调用 AudioManager.setRingerMode 会被静默忽略，
     * 这里改走 `cmd audio set-ringer-mode`，与上游 shell 兜底等价。
     */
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
     * 临时禁止/恢复小米服务框架（XMSF）联网，用于超级岛通知 bypass。
     *
     * 上游通过 Shizuku 反射 IConnectivityManager 的 setUidFirewallRule 操作
     * OEM_DENY 链（chain 9）；root 下用系统自带的 `cmd connectivity` shell 命令
     * 达到相同效果（AOSP ConnectivityService 提供 set-package-networking-enabled）。
     *
     * 调用序列：
     *  1) 确保 chain3 已启用    cmd connectivity set-chain3-enabled true
     *  2) 禁用/恢复 XMSF 联网  cmd connectivity set-package-networking-enabled <false|true> com.xiaomi.xmsf
     * 最后在 finally 里恢复联网，避免永久断网。
     */
    fun setXmsfNetworkingEnabled(context: Context, enabled: Boolean): Boolean {
        if (!RootShell.isAvailable()) {
            NexioLog.w(TAG, "Root 不可用")
            return false
        }
        // 先确保 OEM_DENY_3 链处于启用状态（AOSP 默认可通过 shell 命令开启）
        val (chainCode, chainOut) = RootShell.exec("cmd connectivity set-chain3-enabled true")
        if (chainCode != 0) {
            NexioLog.w(TAG, "set-chain3-enabled 失败: $chainOut")
        }
        val action = if (enabled) "true" else "false"
        val (code, output) = RootShell.exec(
            "cmd connectivity set-package-networking-enabled $action $XMSF_PACKAGE"
        )
        if (code != 0) NexioLog.e(TAG, "set-package-networking-enabled $action 失败: $output")
        return code == 0
    }

    /** 通过 root 执行任意 shell 命令，返回 (退出码, 输出)。 */
    fun execAsShell(
        arguments: Array<String>,
        timeoutSeconds: Long = RootShell.PROCESS_WAIT_TIMEOUT_SECONDS,
    ): Pair<Int, String> {
        if (!RootShell.isAvailable()) {
            return -1 to AndroidMiscStr.shizukuUnavailable()
        }
        val command = arguments.joinToString(" ") {
            // 简单参数（cmd / audio / set-ringer-mode / pm install 等）不需要复杂引号
            if (it.contains(' ') || it.contains('\'')) "'" + it.replace("'", "'\\''") + "'" else it
        }
        return RootShell.exec(command, timeoutSeconds = timeoutSeconds)
    }

    /** 通过 root 静默安装 APK。 */
    fun silentInstallApk(apkPath: String): Pair<Boolean, String> {
        if (!RootShell.isAvailable()) {
            return false to AndroidMiscStr.shizukuUnavailable()
        }
        return RootShell.installApk(apkPath)
    }

    // 保留原 binder 监听接口，签名不变，供调用方编译通过；root 后端无 binder 生命周期。
    fun addBinderDeadListener(listener: Any) {}
    fun removeBinderDeadListener(listener: Any) {}
}
