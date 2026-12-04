package com.example.nocode

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream

class DataSyncTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val v1 = timetable("23:50:00")
    private val v2 = timetable("23:40:00")

    @Test
    fun firstSyncDownloadsVerifiesAndInstalls() {
        val storage = RailStorage(temp.newFolder("device"))
        val url = server(temp.newFolder("server"), "v1", mapOf(RailFile.TIMETABLE to v1))
        var received = 0L
        val result = DataSync.sync(url, storage, emptyMap()) { done, _ -> received = done }

        assertNotNull(result.installed?.planner)
        assertArrayEquals(v1, storage.file(RailFile.TIMETABLE).readBytes())
        assertEquals(sha(v1), result.accepted[RailFile.TIMETABLE])
        assertEquals(result.manifest.entries.single().bytes, received)

        // 같은 서버 데이터로 다시 확인하면 받지 않는다.
        assertNull(DataSync.sync(url, storage, result.accepted).installed)
    }

    @Test
    fun onlyChangedFilesAreDownloaded() {
        val storage = RailStorage(temp.newFolder("device"))
        val first = DataSync.sync(server(temp.newFolder("s1"), "v1", mapOf(RailFile.TIMETABLE to v1)), storage, emptyMap())
        val second = DataSync.sync(server(temp.newFolder("s2"), "v2", mapOf(RailFile.TIMETABLE to v2)), storage, first.accepted)

        assertNotNull(second.installed?.planner)
        assertArrayEquals(v2, storage.file(RailFile.TIMETABLE).readBytes())
        assertEquals(sha(v2), second.accepted[RailFile.TIMETABLE])
    }

    @Test
    fun sameFileImportedByHandIsNotDownloadedAgain() {
        val storage = RailStorage(temp.newFolder("device"))
        storage.newTemp().also { it.writeBytes(v1) }.let { storage.install(mapOf(RailFile.TIMETABLE to it)) }
        val result = DataSync.sync(server(temp.newFolder("server"), "v1", mapOf(RailFile.TIMETABLE to v1)), storage, emptyMap())

        assertNull(result.installed)
        assertEquals(sha(v1), result.accepted[RailFile.TIMETABLE])
    }

    @Test
    fun brokenDownloadKeepsTheFileOnTheDevice() {
        val device = temp.newFolder("device")
        val storage = RailStorage(device)
        val first = DataSync.sync(server(temp.newFolder("s1"), "v1", mapOf(RailFile.TIMETABLE to v1)), storage, emptyMap())
        val broken = server(temp.newFolder("s2"), "v2", mapOf(RailFile.TIMETABLE to v2), tamper = true)
        try {
            DataSync.sync(broken, storage, first.accepted)
            fail("손상된 파일을 받아들였습니다.")
        } catch (_: IOException) {
        }
        assertArrayEquals(v1, storage.file(RailFile.TIMETABLE).readBytes())
        assertEquals(listOf(RailFile.TIMETABLE.filename), File(device, "rail").list()!!.toList())
    }

    @Test
    fun manifestSkipsUnknownTypesAndRejectsPathsOutsideTheDataFolder() {
        fun manifest(path: String) = """
            {"version": "v1", "files": [
              {"type": "NEW_KIND", "path": "a/new.gz", "sha256": "${"0".repeat(64)}", "bytes": 1, "rawBytes": 1},
              {"type": "TIMETABLE", "path": "$path", "sha256": "${"A".repeat(64)}", "bytes": 1, "rawBytes": 1}
            ]}
        """.trimIndent()
        val parsed = DataSync.parse(manifest("abc/timetable.csv.gz"))
        assertEquals(listOf(RailFile.TIMETABLE), parsed.entries.map { it.type })
        assertEquals("a".repeat(64), parsed.entries.single().sha256)
        for (bad in listOf("../secret", "/abs/file.gz", "https://evil.example/x.gz")) {
            assertTrue(runCatching { DataSync.parse(manifest(bad)) }.isFailure)
        }
    }

    /** firebase/scripts/build-data.mjs와 같은 모양으로 서버 폴더를 만들고 기준 주소를 돌려준다. */
    private fun server(dir: File, version: String, files: Map<RailFile, ByteArray>, tamper: Boolean = false): String {
        val entries = JSONArray()
        for ((type, raw) in files) {
            val hash = sha(raw)
            val path = "${hash.take(16)}/${type.filename}.gz"
            val packed = gzip(raw)
            File(dir, path).apply {
                parentFile!!.mkdirs()
                writeBytes(if (tamper) gzip(raw.copyOf().also { it[it.size - 2] = '9'.code.toByte() }) else packed)
            }
            entries.put(JSONObject().put("type", type.name).put("path", path).put("sha256", hash)
                .put("bytes", packed.size).put("rawBytes", raw.size))
        }
        File(dir, "manifest.json").writeText(JSONObject().put("version", version).put("files", entries).toString())
        return dir.toURI().toString()
    }

    private fun timetable(departure: String) = """
        고유번호,호선,역사코드,역사명,주중주말,방향,급행여부,열차코드,열차도착시간,열차출발시간,출발역,도착역
        1,02호선,001,출발,DAY,IN,0,2312,,$departure,출발,도착
        2,02호선,002,도착,DAY,IN,0,2312,24:00:00,,출발,도착
    """.trimIndent().toByteArray()

    private fun gzip(bytes: ByteArray): ByteArray =
        ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()

    private fun sha(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
