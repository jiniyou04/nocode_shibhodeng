package com.example.nocode

import java.io.Serializable

/** 지도에 그릴 한 구간. [walk]면 도보(현재 위치 → 승차역, 환승 통로), 아니면 [line] 노선 탑승 구간. [color]가 없으면 노선 이름으로 색을 정한다. */
data class RouteLeg(val walk: Boolean, val line: String, val points: List<Point>, val color: Int? = null) : Serializable

enum class PinKind { START, BOARD, TRANSFER, ARRIVE }

data class RoutePin(
    val kind: PinKind, val title: String, val line: String, val point: Point, val color: Int? = null
) : Serializable

data class RouteSketch(val summary: String, val legs: List<RouteLeg>, val pins: List<RoutePin>) : Serializable {
    val allPoints: List<Point> get() = legs.flatMap { it.points } + pins.map { it.point }
}

/**
 * 지하철만 타는 막차 경로를 지도용 구간으로 바꾼다. 탑승 구간은 열차가 서는 역 좌표를 차례로 이어 선로 모양에 가깝게 그린다.
 * 좌표가 없는 역은 건너뛰고, 그릴 수 있는 탑승 구간이 하나도 없으면 null. (버스가 섞인 경로도 같은 방식: TripPlanner.kt)
 */
fun RailPlanner.sketch(journey: Journey, start: Point?, summary: String): RouteSketch? =
    sketch(TripPlan(listOf(TripStep.Subway(journey.first)), null, journey.accessSeconds), start, null, "", summary)
