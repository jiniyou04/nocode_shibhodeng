package com.example.nocode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DataCacheTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun timetable(departure: String) = """
        고유번호,호선,역사코드,역사명,주중주말,방향,급행여부,열차코드,열차도착시간,열차출발시간,출발역,도착역
        1,02호선,001,출발,DAY,IN,0,2312,,$departure,출발,도착
        2,02호선,002,도착,DAY,IN,0,2312,24:00:00,,출발,도착
        3,03호선,003,가,SAT,UP,1,K1,,23:00:00,가,나
        4,03호선,004,나,SAT,UP,1,K1,23:20:00,,가,나
    """.trimIndent()

    @Test
    fun cachedTrainsAreTheSameAndRebuiltWhenTheSourceChanges() {
        val source = temp.newFile("timetable.csv").apply { writeText(timetable("23:50:00")) }
        val cache = File(temp.root, "cache/timetable.bin")
        val parsed = DataCache.trains(source, cache)
        assertTrue(cache.isFile)
        assertEquals(parsed, DataCache.trains(source, cache))

        source.writeText(timetable("23:40:00"))
        source.setLastModified(source.lastModified() + 2_000)
        val changed = DataCache.trains(source, cache)
        assertEquals(RailFiles.readTrains(source), changed)
        assertEquals(23 * 3_600 + 40 * 60, changed.first { it.day == ServiceDay.DAY }.stops.first().departure)
    }

    @Test
    fun brokenCacheFallsBackToTheSource() {
        val source = temp.newFile("timetable.csv").apply { writeText(timetable("23:50:00")) }
        val cache = File(temp.root, "timetable.bin").apply { writeText("broken") }
        assertEquals(RailFiles.readTrains(source), DataCache.trains(source, cache))
    }

    @Test
    fun cachedBusRoutesAreTheSame() {
        val source = temp.newFile("bus.csv").apply {
            writeText("""
                ROUTE_ID,노선명,순번,NODE_ID,ARS_ID,정류소명,X좌표,Y좌표
                100100001,750B,1,111,01001,첫정류장,126.95,37.49
                100100001,750B,2,112,01002,둘째정류장,126.96,37.50
                100100002,6019,1,112,01002,둘째정류장,126.96,37.50
                100100002,6019,2,113,01003,셋째정류장,126.97,37.51
            """.trimIndent())
        }
        val cache = File(temp.root, "bus.bin")
        val parsed = DataCache.buses(source, cache).routes
        assertEquals(parsed, DataCache.buses(source, cache).routes)
        assertEquals(listOf("750B", "6019"), parsed.map { it.name })
    }
}
