package com.example.nocode

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/**
 * 시간표 CSV(32MB)·버스 노선 XLSX를 한 번 읽은 결과를 이진 파일로 저장해 두고, 다음 실행부터는 이것을 읽는다.
 * 원본 파일의 크기·수정 시각을 함께 적어 두어, 원본이 바뀌면(서버에서 새로 받거나 직접 불러오면) 다시 만든다.
 * 캐시가 깨졌거나 형식이 바뀌었으면 원본을 다시 읽는다.
 */
internal object DataCache {
    private const val VERSION = 1

    fun trains(source: File, cache: File): List<Train> =
        load(source, cache, ::readTrains, ::writeTrains, RailFiles::readTrains)

    fun buses(source: File, cache: File): BusNetwork =
        BusNetwork(load(source, cache, ::readRoutes, ::writeRoutes) { BusFiles.read(it).routes })

    fun saveTrains(source: File, cache: File, trains: List<Train>) = save(cache, stamp(source), trains, ::writeTrains)

    fun saveBuses(source: File, cache: File, network: BusNetwork) = save(cache, stamp(source), network.routes, ::writeRoutes)

    private fun stamp(source: File) = "${source.length()}:${source.lastModified()}"

    private fun <T> load(
        source: File, cache: File, read: (DataInputStream) -> T, write: (DataOutputStream, T) -> Unit, parse: (File) -> T
    ): T {
        val stamp = stamp(source)
        if (cache.isFile) {
            val cached = runCatching {
                DataInputStream(BufferedInputStream(cache.inputStream(), 1 shl 16)).use { input ->
                    if (input.readInt() == VERSION && input.readUTF() == stamp) read(input) else null
                }
            }.getOrNull()
            if (cached != null) return cached
        }
        return parse(source).also { save(cache, stamp, it, write) }
    }

    /** 임시 파일에 다 쓴 뒤 바꿔 넣어, 쓰다가 앱이 꺼져도 반쯤 쓴 캐시를 읽지 않게 한다. 저장에 실패해도 앱은 계속 동작한다. */
    private fun <T> save(cache: File, stamp: String, value: T, write: (DataOutputStream, T) -> Unit) {
        runCatching {
            cache.parentFile?.mkdirs()
            val temp = File(cache.path + ".tmp")
            DataOutputStream(BufferedOutputStream(temp.outputStream(), 1 shl 16)).use { output ->
                output.writeInt(VERSION)
                output.writeUTF(stamp)
                write(output, value)
            }
            if (!temp.renameTo(cache)) {
                cache.delete()
                check(temp.renameTo(cache))
            }
        }
    }

    private fun writeTrains(output: DataOutputStream, trains: List<Train>) {
        val stations = HashMap<Station, Int>()
        val names = HashMap<String, Int>()
        for (train in trains) {
            names.getOrPut(train.destination) { names.size }
            for (stop in train.stops) stations.getOrPut(stop.station) { stations.size }
        }
        output.writeInt(stations.size)
        for (station in stations.entries.sortedBy { it.value }.map { it.key }) {
            output.writeUTF(station.code)
            output.writeUTF(station.name)
            output.writeUTF(station.line)
        }
        output.writeInt(names.size)
        for (name in names.entries.sortedBy { it.value }.map { it.key }) output.writeUTF(name)
        output.writeInt(trains.size)
        for (train in trains) {
            output.writeByte(train.day.ordinal)
            output.writeInt(names.getValue(train.destination))
            output.writeBoolean(train.express)
            output.writeInt(train.stops.size)
            for (stop in train.stops) {
                output.writeInt(stations.getValue(stop.station))
                output.writeInt(stop.arrival ?: -1)
                output.writeInt(stop.departure ?: -1)
            }
        }
    }

    private fun readTrains(input: DataInputStream): List<Train> {
        val stations = Array(input.readInt()) { Station(input.readUTF(), input.readUTF(), input.readUTF()) }
        val names = Array(input.readInt()) { input.readUTF() }
        val days = ServiceDay.entries
        return List(input.readInt()) {
            val day = days[input.readByte().toInt()]
            val destination = names[input.readInt()]
            val express = input.readBoolean()
            val stops = List(input.readInt()) {
                val station = stations[input.readInt()]
                val arrival = input.readInt().takeIf { it >= 0 }
                val departure = input.readInt().takeIf { it >= 0 }
                RailStop(station, arrival, departure)
            }
            Train(day, destination, express, stops)
        }
    }

    private fun writeRoutes(output: DataOutputStream, routes: List<BusRoute>) {
        val stops = HashMap<BusStop, Int>()
        for (route in routes) for (stop in route.stops) stops.getOrPut(stop) { stops.size }
        output.writeInt(stops.size)
        for (stop in stops.entries.sortedBy { it.value }.map { it.key }) {
            output.writeUTF(stop.nodeId)
            output.writeUTF(stop.arsId)
            output.writeUTF(stop.name)
            output.writeDouble(stop.point.latitude)
            output.writeDouble(stop.point.longitude)
        }
        output.writeInt(routes.size)
        for (route in routes) {
            output.writeUTF(route.id)
            output.writeUTF(route.name)
            output.writeInt(route.stops.size)
            for (index in route.stops.indices) {
                output.writeInt(stops.getValue(route.stops[index]))
                output.writeInt(route.orders[index])
            }
        }
    }

    private fun readRoutes(input: DataInputStream): List<BusRoute> {
        val stops = Array(input.readInt()) {
            BusStop(input.readUTF(), input.readUTF(), input.readUTF(), Point(input.readDouble(), input.readDouble()))
        }
        return List(input.readInt()) {
            val id = input.readUTF()
            val name = input.readUTF()
            val count = input.readInt()
            val routeStops = ArrayList<BusStop>(count)
            val orders = ArrayList<Int>(count)
            repeat(count) {
                routeStops += stops[input.readInt()]
                orders += input.readInt()
            }
            BusRoute(id, name, routeStops, orders)
        }
    }
}
