package com.example.nocode

import android.Manifest
import android.app.AlarmManager
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity(), LocationListener {
    private val executor = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private val settings by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private val storage by lazy { RailStorage(filesDir) }
    private val locationManager by lazy { getSystemService(LocationManager::class.java) }
    private val ui by lazy { MakchaUi(this) }
    private lateinit var screenRoot: LinearLayout

    private var planner: RailPlanner? = null
    private var selectedFile = RailFile.TIMETABLE
    private var busy = true
    private var dataError: String? = null
    private var origin: String? = null
    private var location: Point? = null
    private var locationAge = 0L // 마지막으로 받아들인 위치의 elapsedRealtime
    private var locationAccuracy = Float.MAX_VALUE
    private var locationState = ""
    private var locate = false
    private var showingSettings = false
    private var pendingNotificationPermission = false
    private var live = false
    private var pace = Pace.WALK
    private var planVersion = 0
    private var evaluationVersion = 0
    private var planInput: PlanInput? = null
    private var statusCard: LinearLayout? = null
    private var otherCard: LinearLayout? = null
    private var countdownView: TextView? = null
    private var lastDisplay: Display? = null
    private var lastOthers: List<Any?>? = null
    private var liveShown: LiveTarget? = null
    private var autoAttempted = false
    private var liveSuppressed = false

    // 사용자가 고른 기준 시각(고른 순간의 값). null이면 지금 시각으로 계산한다.
    private var fixedTime: Long? = null
    // 앱 시계 - 실제 시계. 기준 시각을 고르면 그 차이를 두고 시계가 계속 흘러간다.
    private var timeOffset = 0L

    // 경로: 지하철·버스·섞어 타기를 한 목록으로 계산한다(TripPlanner).
    private var tripPlanner: TripPlanner? = null
    private var candidates = TripPlanner.Candidates.EMPTY
    private var trips: List<Trip>? = null // null이면 계산 중
    private var selectedTrip: String? = null

    // 버스: 노선 파일(XLSX/CSV)로 후보를 찾고, 버스도착정보 API로 노선별 막차 시간표·실시간 도착을 받는다.
    private val network = Executors.newSingleThreadExecutor()
    private var buses: BusNetwork? = null
    private var busLoading = false
    private var busDataError: String? = null
    // 화면이 다시 만들어져도(회전·다크모드) 다시 받지 않게 앱 프로세스에 둔다(BusSession).
    private var schedules by BusSession::schedules
    private var scheduleDay by BusSession::scheduleDay
    private var realtime by BusSession::realtime
    private var realtimeAt by BusSession::realtimeAt
    private var failedAt = 0L
    // 받지 못한 노선·정류장은 1분 뒤(다음 새로고침)까지 다시 부르지 않는다. (API 호출 한도)
    private var failed: Set<String> = emptySet()
    private var busError: String? = null
    private var fetching = false

    // 공공데이터 파일: 서버(Firebase Hosting)에서 처음 한 번 받고, 이후에는 앱을 켤 때 바뀐 파일만 받는다.
    private val sync = Executors.newSingleThreadExecutor()
    private val syncState by lazy { getSharedPreferences("data_sync", MODE_PRIVATE) }
    private var syncing = false
    private var syncChecked = false
    private var syncProgress: String? = null
    private var syncError: String? = null

    private data class PlanInput(
        val clock: RailClock, val day: ServiceDay, val origins: List<Origin>, val destination: String,
        val origin: Point?, val home: Point?, val buses: BusNetwork?
    ) {
        val context get() = TripPlanner.Context(day, clock, origins, origin, home, destination)
    }

    /** 계산에 쓴 버스 정보. 계산하는 동안 새 정보가 왔으면 다시 계산한다. */
    private class Snapshot(
        val schedules: Map<String, RouteSchedule>, val realtime: Map<String, BusArrival>, val now: Long, val live: Boolean
    )

    /**
     * 큰 카드에 보여줄 경로와 신호. [pace]는 [plan]·[deadline]을 계산한 속도('위험'이면 뛰기 기준).
     * [signal]이 null이면 버스 막차 정보를 아직 모르는 상태. [busNote]는 첫 버스의 실시간 안내(분 단위).
     * [tight]는 걷기 마감까지 여유가 2분도 안 남아 '위험'으로 보여주지만 아직 걸어서 탈 수 있는 상태.
     */
    private data class Display(
        val signal: Signal?, val pace: Pace, val trip: Trip?, val plan: TripPlan?, val deadline: Long?,
        val walk: Long?, val run: Long?, val staleMinutes: Int, val busNote: String?, val tight: Boolean
    )

    /**
     * 잠금화면 알림 내용. [walking]이 바뀌면(걷기 마감 통과) 다시 게시한다.
     * 시각은 앱 시계 기준이고, [offset]은 앱 시계와 실제 시계의 차이(기준 시각을 골랐을 때만 0이 아님).
     */
    private data class LiveTarget(val walk: Long?, val run: Long, val walking: Boolean, val offset: Long)

    private val tick = object : Runnable {
        override fun run() {
            dropOldLocation()
            if (planInput?.clock != null && planInput?.clock != RailClock.at(now())) {
                refreshPlan()
            }
            // 실시간 도착은 지금 기준일 때만 1분마다 새로 받는다. (API 일일 호출 한도 고려)
            if (fixedTime == null && !showingSettings && System.currentTimeMillis() - realtimeAt >= 60_000) {
                fetchBusData(refreshRealtime = true)
            }
            updateStatus()
            handler.postDelayed(this, 1_000)
        }
    }

    private val csvPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        if (selectedFile == RailFile.BUS) loadBuses(uri) else loadData(uri, selectedFile)
    }

    /**
     * 앱 시계. 기준 시각을 고르면 그 시각부터 실제 시간처럼 흘러가, 카운트다운과 신호가 실제와 똑같이 바뀐다.
     * 고르지 않았으면 지금.
     */
    private fun now(): Long = System.currentTimeMillis() + timeOffset

    private val locationPermission = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        watchLocation()
        refreshPlan()
    }

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        pendingNotificationPermission = false
        if (granted) startLive(showMessage = true)
        else showMessage("알림 권한을 허용하면 잠금화면에서 확인할 수 있습니다.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        selectedFile = savedInstanceState?.getString("file")?.let(RailFile::valueOf) ?: RailFile.TIMETABLE
        origin = savedInstanceState?.getString("origin")
        showingSettings = savedInstanceState?.getBoolean("settings") ?: false
        pendingNotificationPermission = savedInstanceState?.getBoolean("requestingNotifications") ?: false
        liveSuppressed = savedInstanceState?.getBoolean("liveSuppressed") ?: false
        fixedTime = savedInstanceState?.getLong("fixedTime", 0L)?.takeIf { it > 0 }
        timeOffset = if (fixedTime == null) 0L else savedInstanceState?.getLong("timeOffset", 0L) ?: 0L
        pace = settings.getString("pace", null)?.let(Pace::valueOf) ?: Pace.WALK
        live = DeadlineNotification.isActive(this)
        screenRoot = ui.column().apply { setBackgroundColor(Palette.background) }
        ViewCompat.setOnApplyWindowInsetsListener(screenRoot) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        setContentView(screenRoot)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
        render()
        loadData()
    }

    override fun onStart() {
        super.onStart()
        // 권한 화면에서 돌아왔을 수 있으므로 알림을 다시 게시해 전환 알람을 새 권한으로 예약한다.
        liveShown = null
        locate = true
        if (origin == null) watchLocation()
        refreshPlan()
        handler.post(tick)
    }

    override fun onStop() {
        locate = false
        locationManager.removeUpdates(this)
        handler.removeCallbacks(tick)
        super.onStop()
    }

    override fun onDestroy() {
        executor.shutdownNow()
        network.shutdownNow()
        sync.shutdownNow()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        fixedTime?.let {
            outState.putLong("fixedTime", it)
            outState.putLong("timeOffset", timeOffset)
        }
        outState.putString("file", selectedFile.name)
        outState.putString("origin", origin)
        outState.putBoolean("settings", showingSettings)
        outState.putBoolean("requestingNotifications", pendingNotificationPermission)
        outState.putBoolean("liveSuppressed", liveSuppressed)
        super.onSaveInstanceState(outState)
    }

    override fun onLocationChanged(value: Location) {
        val age = (SystemClock.elapsedRealtimeNanos() - value.elapsedRealtimeNanos) / 1_000_000
        if (age !in 0..120_000) return
        val fixedAt = SystemClock.elapsedRealtime() - age
        val accuracy = if (value.hasAccuracy()) value.accuracy else 1_000f
        val previous = location
        if (previous != null) {
            if (fixedAt <= locationAge) return
            // GPS와 네트워크 위치를 함께 받으므로, 방금 받은 정확한 위치를 훨씬 부정확한 위치로 덮어쓰지 않는다.
            if (fixedAt - locationAge < 30_000 && accuracy > 100 && accuracy > locationAccuracy * 2) return
        }
        locationAge = fixedAt
        locationAccuracy = accuracy
        val point = Point(value.latitude, value.longitude)
        if (previous == null || previous.metersTo(point) >= 35) {
            location = point
            refreshPlan()
        }
    }

    // 위치 서비스를 끄고 켜도 마지막 위치와 계산 결과는 유지한다. 등록은 watchLocation()에서 이미 되어 있다.
    override fun onProviderEnabled(provider: String) {
        updateLocationState()
        refreshPlan()
    }

    override fun onProviderDisabled(provider: String) {
        updateLocationState()
        refreshPlan()
    }

    // Android 10 이하에서는 기본 구현이 없는 추상 메서드라, 구현하지 않으면 GPS 상태가 바뀔 때
    // AbstractMethodError로 앱이 종료된다.
    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

    private fun locationProviders(): List<String> {
        val fine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return emptyList()
        val available = locationManager.allProviders
        return buildList {
            if (fine) add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
        }.filter { it in available }
    }

    private fun updateLocationState(providers: List<String> = locationProviders()) {
        locationState = when {
            providers.isEmpty() -> "위치 권한을 허용하거나 출발역을 선택하세요."
            providers.none(locationManager::isProviderEnabled) -> "기기의 위치 서비스를 켜 주세요."
            else -> "현재 위치를 찾는 중입니다."
        }
    }

    private fun watchLocation() {
        locationManager.removeUpdates(this)
        if (!locate || origin != null || planner?.hasPoints != true) return
        val providers = locationProviders()
        updateLocationState(providers)
        if (providers.isEmpty()) {
            location = null
            return
        }
        try {
            providers.filter(locationManager::isProviderEnabled)
                .mapNotNull(locationManager::getLastKnownLocation)
                .maxByOrNull(Location::getElapsedRealtimeNanos)?.let(::onLocationChanged)
            // 꺼져 있는 제공자도 등록해 두어야, 앱을 연 채로 위치를 켰을 때 바로 위치를 받는다.
            for (provider in providers) {
                locationManager.requestLocationUpdates(provider, 4_000L, 0f, this, Looper.getMainLooper())
            }
        } catch (_: SecurityException) {
            locationState = "위치 권한을 허용하거나 출발역을 선택하세요."
        }
    }

    private fun locationStaleMinutes(): Int {
        if (origin != null || location == null) return 0
        val minutes = ((SystemClock.elapsedRealtime() - locationAge) / 60_000).toInt()
        return if (minutes >= 2) minutes else 0
    }

    // 지하 역사 등에서 신호가 잠깐 끊겨도 마지막 위치로 계속 안내하고, 너무 오래된 위치만 버린다.
    private fun dropOldLocation() {
        if (origin == null && location != null && SystemClock.elapsedRealtime() - locationAge > 10 * 60_000) {
            location = null
            refreshPlan()
        }
    }

    private fun loadData(uri: Uri? = null, type: RailFile = RailFile.TIMETABLE) {
        busy = true
        dataError = null
        render()
        executor.execute {
            val loaded = runCatching {
                if (uri == null) storage.load() else storage.importFile(contentResolver, uri, type)
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                busy = false
                loaded.onSuccess {
                    planner = it
                    planInput = null
                    trips = null
                    tripPlanner = null
                    if (uri != null) {
                        keepImported(type)
                        showMessage(type.label + "을 불러왔습니다.")
                    }
                    watchLocation()
                    // 지하철 결과를 먼저 보여준 뒤 버스 노선을 읽고, 그다음 서버에 새 데이터가 있는지 본다.
                    // 시간표가 아직 없으면 서버에서 바로 받는다.
                    if (uri == null) {
                        if (it == null && BuildConfig.DATA_BASE_URL.isNotBlank()) syncData() else loadBuses()
                    }
                }.onFailure {
                    dataError = it.message ?: "공공데이터를 불러올 수 없습니다."
                    if (uri != null) showMessage(dataError.orEmpty())
                    // 기기 파일을 읽을 수 없으면 서버 파일로 바꿔 본다.
                    else syncData()
                }
                refreshPlan()
            }
        }
    }

    private fun loadBuses(uri: Uri? = null) {
        if (busLoading) return
        busLoading = true
        busDataError = null
        updateStatus()
        executor.execute {
            val loaded = runCatching { if (uri == null) storage.loadBus() else storage.importBus(contentResolver, uri) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                busLoading = false
                loaded.onSuccess {
                    buses = it
                    tripPlanner = null
                    if (uri != null) {
                        keepImported(RailFile.BUS)
                        showMessage("버스 노선 ${it?.routes?.size ?: 0}개를 불러왔습니다.")
                    }
                }.onFailure {
                    busDataError = it.message ?: "버스 노선 파일을 읽을 수 없습니다."
                    if (uri != null) showMessage(busDataError.orEmpty())
                }
                if (uri == null && !syncChecked) syncData()
                refreshPlan()
            }
        }
    }

    /**
     * 서버의 공공데이터와 기기 파일을 맞춘다. 시간표가 없으면 전부 받고, 있으면 바뀐 파일만 받는다.
     * 실패해도 기기에 있는 파일로 계속 계산한다.
     */
    private fun syncData() {
        val baseUrl = BuildConfig.DATA_BASE_URL
        if (baseUrl.isBlank() || syncing || isDestroyed) return
        syncing = true
        syncChecked = true
        syncError = null
        syncProgress = null
        render()
        val accepted = RailFile.entries.mapNotNull { type ->
            syncState.getString("sha." + type.name, null)?.let { type to it }
        }.toMap()
        var shownAt = 0L
        sync.execute {
            val result = runCatching {
                DataSync.sync(baseUrl, storage, accepted) { done, total ->
                    val now = SystemClock.elapsedRealtime()
                    if (now - shownAt >= 300 || done == total) {
                        shownAt = now
                        val text = String.format(Locale.ROOT, "%.1f / %.1fMB", done / 1e6, total / 1e6)
                        runOnUiThread {
                            if (!syncing || isDestroyed) return@runOnUiThread
                            syncProgress = text
                            // 계산 화면이 이미 있으면 진행률 때문에 다시 그리지 않는다.
                            if (planner == null || showingSettings) render()
                        }
                    }
                }
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                syncing = false
                syncProgress = null
                result.onSuccess { done ->
                    val editor = syncState.edit().putString("version", done.manifest.version)
                    for (entry in done.manifest.entries) editor.putString("server." + entry.type.name, entry.sha256)
                    for ((type, sha) in done.accepted) editor.putString("sha." + type.name, sha)
                    editor.apply()
                    val installed = done.installed
                    if (installed != null) {
                        val updated = planner != null
                        installed.planner?.let {
                            planner = it
                            dataError = null
                            planInput = null
                            trips = null
                            tripPlanner = null
                            watchLocation()
                        }
                        installed.buses?.let {
                            buses = it
                            busDataError = null
                            tripPlanner = null
                        }
                        if (updated) showMessage("공공데이터를 새 버전(${done.manifest.version})으로 바꿨어요.")
                    }
                }.onFailure {
                    syncError = syncErrorText(it)
                }
                // 처음 받을 때는 버스 노선을 아직 읽지 않았다.
                if (buses == null && !busLoading && storage.exists(RailFile.BUS)) loadBuses()
                render()
                refreshPlan()
            }
        }
    }

    private fun syncErrorText(error: Throwable): String = when (error) {
        is java.net.UnknownHostException, is java.net.ConnectException, is java.net.SocketTimeoutException ->
            "인터넷에 연결되지 않아 공공데이터를 받지 못했어요."
        else -> error.message?.takeIf { it.isNotBlank() } ?: "공공데이터를 받지 못했어요."
    }

    /**
     * 직접 불러온 파일은 서버 데이터가 새로 바뀌기 전까지 덮어쓰지 않는다.
     * 서버 데이터를 아직 한 번도 확인하지 못했으면, 다음 확인 때 서버 파일과 같은지 비교해 다르면 서버 파일로 바꾼다.
     */
    private fun keepImported(type: RailFile) {
        val server = syncState.getString("server." + type.name, null)
        val editor = syncState.edit()
        if (server != null) editor.putString("sha." + type.name, server) else editor.remove("sha." + type.name)
        editor.apply()
    }

    /** 출발 지점: 출발역을 골랐으면 그 역, 아니면 GPS 위치. */
    private fun originPoint(): Point? {
        val place = origin ?: return location
        val router = planner ?: return null
        return router.stations.firstOrNull { it.place == place }?.let(router::pointOf)
    }

    /** 집 지점: 주소로 등록했으면 그 주소, 역으로 등록했으면 그 역. */
    private fun homePoint(): Point? {
        val latitude = settings.getString("homeLat", null)?.toDoubleOrNull()
        val longitude = settings.getString("homeLon", null)?.toDoubleOrNull()
        if (latitude != null && longitude != null) return Point(latitude, longitude)
        val home = settings.getString("homeStation", null) ?: return null
        val router = planner ?: return null
        return router.stations.firstOrNull { it.place == home }?.let(router::pointOf)
    }

    private fun refreshPlan() {
        if (busy || isDestroyed) return
        val router = planner
        val home = settings.getString("homeStation", null)
        val clock = RailClock.at(now())
        val day = manualServiceDay(clock) ?: clock.day
        val manual = origin
        val origins = when {
            router == null -> emptyList()
            manual != null -> router.stations.filter { it.place == manual }.map { Origin(it, 0.0) }
            else -> location?.let { router.nearby(it) }.orEmpty()
        }
        val input = if (router == null || home == null || origins.isEmpty()) null
            else PlanInput(clock, day, origins, home, originPoint(), homePoint(), buses)
        if (input == planInput) {
            render()
            return
        }
        val version = ++planVersion
        planInput = input
        trips = null
        candidates = TripPlanner.Candidates.EMPTY
        render()
        if (input == null || router == null) return
        val tripPlanner = tripPlanner ?: TripPlanner(router, buses).also { tripPlanner = it }
        val snapshot = snapshot()
        executor.execute {
            val context = input.context
            val found = runCatching { tripPlanner.candidates(context) }.getOrDefault(TripPlanner.Candidates.EMPTY)
            val evaluated = runCatching {
                tripPlanner.evaluate(context, found, snapshot.schedules, snapshot.realtime, snapshot.now, snapshot.live)
            }.getOrDefault(emptyList())
            runOnUiThread {
                if (isDestroyed || version != planVersion) return@runOnUiThread
                candidates = found
                trips = evaluated
                render()
                if (schedules !== snapshot.schedules || realtime !== snapshot.realtime) reevaluate()
                fetchBusData()
            }
        }
    }

    private fun snapshot() = Snapshot(schedules, realtime, now(), fixedTime == null)

    /** 버스 시간표·실시간 정보가 새로 오거나 기준 시각이 바뀌면 같은 후보로 다시 계산한다. */
    private fun reevaluate() {
        val input = planInput ?: return
        val tripPlanner = tripPlanner ?: return
        if (trips == null) return // 첫 계산이 끝날 때 새 정보를 반영한다.
        val version = planVersion
        val evaluation = ++evaluationVersion
        val found = candidates
        val snapshot = snapshot()
        executor.execute {
            val evaluated = runCatching {
                tripPlanner.evaluate(input.context, found, snapshot.schedules, snapshot.realtime, snapshot.now, snapshot.live)
            }.getOrNull()
            runOnUiThread {
                if (isDestroyed || evaluated == null || version != planVersion || evaluation != evaluationVersion) {
                    return@runOnUiThread
                }
                trips = evaluated
                lastOthers = null
                updateStatus()
                // 순서가 바뀌어 새로 보이는 경로의 첫 버스 실시간 정보가 필요할 수 있다.
                fetchBusData()
            }
        }
    }

    /** 화면에 나올 경로들. 큰 카드 경로와 "다른 방법" 목록. */
    private fun shownTrips(): List<Trip> {
        val list = trips ?: return emptyList()
        val main = mainTrip(list)
        return listOfNotNull(main) + list.filter { it !== main }.take(OTHERS)
    }

    /**
     * 버스가 들어간 후보 노선의 막차 시간표(노선당 하루 한 번)와, 보이는 경로의 첫 버스 실시간 도착을 받는다.
     * [refreshRealtime]이면 실시간 도착을 새로 받고, 받지 못했던 것도 다시 시도한다.
     */
    private fun fetchBusData(refreshRealtime: Boolean = false, manual: Boolean = false) {
        val input = planInput
        if (!BusApi.enabled || fetching || isDestroyed || input == null) return
        if (scheduleDay != input.clock.midnight) {
            scheduleDay = input.clock.midnight
            schedules = emptyMap()
        }
        val now = System.currentTimeMillis()
        // 받지 못한 노선·정류장은 10분마다(또는 사용자가 새로고침할 때)만 다시 부른다. (API 하루 호출 한도)
        if (manual || (refreshRealtime && now - failedAt >= RETRY_FAILED)) failed = emptySet()
        val routes = candidates.routes.filter { it.id !in schedules && it.id !in failed }
        val live = fixedTime == null
        val main = trips?.let(::mainTrip)
        // 실시간 도착: 큰 카드의 첫 버스는 1분마다, '다른 방법'의 첫 버스는 3분마다 새로 받는다.
        val firstLegs = if (!live) emptyList() else shownTrips()
            .mapNotNull { trip -> ((trip.walk ?: trip.run)?.steps?.firstOrNull() as? TripStep.Bus)?.leg?.let { trip to it } }
            .distinctBy { it.second.boardKey }
            .filter { (trip, leg) ->
                val fetchedAt = realtime[leg.boardKey]?.fetchedAt
                leg.boardKey !in failed && (fetchedAt == null ||
                    refreshRealtime && (manual || trip === main || now - fetchedAt >= OTHERS_REFRESH))
            }
            .map { it.second }
        if (routes.isEmpty() && firstLegs.isEmpty()) {
            if (refreshRealtime) realtimeAt = System.currentTimeMillis()
            return
        }
        fetching = true
        lastOthers = null
        network.execute {
            val fetchedSchedules = routes.map { it.id to runCatching { BusApi.schedule(it) } }
            val fetchedArrivals = firstLegs.map { it.boardKey to runCatching { BusApi.fetch(it.route, it.board) } }
            runOnUiThread {
                fetching = false
                if (isDestroyed) return@runOnUiThread
                schedules = schedules + fetchedSchedules.mapNotNull { (id, result) -> result.getOrNull()?.let { id to it } }
                realtime = realtime + fetchedArrivals.mapNotNull { (stop, result) -> result.getOrNull()?.let { stop to it } }
                val failures = (fetchedSchedules + fetchedArrivals).filter { it.second.isFailure }
                failed = failed + failures.map { it.first }
                if (failures.isNotEmpty()) failedAt = System.currentTimeMillis()
                busError = failures.firstNotNullOfOrNull { it.second.exceptionOrNull() }?.let(::busErrorText)
                if (live) realtimeAt = System.currentTimeMillis()
                lastOthers = null
                reevaluate()
            }
        }
    }

    private fun busErrorText(error: Throwable): String = when (error) {
        is java.net.UnknownHostException, is java.net.ConnectException, is java.net.SocketTimeoutException ->
            "버스 정보를 받지 못했어요. 인터넷 연결을 확인해 주세요."
        else -> error.message.orEmpty().let { message ->
            if ("서비스키" in message || "Unauthorized" in message || "SERVICE_KEY" in message)
                "버스 정보 서버의 API 키가 아직 승인되지 않았거나 올바르지 않아요."
            else message.ifBlank { "버스 정보를 받지 못했어요." }
        }
    }

    private fun setPace(newPace: Pace) {
        pace = newPace
        settings.edit().putString("pace", pace.name).apply()
        render()
    }


    private fun render() {
        statusCard = null
        countdownView = null
        lastDisplay = null
        otherCard = null
        lastOthers = null
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
        }
        val body = ui.column().apply {
            setPadding(ui.dp(21), ui.dp(12), ui.dp(21), ui.dp(24))
        }
        val restoreScroll = renderedSettings == showingSettings && renderedSettings
        val scrollY = if (restoreScroll) screenScroll?.scrollY ?: 0 else 0
        screenScroll = scroll
        renderedSettings = showingSettings
        scroll.addView(body)
        screenRoot.removeAllViews()
        screenRoot.addView(scroll, LinearLayout.LayoutParams(-1, -1))
        if (showingSettings) buildSettings(body) else buildHome(body)
        if (scrollY > 0) scroll.post { scroll.scrollTo(0, scrollY) }
        updateStatus()
    }

    private var renderedSettings = false
    private var screenScroll: ScrollView? = null
    /** 설정의 '파일 직접 불러오기' 칸을 펼쳤는지. */
    private var showFiles = false

    private fun buildHome(body: LinearLayout) {
        val top = ui.row()
        // 작은 신호등 로고: 초록·노랑·빨강 점
        val logo = ui.row().apply {
            background = ui.shape(Palette.forest, 999)
            setPadding(ui.dp(9), ui.dp(9), ui.dp(9), ui.dp(9))
            for (signal in Signal.entries) {
                addView(View(this@MainActivity).apply { background = ui.shape(signal.color, 99) },
                    LinearLayout.LayoutParams(ui.dp(8), ui.dp(8)).apply { leftMargin = if (signal == Signal.SAFE) 0 else ui.dp(4) })
            }
        }
        top.addView(logo)
        val brand = ui.column().apply {
            addView(ui.text("막차신호등", 22, bold = true))
            addView(ui.text("집까지 막차 데드라인", 12, Palette.secondary))
        }
        top.addView(brand, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = ui.dp(12) })
        top.addView(ui.chip("설정") {
            showingSettings = true
            render()
        })
        ui.add(body, top, 4)

        val router = planner
        if (busy || router == null) {
            val card = ui.card()
            val title = when {
                busy -> "시간표를 불러오는 중"
                syncing -> "공공데이터를 받는 중"
                else -> "지하철 시간표 등록"
            }
            ui.add(card, ui.text(title, 23, bold = true))
            val server = BuildConfig.DATA_BASE_URL.isNotBlank()
            if (!busy && syncing) {
                ui.add(card, ui.text("처음 한 번만 받아요 · " + (syncProgress ?: "서버에 연결하는 중"), 15, Palette.secondary), 8)
            } else if (!busy) {
                ui.add(card, ui.text(dataError ?: syncError ?: "서울교통공사 시간표 CSV를 불러오면 막차를 계산할 수 있습니다.",
                    15, Palette.secondary), 8)
                if (server) ui.add(card, ui.button("공공데이터 다시 받기", true) { syncData() }, 16)
                ui.add(card, ui.button("시간표 CSV 직접 불러오기", !server) { pickCsv(RailFile.TIMETABLE) }, if (server) 8 else 16)
                ui.add(card, ui.button("공식 시간표 다운로드 페이지") { open(RailFile.TIMETABLE.url) }, 8)
            }
            ui.add(body, card, 20)
            return
        }

        val homeStation = settings.getString("homeStation", null)
        val homeLabel = settings.getString("homeLabel", null)
        val place = origin
        val trip = ui.card()
        ui.add(trip, ui.label("귀가 경로"))
        ui.add(trip, ui.text((place ?: "현재 위치") + "  →  " + (homeLabel ?: "집 등록"), 20, bold = true).apply {
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, 6)
        if (homeStation == null || homeStation == place) {
            ui.add(trip, ui.text(if (homeStation == null) "집 주소나 가까운 역을 한 번 등록하세요."
                else "현재 위치와 집이 같은 역이면 도보로 이동할 수 있습니다.", 14, Palette.secondary), 6)
        }
        val actions = ui.row()
        ui.equal(actions, ui.button("출발역 선택") { chooseStation(false) })
        ui.equal(actions, ui.button(if (homeStation == null) "집 등록" else "집 수정", homeStation == null) {
            chooseStation(true)
        }, 8)
        ui.add(trip, actions, 14)
        if (router.hasPoints && (origin != null || location == null)) {
            ui.add(trip, ui.button("현재 위치 사용") { useCurrentLocation() }, 8)
        }
        ui.add(body, trip, 18)

        // 빠르게 뛰기는 사람마다 속도가 달라 계산 기준 속도를 함께 적는다.
        val notes = Pace.entries.map {
            if (it == Pace.RUN) String.format(Locale.ROOT, "%.1fm/s 기준", it.metersPerSecond) else null
        }
        ui.add(body, ui.segmented(Pace.entries.map(Pace::label), Pace.entries.indexOf(pace), notes) {
            setPace(Pace.entries[it])
        }, 12)

        val time = ui.row()
        val fixed = fixedTime
        time.addView(ui.chip(if (fixed == null) "기준 시각 · 지금" else "기준 시각 · ${timeLabel(fixed)}", fixed != null) {
            chooseTime()
        })
        if (fixed != null) {
            time.addView(ui.chip("지금으로") { setFixedTime(null) },
                LinearLayout.LayoutParams(-2, -2).apply { leftMargin = ui.dp(8) })
        }
        ui.add(body, time, 10)

        val status = ui.card()
        statusCard = status
        ui.add(body, status, 12)
        if (homeStation != null) {
            val others = ui.card()
            otherCard = others
            ui.add(body, others, 12)
        }
    }

    /** "오늘 23:30", "내일 00:30"처럼 실제 날짜 기준으로 적는다. */
    private fun timeLabel(time: Long): String {
        fun midnight(at: Long) = Calendar.getInstance(RailClock.seoul).apply {
            timeInMillis = at
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val days = Math.round((midnight(time) - midnight(System.currentTimeMillis())) / 86_400_000.0)
        val day = when (days) {
            0L -> "오늘"
            1L -> "내일"
            -1L -> "어제"
            else -> ""
        }
        return (day + " " + hourMinute(time)).trim()
    }

    private fun hourMinute(time: Long): String =
        java.text.SimpleDateFormat("HH:mm", Locale.KOREA).apply { timeZone = RailClock.seoul }
            .format(java.util.Date(time))

    private fun chooseTime() {
        val calendar = Calendar.getInstance(RailClock.seoul).apply { timeInMillis = now() }
        android.app.TimePickerDialog(this, { _, hour, minute ->
            setFixedTime(resolveTime(hour, minute))
        }, calendar.get(Calendar.HOUR_OF_DAY), calendar.get(Calendar.MINUTE), true).show()
    }

    /** 고른 시:분을 지금에서 가장 가까운 실제 시각(12시간 전 ~ 12시간 후)으로 정한다. 밤 00:30 → 오늘 밤 자정 넘어. */
    private fun resolveTime(hour: Int, minute: Int): Long {
        val real = System.currentTimeMillis()
        var time = Calendar.getInstance(RailClock.seoul).apply {
            timeInMillis = real
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val day = 86_400_000L
        while (time < real - day / 2) time += day
        while (time >= real + day / 2) time -= day
        return time
    }

    private fun setFixedTime(time: Long?) {
        fixedTime = time
        timeOffset = time?.let { it - System.currentTimeMillis() } ?: 0L
        lastOthers = null
        refreshPlan()
        // 같은 운행일 안에서 시각만 바뀌면 후보는 그대로다. 실시간 정보 사용 여부가 바뀌므로 다시 계산한다.
        reevaluate()
    }

    private fun signalOf(trip: Trip, now: Long): Signal? = signalFor(trip.walk?.leaveBy, trip.run?.leaveBy, now)

    /** 걸어서도 아직 늦지 않았는지(걷기 마감 전인지). '위험'이어도 걷기 마감 전이면 여유만 없는 상태다. */
    private fun walkable(trip: Trip, now: Long) = trip.walk?.leaveBy?.let { now <= it } == true

    /** 마감 시각을 보여줄 속도: 뛰기를 골랐거나, 걸어서는 이미 늦은 '위험'이면 뛰기 기준. */
    private fun shownPace(trip: Trip, signal: Signal?, now: Long): Pace =
        if (pace == Pace.RUN || (signal == Signal.WARNING && !walkable(trip, now))) Pace.RUN else Pace.WALK

    /** 큰 카드에 보여줄 경로. 직접 고른 경로가 있으면 그것, 아니면 가장 늦게 나서도 되는 경로(목록 맨 앞). */
    private fun mainTrip(list: List<Trip>): Trip? {
        selectedTrip?.let { key -> list.firstOrNull { it.key == key }?.let { return it } }
        return list.firstOrNull()
    }

    private fun currentDisplay(): Display? {
        val input = planInput ?: return null
        val list = trips ?: return null
        if (planner?.hasDay(input.day) != true) return null
        val now = now()
        val trip = mainTrip(list)
            ?: return Display(Signal.MISSED, pace, null, null, null, null, null, locationStaleMinutes(), null, false)
        val signal = signalOf(trip, now)
        // 걸어서는 늦은 '위험' 상태에서 걷기 기준 "마감"을 보여주면 안 되므로 뛰기 기준으로 바꾼다.
        // 걷기 마감 직전(여유 없음)이면 아직 걸어서 탈 수 있으니 걷기 마감을 센다.
        val shown = shownPace(trip, signal, now)
        val plan = trip.plan(shown) ?: trip.walk ?: trip.run
        return Display(signal, shown, trip, plan, plan?.leaveBy, trip.walk?.leaveBy, trip.run?.leaveBy,
            locationStaleMinutes(), plan?.let { busNote(it, now) }, signal == Signal.WARNING && walkable(trip, now))
    }

    /** 첫 구간이 버스면 실시간 도착 안내(분 단위). 고른 시각 기준이면 실시간을 쓰지 않는다. */
    private fun busNote(plan: TripPlan, now: Long): String? {
        val leg = (plan.steps.firstOrNull() as? TripStep.Bus)?.leg ?: return null
        if (fixedTime != null || !BusApi.enabled) return null
        val name = leg.route.name
        val status = busLive(realtime[leg.boardKey], now, plan.accessSeconds)
        return when {
            status == null -> if (fetching) "$name 도착 정보를 받는 중…" else busError ?: "$name 도착 정보가 없어요."
            status.notRunning -> "$name 지금은 운행하지 않아요" + (status.term?.let { " · 배차 약 ${it}분" } ?: "")
            status.next != null -> "탈 수 있는 다음 $name ${minutes(((status.next - now) / 1_000).toInt())}분 후"
            status.missedNext -> "곧 오는 ${name}은(는) 정류장에 가기 전에 지나가요"
            else -> "도착 예정인 ${name}이(가) 없어요"
        }
    }

    /** 뛰기 데드라인까지 지났으면 null. 보통 걸음이면 걷기 → 뛰기 순으로 센다. 시각은 앱 시계 기준. */
    private fun liveTarget(display: Display): LiveTarget? {
        val now = now()
        val run = display.run?.takeIf { it > now } ?: return null
        val walk = display.walk.takeIf { pace == Pace.WALK }
        return LiveTarget(walk, run, walk != null && walk > now, timeOffset)
    }

    private fun updateStatus() {
        val display = currentDisplay()
        val card = statusCard
        val now = now()
        // 기준 시각을 골랐어도 잠금화면 카운트다운은 앱 시계와 같은 남은 시간으로 센다.
        if (display != null) {
            val target = liveTarget(display)
            if (live && target != liveShown) {
                if (target == null) endLive() else if (publishLive(display, target)) liveShown = target
            }
            if (!live && !autoAttempted && !liveSuppressed &&
                settings.getBoolean("autoLive", false) && target != null
            ) {
                autoAttempted = true
                startLive(showMessage = false)
            }
        }
        updateOthers()
        if (card == null) return
        if (display != lastDisplay || card.childCount == 0) {
            lastDisplay = display
            card.removeAllViews()
            countdownView = null
            if (display == null) showUnavailable(card) else showJourney(card, display)
        }
        val expiry = display?.deadline ?: return
        val remaining = ((expiry - now + 999) / 1_000).coerceAtLeast(0)
        countdownView?.text = if (remaining > 0)
            String.format(Locale.ROOT, "%02d:%02d:%02d", remaining / 3600, remaining / 60 % 60, remaining % 60)
        else "마감"
    }

    private fun showUnavailable(card: LinearLayout) {
        val home = settings.getString("homeStation", null)
        val input = planInput
        val router = planner
        val message = when {
            home == null -> "집을 등록하면 막차를 계산합니다."
            router?.stations?.none { it.place == home } == true -> "현재 시간표에서 집 근처 역을 찾아 다시 등록하세요."
            input != null && router?.hasDay(input.day) == false -> "이 운행 유형의 시간표가 없습니다."
            input != null && trips == null -> "지하철·버스 막차를 계산하는 중입니다."
            origin == home -> "출발역과 집 근처 역이 같습니다."
            origin != null -> "현재 시간표에서 출발역을 다시 선택하세요."
            router?.hasPoints == false -> "출발역을 선택하거나 설정에서 역사 좌표 CSV를 불러오세요."
            location != null -> "현재 위치 근처에서 시간표에 있는 역을 찾을 수 없습니다."
            else -> locationState.ifBlank { "현재 위치를 사용하거나 출발역을 선택하세요." }
        }
        card.background = ui.shape(Palette.surface, 16, Palette.border)
        ui.add(card, ui.signalLights(null))
        ui.add(card, ui.text("막차 안내", 19, bold = true), 16)
        ui.add(card, ui.text(message, 15, Palette.secondary), 5)
    }

    private fun showJourney(card: LinearLayout, display: Display) {
        // 카드 윗부분을 신호 색으로 은은하게 물들여, 화면을 켜자마자 상태가 보이게 한다.
        val signal = display.signal
        card.background = if (signal == null) ui.shape(Palette.surface, 16, Palette.border)
        else ui.gradient(signal.soft, Palette.surface, 16, Palette.alpha(signal.ink, 70))
        ui.add(card, ui.signalLights(signal))
        val trip = display.trip
        val plan = display.plan
        val instruction = when (display.signal) {
            Signal.SAFE -> "걸어서 탈 수 있어요"
            Signal.WARNING -> if (display.tight) "여유가 없어요 · 지금 바로 출발하세요" else "빠르게 이동해야 탈 수 있어요"
            Signal.MISSED -> if (trip == null) "집에 가는 막차가 없어요" else "출발 데드라인이 지났어요"
            null -> "버스 막차 시각을 확인하는 중이에요"
        }
        ui.add(card, ui.text(instruction, 22, bold = true), 16)
        if (display.tight) {
            display.run?.let { ui.add(card, ui.text("뛰면 ${hourMinute(it)}까지 괜찮아요", 14, Palette.secondary), 6) }
        } else if (display.signal == Signal.WARNING && pace == Pace.WALK) {
            ui.add(card, ui.text("빠르게 뛰기 기준 남은 시간", 14, Palette.secondary), 6)
        }
        if (display.staleMinutes > 0) {
            ui.add(card, ui.text("위치 신호가 약해요 · ${display.staleMinutes}분 전 위치 기준", 13, Signal.WARNING.ink), 6)
        }
        if (display.signal == Signal.MISSED) showPlanB(card)
        if (trip == null || plan == null) return
        val deadline = display.deadline
        if (deadline != null) {
            countdownView = ui.text("", 52, display.signal?.ink ?: Palette.primary, true).apply {
                typeface = android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
                includeFontPadding = false
            }.also { ui.add(card, it, 10) }
            val day = planInput?.day?.label.orEmpty()
            ui.add(card, ui.text("${display.pace.label} · ${hourMinute(deadline)} 출발 마감 · $day",
                14, Palette.secondary), 6)
        }
        if (live) {
            ui.add(card, ui.button("탑승 완료", true) {
                liveSuppressed = true
                endLive()
                render()
            }, 16)
            ui.add(card, ui.button("잠금화면 카운트다운 끄기") {
                liveSuppressed = true
                endLive()
                render()
            }, 8)
        } else if (deadline != null && deadline > now()) {
            ui.add(card, ui.button("잠금화면 카운트다운 켜기", true) { startLive(showMessage = true) }, 16)
        }

        card.addView(ui.divider(), LinearLayout.LayoutParams(-1, ui.dp(1)).apply { topMargin = ui.dp(20) })
        val title = ui.row()
        title.addView(ui.text("막차 경로", 17, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
        title.addView(ui.tag(kindLabel(trip)))
        ui.add(card, title, 16)
        ui.add(card, badges(trip), 10)
        showSteps(card, plan, display.busNote)
        if (planner?.hasPoints == true) {
            ui.add(card, ui.button("지도에서 경로 보기") { openMap(trip, plan) }, 18)
        }
    }

    /**
     * 플랜 B: 막차를 놓쳤을 때 심야버스(N)까지 찾아 주는 카카오맵 대중교통 길찾기와 택시 앱으로 바로 연결한다.
     * 심야버스는 도착정보 API가 막차 시각을 주지 않아 앱이 직접 계산하지 못하므로 카카오맵에 맡긴다.
     */
    private fun showPlanB(card: LinearLayout) {
        val box = ui.column().apply {
            background = ui.shape(Signal.MISSED.soft, 16, Palette.alpha(Signal.MISSED.ink, 60))
            setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(16))
        }
        ui.add(box, ui.text("Plan B · 심야 이동", 16, Signal.MISSED.ink, true))
        ui.add(box, ui.text("막차가 끊겼어요. 심야버스나 택시로 귀가하세요.", 14, Palette.secondary), 6)
        ui.add(box, ui.button("카카오맵에서 심야버스 길찾기", true) { openTransitDirections() }, 12)
        ui.add(box, ui.button("택시 부르기 · 카카오 T") { openApp(TAXI_APP) }, 8)
        ui.add(card, box, 16)
    }

    /** 카카오맵 앱의 대중교통 길찾기(현재 위치 → 집). 앱이 없으면 웹 길찾기를 연다. */
    private fun openTransitDirections() {
        val to = homePoint() ?: return showMessage("집을 먼저 등록해 주세요.")
        val from = originPoint()
        val start = from?.let { "sp=${it.latitude},${it.longitude}&" }.orEmpty()
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("kakaomap://route?${start}ep=${to.latitude},${to.longitude}&by=PUBLICTRANSIT")))
        } catch (_: android.content.ActivityNotFoundException) {
            open("https://map.kakao.com/link/to/${Uri.encode("집")},${to.latitude},${to.longitude}")
        }
    }

    /** 설치된 앱을 열고, 없으면 Play 스토어 설치 화면을 연다. */
    private fun openApp(packageName: String) {
        packageManager.getLaunchIntentForPackage(packageName)?.let { return startActivity(it) }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$packageName")))
        } catch (_: android.content.ActivityNotFoundException) {
            open("https://play.google.com/store/apps/details?id=$packageName")
        }
    }

    /** 경로를 구간 순서대로 적는다. 지하철은 열차 시각, 버스는 정류장 막차 시각. */
    private fun showSteps(card: LinearLayout, plan: TripPlan, busNote: String?) {
        val walk = minutes(plan.accessSeconds)
        val access = when (val first = plan.steps.firstOrNull() ?: return) {
            is TripStep.Subway -> "${first.ride.from.name} 승강장까지 약 ${walk}분"
            is TripStep.Bus -> "${first.leg.boardStop.name} 정류장까지 약 ${walk}분"
        }
        ui.add(card, ui.connector("도보 · $access"), 14)
        for ((index, step) in plan.steps.withIndex()) {
            val previous = plan.steps.getOrNull(index - 1)
            val change = when {
                previous is TripStep.Subway && step is TripStep.Bus ->
                    "${rides(previous.ride).last().to.name}역에서 나와 ${step.leg.boardStop.name} 정류장으로"
                previous is TripStep.Bus && step is TripStep.Subway ->
                    "${previous.leg.alightStop.name}에서 내려 ${step.ride.from.name}역으로"
                previous is TripStep.Bus && step is TripStep.Bus ->
                    if (previous.leg.alightStop.nodeId == step.leg.boardStop.nodeId) "${previous.leg.alightStop.name}에서 갈아타기"
                    else "${previous.leg.alightStop.name}에서 내려 ${step.leg.boardStop.name} 정류장으로"
                else -> null
            }
            change?.let { ui.add(card, ui.connector(it), 8) }
            when (step) {
                is TripStep.Subway -> {
                    var ride: Ride? = step.ride
                    while (ride != null) {
                        val next = ride.next
                        val line = ride.from.line + if (ride.express) " 급행" else ""
                        ui.add(card, ui.leg(LineColors.of(ride.from.line), "$line · ${ride.destination} 방면",
                            "${clockText(ride.departure)} ${ride.from.name}  →  ${clockText(ride.arrival)} ${ride.to.name}"), 8)
                        if (next != null) {
                            ui.add(card, ui.connector("${next.from.line}으로 환승 · 도보 약 ${minutes(ride.transferSeconds)}분"), 8)
                        }
                        ride = next
                    }
                }
                is TripStep.Bus -> {
                    val leg = step.leg
                    val last = step.lastBoard
                    val by = step.boardBy
                    val schedule = when {
                        last == null -> "막차 시각 정보를 받는 중이거나 없어요"
                        by != null && by < last - 60_000 -> "이 정류장 막차 ${hourMinute(last)} · 이어서 가려면 ${hourMinute(by)} 차까지"
                        else -> "이 정류장 막차 ${hourMinute(last)}"
                    }
                    ui.add(card, ui.leg(busColor(leg.route), "${leg.route.name} 버스 · ${leg.stopCount}정거장",
                        "${leg.boardStop.name}  →  ${leg.alightStop.name}", schedule), 8)
                    if (index == 0 && busNote != null) ui.add(card, ui.connector(busNote, Palette.accentDeep), 6)
                }
            }
        }
    }

    private fun kindLabel(trip: Trip): String = when (trip.kind) {
        TripKind.SUBWAY -> "지하철"
        TripKind.BUS -> if ((trip.walk ?: trip.run)?.steps?.size == 2) "버스 환승" else "버스"
        TripKind.BUS_SUBWAY -> "버스 + 지하철"
        TripKind.SUBWAY_BUS -> "지하철 + 버스"
    }

    private fun busColor(route: BusRoute) = LineColors.bus(route.name, schedules[route.id]?.routeType)

    /** 노선 배지 줄: 7호선 → 4호선, 506 → N72 처럼. */
    private fun badges(trip: Trip): View {
        val row = ui.row()
        val steps = (trip.walk ?: trip.run)?.steps.orEmpty()
        val names = steps.flatMap { step ->
            when (step) {
                is TripStep.Subway -> rides(step.ride).map { it.from.line to LineColors.of(it.from.line) }
                is TripStep.Bus -> listOf(step.leg.route.name to busColor(step.leg.route))
            }
        }.fold(mutableListOf<Pair<String, Int>>()) { list, item -> if (list.lastOrNull()?.first != item.first) list += item; list }
        for ((index, item) in names.withIndex()) {
            if (index > 0) row.addView(ui.text("→", 13, Palette.secondary, true).apply { setPadding(ui.dp(6), 0, ui.dp(6), 0) })
            row.addView(ui.badge(item.first, item.second))
        }
        return row
    }

    private fun openMap(trip: Trip, plan: TripPlan) {
        val router = planner ?: return
        val start = if (origin == null) location else null
        val summary = trip.lines.joinToString(" → ") + (plan.leaveBy?.let { " · ${hourMinute(it)}까지 출발" } ?: "")
        val home = "집 · " + settings.getString("homeLabel", "").orEmpty()
        val sketch = router.sketch(plan, start, homePoint(), home, summary) { busColor(it.route) }
            ?: return showMessage("좌표가 없어 지도에 그릴 수 없어요.")
        RouteMapActivity.open(this, sketch)
    }

    /** "다른 방법" 카드는 내용이 바뀔 때만(분 단위) 다시 그린다. */
    private fun updateOthers() {
        val card = otherCard ?: return
        val list = trips
        val now = now()
        val main = list?.let(::mainTrip)
        val others = list.orEmpty().filter { it !== main }.take(OTHERS)
        val view = listOf(
            list == null, main?.key, selectedTrip, pace, fixedTime != null, buses != null, busLoading, busDataError,
            busError, fetching, realtimeAt / 60_000,
            others.map { listOf(it.key, signalOf(it, now), it.walk?.leaveBy, it.run?.leaveBy) }
        )
        if (view == lastOthers && card.childCount > 0) return
        lastOthers = view
        card.removeAllViews()
        buildOthers(card, others, now)
    }

    private fun buildOthers(card: LinearLayout, others: List<Trip>, now: Long) {
        ui.add(card, ui.text("다른 방법", 18, bold = true))
        if (selectedTrip != null) {
            ui.add(card, ui.button("가장 늦게 나서도 되는 경로로 돌아가기") {
                selectedTrip = null
                lastDisplay = null
                lastOthers = null
                updateStatus()
            }, 10)
        }
        when {
            trips == null -> ui.add(card, ui.text("경로를 찾는 중입니다.", 14, Palette.secondary), 10)
            others.isEmpty() -> ui.add(card, ui.text("다른 방법이 없어요.", 14, Palette.secondary), 10)
        }
        for (trip in others) {
            val signal = signalOf(trip, now)
            val item = ui.column().apply {
                background = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(Palette.alpha(Palette.accent, 50)),
                    ui.shape(Palette.raised, 14), null)
                setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12))
                isClickable = true
                isFocusable = true
                contentDescription = "${trip.lines.joinToString(" 다음 ")} 경로를 크게 보기"
                setOnClickListener {
                    selectedTrip = trip.key
                    lastDisplay = null
                    lastOthers = null
                    updateStatus()
                    screenScroll?.smoothScrollTo(0, 0)
                }
            }
            // 노선 배지는 한 줄을 다 쓰게 두고, 신호 태그는 아래 출발·도착 줄 오른쪽에 둔다 (환승이 많아도 배지가 잘리지 않게).
            item.addView(badges(trip))
            val shown = shownPace(trip, signal, now)
            val plan = trip.plan(shown) ?: trip.walk ?: trip.run
            val steps = plan?.steps.orEmpty()
            val from = when (val first = steps.firstOrNull()) {
                is TripStep.Subway -> first.ride.from.name + "역"
                is TripStep.Bus -> first.leg.boardStop.name
                null -> ""
            }
            val to = when (val last = steps.lastOrNull()) {
                is TripStep.Subway -> rides(last.ride).last().to.name + "역"
                is TripStep.Bus -> last.leg.alightStop.name
                null -> ""
            }
            val place = ui.row()
            place.addView(ui.text("$from → $to", 14, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
            place.addView(ui.tag(signal?.title ?: "확인 중", signal?.soft ?: Palette.surface, signal?.ink ?: Palette.secondary),
                LinearLayout.LayoutParams(-2, -2).apply { leftMargin = ui.dp(8) })
            ui.add(item, place, 10)
            val leave = plan?.leaveBy
            val timing = when {
                leave == null -> "막차 시각을 확인하는 중이에요"
                signal == Signal.MISSED -> "출발 데드라인 ${hourMinute(leave)} · 지났어요"
                else -> "${hourMinute(leave)}까지 출발 · ${shown.label}"
            }
            ui.add(item, ui.text("${kindLabel(trip)} · $timing", 13, signal?.ink ?: Palette.secondary), 4)
            ui.add(card, item, 10)
        }

        val network = buses
        when {
            network == null && busLoading -> ui.add(card, ui.text("버스 노선을 불러오는 중입니다.", 13, Palette.secondary), 12)
            network == null -> {
                ui.add(card, ui.text(busDataError ?: "버스 노선 파일을 불러오면 버스와 지하철을 섞어 타는 방법도 찾아요.",
                    13, Palette.secondary), 12)
                ui.add(card, ui.button("버스 노선 파일 불러오기") { pickCsv(RailFile.BUS) }, 8)
            }
            !BusApi.enabled ->
                ui.add(card, ui.text("버스 정보 서버 주소가 없어 버스 막차를 계산할 수 없어요.", 13, Signal.WARNING.ink), 12)
            else -> {
                busError?.let { ui.add(card, ui.text(it, 13, Signal.WARNING.ink), 12) }
                val updated = if (realtimeAt > 0) " · ${hourMinute(realtimeAt)} 업데이트" else ""
                val footer = ui.row()
                footer.addView(ui.text("버스: 서울시 버스도착정보$updated", 12, Palette.secondary), LinearLayout.LayoutParams(0, -2, 1f))
                if (fixedTime == null) {
                    footer.addView(ui.chip(if (fetching) "받는 중…" else "새로고침") {
                        fetchBusData(refreshRealtime = true, manual = true)
                    })
                }
                ui.add(card, footer, 12)
            }
        }
    }

    private fun buildSettings(body: LinearLayout) {
        val top = ui.row()
        top.addView(ui.chip("‹ 홈") {
            showingSettings = false
            render()
        })
        ui.add(body, top)
        ui.add(body, ui.text("설정", 24, bold = true), 16)

        // 설정은 한 줄씩: 왼쪽 이름, 오른쪽 현재 값. 누르면 바꾼다.
        val day = manualServiceDay(RailClock.at(now()))
        val auto = settings.getBoolean("autoLive", false)
        val rows = listOf(
            ui.settingRow("집", settings.getString("homeLabel", null) ?: "등록 전") { chooseStation(true) },
            ui.settingRow("기본 이동 속도", pace.label) {
                AlertDialog.Builder(this).setTitle("기본 이동 속도")
                    .setItems(Pace.entries.map { it.label }.toTypedArray()) { _, i -> setPace(Pace.entries[i]) }.show()
            },
            ui.settingRow("운행 유형", day?.let { it.label + " · 오늘만" } ?: "요일 자동") { chooseServiceDay() },
            ui.settingRow("잠금화면 자동 시작", if (auto) "켜짐" else "꺼짐") {
                settings.edit().putBoolean("autoLive", !auto).apply()
                liveSuppressed = auto
                autoAttempted = false
                if (auto) endLive() else if (Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    requestNotifications()
                }
                render()
            },
        )
        val preferences = ui.card().apply { setPadding(ui.dp(16), ui.dp(4), ui.dp(16), ui.dp(4)) }
        rows.forEachIndexed { index, row ->
            if (index > 0) preferences.addView(ui.divider(), LinearLayout.LayoutParams(-1, ui.dp(1)))
            ui.add(preferences, row)
        }
        ui.add(body, preferences, 14)
        if (day == null) {
            ui.add(body, ui.text("공휴일에는 운행 유형을 ‘일요일·공휴일’로 바꾸세요.", 12, Palette.secondary).apply {
                setPadding(ui.dp(6), 0, ui.dp(6), 0)
            }, 8)
        }

        val data = ui.card()
        ui.add(data, ui.text("서울 공공데이터", 18, bold = true))
        val server = BuildConfig.DATA_BASE_URL.isNotBlank()
        if (server) {
            val version = syncState.getString("version", null)
            val error = syncError
            val status = when {
                syncing -> "서버에서 받는 중 · " + (syncProgress ?: "확인 중")
                error != null -> error
                version != null -> "서버 데이터 $version · 앱을 켤 때 새 버전을 확인해요"
                else -> "앱을 켤 때 서버에서 새 버전을 확인해요"
            }
            ui.add(data, ui.text(status, 14, if (error != null && !syncing) Signal.MISSED.ink else Palette.secondary), 6)
            ui.add(data, ui.button(if (syncing) "받는 중…" else "지금 업데이트 확인") { syncData() }, 12)
        } else {
            ui.add(data, ui.text("공식 사이트에서 파일을 내려받아 불러오세요.", 14, Palette.secondary), 6)
        }
        if (busy || busLoading) ui.add(data, ui.text("파일 읽는 중…", 14, Palette.secondary), 8)
        dataError?.let { ui.add(data, ui.text(it, 14, Signal.MISSED.ink), 8) }
        busDataError?.let { ui.add(data, ui.text(it, 14, Signal.MISSED.ink), 8) }

        // 파일을 직접 불러오는 칸은 평소에 접어 둔다. 서버 주소가 없을 때만 처음부터 펼친다.
        if (server) {
            val toggle = ui.row()
            toggle.addView(ui.chip(if (showFiles) "파일 직접 불러오기 ▴" else "파일 직접 불러오기 ▾", showFiles) {
                showFiles = !showFiles
                render()
            })
            ui.add(data, toggle, 12)
        }
        if (showFiles || !server) {
            for (type in RailFile.entries) {
                val head = ui.row()
                head.addView(ui.text(type.label, 14, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
                head.addView(if (storage.exists(type)) ui.tag("등록됨") else ui.tag("미등록", Palette.raised, Palette.secondary))
                ui.add(data, head, 16)
                val actions = ui.row()
                actions.addView(ui.chip("공식 사이트") { open(type.url) })
                actions.addView(ui.chip("불러오기") { pickCsv(type) }, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = ui.dp(8) })
                ui.add(data, actions, 6)
            }
            val coordinates = ui.row()
            coordinates.addView(ui.chip("서울교통공사 1~8호선 좌표 CSV") {
                open("https://www.data.go.kr/data/15099316/fileData.do")
            })
            ui.add(data, coordinates, 16)
        }
        ui.add(body, data, 12)
    }

    private fun chooseServiceDay() {
        val options = listOf("요일 자동") + ServiceDay.entries.map(ServiceDay::label)
        AlertDialog.Builder(this).setTitle("운행 유형")
            .setItems(options.toTypedArray()) { _, index ->
                val editor = settings.edit()
                if (index == 0) editor.remove("serviceDay").remove("serviceDayAt")
                else editor.putString("serviceDay", ServiceDay.entries[index - 1].name)
                    .putLong("serviceDayAt", RailClock.at(now()).midnight)
                editor.apply()
                refreshPlan()
                if (showingSettings) render()
            }.show()
    }

    /** 직접 고른 운행 유형. 고른 운행일에만 적용해, 공휴일에 바꾸고 잊어도 다음 날은 요일대로 계산한다. */
    private fun manualServiceDay(clock: RailClock): ServiceDay? {
        if (settings.getLong("serviceDayAt", 0L) != clock.midnight) return null
        return settings.getString("serviceDay", null)?.let { runCatching { ServiceDay.valueOf(it) }.getOrNull() }
    }

    private fun chooseStation(forHome: Boolean) {
        val router = planner ?: return showMessage("먼저 지하철 시간표 CSV를 불러오세요.")
        val options = router.stations.groupBy(Station::place).values.map { group ->
            val lines = group.map(Station::line).distinct().joinToString(" · ")
            // 이수·총신대입구처럼 노선마다 이름이 다른 역은 어느 이름으로 검색해도 찾을 수 있게 함께 적는다.
            StationChoice(group[0].place, group.map(Station::name).distinct().joinToString("·"), lines)
        }
        val field = EditText(this).apply {
            hint = if (forHome && router.hasPoints) "역 이름 또는 도로명 주소" else "역 이름"
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val box = ui.column().apply {
            setPadding(ui.dp(20), ui.dp(6), ui.dp(20), 0)
            ui.add(this, field)
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(if (forHome) "집 근처 역 찾기" else "출발역 찾기")
            .setView(box)
            .setNegativeButton("취소", null)
            .setPositiveButton("검색", null)
        val dialog = builder.create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val query = field.text.toString().trim()
            val normalized = stationName(query).removeSuffix("역").ifEmpty { stationName(query) }
            val choices = options.filter {
                it.key.contains(normalized) || it.label.replace(" ", "").contains(normalized)
            }.sortedByDescending { it.key == normalized }
            if (choices.isNotEmpty()) {
                dialog.dismiss()
                chooseResult(choices, forHome)
            } else if (forHome && router.hasPoints && query.isNotBlank()) {
                dialog.dismiss()
                geocodeHome(query, router)
            } else {
                field.error = "일치하는 역이 없습니다."
            }
        }
    }

    private data class StationChoice(val key: String, val label: String, val lines: String)

    private fun chooseResult(
        options: List<StationChoice>, forHome: Boolean, address: String? = null, point: Point? = null
    ) {
        AlertDialog.Builder(this).setTitle(if (forHome) "집 근처 역 선택" else "출발역 선택")
            .setItems(options.map { it.label + " · " + it.lines }.toTypedArray()) { _, chosen ->
                val station = options[chosen]
                if (forHome) {
                    // 주소로 등록하면 그 좌표를 버스 하차 정류장 찾기에 쓴다. 역으로 등록하면 역 좌표를 쓴다.
                    val editor = settings.edit().putString("homeStation", station.key)
                        .putString("homeLabel", address ?: station.label)
                    if (point != null) {
                        editor.putString("homeLat", point.latitude.toString())
                            .putString("homeLon", point.longitude.toString())
                    } else editor.remove("homeLat").remove("homeLon")
                    editor.apply()
                    if (origin == null && planner?.hasPoints == true) useCurrentLocation()
                } else {
                    origin = station.key
                    locationManager.removeUpdates(this)
                }
                refreshPlan()
            }.setNegativeButton("취소", null).show()
    }

    @Suppress("DEPRECATION")
    private fun geocodeHome(address: String, router: RailPlanner) {
        if (!Geocoder.isPresent()) return showMessage("이 기기에서는 역 이름으로 검색해 주세요.")
        showMessage("주소 주변 역을 찾는 중입니다.")
        executor.execute {
            val point = runCatching {
                Geocoder(this, Locale.KOREAN)
                    .getFromLocationName(address, 1, 37.0, 126.3, 38.3, 128.0)
                    ?.firstOrNull()?.let { Point(it.latitude, it.longitude) }
            }.getOrNull()
            val nearby = point?.let { router.nearby(it) }.orEmpty().groupBy { it.station.place }.values.map { group ->
                val station = group[0].station
                StationChoice(station.place, group.map { it.station.name }.distinct().joinToString("·"),
                    group.joinToString(" · ") { it.station.line })
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (nearby.isEmpty()) showMessage("주소 주변 역을 찾을 수 없습니다. 역 이름으로 검색해 주세요.")
                else chooseResult(nearby, true, address, point)
            }
        }
    }

    private fun useCurrentLocation() {
        origin = null
        val fine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) {
            locationPermission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        } else {
            watchLocation()
            refreshPlan()
        }
    }

    private fun pickCsv(type: RailFile) {
        if (busy || busLoading || syncing) return
        selectedFile = type
        csvPicker.launch(arrayOf("text/*", "application/csv", "application/vnd.ms-excel", "application/octet-stream",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "application/zip"))
    }

    private fun startLive(showMessage: Boolean) {
        if (pendingNotificationPermission) return
        val display = currentDisplay() ?: return
        val target = liveTarget(display) ?: return
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            if (showMessage) requestNotifications()
            return
        }
        if (publishLive(display, target)) {
            live = true
            liveShown = target
            liveSuppressed = false
            render()
            if (showMessage && target.walk != null) askExactAlarm()
        } else if (showMessage) showMessage("시스템 설정에서 막차신호등 알림을 허용해 주세요.")
    }

    // Android 12+에서는 정확한 알람 권한이 없으면 '걷기 → 뛰기' 전환 알람이 십여 분 늦게 울릴 수 있다.
    private fun askExactAlarm() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (getSystemService(AlarmManager::class.java).canScheduleExactAlarms()) return
        if (settings.getBoolean("exactAlarmNeverAsk", false)) return
        AlertDialog.Builder(this)
            .setTitle("잠금화면 전환 시각")
            .setMessage("걷기 마감이 지나면 잠금화면 알림이 '뛰기' 기준으로 바뀝니다. " +
                "제시간에 바뀌려면 '알람 및 리마인더' 권한이 필요해요. 허용하지 않으면 몇 분 늦게 바뀔 수 있어요.")
            .setPositiveButton("허용하러 가기") { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")))
                } catch (_: android.content.ActivityNotFoundException) {
                    showMessage("설정에서 '알람 및 리마인더'를 허용해 주세요.")
                }
            }
            .setNegativeButton("나중에", null)
            .setNeutralButton("다시 묻지 않기") { _, _ ->
                settings.edit().putBoolean("exactAlarmNeverAsk", true).apply()
            }
            .show()
    }

    private fun requestNotifications() {
        if (pendingNotificationPermission) return
        pendingNotificationPermission = true
        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun publishLive(display: Display, target: LiveTarget): Boolean {
        val trip = display.trip ?: return false
        val route = trip.lines.joinToString(" → ") + " · " + settings.getString("homeLabel", "집")
        // 알림은 실제 시계로 세므로 앱 시계 차이만큼 옮겨서 넘긴다. 알림에 적는 시각은 앱 시계 기준으로 보여준다.
        val offset = target.offset
        return DeadlineNotification.show(this, target.walk?.minus(offset), target.run - offset, route, offset)
    }

    private fun endLive() {
        live = false
        liveShown = null
        DeadlineNotification.cancel(this)
    }

    private fun showMessage(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private fun open(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: android.content.ActivityNotFoundException) {
            showMessage("공식 사이트를 열 브라우저가 없습니다.")
        }
    }

    private fun minutes(seconds: Int) = (seconds + 59) / 60

    private fun clockText(seconds: Int): String {
        val prefix = if (seconds >= 86_400) "익일 " else ""
        val display = Math.floorMod(seconds, 86_400)
        return prefix + String.format(Locale.ROOT, "%02d:%02d", display / 3_600, display / 60 % 60)
    }
}


/** "다른 방법"에 보여줄 경로 수. */
private const val OTHERS = 4

/** 플랜 B 택시 앱(카카오 T). AndroidManifest의 queries에도 적어야 설치 여부를 알 수 있다. */
private const val TAXI_APP = "com.kakao.taxi"

/** '다른 방법' 경로의 첫 버스 실시간 도착을 새로 받는 간격(큰 카드 경로는 1분마다). */
private const val OTHERS_REFRESH = 3 * 60_000L

/** 받지 못한 버스 정보를 다시 부르는 간격. */
private const val RETRY_FAILED = 10 * 60_000L

/** 버스 막차 시간표·실시간 도착. 화면 회전·다크모드로 화면이 다시 만들어져도 다시 받지 않게 앱 프로세스에 둔다. */
private object BusSession {
    var schedules: Map<String, RouteSchedule> = emptyMap()
    var scheduleDay = 0L
    var realtime: Map<String, BusArrival> = emptyMap()
    var realtimeAt = 0L
}
