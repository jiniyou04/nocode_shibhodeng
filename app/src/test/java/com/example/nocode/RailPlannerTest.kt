package com.example.nocode

import java.io.File
import java.nio.charset.Charset
import java.util.Calendar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RailPlannerTest {
    private val start = Station("1", "출발", "1호선")
    private val transferIn = Station("2", "환승", "1호선")
    private val transferOut = Station("3", "환승", "2호선")
    private val home = Station("4", "도착", "2호선")

    @Test
    fun measuredTransferCanAllowLaterTrainAtFasterPace() {
        val rail = RailPlanner(
            listOf(
                ride(start, transferIn, "23:55:00", "24:00:00"),
                ride(start, transferIn, "24:00:00", "24:05:00"),
                ride(transferOut, home, "24:09:00", "24:14:00")
            ),
            transfers = mapOf(TransferKey("환승", "1호선", "2호선") to 240.0)
        )
        val result = rail.plan(ServiceDay.SAT, listOf(Origin(start, 160.0)), home.place)
        assertEquals(at("23:55:00"), result.walk?.first?.departure)
        assertEquals(at("24:00:00"), result.run?.first?.departure)
        assertEquals(at("24:09:00"), result.run?.first?.next?.departure)
        assertTrue(result.run!!.deadline > result.walk!!.deadline)
        assertNull(rail.plan(ServiceDay.DAY, listOf(Origin(start, 160.0)), home.place).run)
    }

    @Test
    fun expressTrainMustActuallyStopAtDestination() {
        val shortTurn = Station("5", "중간", "2호선")
        val rail = RailPlanner(listOf(
            ride(transferOut, home, "23:45:00", "23:58:00"),
            ride(transferOut, shortTurn, "23:52:00", "24:07:00")
        ))
        val result = rail.plan(ServiceDay.SAT, listOf(Origin(transferOut, 0.0)), home.place)
        assertEquals(at("23:45:00"), result.walk?.first?.departure)
    }

    @Test
    fun afterMidnightUsesPreviousServiceDay() {
        val sunday = Calendar.getInstance(RailClock.seoul).apply {
            clear()
            set(2026, Calendar.NOVEMBER, 29, 0, 30, 0)
        }
        val clock = RailClock.at(sunday.timeInMillis)
        assertEquals(ServiceDay.SAT, clock.day)
        assertEquals(clock.midnight + at("24:30:00") * 1_000L, sunday.timeInMillis)
        sunday.set(Calendar.HOUR_OF_DAY, 4)
        assertEquals(ServiceDay.END, RailClock.at(sunday.timeInMillis).day)
    }

    @Test
    fun csvAcceptsKoreanEncodingAndPreservesAfterMidnightDepartures() {
        val file = File.createTempFile("makcha-", ".csv")
        try {
            val data = """
                고유번호,호선,역사코드,역사명,주중주말,방향,급행여부,열차코드,열차도착시간,열차출발시간,출발역,도착역
                2,02호선,002,도착,SAT,IN,0,2312,24:20:00,,출발,도착
                1,02호선,001,"출발(별칭,구역)",SAT,IN,0,2312,,24:12:00,출발,도착
            """.trimIndent()
            for (encoding in listOf(Charsets.UTF_8, Charset.forName("MS949"))) {
                file.writeText(data, encoding)
                val train = RailFiles.readTrains(file).single()
                assertEquals(ServiceDay.SAT, train.day)
                assertEquals("출발", train.stops.first().station.place)
                assertEquals("2호선", train.stops.first().station.line)
                assertEquals(at("24:12:00"), train.stops.first().departure)
                assertEquals(at("24:20:00"), train.stops.last().arrival)
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun noTimeMarkerIsNotTreatedAsMidnight() {
        // 실제 서울교통공사 CSV 형식: 급행 통과역과 시각 미상은 00:00:00으로 적혀 있다.
        val file = File.createTempFile("makcha-", ".csv")
        try {
            file.writeText("""
                고유번호,호선,역사코드,역사명,주중주말,방향,급행여부,열차코드,열차도착시간,열차출발시간,출발역,도착역
                1,"1","0001",급행출발,DAY,UP,"1",K1,,"23:00:00",급행출발,급행종점
                2,"1","0002",통과역,DAY,UP,"1",K1,"00:00:00","23:05:00",급행출발,급행종점
                3,"1","0003",급행종점,DAY,UP,"1",K1,"23:10:00",,급행출발,급행종점
                4,"3","0004",가,DAY,DOWN,"0",301,,"21:00:00",가,다
                5,"3","0005",나,DAY,DOWN,"0",301,"00:00:00","21:05:00",가,다
                6,"3","0006",다,DAY,DOWN,"0",301,"21:10:00","00:00:00",가,다
            """.trimIndent())
            val trains = RailFiles.readTrains(file)
            val express = trains.single { it.express }
            assertEquals(listOf("급행출발", "급행종점"), express.stops.map { it.station.name })
            val local = trains.single { !it.express }
            assertEquals(listOf("가", "나", "다"), local.stops.map { it.station.name })
            assertNull(local.stops[1].arrival)
            assertEquals(at("21:05:00"), local.stops[1].departure)
            assertNull(local.stops[2].departure)

            val rail = RailPlanner(trains)
            val start = Origin(express.stops.first().station, 0.0)
            assertNull(rail.plan(ServiceDay.DAY, listOf(start), "통과역").walk)
            assertNull(rail.plan(ServiceDay.DAY, listOf(Origin(local.stops[0].station, 0.0)), "나").walk)
        } finally {
            file.delete()
        }
    }

    @Test
    fun chongshinUnivAndIsuAreOneTransferStation() {
        assertEquals(stationName("이수"), stationName("총신대입구(이수)"))
        assertEquals(stationName("이수"), stationName("총신대입구"))
        val sadang = Station("0433", "사당", "4호선")
        val line4 = Station("0432", "총신대입구", "4호선")
        val line7Home = Station("2738", "이수", "7호선")
        val rail = RailPlanner(listOf(Train(ServiceDay.SAT, "당고개", false, listOf(
            RailStop(sadang, null, at("23:50:00")), RailStop(line4, at("23:52:00"), null)
        ))))
        val result = rail.plan(ServiceDay.SAT, listOf(Origin(sadang, 0.0)), line7Home.place)
        assertEquals(at("23:50:00"), result.walk?.first?.departure)
    }

    @Test
    fun mapSketchFollowsEveryStopAndTransfer() {
        val middle = Station("9", "중간역", "1호선")
        val points = mapOf(
            start to Point(37.50, 127.00), middle to Point(37.51, 127.01), transferIn to Point(37.52, 127.02),
            transferOut to Point(37.5205, 127.0205), home to Point(37.53, 127.03)
        )
        val rail = RailPlanner(
            listOf(
                Train(ServiceDay.SAT, "환승", false, listOf(
                    RailStop(start, null, at("23:50:00")), RailStop(middle, at("23:52:00"), at("23:52:30")),
                    RailStop(transferIn, at("23:55:00"), null)
                )),
                ride(transferOut, home, "24:05:00", "24:10:00")
            ),
            StationCoordinates(points.mapKeys { (station, _) -> station.place to station.line })
        )
        val journey = rail.plan(ServiceDay.SAT, listOf(Origin(start, 300.0)), home.place).walk!!
        val here = Point(37.499, 126.998)
        val sketch = rail.sketch(journey, here, "요약")!!

        assertEquals(listOf(true, false, true, false), sketch.legs.map { it.walk })
        assertEquals(listOf(here, points[start]), sketch.legs[0].points)
        assertEquals(listOf(points[start], points[middle], points[transferIn]), sketch.legs[1].points)
        assertEquals("1호선", sketch.legs[1].line)
        assertEquals(listOf(points[transferIn], points[transferOut]), sketch.legs[2].points)
        assertEquals("2호선", sketch.legs[3].line)
        assertEquals(listOf(PinKind.START, PinKind.BOARD, PinKind.TRANSFER, PinKind.ARRIVE), sketch.pins.map { it.kind })
        assertNull(RailPlanner(rail.trains).sketch(journey, here, "좌표 없음"))
    }

    @Test
    fun lockScreenMovesFromWalkDeadlineToRunDeadline() {
        val walk = 1_000L
        val run = 2_000L
        assertEquals(DeadlineNotification.Stage.WALK, DeadlineNotification.stage(500, walk, run))
        assertEquals(DeadlineNotification.Stage.WARNING, DeadlineNotification.stage(1_000, walk, run))
        assertEquals(DeadlineNotification.Stage.WARNING, DeadlineNotification.stage(1_999, walk, run))
        assertEquals(DeadlineNotification.Stage.DONE, DeadlineNotification.stage(2_000, walk, run))
        assertEquals(DeadlineNotification.Stage.RUN, DeadlineNotification.stage(500, null, run))
    }

    private fun ride(from: Station, to: Station, departure: String, arrival: String) =
        Train(ServiceDay.SAT, to.name, false, listOf(
            RailStop(from, null, at(departure)), RailStop(to, at(arrival), null)
        ))

    private fun at(time: String): Int = requireNotNull(RailFiles.serviceSeconds(time))
}

