package com.example.nocode

import org.json.JSONObject
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/**
 * Firebase Hosting에 올려 둔 공공데이터 파일(지하철 시간표·역 좌표·버스 노선 등)을 내려받는다.
 * 서버의 manifest.json에 파일마다 원본의 SHA-256이 있어서, 기기에 같은 파일이 있으면 받지 않는다.
 * 서버 쪽 파일은 firebase/scripts/build-data.mjs로 만든다.
 */
object DataSync {
    /** [path]는 manifest.json 기준 상대 경로(gzip 압축), [bytes]는 압축된 크기, [rawBytes]·[sha256]은 원본 기준. */
    data class Entry(val type: RailFile, val path: String, val sha256: String, val bytes: Long, val rawBytes: Long)
    data class Manifest(val version: String, val entries: List<Entry>)

    /**
     * [accepted]는 동기화 뒤 기록할 파일 종류별 해시, [installed]는 새로 받은 파일로 읽은 결과(받은 파일이 없으면 null).
     */
    class Result(val manifest: Manifest, val accepted: Map<RailFile, String>, val installed: RailStorage.Installed?)

    private const val MAX_RAW_BYTES = 128L * 1024 * 1024

    fun parse(json: String): Manifest {
        val root = JSONObject(json)
        val files = root.getJSONArray("files")
        val entries = (0 until files.length()).mapNotNull { index ->
            val item = files.getJSONObject(index)
            // 앱이 모르는 종류는 건너뛴다(서버에 새 파일을 먼저 올려도 예전 앱이 동작하게).
            val type = RailFile.entries.firstOrNull { it.name == item.optString("type") } ?: return@mapNotNull null
            val sha256 = item.getString("sha256").lowercase()
            require(sha256.length == 64 && sha256.all { it in '0'..'9' || it in 'a'..'f' }) { "잘못된 해시입니다." }
            val path = item.getString("path")
            require(path.isNotBlank() && !path.startsWith("/") && ".." !in path && "://" !in path) { "잘못된 경로입니다." }
            val rawBytes = item.getLong("rawBytes")
            require(rawBytes in 1..MAX_RAW_BYTES) { "데이터 파일이 너무 큽니다." }
            Entry(type, path, sha256, item.getLong("bytes"), rawBytes)
        }
        return Manifest(root.getString("version"), entries.distinctBy { it.type })
    }

    fun fetchManifest(baseUrl: String): Manifest = parse(get(baseUrl + "manifest.json") { it.readBytes().toString(Charsets.UTF_8) })

    /**
     * 받아야 할 파일과, 받지 않아도 된다고 새로 확인한 해시.
     * [accepted]는 "기기 파일이 서버의 이 해시 파일과 같다(또는 사용자가 직접 불러온 파일을 쓰기로 했다)"는 기록이다.
     * 기록이 없으면 기기 파일의 해시를 직접 재서 비교한다(직접 불러온 파일과 서버 파일이 같으면 다시 받지 않게).
     */
    fun pending(
        manifest: Manifest, accepted: Map<RailFile, String>, local: (RailFile) -> File
    ): Pair<List<Entry>, Map<RailFile, String>> {
        val confirmed = mutableMapOf<RailFile, String>()
        val needed = manifest.entries.filter { entry ->
            val file = local(entry.type)
            when {
                !file.isFile -> true
                accepted[entry.type] == entry.sha256 -> false
                accepted[entry.type] == null && file.length() == entry.rawBytes && sha256(file) == entry.sha256 -> {
                    confirmed[entry.type] = entry.sha256
                    false
                }
                else -> true
            }
        }
        return needed to confirmed
    }

    /**
     * 서버와 기기 파일을 맞춘다. 바뀐 파일만 받아, 모두 받고 읽어 본 뒤에 한꺼번에 바꾼다.
     * 받거나 읽다가 실패하면 기기 파일은 그대로다. [progress]에는 (받은 바이트, 받을 전체 바이트)가 온다.
     */
    fun sync(
        baseUrl: String, storage: RailStorage, accepted: Map<RailFile, String>, progress: (Long, Long) -> Unit = { _, _ -> }
    ): Result {
        val manifest = fetchManifest(baseUrl)
        val (needed, confirmed) = pending(manifest, accepted, storage::file)
        val known = accepted + confirmed
        if (needed.isEmpty()) return Result(manifest, known, null)
        val total = needed.sumOf { it.bytes }
        var done = 0L
        val incoming = mutableMapOf<RailFile, File>()
        try {
            for (entry in needed) {
                val file = storage.newTemp()
                incoming[entry.type] = file
                download(baseUrl, entry, file) {
                    done += it
                    progress(done, total)
                }
            }
            val installed = storage.install(incoming)
            return Result(manifest, known + needed.associate { it.type to it.sha256 }, installed)
        } finally {
            // 제자리로 옮긴 파일은 이미 없고, 실패했을 때 남은 임시 파일만 지워진다.
            incoming.values.forEach(File::delete)
        }
    }

    /** [entry]를 받아 압축을 풀어 [target]에 쓴다. 크기나 원본 해시가 다르면 실패. [progress]에는 새로 받은 압축 바이트 수가 온다. */
    fun download(baseUrl: String, entry: Entry, target: File, progress: (Long) -> Unit = {}) {
        val digest = MessageDigest.getInstance("SHA-256")
        var written = 0L
        get(baseUrl + entry.path) { body ->
            val counted = object : FilterInputStream(body) {
                override fun read(): Int = super.read().also { if (it >= 0) progress(1) }
                override fun read(b: ByteArray, off: Int, len: Int): Int =
                    super.read(b, off, len).also { if (it > 0) progress(it.toLong()) }
            }
            GZIPInputStream(counted, BUFFER).use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(BUFFER)
                    while (true) {
                        // 화면이 닫히면(executor.shutdownNow) 받기를 멈춘다.
                        if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                        val count = input.read(buffer)
                        if (count == -1) break
                        written += count
                        if (written > entry.rawBytes) throw IOException("${entry.type.label} 크기가 맞지 않습니다.")
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                }
            }
        }
        if (written != entry.rawBytes || digest.hex() != entry.sha256) {
            throw IOException("내려받은 ${entry.type.label} 파일이 손상되었습니다.")
        }
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(BUFFER)
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.hex()
    }

    private fun <T> get(url: String, read: (InputStream) -> T): T {
        val connection = URL(url).openConnection()
        connection.connectTimeout = 10_000
        connection.readTimeout = 30_000
        connection.useCaches = false
        // gzip 파일을 그대로 받는다. (서버가 한 번 더 압축하거나 HttpURLConnection이 몰래 풀지 않게)
        connection.setRequestProperty("Accept-Encoding", "identity")
        try {
            if (connection is HttpURLConnection) {
                val code = connection.responseCode
                if (code !in 200..299) throw IOException("데이터 서버가 응답하지 않습니다. ($code)")
            }
            return connection.getInputStream().use(read)
        } finally {
            (connection as? HttpURLConnection)?.disconnect()
        }
    }

    private fun MessageDigest.hex(): String =
        digest().joinToString("") { ((it.toInt() and 0xff) + 0x100).toString(16).substring(1) }

    private const val BUFFER = 64 * 1024
}
