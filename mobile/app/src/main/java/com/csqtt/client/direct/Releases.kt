package com.csqtt.client.direct

import android.app.job.*
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import androidx.core.app.NotificationCompat
import com.csqtt.client.BuildConfig
import com.csqtt.client.MainActivity
import com.csqtt.client.R
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.*
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

private const val REPO = "Kir1ght/KiLink-Releases"
private const val API = "https://api.github.com/repos/$REPO/releases/latest"
private const val CERT = "d9d5331e9ed7e84a9ad21be6109fcb27a93537c927807f359e4c1e2dc4d8e694"
private const val JOB = 24901
private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

internal data class Release(val version: String, val code: Int, val name: String, val sha: String,
                            val bytes: Long, val notes: String) {
    val url get() = "https://github.com/$REPO/releases/download/v$version/$name"
    fun file(ctx: Context) = File(ctx.cacheDir,"updates/$name")
}

internal fun releaseFrom(json: JSONObject): Release {
    require(!json.getBoolean("draft") && !json.getBoolean("prerelease"))
    val version = json.getString("tag_name").removePrefix("v")
    require(version.matches(Regex("""\d+\.\d+\.\d+""")))
    val pattern = Regex("""KiLink-${Regex.escape(version)}-([1-9]\d*)-arm64-RELEASE\.apk""")
    val assets = json.getJSONArray("assets")
    val item = (0 until assets.length()).map { assets.getJSONObject(it) }
        .single { pattern.matches(it.getString("name")) }
    val name = item.getString("name")
    val sha = item.getString("digest")
    require(sha.matches(Regex("sha256:[0-9a-f]{64}")))
    val size = item.getLong("size")
    require(size in 1..160_000_000L)
    return Release(version,pattern.matchEntire(name)!!.groupValues[1].toInt(),name,
        sha.substringAfter(':'),size,json.optString("body").take(4000)).also {
        require(item.getString("browser_download_url") == it.url)
    }
}

private fun transfer(source: String, limit: Long, output: OutputStream, allowed: () -> Boolean) {
    var url = URL(source)
    repeat(4) {
        require(url.protocol == "https" && url.port in setOf(-1,443) && url.userInfo == null &&
            url.host in setOf("api.github.com","github.com","release-assets.githubusercontent.com","objects.githubusercontent.com"))
        check(allowed())
        val connection = url.openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 8000
            connection.readTimeout = 15000
            connection.setRequestProperty("User-Agent","KiLink/${BuildConfig.VERSION_NAME}")
            when (connection.responseCode) {
                301,302,303,307,308 -> url = URL(url,requireNotNull(connection.getHeaderField("Location")))
                200 -> {
                    connection.inputStream.use { input ->
                        val buffer = ByteArray(32768)
                        var count = 0L
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            count += n
                            require(count <= limit && allowed())
                            output.write(buffer,0,n)
                        }
                    }
                    return
                }
                else -> error("GitHub")
            }
        } finally { connection.disconnect() }
    }
    error("redirect")
}

@Suppress("DEPRECATION")
private fun Release.verify(ctx: Context, apk: File) {
    require(apk.length() == bytes && code > BuildConfig.VERSION_CODE)
    val digest = MessageDigest.getInstance("SHA-256")
    apk.inputStream().use { input ->
        val buf = ByteArray(65536)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            digest.update(buf,0,n)
        }
    }
    require(digest.digest().hex() == sha)
    val modern = Build.VERSION.SDK_INT >= 28
    val info = requireNotNull(ctx.packageManager.getPackageArchiveInfo(apk.path,
        if (modern) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES))
    require(info.packageName == ctx.packageName && info.versionName == version &&
        (if (modern) info.longVersionCode else info.versionCode.toLong()) == code.toLong())
    val signatures = if (modern) info.signingInfo?.apkContentsSigners else info.signatures
    require(digest.digest(requireNotNull(signatures).single().toByteArray()).hex() == CERT)
}

private object Releases {
    val lock = Mutex()
    val state = MutableStateFlow("")
    val latest = MutableStateFlow<Release?>(null)
    private fun notify(ctx: Context, item: Release) {
        if (Direct.prefs.getInt("release_notified",0) >= item.code) return
        val manager = ctx.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return
        val channel = "kilink_updates"
        manager.createNotificationChannel(NotificationChannel(channel,"Обновления",NotificationManager.IMPORTANCE_DEFAULT))
        val intent = Intent(ctx,MainActivity::class.java).setAction("com.kilink.next.UPDATES")
        val pending = PendingIntent.getActivity(ctx,JOB,intent,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notice = NotificationCompat.Builder(ctx,channel).setSmallIcon(R.drawable.ic_xray_vpn)
            .setContentTitle("Доступна KiLink ${item.version}")
            .setContentText("Откройте Настройки → Обновления KiLink для установки.")
            .setContentIntent(pending).setAutoCancel(true).build()
        try {
            manager.notify(JOB,notice)
            Direct.prefs.edit().putInt("release_notified",item.code).apply()
        } catch (_: SecurityException) { /* Notification permission revoked. */ }
    }
    fun cached() = runCatching { releaseFrom(JSONObject(Direct.prefs.getString("release_info","")!!)) }.getOrNull()
    fun schedule(ctx: Context) {
        val jobs = ctx.getSystemService(JobScheduler::class.java)
        jobs.cancel(JOB)
        if (!Options.on("release_auto")) return
        val job = JobInfo.Builder(JOB,ComponentName(ctx,ReleaseJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true)
            .setPeriodic(12 * 3600_000L).build()
        if (jobs.schedule(job) != JobScheduler.RESULT_SUCCESS) state.value = "Не удалось включить фоновую проверку"
    }
    suspend fun run(ctx: Context, background: Boolean = false, download: Release? = null,
                    install: Boolean = false) = withContext(Dispatchers.IO) {
        lock.withLock {
            val job = currentCoroutineContext().job
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
            val wifi = Options.on("release_wifi")
            val net = cm.activeNetwork
            fun allowed() = job.isActive && !(Direct.active && Direct.strict.value) &&
                (!background || (Options.on("release_auto") && (download == null || Options.on("release_fetch")))) &&
                (!wifi || (cm.activeNetwork == net &&
                    cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true))
            try {
                if (!install && !allowed()) {
                    state.value = "Проверка отложена: проверьте доступность Wi-Fi и строгую защиту."
                    return@withLock
                }
                val release = download ?: run {
                    state.value = "Проверка версии…"
                    val data = ByteArrayOutputStream()
                    transfer(API,512_000,data,::allowed)
                    val text = data.toString("UTF-8")
                    val item = releaseFrom(JSONObject(text))
                    Direct.prefs.edit().putString("release_info",text).apply()
                    latest.value = item
                    item
                }
                if (release.code <= BuildConfig.VERSION_CODE) {
                    state.value = "Установлена актуальная версия"
                    return@withLock
                }
                val apk = release.file(ctx)
                if (install) {
                    release.verify(ctx,apk)
                    val uri = FileProvider.getUriForFile(ctx,ctx.packageName + ".updates",apk)
                    withContext(Dispatchers.Main) {
                        ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri,"application/vnd.android.package-archive")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                    return@withLock
                }
                state.value = "Доступно обновление ${release.version}"
                if (background) notify(ctx,release)
                if (download == null && !Options.on("release_fetch")) return@withLock
                if (!apk.exists()) {
                    state.value = "Загрузка и проверка APK…"
                    val dir = requireNotNull(apk.parentFile)
                    dir.mkdirs()
                    val temp = File.createTempFile("download",".apk",dir)
                    try {
                        temp.outputStream().use { stream ->
                            transfer(release.url,release.bytes,stream) {
                                allowed() && (!background || Options.on("release_fetch"))
                            }
                        }
                        release.verify(ctx,temp)
                        check(temp.renameTo(apk))
                        dir.listFiles()?.filter { it != apk }?.forEach { it.delete() }
                    } finally { temp.delete() }
                } else release.verify(ctx,apk)
                state.value = "Подпись и SHA-256 проверены"
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                download?.file(ctx)?.delete()
                state.value = "Ошибка получения или проверки обновления. Установка отменена."
            }
        }
    }
}

class ReleaseJob : JobService() {
    private var running: Job? = null
    override fun onStartJob(params: JobParameters): Boolean {
        running = CoroutineScope(Dispatchers.Main).launch {
            Releases.run(applicationContext,true)
            jobFinished(params,false)
        }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean {
        running?.cancel()
        return true
    }
}

@Composable internal fun ReleasePanel() {
    val ctx = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val status by Releases.state.collectAsState()
    val fresh by Releases.latest.collectAsState()
    val item = fresh ?: remember { Releases.cached() }
    Details("Версия ${BuildConfig.VERSION_NAME} · $REPO. Запросы к GitHub идут вне VPN KiLink. При строгой защите загрузка приостановлена.")
    for ((key,title) in listOf("release_auto" to "Проверять каждые 12 часов",
        "release_wifi" to "Только Wi-Fi","release_fetch" to "Скачивать APK при проверке")) {
        var checked by remember(key) { mutableStateOf(Options.on(key)) }
        androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text(title,androidx.compose.ui.Modifier.weight(1f))
            Switch(checked,{ checked = it
                Direct.prefs.edit().putBoolean(key,it).apply()
                Releases.schedule(ctx)
            })
        }
    }
    OutlinedButton({ scope.launch { Releases.run(ctx) } }) { Text("Проверить обновления") }
    if (status.isNotEmpty()) Text(status)
    if (item != null && item.code > BuildConfig.VERSION_CODE) {
        Text("KiLink ${item.version}")
        Details(item.notes)
        val exists = item.file(ctx).isFile
        Button({ scope.launch { Releases.run(ctx,download = item,install = exists) } }) {
            Text(if (exists) "Установить с подтверждением" else "Скачать APK")
        }
    }
}
