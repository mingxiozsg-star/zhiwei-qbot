package com.zhiwei.qbot.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import com.zhiwei.qbot.net.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 内置更新。
 *
 * 为什么自己写而不接第三方更新库：
 * 1. 这个应用的更新源只有一个——自家 GitHub Release，不需要通用方案；
 * 2. 分发渠道不受应用商店约束，能直接装 APK，不需要跳浏览器；
 * 3. 换签名就等于换应用，所以必须校验「同一签名」才能装，这条外部库不管。
 *
 * 关键约束：**签名校验**。
 * 下载完先比对新旧包的签名证书 SHA-256，不一致直接拒绝安装并提示去手动下载。
 * 否则一旦有人把伪造的包塞进下载目录、或者我们误换了签名，用户装机就会签名冲突，
 * 除了卸载重装没有第二条路，数据全丢。
 */
object Updater {

    /** GitHub API 的 latest release。用 api.github.com 而不是 releases/latest 重定向，拿到的字段更全 */
    private const val API_LATEST = "https://api.github.com/repos/mingxiozsg-star/zhiwei-qbot/releases/latest"

    /** 下载缓存的更新包，放外置私有目录，不占内部空间也不怕被清缓存 */
    private const val APK_NAME = "update-qbot.apk"

    data class Release(
        val tag: String = "",
        val version: String = "",
        val notes: String = "",
        val apkUrl: String = "",
        val sizeBytes: Long = 0L,
        val htmlUrl: String = ""
    )

    sealed interface Status {
        data object Idle : Status
        data object Checking : Status
        data class UpToDate(val current: String) : Status
        data class Available(val release: Release) : Status
        data class Downloading(val release: Release, val progress: Float, val done: Long, val total: Long) : Status
        data class Ready(val release: Release, val apk: File) : Status
        data class Failed(val message: String) : Status
    }

    private val _status = MutableStateFlow<Status>(Status.Idle)
    val status: StateFlow<Status> = _status

    private val busy = AtomicBoolean(false)

    fun apkFile(context: Context): File {
        val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "update")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, APK_NAME)
    }

    /** 已下载且可安装的包（进程重启后仍可续用，不用重复下载） */
    fun cachedApk(context: Context): File? = apkFile(context).takeIf { it.exists() && it.length() > 1024 * 100 }

    fun currentVersion(context: Context): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull() ?: AppInfo.VERSION

    private fun currentCode(context: Context): Long = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
        else @Suppress("DEPRECATION") info.versionCode.toLong()
    }.getOrDefault(0L)

    /** 只比数字段落，字符串比较会把 1.10.0 判成小于 1.9.0 */
    private fun compareVersion(a: String, b: String): Int {
        val pa = a.trim().removePrefix("v").split('.', '-', '+')
        val pb = b.trim().removePrefix("v").split('.', '-', '+')
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrNull(i)?.filter { it.isDigit() }?.toIntOrNull() ?: 0
            val y = pb.getOrNull(i)?.filter { it.isDigit() }?.toIntOrNull() ?: 0
            if (x != y) return x.compareTo(y)
        }
        return 0
    }

    /**
     * 查最新版。网络不通、GitHub 限流都算正常情况：
     * 更新只是锦上添花，绝不能因为它失败就打扰用户，所以失败一律静默。
     */
    suspend fun check(context: Context, silent: Boolean = true): Status = withContext(Dispatchers.IO) {
        if (!busy.compareAndSet(false, true)) return@withContext _status.value
        try {
            _status.value = Status.Checking
            val text = Http.get(
                API_LATEST,
                headers = mapOf(
                    "Accept" to "application/vnd.github+json",
                    "User-Agent" to AppInfo.USER_AGENT
                ),
                timeoutSec = 15,
                retries = 2
            )
            val json = JSONObject(text)
            val tag = json.optString("tag_name").orEmpty()
            val notes = json.optString("body").orEmpty()
            val html = json.optString("html_url").orEmpty()
            var apkUrl = ""
            var size = 0L
            val assets = json.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val name = a.optString("name")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        apkUrl = a.optString("browser_download_url")
                        size = a.optLong("size")
                        break
                    }
                }
            }
            val version = tag.removePrefix("v")
            val rel = Release(tag, version, notes, apkUrl, size, html)
            val current = currentVersion(context)
            val newer = compareVersion(version, current) > 0
            val status = if (newer) Status.Available(rel) else Status.UpToDate(current)
            _status.value = status
            Logs.i(if (newer) "发现新版本 $version（当前 $current）" else "已是最新版本 $current")
            status
        } catch (e: Exception) {
            val msg = e.message ?: "检查更新失败"
            if (!silent) Logs.w("检查更新失败：$msg")
            _status.value = Status.Failed(msg)
            Status.Failed(msg)
        } finally {
            busy.set(false)
        }
    }

    /**
     * 下载更新包。
     * 直接写文件流而不是先读进内存：APK 有 8MB 以上，低端机读进 ByteArray 会掉一大片可用堆。
     */
    suspend fun download(context: Context, release: Release): Status = withContext(Dispatchers.IO) {
        if (!busy.compareAndSet(false, true)) return@withContext _status.value
        val target = apkFile(context)
        var tmp: File? = null
        try {
            if (release.apkUrl.isBlank()) {
                _status.value = Status.Failed("这个版本没有提供 APK 附件")
                return@withContext _status.value
            }
            tmp = File(target.parentFile, "$APK_NAME.part")
            if (tmp.exists()) tmp.delete()

            val req = okhttp3.Request.Builder()
                .url(release.apkUrl)
                .header("User-Agent", AppInfo.USER_AGENT)
                .header("Accept", "application/octet-stream")
                .build()

            var total = release.sizeBytes
            withContext(Dispatchers.IO) {
                com.zhiwei.qbot.net.Http.client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("下载失败 HTTP ${resp.code}")
                    val body = resp.body ?: throw IllegalStateException("下载内容为空")
                    if (total <= 0) total = body.contentLength()
                    var done = 0L
                    var lastEmit = 0L
                    body.byteStream().use { input ->
                        tmp.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                                done += n
                                val now = System.currentTimeMillis()
                                // 限流通知：每 200ms 一次，否则进度回调会把主线程刷爆
                                if (now - lastEmit > 200) {
                                    lastEmit = now
                                    _status.value = Status.Downloading(release, if (total > 0) done.toFloat() / total else 0f, done, total)
                                }
                            }
                            out.flush()
                        }
                    }
                }
            }

            if (tmp.length() < 100 * 1024) throw IllegalStateException("下载内容不完整（${tmp.length()} 字节）")
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            tmp = null
            // 安装前先验签名，签名不一致的包装了就是灾难
            val sigProblem = verifySameSignature(context, target)
            if (sigProblem != null) {
                target.delete()
                _status.value = Status.Failed(sigProblem)
                Logs.e("更新包签名校验未通过：$sigProblem")
                return@withContext _status.value
            }
            val st = Status.Ready(release, target)
            _status.value = st
            Logs.i("更新包已就绪：${target.length()} 字节")
            st
        } catch (e: Exception) {
            runCatching { tmp?.delete() }
            val msg = e.message ?: "下载失败"
            Logs.e("更新包下载失败：$msg")
            _status.value = Status.Failed(msg)
            Status.Failed(msg)
        } finally {
            busy.set(false)
        }
    }

    /**
     * 校验签名是否与当前安装的包一致。
     * 返回 null 表示可以装，返回字符串表示拒绝安装的原因。
     */
    private fun verifySameSignature(context: Context, apk: File): String? = runCatching {
        val pm = context.packageManager
        val flags = android.content.pm.PackageManager.GET_SIGNATURES
        val current = pm.getPackageInfo(context.packageName, flags).signatures ?: return "读取当前签名失败"
        val archive = runCatching { pm.getPackageArchiveInfo(apk.absolutePath, flags) }.getOrNull()
            ?: return "更新包已损坏，无法解析"
        val incoming = archive.signatures ?: return "更新包没有签名"
        if (current.isEmpty() || incoming.isEmpty()) return "签名信息为空"
        val same = current.any { c -> incoming.any { i -> c.toCharsString() == i.toCharsString() } }
        if (!same) "更新包签名与当前版本不一致，无法覆盖安装（请从官方 Release 手动下载）" else null
    }.getOrElse { "签名校验异常：${it.message}" }

    /**
     * 拉起安装。Android 8+ 必须走 FileProvider 的 content://，直接给 file:// 会被系统拒绝；
     * 还需要 REQUEST_INSTALL_PACKAGES 权限，没有时会跳到授权页并在下一轮由用户点「安装」。
     */
    fun install(context: Context, apk: File): Result<Unit> = runCatching {
        val uri: Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        } else {
            Uri.fromFile(apk)
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
    }

    /**
     * 系统是否允许本应用装未知来源应用。
     * Android 8+ 是逐应用的开关，不给的话 startActivity 会直接失败，得先引导用户去开。
     */
    fun canInstall(context: Context): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        context.packageManager.canRequestPackageInstalls()
    } else {
        true
    }

    fun openInstallPermission(context: Context): Result<Unit> = runCatching {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                .setData(Uri.parse("package:${context.packageName}"))
        } else {
            Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS)
        }
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun openReleasePage(context: Context, url: String) = runCatching {
        if (url.isBlank()) return@runCatching
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun clearDownloaded(context: Context) {
        runCatching { apkFile(context).delete() }
        _status.value = Status.Idle
    }
}
