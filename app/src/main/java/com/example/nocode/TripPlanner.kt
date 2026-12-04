package com.example.nocode

import kotlin.math.abs
import kotlin.math.floor

enum class TripKind { SUBWAY, BUS, BUS_SUBWAY, SUBWAY_BUS }

sealed class TripStep {
    /** 지하철 구간(환승 포함). [ride]부터 next로 이어진다. */
    data class Subway(val ride: Ride) : TripStep()

    /** 버스 구간. [lastBoard]는 이 정류장의 막차, [boardBy]는 이 경로로 집에 가려면 늦어도 타야 하는 시각. */
    data class Bus(val leg: BusLeg, val lastBoard: Long?, val boardBy: Long?) : TripStep()
}

/** 한 속도(보통 걸음/빠르게 뛰기)로 갈 때의 경로. [leaveBy]는 현재 위치를 늦어도 떠나야 하는 시각(모르면 null). */
data class TripPlan(val steps: List<TripStep>, val leaveBy: Long?, val accessSeconds: Int)

/**
 * 집까지 가는 한 가지 방법. 지하철·버스·섞어 타기를 같은 기준(현재 위치를 늦어도 떠나야 하는 시각)으로 비교한다.
 * 속도에 따라 탈 수 있는 차가 달라 [walk]·[run]을 따로 둔다.
 */
data class Trip(val kind: TripKind, val walk: TripPlan?, val run: TripPlan?) {
    private val main get() = walk ?: run ?: error("경로가 비어 있습니다.")

    /** 같은 경로인지 가리는 키(시각 제외). 다시 계산해도 같은 경로면 같다. */
    val key: String
        get() = main.steps.joinToString("|") { step ->
            when (step) {
                is TripStep.Subway -> rides(step.ride).joinToString(">") { it.from.line + ":" + it.from.place + ":" + it.to.place }
                is TripStep.Bus -> step.leg.boardKey + ">" + step.leg.alightKey
            }
        }

    /** 화면에 노선 배지로 보여줄 이름(지하철 호선, 버스 번호) 순서. */
    val lines: List<String>
        get() = main.steps.flatMap { step ->
            when (step) {
                is TripStep.Subway -> rides(step.ride).map { it.from.line }
                is TripStep.Bus -> listOf(step.leg.route.name)
            }
        }.fold(mutableListOf()) { list, line -> if (list.lastOrNull() != line) list += line; list }

    fun plan(pace: Pace): TripPlan? = if (pace == Pace.RUN) run else walk
}

fun rides(first: Ride): List<Ride> = generateSequence(first) { it.next }.toList()

/** 버스 노선별 막차 시간표(운행일 기준 초)를 그날의 실제 시각으로 바꿔 준다. */
class BusSchedules(private val routes: Map<String, RouteSchedule>, private val midnight: Long) {
    fun has(route: BusRoute) = route.id in routes
    fun lastAt(route: BusRoute, index: Int): Long? =
        routes[route.id]?.lastByOrder?.get(route.orders[index])?.let { midnight + it * 1_000L }
    fun term(route: BusRoute): Int? = routes[route.id]?.term
    fun type(route: BusRoute): Int? = routes[route.id]?.routeType
}

/**
 * 지하철 시간표와 버스 막차 시간표를 함께 써서 집에 가는 경로를 찾는다.
 * 1) [candidates]: 좌표만으로 버스가 들어갈 만한 경로 후보를 고른다(버스 시간표를 받을 노선을 정하기 위해).
 * 2) [evaluate]: 받은 버스 시간표·실시간 도착과 지하철 시간표로 경로마다 "늦어도 떠나야 하는 시각"을 구한다.
 */
class TripPlanner(private val rail: RailPlanner, private val buses: BusNetwork?) {
    data class Context(
        val day: ServiceDay, val clock: RailClock, val origins: List<Origin>, val origin: Point?,
        val home: Point?, val homePlace: String
    )

    data class BusSubway(val leg: BusLeg, val accessMeters: Double, val station: Station, val meters: Double)
    data class SubwayBus(val leg: BusLeg, val station: Station, val meters: Double)

    data class Candidates(val bus: List<BusOption>, val busSubway: List<BusSubway>, val subwayBus: List<SubwayBus>) {
        val routes: List<BusRoute>
            get() = (bus.flatMap { option -> option.legs.map { it.route } } + busSubway.map { it.leg.route } +
                subwayBus.map { it.leg.route }).distinctBy { it.id }

        companion object {
            val EMPTY = Candidates(emptyList(), emptyList(), emptyList())
        }
    }

    private val stationGrid: Map<Long, List<Pair<Station, Point>>> by lazy {
        rail.stations.mapNotNull { station -> rail.pointOf(station)?.let { station to it } }
            .groupBy { cell(it.second) }
    }

    fun candidates(context: Context): Candidates {
        val network = buses ?: return Candidates.EMPTY
        val origin = context.origin ?: return Candidates.EMPTY
        val home = context.home
        val bus = if (home != null) network.plan(origin, home, limit = 3) else emptyList()
        return Candidates(bus, busToSubway(network, context, origin),
            if (home != null) subwayToBus(network, context, home) else emptyList())
    }

    /** 버스로 다른 역에 가서 지하철을 타는 경로. 그냥 지하철로 가는 것보다 늦게 나서도 되는 것만 남긴다. */
    private fun busToSubway(network: BusNetwork, context: Context, origin: Point): List<BusSubway> {
        val subwayOnly = rail.plan(context.day, context.origins, context.homePlace).walk?.deadline
        class Best(val estimate: Int, val candidate: BusSubway)
        val best = HashMap<String, Best>()
        network.forEachRideFrom(origin, 700.0) { leg, access ->
            val stop = leg.alightStop.point
            for ((station, point) in near(stop)) {
                if (station.place == context.homePlace) continue
                val meters = within(stop, point, TRANSFER_WALK) ?: continue
                val journey = rail.plan(context.day, listOf(Origin(station, meters)), context.homePlace).walk
                    ?: continue
                val estimate = journey.deadline - leg.route.rideSeconds(leg.board, leg.alight) -
                    Pace.WALK.seconds(access * DETOUR)
                val previous = best[leg.route.id]
                if (previous == null || estimate > previous.estimate) {
                    best[leg.route.id] = Best(estimate, BusSubway(leg, access, station, meters))
                }
            }
        }
        val threshold = subwayOnly?.plus(120) ?: Int.MIN_VALUE
        return best.values.filter { it.estimate > threshold }.sortedByDescending { it.estimate }
            .take(3).map { it.candidate }
    }

    /** 지하철로 집 근처 노선이 지나는 역까지 가서 버스로 갈아타는 경로 후보. 버스 구간이 짧은 노선부터 고른다. */
    private fun subwayToBus(network: BusNetwork, context: Context, home: Point): List<SubwayBus> {
        // 집 근처 역에서 내려 걷는 경로는 지하철만으로 이미 계산한다. 집이 그 역에서 멀 때만 그 역에서 버스를 탄다.
        val homeStationFar = rail.stations.filter { it.place == context.homePlace }
            .mapNotNull(rail::pointOf).all { it.metersTo(home) > 700 }
        val perRoute = HashMap<String, MutableList<Pair<Int, SubwayBus>>>()
        network.forEachRideTo(home, 700.0) { leg, egress ->
            val stop = leg.boardStop.point
            for ((station, point) in near(stop)) {
                if (station.place == context.homePlace && !homeStationFar) continue
                val meters = within(stop, point, TRANSFER_WALK) ?: continue
                val cost = leg.route.rideSeconds(leg.board, leg.alight) + Pace.WALK.seconds((egress + meters) * DETOUR)
                perRoute.getOrPut(leg.route.id) { mutableListOf() } += cost to SubwayBus(leg, station, meters)
            }
        }
        return perRoute.values.map { list -> list.sortedBy { it.first } }
            .sortedBy { it.first().first }.take(3)
            .flatMap { list -> list.take(8).map { it.second } }
    }

    /**
     * 경로마다 "늦어도 떠나야 하는 시각"을 구해 늦게 나서도 되는 순으로 돌려준다.
     * [realtime]은 정류장 키별 실시간 도착(첫 버스에만 쓴다), [live]가 false(고른 시각)면 실시간은 쓰지 않는다.
     */
    fun evaluate(
        context: Context, candidates: Candidates, schedules: Map<String, RouteSchedule>,
        realtime: Map<String, BusArrival>, now: Long, live: Boolean
    ): List<Trip> {
        val midnight = context.clock.midnight
        val schedule = BusSchedules(schedules, midnight)
        fun epoch(seconds: Int) = midnight + seconds * 1_000L

        /** 첫 버스는 실시간 정보로 막차 시각을 고친다(막차 표시·지연). */
        fun lastBoard(leg: BusLeg, first: Boolean): Long? {
            val arrival = realtime[leg.boardKey]
            val scheduled = schedule.lastAt(leg.route, leg.board) ?: arrival?.lastSecond?.let(::epoch)
            if (!first || !live || arrival == null || now - arrival.fetchedAt > FRESH) return scheduled
            val flagged = when {
                arrival.firstLast && arrival.first != null -> arrival.first
                arrival.secondLast && arrival.second != null -> arrival.second
                else -> null
            }
            return flagged ?: listOfNotNull(scheduled, arrival.first, arrival.second).maxOrNull()
        }

        /** [leg]로 하차 정류장에 [arriveBy]까지(null이면 제한 없음) 닿으려면 늦어도 탈 시각. */
        fun boardBy(leg: BusLeg, arriveBy: Long?, last: Long?): Long? {
            if (last == null) return null
            if (arriveBy == null) return last
            val board = schedule.lastAt(leg.route, leg.board)
            val alight = schedule.lastAt(leg.route, leg.alight)
            // 막차 시간표의 두 정류장 시각 차이로 탑승 시간을 잰다. 없으면 거리로 짐작한다.
            val ride = if (board != null && alight != null && alight > board && alight - board < 3 * HOUR) alight - board
            else leg.route.rideSeconds(leg.board, leg.alight) * 1_000L
            if (last + ride <= arriveBy) return last
            // 막차로는 못 맞춘다. 더 이른 차를 타야 하는데 언제 올지 몰라 배차 간격만큼 여유를 둔다.
            val wait = (schedule.term(leg.route) ?: 10).coerceIn(1, 60) * 60_000L
            return minOf(last, arriveBy - ride - wait)
        }

        val trips = mutableListOf<Trip>()

        // 1) 지하철만
        val subway = rail.plan(context.day, context.origins, context.homePlace)
        fun subwayPlan(journey: Journey?) = journey?.let {
            TripPlan(listOf(TripStep.Subway(it.first)), epoch(it.deadline), it.accessSeconds)
        }
        if (subway.walk != null || subway.run != null) {
            trips += Trip(TripKind.SUBWAY, subwayPlan(subway.walk), subwayPlan(subway.run))
        }

        // 2) 버스만 (한 번 갈아타기까지)
        for (option in candidates.bus) {
            fun plan(pace: Pace): TripPlan {
                val first = option.first
                val second = option.legs.getOrNull(1)
                val secondBoard = second?.let { boardBy(it, null, lastBoard(it, false)) }
                val firstBoard = if (second != null && secondBoard == null) null
                else boardBy(first, secondBoard?.minus(option.transferSeconds(pace) * 1_000L), lastBoard(first, true))
                val access = option.accessSeconds(pace)
                val steps = listOfNotNull(
                    TripStep.Bus(first, lastBoard(first, true), firstBoard),
                    second?.let { TripStep.Bus(it, lastBoard(it, false), secondBoard) }
                )
                return TripPlan(steps, firstBoard?.minus(access * 1_000L), access)
            }
            trips += Trip(TripKind.BUS, plan(Pace.WALK), plan(Pace.RUN))
        }

        // 3) 버스 → 지하철
        for (candidate in candidates.busSubway) {
            val result = rail.plan(context.day, listOf(Origin(candidate.station, candidate.meters)), context.homePlace)
            fun plan(pace: Pace, journey: Journey?): TripPlan? {
                journey ?: return null
                val board = boardBy(candidate.leg, epoch(journey.deadline), lastBoard(candidate.leg, true))
                val access = pace.seconds(candidate.accessMeters * DETOUR)
                return TripPlan(
                    listOf(TripStep.Bus(candidate.leg, lastBoard(candidate.leg, true), board), TripStep.Subway(journey.first)),
                    board?.minus(access * 1_000L), access
                )
            }
            val walk = plan(Pace.WALK, result.walk)
            val run = plan(Pace.RUN, result.run)
            if (walk != null || run != null) trips += Trip(TripKind.BUS_SUBWAY, walk, run)
        }

        // 4) 지하철 → 버스: 버스 막차에서 역까지 걷는 시간을 빼 "그 역에 늦어도 도착할 시각"을 정하고 지하철로 거꾸로 찾는다.
        if (candidates.subwayBus.isNotEmpty()) {
            val targets = Pace.entries.associateWith { HashMap<String, Int>() }
            val chosen = Pace.entries.associateWith { HashMap<String, Pair<SubwayBus, Long>>() }
            for (candidate in candidates.subwayBus) {
                val board = boardBy(candidate.leg, null, lastBoard(candidate.leg, false)) ?: continue
                for (pace in Pace.entries) {
                    val exit = 60 + pace.seconds(candidate.meters * DETOUR)
                    val arrive = ((board - midnight) / 1_000).toInt() - exit
                    val place = candidate.station.place
                    if (arrive > (targets.getValue(pace)[place] ?: Int.MIN_VALUE)) {
                        targets.getValue(pace)[place] = arrive
                        chosen.getValue(pace)[place] = candidate to board
                    }
                }
            }
            if (targets.getValue(Pace.WALK).isNotEmpty()) {
                val result = rail.planTo(context.day, context.origins, targets.getValue(Pace.WALK), targets.getValue(Pace.RUN))
                fun plan(pace: Pace, journey: Journey?): TripPlan? {
                    journey ?: return null
                    val (candidate, board) = chosen.getValue(pace)[rides(journey.first).last().to.place] ?: return null
                    return TripPlan(
                        listOf(TripStep.Subway(journey.first),
                            TripStep.Bus(candidate.leg, lastBoard(candidate.leg, false), board)),
                        epoch(journey.deadline), journey.accessSeconds
                    )
                }
                val walk = plan(Pace.WALK, result.walk)
                val run = plan(Pace.RUN, result.run)
                if (walk != null || run != null) trips += Trip(TripKind.SUBWAY_BUS, walk, run)
            }
        }

        // 같은 경로가 두 번 나오지 않게 하고, 늦게 나서도 되는 순으로.
        return trips.distinctBy { it.key }.sortedByDescending { it.walk?.leaveBy ?: it.run?.leaveBy?.minus(1) ?: Long.MIN_VALUE }
    }

    private fun near(point: Point): Sequence<Pair<Station, Point>> = sequence {
        val row = floor(point.latitude / CELL_LAT).toLong()
        val column = floor(point.longitude / CELL_LON).toLong()
        for (dr in -1L..1L) for (dc in -1L..1L) stationGrid[(row + dr) * 1_000_000L + column + dc]?.let { yieldAll(it) }
    }

    private fun cell(point: Point): Long =
        floor(point.latitude / CELL_LAT).toLong() * 1_000_000L + floor(point.longitude / CELL_LON).toLong()

    private fun within(from: Point, to: Point, limit: Double): Double? {
        if (abs(from.latitude - to.latitude) * 111_000 > limit) return null
        if (abs(from.longitude - to.longitude) * 88_000 > limit) return null
        return from.metersTo(to).takeIf { it <= limit }
    }

    companion object {
        /** 실시간 도착은 이보다 오래되면 쓰지 않는다(그사이 버스가 지나갔을 수 있다). */
        const val FRESH = 3 * 60_000L
        private const val HOUR = 3_600_000L
        // 역 출구에서 버스 정류장(또는 정류장에서 역)까지 걸어서 갈아탈 수 있는 거리.
        private const val TRANSFER_WALK = 300.0
        // 약 330m × 310m 칸. 300m 안의 역은 주변 9칸 안에 있다.
        private const val CELL_LAT = 0.003
        private const val CELL_LON = 0.0035
    }
}

/** 첫 버스의 실시간 상황: 탈 수 있는 다음 버스, 곧 오는 버스를 놓치는지, 운행하지 않는지. */
internal data class BusLive(val next: Long?, val missedNext: Boolean, val notRunning: Boolean, val term: Int?)

internal fun busLive(arrival: BusArrival?, now: Long, accessSeconds: Int): BusLive? {
    if (arrival == null || now - arrival.fetchedAt > TripPlanner.FRESH) return null
    val times = listOfNotNull(arrival.first, arrival.second).sorted()
    val next = times.firstOrNull { it - now >= accessSeconds * 1_000L }
    val notRunning = arrival.ended && times.isEmpty()
    return BusLive(next, next == null && times.isNotEmpty(), notRunning, arrival.term)
}

/**
 * 경로를 지도용 선·핀으로 바꾼다. 지하철은 역 좌표, 버스는 정류장 좌표를 차례로 이어 실제 노선 모양에 가깝게 그린다.
 * [busColor]는 버스 구간 색(노선 유형을 알면). 그릴 탑승 구간이 없으면 null.
 */
fun RailPlanner.sketch(
    plan: TripPlan, start: Point?, home: Point?, homeLabel: String, summary: String,
    busColor: (BusLeg) -> Int? = { null }
): RouteSketch? {
    val legs = mutableListOf<RouteLeg>()
    val pins = mutableListOf<RoutePin>()
    var cursor: Point? = start
    var alight: Pair<String, Point>? = null
    var lastLine = ""
    var lastColor: Int? = null
    var first = true
    if (start != null) pins += RoutePin(PinKind.START, "현재 위치", "", start)

    fun board(name: String, line: String, point: Point?, color: Int?, mode: String) {
        if (point != null) {
            val from = cursor
            if (from != null && from.metersTo(point) >= 30) legs += RouteLeg(true, "", listOf(from, point))
            pins += if (first) RoutePin(PinKind.BOARD, "$name 승차", line, point, color)
            else RoutePin(PinKind.TRANSFER, "$name $line $mode", line, point, color)
        }
        first = false
    }

    for (step in plan.steps) {
        when (step) {
            is TripStep.Subway -> for (ride in rides(step.ride)) {
                board(ride.from.name, ride.from.line, pointOf(ride.from), null, if (lastLine.endsWith("호선")) "환승" else "갈아타기")
                val track = ride.stops.ifEmpty { listOf(RailStop(ride.from, null, null), RailStop(ride.to, null, null)) }
                    .mapNotNull { pointOf(it.station) }
                if (track.size >= 2) legs += RouteLeg(false, ride.from.line, track)
                pointOf(ride.to)?.let {
                    cursor = it
                    alight = ride.to.name to it
                }
                lastLine = ride.from.line
                lastColor = null
            }
            is TripStep.Bus -> {
                val leg = step.leg
                val color = busColor(leg)
                board(leg.boardStop.name, leg.route.name, leg.boardStop.point, color, "갈아타기")
                legs += RouteLeg(false, leg.route.name, leg.route.stops.subList(leg.board, leg.alight + 1).map(BusStop::point), color)
                cursor = leg.alightStop.point
                alight = leg.alightStop.name to leg.alightStop.point
                lastLine = leg.route.name
                lastColor = color
            }
        }
    }
    if (legs.none { !it.walk }) return null
    val (name, point) = alight ?: return RouteSketch(summary, legs, pins)
    if (home != null && home.metersTo(point) > 30) {
        legs += RouteLeg(true, "", listOf(point, home))
        pins += RoutePin(PinKind.TRANSFER, "$name 하차", lastLine, point, lastColor)
        pins += RoutePin(PinKind.ARRIVE, homeLabel, "", home)
    } else {
        pins += RoutePin(PinKind.ARRIVE, "$name 하차", lastLine, point, lastColor)
    }
    return RouteSketch(summary, legs, pins)
}

/** 걷기 마감까지 이보다 적게 남으면 '안전' 대신 '위험'(여유 없음)으로 보여준다. */
internal const val SAFE_MARGIN = 2 * 60_000L

/**
 * 경로 신호: 걷기 마감까지 여유가 있으면 안전, 여유가 없거나 뛰어야 탈 수 있으면 위험, 뛰어도 늦으면 불가능.
 * [walk]·[run]은 걷기·뛰기 기준 출발 마감(epoch ms). 막차 시각을 모르면 null.
 */
internal fun signalFor(walk: Long?, run: Long?, now: Long): Signal? = when {
    walk != null && now <= walk - SAFE_MARGIN -> Signal.SAFE
    walk != null && now <= walk -> Signal.WARNING
    run != null && now <= run -> Signal.WARNING
    walk == null && run == null -> null
    else -> Signal.MISSED
}
