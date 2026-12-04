package com.example.nocode

import java.util.Calendar
import java.util.TimeZone
import kotlin.math.asin
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

enum class Pace(val label: String, private val kph: Int) {
    WALK("보통 걸음", 4), RUN("빠르게 뛰기", 8);

    /** 화면에 기준 속도로 보여 줄 초속(m/s). */
    val metersPerSecond: Double get() = kph / 3.6

    fun seconds(meters: Double): Int = ceil(meters * 3.6 / kph).toInt()
}

enum class ServiceDay(val label: String) {
    DAY("평일"), SAT("토요일"), END("일요일·공휴일")
}

data class RailClock(val midnight: Long, val day: ServiceDay) {
    companion object {
        val seoul: TimeZone = TimeZone.getTimeZone("Asia/Seoul")

        fun at(now: Long): RailClock {
            val date = Calendar.getInstance(seoul).apply {
                timeInMillis = now
                if (get(Calendar.HOUR_OF_DAY) < 4) add(Calendar.DATE, -1)
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            val day = when (date.get(Calendar.DAY_OF_WEEK)) {
                Calendar.SATURDAY -> ServiceDay.SAT
                Calendar.SUNDAY -> ServiceDay.END
                else -> ServiceDay.DAY
            }
            return RailClock(date.timeInMillis, day)
        }
    }
}

data class Point(val latitude: Double, val longitude: Double) : java.io.Serializable {
    fun metersTo(other: Point): Double {
        val lat = Math.toRadians(latitude)
        val otherLat = Math.toRadians(other.latitude)
        val latDelta = sin((otherLat - lat) / 2)
        val lonDelta = sin(Math.toRadians(other.longitude - longitude) / 2)
        val a = latDelta * latDelta + cos(lat) * cos(otherLat) * lonDelta * lonDelta
        return 12_742_000 * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }
}

data class Station(val code: String, val name: String, val line: String) {
    val place = stationName(name)
}

// 같은 환승역인데 노선마다 이름이 다른 경우 하나로 묶는다. (4호선 총신대입구 ↔ 7호선 이수, 약 120m)
private val stationAliases = mapOf("서울역" to "서울", "총신대입구" to "이수")

fun stationName(name: String): String {
    val core = name.substringBefore('(').filterNot(Char::isWhitespace)
    return stationAliases[core] ?: core
}

fun lineName(value: String): String {
    val number = value.trim().removePrefix("수도권").trim().removeSuffix("호선").trim().toIntOrNull()
    return number?.let { "${it}호선" } ?: value.trim()
}

data class RailStop(val station: Station, val arrival: Int?, val departure: Int?) {
    val orderTime: Int get() = arrival ?: departure ?: error("Missing stop time")
}

data class Train(val day: ServiceDay, val destination: String, val express: Boolean, val stops: List<RailStop>)
data class Origin(val station: Station, val meters: Double)
data class TransferKey(val station: String, val from: String, val to: String)
data class StationCoordinates(
    val byNameAndLine: Map<Pair<String, String>, Point> = emptyMap(),
    val byCode: Map<String, Point> = emptyMap()
) {
    fun pointFor(station: Station): Point? =
        byNameAndLine[station.place to station.line] ?: byCode[station.code.trimStart('0')]
}

/** [stops]는 승차역부터 하차역까지 이 열차가 서는 역(지도에 노선을 그릴 때 쓴다). */
data class Ride(
    val from: Station, val to: Station, val departure: Int, val arrival: Int,
    val destination: String, val express: Boolean, val transferSeconds: Int, val next: Ride?,
    val stops: List<RailStop> = emptyList()
)

data class Journey(val deadline: Int, val accessSeconds: Int, val first: Ride)
data class RailResult(val walk: Journey?, val run: Journey?)

class RailPlanner(
    val trains: List<Train>,
    private val points: StationCoordinates = StationCoordinates(),
    private val transfers: Map<TransferKey, Double> = emptyMap(),
    private val depths: Map<Pair<String, String>, Double> = emptyMap()
) {
    val stations = trains.asSequence().flatMap { it.stops.asSequence() }.map { it.station }
        .distinctBy { it.line to it.code }.sortedWith(compareBy({ it.name }, { it.line })).toList()
    private val stationGroups = stations.groupBy(Station::place)
    private val trainsByDay = trains.groupBy(Train::day)
    private var cachedRoutes: Routes? = null

    val hasPoints = stations.any { points.pointFor(it) != null }

    fun nearby(point: Point, limit: Int = 4): List<Origin> {
        return stations.mapNotNull { station ->
            val coordinate = points.pointFor(station) ?: return@mapNotNull null
            Origin(station, point.metersTo(coordinate))
        }.filter { it.meters <= 2_500 }.sortedBy(Origin::meters).take(limit)
    }

    @Synchronized
    fun plan(day: ServiceDay, origins: List<Origin>, destination: String): RailResult {
        val dayTrains = trainsByDay[day].orEmpty()
        val originCandidates = origins.filter { it.station.place != destination }
        if (dayTrains.isEmpty() || originCandidates.isEmpty()) return RailResult(null, null)
        val target = mapOf(destination to Int.MAX_VALUE)
        val routes = cachedRoutes?.takeIf { it.day == day && it.destination == destination }
            ?: Routes(
                day, destination, latest(dayTrains, target, Pace.WALK),
                latest(dayTrains, target, Pace.RUN)
            ).also { cachedRoutes = it }
        return RailResult(
            pickOrigin(routes.walk, originCandidates, Pace.WALK),
            pickOrigin(routes.run, originCandidates, Pace.RUN)
        )
    }

    private var cachedTargets: Triple<ServiceDay, Pair<Map<String, Int>, Map<String, Int>>, Routes>? = null

    /**
     * 지하철에서 내려 버스로 갈아탈 때: 여러 역 중 한 곳에, 역마다 정해진 시각(운행일 기준 초)까지
     * 도착하는 가장 늦은 출발. 속도마다 역에서 정류장까지 걷는 시간이 달라 기한도 따로 받는다.
     */
    @Synchronized
    fun planTo(
        day: ServiceDay, origins: List<Origin>, walkTargets: Map<String, Int>, runTargets: Map<String, Int>
    ): RailResult {
        val dayTrains = trainsByDay[day].orEmpty()
        val originCandidates = origins.filter { it.station.place !in walkTargets }
        if (dayTrains.isEmpty() || originCandidates.isEmpty() || walkTargets.isEmpty()) return RailResult(null, null)
        val key = walkTargets to runTargets
        val routes = cachedTargets?.takeIf { it.first == day && it.second == key }?.third
            ?: Routes(day, "", latest(dayTrains, walkTargets, Pace.WALK), latest(dayTrains, runTargets, Pace.RUN))
                .also { cachedTargets = Triple(day, key, it) }
        return RailResult(
            pickOrigin(routes.walk, originCandidates, Pace.WALK),
            pickOrigin(routes.run, originCandidates, Pace.RUN)
        )
    }

    fun hasDay(day: ServiceDay): Boolean = !trainsByDay[day].isNullOrEmpty()

    fun pointOf(station: Station): Point? = points.pointFor(station)

    private data class Exit(val index: Int, val stop: RailStop, val transfer: Int, val next: Ride?)
    private data class Boarding(val ride: Ride, val transfer: Int)
    private data class Routes(
        val day: ServiceDay, val destination: String, val walk: Map<Station, Ride>, val run: Map<Station, Ride>
    )

    /** [targets]: 내릴 수 있는 역(장소)과 그 역에 늦어도 도착해야 하는 시각(운행일 기준 초). */
    private fun latest(
        trains: List<Train>, targets: Map<String, Int>, pace: Pace
    ): Map<Station, Ride> {
        var best = emptyMap<Station, Ride>()
        // Each round permits at most one additional boarding.
        for (round in 0 until 6) {
            val boardings = transferBoardings(best, pace)
            val next = best.toMutableMap()
            var improved = false
            for (train in trains) {
                var exit: Exit? = null
                val stops = train.stops
                for (index in stops.indices.reversed()) {
                    val stop = stops[index]
                    val departure = stop.departure
                    val alight = exit
                    if (alight != null && departure != null && stop.station.place !in targets &&
                        departure < alight.stop.orderTime && departure > (next[stop.station]?.departure ?: -1)
                    ) {
                        next[stop.station] = Ride(
                            stop.station, alight.stop.station, departure, alight.stop.orderTime,
                            train.destination, train.express, alight.transfer, alight.next,
                            stops.subList(index, alight.index + 1)
                        )
                        improved = true
                    }
                    val arrival = stop.arrival ?: continue
                    val limit = targets[stop.station.place]
                    if (limit != null && arrival <= limit) {
                        exit = Exit(index, stop, 0, null)
                    } else if (exit?.next != null || exit == null) {
                        val connection = boardings[stop.station]
                        if (connection != null && arrival + connection.transfer <= connection.ride.departure) {
                            exit = Exit(index, stop, connection.transfer, connection.ride)
                        }
                    }
                }
            }
            if (!improved) break
            best = next
        }
        return best
    }

    private fun pickOrigin(best: Map<Station, Ride>, origins: List<Origin>, pace: Pace): Journey? {
        return origins.mapNotNull { origin ->
            val ride = best[origin.station] ?: return@mapNotNull null
            val depth = depths[origin.station.place to origin.station.line]
            val access = 90 + pace.seconds(origin.meters * 1.25 + (depth ?: 0.0) * 2)
            Journey(ride.departure - access, access, ride)
        }.maxWithOrNull(compareBy<Journey> { it.deadline }.thenBy { -it.accessSeconds })
    }

    private fun transferBoardings(rides: Map<Station, Ride>, pace: Pace): Map<Station, Boarding> {
        val boardings = mutableMapOf<Station, Boarding>()
        for ((station, ride) in rides) {
            for (from in stationGroups[station.place].orEmpty()) {
                val measured = transfers[TransferKey(station.place, from.line, station.line)]
                val distance = measured ?: if (from.line == station.line) 0.0 else 180.0
                val transfer = 60 + pace.seconds(distance)
                val previous = boardings[from]
                if (previous == null || ride.departure - transfer > previous.ride.departure - previous.transfer) {
                    boardings[from] = Boarding(ride, transfer)
                }
            }
        }
        return boardings
    }
}

