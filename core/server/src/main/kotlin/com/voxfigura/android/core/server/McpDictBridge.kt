package com.voxfigura.android.core.server

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READONLY
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import kotlin.concurrent.withLock
import kotlin.math.min
import kotlin.math.round

interface McpSqliteDb : AutoCloseable {
    fun query(sql: String, args: Array<String>? = null): List<List<String?>>
    fun queryWithColumns(sql: String, args: Array<String>? = null): Pair<List<String>, List<List<String?>>>
    fun queryEachRow(sql: String, args: Array<String>? = null, onRow: (List<String?>) -> Unit) {
        for (row in query(sql, args)) onRow(row)
    }
}

interface McpSqliteDbFactory {
    fun openReadOnly(dbFile: File): McpSqliteDb
}

class AndroidMcpSqliteDbFactory : McpSqliteDbFactory {
    override fun openReadOnly(dbFile: File): McpSqliteDb {
        val bundled = runCatching {
            val conn = BundledSQLiteDriver().open(dbFile.absolutePath, SQLITE_OPEN_READONLY)
            try {
                runCatching {
                    conn.prepare("PRAGMA query_only = ON").use { it.step() }
                }
                BundledMcpSqliteDb(conn)
            } catch (t: Throwable) {
                runCatching { conn.close() }
                throw t
            }
        }
        if (bundled.isSuccess) return bundled.getOrThrow()
        val err = bundled.exceptionOrNull()
        if (err !is LinkageError) {
            throw err ?: IllegalStateException("无法使用内置 SQLite 打开数据库: ${dbFile.name}")
        }

        val db = SQLiteDatabase.openDatabase(
            dbFile.absolutePath,
            null,
            SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
        )
        // Android OPEN_READONLY forbids write-mode statements via execSQL; rawQuery succeeds for PRAGMA query_only.
        runCatching {
            db.rawQuery("PRAGMA query_only = ON", null).use { it.moveToFirst() }
        }
        return AndroidMcpSqliteDb(db)
    }

    private class BundledMcpSqliteDb(private val conn: SQLiteConnection) : McpSqliteDb {
        private val connLock = Any()
        @Volatile
        private var closed = false

        override fun query(sql: String, args: Array<String>?): List<List<String?>> =
            queryWithColumns(sql, args).second

        override fun queryWithColumns(sql: String, args: Array<String>?): Pair<List<String>, List<List<String?>>> =
            synchronized(connLock) {
                check(!closed) { "SQLite 连接已关闭" }
                val rows = ArrayList<List<String?>>()
                conn.prepare(sql).use { stmt ->
                    bindArgs(stmt, args)
                    val colCount = stmt.getColumnCount()
                    val cols = List(colCount) { stmt.getColumnName(it) }
                    while (stmt.step()) {
                        rows.add(readStmtRow(stmt, colCount))
                    }
                    cols to rows
                }
            }

        override fun queryEachRow(sql: String, args: Array<String>?, onRow: (List<String?>) -> Unit) {
            synchronized(connLock) {
                check(!closed) { "SQLite 连接已关闭" }
                conn.prepare(sql).use { stmt ->
                    bindArgs(stmt, args)
                    val colCount = stmt.getColumnCount()
                    while (stmt.step()) {
                        onRow(readStmtRow(stmt, colCount))
                    }
                }
            }
        }

        private fun bindArgs(stmt: SQLiteStatement, args: Array<String>?) {
            if (args == null) return
            for (i in args.indices) {
                stmt.bindText(i + 1, args[i])
            }
        }

        private fun readStmtRow(stmt: SQLiteStatement, colCount: Int): List<String?> {
            val row = ArrayList<String?>(colCount)
            for (i in 0 until colCount) {
                val value = if (stmt.isNull(i)) {
                    null
                } else {
                    when (stmt.getColumnType(i)) {
                        1 -> stmt.getLong(i).toString()
                        2 -> stmt.getDouble(i).toString()
                        3 -> stmt.getText(i)
                        else -> null
                    }
                }
                row.add(value)
            }
            return row
        }

        override fun close() {
            synchronized(connLock) {
                if (closed) return
                closed = true
                conn.close()
            }
        }
    }

    private class AndroidMcpSqliteDb(private val db: SQLiteDatabase) : McpSqliteDb {
        override fun query(sql: String, args: Array<String>?): List<List<String?>> =
            queryWithColumns(sql, args).second

        override fun queryWithColumns(sql: String, args: Array<String>?): Pair<List<String>, List<List<String?>>> {
            val rows = ArrayList<List<String?>>()
            var cols: List<String> = emptyList()
            db.rawQuery(sql, args).use { cursor ->
                cols = cursor.columnNames.toList()
                while (cursor.moveToNext()) {
                    rows.add(readCursorRow(cursor, cols.size))
                }
            }
            return cols to rows
        }

        override fun queryEachRow(sql: String, args: Array<String>?, onRow: (List<String?>) -> Unit) {
            db.rawQuery(sql, args).use { cursor ->
                val nCols = cursor.columnNames.size
                while (cursor.moveToNext()) {
                    onRow(readCursorRow(cursor, nCols))
                }
            }
        }

        private fun readCursorRow(cursor: Cursor, colCount: Int): List<String?> {
            val row = ArrayList<String?>(colCount)
            for (i in 0 until colCount) {
                val value = when (cursor.getType(i)) {
                    Cursor.FIELD_TYPE_NULL -> null
                    Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i).toString()
                    Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(i).toString()
                    Cursor.FIELD_TYPE_STRING -> cursor.getString(i)
                    else -> null
                }
                row.add(value)
            }
            return row
        }

        override fun close() {
            db.close()
        }
    }
}

data class McpContentMeta(
    val displayName: String,
    val sizeBytes: Long,
)

interface McpContentOpener {
    fun queryMeta(uriString: String): McpContentMeta?
    fun openInputStream(uriString: String): InputStream?
}

class AndroidMcpContentOpener(private val context: Context) : McpContentOpener {
    override fun queryMeta(uriString: String): McpContentMeta? = runCatching {
        val uri = Uri.parse(uriString)
        var name = ""
        var size = -1L
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nIdx >= 0 && !cursor.isNull(nIdx)) name = cursor.getString(nIdx).orEmpty()
                val sIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sIdx >= 0 && !cursor.isNull(sIdx)) size = cursor.getLong(sIdx)
            }
        }
        McpContentMeta(displayName = name, sizeBytes = size)
    }.getOrNull()

    override fun openInputStream(uriString: String): InputStream? =
        context.contentResolver.openInputStream(Uri.parse(uriString))
}

sealed interface McpPickResult {
    data class Picked(val path: String) : McpPickResult
    data object Cancelled : McpPickResult
    data class Conflict(val hint: String) : McpPickResult
    data class Unsupported(val hint: String) : McpPickResult
}

interface McpDictFilePicker {
    suspend fun pickFile(): McpPickResult
}

/**
 * Zero-bundled local read-only SQLite/APK manager for user-provided osfans/MCPDict files.
 * Thread-safe, enforces strict magic/size/column whitelists, and supports both local paths and Android SAF `content://` URIs.
 */
class McpDictBridge(
    cacheRootDir: File,
    private val assetSource: AssetSource? = null,
    private val dbFactory: McpSqliteDbFactory = AndroidMcpSqliteDbFactory(),
    private val contentOpener: McpContentOpener? = null,
    private val defaultDownloadDirsProvider: () -> List<File> = { defaultAndroidDownloadDirs() },
) : AutoCloseable {

    private data class ResolvedMcpTable(
        val present: Boolean,
        val isFts5: Boolean,
        val useContentFallback: Boolean,
        val physicalTable: String,
        val logicalCols: List<String>,
        val physicalByLogical: Map<String, String>,
        val contentCols: List<String> = emptyList(),
    )

    private data class SchemaInfo(
        val hasMcpdict: Boolean,
        val hasLangs: Boolean,
        val langsIsFts5: Boolean,
        val langsUseContentFallback: Boolean,
        val infoCols: List<String>,
        val mcpCols: List<String>,
        val langsCols: List<String>,
        val charCol: String,
        val langsWordCol: String,
        val langsLangCol: String,
        val langsIpaCol: String,
        val langsNoteCol: String,
        val langsContentWordCol: String = "",
        val langsContentLangCol: String = "",
        val langsContentIpaCol: String = "",
        val langsContentNoteCol: String = "",
        val mcpQueryTable: String = "mcpdict",
        val mcpColToPhysical: Map<String, String> = emptyMap(),
    ) {
        fun mcpPhysCol(logical: String): String = mcpColToPhysical[logical] ?: logical
    }

    private data class ExtractState(
        val state: String = "idle", // idle | extracting | ready | error
        val progress: Double = 0.0,
        val message: String = "",
        val error: String = "",
    )

    val cacheDir: File = File(cacheRootDir, "external-lexicons/mcpdict")

    private val jsonParser = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val compactJson = Json { ignoreUnknownKeys = true }
    private val lock = ReentrantLock()
    private val readersZeroCond = lock.newCondition()
    private var activeReaders = 0
    private var generation = 0

    private var dbFile: File? = null
    private var sourcePath: String = ""
    private var sourceKind: String = "" // "db" | "apk"
    private var dbFingerprint: String = ""
    private var schema: SchemaInfo? = null
    private var infoRows: List<McpDictDialectRecord> = emptyList()
    private var infoByKey: Map<String, McpDictDialectRecord> = emptyMap()
    private var probeCache: MutableMap<String, McpDictProbeResult> = HashMap()
    private var charVariants: Map<String, Set<String>>? = null
    private var zhFoldMap: Map<Int, Int>? = null
    private var extractState = ExtractState()
    private var extractingSourceKey: String = ""
    private val restoreLock = Any()
    @Volatile
    private var restoredOnce = false

    fun ensureRestored() {
        if (restoredOnce) return
        synchronized(restoreLock) {
            if (!restoredOnce) {
                restoreSavedMount()
                restoredOnce = true
            }
        }
    }

    private fun markRestoredHandled() {
        if (restoredOnce) return
        synchronized(restoreLock) {
            restoredOnce = true
        }
    }

    private fun stateFile(): File = File(cacheDir, "mount-state.json")
    private fun probeCacheFile(): File = File(cacheDir, "probe-cache.json")
    private fun cachedDbFile(): File = File(cacheDir, "mcpdict.db")

    private fun waitForReadersLocked(timeoutMs: Long = 5000L) {
        generation++
        dbFile = null
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (activeReaders > 0) {
            val remNs = deadlineNs - System.nanoTime()
            if (remNs <= 0L) break
            runCatching { readersZeroCond.await(remNs, TimeUnit.NANOSECONDS) }
        }
    }

    private inline fun <T> withReadDb(block: (McpSqliteDb) -> T): T {
        val currentFile = lock.withLock {
            val f = dbFile
            if (f == null || !f.isFile) {
                throw FileNotFoundException("尚未挂载本地汉字音典数据库")
            }
            activeReaders++
            f
        }
        var db: McpSqliteDb? = null
        try {
            db = dbFactory.openReadOnly(currentFile)
            return block(db)
        } finally {
            if (db != null) runCatching { db.close() }
            lock.withLock {
                activeReaders = maxOf(0, activeReaders - 1)
                if (activeReaders == 0) {
                    readersZeroCond.signalAll()
                }
            }
        }
    }

    suspend fun preloadCharVariants() {
        loadCharVariants()
    }

    private suspend fun loadCharVariants(): Map<String, Set<String>> {
        lock.withLock {
            charVariants?.let { return it }
        }
        val mapping = HashMap<String, MutableSet<String>>()
        val text = runCatching {
            assetSource?.readTextGunzipped("dicts/mc-qieyun-v1/chars.tsv.vfgz")
        }.getOrNull()
        if (!text.isNullOrEmpty()) {
            val lines = text.lineSequence().drop(1)
            for (line in lines) {
                if (line.isEmpty()) continue
                val parts = line.split('\t')
                if (parts.size >= 2) {
                    val ch = parts[0].trim()
                    val trads = parts[1].split('/').map { it.trim() }.filter {
                        it.isNotEmpty() && it.codePointCount(0, it.length) == 1
                    }
                    if (ch.isNotEmpty() && ch.codePointCount(0, ch.length) == 1 && trads.isNotEmpty()) {
                        val setCh = mapping.getOrPut(ch) { LinkedHashSet() }
                        setCh.add(ch)
                        for (t in trads) {
                            setCh.add(t)
                            val setT = mapping.getOrPut(t) { LinkedHashSet() }
                            setT.add(t)
                            setT.add(ch)
                        }
                    }
                }
            }
        }
        return lock.withLock {
            charVariants?.let { return it }
            charVariants = mapping
            zhFoldMap = null
            mapping
        }
    }

    private fun foldZh(text: String): String {
        if (text.isEmpty()) return ""
        var fold = lock.withLock { zhFoldMap }
        if (fold == null) {
            val variantsMap = lock.withLock { charVariants } ?: emptyMap()
            val parent = HashMap<Int, Int>(variantsMap.size * 2)

            fun find(x: Int): Int {
                var root = x
                while ((parent[root] ?: root) != root) {
                    root = parent.getValue(root)
                }
                var cur = x
                while ((parent[cur] ?: cur) != root) {
                    val nxt = parent.getValue(cur)
                    parent[cur] = root
                    cur = nxt
                }
                return root
            }

            for ((ch, group) in variantsMap) {
                if (ch.codePointCount(0, ch.length) != 1) continue
                val cpA = ch.codePointAt(0)
                parent.putIfAbsent(cpA, cpA)
                for (other in group) {
                    if (other.codePointCount(0, other.length) != 1) continue
                    val cpB = other.codePointAt(0)
                    parent.putIfAbsent(cpB, cpB)
                    val ra = find(cpA)
                    val rb = find(cpB)
                    if (ra != rb) {
                        if (ra < rb) parent[rb] = ra else parent[ra] = rb
                    }
                }
            }

            val tbl = HashMap<Int, Int>()
            for (cp in parent.keys) {
                val canon = find(cp)
                if (canon != cp) tbl[cp] = canon
            }
            lock.withLock {
                zhFoldMap = zhFoldMap ?: tbl
                fold = zhFoldMap
            }
        }
        val activeFold = fold ?: emptyMap()
        if (activeFold.isEmpty()) return text.lowercase()
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charLen = Character.charCount(cp)
            val mapped = activeFold[cp]
            if (mapped != null) {
                sb.appendCodePoint(mapped)
            } else {
                sb.appendCodePoint(cp)
            }
            i += charLen
        }
        return sb.toString().lowercase()
    }

    private fun quoteIdent(ident: String): String =
        "\"" + ident.replace("\"", "\"\"") + "\""

    private fun pickCol(cols: List<String>, candidates: List<String>): String {
        val set = cols.toSet()
        for (c in candidates) {
            if (c in set) return c
        }
        return cols.firstOrNull().orEmpty()
    }

    private fun safeInt(valStr: String?): Int {
        if (valStr.isNullOrBlank()) return 0
        return valStr.trim().toDoubleOrNull()?.toInt() ?: 0
    }

    private fun extractProvince(location: String): String {
        if (location.isBlank()) return "未标行政区"
        val m = PROVINCE_RE.find(location)
        if (m != null) return m.groupValues[1]
        val head = LOCATION_SPLIT_RE.split(location).firstOrNull().orEmpty()
        return if (head.isNotEmpty()) head.take(8) else "未标行政区"
    }

    private fun readMagic(file: File, n: Int = 16): ByteArray = FileInputStream(file).use { fis ->
        val buf = ByteArray(n)
        var pos = 0
        while (pos < n) {
            val read = fis.read(buf, pos, n - pos)
            if (read <= 0) break
            pos += read
        }
        if (pos == n) buf else buf.copyOf(pos)
    }

    private fun isSqliteMagic(bytes: ByteArray): Boolean =
        bytes.size >= SQLITE_MAGIC.size && bytes.copyOfRange(0, SQLITE_MAGIC.size).contentEquals(SQLITE_MAGIC)

    private fun isZipMagic(bytes: ByteArray): Boolean =
        bytes.size >= 4 && (
            bytes.copyOfRange(0, 4).contentEquals(ZIP_MAGIC_LOCAL) ||
                bytes.copyOfRange(0, 4).contentEquals(ZIP_MAGIC_EMPTY)
            )

    private fun parseFts5ColumnsFromSql(sql: String): List<String> {
        val m = Regex("using\\s+fts5\\s*\\((.*)\\)", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(sql)
            ?: return emptyList()
        val inner = m.groupValues[1]
        val cols = ArrayList<String>()
        val buf = StringBuilder()
        var quoteCh = '\u0000'
        for (ch in inner) {
            when {
                quoteCh != '\u0000' -> {
                    buf.append(ch)
                    if (ch == quoteCh) quoteCh = '\u0000'
                }
                ch == '"' || ch == '\'' || ch == '`' -> {
                    quoteCh = ch
                    buf.append(ch)
                }
                ch == ',' -> {
                    val part = buf.toString().trim()
                    if (part.isNotEmpty()) cols.add(part)
                    buf.setLength(0)
                }
                else -> buf.append(ch)
            }
        }
        val tail = buf.toString().trim()
        if (tail.isNotEmpty()) cols.add(tail)
        val out = ArrayList<String>()
        for (rawPart in cols) {
            if ('=' in rawPart) continue
            val tok = rawPart.trim()
            val cleaned = when {
                tok.startsWith('"') -> tok.substringAfter('"').substringBefore('"')
                tok.startsWith('\'') -> tok.substringAfter('\'').substringBefore('\'')
                tok.startsWith('[') -> tok.substringAfter('[').substringBefore(']')
                tok.startsWith('`') -> tok.substringAfter('`').substringBefore('`')
                else -> tok.split(Regex("\\s+")).firstOrNull().orEmpty()
            }.trim()
            if (cleaned.isNotEmpty() && !cleaned.equals("UNINDEXED", ignoreCase = true)) {
                out.add(cleaned)
            }
        }
        return out
    }

    private fun resolveTableColumns(
        db: McpSqliteDb,
        tableName: String,
        tableNames: Set<String>,
        required: Boolean,
    ): ResolvedMcpTable {
        if (tableName !in tableNames) {
            if (required) throw IllegalArgumentException("数据库缺少汉字音典 $tableName 表")
            return ResolvedMcpTable(false, false, false, tableName, emptyList(), emptyMap())
        }
        val tableSql = runCatching {
            db.query("SELECT sql FROM sqlite_master WHERE name = ? LIMIT 1", arrayOf(tableName))
                .firstOrNull()?.firstOrNull().orEmpty()
        }.getOrDefault("")
        val isFts5 = "using fts5" in tableSql.lowercase()
        val directResult = runCatching {
            val cols = db.query("PRAGMA table_info(${quoteIdent(tableName)})").mapNotNull { it.getOrNull(1) }
            db.query("SELECT 1 FROM ${quoteIdent(tableName)} LIMIT 1")
            cols
        }
        if (directResult.isSuccess && directResult.getOrThrow().isNotEmpty()) {
            val cols = directResult.getOrThrow()
            return ResolvedMcpTable(
                present = true,
                isFts5 = isFts5,
                useContentFallback = false,
                physicalTable = tableName,
                logicalCols = cols,
                physicalByLogical = cols.associateWith { it },
            )
        }
        val contentTable = "${tableName}_content"
        if (isFts5 && contentTable in tableNames) {
            val parsedCols = parseFts5ColumnsFromSql(tableSql)
            val cCols = db.query("PRAGMA table_info(${quoteIdent(contentTable)})").mapNotNull { it.getOrNull(1) }
            val cColSet = cCols.toSet()
            if (parsedCols.isNotEmpty() && "c0" in cColSet) {
                val physMap = LinkedHashMap<String, String>(parsedCols.size)
                val usableLogical = ArrayList<String>(parsedCols.size)
                for (i in parsedCols.indices) {
                    val col = parsedCols[i]
                    val phys = "c$i"
                    if (phys in cColSet) {
                        physMap[col] = phys
                        usableLogical.add(col)
                    }
                }
                if (usableLogical.isNotEmpty()) {
                    return ResolvedMcpTable(
                        present = true,
                        isFts5 = true,
                        useContentFallback = true,
                        physicalTable = contentTable,
                        logicalCols = usableLogical,
                        physicalByLogical = physMap,
                        contentCols = cCols,
                    )
                }
            }
            if (required) {
                throw IllegalArgumentException("当前 SQLite 无法读取 FTS5 表 $tableName 且无法解析 $contentTable 底表")
            }
        }
        if (directResult.isFailure && required) {
            val msg = directResult.exceptionOrNull()?.message.orEmpty()
            if ("fts5" in msg.lowercase()) {
                throw IllegalArgumentException("当前 SQLite 不支持 FTS5 模块且缺少 $contentTable 底表")
            }
            throw IllegalArgumentException("无法读取 $tableName 表：$msg")
        }
        return ResolvedMcpTable(
            present = false,
            isFts5 = isFts5,
            useContentFallback = false,
            physicalTable = tableName,
            logicalCols = emptyList(),
            physicalByLogical = emptyMap(),
        )
    }

    private fun inspectAndIndexDb(file: File): Pair<SchemaInfo, List<McpDictDialectRecord>> {
        if (!isSqliteMagic(readMagic(file, 16))) {
            throw IllegalArgumentException("文件不是有效的 SQLite 3 数据库")
        }
        val db = dbFactory.openReadOnly(file)
        try {
            val tableNames = db.query("SELECT name FROM sqlite_master WHERE type IN ('table', 'view')")
                .mapNotNull { it.firstOrNull()?.trim() }
                .toSet()
            if ("info" !in tableNames) {
                throw IllegalArgumentException("数据库缺少汉字音典 info 元数据表")
            }
            val hasMcpdict = "mcpdict" in tableNames
            val hasLangs = "langs" in tableNames
            if (!hasMcpdict && !hasLangs) {
                throw IllegalArgumentException("数据库缺少 mcpdict 或 langs 字音表")
            }

            val infoResolved = resolveTableColumns(db, "info", tableNames, required = true)
            val infoCols = infoResolved.logicalCols
            val mcpResolved = resolveTableColumns(db, "mcpdict", tableNames, required = hasMcpdict && !hasLangs)
            val mcpCols = mcpResolved.logicalCols
            val langsResolved = resolveTableColumns(db, "langs", tableNames, required = hasLangs && !hasMcpdict)
            val langsIsFts5 = langsResolved.isFts5
            val langsUseContentFallback = langsResolved.useContentFallback
            val langsCols = langsResolved.logicalCols

            val infoSelectExpr = infoCols.joinToString(", ") { col ->
                quoteIdent(infoResolved.physicalByLogical[col] ?: col)
            }
            val rawRows = db.query("SELECT $infoSelectExpr FROM ${quoteIdent(infoResolved.physicalTable)}")
            val mcpColSet = mcpCols.toSet()
            val items = ArrayList<McpDictDialectRecord>()

            for ((idx, r) in rawRows.withIndex()) {
                val rec = HashMap<String, String?>(infoCols.size)
                for (cIdx in infoCols.indices) {
                    rec[infoCols[cIdx]] = r.getOrNull(cIdx)
                }
                val shortName = (rec["簡稱"] ?: rec["简称"]).orEmpty().trim()
                val name = (rec["語言"] ?: rec["语言"] ?: shortName).trim()
                if (name.isEmpty() && shortName.isEmpty()) continue

                var langKey = shortName.ifEmpty { name }
                if (langKey in SKIP_META_KEYS) continue
                if (hasMcpdict && langKey !in mcpColSet && name in mcpColSet) {
                    langKey = name
                }

                val atlasPart = rec["地圖集二分區"].orEmpty().trim()
                val yindianPart = rec["音典分區"].orEmpty().trim()
                val rawToneCol = rec["聲調"] ?: rec["声调"]
                if (idx == 0 && hasMcpdict && !hasLangs && langKey !in mcpColSet && atlasPart.isEmpty() && rawToneCol.isNullOrBlank()) {
                    continue
                }

                val location = (rec["地點"] ?: rec["地点"]).orEmpty().trim()
                val rawProv = rec["省"].orEmpty().trim()
                val province = when {
                    rawProv.isNotEmpty() -> rawProv
                    '/' in location -> location.substringBefore('/').trim().ifEmpty { "未标行政区" }
                    else -> extractProvince(location)
                }
                val wordCount = safeInt(rec["字數"] ?: rec["字数"])
                val mapLevel = safeInt(rec["地圖級別"] ?: rec["地图级别"])
                val adminLevel = (rec["行政區級別"] ?: rec["行政区级别"]).orEmpty().trim()
                val islandRaw = (rec["方言島"] ?: rec["方言岛"]).orEmpty().trim()
                val isIsland = islandRaw in setOf("1", "true", "True", "是")
                var tonesMap = McpDictNormalizer.parseTonesJson(rawToneCol)
                val sourceBook = McpDictNormalizer.HTML_TAG_RE.replace((rec["字表來源"] ?: rec["字表来源"]).orEmpty(), "").trim()
                val reference = McpDictNormalizer.HTML_TAG_RE.replace((rec["參考文獻"] ?: rec["参考文献"]).orEmpty(), "").trim()

                val coreMeta = "$name $shortName $yindianPart $atlasPart"
                val isHistKey = langKey in McpDictNormalizer.STANDALONE_HISTORICAL_KEYS ||
                    name in McpDictNormalizer.STANDALONE_HISTORICAL_KEYS
                val isHistorical = isHistKey || McpDictNormalizer.HISTORICAL_INFO_RE.containsMatchIn(coreMeta)
                val isNonIpaMeta = when {
                    isHistorical -> false
                    McpDictNormalizer.NON_IPA_INFO_RE.containsMatchIn(coreMeta) -> true
                    McpDictNormalizer.NON_SINITIC_OR_ORTHO_PART_RE.containsMatchIn(coreMeta) &&
                        !McpDictNormalizer.IPA_EXEMPT_NAME_RE.containsMatchIn("$name $shortName") -> true
                    else -> false
                }
                val isMicro = wordCount in 1 until 500
                val inWide = langKey in mcpColSet

                if (langKey in setOf("廣韻", "GY") || name == "廣韻") {
                    for (slot in McpDictNormalizer.GY_PACKED_SLOTS) {
                        val vLoc = location.ifEmpty { "切韻 / 廣韻音系" }
                        val vPart = yindianPart.ifEmpty { atlasPart }.ifEmpty { "歷史音－中古切韻" }
                        items.add(
                            McpDictDialectRecord(
                                langKey = "廣韻::${slot.slot}",
                                sourceColumn = langKey,
                                packedKind = "gy",
                                packedSlot = slot.slot,
                                historicalKind = "",
                                name = slot.name,
                                shortName = slot.shortName,
                                location = vLoc,
                                province = "历史音",
                                atlasPartition = atlasPart.ifEmpty { "歷史音－中古切韻" },
                                partition = vPart,
                                wordCount = wordCount,
                                tonesMap = tonesMap,
                                toneSummary = "平˧ 上˧˥ 去˥˩ 入˧",
                                sourceBook = sourceBook,
                                reference = reference,
                                inWideTable = inWide,
                                isNonIpaMeta = false,
                                isHistorical = true,
                                isMicro = false,
                                duplicateBuiltinId = slot.duplicateBuiltinId,
                                duplicateKind = slot.duplicateKind,
                                mapLevel = mapLevel,
                                adminLevel = adminLevel,
                                isIsland = false,
                                origIdx = items.size,
                                nameFold = foldZh(slot.name),
                                shortFold = foldZh(slot.shortName),
                                hayFold = foldZh("${slot.name} ${slot.shortName} $vLoc $vPart"),
                            ),
                        )
                    }
                    continue
                }

                if (langKey in setOf("中唐", "ZT") || name == "中唐") {
                    val ztTones = McpDictNormalizer.fillHistoricalEmptyTones(tonesMap, "mc")
                    val tSum = ztTones.entries.filter { it.value.first.isNotEmpty() }.take(8)
                        .joinToString(", ") { "${it.key}:${it.value.first}" }
                        .ifEmpty { "平˧ 上˧˥ 去˥˩ 入˧" }
                    for (slot in McpDictNormalizer.ZT_PACKED_SLOTS) {
                        val vLoc = location.ifEmpty { "中唐韻圖音系" }
                        val vPart = yindianPart.ifEmpty { atlasPart }.ifEmpty { "歷史音－中唐韻圖" }
                        items.add(
                            McpDictDialectRecord(
                                langKey = "中唐::${slot.slot}",
                                sourceColumn = langKey,
                                packedKind = "zt",
                                packedSlot = slot.slot,
                                historicalKind = "",
                                name = slot.name,
                                shortName = slot.shortName,
                                location = vLoc,
                                province = "历史音",
                                atlasPartition = atlasPart.ifEmpty { "歷史音－中唐韻圖" },
                                partition = vPart,
                                wordCount = wordCount,
                                tonesMap = ztTones,
                                toneSummary = tSum,
                                sourceBook = sourceBook,
                                reference = reference,
                                inWideTable = inWide,
                                isNonIpaMeta = false,
                                isHistorical = true,
                                isMicro = false,
                                duplicateBuiltinId = slot.duplicateBuiltinId,
                                duplicateKind = slot.duplicateKind,
                                mapLevel = mapLevel,
                                adminLevel = adminLevel,
                                isIsland = false,
                                origIdx = items.size,
                                nameFold = foldZh(slot.name),
                                shortFold = foldZh(slot.shortName),
                                hayFold = foldZh("${slot.name} ${slot.shortName} $vLoc $vPart"),
                            ),
                        )
                    }
                    continue
                }

                if (langKey in setOf("中原音韻", "ZYYY") || name == "中原音韻") {
                    val zyTones = McpDictNormalizer.fillHistoricalEmptyTones(tonesMap, "zyyy")
                    val tSum = zyTones.entries.filter { it.value.first.isNotEmpty() }.take(8)
                        .joinToString(", ") { "${it.key}:${it.value.first}" }
                        .ifEmpty { "陰平˧ 陽平˧˥ 上˨˩˦ 去˥˩" }
                    for (slot in McpDictNormalizer.ZYYY_PACKED_SLOTS) {
                        val vLoc = location.ifEmpty { "元代北曲官話" }
                        val vPart = yindianPart.ifEmpty { atlasPart }.ifEmpty { "歷史音－中原音韻" }
                        items.add(
                            McpDictDialectRecord(
                                langKey = "中原音韻::${slot.slot}",
                                sourceColumn = langKey,
                                packedKind = "zyyy",
                                packedSlot = slot.slot,
                                historicalKind = "",
                                name = slot.name,
                                shortName = slot.shortName,
                                location = vLoc,
                                province = "历史音",
                                atlasPartition = atlasPart.ifEmpty { "歷史音－近代官話" },
                                partition = vPart,
                                wordCount = wordCount,
                                tonesMap = zyTones,
                                toneSummary = tSum,
                                sourceBook = sourceBook,
                                reference = reference,
                                inWideTable = inWide,
                                isNonIpaMeta = false,
                                isHistorical = true,
                                isMicro = false,
                                duplicateBuiltinId = slot.duplicateBuiltinId,
                                duplicateKind = slot.duplicateKind,
                                mapLevel = mapLevel,
                                adminLevel = adminLevel,
                                isIsland = false,
                                origIdx = items.size,
                                nameFold = foldZh(slot.name),
                                shortFold = foldZh(slot.shortName),
                                hayFold = foldZh("${slot.name} ${slot.shortName} $vLoc $vPart"),
                            ),
                        )
                    }
                    continue
                }

                val keyCombo = "$name $shortName $langKey"
                val histKind = when {
                    BAISHA_RE.containsMatchIn(keyCombo) -> "baisha"
                    ZHENGZHANG_OC_RE.containsMatchIn(keyCombo) ||
                        (isHistorical && OLD_CHINESE_WORD_RE.containsMatchIn("$name $yindianPart")) -> "old_chinese"
                    else -> ""
                }

                if (isHistorical && histKind.isEmpty() && tonesMap.isNotEmpty() && tonesMap.values.any { it.first.isEmpty() }) {
                    tonesMap = McpDictNormalizer.fillHistoricalEmptyTones(tonesMap, "mc")
                }

                var effProvince = province
                var dupBuiltinId = ""
                var dupKind = ""
                if (isHistorical) {
                    if (location.isEmpty() && rawProv.isEmpty()) effProvince = "历史音"
                    for (rule in McpDictNormalizer.BUILTIN_HISTORICAL_DUPLICATE_RULES) {
                        if (rule.pattern.containsMatchIn(keyCombo)) {
                            dupBuiltinId = rule.builtinId
                            dupKind = rule.kind
                            break
                        }
                    }
                } else {
                    for (rule in McpDictNormalizer.BUILTIN_DIALECT_DUPLICATE_RULES) {
                        if (rule.pattern.matches(langKey) || rule.pattern.matches(name)) {
                            dupBuiltinId = rule.builtinId
                            dupKind = rule.kind
                            break
                        }
                    }
                }

                val isTonelessMeta = (!isHistorical) && tonesMap.isNotEmpty() && tonesMap.values.none { it.first.isNotEmpty() }
                val tSum = tonesMap.entries.filter { it.value.first.isNotEmpty() }.take(8)
                    .joinToString(", ") { "${it.key}:${it.value.first}" }
                val dispName = name.ifEmpty { langKey }
                val dispShort = shortName.ifEmpty { dispName }
                val dispPart = yindianPart.ifEmpty { atlasPart }.ifEmpty { if (isHistorical) "歷史音" else "" }

                items.add(
                    McpDictDialectRecord(
                        langKey = langKey,
                        sourceColumn = langKey,
                        packedKind = "",
                        packedSlot = 0,
                        historicalKind = histKind,
                        name = dispName,
                        shortName = dispShort,
                        location = location,
                        province = effProvince,
                        atlasPartition = atlasPart,
                        partition = dispPart,
                        wordCount = wordCount,
                        tonesMap = tonesMap,
                        toneSummary = tSum,
                        sourceBook = sourceBook,
                        reference = reference,
                        inWideTable = inWide,
                        isNonIpaMeta = isNonIpaMeta,
                        isHistorical = isHistorical,
                        isMicro = isMicro,
                        duplicateBuiltinId = dupBuiltinId,
                        duplicateKind = dupKind,
                        mapLevel = mapLevel,
                        adminLevel = adminLevel,
                        isIsland = isIsland,
                        origIdx = items.size,
                        nameFold = foldZh(dispName),
                        shortFold = foldZh(dispShort),
                        hayFold = foldZh("$dispName $dispShort $location $dispPart $atlasPart"),
                        isTonelessMeta = isTonelessMeta,
                    ),
                )
            }

            val langsWordCol = pickCol(langsCols, listOf("字組", "字组", "漢字", "汉字", "字", "hz"))
            val langsLangCol = pickCol(langsCols, listOf("語言", "语言", "簡稱", "简称", "lang"))
            val langsIpaCol = pickCol(langsCols, listOf("讀音", "读音", "ipa", "音"))
            val langsNoteCol = pickOptionalCol(langsCols, listOf("註釋", "注释", "note"))

            fun mapContentCol(colName: String): String =
                if (!langsUseContentFallback || colName.isEmpty()) "" else langsResolved.physicalByLogical[colName].orEmpty()

            val schemaInfo = SchemaInfo(
                hasMcpdict = mcpResolved.present,
                hasLangs = langsResolved.present,
                langsIsFts5 = langsIsFts5,
                langsUseContentFallback = langsUseContentFallback,
                infoCols = infoCols,
                mcpCols = mcpCols,
                langsCols = langsCols,
                charCol = pickCol(mcpCols, listOf("漢字", "汉字", "字", "hz", "char", "unicode")),
                langsWordCol = langsWordCol,
                langsLangCol = langsLangCol,
                langsIpaCol = langsIpaCol,
                langsNoteCol = langsNoteCol,
                langsContentWordCol = mapContentCol(langsWordCol),
                langsContentLangCol = mapContentCol(langsLangCol),
                langsContentIpaCol = mapContentCol(langsIpaCol),
                langsContentNoteCol = mapContentCol(langsNoteCol),
                mcpQueryTable = mcpResolved.physicalTable,
                mcpColToPhysical = mcpResolved.physicalByLogical,
            )
            return schemaInfo to items
        } finally {
            runCatching { db.close() }
        }
    }

    private fun pickOptionalCol(cols: List<String>, candidates: List<String>): String {
        val set = cols.toSet()
        for (c in candidates) {
            if (c in set) return c
        }
        return ""
    }

    private fun loadProbeCacheForFingerprint(fp: String): HashMap<String, McpDictProbeResult> {
        val loadedProbes = HashMap<String, McpDictProbeResult>()
        val pcf = probeCacheFile()
        if (!pcf.isFile) return loadedProbes
        runCatching {
            val pc = compactJson.parseToJsonElement(pcf.readText(Charsets.UTF_8)).jsonObject
            if (pc["fingerprint"]?.jsonPrimitive?.content == fp &&
                pc["cleanerVersion"]?.jsonPrimitive?.intOrNull == MCPDICT_CLEANER_VERSION
            ) {
                val probesObj = pc["probes"]?.jsonObject
                probesObj?.forEach { (k, v) ->
                    val vo = v.jsonObject
                    val tier = vo["synthTier"]?.jsonPrimitive?.content ?: return@forEach
                    val reason = vo["probeReason"]?.jsonPrimitive?.content.orEmpty()
                    val toneless = vo["isToneless"]?.jsonPrimitive?.booleanOrNull ?: false
                    loadedProbes[k] = McpDictProbeResult(tier, reason, isToneless = toneless)
                }
            }
        }
        return loadedProbes
    }

    private fun restoreSavedMount() {
        val sf = stateFile()
        if (!sf.isFile) return
        runCatching {
            val saved = compactJson.parseToJsonElement(sf.readText(Charsets.UTF_8)).jsonObject
            val dbPath = saved["db_path"]?.jsonPrimitive?.content.orEmpty()
            if (dbPath.isEmpty()) return
            val f = File(dbPath)
            if (!f.isFile) return
            val (schemaInfo, items) = inspectAndIndexDb(f)
            val fp = "${f.absolutePath}:${f.length()}:${f.lastModified()}"
            val loadedProbes = loadProbeCacheForFingerprint(fp)
            lock.withLock {
                dbFile = f
                sourcePath = saved["source_path"]?.jsonPrimitive?.content ?: f.absolutePath
                sourceKind = saved["source_kind"]?.jsonPrimitive?.content ?: "db"
                dbFingerprint = fp
                schema = schemaInfo
                infoRows = items
                infoByKey = items.associateBy { it.langKey }
                probeCache = loadedProbes
                extractState = ExtractState(
                    state = "ready",
                    progress = 1.0,
                    message = "已挂载 ${items.size} 个方言/语言点",
                    error = "",
                )
            }
        }
    }

    private fun saveMountState(
        sourcePathVal: String,
        sourceKindVal: String,
        dbFileVal: File,
        sourceSize: Long? = null,
        sourceMtimeMs: Long? = null,
        sourceUriVal: String? = null,
        expectedGen: Int? = null,
    ) {
        if (expectedGen != null && lock.withLock { expectedGen != generation }) return
        cacheDir.mkdirs()
        val payload = buildJsonObject {
            put("source_path", JsonPrimitive(sourcePathVal))
            put("source_kind", JsonPrimitive(sourceKindVal))
            put("db_path", JsonPrimitive(dbFileVal.absolutePath))
            if (!sourceUriVal.isNullOrBlank()) {
                put("source_uri", JsonPrimitive(sourceUriVal))
            }
            put(
                "source_meta",
                buildJsonObject {
                    if (sourceSize != null) put("size", JsonPrimitive(sourceSize))
                    if (sourceMtimeMs != null) put("mtime_ms", JsonPrimitive(sourceMtimeMs))
                },
            )
            put("updated_at", JsonPrimitive(System.currentTimeMillis() / 1000.0))
        }
        val content = jsonParser.encodeToString(JsonObject.serializer(), payload)
        lock.withLock {
            if (expectedGen != null && expectedGen != generation) return
            stateFile().writeText(content, Charsets.UTF_8)
        }
    }

    private fun saveProbeCache(expectedGen: Int? = null) {
        runCatching {
            val fp: String
            val snapshot: Map<String, McpDictProbeResult>
            lock.withLock {
                if (expectedGen != null && expectedGen != generation) return
                fp = dbFingerprint
                if (fp.isEmpty()) return
                snapshot = HashMap(probeCache)
            }
            cacheDir.mkdirs()
            val payload = buildJsonObject {
                put("fingerprint", JsonPrimitive(fp))
                put("cleanerVersion", JsonPrimitive(MCPDICT_CLEANER_VERSION))
                put(
                    "probes",
                    buildJsonObject {
                        for ((k, v) in snapshot) {
                            put(
                                k,
                                buildJsonObject {
                                    put("synthTier", JsonPrimitive(v.synthTier))
                                    put("probeReason", JsonPrimitive(v.probeReason))
                                    put("isToneless", JsonPrimitive(v.isToneless))
                                },
                            )
                        }
                    },
                )
            }
            probeCacheFile().writeText(compactJson.encodeToString(JsonObject.serializer(), payload), Charsets.UTF_8)
        }
    }

    fun statusJson(): JsonObject {
        ensureRestored()
        return lock.withLock {
            val f = dbFile
            val mounted = f != null && f.isFile
            buildJsonObject {
                put("ok", JsonPrimitive(true))
                put("mounted", JsonPrimitive(mounted))
                put("sourcePath", JsonPrimitive(sourcePath))
                put("sourceKind", JsonPrimitive(sourceKind))
                put("dbPath", JsonPrimitive(f?.absolutePath.orEmpty()))
                put("dialectCount", JsonPrimitive(infoRows.size))
                put("cacheDir", JsonPrimitive(cacheDir.absolutePath))
                put(
                    "extraction",
                    buildJsonObject {
                        put("state", JsonPrimitive(extractState.state))
                        put("progress", JsonPrimitive(extractState.progress))
                        put("message", JsonPrimitive(extractState.message))
                        put("error", JsonPrimitive(extractState.error))
                    },
                )
            }
        }
    }

    private fun statusSnapshotLocked(): JsonObject {
        val f = dbFile
        val mounted = f != null && f.isFile
        return buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("mounted", JsonPrimitive(mounted))
            put("sourcePath", JsonPrimitive(sourcePath))
            put("sourceKind", JsonPrimitive(sourceKind))
            put("dbPath", JsonPrimitive(f?.absolutePath.orEmpty()))
            put("dialectCount", JsonPrimitive(infoRows.size))
            put("cacheDir", JsonPrimitive(cacheDir.absolutePath))
            put(
                "extraction",
                buildJsonObject {
                    put("state", JsonPrimitive(extractState.state))
                    put("progress", JsonPrimitive(extractState.progress))
                    put("message", JsonPrimitive(extractState.message))
                    put("error", JsonPrimitive(extractState.error))
                },
            )
        }
    }

    private fun stripQuotes(raw: String): String {
        val s = raw.trim()
        if (s.length >= 2 && ((s.startsWith('"') && s.endsWith('"')) || (s.startsWith('\'') && s.endsWith('\'')))) {
            return s.substring(1, s.length - 1).trim()
        }
        return s
    }

    private fun replaceFileAtomically(tmpFile: File, targetFile: File) {
        runCatching {
            Files.move(
                tmpFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        }.getOrElse {
            if (targetFile.exists()) targetFile.delete()
            if (!tmpFile.renameTo(targetFile)) {
                tmpFile.copyTo(targetFile, overwrite = true)
                tmpFile.delete()
            }
        }
    }

    fun mount(rawPath: String): Pair<Int, JsonObject> {
        markRestoredHandled()
        val cleaned = stripQuotes(rawPath)
        if (cleaned.isEmpty()) {
            throw IllegalArgumentException("请提供本地 MCPDict.APK 或 mcpdict.db 文件路径")
        }
        if (cleaned.any { it.code < 32 }) {
            throw IllegalArgumentException("文件路径包含非法控制字符")
        }

        if (cleaned.startsWith("content://", ignoreCase = true)) {
            return mountContentUri(cleaned)
        }

        if (cleaned.startsWith("\\\\") || cleaned.startsWith("//")) {
            throw IllegalArgumentException("安全限制：拒绝网络共享路径，请使用本机磁盘文件")
        }
        val pathFile = File(cleaned)
        if (!pathFile.isAbsolute) {
            throw IllegalArgumentException("请提供完整的本机绝对路径")
        }
        val dotIdx = pathFile.name.lastIndexOf('.')
        val ext = if (dotIdx >= 0) pathFile.name.substring(dotIdx).lowercase() else ""
        if (ext !in ALLOWED_MCPDICT_EXTENSIONS) {
            throw IllegalArgumentException("仅支持 .apk、.db、.sqlite、.sqlite3 本地文件")
        }
        if (!pathFile.exists()) {
            throw FileNotFoundException("找不到文件：${pathFile.path}")
        }
        if (runCatching { Files.isSymbolicLink(pathFile.toPath()) }.getOrDefault(false)) {
            throw IllegalArgumentException("安全限制：不支持符号链接文件")
        }
        val resolved = pathFile.canonicalFile
        if (runCatching { Files.isSymbolicLink(resolved.toPath()) }.getOrDefault(false) || !resolved.isFile) {
            throw IllegalArgumentException("目标路径不是普通文件")
        }

        if (ext in setOf(".db", ".sqlite", ".sqlite3")) {
            val (schemaInfo, items) = inspectAndIndexDb(resolved)
            val fp = "${resolved.absolutePath}:${resolved.length()}:${resolved.lastModified()}"
            val cachedProbes = loadProbeCacheForFingerprint(fp)
            val committedGen = lock.withLock {
                waitForReadersLocked()
                dbFile = resolved
                sourcePath = resolved.absolutePath
                sourceKind = "db"
                dbFingerprint = fp
                schema = schemaInfo
                infoRows = items
                infoByKey = items.associateBy { it.langKey }
                probeCache = cachedProbes
                extractingSourceKey = ""
                extractState = ExtractState("ready", 1.0, "已挂载 ${items.size} 个方言/语言点", "")
                generation
            }
            saveMountState(resolved.absolutePath, "db", resolved, expectedGen = committedGen)
            return 200 to statusJson()
        }

        // Local .apk mount
        val magic = readMagic(resolved, 4)
        if (!isZipMagic(magic)) {
            throw IllegalArgumentException("APK 文件不是有效的 ZIP 归档")
        }
        val srcSize = resolved.length()
        val srcMtime = resolved.lastModified()

        ZipFile(resolved).use { zf ->
            val entry = zf.getEntry(APK_DB_MEMBER)
                ?: throw IllegalArgumentException("该 APK 未包含 $APK_DB_MEMBER，请确认是否为汉字音典官方 APK")
            if (".." in entry.name || "\\" in entry.name || entry.name.startsWith("/")) {
                throw IllegalArgumentException("APK 内数据库路径不安全")
            }
            if (entry.size > MAX_APK_DB_UNCOMPRESSED_BYTES) {
                throw IllegalArgumentException("APK 内数据库超过 1.5 GB 解压安全上限")
            }
        }

        val cachedDb = cachedDbFile()
        val sf = stateFile()
        if (cachedDb.isFile && sf.isFile) {
            runCatching {
                val saved = compactJson.parseToJsonElement(sf.readText(Charsets.UTF_8)).jsonObject
                val sm = saved["source_meta"]?.jsonObject
                if (
                    saved["source_path"]?.jsonPrimitive?.content == resolved.absolutePath &&
                    sm?.get("size")?.jsonPrimitive?.longOrNull == srcSize &&
                    sm["mtime_ms"]?.jsonPrimitive?.longOrNull == srcMtime
                ) {
                    val (schemaInfo, items) = inspectAndIndexDb(cachedDb)
                    val fp = "${cachedDb.absolutePath}:${cachedDb.length()}:${cachedDb.lastModified()}"
                    val cachedProbes = loadProbeCacheForFingerprint(fp)
                    lock.withLock {
                        waitForReadersLocked()
                        dbFile = cachedDb
                        sourcePath = resolved.absolutePath
                        sourceKind = "apk"
                        dbFingerprint = fp
                        schema = schemaInfo
                        infoRows = items
                        infoByKey = items.associateBy { it.langKey }
                        probeCache = cachedProbes
                        extractState = ExtractState("ready", 1.0, "已复用缓存数据库（${items.size} 点）", "")
                    }
                    return 200 to statusJson()
                }
            }
        }

        val srcKey = "apk:${resolved.absolutePath}:$srcSize:$srcMtime"
        val targetGen: Int
        lock.withLock {
            if (extractState.state == "extracting" && extractingSourceKey == srcKey) {
                return 202 to statusJson()
            }
            waitForReadersLocked()
            targetGen = generation
            dbFile = null
            infoRows = emptyList()
            infoByKey = emptyMap()
            extractingSourceKey = srcKey
            extractState = ExtractState("extracting", 0.0, "正在从 APK 提取 mcpdict.db…", "")
        }

        Thread(
            {
                val tmpDb = File(cacheDir, "mcpdict_$targetGen.db.tmp")
                try {
                    cacheDir.mkdirs()
                    if (tmpDb.exists()) tmpDb.delete()
                    ZipFile(resolved).use { zf ->
                        val entry = zf.getEntry(APK_DB_MEMBER)
                            ?: error("APK 未包含 $APK_DB_MEMBER")
                        val total = maxOf(1L, entry.size)
                        var written = 0L
                        val buf = ByteArray(1024 * 1024)
                        zf.getInputStream(entry).use { src ->
                            FileOutputStream(tmpDb).use { dst ->
                                while (true) {
                                    if (lock.withLock { targetGen != generation }) return@Thread
                                    val n = src.read(buf)
                                    if (n <= 0) break
                                    written += n
                                    if (written > MAX_APK_DB_UNCOMPRESSED_BYTES) {
                                        error("APK 数据库解压超过 1.5 GB 安全上限")
                                    }
                                    dst.write(buf, 0, n)
                                    val progress = min(0.95, round((written.toDouble() / total.toDouble()) * 1000.0) / 1000.0)
                                    lock.withLock {
                                        if (targetGen == generation) {
                                            extractState = extractState.copy(progress = progress)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    val (schemaInfo, items) = inspectAndIndexDb(tmpDb)
                    var committed = false
                    lock.withLock {
                        if (targetGen != generation) return@withLock
                        waitForReadersLocked()
                        val commitGen = generation
                        replaceFileAtomically(tmpDb, cachedDb)
                        val fp = "${cachedDb.absolutePath}:${cachedDb.length()}:${cachedDb.lastModified()}"
                        dbFile = cachedDb
                        sourcePath = resolved.absolutePath
                        sourceKind = "apk"
                        dbFingerprint = fp
                        schema = schemaInfo
                        infoRows = items
                        infoByKey = items.associateBy { it.langKey }
                        probeCache = HashMap()
                        extractingSourceKey = ""
                        extractState = ExtractState("ready", 1.0, "已就绪（${items.size} 个方言/语言点）", "")
                        saveMountState(resolved.absolutePath, "apk", cachedDb, srcSize, srcMtime, expectedGen = commitGen)
                        committed = true
                    }
                    if (!committed && tmpDb.exists()) runCatching { tmpDb.delete() }
                } catch (t: Throwable) {
                    lock.withLock {
                        if (targetGen == generation) {
                            extractingSourceKey = ""
                            extractState = ExtractState("error", 0.0, "APK 提取失败", t.message ?: "提取失败")
                        }
                    }
                } finally {
                    if (tmpDb.exists()) runCatching { tmpDb.delete() }
                }
            },
            "vf-mcpdict-apk-extract-$targetGen",
        ).apply { isDaemon = true }.start()

        return 202 to statusJson()
    }

    private fun mountContentUri(uriString: String): Pair<Int, JsonObject> {
        val opener = contentOpener ?: throw IllegalStateException("Android 文件内容访问器未初始化")
        val meta = opener.queryMeta(uriString)
        val displayLabel = meta?.displayName?.ifBlank { null } ?: uriString

        val cachedDb = cachedDbFile()
        val sf = stateFile()
        if (cachedDb.isFile && sf.isFile && meta?.sizeBytes != null && meta.sizeBytes > 0L) {
            runCatching {
                val saved = compactJson.parseToJsonElement(sf.readText(Charsets.UTF_8)).asJsonObjectOrNull()
                val sm = saved?.get("source_meta")?.asJsonObjectOrNull()
                if (
                    saved?.get("source_uri").stringOrNull() == uriString &&
                    saved?.get("source_path").stringOrNull() == displayLabel &&
                    sm?.get("size")?.jsonPrimitive?.longOrNull == meta.sizeBytes
                ) {
                    val (schemaInfo, items) = inspectAndIndexDb(cachedDb)
                    val fp = "${cachedDb.absolutePath}:${cachedDb.length()}:${cachedDb.lastModified()}"
                    val cachedProbes = loadProbeCacheForFingerprint(fp)
                    lock.withLock {
                        waitForReadersLocked()
                        dbFile = cachedDb
                        sourcePath = displayLabel
                        sourceKind = saved["source_kind"].stringOrNull() ?: "apk"
                        dbFingerprint = fp
                        schema = schemaInfo
                        infoRows = items
                        infoByKey = items.associateBy { it.langKey }
                        probeCache = cachedProbes
                        extractingSourceKey = ""
                        extractState = ExtractState("ready", 1.0, "已复用缓存数据库（${items.size} 点）", "")
                    }
                    return 200 to statusJson()
                }
            }
        }

        val magic = opener.openInputStream(uriString)?.use { stream ->
            val buf = ByteArray(16)
            var pos = 0
            while (pos < 16) {
                val n = stream.read(buf, pos, 16 - pos)
                if (n <= 0) break
                pos += n
            }
            buf.copyOf(pos)
        } ?: throw FileNotFoundException("无法读取所选系统文件")

        if (isSqliteMagic(magic)) {
            val tmpDb = File(cacheDir, "mcpdict_sql_${System.nanoTime()}.db.tmp")
            cacheDir.mkdirs()
            if (tmpDb.exists()) tmpDb.delete()
            val schemaInfo: SchemaInfo
            val items: List<McpDictDialectRecord>
            try {
                opener.openInputStream(uriString)?.use { src ->
                    FileOutputStream(tmpDb).use { dst ->
                        val buf = ByteArray(256 * 1024)
                        var written = 0L
                        while (true) {
                            val n = src.read(buf)
                            if (n <= 0) break
                            written += n
                            if (written > MAX_APK_DB_UNCOMPRESSED_BYTES) {
                                throw IllegalArgumentException("SQLite 文件超过 1.5 GB 安全上限")
                            }
                            dst.write(buf, 0, n)
                        }
                    }
                } ?: throw FileNotFoundException("无法打开所选 SQLite 文件流")
                val inspected = inspectAndIndexDb(tmpDb)
                schemaInfo = inspected.first
                items = inspected.second
                lock.withLock {
                    waitForReadersLocked()
                    val commitGen = generation
                    replaceFileAtomically(tmpDb, cachedDb)
                    val fp = "${cachedDb.absolutePath}:${cachedDb.length()}:${cachedDb.lastModified()}"
                    dbFile = cachedDb
                    sourcePath = displayLabel
                    sourceKind = "db"
                    dbFingerprint = fp
                    schema = schemaInfo
                    infoRows = items
                    infoByKey = items.associateBy { it.langKey }
                    probeCache = HashMap()
                    extractingSourceKey = ""
                    extractState = ExtractState("ready", 1.0, "已挂载 ${items.size} 个方言/语言点", "")
                    saveMountState(displayLabel, "db", cachedDb, meta?.sizeBytes, null, uriString, expectedGen = commitGen)
                }
            } finally {
                if (tmpDb.exists()) runCatching { tmpDb.delete() }
            }
            return 200 to statusJson()
        }

        if (!isZipMagic(magic)) {
            throw IllegalArgumentException("所选文件既不是有效 SQLite 3 数据库也不是 MCPDict APK")
        }

        val srcKey = "saf:$uriString:${meta?.sizeBytes ?: -1L}:$displayLabel"
        val targetGen: Int
        lock.withLock {
            if (extractState.state == "extracting" && extractingSourceKey == srcKey) {
                return 202 to statusJson()
            }
            waitForReadersLocked()
            targetGen = generation
            dbFile = null
            infoRows = emptyList()
            infoByKey = emptyMap()
            extractingSourceKey = srcKey
            extractState = ExtractState("extracting", 0.0, "正在从所选 APK 流式提取 mcpdict.db…", "")
        }

        Thread(
            {
                val tmpDb = File(cacheDir, "mcpdict_$targetGen.db.tmp")
                try {
                    cacheDir.mkdirs()
                    if (tmpDb.exists()) tmpDb.delete()
                    var found = false
                    opener.openInputStream(uriString)?.use { rawIn ->
                        ZipInputStream(rawIn).use { zis ->
                            while (true) {
                                if (lock.withLock { targetGen != generation }) return@Thread
                                val entry = zis.nextEntry ?: break
                                if (entry.name == APK_DB_MEMBER) {
                                    if (".." in entry.name || "\\" in entry.name || entry.name.startsWith("/")) {
                                        error("APK 内数据库路径不安全")
                                    }
                                    if (entry.size > MAX_APK_DB_UNCOMPRESSED_BYTES) {
                                        error("APK 内数据库超过 1.5 GB 解压安全上限")
                                    }
                                    found = true
                                    val expected = entry.size
                                    var written = 0L
                                    val buf = ByteArray(1024 * 1024)
                                    FileOutputStream(tmpDb).use { dst ->
                                        while (true) {
                                            if (lock.withLock { targetGen != generation }) return@Thread
                                            val n = zis.read(buf)
                                            if (n <= 0) break
                                            written += n
                                            if (written > MAX_APK_DB_UNCOMPRESSED_BYTES) {
                                                error("APK 数据库解压超过 1.5 GB 安全上限")
                                            }
                                            dst.write(buf, 0, n)
                                            val p = if (expected > 0L) {
                                                min(0.95, round((written.toDouble() / expected.toDouble()) * 1000.0) / 1000.0)
                                            } else {
                                                min(0.90, 0.1 + round((written / (100.0 * 1024.0 * 1024.0)) * 1000.0) / 1000.0)
                                            }
                                            lock.withLock {
                                                if (targetGen == generation) {
                                                    extractState = extractState.copy(progress = p)
                                                }
                                            }
                                        }
                                    }
                                    break
                                }
                                zis.closeEntry()
                            }
                        }
                    } ?: error("无法打开所选 APK 文件流")

                    if (!found) {
                        error("该 APK 未包含 $APK_DB_MEMBER，请确认是否为汉字音典官方 APK")
                    }
                    val (schemaInfo, items) = inspectAndIndexDb(tmpDb)
                    var committed = false
                    lock.withLock {
                        if (targetGen != generation) return@withLock
                        waitForReadersLocked()
                        val commitGen = generation
                        replaceFileAtomically(tmpDb, cachedDb)
                        val fp = "${cachedDb.absolutePath}:${cachedDb.length()}:${cachedDb.lastModified()}"
                        dbFile = cachedDb
                        sourcePath = displayLabel
                        sourceKind = "apk"
                        dbFingerprint = fp
                        schema = schemaInfo
                        infoRows = items
                        infoByKey = items.associateBy { it.langKey }
                        probeCache = HashMap()
                        extractingSourceKey = ""
                        extractState = ExtractState("ready", 1.0, "已就绪（${items.size} 个方言/语言点）", "")
                        saveMountState(displayLabel, "apk", cachedDb, meta?.sizeBytes, null, uriString, expectedGen = commitGen)
                        committed = true
                    }
                    if (!committed && tmpDb.exists()) runCatching { tmpDb.delete() }
                } catch (t: Throwable) {
                    lock.withLock {
                        if (targetGen == generation) {
                            extractingSourceKey = ""
                            extractState = ExtractState("error", 0.0, "APK 提取失败", t.message ?: "提取失败")
                        }
                    }
                } finally {
                    if (tmpDb.exists()) runCatching { tmpDb.delete() }
                }
            },
            "vf-mcpdict-saf-extract-$targetGen",
        ).apply { isDaemon = true }.start()

        return 202 to statusJson()
    }

    fun unmount(deleteCache: Boolean = false): JsonObject {
        markRestoredHandled()
        lock.withLock {
            waitForReadersLocked()
            dbFile = null
            sourcePath = ""
            sourceKind = ""
            dbFingerprint = ""
            schema = null
            infoRows = emptyList()
            infoByKey = emptyMap()
            probeCache = HashMap()
            extractingSourceKey = ""
            extractState = ExtractState("idle", 0.0, "已卸载", "")
        }
        runCatching { stateFile().delete() }
        if (deleteCache) {
            for (f in listOf(cachedDbFile(), probeCacheFile(), File(cacheDir, "mcpdict.db.tmp"))) {
                runCatching { if (f.exists()) f.delete() }
            }
            cacheDir.listFiles { _, name -> name.startsWith("mcpdict_") && name.endsWith(".db.tmp") }
                ?.forEach { f -> runCatching { f.delete() } }
        }
        return statusJson()
    }

    private fun verifyMcpDictCandidate(path: File): String? {
        return runCatching {
            if (Files.isSymbolicLink(path.toPath()) || !path.isFile) return@runCatching null
            val ext = path.name.substringAfterLast('.', "").lowercase().let { if (it.isEmpty()) "" else ".$it" }
            if (ext !in ALLOWED_MCPDICT_EXTENSIONS) return@runCatching null
            if (ext == ".apk") {
                if (!isZipMagic(readMagic(path, 4))) return@runCatching null
                ZipFile(path).use { zf ->
                    return@runCatching if (zf.getEntry(APK_DB_MEMBER) != null) "apk" else null
                }
            }
            if (!isSqliteMagic(readMagic(path, 16))) return@runCatching null
            val db = dbFactory.openReadOnly(path)
            try {
                val tables = db.query("SELECT name FROM sqlite_master WHERE type IN ('table', 'view')")
                    .mapNotNull { it.firstOrNull()?.trim() }
                    .toSet()
                if ("info" in tables && ("mcpdict" in tables || "langs" in tables)) "db" else null
            } finally {
                runCatching { db.close() }
            }
        }.getOrNull()
    }

    fun scanDownloads(filenameHint: String = "", extraDirs: List<File>? = null): JsonObject {
        val hintRaw = filenameHint.trim()
        val hintName = if (hintRaw.isNotEmpty()) File(hintRaw).name.lowercase() else ""
        val searchRoots = extraDirs ?: defaultDownloadDirsProvider()

        data class RawCandidate(
            val exactRank: Int,
            val priorityRank: Int,
            val negMtime: Long,
            val file: File,
        )

        val rawFiles = ArrayList<RawCandidate>()
        val seenPaths = HashSet<String>()
        val visitedDirs = HashSet<String>()
        var dirsVisited = 0

        for (root in searchRoots) {
            if (!root.isDirectory || Files.isSymbolicLink(root.toPath())) continue
            val resolvedRoot = runCatching { root.canonicalPath }.getOrNull() ?: continue
            if (!visitedDirs.add(resolvedRoot)) continue
            val queue = ArrayDeque<Pair<File, Int>>()
            queue.add(root to 0)
            while (queue.isNotEmpty() && dirsVisited < MAX_DOWNLOAD_SCAN_DIRS) {
                val (curDir, depth) = queue.removeFirst()
                dirsVisited++
                val children = runCatching { curDir.listFiles() }.getOrNull() ?: continue
                for (entry in children) {
                    if (Files.isSymbolicLink(entry.toPath())) continue
                    val name = entry.name
                    if (name.startsWith(".")) continue
                    if (entry.isDirectory) {
                        if (depth < MAX_DOWNLOAD_SCAN_DEPTH) {
                            val rDir = runCatching { entry.canonicalPath }.getOrNull() ?: continue
                            if (visitedDirs.add(rDir)) {
                                queue.add(entry to (depth + 1))
                            }
                        }
                        continue
                    }
                    if (!entry.isFile) continue
                    val ext = name.substringAfterLast('.', "").lowercase().let { if (it.isEmpty()) "" else ".$it" }
                    if (ext !in ALLOWED_MCPDICT_EXTENSIONS) continue
                    val resolved = runCatching { entry.canonicalFile }.getOrNull() ?: continue
                    if (!seenPaths.add(resolved.path)) continue
                    val lname = resolved.name.lowercase()
                    val exactRank = if (hintName.isNotEmpty() && lname == hintName) 0 else 1
                    val prioRank = if (ext == ".apk" || "mcpdict" in lname || "音典" in lname || "漢字" in lname) 0 else 1
                    rawFiles.add(RawCandidate(exactRank, prioRank, -resolved.lastModified(), resolved))
                }
            }
        }

        rawFiles.sortWith(compareBy<RawCandidate> { it.exactRank }.thenBy { it.priorityRank }.thenBy { it.negMtime })
        val candidates = buildJsonArray {
            var emitted = 0
            for (rc in rawFiles.take(MAX_DOWNLOAD_SCAN_FILES)) {
                val kind = verifyMcpDictCandidate(rc.file) ?: continue
                add(
                    buildJsonObject {
                        put("path", JsonPrimitive(rc.file.path))
                        put("name", JsonPrimitive(rc.file.name))
                        put("sizeBytes", JsonPrimitive(rc.file.length()))
                        put("mtimeMs", JsonPrimitive(rc.file.lastModified()))
                        put("kind", JsonPrimitive(kind))
                        put("exactMatch", JsonPrimitive(hintName.isNotEmpty() && rc.exactRank == 0))
                    },
                )
                emitted++
                if (emitted >= MAX_DOWNLOAD_CANDIDATES) break
            }
        }

        return buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("downloadsDir", JsonPrimitive(searchRoots.firstOrNull()?.path.orEmpty()))
            put("candidates", candidates)
        }
    }

    private fun fetchProbeSamples(
        item: McpDictDialectRecord,
        currentSchema: SchemaInfo,
        db: McpSqliteDb,
    ): List<String> {
        val srcCol = item.sourceColumn.ifEmpty { item.langKey }
        val samples = ArrayList<String>()
        if (item.inWideTable && currentSchema.hasMcpdict) {
            if (srcCol !in currentSchema.mcpCols.toSet()) return emptyList()
            val tblQ = quoteIdent(currentSchema.mcpQueryTable)
            val colQ = quoteIdent(currentSchema.mcpPhysCol(srcCol))
            val rows = db.query("SELECT $colQ FROM $tblQ WHERE $colQ IS NOT NULL AND $colQ != '' LIMIT 120")
            for (r in rows) {
                val cell = r.firstOrNull()
                if (!cell.isNullOrEmpty()) samples.add(cell)
            }
            return samples
        }
        if (currentSchema.hasLangs) {
            if (currentSchema.langsUseContentFallback &&
                currentSchema.langsContentLangCol.isNotEmpty() &&
                currentSchema.langsContentIpaCol.isNotEmpty()
            ) {
                val lCol = quoteIdent(currentSchema.langsContentLangCol)
                val iCol = quoteIdent(currentSchema.langsContentIpaCol)
                val rows = db.query(
                    "SELECT $iCol FROM langs_content WHERE $lCol = ? AND $iCol IS NOT NULL AND $iCol != '' LIMIT 120",
                    arrayOf(srcCol),
                )
                for (r in rows) {
                    val cell = r.firstOrNull()
                    if (!cell.isNullOrEmpty()) samples.add(cell)
                }
                return samples
            }
            val lCol = quoteIdent(currentSchema.langsLangCol)
            val iCol = quoteIdent(currentSchema.langsIpaCol)
            val rows = if (currentSchema.langsIsFts5) {
                val ftsLang = "\"" + srcCol.replace("\"", "\"\"") + "\""
                runCatching {
                    db.query(
                        "SELECT $iCol FROM langs WHERE $lCol MATCH ? AND $lCol = ? AND $iCol IS NOT NULL AND $iCol != '' LIMIT 120",
                        arrayOf(ftsLang, srcCol),
                    )
                }.getOrElse {
                    db.query(
                        "SELECT $iCol FROM langs WHERE $lCol = ? AND $iCol IS NOT NULL AND $iCol != '' LIMIT 120",
                        arrayOf(srcCol),
                    )
                }
            } else {
                db.query(
                    "SELECT $iCol FROM langs WHERE $lCol = ? AND $iCol IS NOT NULL AND $iCol != '' LIMIT 120",
                    arrayOf(srcCol),
                )
            }
            for (r in rows) {
                val cell = r.firstOrNull()
                if (!cell.isNullOrEmpty()) samples.add(cell)
            }
        }
        return samples
    }

    private fun probeDialect(
        item: McpDictDialectRecord,
        existingDb: McpSqliteDb? = null,
        expectedGen: Int? = null,
    ): McpDictProbeResult {
        val langKey = item.langKey
        lock.withLock {
            if (expectedGen != null && expectedGen != generation) {
                throw FileNotFoundException("数据库挂载状态已变更，请重试")
            }
            probeCache[langKey]?.let { return it }
        }
        if (item.isNonIpaMeta) {
            val res = McpDictProbeResult("lookup_only", "词表元数据标注为字书/编码或非 IPA 拼写方案", isToneless = item.isTonelessMeta)
            lock.withLock {
                if (expectedGen == null || generation == expectedGen) {
                    probeCache[langKey] = res
                }
            }
            return res
        }

        val currentSchema: SchemaInfo
        val resolvedGen: Int
        lock.withLock {
            if (dbFile == null || !dbFile!!.isFile) throw FileNotFoundException("尚未挂载本地汉字音典数据库")
            if (expectedGen != null && expectedGen != generation) {
                throw FileNotFoundException("数据库挂载状态已变更，请重试")
            }
            currentSchema = schema ?: throw FileNotFoundException("尚未挂载本地汉字音典数据库")
            resolvedGen = expectedGen ?: generation
        }
        val srcCol = item.sourceColumn.ifEmpty { langKey }
        if (item.inWideTable && currentSchema.hasMcpdict && srcCol !in currentSchema.mcpCols.toSet()) {
            return McpDictProbeResult("lookup_only", "数据表列白名单未收录", isToneless = item.isTonelessMeta)
        }

        val samples = if (existingDb != null) {
            fetchProbeSamples(item, currentSchema, existingDb)
        } else {
            withReadDb { roDb -> fetchProbeSamples(item, currentSchema, roDb) }
        }

        val res = McpDictNormalizer.evaluateProbeSamples(item, samples)
        lock.withLock {
            if (generation == resolvedGen && dbFile != null) {
                probeCache[langKey] = res
            }
        }
        return res
    }

    private fun rankItemForQuery(item: McpDictDialectRecord, qRaw: String, qFold: String): List<Comparable<*>> {
        val nameL = item.name.lowercase()
        val shortL = item.shortName.lowercase()
        val nameF = item.nameFold.ifEmpty { nameL }
        val shortF = item.shortFold.ifEmpty { shortL }
        val suffixes = listOf("", "話", "话", "閒話", "闲话", "白話", "白话", "話語", "话语")
        val exactRaw = (shortL == qRaw) || suffixes.any { s -> nameL == "$qRaw$s" }
        val exactFold = (shortF == qFold) || suffixes.any { s -> nameF == "$qFold$s" }
        val tier = when {
            exactRaw || exactFold -> 0
            shortL.startsWith(qRaw) || nameL.startsWith(qRaw) || shortF.startsWith(qFold) || nameF.startsWith(qFold) -> 1
            qRaw in shortL || qRaw in nameL || qFold in shortF || qFold in nameF -> 2
            else -> 3
        }
        val islandRank = if (item.isIsland) 1 else 0
        val adminRank = if (listOf("省會", "省会", "省級", "省级", "地級", "地级").any { it in item.adminLevel }) 0 else 1
        return listOf(tier, islandRank, -item.mapLevel, adminRank, nameL.length, -item.wordCount, item.origIdx)
    }

    private fun compareRanks(a: List<Comparable<*>>, b: List<Comparable<*>>): Int {
        for (i in 0 until min(a.size, b.size)) {
            @Suppress("UNCHECKED_CAST")
            val cmp = (a[i] as Comparable<Any>).compareTo(b[i] as Any)
            if (cmp != 0) return cmp
        }
        return a.size.compareTo(b.size)
    }

    private fun publicItemMeta(
        item: McpDictDialectRecord,
        withProbe: Boolean,
        existingDb: McpSqliteDb? = null,
        expectedGen: Int? = null,
    ): JsonObject {
        val probe = if (withProbe) {
            probeDialect(item, existingDb, expectedGen)
        } else {
            lock.withLock { probeCache[item.langKey] }
        }
        val synthTier: String
        val probeReason: String
        if (probe == null) {
            synthTier = if (item.isNonIpaMeta) "lookup_only" else "ipa_ready"
            probeReason = if (item.isNonIpaMeta) "词表元数据标注为非 IPA 方案" else ""
        } else {
            synthTier = probe.synthTier
            probeReason = probe.probeReason
        }
        return buildJsonObject {
            put("langKey", JsonPrimitive(item.langKey))
            put("name", JsonPrimitive(item.name))
            put("shortName", JsonPrimitive(item.shortName))
            put("location", JsonPrimitive(item.location))
            put("province", JsonPrimitive(item.province))
            put("atlasPartition", JsonPrimitive(item.atlasPartition))
            put("partition", JsonPrimitive(item.partition))
            put("wordCount", JsonPrimitive(item.wordCount))
            put("toneSummary", JsonPrimitive(item.toneSummary))
            put("sourceBook", JsonPrimitive(item.sourceBook))
            put("reference", JsonPrimitive(item.reference))
            put("isHistorical", JsonPrimitive(item.isHistorical))
            put("isMicro", JsonPrimitive(item.isMicro))
            put("isToneless", JsonPrimitive(probe?.isToneless ?: item.isTonelessMeta))
            put("synthTier", JsonPrimitive(synthTier))
            put("probeReason", JsonPrimitive(probeReason))
            put("duplicateBuiltinId", JsonPrimitive(item.duplicateBuiltinId))
            put("duplicateKind", JsonPrimitive(item.duplicateKind))
        }
    }

    fun getCatalog(
        groupBy: String = "province",
        region: String = "",
        partition: String = "",
        query: String = "",
        ipaOnly: Boolean = true,
        historyOnly: Boolean = false,
        hideBuiltinDups: Boolean = false,
        langKeys: List<String>? = null,
        limit: Int = 120,
        offset: Int = 0,
    ): JsonObject {
        ensureRestored()
        val rows: List<McpDictDialectRecord>
        val probeSnap: Map<String, McpDictProbeResult>
        lock.withLock {
            rows = infoRows.toList()
            probeSnap = HashMap(probeCache)
        }
        if (rows.isEmpty()) {
            return buildJsonObject {
                put("ok", JsonPrimitive(true))
                put("total", JsonPrimitive(0))
                put("facets", JsonArray(emptyList()))
                put("items", JsonArray(emptyList()))
            }
        }
        val keySet = langKeys?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
        val qRaw = query.trim().lowercase()
        val qFold = if (qRaw.isNotEmpty()) foldZh(query.trim()) else ""
        val filtered = ArrayList<McpDictDialectRecord>()
        val facetCounts = HashMap<String, Int>()

        for (item in rows) {
            if (keySet != null && item.langKey !in keySet) continue
            val cachedProbe = probeSnap[item.langKey]
            if (ipaOnly) {
                if (item.isNonIpaMeta) continue
                if (cachedProbe != null && cachedProbe.synthTier == "lookup_only") continue
            }
            if (historyOnly && !item.isHistorical) continue
            if (hideBuiltinDups && item.duplicateKind == "exact") continue
            val facetVal = when (groupBy) {
                "province" -> item.province
                "atlas" -> item.atlasPartition.ifEmpty { "未分区" }
                else -> item.partition.ifEmpty { "未分区" }
            }
            facetCounts[facetVal] = (facetCounts[facetVal] ?: 0) + 1
            if (region.isNotEmpty() && item.province != region) continue
            if (partition.isNotEmpty() && item.atlasPartition != partition && item.partition != partition) continue
            if (qRaw.isNotEmpty()) {
                val hayRaw = "${item.name} ${item.shortName} ${item.location} ${item.partition} ${item.atlasPartition}".lowercase()
                val hayFold = item.hayFold.ifEmpty { hayRaw }
                if (qRaw !in hayRaw && qFold !in hayFold) continue
            }
            filtered.add(item)
        }

        if (qRaw.isNotEmpty() && filtered.isNotEmpty()) {
            filtered.sortWith { a, b -> compareRanks(rankItemForQuery(a, qRaw, qFold), rankItemForQuery(b, qRaw, qFold)) }
        }

        val sortedFacets = facetCounts.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        val effOffset = offset.coerceAtLeast(0)
        val effLimit = limit.coerceIn(1, 300)
        val sliced = if (effOffset >= filtered.size) {
            emptyList()
        } else {
            filtered.subList(effOffset, min(filtered.size, effOffset + effLimit))
        }

        return buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("total", JsonPrimitive(filtered.size))
            put(
                "facets",
                buildJsonArray {
                    for ((k, v) in sortedFacets) {
                        add(buildJsonObject { put("name", JsonPrimitive(k)); put("count", JsonPrimitive(v)) })
                    }
                },
            )
            put(
                "items",
                buildJsonArray {
                    for (item in sliced) add(publicItemMeta(item, withProbe = false))
                },
            )
        }
    }

    suspend fun lookupChar(
        rawChar: String,
        region: String = "",
        partition: String = "",
        query: String = "",
        ipaOnly: Boolean = true,
        historyOnly: Boolean = false,
        hideBuiltinDups: Boolean = false,
        langKeys: List<String>? = null,
        limit: Int = 100,
        offset: Int = 0,
    ): JsonObject {
        ensureRestored()
        val ch = rawChar.trim()
        if (ch.isEmpty()) {
            return buildJsonObject {
                put("ok", JsonPrimitive(true))
                put("char", JsonPrimitive(""))
                put("variants", JsonArray(emptyList()))
                put("total", JsonPrimitive(0))
                put("totalApproximate", JsonPrimitive(false))
                put("items", JsonArray(emptyList()))
            }
        }
        val firstCh = String(Character.toChars(ch.codePointAt(0)))
        val variantsMap = loadCharVariants()
        val candChars = ArrayList<String>().apply { add(firstCh) }
        variantsMap[firstCh]?.sorted()?.forEach { v ->
            if (v !in candChars) candChars.add(v)
        }
        val candSet = candChars.toSet()
        val keySet = langKeys?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
        val qRaw = query.trim().lowercase()
        val qFold = if (qRaw.isNotEmpty()) foldZh(query.trim()) else ""

        val currentSchema: SchemaInfo
        val currentRows: List<McpDictDialectRecord>
        val probeSnap: Map<String, McpDictProbeResult>
        val genSnap: Int
        lock.withLock {
            val f = dbFile
            if (f == null || !f.isFile) {
                throw FileNotFoundException("尚未挂载本地汉字音典数据库")
            }
            currentSchema = schema ?: throw FileNotFoundException("尚未挂载本地汉字音典数据库")
            currentRows = infoRows.toList()
            probeSnap = HashMap(probeCache)
            genSnap = generation
        }
        val hasWideDialects = currentRows.any { it.inWideTable }

        val rawByLang = LinkedHashMap<String, ArrayList<Pair<String, String>>>()
        var probeDirty = false
        val emitted = ArrayList<JsonObject>()
        var remainingApprox = 0
        var totalApproximate = false
        val effOffset = offset.coerceAtLeast(0)
        val effLimit = limit.coerceIn(1, 300)
        val targetCount = effOffset + effLimit

        withReadDb { db ->
            if (currentSchema.hasMcpdict && currentSchema.charCol.isNotEmpty() && hasWideDialects) {
                val tblQ = quoteIdent(currentSchema.mcpQueryTable)
                val queryCols = currentSchema.mcpCols
                val selectExpr = queryCols.joinToString(", ") { quoteIdent(currentSchema.mcpPhysCol(it)) }
                val charColQ = quoteIdent(currentSchema.mcpPhysCol(currentSchema.charCol))
                val placeholders = candChars.joinToString(", ") { "?" }
                val (_, rows) = db.queryWithColumns(
                    "SELECT $selectExpr FROM $tblQ WHERE $charColQ IN ($placeholders)",
                    candChars.toTypedArray(),
                )
                val cols = queryCols
                val charColIdx = cols.indexOf(currentSchema.charCol)
                val sortedRows = if (charColIdx >= 0) {
                    rows.sortedBy { if (it.getOrNull(charColIdx) == firstCh) 0 else 1 }
                } else {
                    rows
                }
                for (row in sortedRows) {
                    for (cIdx in cols.indices) {
                        val col = cols[cIdx]
                        if (col == currentSchema.charCol) continue
                        val value = row.getOrNull(cIdx)
                        if (!value.isNullOrEmpty()) {
                            rawByLang.getOrPut(col) { ArrayList() }.add(value to "")
                        }
                    }
                }
            }

            if (currentSchema.hasLangs) {
                val rows: List<List<String?>> = if (
                    currentSchema.langsUseContentFallback &&
                    currentSchema.langsContentWordCol.isNotEmpty() &&
                    currentSchema.langsContentLangCol.isNotEmpty() &&
                    currentSchema.langsContentIpaCol.isNotEmpty()
                ) {
                    val wCol = quoteIdent(currentSchema.langsContentWordCol)
                    val lCol = quoteIdent(currentSchema.langsContentLangCol)
                    val iCol = quoteIdent(currentSchema.langsContentIpaCol)
                    val nSel = if (currentSchema.langsContentNoteCol.isNotEmpty()) {
                        ", ${quoteIdent(currentSchema.langsContentNoteCol)}"
                    } else {
                        ", ''"
                    }
                    val collected = ArrayList<List<String?>>()
                    for (batch in candChars.chunked(12)) {
                        val likeWhere = batch.joinToString(" OR ") { "$wCol LIKE ? ESCAPE '\\'" }
                        val likeArgs = batch.map { "%${escapeLikePattern(it)}%" }.toTypedArray()
                        collected.addAll(db.query("SELECT $wCol, $lCol, $iCol$nSel FROM langs_content WHERE $likeWhere", likeArgs))
                    }
                    collected
                } else {
                    val wCol = quoteIdent(currentSchema.langsWordCol)
                    val lCol = quoteIdent(currentSchema.langsLangCol)
                    val iCol = quoteIdent(currentSchema.langsIpaCol)
                    val nSel = if (currentSchema.langsNoteCol.isNotEmpty()) {
                        ", ${quoteIdent(currentSchema.langsNoteCol)}"
                    } else {
                        ", ''"
                    }
                    if (currentSchema.langsIsFts5) {
                        val ftsQ = candChars.joinToString(" OR ") { "\"" + it.replace("\"", "\"\"") + "\"" }
                        runCatching {
                            db.query("SELECT $wCol, $lCol, $iCol$nSel FROM langs WHERE $wCol MATCH ?", arrayOf(ftsQ))
                        }.getOrElse {
                            val placeholders = candChars.joinToString(", ") { "?" }
                            db.query(
                                "SELECT $wCol, $lCol, $iCol$nSel FROM langs WHERE $wCol IN ($placeholders)",
                                candChars.toTypedArray(),
                            )
                        }
                    } else {
                        val placeholders = candChars.joinToString(", ") { "?" }
                        db.query(
                            "SELECT $wCol, $lCol, $iCol$nSel FROM langs WHERE $wCol IN ($placeholders)",
                            candChars.toTypedArray(),
                        )
                    }
                }

                val matchedExact = ArrayList<Triple<String, String, String>>()
                val matchedVariants = ArrayList<Triple<String, String, String>>()
                for (row in rows) {
                    val wVal = row.getOrNull(0).orEmpty()
                    val tokens = wVal.split(WHITESPACE_SPLIT_RE).filter { it.isNotEmpty() && it != "□" }
                    if (tokens.none { it in candSet }) continue
                    val lk = row.getOrNull(1).orEmpty().trim()
                    val iv = row.getOrNull(2).orEmpty().trim()
                    val nv = row.getOrNull(3).orEmpty().trim()
                    if (lk.isEmpty() || iv.isEmpty()) continue
                    if (firstCh in tokens) {
                        matchedExact.add(Triple(lk, iv, nv))
                    } else {
                        matchedVariants.add(Triple(lk, iv, nv))
                    }
                }
                for ((lk, iv, nv) in matchedExact) {
                    rawByLang.getOrPut(lk) { ArrayList() }.add(iv to nv)
                }
                for ((lk, iv, nv) in matchedVariants) {
                    rawByLang.getOrPut(lk) { ArrayList() }.add(iv to nv)
                }
            }

            val candidates = ArrayList<Pair<McpDictDialectRecord, List<Pair<String, String>>>>()
            for (item in currentRows) {
                val lk = item.langKey
                if (keySet != null && lk !in keySet) continue
                if (historyOnly && !item.isHistorical) continue
                if (hideBuiltinDups && item.duplicateKind == "exact") continue
                if (ipaOnly) {
                    if (item.isNonIpaMeta) continue
                    val cachedP = probeSnap[lk]
                    if (cachedP != null && cachedP.synthTier == "lookup_only") continue
                }
                val srcCol = item.sourceColumn.ifEmpty { lk }
                val rowCells = rawByLang[srcCol] ?: continue
                if (region.isNotEmpty() && item.province != region) continue
                if (partition.isNotEmpty() && item.atlasPartition != partition && item.partition != partition) continue
                if (qRaw.isNotEmpty()) {
                    val hayRaw = "${item.name} ${item.shortName} ${item.location} ${item.partition} ${item.atlasPartition}".lowercase()
                    val hayFold = item.hayFold.ifEmpty { hayRaw }
                    if (qRaw !in hayRaw && qFold !in hayFold) continue
                }
                candidates.add(item to rowCells)
            }

            if (qRaw.isNotEmpty() && candidates.isNotEmpty()) {
                candidates.sortWith { a, b ->
                    compareRanks(rankItemForQuery(a.first, qRaw, qFold), rankItemForQuery(b.first, qRaw, qFold))
                }
            }

            var stopIdx = candidates.size
            for (idx in candidates.indices) {
                if (emitted.size >= targetCount) {
                    stopIdx = idx
                    break
                }
                val (item, rowCells) = candidates[idx]
                val wasCached = item.langKey in probeSnap
                val probe = probeDialect(item, db, expectedGen = genSnap)
                if (!wasCached) probeDirty = true
                if (ipaOnly && probe.synthTier != "ipa_ready") continue

                val readings = ArrayList<McpDictReading>()
                val seenIpas = HashSet<String>()
                for ((cellText, rowNote) in rowCells) {
                    for (rd in McpDictNormalizer.normalizeMcpDictItemCell(item, cellText)) {
                        if (!seenIpas.add(rd.ipa)) continue
                        val mergedNote = if (rowNote.isNotEmpty() && rowNote !in rd.note) {
                            if (rd.note.isNotEmpty()) "$rowNote；${rd.note}" else rowNote
                        } else {
                            rd.note
                        }
                        readings.add(rd.copy(note = mergedNote))
                    }
                }
                val rawCell = rowCells.take(6).joinToString(" / ") { it.first }
                if (ipaOnly && readings.isEmpty()) continue
                val finalReadings = if (readings.isNotEmpty()) {
                    readings
                } else {
                    listOf(
                        McpDictReading(
                            ipa = rawCell.trim(),
                            raw = rawCell.trim(),
                            toneClass = "",
                            toneName = "",
                            variantTag = "",
                            note = probe.probeReason.ifEmpty { "原始条目（未转可合成 IPA）" },
                        ),
                    )
                }

                val meta = publicItemMeta(item, withProbe = true, existingDb = db, expectedGen = genSnap)
                val enriched = buildJsonObject {
                    for ((k, v) in meta) put(k, v)
                    put(
                        "readings",
                        buildJsonArray {
                            for (rd in finalReadings) {
                                add(
                                    buildJsonObject {
                                        put("ipa", JsonPrimitive(rd.ipa))
                                        if (rd.displayIpa.isNotEmpty()) {
                                            put("displayIpa", JsonPrimitive(rd.displayIpa))
                                        }
                                        put("raw", JsonPrimitive(rd.raw))
                                        put("toneClass", JsonPrimitive(rd.toneClass))
                                        put("toneName", JsonPrimitive(rd.toneName))
                                        put("variantTag", JsonPrimitive(rd.variantTag))
                                        if (rd.tags.isNotEmpty()) {
                                            put("tags", buildJsonArray { for (tag in rd.tags) add(JsonPrimitive(tag)) })
                                        }
                                        if (rd.gloss.isNotEmpty()) {
                                            put("gloss", JsonPrimitive(rd.gloss))
                                        }
                                        put("note", JsonPrimitive(rd.note))
                                    },
                                )
                            }
                        },
                    )
                    put("rawCell", JsonPrimitive(rawCell))
                }
                emitted.add(enriched)
            }

            if (stopIdx < candidates.size) {
                for (remIdx in stopIdx until candidates.size) {
                    val remItem = candidates[remIdx].first
                    val cachedP = probeSnap[remItem.langKey]
                    if (cachedP == null) {
                        if (!ipaOnly || !remItem.isNonIpaMeta) {
                            remainingApprox++
                            totalApproximate = true
                        }
                    } else if (!ipaOnly || cachedP.synthTier == "ipa_ready") {
                        remainingApprox++
                    }
                }
            }
        }

        if (probeDirty) {
            saveProbeCache(expectedGen = genSnap)
        }
        val sliced = if (effOffset >= emitted.size) {
            emptyList()
        } else {
            emitted.subList(effOffset, min(emitted.size, effOffset + effLimit))
        }

        return buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("char", JsonPrimitive(firstCh))
            put("variants", buildJsonArray { for (c in candChars) add(JsonPrimitive(c)) })
            put("total", JsonPrimitive(emitted.size + remainingApprox))
            put("totalApproximate", JsonPrimitive(totalApproximate))
            put("items", buildJsonArray { for (entry in sliced) add(entry) })
        }
    }

    suspend fun exportDialect(langKey: String): JsonObject {
        ensureRestored()
        val lk = langKey.trim()
        if (lk.isEmpty()) throw IllegalArgumentException("请指定要导出的方言标识符")

        val variantsMap = loadCharVariants()

        val item: McpDictDialectRecord
        val currentSchema: SchemaInfo
        val wasCached: Boolean
        val genSnap: Int
        lock.withLock {
            val f = dbFile
            if (f == null || !f.isFile) {
                throw FileNotFoundException("尚未挂载本地汉字音典数据库")
            }
            currentSchema = schema ?: throw FileNotFoundException("尚未挂载本地汉字音典数据库")
            item = infoByKey[lk] ?: throw IllegalArgumentException("汉字音典中未找到方言点：$lk")
            wasCached = lk in probeCache
            genSnap = generation
        }
        val srcCol = item.sourceColumn.ifEmpty { lk }

        val charReadings = LinkedHashMap<String, MutableList<McpDictReading>>()
        var totalRows = 0
        var skippedRows = 0
        var exportedMeta: JsonObject? = null

        fun mergeReadingIntoBucket(bucket: MutableList<McpDictReading>, r: McpDictReading) {
            val idx = bucket.indexOfFirst { it.ipa == r.ipa }
            if (idx >= 0) {
                val existing = bucket[idx]
                val nextTags = if (r.tags.isNotEmpty()) {
                    val merged = ArrayList<String>(existing.tags)
                    for (tag in r.tags) {
                        if (tag !in merged) merged.add(tag)
                    }
                    merged
                } else {
                    existing.tags
                }
                val nextGloss = if (r.gloss.isNotEmpty() && existing.gloss.isEmpty()) r.gloss else existing.gloss
                if (nextTags !== existing.tags || nextGloss != existing.gloss) {
                    bucket[idx] = existing.copy(tags = nextTags, gloss = nextGloss)
                }
                return
            }
            bucket.add(r.copy(tags = r.tags.toList()))
        }

        withReadDb { db ->
            probeDialect(item, db, expectedGen = genSnap)
            exportedMeta = publicItemMeta(item, withProbe = true, existingDb = db, expectedGen = genSnap)

            if (item.inWideTable && currentSchema.hasMcpdict && currentSchema.charCol.isNotEmpty()) {
                if (srcCol !in currentSchema.mcpCols.toSet()) {
                    throw IllegalArgumentException("安全校验拒绝未在表列白名单中的方言键：$srcCol")
                }
                val tblQ = quoteIdent(currentSchema.mcpQueryTable)
                val charQ = quoteIdent(currentSchema.mcpPhysCol(currentSchema.charCol))
                val colQ = quoteIdent(currentSchema.mcpPhysCol(srcCol))
                db.queryEachRow("SELECT $charQ, $colQ FROM $tblQ WHERE $colQ IS NOT NULL AND $colQ != ''") { row ->
                    val ch = row.getOrNull(0).orEmpty().trim()
                    val rawCell = row.getOrNull(1).orEmpty()
                    if (ch.isEmpty()) return@queryEachRow
                    totalRows++
                    val norms = McpDictNormalizer.normalizeMcpDictItemCell(item, rawCell)
                    if (norms.isEmpty()) {
                        skippedRows++
                        return@queryEachRow
                    }
                    val bucket = charReadings.getOrPut(ch) { ArrayList() }
                    for (r in norms) {
                        mergeReadingIntoBucket(bucket, r)
                    }
                }
            } else if (currentSchema.hasLangs) {
                val handleLangsRow: (List<String?>) -> Unit = { row ->
                    val words = row.getOrNull(0).orEmpty()
                        .split(WHITESPACE_SPLIT_RE)
                        .map { it.trim() }
                        .filter { it.isNotEmpty() && it != "□" }
                    if (words.isNotEmpty()) {
                        val rawCell = row.getOrNull(1).orEmpty()
                        val rowNote = row.getOrNull(2).orEmpty().trim()
                        totalRows++
                        val norms = McpDictNormalizer.normalizeMcpDictItemCell(item, rawCell)
                        if (norms.isEmpty()) {
                            skippedRows++
                        } else {
                            val enrichedNorms = if (rowNote.isEmpty()) {
                                norms
                            } else {
                                val (rowTags, rowGloss) = McpDictNormalizer.extractReadingTagsFromNote(rowNote)
                                norms.map { r ->
                                    val mergedTags = if (rowTags.isNotEmpty()) {
                                        val m = ArrayList<String>(r.tags)
                                        for (tag in rowTags) {
                                            if (tag !in m) m.add(tag)
                                        }
                                        m
                                    } else {
                                        r.tags
                                    }
                                    val mergedGloss = if (rowGloss.isNotEmpty() && rowGloss !in r.gloss) {
                                        if (r.gloss.isNotEmpty()) "${r.gloss} · $rowGloss".take(40) else rowGloss
                                    } else {
                                        r.gloss
                                    }
                                    val mergedNote = if (rowNote in r.note) {
                                        r.note
                                    } else {
                                        if (r.note.isNotEmpty()) "$rowNote；${r.note}" else rowNote
                                    }
                                    r.copy(tags = mergedTags, gloss = mergedGloss, note = mergedNote)
                                }
                            }
                            for (w in words) {
                                val bucket = charReadings.getOrPut(w) { ArrayList() }
                                for (r in enrichedNorms) {
                                    mergeReadingIntoBucket(bucket, r)
                                }
                            }
                        }
                    }
                }
                if (
                    currentSchema.langsUseContentFallback &&
                    currentSchema.langsContentWordCol.isNotEmpty() &&
                    currentSchema.langsContentLangCol.isNotEmpty() &&
                    currentSchema.langsContentIpaCol.isNotEmpty()
                ) {
                    val wCol = quoteIdent(currentSchema.langsContentWordCol)
                    val lCol = quoteIdent(currentSchema.langsContentLangCol)
                    val iCol = quoteIdent(currentSchema.langsContentIpaCol)
                    val nSel = if (currentSchema.langsContentNoteCol.isNotEmpty()) {
                        ", ${quoteIdent(currentSchema.langsContentNoteCol)}"
                    } else {
                        ", ''"
                    }
                    db.queryEachRow(
                        "SELECT $wCol, $iCol$nSel FROM langs_content WHERE $lCol = ? AND $iCol IS NOT NULL AND $iCol != ''",
                        arrayOf(srcCol),
                        handleLangsRow,
                    )
                } else {
                    val wCol = quoteIdent(currentSchema.langsWordCol)
                    val lCol = quoteIdent(currentSchema.langsLangCol)
                    val iCol = quoteIdent(currentSchema.langsIpaCol)
                    val nSel = if (currentSchema.langsNoteCol.isNotEmpty()) {
                        ", ${quoteIdent(currentSchema.langsNoteCol)}"
                    } else {
                        ", ''"
                    }
                    if (currentSchema.langsIsFts5) {
                        val ftsLang = "\"" + srcCol.replace("\"", "\"\"") + "\""
                        val ftsOk = runCatching {
                            db.queryEachRow(
                                "SELECT $wCol, $iCol$nSel FROM langs WHERE $lCol MATCH ? AND $lCol = ? AND $iCol IS NOT NULL AND $iCol != ''",
                                arrayOf(ftsLang, srcCol),
                                handleLangsRow,
                            )
                        }.isSuccess
                        if (!ftsOk) {
                            charReadings.clear()
                            totalRows = 0
                            skippedRows = 0
                            db.queryEachRow(
                                "SELECT $wCol, $iCol$nSel FROM langs WHERE $lCol = ? AND $iCol IS NOT NULL AND $iCol != ''",
                                arrayOf(srcCol),
                                handleLangsRow,
                            )
                        }
                    } else {
                        db.queryEachRow(
                            "SELECT $wCol, $iCol$nSel FROM langs WHERE $lCol = ? AND $iCol IS NOT NULL AND $iCol != ''",
                            arrayOf(srcCol),
                            handleLangsRow,
                        )
                    }
                }
            } else {
                throw IllegalArgumentException("数据库不包含可导出的方言字表列")
            }
        }

        if (!wasCached) {
            saveProbeCache(expectedGen = genSnap)
        }

        val expanded = LinkedHashMap<String, List<McpDictReading>>(charReadings)
        for ((ch, listR) in charReadings) {
            if (ch.codePointCount(0, ch.length) != 1) continue
            variantsMap[ch]?.forEach { v ->
                if (v != ch && v.codePointCount(0, v.length) == 1 && v !in expanded) {
                    expanded[v] = listR
                }
            }
        }

        val entriesArray = buildJsonArray {
            for ((word, listR) in expanded) {
                val primary = listR.first()
                val alts = listR.drop(1).map { it.ipa }
                val noteParts = ArrayList<String>()
                if (primary.note.isNotEmpty()) noteParts.add(primary.note)
                if (alts.isNotEmpty()) {
                    noteParts.add("又音：" + alts.take(4).joinToString(" / "))
                }
                val hasAnyTag = listR.any { it.tags.isNotEmpty() }
                val hasMultiGloss = listR.size > 1 && listR.any { it.gloss.isNotEmpty() }
                add(
                    buildJsonObject {
                        put("word", JsonPrimitive(word))
                        put("ipa", JsonPrimitive(primary.ipa))
                        put("altIpas", buildJsonArray { for (a in alts) add(JsonPrimitive(a)) })
                        put("note", JsonPrimitive(noteParts.filter { it.isNotEmpty() }.joinToString("；")))
                        if (hasAnyTag || hasMultiGloss) {
                            put(
                                "readings",
                                buildJsonArray {
                                    for (r in listR) {
                                        add(
                                            buildJsonObject {
                                                put("ipa", JsonPrimitive(r.ipa))
                                                if (r.tags.isNotEmpty()) {
                                                    put("tags", buildJsonArray { for (tag in r.tags) add(JsonPrimitive(tag)) })
                                                }
                                                if (r.gloss.isNotEmpty()) {
                                                    put("note", JsonPrimitive(r.gloss))
                                                }
                                            },
                                        )
                                    }
                                },
                            )
                        }
                    },
                )
            }
        }

        return buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("dialect", exportedMeta ?: publicItemMeta(item, withProbe = false))
            put("totalRows", JsonPrimitive(totalRows))
            put("validCount", JsonPrimitive(entriesArray.size))
            put("skippedCount", JsonPrimitive(skippedRows))
            put("cleanerVersion", JsonPrimitive(MCPDICT_CLEANER_VERSION))
            put("entries", entriesArray)
        }
    }

    override fun close() {
        lock.withLock {
            waitForReadersLocked()
        }
    }

    private companion object {
        const val MAX_DOWNLOAD_SCAN_DEPTH = 3
        const val MAX_DOWNLOAD_SCAN_DIRS = 200
        const val MAX_DOWNLOAD_SCAN_FILES = 80
        const val MAX_DOWNLOAD_CANDIDATES = 10

        val WHITESPACE_SPLIT_RE = Regex("\\s+")
        val SKIP_META_KEYS = setOf("漢字", "汉字", "unicode", "hz", "variants", "說文", "說文解字")
        val PROVINCE_RE = Regex("^([^\\s省市縣區州盟旗]+?(?:省|市|自治區|自治区|特別行政區|特别行政区))")
        val LOCATION_SPLIT_RE = Regex("[\\s,，/]+")
        val BAISHA_RE = Regex("白[－\\-—]?沙上古|^BA$")
        val ZHENGZHANG_OC_RE = Regex("鄭張上古|郑张上古|^SG$")
        val OLD_CHINESE_WORD_RE = Regex("上古")

        fun defaultAndroidDownloadDirs(): List<File> =
            runCatching {
                listOfNotNull(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS))
            }.getOrDefault(emptyList())

        fun escapeLikePattern(raw: String): String =
            raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
    }
}
