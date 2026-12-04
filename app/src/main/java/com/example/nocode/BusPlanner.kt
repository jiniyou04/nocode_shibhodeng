package com.example.nocode

import java.io.Serializable
import kotlin.math.abs
import kotlin.math.floor

data class BusStop(val nodeId: String, val arsId: String, val name: String, val point: Point) : Serializable

/** [orders]는 [stops]와 같은 순서의 공식 정류소 순번(도착정보 API의 ord). */
data class BusRoute(val id: String, val name: String, val stops: List<BusStop>, val orders: List<Int>) {
    /**
     * 첫 정류장부터 각 정류장까지의 예상 소요(초) = 정류장 사이 직선거리 ÷ 평균 속도 + 정류장마다 정차 시간.
     * 정류장 수로만 재면 정류장이 띄엄띄엄한 공항버스(고속도로 경유)가 가깝게 보이므로 거리를 쓴다.
     */
    private val clocks: IntArray by lazy {
        val result = IntArray(stops.size)
        var meters = 0.0
        for (index in 1 until stops.size) {
            meters += stops[index - 1].point.metersTo(stops[index].point)
            result[index] = (meters / BUS_METERS_PER_SECOND).toInt() + index * DWELL_SECONDS
        }
        result
    }

    fun clock(index: Int): Int = clocks[index]

    fun rideSeconds(board: Int, alight: Int): Int = clock(alight) - clock(board)
}

// 신호·정차를 포함한 서울 시내버스 평균 속도(약 18km/h)와 정류장마다 서는 시간. 경로 비교용 추정치.
private const val BUS_METERS_PER_SECOND = 5.0
private const val DWELL_SECONDS = 20

/** 버스 한 번 타는 구간. [board]·[alight]는 [route].stops 안의 위치. */
data class BusLeg(val route: BusRoute, val board: Int, val alight: Int) {
    val boardStop get() = route.stops[board]
    val alightStop get() = route.stops[alight]
    val stopCount get() = alight - board
    /** 도착정보 API에서 이 구간 승차·하차 정류장을 가리키는 키(노선 ID:순번). */
    val boardKey get() = route.id + ":" + route.orders[board]
    val alightKey get() = route.id + ":" + route.orders[alight]
}

/** 집까지 가는 버스 경로. [legs]가 둘이면 [transferMeters]만큼 걸어서 갈아탄다. */
data class BusOption(
    val legs: List<BusLeg>, val accessMeters: Double, val egressMeters: Double, val transferMeters: Double = 0.0
) {
    val first get() = legs.first()
    val last get() = legs.last()
    val key get() = legs.joinToString("/") { it.boardKey }
    val stopCount get() = legs.sumOf { it.stopCount }
    val name get() = legs.joinToString(" → ") { it.route.name }

    /** 정류장까지 걷는 시간. 지하철과 같이 직선거리에 25% 우회를 더한다. */
    fun accessSeconds(pace: Pace) = pace.seconds(accessMeters * DETOUR)

    /** 갈아타는 정류장 사이를 걷는 시간. 길 건너기 등으로 1분을 더한다. */
    fun transferSeconds(pace: Pace) = if (legs.size < 2) 0 else 60 + pace.seconds(transferMeters * DETOUR)
}

internal const val DETOUR = 1.25
// 갈아탈 때 기다리는 시간 등을 감안한 벌점. 비슷하면 갈아타지 않는 경로를 앞에 둔다.
private const val TRANSFER_PENALTY = 360
// 이름에 운행 시간대가 박힌 노선. 막차 시간대에는 다니지 않는다.
private val limitedHours = listOf("새벽", "출근", "퇴근")

// 고속도로 위 공항버스 경유지 같은 가상 정류장은 타고 내릴 수 없다.
private val BusStop.virtual get() = "가상" in name

// 8000번대 맞춤버스는 출퇴근 시간에만 다니는 경우가 많아 다른 경로가 있으면 뒤로 미룬다.
private val customRoute = Regex("8\\d{3}")
private fun penalty(route: BusRoute) = if (customRoute.matches(route.name)) 1_200 else 0

class BusNetwork(val routes: List<BusRoute>) {
    // 새벽·출근·퇴근 전용 노선은 막차 시간대에 다니지 않는다. 심야버스(N)는 도착정보 API가
    // 운행 시각(막차)을 주지 않아 막차를 계산할 수 없으므로 아예 쓰지 않는다.
    private val usable = routes.filterNot { route ->
        route.name.startsWith("N") || limitedHours.any { it in route.name }
    }

    /** 갈아타지 않는 경로와 한 번 갈아타는 경로를 함께 찾아 예상 소요가 짧은 순으로 돌려준다. */
    fun plan(origin: Point, destination: Point, limit: Int = 3, maxWalk: Double = 700.0): List<BusOption> {
        if (origin.metersTo(destination) <= maxWalk) return emptyList()
        val direct = scoredDirect(origin, destination, maxWalk)
        // 직행 노선이 있으면 그 노선으로 갈아타는 경로는 의미가 없다.
        val directRoutes = direct.map { it.second.first.route.id }.toSet()
        // 같은 버스로 시작하거나 같은 버스로 끝나는 비슷한 경로만 늘어서지 않게 노선이 겹치지 않는 것을 고른다.
        val firsts = mutableSetOf<String>()
        val seconds = mutableSetOf<String>()
        val transfers = scoredTransfers(origin, destination, maxWalk)
            .filter { (_, option) -> option.legs.none { it.route.id in directRoutes } }
            .sortedBy { it.first }
            .filter { (_, option) ->
                val unique = option.first.route.id !in firsts && option.last.route.id !in seconds
                if (unique) {
                    firsts += option.first.route.id
                    seconds += option.last.route.id
                }
                unique
            }
            .take(limit)
        val ranked = (direct + transfers).sortedBy { it.first }
        // 가장 빠른 경로보다 턱없이 오래 걸리는(크게 돌아가는) 경로는 보여주지 않는다.
        val cutoff = ranked.firstOrNull()?.first?.let { it * 3 / 2 + 900 } ?: return emptyList()
        return ranked.filter { it.first <= cutoff }.map { it.second }.take(limit)
    }

    /** 갈아타지 않는 경로만. 노선마다 가장 좋은 승·하차 정류장 한 쌍. */
    fun direct(origin: Point, destination: Point, limit: Int = 3, maxWalk: Double = 700.0): List<BusOption> {
        if (origin.metersTo(destination) <= maxWalk) return emptyList()
        return scoredDirect(origin, destination, maxWalk).sortedBy { it.first }.map { it.second }.take(limit)
    }

    private fun scoredDirect(origin: Point, destination: Point, maxWalk: Double): List<Pair<Int, BusOption>> {
        val scored = mutableListOf<Pair<Int, BusOption>>()
        for (route in usable) {
            var boardIndex = -1
            var boardMeters = 0.0
            var boardValue = Int.MAX_VALUE
            var best: BusOption? = null
            var bestScore = Int.MAX_VALUE
            for ((index, stop) in route.stops.withIndex()) {
                if (boardIndex >= 0 && index > boardIndex && !stop.virtual) {
                    val egress = within(destination, stop.point, maxWalk)
                    if (egress != null) {
                        val score = boardValue + route.clock(index) + walk(egress) + penalty(route)
                        if (score < bestScore) {
                            bestScore = score
                            best = BusOption(listOf(BusLeg(route, boardIndex, index)), boardMeters, egress)
                        }
                    }
                }
                val access = (if (stop.virtual) null else within(origin, stop.point, maxWalk)) ?: continue
                val value = walk(access) - route.clock(index)
                if (value < boardValue) {
                    boardValue = value
                    boardIndex = index
                    boardMeters = access
                }
            }
            best?.let { scored += bestScore to it }
        }
        return scored
    }

    /** 첫 버스로 닿는 정류장을 모두 구한 뒤, 그 근처(300m, 큰길 건너 정류장 포함)에서 집 근처로 가는 다른 노선으로 갈아타는 경로. */
    private fun scoredTransfers(
        origin: Point, destination: Point, maxWalk: Double, transferWalk: Double = 300.0
    ): List<Pair<Int, BusOption>> {
        // 1) 첫 노선: 정류장마다 가장 빨리 닿는 (비용, 구간, 걸은 거리)
        class Reach(val cost: Int, val leg: BusLeg, val access: Double)
        val reached = HashMap<String, Reach>()
        for (route in usable) {
            var boardIndex = -1
            var boardMeters = 0.0
            var boardValue = Int.MAX_VALUE
            for ((index, stop) in route.stops.withIndex()) {
                if (boardIndex >= 0 && index > boardIndex && !stop.virtual) {
                    val cost = boardValue + route.clock(index)
                    val previous = reached[stop.nodeId]
                    if (previous == null || cost < previous.cost) {
                        reached[stop.nodeId] = Reach(cost, BusLeg(route, boardIndex, index), boardMeters)
                    }
                }
                val access = (if (stop.virtual) null else within(origin, stop.point, maxWalk)) ?: continue
                val value = walk(access) - route.clock(index)
                if (value < boardValue) {
                    boardValue = value
                    boardIndex = index
                    boardMeters = access
                }
            }
        }
        if (reached.isEmpty()) return emptyList()
        val grid = HashMap<Long, MutableList<Pair<BusStop, Reach>>>()
        for (reach in reached.values) {
            val stop = reach.leg.alightStop
            grid.getOrPut(cell(stop.point)) { mutableListOf() }.add(stop to reach)
        }

        // 2) 두 번째 노선: 뒤에서부터 "여기서 타면 집 근처까지 남은 비용"을 구하고, 근처에 첫 노선 하차 정류장이 있으면 잇는다.
        val best = HashMap<Pair<String, String>, Pair<Int, BusOption>>()
        for (route in usable) {
            val stops = route.stops
            var alightIndex = -1
            var alightMeters = 0.0
            var remaining = Int.MAX_VALUE // 현재 위치 다음 정류장부터 집 근처 하차까지 (정류장 수 비용 제외)
            for (index in stops.indices.reversed()) {
                if (alightIndex > index && !stops[index].virtual) {
                    val stop = stops[index]
                    val rest = remaining - route.clock(index)
                    for (neighbor in neighbors(grid, stop.point)) {
                        val (from, reach) = neighbor
                        if (reach.leg.route.id == route.id) continue
                        val meters = if (from.nodeId == stop.nodeId) 0.0 else
                            within(from.point, stop.point, transferWalk) ?: continue
                        val score = reach.cost + TRANSFER_PENALTY + walk(meters) + rest +
                            penalty(reach.leg.route) + penalty(route)
                        val key = reach.leg.route.id to route.id
                        val previous = best[key]
                        if (previous == null || score < previous.first) {
                            best[key] = score to BusOption(
                                listOf(reach.leg, BusLeg(route, index, alightIndex)), reach.access, alightMeters, meters
                            )
                        }
                    }
                }
                val egress = (if (stops[index].virtual) null else within(destination, stops[index].point, maxWalk))
                    ?: continue
                val value = walk(egress) + route.clock(index)
                if (value < remaining) {
                    remaining = value
                    alightIndex = index
                    alightMeters = egress
                }
            }
        }
        return best.values.toList()
    }

    /**
     * 출발지 근처([maxWalk])에서 타서 갈 수 있는 모든 구간. 내리는 정류장마다 그 앞에서 가장 좋은 승차 정류장을 고른다.
     * [action]에는 (구간, 출발지에서 승차 정류장까지 거리)를 넘긴다. 버스 → 지하철 경로를 찾을 때 쓴다.
     */
    internal fun forEachRideFrom(origin: Point, maxWalk: Double, action: (BusLeg, Double) -> Unit) {
        for (route in usable) {
            var boardIndex = -1
            var boardMeters = 0.0
            var boardValue = Int.MAX_VALUE
            for ((index, stop) in route.stops.withIndex()) {
                if (boardIndex >= 0 && index > boardIndex && !stop.virtual) {
                    action(BusLeg(route, boardIndex, index), boardMeters)
                }
                val access = (if (stop.virtual) null else within(origin, stop.point, maxWalk)) ?: continue
                val value = walk(access) - route.clock(index)
                if (value < boardValue) {
                    boardValue = value
                    boardIndex = index
                    boardMeters = access
                }
            }
        }
    }

    /**
     * 목적지 근처([maxWalk])에서 내리는 모든 구간. 타는 정류장마다 그 뒤에서 가장 좋은 하차 정류장을 고른다.
     * [action]에는 (구간, 하차 정류장에서 목적지까지 거리)를 넘긴다. 지하철 → 버스 경로를 찾을 때 쓴다.
     */
    internal fun forEachRideTo(destination: Point, maxWalk: Double, action: (BusLeg, Double) -> Unit) {
        for (route in usable) {
            val stops = route.stops
            var alightIndex = -1
            var alightMeters = 0.0
            var remaining = Int.MAX_VALUE
            for (index in stops.indices.reversed()) {
                if (alightIndex > index && !stops[index].virtual) {
                    action(BusLeg(route, index, alightIndex), alightMeters)
                }
                val egress = (if (stops[index].virtual) null else within(destination, stops[index].point, maxWalk))
                    ?: continue
                val value = walk(egress) + route.clock(index)
                if (value < remaining) {
                    remaining = value
                    alightIndex = index
                    alightMeters = egress
                }
            }
        }
    }

    private fun walk(meters: Double) = Pace.WALK.seconds(meters * DETOUR)

    // 약 330m × 310m 칸. 300m 안의 정류장은 주변 9칸 안에 있다.
    private fun cell(point: Point): Long =
        floor(point.latitude / 0.003).toLong() * 1_000_000L + floor(point.longitude / 0.0035).toLong()

    private fun <T> neighbors(grid: Map<Long, List<T>>, point: Point): Sequence<T> = sequence {
        val row = floor(point.latitude / 0.003).toLong()
        val column = floor(point.longitude / 0.0035).toLong()
        for (dr in -1L..1L) for (dc in -1L..1L) grid[(row + dr) * 1_000_000L + column + dc]?.let { yieldAll(it) }
    }

    private fun within(from: Point, to: Point, limit: Double): Double? {
        // 위도 1도 ≈ 111km, 서울 경도 1도 ≈ 88km. 먼 정류장은 거리 계산 전에 거른다.
        if (abs(from.latitude - to.latitude) * 111_000 > limit) return null
        if (abs(from.longitude - to.longitude) * 88_000 > limit) return null
        return from.metersTo(to).takeIf { it <= limit }
    }
}

