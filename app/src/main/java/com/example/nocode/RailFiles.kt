package com.example.nocode

import java.io.BufferedReader
import java.io.File
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

enum class RailFile(val filename: String, val label: String, val url: String) {
    TIMETABLE("timetable.csv", "서울 도시철도 열차운행시각표",
        "https://www.data.go.kr/data/15098251/fileData.do"),
    STATIONS("stations.csv", "서울시 역사마스터 정보",
        "https://data.seoul.go.kr/bsp/wgs/dataView/data300View/10048.do"),
    TRANSFERS("transfers.csv", "환승역 거리·소요시간",
        "https://www.data.go.kr/data/15044419/fileData.do"),
    DEPTHS("depths.csv", "서울교통공사 역사 심도",
        "https://data.seoul.go.kr/dataList/OA-13305/S/1/datasetView.do"),
    // 원본이 XLSX일 수도 CSV일 수도 있어 확장자 없이 저장하고, 읽을 때 내용으로 구분한다.
    BUS("bus_routes", "서울시 버스노선별 정류소 정보",
        "https://data.seoul.go.kr/dataList/OA-1095/L/1/datasetView.do")
}

object RailFiles {
    private const val NO_TIME = "00:00:00"
    private val koreanCharsets = listOf("MS949", "x-windows-949", "EUC-KR")

    private data class TripKey(
        val day: ServiceDay, val line: String, val direction: String, val code: String,
        val from: String, val to: String, val express: Boolean
    )

    fun readTrains(file: File): List<Train> {
        val schedules = mutableMapOf<TripKey, MutableList<RailStop>>()
        val stations = mutableMapOf<Pair<String, String>, Station>()
        readCsv(file) { table ->
            val line = table.column("호선", "호선명")
            val code = table.column("역사코드", "역코드", "전철역코드")
            val name = table.column("역사명", "역명", "전철역명")
            val dayColumn = table.column("주중주말", "주중/주말", "요일", "요일구분")
            val direction = table.column("방향", "상하행구분")
            val trainCode = table.column("열차코드", "열차번호")
            val arrival = table.column("열차도착시간", "도착시간")
            val departure = table.column("열차출발시간", "출발시간")
            val from = table.column("출발역")
            val to = table.column("도착역", "종착역")
            val express = table.column("급행여부")
            table.forEach { row ->
                val day = when (row[dayColumn].uppercase()) {
                    "DAY", "평일", "주중", "1" -> ServiceDay.DAY
                    "SAT", "토요일", "2" -> ServiceDay.SAT
                    "END", "일요일", "일요일/공휴일", "공휴일", "3" -> ServiceDay.END
                    else -> return@forEach
                }
                if (row[line].isBlank() || row[code].isBlank() || row[name].isBlank() ||
                    row[trainCode].isBlank()) return@forEach
                // 원본 시각표는 급행이 서지 않고 통과하는 역(또는 시각 미상)을 00:00:00으로 적는다.
                // 그대로 읽으면 '24:00 도착'이 되어 통과역에서 내릴 수 있는 것으로 계산된다.
                if (row[arrival] == NO_TIME && row[express] == "1") return@forEach
                val start = row[departure].takeIf { it != NO_TIME }?.let(::serviceSeconds)
                val end = row[arrival].takeIf { it != NO_TIME }?.let(::serviceSeconds)
                if (start == null && end == null) return@forEach
                val route = lineName(row[line])
                val station = stations.getOrPut(route to row[code]) { Station(row[code], row[name], route) }
                val key = TripKey(
                    day, route, row[direction], row[trainCode], row[from], row[to], row[express] == "1"
                )
                schedules.getOrPut(key) { mutableListOf() }.add(RailStop(station, end, start))
            }
        }
        return schedules.mapNotNull { (key, stops) ->
            val ordered = stops.distinct().sortedBy(RailStop::orderTime)
            if (ordered.size < 2 || ordered.dropLast(1).none { it.departure != null } ||
                ordered.drop(1).none { it.arrival != null }
            ) return@mapNotNull null
            Train(key.day, key.to.ifBlank { ordered.last().station.name }, key.express, ordered)
        }.also { require(it.isNotEmpty()) { "파일에 연결할 수 있는 열차 운행 기록이 없습니다." } }
    }

    fun readStations(file: File): StationCoordinates {
        val names = mutableMapOf<Pair<String, String>, Point>()
        val codes = mutableMapOf<String, Point>()
        val ambiguousCodes = mutableSetOf<String>()
        readCsv(file) { table ->
            val name = table.column("지하철역명", "역사명", "역명", "역한글명칭", "BLDN_NM", "sbwstt_nm")
            val line = table.column("호선", "호선명", "호선명칭", "ROUTE", "lnno")
            val id = table.optionalColumn("지하철역ID", "sbwstt_id", "전철역코드")
            val latitude = table.column("위도", "LAT", "환승역Y좌표")
            val longitude = table.column("경도", "LOT", "LON", "LNT", "환승역X좌표")
            table.forEach { row ->
                val lat = row[latitude].toDoubleOrNull() ?: return@forEach
                val lon = row[longitude].toDoubleOrNull() ?: return@forEach
                if (lat in 33.0..39.0 && lon in 124.0..132.0) {
                    val point = Point(lat, lon)
                    names[stationName(row[name]) to lineName(row[line])] = point
                    val code = id?.let { row[it].trimStart('0') }.orEmpty()
                    if (code.isNotEmpty()) {
                        val previous = codes.putIfAbsent(code, point)
                        if (previous != null && previous != point) ambiguousCodes.add(code)
                    }
                }
            }
        }
        require(names.isNotEmpty()) { "파일에 위도·경도 좌표가 없습니다." }
        return StationCoordinates(names, codes - ambiguousCodes)
    }

    fun readTransfers(file: File): Map<TransferKey, Double> = buildMap {
        readCsv(file) { table ->
            val name = table.column("환승역명", "역명")
            val from = table.column("호선", "기준호선", "환승시작호선")
            val to = table.column("환승노선", "환승호선", "환승종료호선")
            val distance = table.column("환승거리", "환승거리(M)")
            table.forEach { row ->
                val meters = measure(row[distance]) ?: return@forEach
                put(TransferKey(stationName(row[name]), lineName(row[from]), lineName(row[to])), meters)
            }
        }
        for ((key, meters) in toMap()) {
            putIfAbsent(TransferKey(key.station, key.to, key.from), meters)
        }
        require(isNotEmpty()) { "파일에 환승 거리가 없습니다." }
    }

    fun readDepths(file: File): Map<Pair<String, String>, Double> = buildMap {
        readCsv(file) { table ->
            val name = table.column("정거장명", "역명", "역사명")
            val line = table.column("호선", "호선명")
            val depth = table.column(
                "정거장깊이[승강장기준](ⓐ-ⓑ-1.1)(m)", "정거장깊이[선로기준](ⓐ-ⓑ)(m)",
                "정거장깊이[선로기준](m)", "정거장깊이", "심도"
            )
            table.forEach { row ->
                val meters = measure(row[depth]) ?: return@forEach
                put(stationName(row[name]) to lineName(row[line]), meters)
            }
        }
        require(isNotEmpty()) { "파일에 역사 심도가 없습니다." }
    }

    fun serviceSeconds(value: String): Int? {
        val parts = value.split(':')
        if (parts.size !in 2..3) return null
        val hours = parts[0].toIntOrNull() ?: return null
        val minutes = parts[1].toIntOrNull() ?: return null
        val seconds = if (parts.size == 3) parts[2].toIntOrNull() ?: return null else 0
        if (hours !in 0..28 || minutes !in 0..59 || seconds !in 0..59) return null
        return (if (hours < 4) hours + 24 else hours) * 3_600 + minutes * 60 + seconds
    }

    private fun measure(value: String): Double? =
        value.lowercase().removeSuffix("m").replace(",", "").trim().toDoubleOrNull()
            ?.takeIf { it.isFinite() && it >= 0.0 }

    private fun readCsv(file: File, read: (CsvTable) -> Unit) {
        file.bufferedReader(detectCharset(file)).use { reader ->
            val header = reader.readLine()?.removePrefix("\uFEFF")
            require(!header.isNullOrBlank()) { "CSV 파일이 비어 있습니다." }
            read(CsvTable(parseRow(header), reader))
        }
    }

    /** 머리글을 포함한 모든 행을 그대로 넘긴다. (버스 노선 CSV처럼 열 해석을 따로 하는 파일용) */
    internal fun forEachRow(file: File, action: (List<String>) -> Unit) {
        file.bufferedReader(detectCharset(file)).use { reader ->
            reader.forEachLine { line -> if (line.isNotBlank()) action(parseRow(line.removePrefix("\uFEFF"))) }
        }
    }

    private fun detectCharset(file: File): Charset {
        val utf8 = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            java.io.InputStreamReader(file.inputStream(), utf8).use { reader ->
                val buffer = CharArray(8_192)
                while (reader.read(buffer) != -1) Unit
            }
            Charsets.UTF_8
        } catch (_: CharacterCodingException) {
            // 기기마다 지원하는 이름이 달라 차례로 시도한다. 공식 CSV는 EUC-KR로도 깨지지 않는다.
            koreanCharsets.firstNotNullOfOrNull { runCatching { Charset.forName(it) }.getOrNull() }
                ?: error("이 기기에서 한글(CP949) CSV를 읽을 수 없습니다.")
        }
    }

    private class CsvTable(headers: List<String>, private val reader: BufferedReader) {
        private val columns = headers.map(::normalizeHeader)

        fun column(vararg names: String): Int = optionalColumn(*names)
            ?: error("CSV에서 '" + names.first() + "' 열을 찾을 수 없습니다.")

        fun optionalColumn(vararg names: String): Int? = names.firstNotNullOfOrNull { name ->
            columns.indexOf(normalizeHeader(name)).takeIf { it >= 0 }
        }

        fun forEach(action: (List<String>) -> Unit) {
            reader.forEachLine { line ->
                val cells = parseRow(line)
                if (cells.size == columns.size) action(cells)
            }
        }
    }

    private fun normalizeHeader(value: String) = value.filterNot(Char::isWhitespace).uppercase()

    private fun parseRow(line: String): List<String> {
        val values = mutableListOf<String>()
        val cell = StringBuilder()
        var quoted = false
        var index = 0
        while (index < line.length) {
            val c = line[index++]
            when {
                c == '"' && quoted && line.getOrNull(index) == '"' -> {
                    cell.append('"')
                    index++
                }
                c == '"' -> quoted = !quoted
                c == ',' && !quoted -> {
                    values.add(cell.toString().trim())
                    cell.clear()
                }
                else -> cell.append(c)
            }
        }
        values.add(cell.toString().trim())
        return values
    }
}

