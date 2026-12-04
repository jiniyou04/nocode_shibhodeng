package com.example.nocode

import android.content.ContentResolver
import android.net.Uri
import java.io.File

class RailStorage(private val directory: File) {
    private val dataDirectory = File(directory, "rail")
    // 한 번 읽은 시간표·버스 노선을 빠르게 다시 읽기 위한 이진 캐시(DataCache). 원본과 다른 폴더에 둔다.
    private val cacheDirectory = File(directory, "rail-cache")
    private val trainsCache get() = File(cacheDirectory, "timetable.bin")
    private val busCache get() = File(cacheDirectory, "bus_routes.bin")

    /** 새로 들인 파일로 읽은 결과. 철도 파일을 들이지 않았으면 [planner], 버스 파일을 들이지 않았으면 [buses]가 null. */
    class Installed(val planner: RailPlanner?, val buses: BusNetwork?)

    fun file(type: RailFile) = File(dataDirectory, type.filename)

    fun exists(type: RailFile) = file(type).isFile

    /** 화면 회전·다크모드 전환으로 화면이 다시 만들어져도, 파일이 그대로면 이미 읽은 결과를 쓴다. */
    fun load(): RailPlanner? {
        if (!exists(RailFile.TIMETABLE)) return null
        val stamp = stamp(RAIL_TYPES)
        synchronized(Loaded) { if (Loaded.railStamp == stamp) Loaded.rail?.let { return it } }
        return loadPlanner(::file) { DataCache.trains(it, trainsCache) }.also { remember(rail = it) }
    }

    fun loadBus(): BusNetwork? {
        if (!exists(RailFile.BUS)) return null
        val stamp = stamp(listOf(RailFile.BUS))
        synchronized(Loaded) { if (Loaded.busStamp == stamp) Loaded.bus?.let { return it } }
        return DataCache.buses(file(RailFile.BUS), busCache).also { remember(bus = it) }
    }

    /** 파일이 바뀌었는지 가리는 값(경로·크기·수정 시각). */
    private fun stamp(types: List<RailFile>): List<Any> =
        types.flatMap { type -> file(type).let { listOf(it.path, it.length(), it.lastModified()) } }

    private fun remember(rail: RailPlanner? = null, bus: BusNetwork? = null) = synchronized(Loaded) {
        if (rail != null) {
            Loaded.rail = rail
            Loaded.railStamp = stamp(RAIL_TYPES)
        }
        if (bus != null) {
            Loaded.bus = bus
            Loaded.busStamp = stamp(listOf(RailFile.BUS))
        }
    }

    /** 앱 프로세스가 살아 있는 동안 읽어 둔 결과. */
    private object Loaded {
        var railStamp: List<Any>? = null
        var rail: RailPlanner? = null
        var busStamp: List<Any>? = null
        var bus: BusNetwork? = null
    }

    fun importBus(resolver: ContentResolver, uri: Uri): BusNetwork =
        importFrom(resolver, uri, RailFile.BUS).buses ?: error("버스 노선 파일을 읽을 수 없습니다.")

    fun importFile(resolver: ContentResolver, uri: Uri, type: RailFile): RailPlanner? {
        require(type != RailFile.BUS) { "버스 노선 파일은 importBus로 불러옵니다." }
        return importFrom(resolver, uri, type).planner
    }

    private fun importFrom(resolver: ContentResolver, uri: Uri, type: RailFile): Installed {
        val incoming = receive(resolver, uri)
        try {
            return install(mapOf(type to incoming))
        } finally {
            incoming.delete()
        }
    }

    /** 데이터 폴더 안의 임시 파일. 같은 폴더에 있어야 제자리로 옮길 때 한 번에 바뀐다. */
    fun newTemp(): File {
        check(dataDirectory.isDirectory || dataDirectory.mkdirs()) { "데이터 저장 폴더를 만들 수 없습니다." }
        return File.createTempFile("rail-", ".tmp", dataDirectory)
    }

    /**
     * 새 파일들을 먼저 읽어 형식이 맞는지 확인한 뒤 한꺼번에 제자리로 옮긴다. 읽다가 실패하면 기존 파일은 그대로 둔다.
     * 시간표가 있으면(새로 들였거나 이미 있으면) 새 파일로 만든 경로 계산기를 돌려준다.
     */
    fun install(incoming: Map<RailFile, File>): Installed {
        val railTypes = incoming.keys - RailFile.BUS
        val planner = when {
            railTypes.isEmpty() -> null
            RailFile.TIMETABLE in incoming || exists(RailFile.TIMETABLE) -> loadPlanner({ incoming[it] ?: file(it) }) { source ->
                // 새 시간표는 원본을 읽어 형식을 확인하고, 그대로인 시간표는 캐시로 빠르게 읽는다.
                if (RailFile.TIMETABLE in incoming) RailFiles.readTrains(source) else DataCache.trains(source, trainsCache)
            }
            else -> {
                for (type in railTypes) {
                    val source = incoming.getValue(type)
                    when (type) {
                        RailFile.STATIONS -> RailFiles.readStations(source)
                        RailFile.TRANSFERS -> RailFiles.readTransfers(source)
                        RailFile.DEPTHS -> RailFiles.readDepths(source)
                        RailFile.TIMETABLE, RailFile.BUS -> Unit
                    }
                }
                null
            }
        }
        val buses = incoming[RailFile.BUS]?.let(BusFiles::read)
        for ((type, source) in incoming) {
            val target = file(type)
            // 안드로이드에서는 renameTo가 기존 파일을 한 번에 바꾼다. 안 되는 환경(Windows 단위 테스트)에서는 지우고 옮긴다.
            check(source.renameTo(target) || (target.delete() && source.renameTo(target))) { "파일을 저장할 수 없습니다." }
        }
        // 새 파일로 읽은 결과를 기억해 두어, 다음에 화면이 다시 만들어질 때 다시 읽지 않게 한다.
        remember(rail = planner, bus = buses)
        // 다음 실행 때 원본 대신 빠르게 읽도록 캐시도 바로 만든다.
        if (planner != null && RailFile.TIMETABLE in incoming) DataCache.saveTrains(file(RailFile.TIMETABLE), trainsCache, planner.trains)
        if (buses != null) DataCache.saveBuses(file(RailFile.BUS), busCache, buses)
        return Installed(planner, buses)
    }

    /** 선택한 파일을 데이터 폴더의 임시 파일로 복사한다. 읽기에 성공한 뒤에만 정식 이름으로 바꾼다. */
    private fun receive(resolver: ContentResolver, uri: Uri): File {
        val incoming = newTemp()
        try {
            val input = resolver.openInputStream(uri) ?: error("파일을 열 수 없습니다.")
            input.use { source ->
                incoming.outputStream().use { output ->
                    val buffer = ByteArray(32 * 1024)
                    var bytes = 0L
                    while (true) {
                        val count = source.read(buffer)
                        if (count == -1) break
                        bytes += count
                        require(bytes <= 64 * 1024 * 1024) { "64MB 이하의 파일을 선택해 주세요." }
                        output.write(buffer, 0, count)
                    }
                }
            }
            return incoming
        } catch (error: Throwable) {
            incoming.delete()
            throw error
        }
    }

    private companion object {
        val RAIL_TYPES = listOf(RailFile.TIMETABLE, RailFile.STATIONS, RailFile.TRANSFERS, RailFile.DEPTHS)
    }

    private fun loadPlanner(
        file: (RailFile) -> File, trains: (File) -> List<Train> = RailFiles::readTrains
    ): RailPlanner = RailPlanner(
        trains(file(RailFile.TIMETABLE)),
        file(RailFile.STATIONS).takeIf(File::isFile)?.let(RailFiles::readStations) ?: StationCoordinates(),
        file(RailFile.TRANSFERS).takeIf(File::isFile)?.let(RailFiles::readTransfers).orEmpty(),
        file(RailFile.DEPTHS).takeIf(File::isFile)?.let(RailFiles::readDepths).orEmpty()
    )
}
