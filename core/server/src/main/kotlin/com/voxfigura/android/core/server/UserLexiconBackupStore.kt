package com.voxfigura.android.core.server

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.floor

internal class UserDataStoreException(
    val status: HttpStatusCode,
    val code: String,
    val hint: String,
) : RuntimeException(hint)

internal data class BackupBookReadResult(
    val value: JsonObject,
    val rawText: String,
)

internal data class BackupBookSaveReceipt(
    val id: String,
    val updatedAt: Long,
    val entryCount: Int,
)

/**
 * Pure-JVM origin-independent persistent backup store for user-built pronunciation lexicons,
 * pinned dialects, and dictionary preferences. Mirrors upstream `server/user-data-store.mjs`
 * with SHA-256 safe book filenames, atomic write + fsync + `.bak` fallback, and merge rules.
 */
internal class UserLexiconBackupStore(
    private val lexiconDir: File,
) {
    companion object {
        const val USER_LEXICON_BACKUP_SCHEMA = "voxfigura/user-lexicon-backup"
        const val USER_LEXICON_BOOK_SCHEMA = "voxfigura/user-lexicon-backup-book"
        const val USER_DATA_CLIENT_HEADER = "X-VoxFigura-User-Data"
        const val MAX_MANIFEST_BYTES = 16L * 1024L * 1024L
        const val MAX_BOOK_BYTES = 64L * 1024L * 1024L
        const val MAX_BACKUP_BOOKS = 4096
        const val MAX_BACKUP_TOMBSTONES = 2048
        private const val MAX_BOOK_ID_CHARS = 256
        private const val MAX_AUX_KEYS = 512
        private val AUX_KEY_RE = Regex("^vocalcut\\.[A-Za-z0-9._:\\-]{1,200}$")
        private val CONTROL_CHAR_RE = Regex("[\\u0000-\\u001f\\u007f]")
        private val FORBIDDEN_KEYS = setOf("__proto__", "constructor", "prototype")
        private val RNG = SecureRandom()
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val fileLocks = ConcurrentHashMap<String, Any>()

    fun isValidBackupBookId(id: String?): Boolean {
        if (id.isNullOrEmpty() || id.length > MAX_BOOK_ID_CHARS) return false
        if (CONTROL_CHAR_RE.containsMatchIn(id)) return false
        return id !in FORBIDDEN_KEYS
    }

    fun backupBookFileName(id: String): String {
        if (!isValidBackupBookId(id)) {
            throw UserDataStoreException(HttpStatusCode.BadRequest, "validation_error", "词典 id 无效")
        }
        val hex = MediaContainerParsers.sha256Hex(id.toByteArray(Charsets.UTF_8)).take(40)
        return "book-$hex.json"
    }

    private fun manifestFile(): File = File(lexiconDir, "manifest.json")

    private fun bookFile(id: String): File = File(File(lexiconDir, "books"), backupBookFileName(id))

    private fun <T> withFileLock(target: File, block: () -> T): T {
        val key = target.canonicalPath
        val lock = fileLocks.computeIfAbsent(key) { Any() }
        return synchronized(lock, block)
    }

    fun readBackupManifest(): JsonObject? {
        val found = readJsonWithBackup(manifestFile()) { isManifestRecord(it) }
        return found?.value
    }

    fun writeBackupManifest(rawBody: ByteArray, nowMs: Long = System.currentTimeMillis()): JsonObject {
        val parsed = parseJsonObject(rawBody)
        val incoming = validateManifestPayload(parsed)
        val target = manifestFile()
        return withFileLock(target) {
            val existing = readBackupManifest()
            val merged = mergeBackupManifest(existing, incoming, nowMs)
            val serialized = merged.toString()
            if (serialized.toByteArray(Charsets.UTF_8).size.toLong() > MAX_MANIFEST_BYTES) {
                throw UserDataStoreException(HttpStatusCode.PayloadTooLarge, "payload_too_large", "词典备份清单超出大小上限")
            }
            atomicWriteFile(target, serialized)
            merged
        }
    }

    fun readBackupBook(id: String): BackupBookReadResult? {
        if (!isValidBackupBookId(id)) {
            throw UserDataStoreException(HttpStatusCode.BadRequest, "validation_error", "词典 id 无效")
        }
        val target = bookFile(id)
        return readJsonWithBackup(target) { isBookRecord(it) && it["id"].stringOrNullExact() == id }
    }

    fun writeBackupBook(rawBody: ByteArray): BackupBookSaveReceipt {
        val parsed = parseJsonObject(rawBody)
        val book = validateBookPayload(parsed)
        val target = bookFile(book.id)
        return withFileLock(target) {
            val existing = readBackupBook(book.id)
            if (existing != null) {
                val prev = existing.value
                val prevUpdatedAt = finiteStamp(prev["updatedAt"]) ?: 0.0
                val prevEntries = prev["entries"] as? JsonObject
                val prevCount = prevEntries?.size ?: 0
                if (prevUpdatedAt > book.updatedAt) {
                    throw UserDataStoreException(
                        HttpStatusCode.Conflict,
                        "stale_snapshot",
                        "备份中的该词典更新，已拒绝用旧版本覆盖",
                    )
                }
                if (book.entryCount == 0 && prevCount > 0) {
                    throw UserDataStoreException(
                        HttpStatusCode.Conflict,
                        "empty_snapshot_rejected",
                        "已拒绝用空词典覆盖非空备份",
                    )
                }
            }
            val record = buildJsonObject {
                put("schema", JsonPrimitive(USER_LEXICON_BOOK_SCHEMA))
                put("id", JsonPrimitive(book.id))
                put("updatedAt", toNumberPrimitive(book.updatedAt))
                put("entryCount", JsonPrimitive(book.entryCount))
                put("entries", book.entries)
            }
            val serialized = record.toString()
            if (serialized.toByteArray(Charsets.UTF_8).size.toLong() > MAX_BOOK_BYTES) {
                throw UserDataStoreException(HttpStatusCode.PayloadTooLarge, "payload_too_large", "词典快照超出大小上限")
            }
            atomicWriteFile(target, serialized)
            BackupBookSaveReceipt(
                id = book.id,
                updatedAt = book.updatedAt.toLong(),
                entryCount = book.entryCount,
            )
        }
    }

    internal data class ValidatedBookPayload(
        val id: String,
        val updatedAt: Double,
        val entryCount: Int,
        val entries: JsonObject,
    )

    internal data class Tombstone(
        val id: String,
        val deletedAt: Double,
    )

    internal data class ValidatedManifestPayload(
        val books: List<JsonObject>,
        val aux: Map<String, String>?,
        val tombstones: List<Tombstone>,
    )

    private fun parseJsonObject(rawBody: ByteArray): JsonObject {
        val elem = try {
            json.parseToJsonElement(rawBody.toString(Charsets.UTF_8))
        } catch (_: Exception) {
            throw UserDataStoreException(HttpStatusCode.BadRequest, "invalid_json", "请求 JSON 格式无效")
        }
        return elem as? JsonObject
            ?: throw UserDataStoreException(HttpStatusCode.BadRequest, "invalid_json", "JSON 请求体须为对象")
    }

    private fun validateEntries(entriesElem: JsonElement?): Pair<JsonObject, Int> {
        val entries = entriesElem as? JsonObject
            ?: throw UserDataStoreException(HttpStatusCode.BadRequest, "validation_error", "entries 须为对象")
        var count = 0
        for ((key, value) in entries) {
            if (key in FORBIDDEN_KEYS) {
                throw UserDataStoreException(HttpStatusCode.BadRequest, "validation_error", "词条键名无效")
            }
            val obj = value as? JsonObject
            if (obj == null || obj["word"].stringOrNullExact() == null) {
                throw UserDataStoreException(
                    HttpStatusCode.BadRequest,
                    "validation_error",
                    "词条 ${key.take(40)} 结构无效",
                )
            }
            count++
        }
        return entries to count
    }

    internal fun validateBookPayload(body: JsonObject): ValidatedBookPayload {
        val id = body["id"].stringOrNullExact()
        if (!isValidBackupBookId(id)) {
            throw UserDataStoreException(HttpStatusCode.BadRequest, "validation_error", "词典 id 无效")
        }
        val updatedAt = finiteStamp(body["updatedAt"])
            ?: throw UserDataStoreException(HttpStatusCode.BadRequest, "validation_error", "updatedAt 须为非负有限数")
        val (entries, count) = validateEntries(body["entries"])
        return ValidatedBookPayload(id = id!!, updatedAt = updatedAt, entryCount = count, entries = entries)
    }

    private fun sanitizeBookMeta(rawElem: JsonElement): JsonObject {
        val raw = rawElem as? JsonObject
            ?: throw UserDataStoreException(HttpStatusCode.BadRequest, "validation_error", "书目元数据须为对象")
        val id = raw["id"].stringOrNullExact()
        if (!isValidBackupBookId(id)) {
            throw UserDataStoreException(HttpStatusCode.BadRequest, "validation_error", "书目 id 无效")
        }
        val name = raw["name"].stringOrNullExact()
        if (name == null || name.length > 1024) {
            throw UserDataStoreException(HttpStatusCode.BadRequest, "validation_error", "书目名称无效")
        }
        val updatedAt = finiteStamp(raw["updatedAt"]) ?: 0.0
        val entryCount = floor(finiteStamp(raw["entryCount"]) ?: 0.0).toLong()
        return buildJsonObject {
            for ((k, v) in raw) {
                if (k in FORBIDDEN_KEYS || k == "entries") continue
                put(k, v)
            }
            put("id", JsonPrimitive(id!!))
            put("name", JsonPrimitive(name))
            put("updatedAt", toNumberPrimitive(updatedAt))
            put("entryCount", JsonPrimitive(entryCount))
        }
    }

    private fun sanitizeTombstones(rawElem: JsonElement?): List<Tombstone> {
        if (rawElem == null || rawElem is JsonNull) return emptyList()
        val arr = rawElem as? JsonArray
            ?: throw UserDataStoreException(HttpStatusCode.BadRequest, "validation_error", "tombstones 须为数组")
        val out = ArrayList<Tombstone>(minOf(arr.size, MAX_BACKUP_TOMBSTONES))
        for (i in 0 until minOf(arr.size, MAX_BACKUP_TOMBSTONES)) {
            val obj = arr[i] as? JsonObject ?: continue
            val id = obj["id"].stringOrNullExact() ?: continue
            if (!isValidBackupBookId(id)) continue
            val deletedAt = finiteStamp(obj["deletedAt"]) ?: continue
            out.add(Tombstone(id, deletedAt))
        }
        return out
    }

    private fun sanitizeAux(rawElem: JsonElement?): Map<String, String>? {
        if (rawElem == null || rawElem is JsonNull) return null
        val obj = rawElem as? JsonObject
            ?: throw UserDataStoreException(HttpStatusCode.BadRequest, "validation_error", "aux 须为对象")
        if (obj.size > MAX_AUX_KEYS) {
            throw UserDataStoreException(HttpStatusCode.BadRequest, "validation_error", "aux 键数量超出上限")
        }
        val out = LinkedHashMap<String, String>(obj.size)
        for ((k, v) in obj) {
            val s = v.stringOrNullExact()
            if (!AUX_KEY_RE.matches(k) || s == null) {
                throw UserDataStoreException(
                    HttpStatusCode.BadRequest,
                    "validation_error",
                    "aux 键 ${k.take(60)} 无效",
                )
            }
            out[k] = s
        }
        return out
    }

    internal fun validateManifestPayload(body: JsonObject): ValidatedManifestPayload {
        if (body["schema"].stringOrNullExact() != USER_LEXICON_BACKUP_SCHEMA) {
            throw UserDataStoreException(HttpStatusCode.BadRequest, "validation_error", "词典备份清单 schema 无效")
        }
        val rawBooks = body["books"] as? JsonArray
            ?: throw UserDataStoreException(HttpStatusCode.BadRequest, "validation_error", "books 须为数组")
        if (rawBooks.size > MAX_BACKUP_BOOKS) {
            throw UserDataStoreException(HttpStatusCode.BadRequest, "validation_error", "书目数量超出上限")
        }
        val seen = HashSet<String>(rawBooks.size)
        val books = ArrayList<JsonObject>(rawBooks.size)
        for (item in rawBooks) {
            val meta = sanitizeBookMeta(item)
            val id = meta["id"]!!.stringOrNullExact()!!
            if (!seen.add(id)) {
                throw UserDataStoreException(HttpStatusCode.BadRequest, "validation_error", "书目 id 重复")
            }
            books.add(meta)
        }
        return ValidatedManifestPayload(
            books = books,
            aux = sanitizeAux(body["aux"]),
            tombstones = sanitizeTombstones(body["tombstones"]),
        )
    }

    private fun isTruthyElement(elem: JsonElement?): Boolean {
        if (elem == null || elem is JsonNull) return false
        return when (elem) {
            is JsonPrimitive -> {
                if (elem.isString) elem.content.isNotEmpty()
                else elem.booleanOrNull ?: ((elem.doubleOrNull ?: 0.0) != 0.0)
            }
            is JsonObject -> true
            is JsonArray -> true
        }
    }

    private fun bookIsEmpty(meta: JsonObject): Boolean {
        val count = finiteStamp(meta["entryCount"]) ?: 0.0
        return count == 0.0 && !isTruthyElement(meta["customOcRules"])
    }

    internal fun incomingBookWins(existing: JsonObject?, incoming: JsonObject): Boolean {
        if (existing == null) return true
        val a = finiteStamp(existing["updatedAt"]) ?: 0.0
        val b = finiteStamp(incoming["updatedAt"]) ?: 0.0
        if (bookIsEmpty(incoming) && !bookIsEmpty(existing)) return false
        return b >= a
    }

    internal fun mergeBackupManifest(
        existing: JsonObject?,
        incoming: ValidatedManifestPayload,
        nowMs: Long = System.currentTimeMillis(),
    ): JsonObject {
        val byId = LinkedHashMap<String, JsonObject>()
        val existingBooks = existing?.get("books") as? JsonArray
        if (existingBooks != null) {
            for (item in existingBooks) {
                val obj = item as? JsonObject ?: continue
                val id = obj["id"].stringOrNullExact() ?: continue
                byId[id] = obj
            }
        }
        for (book in incoming.books) {
            val id = book["id"]!!.stringOrNullExact()!!
            if (incomingBookWins(byId[id], book)) {
                byId[id] = book
            }
        }

        val tombById = LinkedHashMap<String, Tombstone>()
        val existingTombs = existing?.get("tombstones") as? JsonArray
        if (existingTombs != null) {
            for (item in existingTombs) {
                val obj = item as? JsonObject ?: continue
                val id = obj["id"].stringOrNullExact() ?: continue
                val delAt = finiteStamp(obj["deletedAt"]) ?: continue
                val prev = tombById[id]
                if (prev == null || delAt > prev.deletedAt) {
                    tombById[id] = Tombstone(id, delAt)
                }
            }
        }
        for (t in incoming.tombstones) {
            val prev = tombById[t.id]
            if (prev == null || t.deletedAt > prev.deletedAt) {
                tombById[t.id] = t
            }
        }

        val incomingIds = incoming.books.mapNotNullTo(HashSet()) { it["id"].stringOrNullExact() }
        for ((id, tomb) in tombById.entries.toList()) {
            val book = byId[id] ?: continue
            val bookUpdatedAt = finiteStamp(book["updatedAt"]) ?: 0.0
            if (id !in incomingIds && tomb.deletedAt >= bookUpdatedAt) {
                byId.remove(id)
            } else {
                tombById.remove(id)
            }
        }

        val mergedTombs = tombById.values
            .sortedByDescending { it.deletedAt }
            .take(MAX_BACKUP_TOMBSTONES)

        val prevAuxObj = existing?.get("aux") as? JsonObject
        val prevAux = LinkedHashMap<String, String>()
        if (prevAuxObj != null) {
            for ((k, v) in prevAuxObj) {
                val s = v.stringOrNullExact() ?: continue
                prevAux[k] = s
            }
        }
        val finalAux: Map<String, String> = if (incoming.aux != null && (incoming.aux.isNotEmpty() || prevAux.isEmpty())) {
            incoming.aux
        } else {
            prevAux
        }

        return buildJsonObject {
            put("schema", JsonPrimitive(USER_LEXICON_BACKUP_SCHEMA))
            put("version", JsonPrimitive(1))
            put("updatedAt", JsonPrimitive(nowMs))
            put(
                "books",
                buildJsonArray {
                    for (book in byId.values.take(MAX_BACKUP_BOOKS)) {
                        add(book)
                    }
                },
            )
            put(
                "aux",
                buildJsonObject {
                    for ((k, v) in finalAux) {
                        put(k, JsonPrimitive(v))
                    }
                },
            )
            put(
                "tombstones",
                buildJsonArray {
                    for (t in mergedTombs) {
                        add(
                            buildJsonObject {
                                put("id", JsonPrimitive(t.id))
                                put("deletedAt", toNumberPrimitive(t.deletedAt))
                            },
                        )
                    }
                },
            )
        }
    }

    private fun isBookRecord(obj: JsonObject): Boolean {
        val id = obj["id"].stringOrNullExact()
        return isValidBackupBookId(id) &&
            finiteStamp(obj["updatedAt"]) != null &&
            obj["entries"] is JsonObject
    }

    private fun isManifestRecord(obj: JsonObject): Boolean =
        obj["schema"].stringOrNullExact() == USER_LEXICON_BACKUP_SCHEMA &&
            obj["books"] is JsonArray

    private fun readJsonWithBackup(target: File, validate: (JsonObject) -> Boolean): BackupBookReadResult? {
        val candidates = listOf(target, File("${target.path}.bak"))
        for (candidate in candidates) {
            if (!candidate.isFile) continue
            val text = runCatching { candidate.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            val obj = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: continue
            if (validate(obj)) {
                return BackupBookReadResult(obj, text)
            }
        }
        return null
    }

    internal fun atomicWriteFile(target: File, text: String) {
        val dir = target.parentFile ?: lexiconDir
        dir.mkdirs()
        val randBytes = ByteArray(6).also { RNG.nextBytes(it) }
        val suffix = MediaContainerParsers.bytesToHex(randBytes)
        val tmp = File(dir, "${target.name}.$suffix.tmp")
        val bytes = text.toByteArray(Charsets.UTF_8)
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (target.isFile) {
                val bak = File("${target.path}.bak")
                Files.copy(target.toPath(), bak.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            moveWithRetry(tmp, target)
        } catch (err: Throwable) {
            runCatching { tmp.delete() }
            throw err
        }
    }

    private fun moveWithRetry(from: File, to: File) {
        var lastErr: Exception? = null
        for (attempt in 0 until 6) {
            try {
                try {
                    Files.move(
                        from.toPath(),
                        to.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE,
                    )
                } catch (_: Exception) {
                    Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
                return
            } catch (err: Exception) {
                lastErr = err
                Thread.sleep(40L * (attempt + 1))
            }
        }
        throw lastErr ?: IllegalStateException("Atomic rename failed for ${to.name}")
    }

    private fun finiteStamp(elem: JsonElement?): Double? {
        val p = elem as? JsonPrimitive ?: return null
        if (p.isString) return null
        val v = p.doubleOrNull ?: return null
        return if (v.isFinite() && v >= 0.0) v else null
    }

    private fun toNumberPrimitive(v: Double): JsonPrimitive {
        val asLong = v.toLong()
        return if (v == asLong.toDouble()) JsonPrimitive(asLong) else JsonPrimitive(v)
    }

    private fun JsonElement?.stringOrNullExact(): String? {
        val p = this as? JsonPrimitive ?: return null
        return if (p.isString) p.contentOrNull else null
    }
}
