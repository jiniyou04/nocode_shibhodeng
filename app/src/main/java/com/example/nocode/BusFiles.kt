package com.example.nocode

import java.io.File
import java.io.InputStream
import java.io.Reader
import java.math.BigDecimal
import java.util.zip.ZipFile

/**
 * 서울시 버스노선별 정류소 정보(XLSX 또는 CSV)를 노선별 정류장 목록으로 읽는다.
 * 열: ROUTE_ID, 노선명, 순번, NODE_ID, ARS_ID, 정류소명, X좌표, Y좌표. 시간 정보는 들어 있지 않다.
 */
object BusFiles {
    private class Columns(
        val route: Int, val name: Int, val order: Int, val node: Int,
        val ars: Int?, val stop: Int, val x: Int, val y: Int
    ) {
        val width = maxOf(route, name, order, node, ars ?: 0, stop, x, y) + 1

        companion object {
            fun of(header: List<String>): Columns {
                val names = header.map { it.removePrefix("\uFEFF").filterNot(Char::isWhitespace).uppercase() }
                fun find(vararg candidates: String): Int? =
                    candidates.firstNotNullOfOrNull { candidate -> names.indexOf(candidate).takeIf { it >= 0 } }
                fun need(vararg candidates: String): Int = find(*candidates)
                    ?: error("버스 노선 파일에서 '${candidates.first()}' 열을 찾을 수 없습니다.")
                return Columns(
                    need("ROUTE_ID", "노선ID"), need("노선명", "ROUTE_NM", "노선번호"), need("순번", "STA_ORDER", "SEQ"),
                    need("NODE_ID", "정류소ID", "정류장ID"), find("ARS_ID", "ARS-ID", "정류소번호"),
                    need("정류소명", "정류장명", "STATION_NM"), need("X좌표", "GPS_X", "경도", "X"),
                    need("Y좌표", "GPS_Y", "위도", "Y")
                )
            }
        }
    }

    private class Entry(val order: Int, val stop: BusStop)

    fun read(file: File): BusNetwork {
        var columns: Columns? = null
        val stops = HashMap<String, BusStop>()
        val names = LinkedHashMap<String, String>()
        val entries = HashMap<String, MutableList<Entry>>()
        val visit = visit@{ cells: List<String> ->
            if (cells.all(String::isBlank)) return@visit
            val c = columns
            if (c == null) {
                columns = Columns.of(cells)
                return@visit
            }
            // 영문 머리글이 한 줄 더 있는 파일도 있어, 숫자가 아닌 행은 건너뛴다.
            if (cells.size < c.width) return@visit
            val route = id(cells[c.route]) ?: return@visit
            val order = cells[c.order].trim().toDoubleOrNull()?.toInt() ?: return@visit
            val node = id(cells[c.node]) ?: return@visit
            val longitude = cells[c.x].trim().toDoubleOrNull()?.takeIf { it in 124.0..132.0 } ?: return@visit
            val latitude = cells[c.y].trim().toDoubleOrNull()?.takeIf { it in 33.0..39.0 } ?: return@visit
            val stop = stops.getOrPut(node) {
                val ars = c.ars?.let { cells[it].trim() }.orEmpty()
                BusStop(node, if (ars.all(Char::isDigit) && ars.length in 1..4) ars.padStart(5, '0') else ars,
                    cells[c.stop].trim(), Point(latitude, longitude))
            }
            names.getOrPut(route) { cells[c.name].trim() }
            entries.getOrPut(route) { mutableListOf() }.add(Entry(order, stop))
        }
        if (isZip(file)) Xlsx.forEachRow(file, visit) else RailFiles.forEachRow(file, visit)
        requireNotNull(columns) { "버스 노선 파일이 비어 있습니다." }
        val routes = names.mapNotNull { (id, name) ->
            val list = entries[id].orEmpty().sortedBy(Entry::order).distinctBy(Entry::order)
            if (list.size < 2) null else BusRoute(id, name, list.map(Entry::stop), list.map(Entry::order))
        }
        require(routes.isNotEmpty()) { "버스 노선 파일에서 노선을 찾을 수 없습니다." }
        return BusNetwork(routes)
    }

    /** 엑셀이 큰 숫자를 1.12000006E8처럼 저장해도 원래 ID로 되돌린다. */
    private fun id(value: String): String? {
        val text = value.trim()
        if (text.isEmpty()) return null
        if (text.all(Char::isDigit)) return text
        return runCatching { BigDecimal(text).toBigIntegerExact().toString() }.getOrNull() ?: text
    }

    private fun isZip(file: File): Boolean = file.inputStream().use { input ->
        val head = ByteArray(2)
        input.read(head) == 2 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()
    }
}

/** 행·문자열 표만 읽는 최소한의 XLSX 리더. 수식·서식은 무시한다. */
internal object Xlsx {
    fun forEachRow(file: File, action: (List<String>) -> Unit) {
        ZipFile(file).use { zip ->
            val strings = zip.getEntry("xl/sharedStrings.xml")?.let { sharedStrings(zip.getInputStream(it)) }.orEmpty()
            val sheet = zip.getEntry("xl/worksheets/sheet1.xml")
                ?: zip.entries().asSequence().filter { Regex("xl/worksheets/sheet\\d+\\.xml").matches(it.name) }
                    .minByOrNull { it.name.filter(Char::isDigit).toIntOrNull() ?: Int.MAX_VALUE }
                ?: error("엑셀 파일에서 시트를 찾을 수 없습니다.")
            zip.getInputStream(sheet).reader(Charsets.UTF_8).buffered(64 * 1024).use { rows(it, strings, action) }
        }
    }

    private fun sharedStrings(input: InputStream): List<String> {
        val list = ArrayList<String>()
        input.reader(Charsets.UTF_8).buffered().use { reader ->
            val xml = TinyXml(reader)
            var current: StringBuilder? = null
            var inText = false
            var phonetic = 0 // 일본어 후리가나(rPh)는 본문이 아니다.
            while (true) {
                when (xml.next()) {
                    TinyXml.Event.START -> when (xml.name) {
                        "si" -> current = StringBuilder()
                        "t" -> inText = true
                        "rPh" -> phonetic++
                    }
                    TinyXml.Event.END -> when (xml.name) {
                        "si" -> {
                            list.add(current?.toString().orEmpty())
                            current = null
                        }
                        "t" -> inText = false
                        "rPh" -> phonetic--
                    }
                    TinyXml.Event.TEXT -> if (inText && phonetic == 0) current?.append(xml.text)
                    TinyXml.Event.EOF -> break
                }
            }
        }
        return list
    }

    private fun rows(reader: Reader, strings: List<String>, action: (List<String>) -> Unit) {
        val xml = TinyXml(reader)
        var row: ArrayList<String>? = null
        var column = 0
        var type: String? = null
        val value = StringBuilder()
        var inValue = false
        while (true) {
            when (xml.next()) {
                TinyXml.Event.START -> when (xml.name) {
                    "row" -> row = ArrayList()
                    "c" -> {
                        column = xml.attribute("r")?.let(::columnIndex) ?: row?.size ?: 0
                        type = xml.attribute("t")
                        value.setLength(0)
                    }
                    "v" -> inValue = true
                    "t" -> if (type == "inlineStr") inValue = true
                }
                TinyXml.Event.TEXT -> if (inValue) value.append(xml.text)
                TinyXml.Event.END -> when (xml.name) {
                    "v", "t" -> inValue = false
                    "c" -> {
                        val cells = row ?: continue
                        val raw = value.toString()
                        val cell = if (type == "s") strings.getOrNull(raw.trim().toIntOrNull() ?: -1).orEmpty() else raw
                        while (cells.size < column) cells.add("")
                        if (cells.size == column) cells.add(cell) else cells[column] = cell
                    }
                    "row" -> {
                        row?.let(action)
                        row = null
                    }
                }
                TinyXml.Event.EOF -> return
            }
        }
    }

    private fun columnIndex(reference: String): Int {
        var index = 0
        for (c in reference) {
            if (c !in 'A'..'Z') break
            index = index * 26 + (c - 'A' + 1)
        }
        return index - 1
    }
}

/** XLSX 안의 단순한 XML용 스트리밍 파서. 네임스페이스 접두어는 떼고 이름만 돌려준다. */
internal class TinyXml(private val reader: Reader) {
    enum class Event { START, END, TEXT, EOF }

    var name = ""
        private set
    var text = ""
        private set
    private val attributes = HashMap<String, String>()
    private var pendingEnd: String? = null
    private var peeked = NONE
    private val buffer = StringBuilder()

    fun attribute(key: String): String? = attributes[key]

    fun next(): Event {
        pendingEnd?.let {
            name = it
            pendingEnd = null
            return Event.END
        }
        while (true) {
            val c = read()
            if (c == -1) return Event.EOF
            if (c != '<'.code) {
                buffer.setLength(0)
                buffer.append(c.toChar())
                while (true) {
                    val d = read()
                    if (d == -1) break
                    if (d == '<'.code) {
                        peeked = d
                        break
                    }
                    buffer.append(d.toChar())
                }
                text = decode(buffer)
                return Event.TEXT
            }
            when (val d = read()) {
                -1 -> return Event.EOF
                '?'.code -> skipPast("?>")
                '!'.code -> {
                    val e = read()
                    if (e == '-'.code) {
                        read()
                        skipPast("-->")
                    } else if (e == '['.code) {
                        repeat(6) { read() } // CDATA[
                        buffer.setLength(0)
                        readUntil("]]>", buffer)
                        text = buffer.toString()
                        return Event.TEXT
                    } else skipPast(">")
                }
                '/'.code -> {
                    buffer.setLength(0)
                    while (true) {
                        val e = read()
                        if (e == -1 || e == '>'.code) break
                        buffer.append(e.toChar())
                    }
                    name = localName(buffer.toString().trim())
                    return Event.END
                }
                else -> {
                    peeked = d
                    readStart()
                    return Event.START
                }
            }
        }
    }

    private fun readStart() {
        attributes.clear()
        buffer.setLength(0)
        var c = read()
        while (c != -1 && !c.toChar().isWhitespace() && c != '/'.code && c != '>'.code) {
            buffer.append(c.toChar())
            c = read()
        }
        name = localName(buffer.toString())
        while (true) {
            while (c != -1 && c.toChar().isWhitespace()) c = read()
            when (c) {
                -1, '>'.code -> return
                '/'.code -> {
                    read() // '>'
                    pendingEnd = name
                    return
                }
            }
            buffer.setLength(0)
            while (c != -1 && c != '='.code && !c.toChar().isWhitespace()) {
                buffer.append(c.toChar())
                c = read()
            }
            val key = localName(buffer.toString())
            while (c != -1 && c != '"'.code && c != '\''.code) c = read()
            val quote = c
            buffer.setLength(0)
            c = read()
            while (c != -1 && c != quote) {
                buffer.append(c.toChar())
                c = read()
            }
            attributes[key] = decode(buffer)
            c = read()
        }
    }

    private fun read(): Int {
        if (peeked != NONE) {
            val c = peeked
            peeked = NONE
            return c
        }
        return reader.read()
    }

    private fun skipPast(end: String) = readUntil(end, null)

    private fun readUntil(end: String, into: StringBuilder?) {
        var matched = 0
        while (true) {
            val c = read()
            if (c == -1) return
            if (c == end[matched].code) {
                matched++
                if (matched == end.length) return
            } else {
                into?.append(end, 0, matched)
                matched = if (c == end[0].code) 1 else 0
                if (matched == 0) into?.append(c.toChar())
            }
        }
    }

    private fun localName(value: String) = value.substringAfter(':')

    companion object {
        private const val NONE = -2

        fun decode(value: CharSequence): String {
            if (value.indexOf('&') < 0) return value.toString()
            val out = StringBuilder(value.length)
            var index = 0
            while (index < value.length) {
                val c = value[index]
                val end = if (c == '&') value.indexOf(';', index) else -1
                if (end < 0) {
                    out.append(c)
                    index++
                    continue
                }
                val entity = value.substring(index + 1, end)
                val decoded = when {
                    entity == "amp" -> "&"
                    entity == "lt" -> "<"
                    entity == "gt" -> ">"
                    entity == "quot" -> "\""
                    entity == "apos" -> "'"
                    entity.startsWith("#x") -> entity.drop(2).toIntOrNull(16)?.let { String(Character.toChars(it)) }
                    entity.startsWith("#") -> entity.drop(1).toIntOrNull()?.let { String(Character.toChars(it)) }
                    else -> null
                }
                if (decoded == null) {
                    out.append(c)
                    index++
                } else {
                    out.append(decoded)
                    index = end + 1
                }
            }
            return out.toString()
        }
    }
}
