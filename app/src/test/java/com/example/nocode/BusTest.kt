package com.example.nocode

import java.io.File
import java.nio.charset.Charset
import java.util.Calendar
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BusTest {
    @Test
    fun xlsxRoutesAreOrderedByStopSequence() {
        val file = File.createTempFile("bus-", ".xlsx")
        try {
            ZipOutputStream(file.outputStream()).use { zip ->
                fun put(name: String, text: String) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(text.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
                val headers = listOf("ROUTE_ID", "노선명", "순번", "NODE_ID", "ARS_ID", "정류소명", "X좌표", "Y좌표")
                val strings = headers + listOf("N61", "가 정류장", "나&amp;다", "라 정류장", "01001", "01002", "01003")
                put("xl/sharedStrings.xml", "<?xml version=\"1.0\"?><sst xmlns=\"x\">" + strings.joinToString("") {
                    if (it == "나&amp;다") "<si><r><t>나</t></r><r><t xml:space=\"preserve\">&amp;다</t></r></si>"
                    else "<si><t>$it</t></si>"
                } + "</sst>")
                fun s(index: Int) = "t=\"s\"><v>$index</v>"
                fun row(r: Int, ord: Int, node: String, ars: Int, name: Int, x: String, y: String) =
                    "<row r=\"$r\"><c r=\"A$r\"><v>1.00100589E8</v></c><c r=\"B$r\" ${s(8)}</c>" +
                        "<c r=\"C$r\"><v>$ord</v></c><c r=\"D$r\"><v>$node</v></c><c r=\"E$r\" ${s(ars)}</c>" +
                        "<c r=\"F$r\" ${s(name)}</c><c r=\"G$r\"><v>$x</v></c><c r=\"H$r\"><v>$y</v></c></row>"
                put("xl/worksheets/sheet1.xml", "<worksheet><sheetData>" +
                    "<row r=\"1\">" + headers.indices.joinToString("") { "<c r=\"${'A' + it}1\" ${s(it)}</c>" } + "</row>" +
                    "<row r=\"2\"><c r=\"A2\"/></row>" +
                    row(3, 2, "114000216", 13, 10, "126.95", "37.51") +
                    row(4, 1, "114000395", 12, 9, "126.94", "37.50") +
                    row(5, 3, "114000213", 14, 11, "126.96", "37.52") +
                    "</sheetData></worksheet>")
            }
            val route = BusFiles.read(file).routes.single()
            assertEquals("100100589", route.id)
            assertEquals("N61", route.name)
            assertEquals(listOf("가 정류장", "나&다", "라 정류장"), route.stops.map(BusStop::name))
            assertEquals(listOf(1, 2, 3), route.orders)
            assertEquals("01002", route.stops[1].arsId)
            assertEquals(Point(37.51, 126.95), route.stops[1].point)
        } finally {
            file.delete()
        }
    }

    @Test
    fun koreanCsvIsReadToo() {
        val file = File.createTempFile("bus-", ".csv")
        try {
            file.writeText("""
                ROUTE_ID,노선명,순번,NODE_ID,ARS_ID,정류소명,X좌표,Y좌표
                100100166,2212,1,222001651,42067,202번종점,127.1089104128,37.6466604389
                100100166,2212,2,222001970,42069,불암동,127.10,37.64
            """.trimIndent(), Charset.forName("MS949"))
            val route = BusFiles.read(file).routes.single()
            assertEquals("2212", route.name)
            assertEquals(listOf("202번종점", "불암동"), route.stops.map(BusStop::name))
        } finally {
            file.delete()
        }
    }

    @Test
    fun directBusBoardsNearOriginAndNeverRidesBackwards() {
        val home = Point(37.60, 127.00)
        val here = Point(37.50, 127.00)
        val stops = (0..10).map { BusStop("$it", "", "정류장$it", Point(37.50 + it * 0.01, 127.00)) }
        val forward = BusRoute("1", "100", stops, stops.indices.map { it + 1 })
        val backward = BusRoute("2", "200", stops.reversed(), stops.indices.map { it + 1 })
        val options = BusNetwork(listOf(forward, backward)).direct(here, home)
        val option = options.single()
        assertEquals("100", option.first.route.name)
        assertEquals("정류장0", option.first.boardStop.name)
        assertEquals("정류장10", option.first.alightStop.name)
        assertEquals(10, option.stopCount)
        assertTrue(BusNetwork(listOf(forward)).direct(here, Point(37.502, 127.0)).isEmpty())
    }

    @Test
    fun oneTransferJoinsRoutesWhoseStopsAreClose() {
        val here = Point(37.50, 127.00)
        val home = Point(37.5509, 127.05)
        // A: 북쪽으로 5정거장. B: A 종점에서 약 100m 떨어진 정류장에서 출발해 동쪽 집 앞까지.
        val northStops = (0..5).map { BusStop("a$it", "", "북$it", Point(37.50 + it * 0.01, 127.00)) }
        val eastStops = (0..5).map { BusStop("b$it", "", "동$it", Point(37.5509, 127.00 + it * 0.01)) }
        val north = BusRoute("A", "750B", northStops, northStops.indices.map { it + 1 })
        val east = BusRoute("B", "110A", eastStops, eastStops.indices.map { it + 1 })
        val option = BusNetwork(listOf(north, east)).plan(here, home).single()
        assertEquals(listOf("750B", "110A"), option.legs.map { it.route.name })
        assertEquals("북5", option.first.alightStop.name)
        assertEquals("동0", option.last.boardStop.name)
        assertEquals("동5", option.last.alightStop.name)
        assertTrue(option.transferMeters in 90.0..110.0)

        // 한 번에 가는 노선이 있으면 그 노선이 먼저 나온다.
        val diagonal = (0..5).map { BusStop("c$it", "", "대각$it", Point(37.50 + it * 0.01018, 127.00 + it * 0.01)) }
        val direct = BusRoute("C", "740", diagonal, diagonal.indices.map { it + 1 })
        val options = BusNetwork(listOf(north, east, direct)).plan(here, home)
        assertEquals(listOf("740"), options.first().legs.map { it.route.name })
        assertEquals(2, options.size)
    }

    @Test
    fun arrivalResponseKeepsRealtimeAndScheduledLastBus() {
        val now = 1_000_000L
        val arrival = BusApi.parse("""
            {"msgHeader":{"headerMsg":"정상적으로 처리되었습니다.","headerCd":"0","itemCount":0},
             "msgBody":{"itemList":[{"stNm":"태릉","rtNm":"2212","arrmsg1":"2분46초후[3번째 전]",
               "arrmsg2":"출발대기","traTime1":"166","traTime2":"0","isLast1":"0","isLast2":"1",
               "lastTm":"20261129225000","term":"14","routeType":"3"}]}}
        """.trimIndent(), now)
        assertEquals(now + 166_000, arrival.first)
        assertNull(arrival.second)
        assertFalse(arrival.firstLast)
        assertEquals(22 * 3_600 + 50 * 60, arrival.lastSecond)
        assertEquals(14, arrival.term)
        assertEquals(3, arrival.routeType)

        val nightBeforeService = BusApi.parse("""
            {"msgHeader":{"headerCd":"0"},"msgBody":{"itemList":[{"arrmsg1":"운행종료","arrmsg2":"운행종료",
             "traTime1":"0","traTime2":"0","lastTm":"2026112900","term":"20"}]}}
        """.trimIndent(), now)
        assertTrue(nightBeforeService.ended)
        assertNull(nightBeforeService.lastSecond)

        val error = runCatching {
            BusApi.parse("""{"error":"Unauthorized","message":"유효하지 않은 서비스키입니다","status":401}""", now)
        }.exceptionOrNull()
        assertEquals("유효하지 않은 서비스키입니다", error?.message)
    }


    @Test
    fun routeScheduleGivesLastBusAtEveryStopInServiceDaySeconds() {
        val schedule = BusApi.parseSchedule("""
            {"msgHeader":{"headerCd":"0"},"msgBody":{"itemList":[
              {"staOrd":"1","lastTm":"2026112900","term":"7","routeType":"3"},
              {"staOrd":"2","lastTm":"20261129223900","term":"7","routeType":"3"},
              {"staOrd":"90","lastTm":"20261130004300","term":"7","routeType":"3"}]}}
        """.trimIndent(), "100100079")
        // 종점의 깨진 값은 버리고, 자정 넘은 막차는 지하철 시간표처럼 24시 이후로 센다.
        assertEquals(mapOf(2 to 22 * 3_600 + 39 * 60, 90 to 24 * 3_600 + 43 * 60), schedule.lastByOrder)
        assertEquals(7, schedule.term)
        assertEquals(3, schedule.routeType)
        assertNull(BusApi.serviceSecond("2026112900"))
    }

    @Test
    fun nightBusesAreNeverUsed() {
        // 심야버스는 도착정보 API가 운행 시각을 주지 않아 막차를 계산할 수 없다.
        val here = Point(37.50, 127.00)
        val home = Point(37.60, 127.00)
        val stops = (0..10).map { BusStop("$it", "", "정류장$it", Point(37.50 + it * 0.01, 127.00)) }
        val night = BusRoute("1", "N61", stops, stops.indices.map { it + 1 })
        assertTrue(BusNetwork(listOf(night)).plan(here, home).isEmpty())
        assertEquals(1, BusNetwork(listOf(night.copy(name = "461"))).plan(here, home).size)
    }
}
