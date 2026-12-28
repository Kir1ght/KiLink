package com.csqtt.client.direct

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.csqtt.client.SettingsStore
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal const val BACKUP_LIMIT = 12 * 1024 * 1024
internal object Vault {
    private val format = "KLB1".toByteArray()
    private const val HEADER = 32
    private const val OVERHEAD = HEADER + 16
    private fun cipher(mode: Int, password: CharArray, header: ByteArray): Cipher {
        require(password.size in 12..256)
        val spec = PBEKeySpec(password,header.copyOfRange(4,20),600_000,256)
        val secret = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally { spec.clearPassword() }
        return try {
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode,SecretKeySpec(secret,"AES"),GCMParameterSpec(128,header,20,12))
                updateAAD(header)
            }
        } finally { secret.fill(0) }
    }

    fun seal(password: CharArray, plain: ByteArray): ByteArray {
        require(plain.size in 1..BACKUP_LIMIT)
        val header = format + ByteArray(28).also { SecureRandom().nextBytes(it) }
        return header + cipher(Cipher.ENCRYPT_MODE,password,header).doFinal(plain)
    }

    fun open(password: CharArray, source: InputStream): ByteArray {
        val buffer = ByteArray(32768)
        val data = ByteArrayOutputStream()
        while (true) {
            val n = source.read(buffer)
            if (n < 0) break
            require(data.size() + n <= BACKUP_LIMIT + OVERHEAD)
            data.write(buffer,0,n)
        }
        val bytes = data.toByteArray()
        require(bytes.size > OVERHEAD && bytes.copyOfRange(0,4).contentEquals(format))
        return cipher(Cipher.DECRYPT_MODE,password,bytes.copyOfRange(0,HEADER))
            .doFinal(bytes,HEADER,bytes.size - HEADER)
    }
}

private val flags = setOf("strict_xray","compact_modes","first_mode","rating","quarantine","reserve",
    "protect_activity","adaptive_power","network_profiles_enabled","recovery_enabled","recovery_notice",
    "wifi","wifi_manual","updates") + StartupEvent.entries.map { "startup_${it.name}" }
private val texts = setOf("node","mode_order","link_dns","link_mtu","network_profiles_wifi",
    "network_profiles_mobile","recovery_level") + StartupEvent.entries.flatMap { event ->
    listOf("mode","network","ssid").map { "startup_${event.name}_$it" }
}
private val numbers = setOf("auto_slow_ms","auto_target_ms","mode")
private val sets = setOf("auto_included","hidden_modes","network_profiles_named")

internal fun portableOptions(source: Map<String,*>): JSONObject {
    val json = JSONObject()
    for (key in flags + texts + numbers + sets) {
        val value = source[key] ?: continue
        json.put(key,if (value is Set<*>) JSONArray(value.toList()) else value)
    }
    return json
}

private fun editOptions(json: JSONObject): android.content.SharedPreferences.Editor {
    val editor = Direct.prefs.edit()
    for (key in flags + texts + numbers + sets) when {
        !json.has(key) -> editor.remove(key)
        key in flags -> editor.putBoolean(key,json.getBoolean(key))
        key in texts -> editor.putString(key,json.getString(key))
        key in numbers -> editor.putInt(key,json.getInt(key))
        else -> {
            val list = json.getJSONArray(key)
            editor.putStringSet(key,(0 until list.length()).map { list.getString(it) }.toSet())
        }
    }
    return editor
}

internal object Backup {
    val restoring = java.util.concurrent.atomic.AtomicBoolean()
    private fun idle() = !Direct.active && !Direct.vkActive && SessionSwitch.pending.value == null
    suspend fun export(ctx: Context, uri: Uri, password: CharArray) {
        val traffic = TrafficProfile.read(ctx)
        require(!traffic.review)
        val json = JSONObject().put("traffic",traffic.mode.name).put("options",portableOptions(Direct.prefs.all))
            .put("ruDirect",traffic.ru).put("ruRules",traffic.rules.portable())
            .put("profiles",SettingsStore(ctx).exportConnections()).put("feeds",Direct.catalog.exportFeeds())
        val plain = json.toString().toByteArray()
        val bytes = try { Vault.seal(password,plain) } finally { plain.fill(0) }
        requireNotNull(ctx.contentResolver.openOutputStream(uri,"wt")).use { it.write(bytes) }
    }

    suspend fun restore(ctx: Context, uri: Uri, password: CharArray) {
        check(idle())
        val plain = requireNotNull(ctx.contentResolver.openInputStream(uri)).use { Vault.open(password,it) }
        val json = try { JSONObject(plain.decodeToString()) } finally { plain.fill(0) }
        val traffic = TrafficProfile.from(RuleMode.valueOf(json.getString("traffic")),json)
        val options = editOptions(json.getJSONObject("options"))
        check(restoring.compareAndSet(false,true))
        try {
            check(idle())
            withContext(NonCancellable) {
                Direct.catalog.restoreFeeds(json.getJSONArray("feeds")) {
                    check(idle())
                    SettingsStore(ctx).restoreConnections(json.getJSONObject("profiles"))
                    options.apply()
                    traffic.save(ctx)
                    Direct.reloadPreferences()
                }
            }
        } finally { restoring.set(false) }
    }
}

@Composable internal fun BackupPanel() {
    val ctx = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var secret by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<Uri?>(null) }
    fun process(file: Uri, restore: Boolean) {
        val password = secret.toCharArray()
        secret = ""
        repeat = ""
        busy = true
        message = "Обработка…"
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (restore) Backup.restore(ctx,file,password) else Backup.export(ctx,file,password)
                }
                message = if (restore) "Восстановлено. Проверьте профили, правила и автозапуск." else "Копия сохранена"
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                message = if (restore) "Не удалось восстановить. Отключите VPN, проверьте файл и пароль."
                else "Не удалось записать копию. Проверьте доступ и размер данных (до 12 МиБ)."
            } finally { password.fill('\u0000'); busy = false }
        }
    }
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {
        if (it != null) process(it,false)
    }
    val choose = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { pending = it }
    Details("Серверы и подписки, профили подключения, правила, автозапуск и параметры Xray. Без сеансов VK, паролей SSH, разрешений root и истории. Пароль восстановить нельзя.")
    OutlinedTextField(secret,{ if (it.length <= 256) secret = it },singleLine = true,
        visualTransformation = PasswordVisualTransformation(),label = { Text("Пароль · от 12 символов") })
    OutlinedTextField(repeat,{ if (it.length <= 256) repeat = it },singleLine = true,
        visualTransformation = PasswordVisualTransformation(),label = { Text("Повтор для новой копии") })
    Button({ create.launch("KiLink-${java.time.LocalDate.now()}.klbackup") },
        enabled = !busy && secret.length >= 12 && repeat == secret) { Text("Создать копию") }
    OutlinedButton({ choose.launch(arrayOf("*/*")) },enabled = !busy && secret.length >= 12) { Text("Восстановить из файла") }
    if (message.isNotEmpty()) Text(message)
    pending?.let { uri ->
        AlertDialog(onDismissRequest = { pending = null }, title = { Text("Восстановить настройки?") },
            text = { Text("Используйте только собственные файлы. Совпадающие профили и подписки будут заменены, остальные останутся. Настройки защиты и автозапуска будут взяты из копии. Сначала отключите VPN.") },
            confirmButton = { TextButton({ pending = null; process(uri,true) }) { Text("Восстановить") } },
            dismissButton = { TextButton({ pending = null }) { Text("Отмена") } })
    }
}
