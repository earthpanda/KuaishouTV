package com.dongpiandi.kuaishoutv.updater

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.util.Log
import android.widget.ProgressBar
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 自更新流程：检查 update.json → 弹窗 → OkHttp 下载（带进度）→ 校验 → 安装。
 * 只依赖工程已有的 OkHttp，不引入新依赖。
 */
object AppUpdater {

    private const val TAG = "KuaishouUpdate"

    private fun currentCode(context: Context): Long {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        return if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    }

    private fun currentName(context: Context): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()

    /**
     * 手动检查更新（设置页「检查更新」按钮）。
     * @param onStatus 用于把「已是最新 / 检查失败」等原因回传给界面显示。
     */
    fun checkManually(activity: Activity, scope: CoroutineScope, onStatus: (String) -> Unit): Job =
        scope.launch {
            onStatus("正在检查更新…")
            try {
                val release = withContext(Dispatchers.IO) {
                    ReleaseSource.check(currentCode = currentCode(activity))
                }
                if (release == null) {
                    Log.i(TAG, "check: up to date current=${currentName(activity)}")
                    onStatus("已是最新版本（${currentName(activity)}）")
                    return@launch
                }
                Log.i(TAG, "check: found ${release.versionName} (${release.versionCode})")
                onStatus("发现新版本 ${release.versionName}")
                prompt(activity, scope, release, onStatus)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "check failed: ${error.javaClass.simpleName} ${error.message}")
                onStatus("检查更新失败：${error.message ?: "网络异常"}")
            }
        }

    /** 调试/自动化用：发现新版本后不弹窗，直接下载安装（与手动路径共用下载与校验实现）。 */
    fun checkAndInstallDirectly(activity: Activity, scope: CoroutineScope, onStatus: (String) -> Unit): Job =
        scope.launch {
            onStatus("正在检查更新…")
            try {
                val release = withContext(Dispatchers.IO) {
                    ReleaseSource.check(currentCode = currentCode(activity))
                }
                if (release == null) {
                    onStatus("已是最新版本（${currentName(activity)}）")
                    return@launch
                }
                onStatus("发现新版本 ${release.versionName}")
                downloadAndInstall(activity, scope, release, onStatus)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "direct update failed: ${error.message}")
                onStatus("更新失败：${error.message ?: "异常"}")
            }
        }

    private fun prompt(
        activity: Activity,
        scope: CoroutineScope,
        release: AvailableRelease,
        onStatus: (String) -> Unit,
    ) {
        AlertDialog.Builder(activity)
            .setTitle("发现新版本 ${release.versionName}")
            .setMessage(
                "当前版本：${currentName(activity)}\n" +
                    "新版本：${release.versionName}（${release.size / 1024 / 1024} MB）"
            )
            .setPositiveButton("立即更新") { _, _ -> downloadAndInstall(activity, scope, release, onStatus) }
            .setNegativeButton("稍后", null)
            .show()
    }

    private fun downloadAndInstall(
        activity: Activity,
        scope: CoroutineScope,
        release: AvailableRelease,
        onStatus: (String) -> Unit,
    ) {
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("正在下载 ${release.versionName}")
            .setView(progressBar)
            .setCancelable(true)
            .create()

        var lastBytes = 0L
        var lastAt = 0L
        val job = scope.launch {
            try {
                val file: File = UpdateDownloader.download(activity, release) { written, total ->
                    val percent = if (total > 0) ((written * 100) / total).toInt() else 0
                    val now = System.currentTimeMillis()
                    var speedText = ""
                    if (lastAt > 0 && now > lastAt && written >= lastBytes) {
                        val kbps = (written - lastBytes) * 1000 / (now - lastAt) / 1024
                        if (kbps > 0) speedText = " \u00b7 ${kbps} KB/s"
                    }
                    lastBytes = written
                    lastAt = now
                    activity.runOnUiThread {
                        progressBar.progress = percent
                        onStatus("\u6b63\u5728\u4e0b\u8f7d ${percent}%${speedText}")
                    }
                }
                activity.runOnUiThread { if (dialog.isShowing) dialog.dismiss() }
                onStatus("下载完成，准备安装")
                Log.i(TAG, "download ok size=${file.length()}")
                install(activity, file, onStatus)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                activity.runOnUiThread { if (dialog.isShowing) dialog.dismiss() }
                Log.w(TAG, "download failed: ${error.message}")
                onStatus("更新失败：${error.message ?: "下载异常"}")
            }
        }
        dialog.setOnDismissListener { if (job.isActive) job.cancel() }
        dialog.show()
    }

    private fun install(activity: Activity, file: File, onStatus: (String) -> Unit) {
        if (!UpdateInstaller.ensurePermission(activity)) {
            onStatus("请允许本应用安装应用后重试")
            return
        }
        UpdateInstaller.install(activity, file)
        onStatus("已调用系统安装器")
    }
}