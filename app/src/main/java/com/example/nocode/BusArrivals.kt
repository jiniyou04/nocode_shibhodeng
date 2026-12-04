package com.example.nocode

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 한 정류장의 실시간 버스도착정보. 시각은 epoch ms, [fetchedAt]은 받은 시각.
 * [first]·[second]는 곧 올 버스 두 대의 도착 예정, [lastSecond]는 이 정류장의 시간표상 막차(운행일 기준 초).
 */
data class BusArrival(
    val fetchedAt: Long,
    val first: Long?, val second: Long?,
    val firstLast: Boolean, val secondLast: Boolean,
    val message: String, val lastSecond: Int?, val term: Int?, val routeType: Int? = null
) {
    val ended get() = message.contains("운행종료")
}

/**
 * 노선 하나의 정류장별 시간표상 막차 시각(운행일 기준 초, 새벽 4시 전은 24시를 더한다).
 * 도착정보 API(getArrInfoByRouteAll) 한 번으로 노선 전체를 받아, 지하철 시간표처럼 쓴다.
 */
data class RouteSchedule(val routeId: String, val lastByOrder: Map<Int, Int>, val term: Int?, val routeType: Int?)

/**
 * 서울특별시 버스도착정보조회 서비스. 서비스키를 APK에 넣지 않으려고 직접 부르지 않고,
 * 키를 서버에만 둔 Vercel 프록시(bus-proxy/api/bus.js)를 https로 부른다.
 */
object BusApi {
    /** 프록시 주소가 있어야 버스 막차·실시간 도착을 받는다. */
    val enabled get() = BuildConfig.BUS_PROXY_URL.isNotBlank()

    /** 정류장 하나의 실시간 도착. [index]는 [route].stops 안의 위치. */
    fun fetch(route: BusRoute, index: Int, now: Long = System.currentTimeMillis()): BusArrival =
        parse(get("getArrInfoByRoute", "stId=" + route.stops[index].nodeId + "&busRouteId=" + route.id +
            "&ord=" + route.orders[index]), now)

    /** 노선 전체 정류장의 막차 시각. 하루에 한 번만 받으면 된다. */
    fun schedule(route: BusRoute): RouteSchedule =
        parseSchedule(get("getArrInfoByRouteAll", "busRouteId=" + route.id), route.id)

    private fun get(operation: String, query: String): String {
        val connection = URL("${BuildConfig.BUS_PROXY_URL}?op=$operation&$query")
            .openConnection() as HttpURLConnection
        connection.connectTimeout = 8_000
        connection.readTimeout = 10_000
        try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            return stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        } finally {
            connection.disconnect()
        }
    }

    private fun items(json: String): List<JSONObject> {
        val root = runCatching { JSONObject(json) }.getOrElse { error("버스 정보 서버의 응답을 읽을 수 없어요.") }
        if (root.has("error")) {
            error(root.optString("message").ifBlank { root.optString("error") })
        }
        val header = root.optJSONObject("msgHeader")
        val code = header?.optString("headerCd").orEmpty()
        val list = root.optJSONObject("msgBody")?.optJSONArray("itemList")
        val items = (0 until (list?.length() ?: 0)).mapNotNull { list?.optJSONObject(it) }
        if (items.isEmpty() || (code.isNotEmpty() && code != "0")) {
            error(header?.optString("headerMsg")?.takeIf { it.isNotBlank() && code != "0" }
                ?: "도착 정보가 없어요.")
        }
        return items
    }

    fun parse(json: String, now: Long): BusArrival {
        val item = items(json).first()
        fun arrival(index: Int): Long? {
            val message = item.optString("arrmsg$index")
            val seconds = item.optString("traTime$index").trim().toIntOrNull() ?: return null
            if (waiting.any(message::contains)) return null
            if (seconds <= 0 && !message.contains("곧 도착")) return null
            return now + seconds.coerceAtLeast(0) * 1_000L
        }
        return BusArrival(
            now,
            arrival(1), arrival(2),
            item.optString("isLast1") == "1", item.optString("isLast2") == "1",
            item.optString("arrmsg1"), serviceSecond(item.optString("lastTm")),
            item.optString("term").trim().toIntOrNull(), item.optString("routeType").trim().toIntOrNull()
        )
    }

    fun parseSchedule(json: String, routeId: String): RouteSchedule {
        val items = items(json)
        val last = HashMap<Int, Int>()
        for (item in items) {
            val order = item.optString("staOrd").trim().toIntOrNull() ?: continue
            serviceSecond(item.optString("lastTm"))?.let { last[order] = it }
        }
        val first = items.first()
        return RouteSchedule(routeId, last, first.optString("term").trim().toIntOrNull(),
            first.optString("routeType").trim().toIntOrNull())
    }

    /**
     * "yyyyMMddHHmmss" → 운행일 기준 초. 지하철 시간표와 같게 새벽 4시 전은 전날 운행의 24시 이후로 본다.
     * 날짜는 쓰지 않는다(고른 시각으로 다른 날을 계산할 때도 같은 시간표를 쓰기 위해).
     */
    fun serviceSecond(value: String): Int? {
        val text = value.trim()
        if (text.length != 14 || !text.all(Char::isDigit)) return null
        val hours = text.substring(8, 10).toInt()
        val minutes = text.substring(10, 12).toInt()
        val seconds = text.substring(12, 14).toInt()
        if (hours > 23 || minutes > 59 || seconds > 59) return null
        return (if (hours < 4) hours + 24 else hours) * 3_600 + minutes * 60 + seconds
    }

    private val waiting = listOf("운행종료", "출발대기", "회차대기")
}
