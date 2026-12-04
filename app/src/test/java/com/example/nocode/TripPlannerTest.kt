package com.example.nocode

import java.util.Calendar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TripPlannerTest {
    // 2026-11-29(일) 22:40 → 일요일·공휴일 운행
    private val now = seoul(22, 40)
    private val clock = RailClock.at(now)
    private val day = clock.day

    @Test
    fun busOnlyTripUsesStopScheduleAndFreshRealtime() {
        val route = BusRoute("R", "2212", listOf(stop("a", 37.5, 127.0), stop("b", 37.6, 127.0)), listOf(1, 2))
        val option = BusOption(listOf(BusLeg(route, 0, 1)), accessMeters = 400.0, egressMeters = 0.0)
        val planner = TripPlanner(RailPlanner(emptyList()), null)
        val context = TripPlanner.Context(day, clock, emptyList(), null, null, "집")
        val candidates = TripPlanner.Candidates(listOf(option), emptyList(), emptyList())
        val schedules = mapOf("R" to RouteSchedule("R", mapOf(1 to sec(22, 50), 2 to sec(23, 10)), 14, 4))
        val walk = option.accessSeconds(Pace.WALK) * 1_000L
        val run = option.accessSeconds(Pace.RUN) * 1_000L
        val last = seoul(22, 50)
        fun evaluate(arrival: BusArrival?, at: Long, live: Boolean) = planner.evaluate(
            context, candidates, schedules, arrival?.let { mapOf(option.first.boardKey to it) }.orEmpty(), at, live
        ).single()

        val plain = evaluate(null, now, live = true)
        assertEquals(TripKind.BUS, plain.kind)
        assertEquals(last - walk, plain.walk?.leaveBy)
        assertEquals(last - run, plain.run?.leaveBy)

        // 실시간으로 막차가 늦게 오는 게 잡히면 그 시각을 믿는다.
        val delayed = BusArrival(now, last + 5 * 60_000, null, true, false, "5분후", sec(22, 50), 14)
        assertEquals(last + 5 * 60_000 - walk, evaluate(delayed, now, live = true).walk?.leaveBy)
        // 직접 고른 시각이거나, 받은 지 3분 넘은 실시간 정보는 쓰지 않는다.
        assertEquals(last - walk, evaluate(delayed, now, live = false).walk?.leaveBy)
        assertEquals(last - walk, evaluate(delayed, now + 4 * 60_000, live = true).walk?.leaveBy)

        // 2분 뒤 오는 버스는 걸어서 7분 반 걸리는 정류장에서 못 탄다.
        val soon = BusArrival(now, now + 120_000, null, false, false, "2분후", sec(22, 50), 14)
        val status = busLive(soon, now, option.accessSeconds(Pace.WALK))!!
        assertNull(status.next)
        assertTrue(status.missedNext)
        val notStarted = BusArrival(now, null, null, false, false, "운행종료", null, 20)
        assertTrue(busLive(notStarted, now, 100)!!.notRunning)
    }

    @Test
    fun busTransferWorksBackFromTheSecondRoutesLastBus() {
        val a = BusRoute("A", "750B", (0..2).map { stop("a$it", 37.5 + it * 0.01, 127.0) }, listOf(1, 2, 3))
        val b = BusRoute("B", "110A", (0..1).map { stop("b$it", 37.52, 127.0 + it * 0.01) }, listOf(1, 2))
        val option = BusOption(listOf(BusLeg(a, 0, 2), BusLeg(b, 0, 1)), accessMeters = 400.0, egressMeters = 0.0)
        val planner = TripPlanner(RailPlanner(emptyList()), null)
        val context = TripPlanner.Context(day, clock, emptyList(), null, null, "집")
        val candidates = TripPlanner.Candidates(listOf(option), emptyList(), emptyList())
        val walk = option.accessSeconds(Pace.WALK) * 1_000L
        val transfer = option.transferSeconds(Pace.WALK) * 1_000L
        // 750B 막차는 23:00 → 23:20 (20분 탑승), 배차 10분
        val first = RouteSchedule("A", mapOf(1 to sec(23, 0), 3 to sec(23, 20)), 10, 3)
        fun evaluate(vararg schedules: RouteSchedule) =
            planner.evaluate(context, candidates, schedules.associateBy { it.routeId }, emptyMap(), now, false).single()

        // 110A 막차(23:30)에 750B 막차로도 갈아탈 수 있으면 750B 막차 기준.
        val easy = evaluate(first, RouteSchedule("B", mapOf(1 to sec(23, 30)), 8, 3))
        assertEquals(seoul(23, 0) - walk, easy.walk?.leaveBy)
        assertEquals(seoul(23, 30), (easy.walk!!.steps[1] as TripStep.Bus).lastBoard)

        // 110A 막차가 23:10이면 750B 막차로는 늦는다. 배차 10분만큼 더 일찍 타야 한다.
        val tight = evaluate(first, RouteSchedule("B", mapOf(1 to sec(23, 10)), 8, 3))
        assertEquals(seoul(23, 10) - transfer - 20 * 60_000 - 10 * 60_000 - walk, tight.walk?.leaveBy)

        // 갈아탈 노선의 막차 정보가 없으면 판단하지 않는다.
        assertNull(evaluate(first).walk?.leaveBy)
    }

    // 가(출발 근처) ─1호선─ 나 ─1호선─ 집. 나역에서는 23:40 열차가 한 대 더 있다.
    private val ga = Station("1", "가", "1호선")
    private val na = Station("2", "나", "1호선")
    private val home = Station("3", "집", "1호선")
    private val here = Point(37.500, 127.000)
    private val points = StationCoordinates(mapOf(
        ("가" to "1호선") to Point(37.500, 127.001),
        ("나" to "1호선") to Point(37.520, 127.000),
        ("집" to "1호선") to Point(37.540, 127.000)
    ))
    private val rail = RailPlanner(listOf(
        Train(day, "집", false, listOf(
            RailStop(ga, null, sec(23, 0)), RailStop(na, sec(23, 10), sec(23, 10)), RailStop(home, sec(23, 20), null)
        )),
        Train(day, "집", false, listOf(RailStop(na, null, sec(23, 40)), RailStop(home, sec(23, 50), null)))
    ), points)

    @Test
    fun busToAnotherStationCatchesALaterTrain() {
        // 출발지 앞에서 타서 나역 앞(약 44m)에 내리는 버스. 막차 23:20 → 23:30.
        val bus = BusRoute("R1", "506", listOf(stop("r0", 37.500, 127.000), stop("r1", 37.520, 127.0005)), listOf(1, 2))
        val planner = TripPlanner(rail, BusNetwork(listOf(bus)))
        val context = TripPlanner.Context(day, clock, rail.nearby(here), here, rail.pointOf(home), "집")
        val candidates = planner.candidates(context)
        assertEquals(listOf("나"), candidates.busSubway.map { it.station.name })

        val schedules = mapOf("R1" to RouteSchedule("R1", mapOf(1 to sec(23, 20), 2 to sec(23, 30)), 10, 3))
        val trips = planner.evaluate(context, candidates, schedules, emptyMap(), now, live = false)
        // 걸어서 가역 23:00 열차를 타는 것보다, 버스 막차(23:20)로 나역 23:40 열차를 타는 게 늦게 나서도 된다.
        assertEquals(listOf(TripKind.BUS_SUBWAY, TripKind.SUBWAY), trips.map { it.kind })
        val mixed = trips.first().walk!!
        assertEquals(seoul(23, 20), mixed.leaveBy)
        assertEquals(sec(23, 40), (mixed.steps[1] as TripStep.Subway).ride.departure)
        assertEquals(listOf("506", "1호선"), trips.first().lines)
    }

    @Test
    fun subwayThenBusReachesAHomeFarFromTheStation() {
        // 집이 집역에서 2km 넘게 떨어져 있고, 집역 앞(약 30m) 정류장에서 집 앞까지 가는 버스가 있다.
        val farHome = Point(37.560, 127.010)
        val bus = BusRoute("R2", "02", listOf(stop("s0", 37.5402, 127.0002), stop("s1", 37.560, 127.010)), listOf(1, 2))
        val planner = TripPlanner(rail, BusNetwork(listOf(bus)))
        val context = TripPlanner.Context(day, clock, rail.nearby(here), here, farHome, "집")
        val candidates = planner.candidates(context)
        assertEquals(listOf("집"), candidates.subwayBus.map { it.station.name })

        fun evaluate(lastAtStation: Int) = planner.evaluate(context, candidates,
            mapOf("R2" to RouteSchedule("R2", mapOf(1 to lastAtStation, 2 to lastAtStation + 600), 15, 2)),
            emptyMap(), now, live = false)

        // 23:20에 집역에 내려 23:35 막차 버스를 탈 수 있다.
        val trips = evaluate(sec(23, 35))
        val subway = trips.single { it.kind == TripKind.SUBWAY }
        val mixed = trips.single { it.kind == TripKind.SUBWAY_BUS }
        assertEquals(subway.walk?.leaveBy, mixed.walk?.leaveBy)
        assertEquals(listOf("1호선", "02"), mixed.lines)
        assertEquals(seoul(23, 35), (mixed.walk!!.steps[1] as TripStep.Bus).lastBoard)

        // 버스 막차(23:15)가 열차 도착(23:20)보다 이르면 이어 탈 수 없다.
        assertTrue(evaluate(sec(23, 15)).none { it.kind == TripKind.SUBWAY_BUS })
    }

    private fun stop(id: String, latitude: Double, longitude: Double) = BusStop(id, "", id, Point(latitude, longitude))

    private fun sec(hour: Int, minute: Int) = hour * 3_600 + minute * 60

    private fun seoul(hour: Int, minute: Int) = Calendar.getInstance(RailClock.seoul).apply {
        clear()
        set(2026, Calendar.NOVEMBER, 29, hour, minute, 0)
    }.timeInMillis
}
