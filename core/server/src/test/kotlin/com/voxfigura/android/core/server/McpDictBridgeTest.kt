package com.voxfigura.android.core.server

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_CREATE
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READWRITE
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class McpDictBridgeTest {

    private val json = Json { ignoreUnknownKeys = true }
    private lateinit var tempDir: File

    private data class FakeSqlitePayload(
        val infoCols: List<String>,
        val infoRows: List<List<String?>>,
        val mcpCols: List<String>,
        val mcpRows: List<List<String?>>,
        val langsCols: List<String> = emptyList(),
        val langsRows: List<List<String?>> = emptyList(),
        val langsSql: String = "",
        val infoSql: String = "",
        val mcpSql: String = "",
        val simulateNoFts5Module: Boolean = false,
    )

    private class InMemoryMcpSqliteFactory : McpSqliteDbFactory {
        private val store = ConcurrentHashMap<String, FakeSqlitePayload>()

        fun writeFakeDbFile(file: File, payload: FakeSqlitePayload) {
            val encoded = buildJsonObject {
                put("infoCols", kotlinx.serialization.json.JsonArray(payload.infoCols.map { JsonPrimitive(it) }))
                put(
                    "infoRows",
                    kotlinx.serialization.json.JsonArray(
                        payload.infoRows.map { r ->
                            kotlinx.serialization.json.JsonArray(r.map { it?.let(::JsonPrimitive) ?: kotlinx.serialization.json.JsonNull })
                        },
                    ),
                )
                put("mcpCols", kotlinx.serialization.json.JsonArray(payload.mcpCols.map { JsonPrimitive(it) }))
                put(
                    "mcpRows",
                    kotlinx.serialization.json.JsonArray(
                        payload.mcpRows.map { r ->
                            kotlinx.serialization.json.JsonArray(r.map { it?.let(::JsonPrimitive) ?: kotlinx.serialization.json.JsonNull })
                        },
                    ),
                )
                put("langsCols", kotlinx.serialization.json.JsonArray(payload.langsCols.map { JsonPrimitive(it) }))
                put(
                    "langsRows",
                    kotlinx.serialization.json.JsonArray(
                        payload.langsRows.map { r ->
                            kotlinx.serialization.json.JsonArray(r.map { it?.let(::JsonPrimitive) ?: kotlinx.serialization.json.JsonNull })
                        },
                    ),
                )
                put("langsSql", JsonPrimitive(payload.langsSql))
                put("infoSql", JsonPrimitive(payload.infoSql))
                put("mcpSql", JsonPrimitive(payload.mcpSql))
                put("simulateNoFts5Module", JsonPrimitive(payload.simulateNoFts5Module))
            }.toString().toByteArray(Charsets.UTF_8)
            val fullBytes = SQLITE_MAGIC + encoded
            file.writeBytes(fullBytes)
            store[file.canonicalPath] = payload
        }

        fun buildFakeDbBytes(payload: FakeSqlitePayload): ByteArray {
            val tmp = Files.createTempFile("vf-fake-db", ".db").toFile()
            return try {
                writeFakeDbFile(tmp, payload)
                tmp.readBytes()
            } finally {
                tmp.delete()
            }
        }

        private fun loadPayload(dbFile: File): FakeSqlitePayload {
            store[dbFile.canonicalPath]?.let { return it }
            val raw = dbFile.readBytes()
            require(raw.size >= SQLITE_MAGIC.size && raw.copyOfRange(0, SQLITE_MAGIC.size).contentEquals(SQLITE_MAGIC)) {
                "Invalid SQLite magic in fake DB"
            }
            val body = raw.copyOfRange(SQLITE_MAGIC.size, raw.size).toString(Charsets.UTF_8)
            val obj = Json.parseToJsonElement(body).jsonObject
            fun parseStringList(key: String) = obj[key]!!.jsonArray.map { it.jsonPrimitive.content }
            fun parseMatrix(key: String) = obj[key]!!.jsonArray.map { rowEl ->
                rowEl.jsonArray.map { cell -> if (cell is kotlinx.serialization.json.JsonNull) null else cell.jsonPrimitive.content }
            }
            return FakeSqlitePayload(
                infoCols = parseStringList("infoCols"),
                infoRows = parseMatrix("infoRows"),
                mcpCols = parseStringList("mcpCols"),
                mcpRows = parseMatrix("mcpRows"),
                langsCols = obj["langsCols"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList(),
                langsRows = obj["langsRows"]?.jsonArray?.map { rowEl ->
                    rowEl.jsonArray.map { cell -> if (cell is kotlinx.serialization.json.JsonNull) null else cell.jsonPrimitive.content }
                } ?: emptyList(),
                langsSql = obj["langsSql"]?.jsonPrimitive?.content.orEmpty(),
                infoSql = obj["infoSql"]?.jsonPrimitive?.content.orEmpty(),
                mcpSql = obj["mcpSql"]?.jsonPrimitive?.content.orEmpty(),
                simulateNoFts5Module = obj["simulateNoFts5Module"]?.jsonPrimitive?.boolean ?: false,
            ).also { store[dbFile.canonicalPath] = it }
        }

        override fun openReadOnly(dbFile: File): McpSqliteDb {
            val payload = loadPayload(dbFile)
            return object : McpSqliteDb {
                private fun unquote(id: String): String = id.trim().removeSurrounding("\"").replace("\"\"", "\"")

                override fun query(sql: String, args: Array<String>?): List<List<String?>> =
                    queryWithColumns(sql, args).second

                override fun queryWithColumns(sql: String, args: Array<String>?): Pair<List<String>, List<List<String?>>> {
                    val trimmed = sql.trim()
                    if (trimmed.startsWith("SELECT name FROM sqlite_master")) {
                        val tables = mutableListOf(listOf("info"))
                        if ("using fts5" in payload.infoSql.lowercase()) tables.add(listOf("info_content"))
                        if (payload.mcpCols.isNotEmpty()) {
                            tables.add(listOf("mcpdict"))
                            if ("using fts5" in payload.mcpSql.lowercase()) tables.add(listOf("mcpdict_content"))
                        }
                        if (payload.langsCols.isNotEmpty()) {
                            tables.add(listOf("langs"))
                            if ("using fts5" in payload.langsSql.lowercase()) {
                                tables.add(listOf("langs_content"))
                            }
                        }
                        return listOf("name") to tables
                    }
                    if (trimmed == "SELECT sql FROM sqlite_master WHERE name = ? LIMIT 1") {
                        val tblSql = when (args?.firstOrNull()) {
                            "info" -> payload.infoSql
                            "mcpdict" -> payload.mcpSql
                            "langs" -> payload.langsSql
                            else -> ""
                        }
                        return listOf("sql") to listOf(listOf(tblSql))
                    }
                    if (trimmed == "SELECT sql FROM sqlite_master WHERE name = 'langs' LIMIT 1") {
                        return listOf("sql") to listOf(listOf(payload.langsSql))
                    }
                    if (trimmed == "PRAGMA table_info(\"info\")" || trimmed == "PRAGMA table_info(info)") {
                        if (payload.simulateNoFts5Module && "using fts5" in payload.infoSql.lowercase()) {
                            error("SQLiteException: no such module: fts5")
                        }
                        return listOf("cid", "name") to payload.infoCols.mapIndexed { idx, c -> listOf(idx.toString(), c) }
                    }
                    if (trimmed == "SELECT 1 FROM \"info\" LIMIT 1" || trimmed == "SELECT 1 FROM info LIMIT 1") {
                        if (payload.simulateNoFts5Module && "using fts5" in payload.infoSql.lowercase()) {
                            error("SQLiteException: no such module: fts5")
                        }
                        return listOf("1") to (if (payload.infoRows.isEmpty()) emptyList() else listOf(listOf("1")))
                    }
                    if (trimmed == "PRAGMA table_info(\"info_content\")") {
                        val cNames = listOf("id") + payload.infoCols.indices.map { "c$it" }
                        return listOf("cid", "name") to cNames.mapIndexed { idx, c -> listOf(idx.toString(), c) }
                    }
                    if (trimmed == "PRAGMA table_info(\"mcpdict\")" || trimmed == "PRAGMA table_info(mcpdict)") {
                        if (payload.simulateNoFts5Module && "using fts5" in payload.mcpSql.lowercase()) {
                            error("SQLiteException: no such module: fts5")
                        }
                        return listOf("cid", "name") to payload.mcpCols.mapIndexed { idx, c -> listOf(idx.toString(), c) }
                    }
                    if (trimmed == "SELECT 1 FROM \"mcpdict\" LIMIT 1" || trimmed == "SELECT 1 FROM mcpdict LIMIT 1") {
                        if (payload.simulateNoFts5Module && "using fts5" in payload.mcpSql.lowercase()) {
                            error("SQLiteException: no such module: fts5")
                        }
                        return listOf("1") to (if (payload.mcpRows.isEmpty()) emptyList() else listOf(listOf("1")))
                    }
                    if (trimmed == "PRAGMA table_info(\"mcpdict_content\")") {
                        val cNames = listOf("id") + payload.mcpCols.indices.map { "c$it" }
                        return listOf("cid", "name") to cNames.mapIndexed { idx, c -> listOf(idx.toString(), c) }
                    }
                    if (trimmed == "PRAGMA table_info(\"langs\")" || trimmed == "PRAGMA table_info(langs)") {
                        if (payload.simulateNoFts5Module) error("SQLiteException: no such module: fts5")
                        return listOf("cid", "name") to payload.langsCols.mapIndexed { idx, c -> listOf(idx.toString(), c) }
                    }
                    if (trimmed == "SELECT 1 FROM \"langs\" LIMIT 1" || trimmed == "SELECT 1 FROM langs LIMIT 1") {
                        if (payload.simulateNoFts5Module) error("SQLiteException: no such module: fts5")
                        return listOf("1") to (if (payload.langsRows.isEmpty()) emptyList() else listOf(listOf("1")))
                    }
                    if (trimmed == "PRAGMA table_info(\"langs_content\")" || trimmed == "PRAGMA table_info(langs_content)") {
                        val cNames = listOf("id") + payload.langsCols.indices.map { "c$it" }
                        return listOf("cid", "name") to cNames.mapIndexed { idx, c -> listOf(idx.toString(), c) }
                    }
                    if (" FROM langs_content " in trimmed) {
                        val selectPart = trimmed.substringAfter("SELECT ").substringBefore(" FROM langs_content")
                        val cols = selectPart.split(",").map { unquote(it) }
                        fun readContentCol(row: List<String?>, col: String): String? {
                            val clean = unquote(col)
                            if (clean == "''" || clean.isEmpty()) return ""
                            if (clean.startsWith("c")) {
                                val idx = clean.removePrefix("c").toIntOrNull()
                                if (idx != null) return row.getOrNull(idx)
                            }
                            error("Unknown langs_content column $col")
                        }
                        val out = if (" LIKE ?" in trimmed) {
                            fun unescapeLike(p: String): String {
                                val core = p.removePrefix("%").removeSuffix("%")
                                val sb = StringBuilder(core.length)
                                var esc = false
                                for (ch in core) {
                                    if (esc) {
                                        sb.append(ch)
                                        esc = false
                                    } else if (ch == '\\') {
                                        esc = true
                                    } else {
                                        sb.append(ch)
                                    }
                                }
                                return sb.toString()
                            }
                            val patterns = args?.map { unescapeLike(it) }.orEmpty()
                            val condCol = unquote(trimmed.substringAfter("WHERE ").substringBefore(" LIKE "))
                            payload.langsRows.filter { r ->
                                val cell = readContentCol(r, condCol).orEmpty()
                                patterns.any { p -> p in cell }
                            }.map { r -> cols.map { c -> readContentCol(r, c) } }
                        } else if (" = ?" in trimmed) {
                            val condCol = unquote(trimmed.substringAfter("WHERE ").substringBefore(" = ?"))
                            val target = args?.firstOrNull().orEmpty()
                            payload.langsRows.filter { r ->
                                readContentCol(r, condCol) == target
                            }.let { filtered ->
                                if (" LIMIT 120" in trimmed) filtered.take(120) else filtered
                            }.map { r -> cols.map { c -> readContentCol(r, c) } }
                        } else {
                            error("Unsupported langs_content SQL: $sql")
                        }
                        return cols to out
                    }
                    if (" FROM langs " in trimmed) {
                        if (payload.simulateNoFts5Module) error("SQLiteException: no such module: fts5")
                        val selectPart = trimmed.substringAfter("SELECT ").substringBefore(" FROM langs")
                        val cols = selectPart.split(",").map { unquote(it) }
                        fun readLangCol(row: List<String?>, col: String): String? {
                            if (col == "''") return ""
                            val idx = payload.langsCols.indexOf(col)
                            return if (idx >= 0) row.getOrNull(idx) else null
                        }
                        val out = if (" MATCH ?" in trimmed && " = ?" in trimmed) {
                            val target = args?.getOrNull(1).orEmpty()
                            val langIdx = payload.langsCols.indexOf(unquote(trimmed.substringAfter(" AND ").substringBefore(" = ?")))
                            payload.langsRows.filter { it.getOrNull(langIdx) == target }
                                .let { if (" LIMIT 120" in trimmed) it.take(120) else it }
                                .map { r -> cols.map { c -> readLangCol(r, c) } }
                        } else if (" MATCH ?" in trimmed) {
                            val terms = args?.firstOrNull().orEmpty().split(" OR ").map { it.trim().trim('"') }
                            val wCol = unquote(trimmed.substringAfter("WHERE ").substringBefore(" MATCH ?"))
                            val wIdx = payload.langsCols.indexOf(wCol)
                            payload.langsRows.filter { r ->
                                val w = r.getOrNull(wIdx).orEmpty()
                                terms.any { t -> t in w.split(Regex("\\s+")) }
                            }.map { r -> cols.map { c -> readLangCol(r, c) } }
                        } else if (" = ? " in trimmed) {
                            val lCol = unquote(trimmed.substringAfter("WHERE ").substringBefore(" = ?"))
                            val lIdx = payload.langsCols.indexOf(lCol)
                            val target = args?.firstOrNull().orEmpty()
                            payload.langsRows.filter { it.getOrNull(lIdx) == target }
                                .let { if (" LIMIT 120" in trimmed) it.take(120) else it }
                                .map { r -> cols.map { c -> readLangCol(r, c) } }
                        } else {
                            error("Unsupported langs SQL: $sql")
                        }
                        return cols to out
                    }
                    if (trimmed.startsWith("SELECT ") && (trimmed.endsWith(" FROM \"info\"") || trimmed.endsWith(" FROM info"))) {
                        val tblSuffix = if (trimmed.endsWith(" FROM \"info\"")) " FROM \"info\"" else " FROM info"
                        val colsSpec = trimmed.removePrefix("SELECT ").removeSuffix(tblSuffix)
                        val cols = colsSpec.split(",").map { unquote(it) }
                        val idxMap = payload.infoCols.withIndex().associate { it.value to it.index }
                        val outRows = payload.infoRows.map { r -> cols.map { c -> idxMap[c]?.let { r.getOrNull(it) } } }
                        return cols to outRows
                    }
                    if (trimmed.startsWith("SELECT ") && trimmed.endsWith(" FROM \"info_content\"")) {
                        val colsSpec = trimmed.removePrefix("SELECT ").removeSuffix(" FROM \"info_content\"")
                        val cols = colsSpec.split(",").map { unquote(it) }
                        val outRows = payload.infoRows.map { r ->
                            cols.map { c -> c.removePrefix("c").toIntOrNull()?.let { r.getOrNull(it) } }
                        }
                        return cols to outRows
                    }
                    if ((trimmed.contains("FROM \"mcpdict\" WHERE ") || trimmed.contains("FROM mcpdict WHERE ")) && trimmed.contains(" LIMIT 120")) {
                        val marker = if ("FROM \"mcpdict\" WHERE " in trimmed) " FROM \"mcpdict\"" else " FROM mcpdict"
                        val colSpec = trimmed.substringAfter("SELECT ").substringBefore(marker)
                        val colName = unquote(colSpec)
                        val cIdx = payload.mcpCols.indexOf(colName)
                        require(cIdx >= 0) { "Unknown column $colName" }
                        val outRows = payload.mcpRows
                            .mapNotNull { r -> r.getOrNull(cIdx)?.takeIf { it.isNotEmpty() } }
                            .take(120)
                            .map { listOf(it) }
                        return listOf(colName) to outRows
                    }
                    if (trimmed.contains("FROM \"mcpdict_content\" WHERE ") && trimmed.contains(" LIMIT 120")) {
                        val colName = unquote(trimmed.substringAfter("SELECT ").substringBefore(" FROM \"mcpdict_content\""))
                        val cIdx = colName.removePrefix("c").toIntOrNull() ?: -1
                        val outRows = payload.mcpRows
                            .mapNotNull { r -> r.getOrNull(cIdx)?.takeIf { it.isNotEmpty() } }
                            .take(120)
                            .map { listOf(it) }
                        return listOf(colName) to outRows
                    }
                    if (trimmed.startsWith("SELECT ") && (trimmed.contains(" FROM \"mcpdict\" WHERE ") || trimmed.contains(" FROM mcpdict WHERE ")) && " IN (" in trimmed) {
                        val fromTbl = if (" FROM \"mcpdict\" WHERE " in trimmed) " FROM \"mcpdict\" WHERE " else " FROM mcpdict WHERE "
                        val selectPart = trimmed.substringAfter("SELECT ").substringBefore(fromTbl)
                        val charColName = unquote(trimmed.substringAfter(fromTbl).substringBefore(" IN "))
                        val cIdx = payload.mcpCols.indexOf(charColName)
                        val targets = args?.toSet().orEmpty()
                        val matched = payload.mcpRows.filter { r -> r.getOrNull(cIdx) in targets }
                        return if (selectPart.trim() == "*") {
                            payload.mcpCols to matched
                        } else {
                            val cols = selectPart.split(",").map { unquote(it) }
                            val idxMap = payload.mcpCols.withIndex().associate { it.value to it.index }
                            cols to matched.map { r -> cols.map { col -> idxMap[col]?.let { r.getOrNull(it) } } }
                        }
                    }
                    if (trimmed.startsWith("SELECT ") && trimmed.contains(" FROM \"mcpdict_content\" WHERE ") && " IN (" in trimmed) {
                        val selectPart = trimmed.substringAfter("SELECT ").substringBefore(" FROM \"mcpdict_content\" WHERE ")
                        val charColPhys = unquote(trimmed.substringAfter(" FROM \"mcpdict_content\" WHERE ").substringBefore(" IN "))
                        val cIdx = charColPhys.removePrefix("c").toIntOrNull() ?: -1
                        val targets = args?.toSet().orEmpty()
                        val matched = payload.mcpRows.filter { r -> r.getOrNull(cIdx) in targets }
                        val cols = selectPart.split(",").map { unquote(it) }
                        return cols to matched.map { r ->
                            cols.map { c -> c.removePrefix("c").toIntOrNull()?.let { r.getOrNull(it) } }
                        }
                    }
                    if ((trimmed.contains("FROM \"mcpdict\" WHERE ") || trimmed.contains("FROM mcpdict WHERE ")) && !trimmed.contains("LIMIT")) {
                        val marker = if (" FROM \"mcpdict\"" in trimmed) " FROM \"mcpdict\"" else " FROM mcpdict"
                        val selectPart = trimmed.substringAfter("SELECT ").substringBefore(marker)
                        val colParts = selectPart.split(",").map { unquote(it) }
                        val idx0 = payload.mcpCols.indexOf(colParts[0])
                        val idx1 = payload.mcpCols.indexOf(colParts[1])
                        require(idx0 >= 0 && idx1 >= 0) { "Unknown export columns: $colParts" }
                        val outRows = payload.mcpRows
                            .filter { r -> !r.getOrNull(idx1).isNullOrEmpty() }
                            .map { r -> listOf(r.getOrNull(idx0), r.getOrNull(idx1)) }
                        return colParts to outRows
                    }
                    if (trimmed.contains("FROM \"mcpdict_content\" WHERE ") && !trimmed.contains("LIMIT")) {
                        val colParts = trimmed.substringAfter("SELECT ").substringBefore(" FROM \"mcpdict_content\"")
                            .split(",").map { unquote(it) }
                        val idx0 = colParts[0].removePrefix("c").toIntOrNull() ?: -1
                        val idx1 = colParts[1].removePrefix("c").toIntOrNull() ?: -1
                        val outRows = payload.mcpRows
                            .filter { r -> !r.getOrNull(idx1).isNullOrEmpty() }
                            .map { r -> listOf(r.getOrNull(idx0), r.getOrNull(idx1)) }
                        return colParts to outRows
                    }
                    error("Unsupported SQL in fake DB: $sql")
                }

                override fun close() {}
            }
        }
    }

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("vf-mcpdict-test").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun syntheticPayload(): FakeSqlitePayload {
        val shTones = """{"1":["53","阴平"],"5":["34","阴去"],"7":["55","阴入"]}"""
        val csTones = """{"1":["33","阴平"],"2":["13","阳平"],"6":["24","入声"]}"""
        val jyTones = """{"1":["33","阴平"],"2":["35","阳平"],"3":["214","上声"],"4":["51","去声"]}"""
        val infoCols = listOf("語言", "簡稱", "地點", "地圖集二分區", "音典分區", "聲調", "字表來源", "參考文獻", "字數")
        val infoRows = listOf(
            listOf("上海話", "shh", "上海市", "吳語－太湖片", "兩浙－蘇滬嘉－上海", shTones, "合成測試吳語表", "合成文獻A", "12000"),
            listOf("長沙話", "csl", "湖南省 長沙市", "湘語－長益片", "湖湘－長益－長沙", csTones, "合成測試湘語表", "合成文獻B", "8000"),
            listOf("直接五度調方言", "nanc", "江西省 南昌市", "贛語－昌都片", "大江－贛語－南昌", "", "合成直寫調值表", "合成文獻C", "4000"),
            listOf("字書反切測試", "fkq", "", "字書", "字典－反切", "", "合成漢字反切字書", "合成文獻D", "5000"),
            listOf("廣韻", "廣韻", "切韻音系", "歷史音", "歷史音－中古切韻", "", "切韻音系合成測試", "CC0 廣韻測試", "19000"),
            listOf("中原音韻", "中原音韻", "元代北曲官話", "歷史音", "歷史音－中原音韻", jyTones, "中原音韻合成測試", "中原音韻文獻", "5800"),
            listOf("中唐", "中唐", "中唐韻圖", "歷史音", "歷史音－中唐韻圖", "", "中唐韻圖合成測試", "中唐文獻", "3500"),
            listOf("鄭張上古", "鄭張上古", "上古漢語", "歷史音", "歷史音－上古", "", "鄭張上古合成測試", "上古音系", "15000"),
            listOf("白－沙上古", "白－沙上古", "上古漢語", "歷史音", "歷史音－上古", "", "白沙2014合成測試", "Baxter-Sagart", "4900"),
        )
        val gyWater = listOf(
            "sjwix", "sywijX", "sjwii2", "syii2",
            "ɕwi˧˥", "ɕi̯wi˧˥", "ɕjwi˧˥", "ɕiwi˧˥", "ɕiwi˧˥", "ɕjwiə˧˥",
            "ɕwiX", "ɕjwiX", "ɕwiX", "ɕwiX",
            "ɕwiq", "ɕwiq", "ɕwiq", "ɕwiq",
            "書脂合三上", "止", "合三止書", "旨", "旨", "式軌",
        ).joinToString("/")
        val mcpCols = listOf("漢字", "shh", "csl", "nanc", "fkq", "廣韻", "中原音韻", "中唐", "鄭張上古", "白－沙上古")
        val mcpRows = listOf(
            listOf("水", "sɿ5, bɦa1(白讀), niᶻ1", "ɕy33-", "ɕy35, ma213", "式軌切", gyWater, "ʂɿ3/ʂui3/ʂuei3/ʂuei3/ʂyj3", "ɕwi2/ɕwi2", "*hljwiʔ", "*s.turʔ"),
            listOf("百", "pak7, mo0", "pəʔ6", "pak55, dzɦak11", "博陌切", "p/p/p/p/pɐk/pʰɐk/pɐk/pɐk/pɐk/pɐk/pæk/pɐk/pɐk/pɐk/pæk/pæk/pæk/pæk/幫陌二開入/梗/開二梗幫/陌/陌/博陌", "**pai3/pai3/pai3/pai3/pai3**", "pak4/pak4", "*praːɡ", "*pˤrak"),
            listOf("馬", "ma1(33), z̩1=", "ma6", "ma55, p'a35", "莫下切", "m/m/m/m/ma/ma/ma/ma/ma/mæ/ma/ma/ma/ma/mæ/mæ/mæ/mæ/明麻二開上/假/開二假明/馬/馬/莫下", "ma3/ma3/ma3/ma3/ma3", "ma2/ma2", "*mraːʔ", "*mˤraʔ"),
        )
        return FakeSqlitePayload(infoCols, infoRows, mcpCols, mcpRows)
    }

    private fun writeSyntheticApk(apkFile: File, dbBytes: ByteArray) {
        ZipOutputStream(apkFile.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry(APK_DB_MEMBER))
            zos.write(dbBytes)
            zos.closeEntry()
        }
    }

    @Test
    fun `normalization 9 steps and direct digits match python specification`() {
        val tones = mapOf(
            "1" to ("53" to "阴平"),
            "0" to ("0" to "轻声"),
            "6" to ("66" to "调值六钳位"),
            "7" to ("55-33" to "阴入"),
            "8" to ("21/23" to "阳入"),
        )
        val res = McpDictNormalizer.normalizeMcpDictCell("sɿ1+, bɦa1(白讀), sɿ1?", tones)
        assertEquals(listOf("bʱa˥˧", "sɿ˥˧"), res.map { it.ipa })
        assertTrue(res[0].note.contains("白讀"))
        assertTrue(res[0].note.contains("原式:bɦa1(白讀)"))

        val direct = McpDictNormalizer.normalizeMcpDictCell("ni35, ma213, pa6, bad99", null)
        assertEquals(listOf("ni˧˥", "ma˨˩˧", "pa˥"), direct.map { it.ipa })
        assertTrue(direct[2].note.contains("原调值:6"))

        val tonesWith55 = tones + ("55" to ("55" to "直调"))
        val res2 = McpDictNormalizer.normalizeMcpDictCell("pak7, bəʔ6, niᶻ1, dzɦa1, z̩1=, p'a55", tonesWith55)
        val ipas = res2.map { it.ipa }
        assertTrue(ipas.contains("pak̚˥˥"))
        assertTrue(ipas.contains("bəʔ˥˥"))
        assertTrue(ipas.contains("ni˥˧"))
        assertTrue(ipas.contains("dzʱa˥˧"))
        assertTrue(ipas.contains("ɿ˥˧"))
        assertTrue(ipas.contains("pʰa˥˥"))

        val sandhi = McpDictNormalizer.normalizeMcpDictCell("ma1(33)", tones)
        assertEquals("ma˥˧", sandhi[0].ipa)
        assertTrue(sandhi[0].note.contains("变调:(˧˧)"))
    }

    @Test
    fun `db mount historical unpack dedup probe and export match python bridge`() = runBlocking {
        val factory = InMemoryMcpSqliteFactory()
        val dbFile = File(tempDir, "mcpdict.db")
        factory.writeFakeDbFile(dbFile, syntheticPayload())
        val cacheRoot = File(tempDir, "cache")

        val bridge = McpDictBridge(cacheRootDir = cacheRoot, dbFactory = factory)
        try {
            val (status, payload) = bridge.mount(dbFile.absolutePath)
            assertEquals(200, status)
            assertTrue(payload["mounted"]!!.jsonPrimitive.boolean)
            assertEquals(27, payload["dialectCount"]!!.jsonPrimitive.int)

            val cat = bridge.getCatalog(ipaOnly = true, hideBuiltinDups = true, limit = 200)
            val keys = cat["items"]!!.jsonArray.map { it.jsonObject["langKey"]!!.jsonPrimitive.content }.toSet()
            assertFalse("fkq" in keys)
            assertTrue("廣韻::7" in keys)
            assertFalse("廣韻::4" in keys)
            assertFalse("廣韻::10" in keys)
            assertTrue("鄭張上古" in keys)
            assertTrue("白－沙上古" in keys)

            val bsMeta = cat["items"]!!.jsonArray
                .map { it.jsonObject }
                .first { it["langKey"]!!.jsonPrimitive.content == "白－沙上古" }
            assertEquals("upgrade", bsMeta["duplicateKind"]!!.jsonPrimitive.content)
            assertEquals("builtin:ltc-sagart2019-oc", bsMeta["duplicateBuiltinId"]!!.jsonPrimitive.content)

            val lu = bridge.lookupChar("百", ipaOnly = true, hideBuiltinDups = false, limit = 200)
            val byKey = lu["items"]!!.jsonArray.associate {
                it.jsonObject["langKey"]!!.jsonPrimitive.content to it.jsonObject
            }
            assertEquals("pak̚˥˥", byKey["shh"]!!["readings"]!!.jsonArray[0].jsonObject["ipa"]!!.jsonPrimitive.content)
            assertEquals("pɐk̚˧", byKey["廣韻::7"]!!["readings"]!!.jsonArray[0].jsonObject["ipa"]!!.jsonPrimitive.content)
            assertTrue(byKey["廣韻::7"]!!["readings"]!!.jsonArray[0].jsonObject["note"]!!.jsonPrimitive.content.contains("博陌切"))
            assertEquals("pai˨˩˦", byKey["中原音韻::0"]!!["readings"]!!.jsonArray[0].jsonObject["ipa"]!!.jsonPrimitive.content)
            assertTrue(byKey["中原音韻::0"]!!["readings"]!!.jsonArray[0].jsonObject["note"]!!.jsonPrimitive.content.contains("入派三聲"))
            assertEquals("praːɡ", byKey["鄭張上古"]!!["readings"]!!.jsonArray[0].jsonObject["ipa"]!!.jsonPrimitive.content)
            assertEquals("pˤrak", byKey["白－沙上古"]!!["readings"]!!.jsonArray[0].jsonObject["ipa"]!!.jsonPrimitive.content)
            assertEquals("pˤrak", byKey["白－沙上古"]!!["readings"]!!.jsonArray[0].jsonObject["displayIpa"]!!.jsonPrimitive.content)

            val exported = bridge.exportDialect("鄭張上古")
            assertEquals(MCPDICT_CLEANER_VERSION, exported["cleanerVersion"]!!.jsonPrimitive.int)
            val words = exported["entries"]!!.jsonArray.associate {
                it.jsonObject["word"]!!.jsonPrimitive.content to it.jsonObject
            }
            assertEquals("l̥jwiʔ", words["水"]!!["ipa"]!!.jsonPrimitive.content)
            assertEquals("praːɡ", words["百"]!!["ipa"]!!.jsonPrimitive.content)

            val exportedLr = bridge.exportDialect("廣韻::7")
            val wordsLr = exportedLr["entries"]!!.jsonArray.associate {
                it.jsonObject["word"]!!.jsonPrimitive.content to it.jsonObject
            }
            assertEquals("ɕiwi˧˥", wordsLr["水"]!!["ipa"]!!.jsonPrimitive.content)

            val gyUntSlots = McpDictNormalizer.GY_PACKED_SLOTS.filter { it.slot in 14..16 }.associate { it.slot to it.name }
            assertEquals("廣韻字表 · unt（2026 切韻擬音 RTR）", gyUntSlots[14])
            assertEquals("廣韻字表 · unt（2026 切韻擬音 ATR）", gyUntSlots[15])
            assertEquals("廣韻字表 · unt（2023 切韻通俗擬音）", gyUntSlots[16])
        } finally {
            bridge.unmount(deleteCache = true)
            bridge.close()
        }
    }

    @Test
    fun `apk async extraction cache reuse saf content uris and clean close`() = runBlocking {
        val factory = InMemoryMcpSqliteFactory()
        val dbBytes = factory.buildFakeDbBytes(syntheticPayload())
        val apkFile = File(tempDir, "MCPDict.APK")
        writeSyntheticApk(apkFile, dbBytes)
        val cacheRoot = File(tempDir, "cache-apk")

        val safBytes = mapOf(
            "content://org.example.docs/apk" to apkFile.readBytes(),
            "content://org.example.docs/db" to dbBytes,
        )
        val contentOpener = object : McpContentOpener {
            override fun queryMeta(uriString: String): McpContentMeta? =
                safBytes[uriString]?.let { McpContentMeta(uriString.substringAfterLast('/'), it.size.toLong()) }

            override fun openInputStream(uriString: String): InputStream? =
                safBytes[uriString]?.let { ByteArrayInputStream(it) }
        }

        val bridge = McpDictBridge(cacheRootDir = cacheRoot, dbFactory = factory, contentOpener = contentOpener)
        try {
            // 1. Local APK async extraction (202 -> ready)
            val (status, _) = bridge.mount(apkFile.absolutePath)
            assertEquals(202, status)
            for (i in 0 until 80) {
                val st = bridge.statusJson()["extraction"]!!.jsonObject["state"]!!.jsonPrimitive.content
                if (st == "ready" || st == "error") break
                Thread.sleep(25)
            }
            assertEquals("ready", bridge.statusJson()["extraction"]!!.jsonObject["state"]!!.jsonPrimitive.content)
            assertTrue(File(bridge.cacheDir, "mcpdict.db").isFile)

            // 2. Reuse cached DB synchronously on 2nd mount
            bridge.lookupChar("水")
            val (status2, payload2) = bridge.mount(apkFile.absolutePath)
            assertEquals(200, status2)
            assertTrue(payload2["mounted"]!!.jsonPrimitive.boolean)

            // 3. SAF content:// APK mount (202 -> ready)
            bridge.unmount(deleteCache = true)
            val (safApkStatus, _) = bridge.mount("content://org.example.docs/apk")
            assertEquals(202, safApkStatus)
            for (i in 0 until 80) {
                val st = bridge.statusJson()["extraction"]!!.jsonObject["state"]!!.jsonPrimitive.content
                if (st == "ready" || st == "error") break
                Thread.sleep(25)
            }
            assertEquals("ready", bridge.statusJson()["extraction"]!!.jsonObject["state"]!!.jsonPrimitive.content)
            assertEquals("apk", bridge.statusJson()["sourceKind"]!!.jsonPrimitive.content)

            // 4. SAF content:// DB mount (200 immediate)
            bridge.unmount(deleteCache = true)
            val (safDbStatus, safDbPayload) = bridge.mount("content://org.example.docs/db")
            assertEquals(200, safDbStatus)
            assertEquals("db", safDbPayload["sourceKind"]!!.jsonPrimitive.content)
            assertEquals(27, safDbPayload["dialectCount"]!!.jsonPrimitive.int)
        } finally {
            bridge.unmount(deleteCache = true)
            bridge.close()
            assertFalse(File(bridge.cacheDir, "mcpdict.db").exists())
        }
    }

    @Test
    fun `security guards reject unc relative invalid magic and sql injection`() = runBlocking {
        val factory = InMemoryMcpSqliteFactory()
        val bridge = McpDictBridge(cacheRootDir = File(tempDir, "cache-sec"), dbFactory = factory)
        try {
            try {
                bridge.mount("\\\\server\\share\\mcpdict.db")
                fail("Expected IllegalArgumentException for UNC path")
            } catch (_: IllegalArgumentException) {
            }
            try {
                bridge.mount("relative/mcpdict.db")
                fail("Expected IllegalArgumentException for relative path")
            } catch (_: IllegalArgumentException) {
            }
            val badFile = File(tempDir, "bad.db").apply { writeText("NOT_SQLITE_HEADER") }
            try {
                bridge.mount(badFile.absolutePath)
                fail("Expected IllegalArgumentException for bad SQLite header")
            } catch (_: IllegalArgumentException) {
            }

            val goodDb = File(tempDir, "good.db")
            factory.writeFakeDbFile(goodDb, syntheticPayload())
            bridge.mount(goodDb.absolutePath)
            try {
                bridge.exportDialect("shh\" FROM mcpdict; --")
                fail("Expected IllegalArgumentException for unknown langKey")
            } catch (_: IllegalArgumentException) {
            }
        } finally {
            bridge.unmount(deleteCache = true)
            bridge.close()
        }
    }

    @Test
    fun `probe rejects pinyin digrams and tone mismatch`() = runBlocking {
        val factory = InMemoryMcpSqliteFactory()
        val dbFile = File(tempDir, "probe.db")
        val badTones = """{"1":["55","阴平"]}"""
        val infoCols = listOf("語言", "簡稱", "地點", "地圖集二分區", "音典分區", "聲調", "字數")
        val infoRows = listOf(
            listOf("普通話拼音測試", "py", "北京", "官話", "官話", "", "100"),
            listOf("調類失配測試", "badtone", "某地", "官話", "官話", badTones, "100"),
        )
        val mcpCols = listOf("漢字", "py", "badtone")
        val mcpRows = (0 until 25).map { idx ->
            val ch = (0x4E00 + idx).toChar().toString()
            listOf(ch, "zhuang${idx % 4 + 1}, shuang1, qiang2", "pa${(idx % 7) + 2}")
        }
        factory.writeFakeDbFile(dbFile, FakeSqlitePayload(infoCols, infoRows, mcpCols, mcpRows))

        val bridge = McpDictBridge(cacheRootDir = File(tempDir, "cache-probe"), dbFactory = factory)
        try {
            val (status, _) = bridge.mount(dbFile.absolutePath)
            assertEquals(200, status)
            val lu = bridge.lookupChar(0x4E00.toChar().toString(), ipaOnly = false)
            val byKey = lu["items"]!!.jsonArray.associate {
                it.jsonObject["langKey"]!!.jsonPrimitive.content to it.jsonObject
            }
            assertEquals("lookup_only", byKey["py"]!!["synthTier"]!!.jsonPrimitive.content)
            assertEquals("lookup_only", byKey["badtone"]!!["synthTier"]!!.jsonPrimitive.content)
        } finally {
            bridge.unmount(deleteCache = true)
            bridge.close()
        }
    }

    @Test
    fun `http routes expose full mcpdict contract and proper status codes`() {
        val assetsRoot = File(tempDir, "fake-assets").apply {
            File(this, "web").mkdirs()
            File(this, "web/index.html").writeText("<!doctype html><html><body></body></html>", Charsets.UTF_8)
        }
        val factory = InMemoryMcpSqliteFactory()
        val dbFile = File(tempDir, "route_mcpdict.db")
        factory.writeFakeDbFile(dbFile, syntheticPayload())
        val cacheRoot = File(tempDir, "route-cache")
        val bridge = McpDictBridge(cacheRootDir = cacheRoot, dbFactory = factory)
        var pickCount = 0
        val picker = object : McpDictFilePicker {
            override suspend fun pickFile(): McpPickResult {
                pickCount++
                return if (pickCount == 1) McpPickResult.Picked(dbFile.absolutePath) else McpPickResult.Conflict("busy")
            }
        }
        val server = LocalEngineServer(
            LocalEngineServices(
                assetSource = FilesystemAssetSource(assetsRoot),
                cacheDir = cacheRoot,
                appVersionName = "0.1.0-test",
                mcpDictBridge = bridge,
                mcpDictFilePicker = picker,
            ),
        )
        val info = server.ensureStarted()

        fun callApi(method: String, path: String, body: String? = null): Pair<Int, String> {
            val conn = (URL("${info.baseUrl}$path").openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 5000
                readTimeout = 5000
                setRequestProperty("Cookie", "${ServerSecurityGuard.SESSION_COOKIE_NAME}=${info.sessionToken}")
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
            }
            val code = conn.responseCode
            val stream = if (code in 200..399) conn.inputStream else conn.errorStream
            return code to (stream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: "")
        }

        try {
            val (s0, b0) = callApi("GET", "/api/lexicons/mcpdict/status")
            assertEquals(200, s0)
            assertFalse(json.parseToJsonElement(b0).jsonObject["mounted"]!!.jsonPrimitive.boolean)

            val (luUnmounted, _) = callApi("GET", "/api/lexicons/mcpdict/lookup?char=%E7%99%BE")
            assertEquals(409, luUnmounted)

            val (p1, p1Body) = callApi("POST", "/api/lexicons/mcpdict/pick-file", "{}")
            assertEquals(200, p1)
            assertEquals(dbFile.absolutePath, json.parseToJsonElement(p1Body).jsonObject["path"]!!.jsonPrimitive.content)

            val (p2, _) = callApi("POST", "/api/lexicons/mcpdict/pick-file", "{}")
            assertEquals(409, p2)

            val (mCode, mBody) = callApi(
                "POST",
                "/api/lexicons/mcpdict/mount",
                buildJsonObject { put("path", JsonPrimitive(dbFile.absolutePath)) }.toString(),
            )
            assertEquals(200, mCode)
            assertTrue(json.parseToJsonElement(mBody).jsonObject["mounted"]!!.jsonPrimitive.boolean)

            val (cCode, cBody) = callApi("GET", "/api/lexicons/mcpdict/catalog?hide_builtin_dups=1&limit=50")
            assertEquals(200, cCode)
            assertTrue(json.parseToJsonElement(cBody).jsonObject["total"]!!.jsonPrimitive.int > 0)

            val (cEmptyCode, cEmptyBody) = callApi("GET", "/api/lexicons/mcpdict/catalog?lang_keys=")
            assertEquals(200, cEmptyCode)
            assertEquals(0, json.parseToJsonElement(cEmptyBody).jsonObject["total"]!!.jsonPrimitive.int)

            val (lEmptyCode, lEmptyBody) = callApi("GET", "/api/lexicons/mcpdict/lookup?char=%E6%B0%B4&lang_keys=")
            assertEquals(200, lEmptyCode)
            assertEquals(0, json.parseToJsonElement(lEmptyBody).jsonObject["items"]!!.jsonArray.size)

            val (lCode, lBody) = callApi("GET", "/api/lexicons/mcpdict/lookup?char=%E6%B0%B4&ipa_only=1")
            assertEquals(200, lCode)
            val lookupItems = json.parseToJsonElement(lBody).jsonObject["items"]!!.jsonArray
            assertTrue(lookupItems.isNotEmpty())
            val firstReading = lookupItems[0].jsonObject["readings"]!!.jsonArray[0].jsonObject
            assertTrue(
                "Expected wire lookup reading to expose non-empty displayIpa",
                firstReading["displayIpa"]?.jsonPrimitive?.content?.isNotEmpty() == true,
            )

            val (eCode, eBody) = callApi("POST", "/api/lexicons/mcpdict/export-dialect", """{"langKey":"廣韻::7"}""")
            assertEquals(200, eCode)
            assertEquals(3, json.parseToJsonElement(eBody).jsonObject["validCount"]!!.jsonPrimitive.int)

            val (uCode, uBody) = callApi("POST", "/api/lexicons/mcpdict/unmount", """{"deleteCache":true}""")
            assertEquals(200, uCode)
            assertFalse(json.parseToJsonElement(uBody).jsonObject["mounted"]!!.jsonPrimitive.boolean)

            val (sdCode, sdBody) = callApi("GET", "/api/lexicons/mcpdict/scan-downloads")
            assertEquals(200, sdCode)
            assertTrue(json.parseToJsonElement(sdBody).jsonObject["ok"]!!.jsonPrimitive.boolean)
        } finally {
            server.stop()
        }
    }

    @Test
    fun `wave a47 fts5 content fallback spaced words note merge lang keys and scan downloads`() = runBlocking {
        val factory = InMemoryMcpSqliteFactory()
        val ftsDdl = "CREATE VIRTUAL TABLE langs USING fts5(字組, 語言, 讀音, 註釋, tokenize = 'unicode61')"
        val infoCols = listOf("語言", "簡稱", "地點", "省", "地圖集二分區", "音典分區", "聲調", "字表來源", "字數", "地圖級別", "行政區級別")
        val tones = """{"1":["55","阴平"],"3":["214","上声"]}"""
        val infoRows = listOf(
            listOf("廣州", "gz", "廣東省 廣州市", "廣東", "粵語－廣府", "粵－廣府", tones, "不分類來源", "9000", "3", "省會"),
            listOf("太原", "ty", "山西省 太原市", "山西", "晉語－并州", "晉－并州", tones, "太原測試", "7000", "3", "省會"),
        )
        val langsCols = listOf("字組", "語言", "讀音", "註釋")
        val langsRows = listOf(
            listOf("水 睡", "gz", "sɵy3/sy3", "又音存檔"),
            listOf("口", "gz", "hɐu3", "白讀常用"),
            listOf("水", "ty", "suei3", "晋语测试"),
        )

        for (simulateAndroidNoFts5 in listOf(false, true)) {
            val subDir = File(tempDir, "fts5_$simulateAndroidNoFts5").apply { mkdirs() }
            val dbFile = File(subDir, "mcpdict_20261213.db")
            factory.writeFakeDbFile(
                dbFile,
                FakeSqlitePayload(
                    infoCols = infoCols,
                    infoRows = infoRows,
                    mcpCols = emptyList(),
                    mcpRows = emptyList(),
                    langsCols = langsCols,
                    langsRows = langsRows,
                    langsSql = ftsDdl,
                    simulateNoFts5Module = simulateAndroidNoFts5,
                ),
            )
            val apkFile = File(subDir, "MCPDict-test.APK")
            writeSyntheticApk(apkFile, dbFile.readBytes())

            val bridge = McpDictBridge(
                cacheRootDir = File(subDir, "cache"),
                dbFactory = factory,
                defaultDownloadDirsProvider = { listOf(subDir) },
            )
            try {
                val scan = bridge.scanDownloads(filenameHint = "MCPDict-test.APK")
                assertTrue(scan["ok"]!!.jsonPrimitive.boolean)
                val cands = scan["candidates"]!!.jsonArray
                assertTrue(cands.size >= 2)
                assertEquals("MCPDict-test.APK", cands[0].jsonObject["name"]!!.jsonPrimitive.content)
                assertTrue(cands[0].jsonObject["exactMatch"]!!.jsonPrimitive.boolean)

                val (mCode, _) = bridge.mount(dbFile.absolutePath)
                assertEquals(200, mCode)

                val catFiltered = bridge.getCatalog(langKeys = listOf("gz"))
                assertEquals(1, catFiltered["total"]!!.jsonPrimitive.int)
                assertEquals("gz", catFiltered["items"]!!.jsonArray[0].jsonObject["langKey"]!!.jsonPrimitive.content)

                val luSpaced = bridge.lookupChar("睡", ipaOnly = true, langKeys = listOf("gz"))
                val items = luSpaced["items"]!!.jsonArray
                assertEquals(1, items.size)
                val readings = items[0].jsonObject["readings"]!!.jsonArray
                assertEquals(2, readings.size)
                assertEquals("sɵy˨˩˦", readings[0].jsonObject["ipa"]!!.jsonPrimitive.content)
                assertEquals("sy˨˩˦", readings[1].jsonObject["ipa"]!!.jsonPrimitive.content)
                assertTrue(readings[0].jsonObject["note"]!!.jsonPrimitive.content.contains("又音存檔"))

                val luWildcard = bridge.lookupChar("%", ipaOnly = false)
                assertEquals(0, luWildcard["items"]!!.jsonArray.size)

                val exported = bridge.exportDialect("gz")
                val words = exported["entries"]!!.jsonArray.associate {
                    it.jsonObject["word"]!!.jsonPrimitive.content to it.jsonObject
                }
                assertTrue("水" in words && "睡" in words && "口" in words)
                assertTrue(words["睡"]!!["note"]!!.jsonPrimitive.content.contains("又音存檔"))
            } finally {
                bridge.unmount(deleteCache = true)
                bridge.close()
            }
        }

        // Wave A4.7 normalizer regressions: super glides, glottal stop, middot, historical OC
        val glide = McpDictNormalizer.normalizeMcpDictCell("pᵘa35, kʲi·33, paʔʰ33", null)
        assertEquals(listOf("pʷa˧˥", "kʲi˧˧", "paʔ˧˧"), glide.map { it.ipa })

        val oc = McpDictNormalizer.normalizeHistoricalOcCell("*hljwiq / *pˤraːk", "old_chinese")
        assertEquals(listOf("l̥jwiʔ", "pˤraːk"), oc.map { it.ipa })

        // Wave A4.8 + v1.1.9 CLEANER_VERSION=4 regressions: version bump, complementary dialect rules, romanization rejection, toneless & cache version
        assertEquals(4, MCPDICT_CLEANER_VERSION)

        val jyutpingSamples = List(15) { idx -> if (idx % 2 == 0) "gwong2" else "tshing1, aa3" }
        val jyutItem = McpDictDialectRecord(
            langKey = "gz_roman_probe",
            sourceColumn = "gz_roman_probe",
            packedKind = "",
            packedSlot = 0,
            historicalKind = "",
            name = "粵拼測試",
            shortName = "粵拼",
            location = "",
            province = "",
            atlasPartition = "",
            partition = "",
            wordCount = 15,
            tonesMap = emptyMap(),
            toneSummary = "",
            sourceBook = "",
            reference = "",
            inWideTable = false,
            isNonIpaMeta = false,
            isHistorical = false,
            isMicro = true,
            duplicateBuiltinId = "",
            duplicateKind = "",
        )
        val probeRoman = McpDictNormalizer.evaluateProbeSamples(jyutItem, jyutpingSamples)
        assertEquals("lookup_only", probeRoman.synthTier)
        assertTrue(probeRoman.probeReason.contains("罗马字"))

        val tonelessIpaItem = jyutItem.copy(
            langKey = "toneless_ipa",
            name = "無調測試",
            tonesMap = mapOf("1" to ("" to "陰平")),
            isTonelessMeta = true,
        )
        val probeToneless = McpDictNormalizer.evaluateProbeSamples(tonelessIpaItem, listOf("kʷɔŋ", "tsʰiŋ", "pa", "tʰa", "kʰa"))
        assertEquals("ipa_ready", probeToneless.synthTier)
        assertTrue(probeToneless.isToneless)

        val shRule = McpDictNormalizer.BUILTIN_DIALECT_DUPLICATE_RULES.firstOrNull { it.pattern.matches("上海") }
        val cdRule = McpDictNormalizer.BUILTIN_DIALECT_DUPLICATE_RULES.firstOrNull { it.pattern.matches("成都话") }
        assertEquals("complementary", shRule?.kind)
        assertEquals("builtin:dia-wuu-sh", shRule?.builtinId)
        assertEquals("complementary", cdRule?.kind)
        assertEquals("builtin:dia-cmn-cd", cdRule?.builtinId)

        // Stale v2 probe-cache.json must be ignored when cleanerVersion != 3
        val cacheDirTest = File(tempDir, "stale-probe-test")
        val testBridge = McpDictBridge(cacheRootDir = cacheDirTest, dbFactory = InMemoryMcpSqliteFactory())
        try {
            val dbF = File(tempDir, "stale_probe.db").apply {
                writeBytes(InMemoryMcpSqliteFactory().buildFakeDbBytes(syntheticPayload()))
            }
            val (mountSt, _) = testBridge.mount(dbF.absolutePath)
            assertEquals(200, mountSt)
            val fp = "${dbF.absolutePath}:${dbF.length()}:${dbF.lastModified()}"
            File(testBridge.cacheDir, "probe-cache.json").writeText(
                """{"fingerprint":"$fp","cleanerVersion":2,"probes":{"shh":{"synthTier":"lookup_only","probeReason":"stale"}}}""",
                Charsets.UTF_8,
            )
            val reloadedBridge = McpDictBridge(cacheRootDir = cacheDirTest, dbFactory = InMemoryMcpSqliteFactory())
            val catAfterReload = reloadedBridge.getCatalog(langKeys = listOf("shh"))
            val shhRow = catAfterReload["items"]!!.jsonArray[0].jsonObject
            assertEquals("ipa_ready", shhRow["synthTier"]!!.jsonPrimitive.content)
            assertEquals("complementary", shhRow["duplicateKind"]!!.jsonPrimitive.content)
            assertEquals("builtin:dia-wuu-sh", shhRow["duplicateBuiltinId"]!!.jsonPrimitive.content)
            reloadedBridge.unmount(deleteCache = true)
            reloadedBridge.close()
        } finally {
            testBridge.unmount(deleteCache = true)
            testBridge.close()
        }

        // v1.1.3 CLEANER_VERSION=3 normalizer parity (upstream 1dd60ef):
        // 1. msoeg entering-tone uvular -q preserved (never corrupted to ʔ)
        val msoegCell = (List(17) { "x" } + listOf("sɑq", "心開一唐入", "宕", "開一宕心", "鐸", "鐸", "蘇各")).joinToString("/")
        val msoegReadings = McpDictNormalizer.normalizeGyPackedCell(msoegCell, 17)
        assertEquals(1, msoegReadings.size)
        assertEquals("sɑq", msoegReadings[0].displayIpa)
        assertEquals("sɑq̚˧", msoegReadings[0].ipa)

        // 2. Baxter-Sagart phonetic (r) & Cə. preserved in displayIpa, cleaned in synth ipa; ejective ʼ & OC apostrophe rules
        val bs1 = McpDictNormalizer.normalizeHistoricalOcCell("Cə．rˤak－s", "baisha").single()
        assertEquals("Cə.rˤak-s", bs1.displayIpa)
        assertEquals("rˤaks", bs1.ipa)
        val bs2 = McpDictNormalizer.normalizeHistoricalOcCell("［g］（r）u", "baisha").single()
        assertEquals("[ɡ](r)u", bs2.displayIpa)
        assertEquals("ɡu", bs2.ipa)
        val bs3 = McpDictNormalizer.normalizeHistoricalOcCell("*N-pˤrak", "baisha").single()
        assertEquals("N-pˤrak", bs3.displayIpa)
        assertEquals("mpˤrak", bs3.ipa)
        val ocPre = McpDictNormalizer.normalizeHistoricalOcCell("C.rˤah", "old_chinese").single()
        assertEquals("C.rˤah", ocPre.displayIpa)
        assertEquals("rˤah", ocPre.ipa)
        val ocApost = McpDictNormalizer.normalizeHistoricalOcCell("kloːmʔ' / k'a", "old_chinese")
        assertEquals(listOf("kloːmʔ", "ka"), ocApost.map { it.ipa })
        val ocEjective = McpDictNormalizer.normalizeHistoricalOcCell("pʼa", "old_chinese").single()
        assertEquals("pʼa", ocEjective.ipa)

        // 3. Sole superscript vowel promotion (replaceFirst), Vⁿ -> Ṽ, homoglyphs, mid-contour 0 -> ˩, post-vocalic glides
        val v3Tones = mapOf("1" to ("3204" to "阴平"))
        val v3Cell = McpDictNormalizer.normalizeMcpDictCell("tɕʰʑᵉ1, mæⁿ1, łau1, siǝu1", v3Tones)
        val byDisp = v3Cell.associate { it.displayIpa to it.ipa }
        assertEquals("tɕʰʑe˧˨˩˦", byDisp["tɕʰʑᵉ˧˨˩˦"])
        assertEquals("mæ̃˧˨˩˦", byDisp["mæⁿ˧˨˩˦"])
        assertEquals("ɬau˧˨˩˦", byDisp["ɬau˧˨˩˦"])
        assertEquals("siəu˧˨˩˦", byDisp["siəu˧˨˩˦"])

        val homo = McpDictNormalizer.normalizeMcpDictCell("ɂa1, şɿ1, ǳa1, mãⁿ1, tɕʰᵉᵉ1", v3Tones)
        assertEquals(
            listOf("ʔa˧˨˩˦", "ʂɿ˧˨˩˦", "dza˧˨˩˦", "mã˧˨˩˦", "tɕʰe˧˨˩˦"),
            homo.map { it.ipa },
        )

        val glideV3 = McpDictNormalizer.normalizeMcpDictCell("koᵘ33, pᵘa35", mapOf("33" to ("33" to "陰平"), "35" to ("35" to "陰上")))
        assertEquals(listOf("kou̯˧˧", "pʷa˧˥"), glideV3.map { it.ipa })
        assertEquals(listOf("koᵘ˧˧", "pᵘa˧˥"), glideV3.map { it.displayIpa })

        // 4. Unmapped single-digit tone class must NOT fabricate a fake Chao pitch when tonesMap is non-empty
        val unmapped = McpDictNormalizer.normalizeMcpDictCell(
            "nu4",
            mapOf("1" to ("35" to "阴平"), "5" to ("24" to "去")),
        ).single()
        assertEquals("nu", unmapped.ipa)
        assertEquals("nu", unmapped.displayIpa)
        assertEquals("4", unmapped.toneClass)
        assertTrue(unmapped.note.contains("未定义调类:4"))

        // 5. Combining breve short vowels (e.g. Karlgren `pwăt` -> NFC `pwăt`) pass validation while Vietnamese stays rejected
        val gyKgBa = (List(4) { "p" } + listOf("pwa\u0306t") + List(13) { "p" } + listOf("幫開二山入", "山", "開二山幫", "黠", "黠", "博拔")).joinToString("/")
        val kgRes = McpDictNormalizer.normalizeGyPackedCell(gyKgBa, 4)
        assertEquals(1, kgRes.size)
        assertEquals("pwăt̚˧", kgRes[0].ipa)
        assertTrue(McpDictNormalizer.normalizeMcpDictCell("đường1", mapOf("1" to ("35" to "平"))).isEmpty())
        assertTrue(McpDictNormalizer.normalizeMcpDictCell("mạ1", mapOf("1" to ("35" to "平"))).isEmpty())
    }

    @Test
    fun `v1_1_9 reading layer tags extraction and export parity`() = runBlocking {
        assertEquals(4, MCPDICT_CLEANER_VERSION)
        assertEquals(listOf("wen") to "", McpDictNormalizer.extractReadingTagsFromNote("文讀"))
        assertEquals(listOf("wen", "old") to "", McpDictNormalizer.extractReadingTagsFromNote("老派文讀"))
        assertEquals(listOf("bai", "new") to "", McpDictNormalizer.extractReadingTagsFromNote("新派白读"))
        assertEquals(listOf("old") to "指樹木", McpDictNormalizer.extractReadingTagsFromNote("老派，指樹木"))
        for (gloss in listOf("白菜", "白頭", "老人", "新年", "文章", "讀書", "人口", "青菜", "訓話", "新書")) {
            val (tags, rem) = McpDictNormalizer.extractReadingTagsFromNote(gloss)
            assertEquals("Gloss '$gloss' should not produce layer tags", emptyList<String>(), tags)
            assertEquals(gloss, rem)
        }

        val tones = mapOf("1" to ("42" to "陰平"), "7" to ("5" to "陰入"))
        val parsed = McpDictNormalizer.normalizeMcpDictCell("sak7-(老派), sɿk7=(新派), pa1=+(古義)", tones)
        val byIpa = parsed.associateBy { it.ipa }
        assertEquals(listOf("bai", "old"), byIpa["sak̚˥"]!!.tags)
        assertEquals(listOf("wen", "new"), byIpa["sɿk̚˥"]!!.tags)
        assertEquals(listOf("wen", "alt"), byIpa["pa˦˨"]!!.tags)
        assertEquals("古義", byIpa["pa˦˨"]!!.gloss)

        val factory = InMemoryMcpSqliteFactory()
        val subDir = File(tempDir, "mcpdict_v4_tags").apply { mkdirs() }
        val dbFile = File(subDir, "mcpdict_tags.db")
        factory.writeFakeDbFile(
            dbFile,
            FakeSqlitePayload(
                infoCols = listOf("語言", "簡稱", "地點", "地圖集二分區", "音典分區", "聲調", "字表來源", "參考文獻", "字數"),
                infoRows = listOf(
                    listOf(
                        "南昌話",
                        "nc",
                        "江西省 南昌市",
                        "贛語",
                        "大江－贛語",
                        """{"1":["42","陰平"],"7":["5","陰入"]}""",
                        "測試",
                        "",
                        "5000",
                    ),
                    listOf(
                        "廣州話",
                        "gz_tag",
                        "廣東省 廣州市",
                        "粵語",
                        "粵語－廣州",
                        """{"1":["55","陰平"]}""",
                        "測試",
                        "",
                        "5000",
                    ),
                ),
                mcpCols = listOf("漢字", "nc"),
                mcpRows = listOf(
                    listOf("石", "sak7-(老派), sɿk7="),
                    listOf("人", "ȵin1"),
                ),
                langsCols = listOf("字組", "語言", "讀音", "註釋"),
                langsRows = listOf(
                    listOf("花", "gz_tag", "fa1", "老派"),
                    listOf("花", "gz_tag", "fa1", "文讀，指花卉"),
                ),
                langsSql = "CREATE VIRTUAL TABLE langs USING fts5(字組, 語言, 讀音, 註釋, tokenize = 'unicode61')",
            ),
        )

        val bridge = McpDictBridge(cacheRootDir = File(subDir, "cache"), dbFactory = factory)
        try {
            val (mCode, _) = bridge.mount(dbFile.absolutePath)
            assertEquals(200, mCode)

            val lu = bridge.lookupChar("石", langKeys = listOf("nc"))
            val luReadings = lu["items"]!!.jsonArray[0].jsonObject["readings"]!!.jsonArray
            val luTags0 = luReadings[0].jsonObject["tags"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertEquals(listOf("bai", "old"), luTags0)

            val exported = bridge.exportDialect("nc")
            assertEquals(4, exported["cleanerVersion"]!!.jsonPrimitive.int)
            val byWord = exported["entries"]!!.jsonArray.associate {
                it.jsonObject["word"]!!.jsonPrimitive.content to it.jsonObject
            }
            assertFalse("Unlayered entry '人' should omit readings array", "readings" in byWord["人"]!!)
            val shiReadings = byWord["石"]!!["readings"]!!.jsonArray
            assertEquals(2, shiReadings.size)
            assertEquals("sak̚˥", shiReadings[0].jsonObject["ipa"]!!.jsonPrimitive.content)
            assertEquals(listOf("bai", "old"), shiReadings[0].jsonObject["tags"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals("sɿk̚˥", shiReadings[1].jsonObject["ipa"]!!.jsonPrimitive.content)
            assertEquals(listOf("wen"), shiReadings[1].jsonObject["tags"]!!.jsonArray.map { it.jsonPrimitive.content })

            val exportedGz = bridge.exportDialect("gz_tag")
            val gzByWord = exportedGz["entries"]!!.jsonArray.associate {
                it.jsonObject["word"]!!.jsonPrimitive.content to it.jsonObject
            }
            val huaReadings = gzByWord["花"]!!["readings"]!!.jsonArray
            assertEquals(1, huaReadings.size)
            assertEquals(listOf("old", "wen"), huaReadings[0].jsonObject["tags"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals("指花卉", huaReadings[0].jsonObject["note"]!!.jsonPrimitive.content)
        } finally {
            bridge.unmount(deleteCache = true)
            bridge.close()
        }
    }

    @Test
    fun `real BundledSQLiteDriver opens FTS5 info mcpdict and langs tables natively and shadow fallback works`() = runBlocking {
        // 1. Real SQLite FTS5 database matching modern osfans/MCPDict (info, mcpdict, and langs all FTS5)
        val realDbFile = File(tempDir, "real_fts5_mcpdict.db")
        val conn = BundledSQLiteDriver().open(
            realDbFile.absolutePath,
            SQLITE_OPEN_READWRITE or SQLITE_OPEN_CREATE,
        )
        try {
            fun execSql(sql: String, args: List<String> = emptyList()) {
                conn.prepare(sql).use { stmt ->
                    args.forEachIndexed { idx, v -> stmt.bindText(idx + 1, v) }
                    stmt.step()
                }
            }
            execSql(
                """CREATE VIRTUAL TABLE info USING fts5("語言", "簡稱", "地點", "地圖集二分區", "音典分區", "聲調", "字表來源", "參考文獻", "字數", tokenize='unicode61')""",
            )
            execSql(
                """CREATE VIRTUAL TABLE mcpdict USING fts5("漢字", "shh", tokenize='unicode61')""",
            )
            execSql(
                """CREATE VIRTUAL TABLE langs USING fts5("字組", "語言", "讀音", "註釋", tokenize='unicode61')""",
            )

            val shTones = """{"1":["53","陰平"],"5":["34","陰去"]}"""
            val gzTones = """{"1":["55","陰平"],"2":["35","陰上"],"3":["33","陰去"]}"""
            execSql(
                """INSERT INTO info("語言", "簡稱", "地點", "地圖集二分區", "音典分區", "聲調", "字表來源", "參考文獻", "字數") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                listOf("上海話", "shh", "上海市", "吳語－太湖片", "兩浙－上海", shTones, "實測吳語", "文獻A", "8000"),
            )
            execSql(
                """INSERT INTO info("語言", "簡稱", "地點", "地圖集二分區", "音典分區", "聲調", "字表來源", "參考文獻", "字數") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                listOf("廣州話", "gz", "廣東省 廣州市", "粵語－廣府片", "粵語－廣州", gzTones, "實測粵語", "文獻B", "9000"),
            )
            execSql("""INSERT INTO mcpdict("漢字", "shh") VALUES (?, ?)""", listOf("水", "sɿ5"))
            execSql("""INSERT INTO langs("字組", "語言", "讀音", "註釋") VALUES (?, ?, ?, ?)""", listOf("水", "gz", "sɵy3", "實測讀音"))
        } finally {
            conn.close()
        }

        val apkFile = File(tempDir, "MCPDict-real-fts5.APK")
        writeSyntheticApk(apkFile, realDbFile.readBytes())
        val realBridge = McpDictBridge(
            cacheRootDir = File(tempDir, "real-fts5-cache"),
            dbFactory = AndroidMcpSqliteDbFactory(),
        )
        try {
            val (st, _) = realBridge.mount(apkFile.absolutePath)
            assertEquals(202, st)
            for (i in 0 until 80) {
                val extractSt = realBridge.statusJson()["extraction"]!!.jsonObject["state"]!!.jsonPrimitive.content
                if (extractSt == "ready" || extractSt == "error") break
                Thread.sleep(25)
            }
            assertEquals("ready", realBridge.statusJson()["extraction"]!!.jsonObject["state"]!!.jsonPrimitive.content)
            assertTrue(realBridge.statusJson()["mounted"]!!.jsonPrimitive.boolean)
            val cat = realBridge.getCatalog()
            assertEquals(2, cat["items"]!!.jsonArray.size)

            val luRes = realBridge.lookupChar("水")
            val entries = luRes["items"]!!.jsonArray.associate { it.jsonObject["langKey"]!!.jsonPrimitive.content to it.jsonObject }
            assertTrue("shh" in entries)
            assertTrue("gz" in entries)

            val expGz = realBridge.exportDialect("gz")
            val gzWords = expGz["entries"]!!.jsonArray.associate { it.jsonObject["word"]!!.jsonPrimitive.content to it.jsonObject }
            assertEquals("sɵy˧˧", gzWords["水"]!!["ipa"]!!.jsonPrimitive.content)

            val expShh = realBridge.exportDialect("shh")
            val shhWords = expShh["entries"]!!.jsonArray.associate { it.jsonObject["word"]!!.jsonPrimitive.content to it.jsonObject }
            assertEquals("sɿ˧˦", shhWords["水"]!!["ipa"]!!.jsonPrimitive.content)
        } finally {
            realBridge.unmount(deleteCache = true)
            realBridge.close()
        }

        // 2. Fallback verification: when system SQLite throws FTS5 error even on info & mcpdict, *_content shadow tables recover
        val simDir = File(tempDir, "sim-fts5-info-fallback").apply { mkdirs() }
        val simDb = File(simDir, "fts5_info.db")
        val factory = InMemoryMcpSqliteFactory()
        val syn = syntheticPayload()
        factory.writeFakeDbFile(
            simDb,
            syn.copy(
                infoSql = """CREATE VIRTUAL TABLE info USING fts5("語言", "簡稱", "地點", "地圖集二分區", "音典分區", "聲調", "字表來源", "參考文獻", "字數", tokenize='unicode61')""",
                mcpSql = """CREATE VIRTUAL TABLE mcpdict USING fts5("漢字", "shh", "csl", "nanc", "fkq", "廣韻", "中原音韻", "中唐", "鄭張上古", "白－沙上古", tokenize='unicode61')""",
                simulateNoFts5Module = true,
            ),
        )
        val simBridge = McpDictBridge(cacheRootDir = File(simDir, "cache"), dbFactory = factory)
        try {
            val (mountSt, _) = simBridge.mount(simDb.absolutePath)
            assertEquals(200, mountSt)
            val luBody = simBridge.lookupChar("水")
            assertTrue(luBody["items"]!!.jsonArray.isNotEmpty())
            val expBody = simBridge.exportDialect("shh")
            val words = expBody["entries"]!!.jsonArray.associate { it.jsonObject["word"]!!.jsonPrimitive.content to it.jsonObject }
            assertTrue(words.containsKey("水"))
        } finally {
            simBridge.unmount(deleteCache = true)
            simBridge.close()
        }
    }

    @Test
    fun `mcpdict tone class 0 with explicit non-zero Chao value renders Chao tone bars instead of neutral tone`() {
        val tonesWithVal = mapOf("0" to ("33" to "輕聲實調"), "1" to ("55" to "陰平"))
        val resReal = McpDictNormalizer.normalizeMcpDictCell("ma0", tonesWithVal)
        assertEquals(1, resReal.size)
        assertEquals("ma˧˧", resReal[0].ipa)
        assertEquals("0", resReal[0].toneClass)

        val tonesZeroVal = mapOf("0" to ("0" to "輕聲"))
        val resNeutral0 = McpDictNormalizer.normalizeMcpDictCell("ma0", tonesZeroVal)
        assertEquals(1, resNeutral0.size)
        assertEquals("ma⁰", resNeutral0[0].ipa)

        val tonesEmptyVal = mapOf("0" to ("" to "輕聲"))
        val resNeutralEmpty = McpDictNormalizer.normalizeMcpDictCell("ma0", tonesEmptyVal)
        assertEquals(1, resNeutralEmpty.size)
        assertEquals("ma⁰", resNeutralEmpty[0].ipa)
    }
}
