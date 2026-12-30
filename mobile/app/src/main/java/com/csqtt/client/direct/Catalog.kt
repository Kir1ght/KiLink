package com.csqtt.client.direct

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import com.csqtt.client.R
import com.csqtt.client.SecureStringStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.*
import java.net.*
import java.security.SecureRandom
import java.util.Base64
import javax.net.ssl.SSLException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal data class Group(
    val id: String, val label: String, val url: String, val updated: Long,
    val nodes: List<Node>, val skipped: Int, val pin: String? = null,
    val enabled: Boolean = true, val autoRefresh: Boolean = false,
    val usage: FeedUsage = FeedUsage(), val previousAt: Long? = null,
    val lastSuccess: Long = updated, val storedCount: Int = nodes.size
) {
    override fun toString() = "Group(${nodes.size})"
}

internal class ImportIssue(val message: String, val review: CertificateReview? = null)

// No previous label (at most 120 UTF-16 code units) can have this encoded length.
private const val PINNED_HEADER = 0xffff
private const val VERSIONED_HEADER = 0xfffe
private const val DAY = 86_400_000L

internal fun Group.due(now: Long) = enabled && autoRefresh && url.isNotEmpty() && now - lastSuccess >= DAY

// Raw copies live only during a transaction, never in the observable catalog.
private class Snapshot(val raw: String, val updated: Long, val usage: FeedUsage)
private class Record(val group: Group, val current: Snapshot, val previous: Snapshot?)

private fun DataOutputStream.snapshot(copy: Snapshot) {
    writeLong(copy.updated)
    writeLong(copy.usage.used ?: -1L)
    writeLong(copy.usage.total ?: -1L)
    writeLong(copy.usage.expires ?: -1L)
    val body = copy.raw.toByteArray()
    require(body.size in 1..MAX_BYTES)
    writeInt(body.size)
    write(body)
}

private fun DataInputStream.snapshot(): Snapshot {
    val updated = readLong()
    val usage = FeedUsage(readLong().takeIf { it >= 0 },readLong().takeIf { it > 0 },readLong().takeIf { it > 0 })
    val size = readInt()
    require(size in 1..MAX_BYTES)
    val body = ByteArray(size)
    readFully(body)
    return Snapshot(String(body,Charsets.UTF_8),updated,usage)
}

// Never place links or access tokens in preferences, logs, backups or intent extras.
private fun storedKey(ctx: Context): SecretKeySpec {
    val vault = SecureStringStore(ctx)

    val prefs = ctx.getSharedPreferences("xray-store",0)
    val wrapped = prefs.getString("wrapped",null)
    val raw = if (wrapped != null) {
        Base64.getDecoder().decode(requireNotNull(vault.decrypt(wrapped)))
    } else {
        val value = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val blob = vault.encrypt(Base64.getEncoder().encodeToString(value))
        check(prefs.edit().putString("wrapped",blob).commit())
        value
    }
    return SecretKeySpec(raw,"AES")
}

internal class Catalog(
    ctx: Context,
    private val fetch: (String,String?) -> FeedContent = { url, pin -> download(url,pin) },
    deviceKey: (Context) -> SecretKeySpec = ::storedKey,
) {
    private val ctx = ctx.applicationContext as android.app.Application
    val groups = MutableStateFlow<List<Group>>(emptyList())
    val busy = MutableStateFlow(false)
    val message = MutableStateFlow("")
    val ready = CompletableDeferred<Unit>()
    private val lock = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val dir = File(ctx.noBackupFilesDir, "xray-feeds")
    private val key by lazy { deviceKey(ctx) }

    internal suspend fun exportFeeds(): org.json.JSONArray {
        ready.await()
        return lock.withLock {
            check(dir.listFiles().orEmpty().count { it.name.matches(Regex("[a-zA-Z0-9_-]{24}")) } == groups.value.size)
            val result = org.json.JSONArray()
            var size = 0L
            for (group in groups.value) {
                val body = record(group).current.raw
                size += body.toByteArray().size
                require(size <= BACKUP_LIMIT)
                result.put(org.json.JSONObject().put("url",group.url).put("label",group.label)
                    .put("enabled",group.enabled).put("refresh",group.autoRefresh).put("body",body)
                    .put("pin",group.pin.orEmpty()).put("time",group.updated))
            }
            result
        }
    }

    internal suspend fun restoreFeeds(feeds: org.json.JSONArray, applySettings: suspend () -> Unit) {
        ready.await()
        lock.withLock {
            require(feeds.length() <= 64)
            val merged = groups.value.associateBy { it.id }.toMutableMap()
            val changes = linkedMapOf<String,Pair<Group,String>>()
            for (index in 0 until feeds.length()) {
                val item = feeds.getJSONObject(index)
                val raw = item.getString("body")
                val url = item.getString("url")
                require(url.isEmpty() || subscriptionLink(url) == url)
                val id = stableKey(url.ifEmpty { raw })
                require(id !in changes)
                val parsed = DirectImport.parse(raw)
                val enabled = item.getBoolean("enabled")
                val group = Group(id,item.getString("label").displayName(),url,item.getLong("time"),
                    if (enabled) parsed.nodes else emptyList(),parsed.skipped,item.getString("pin").ifEmpty { null },
                    enabled,item.getBoolean("refresh"),storedCount = parsed.nodes.size)
                changes[id] = group to raw
                merged[id] = group
                require(merged.size <= 64 && merged.values.sumOf { it.storedCount } <= MAX_NODES)
            }
            val saved = mutableListOf<File>()
            try {
                for ((id,pair) in changes) {
                    val file = File(dir,id)
                    if (file.exists()) file.copyTo(File(dir,"$id.rollback"),overwrite = true)
                    else check(!File(dir,"$id.rollback").exists())
                    saved += file
                    save(pair.first,pair.second,null)
                }
                applySettings()
            } catch (e: Throwable) {
                for (file in saved) {
                    val old = File(dir,file.name + ".rollback")
                    if (old.exists()) old.renameTo(file) else file.delete()
                }
                throw e
            }
            groups.value = merged.values.sortedByDescending { it.lastSuccess }
            saved.forEach { File(dir,it.name + ".rollback").delete() }
        }
    }

    private fun save(group: Group, raw: String, previous: Snapshot?) {
        val bytes = ByteArrayOutputStream().apply {
            DataOutputStream(this).use { o ->
                o.writeShort(VERSIONED_HEADER)
                o.writeUTF(group.pin.orEmpty())
                o.writeUTF(group.label)
                o.writeUTF(group.url)
                o.writeBoolean(group.enabled)
                o.writeBoolean(group.autoRefresh)
                o.writeLong(group.lastSuccess)
                o.snapshot(Snapshot(raw,group.updated,group.usage))
                o.writeBoolean(previous != null)
                if (previous != null) o.snapshot(previous)
            }
        }.toByteArray()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,key)
        cipher.updateAAD(group.id.toByteArray())
        val encrypted = cipher.doFinal(bytes)
        val f = AtomicFile(File(dir,group.id))
        val out = f.startWrite()
        try {
            out.write(cipher.iv)
            out.write(encrypted)
            f.finishWrite(out)
        } catch (e: Exception) {
            f.failWrite(out)
            throw e
        }
    }

    private fun load(file: File, known: Group? = null): Record {
        val data = AtomicFile(file).readFully()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,data,0,12))
        cipher.updateAAD(file.name.toByteArray())
        val input = DataInputStream(cipher.doFinal(data,12,data.size-12).inputStream())
        input.mark(2)
        val header = input.readUnsignedShort()
        val modern = header == VERSIONED_HEADER
        val pin = when (header) {
            VERSIONED_HEADER -> input.readUTF().takeIf { it.isNotEmpty() }
            PINNED_HEADER -> input.readUTF()
            else -> { input.reset(); null }
        }
        require(pin == null || pin.matches(Regex("[0-9A-F]{64}")))
        val label = input.readUTF()
        val url = input.readUTF()
        val enabled = !modern || input.readBoolean()
        val auto = modern && input.readBoolean()
        val success = input.readLong()
        val current = if (modern) input.snapshot() else Snapshot(readLimited(input),success,FeedUsage())
        val previous = if (modern && input.readBoolean()) input.snapshot() else null
        require(input.read() == -1)
        // Under the catalog lock the active nodes have already been parsed. Avoid constructing
        // another full node list alongside the replacement and the two encrypted snapshots.
        if (known != null) {
            check(known.url == url && known.pin == pin && known.lastSuccess == success &&
                known.updated == current.updated && known.enabled == enabled && known.autoRefresh == auto)
            return Record(known,current,previous)
        }
        val parsed = DirectImport.parse(current.raw)
        val group = Group(file.name,label,url,current.updated,if (enabled) parsed.nodes else emptyList(),
            parsed.skipped,pin,enabled,auto,current.usage,previous?.updated,success,parsed.nodes.size)
        return Record(group,current,previous)
    }

    init {
        scope.launch {
            busy.value = true
            try {
                dir.mkdirs()
                val files = dir.listFiles()?.filter { it.name.matches(Regex("[a-zA-Z0-9_-]{24}")) }.orEmpty()
                val saved = files.mapNotNull {
                    try { load(it).group } catch (_: Exception) { message.value = ctx.getString(R.string.dx_read_error); null }
                }
                groups.value = saved.sortedByDescending { it.lastSuccess }
            } finally { busy.value = false; ready.complete(Unit) }
        }
    }

    private fun issue(error: Exception): ImportIssue {
        val code = when (error) {
            is CertificateReview -> if (error.changed) R.string.dx_tls_changed else R.string.dx_tls_review
            is FeedFailure -> error.reason
            is SocketTimeoutException -> R.string.dx_timeout
            is UnknownHostException -> R.string.dx_dns_failed
            is SSLException -> R.string.dx_tls_failed
            is ConnectException, is NoRouteToHostException -> R.string.dx_unreachable
            is IOException -> R.string.dx_network
            else -> R.string.dx_parse_error
        }
        val text = if (error is FeedFailure && error.status > 0) ctx.getString(code,error.status)
            else ctx.getString(code)
        return ImportIssue(text,error as? CertificateReview)
    }

    private fun task(block: () -> Unit) = scope.async<ImportIssue?> {
        ready.await()
        lock.withLock {
            busy.value = true
            message.value = ""
            try {
                block()
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                issue(e).also { message.value = it.message; deviceEvent("feed_error","[ПРОФИЛИ] " + it.message,true) }
            } finally { busy.value = false }
        }
    }

    private fun record(group: Group): Record = try {
        load(File(dir,group.id),group)
    } catch (_: Exception) { throw FeedFailure(R.string.dx_read_error) }

    private fun commit(group: Group, raw: String, previous: Snapshot?) {
        val others = groups.value.filterNot { it.id == group.id }
        if (others.size >= 64 || others.sumOf { it.storedCount } + group.storedCount > MAX_NODES) {
            throw FeedFailure(R.string.dx_capacity)
        }
        try { save(group,raw,previous) }
        catch (_: Exception) { throw FeedFailure(R.string.dx_save_error) }
        groups.value = (others + group).sortedByDescending { it.lastSuccess }
    }

    private fun replace(content: FeedContent, url: String, label: String, pin: String? = null) {
        val result = content.result
        val id = stableKey(url.ifEmpty { content.raw })
        val old = groups.value.find { it.id == id }
        val saved = old?.takeIf { url.isNotEmpty() }?.let { record(it) }
        val previous = if (saved != null && saved.current.raw != content.raw) saved.current else saved?.previous
        val name = label.displayName().ifBlank { if (url.isNotEmpty()) URL(url).host else result.nodes.first().title }
        val enabled = old?.enabled ?: true
        val fresh = Group(id,name,url,System.currentTimeMillis(),if (enabled) result.nodes else emptyList(),
            result.skipped,pin,enabled,old?.autoRefresh ?: false,content.usage,previous?.updated,
            storedCount = result.nodes.size)
        commit(fresh,content.raw,previous)
        message.value = ctx.getString(R.string.dx_imported,result.nodes.size,result.skipped)
        deviceEvent("feed_saved","[ПРОФИЛИ] " + message.value)
    }

    private fun importText(raw: String, label: String, approval: CertificateReview?) {
        val url = subscriptionLink(raw)
        if (url == null) {
            require(approval == null)
            replace(parseContent(raw),"",label)
            return
        }
        // Compare only equivalent HTTPS origins and exact request targets. Preserve token encoding.
        val target = URL(url)
        val previous = groups.value.find { it.url == url } ?: groups.value.find { group ->
            group.url.isNotEmpty() && URL(group.url).let {
                it.origin() == target.origin() && it.file == target.file
            }
        }
        val source = previous?.url ?: url
        if (approval != null && (approval.feedId != stableKey(source) || approval.origin != target.origin())) {
            throw FeedFailure(R.string.dx_tls_failed)
        }
        val pin = approval?.digest ?: previous?.pin
        val name = label.ifBlank { previous?.label.orEmpty() }
        replace(fetch(source,pin),source,name,pin)
    }

    fun add(text: String, label: String, approval: CertificateReview? = null) = task {
        importText(text,label,approval)
    }

    fun addFile(uri: Uri, label: String) = task {
        val text = try {
            requireNotNull(ctx.contentResolver.openInputStream(uri)).use { readLimited(it) }
        } catch (e: FeedFailure) {
            throw e
        } catch (_: Exception) { throw FeedFailure(R.string.dx_file_error) }
        // Documents import offline only. A text file may not trigger a network request.
        replace(parseContent(text),"",label)
    }

    fun remove(group: Group) = task {
        if (group !in groups.value) return@task
        AtomicFile(File(dir,group.id)).delete()
        groups.value = groups.value.filterNot { it.id == group.id }
    }

    fun refresh(group: Group) = task {
        if (group.url.isNotEmpty() && group in groups.value) {
            replace(fetch(group.url,group.pin),group.url,group.label,group.pin)
        }
    }

    fun refresh(group: Group, approval: CertificateReview) = task {
        if (group.url.isNotEmpty() && group in groups.value) importText(group.url,group.label,approval)
    }

    fun configure(group: Group, enabled: Boolean = group.enabled, autoRefresh: Boolean = group.autoRefresh) = task {
        if (group.url.isEmpty() || group !in groups.value) return@task
        val stored = record(group)
        val nodes = when {
            !enabled -> emptyList()
            group.enabled -> group.nodes
            else -> DirectImport.parse(stored.current.raw).nodes
        }
        commit(group.copy(enabled = enabled,autoRefresh = autoRefresh,nodes = nodes),stored.current.raw,stored.previous)
    }

    fun rollback(group: Group) = task {
        if (group.url.isEmpty() || group !in groups.value) return@task
        val stored = record(group)
        val previous = stored.previous ?: return@task
        val result = parseContent(previous.raw).result
        // Keep current trust, refresh preferences and actual last successful contact.
        val restored = group.copy(updated = previous.updated,usage = previous.usage,
            nodes = if (group.enabled) result.nodes else emptyList(),storedCount = result.nodes.size,
            skipped = result.skipped,previousAt = stored.current.updated)
        commit(restored,previous.raw,stored.current)
        message.value = "Копия восстановлена"
    }

    fun renewOld() {
        val now = System.currentTimeMillis()
        groups.value.filter { it.due(now) }.forEach { refresh(it) }
    }
}
