package com.elleng.openwithotherbrowser.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.elleng.openwithotherbrowser.R

/**
 * 透明中转页：负责在「下载完成」通知被点击后打开下载好的文件。
 *
 * 对安装包（apk/apkm/xapk/apks）会增加一层校验：
 * - 若本应用尚未获得「安装未知应用」权限（[android.content.pm.PackageManager.canRequestPackageInstalls]），
 *   先 Toast 提示，并跳转到系统「安装未知应用」授权页（[Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES]）。
 * - 用户在设置页授权返回后，立即自动重试打开安装包。
 * - 整个过程中「下载完成」通知始终保留，用户也可再次点击重试。
 *
 * 非安装包（pdf/图片等）直接打开，不触发上述校验。
 */
class ApkInstallActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_URI = "apk_uri"
        const val EXTRA_MIME = "apk_mime"
        private val INSTALLABLE_EXT = setOf("apk", "apkm", "xapk", "apks")
    }

    private var pendingUri: Uri? = null
    private var pendingMime: String? = null

    private val unknownSourcesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        // 用户从设置页返回：若已获得授权则立即重试打开安装包
        val uri = pendingUri
        if (uri != null && (!isInstallable(pendingMime, uri) || canInstall())) {
            launchInstaller(uri, pendingMime)
        }
        // 无论授权与否都结束本透明页；通知始终保留，可再次点击重试
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        pendingUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_URI, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_URI)
        }
        pendingMime = intent?.getStringExtra(EXTRA_MIME)
        val uri = pendingUri
        if (uri == null) {
            finish()
            return
        }
        tryInstallOrRequest(uri)
    }

    private fun tryInstallOrRequest(uri: Uri) {
        if (isInstallable(pendingMime, uri) && !canInstall()) {
            Toast.makeText(this, R.string.apk_install_need_permission, Toast.LENGTH_LONG).show()
            // 跳转到本应用的「安装未知应用」系统设置页等待用户授权
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                data = Uri.parse("package:$packageName")
            }
            unknownSourcesLauncher.launch(intent)
        } else {
            launchInstaller(uri, pendingMime)
            finish()
        }
    }

    /** 是否为可安装包（按 mime 或传入 URI 的末段扩展名判断，不再读成员变量） */
    private fun isInstallable(mime: String?, uri: Uri?): Boolean {
        val m = (mime ?: "").lowercase()
        if (m.contains("package-archive") || m.contains("apk")) return true
        val ext = uri?.lastPathSegment?.substringAfterLast('.', "")?.lowercase().orEmpty()
        return ext in INSTALLABLE_EXT
    }

    private fun canInstall(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            packageManager.canRequestPackageInstalls()
        } else true

    private fun launchInstaller(uri: Uri, mime: String?) {
        val type = mime ?: "application/vnd.android.package-archive"
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, type)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(installIntent)
        } catch (e: ActivityNotFoundException) {
            // 设备上没有任何 Activity 能安装 / 打开该文件
            android.util.Log.w("ApkInstallActivity", "no installer for $uri", e)
            Toast.makeText(this, R.string.apk_install_failed, Toast.LENGTH_LONG).show()
        } catch (e: SecurityException) {
            // 授权中途被收回等
            android.util.Log.w("ApkInstallActivity", "install blocked for $uri", e)
            Toast.makeText(this, R.string.apk_install_failed, Toast.LENGTH_LONG).show()
        }
    }
}
