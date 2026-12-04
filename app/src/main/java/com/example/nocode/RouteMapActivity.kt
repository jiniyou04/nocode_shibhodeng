package com.example.nocode

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.kakao.vectormap.KakaoMap
import com.kakao.vectormap.KakaoMapReadyCallback
import com.kakao.vectormap.KakaoMapSdk
import com.kakao.vectormap.LatLng
import com.kakao.vectormap.MapAuthException
import com.kakao.vectormap.MapGravity
import com.kakao.vectormap.MapLifeCycleCallback
import com.kakao.vectormap.MapTimeoutException
import com.kakao.vectormap.MapView
import com.kakao.vectormap.camera.CameraUpdateFactory
import com.kakao.vectormap.label.LabelOptions
import com.kakao.vectormap.label.LabelStyle
import com.kakao.vectormap.label.LabelStyles
import com.kakao.vectormap.label.LabelTextBuilder
import com.kakao.vectormap.label.LabelTextStyle
import com.kakao.vectormap.route.RouteLineOptions
import com.kakao.vectormap.route.RouteLineSegment
import com.kakao.vectormap.route.RouteLineStyle
import com.kakao.vectormap.route.RouteLineStyles

/** 서울 도시철도 노선 색과 서울 버스 유형 색. 어디에도 해당하지 않으면 앱 강조색으로 그린다. */
internal object LineColors {
    private val colors = mapOf(
        "1호선" to 0xFF0052A4.toInt(), "2호선" to 0xFF00A84D.toInt(), "3호선" to 0xFFEF7C1C.toInt(),
        "4호선" to 0xFF00A5DE.toInt(), "5호선" to 0xFF996CAC.toInt(), "6호선" to 0xFFCD7C2F.toInt(),
        "7호선" to 0xFF747F00.toInt(), "8호선" to 0xFFE6186C.toInt(), "9호선" to 0xFFBDB092.toInt()
    )
    private const val TRUNK = 0xFF3D5BAB.toInt()    // 간선(파랑)
    private const val BRANCH = 0xFF5BB025.toInt()   // 지선·마을(초록)
    private const val EXPRESS = 0xFFE60012.toInt()  // 광역(빨강)
    private const val CIRCULAR = 0xFFF2B70A.toInt() // 순환(노랑)

    fun of(line: String): Int = colors[line] ?: if (line.endsWith("호선")) Palette.accent else bus(line)

    /**
     * 서울 버스 색. 도착정보 API의 노선 유형([type])을 우선 쓰고, 모르면 번호로 짐작한다.
     * (040·8146처럼 번호만으로는 유형을 알 수 없는 노선이 있다.)
     */
    fun bus(name: String, type: Int? = null): Int = when {
        type == 2 || type == 4 -> BRANCH
        type == 5 -> CIRCULAR
        type == 6 -> EXPRESS
        type != null -> TRUNK
        name.any { it in '가'..'힣' } -> BRANCH
        Regex("9\\d{3}.*").matches(name) -> EXPRESS
        Regex("\\d{4}.*").matches(name) -> BRANCH
        else -> TRUNK
    }
}

class RouteMapActivity : AppCompatActivity() {
    private var mapView: MapView? = null
    private lateinit var status: TextView
    private lateinit var header: LinearLayout
    private var bottomInset = 0
    private var authFailed = false

    companion object {
        private const val SKETCH = "sketch"

        fun open(context: Context, sketch: RouteSketch) {
            context.startActivity(Intent(context, RouteMapActivity::class.java).putExtra(SKETCH, sketch))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val sketch = readSketch() ?: return finish()
        val ui = MakchaUi(this)
        val root = FrameLayout(this).apply { setBackgroundColor(Palette.background) }
        setContentView(root)

        header = ui.column().apply {
            background = ui.shape(Palette.surface, 18, Palette.border)
            setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(12))
        }
        val top = ui.row()
        top.addView(ui.button("← 돌아가기") { finish() })
        top.addView(ui.text("막차 경로", 18, bold = true).apply { setPadding(ui.dp(12), 0, 0, 0) },
            LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(top)
        ui.add(header, ui.text(sketch.summary, 14, Palette.secondary), 8)
        ui.add(header, legend(ui, sketch), 8)

        status = ui.text("지도를 불러오는 중…", 14, Palette.primary).apply {
            background = ui.shape(Palette.surface, 14, Palette.border)
            setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12))
        }

        val headerParams = FrameLayout.LayoutParams(-1, -2, Gravity.TOP)
        val statusParams = FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            headerParams.setMargins(bars.left + ui.dp(12), bars.top + ui.dp(8), bars.right + ui.dp(12), 0)
            statusParams.setMargins(bars.left + ui.dp(12), 0, bars.right + ui.dp(12), bars.bottom + ui.dp(12))
            header.layoutParams = headerParams
            status.layoutParams = statusParams
            bottomInset = bars.bottom
            insets
        }

        val key = BuildConfig.KAKAO_NATIVE_APP_KEY
        if (key.isBlank()) {
            status.text = "카카오맵 키가 없습니다. local.properties에 KAKAO_NATIVE_APP_KEY를 넣고 다시 빌드하세요."
        } else {
            KakaoMapSdk.init(applicationContext, key)
            val map = MapView(this)
            root.addView(map, FrameLayout.LayoutParams(-1, -1))
            mapView = map
            start(map, sketch)
        }
        root.addView(header, headerParams)
        root.addView(status, statusParams)
    }

    override fun onResume() {
        super.onResume()
        mapView?.resume()
    }

    override fun onPause() {
        mapView?.pause()
        super.onPause()
    }

    override fun onDestroy() {
        mapView?.finish()
        super.onDestroy()
    }

    private fun start(map: MapView, sketch: RouteSketch) {
        val first = sketch.allPoints.first()
        map.start(object : MapLifeCycleCallback() {
            override fun onMapDestroy() = Unit

            override fun onMapError(error: Exception) {
                runOnUiThread {
                    // 인증 실패 뒤에 따라오는 타임아웃 등이 해결 방법이 담긴 인증 안내를 덮지 않게 한다.
                    if (authFailed && error !is MapAuthException) return@runOnUiThread
                    authFailed = authFailed || error is MapAuthException
                    status.visibility = View.VISIBLE
                    status.text = explain(error)
                }
            }
        }, object : KakaoMapReadyCallback() {
            override fun getPosition(): LatLng = LatLng.from(first.latitude, first.longitude)
            override fun getZoomLevel(): Int = 13

            override fun onMapReady(kakaoMap: KakaoMap) {
                draw(kakaoMap, sketch)
                runOnUiThread { status.visibility = View.GONE }
            }
        })
    }

    private fun draw(map: KakaoMap, sketch: RouteSketch) {
        val density = resources.displayMetrics.density
        // 위쪽 안내 카드와 아래 내비게이션 바를 뺀 영역에 경로를 맞추고, 카카오 로고도 바 위로 올린다.
        map.setPadding(0, header.bottom, 0, bottomInset)
        map.routeLineManager?.layer?.let { layer ->
            // 도보 구간을 먼저 그려 탑승 구간 아래에 깔리게 한다.
            for (leg in sketch.legs.sortedBy { !it.walk }) {
                val style = if (leg.walk) RouteLineStyle.from(4 * density, Color.rgb(140, 150, 165), 1.5f * density, Color.WHITE)
                else RouteLineStyle.from(7 * density, leg.color ?: LineColors.of(leg.line), 2 * density, Color.WHITE)
                val points = leg.points.map { LatLng.from(it.latitude, it.longitude) }
                layer.addRouteLine(RouteLineOptions.from(RouteLineSegment.from(points, RouteLineStyles.from(style))))
            }
        }
        // 현재 위치는 보통 승차역 바로 옆이라 이름이 겹친다. 두 이름을 서로 반대쪽(위/아래)에 적는다.
        val start = sketch.pins.firstOrNull { it.kind == PinKind.START }
        val board = sketch.pins.firstOrNull { it.kind == PinKind.BOARD }
        val startBelow = start == null || board == null || start.point.latitude <= board.point.latitude
        // 버스는 하차 정류장과 집이 가까워 같은 문제가 생긴다. 도착 바로 앞 핀과 도착 핀도 위/아래로 나눈다.
        val arrive = sketch.pins.indexOfLast { it.kind == PinKind.ARRIVE }
        val alight = sketch.pins.getOrNull(arrive - 1)?.takeIf { it.kind == PinKind.TRANSFER }
        val homeBelow = alight == null || sketch.pins[arrive].point.latitude <= alight.point.latitude
        map.labelManager?.layer?.let { layer ->
            for ((index, pin) in sketch.pins.withIndex()) {
                val gravity = when {
                    pin.kind == PinKind.START -> if (startBelow) MapGravity.BOTTOM else MapGravity.TOP
                    pin.kind == PinKind.BOARD -> if (startBelow) MapGravity.TOP else MapGravity.BOTTOM
                    alight != null && index == arrive -> if (homeBelow) MapGravity.BOTTOM else MapGravity.TOP
                    alight != null && index == arrive - 1 -> if (homeBelow) MapGravity.TOP else MapGravity.BOTTOM
                    else -> MapGravity.BOTTOM
                }
                val color = when (pin.kind) {
                    PinKind.START -> Color.rgb(66, 133, 244)
                    PinKind.ARRIVE -> Color.rgb(229, 57, 53)
                    else -> pin.color ?: LineColors.of(pin.line)
                }
                val style = LabelStyle.from(dot(color, (if (pin.kind == PinKind.START) 16 else 14) * density))
                    .setApplyDpScale(false)
                    .setAnchorPoint(0.5f, 0.5f)
                    .setTextGravity(gravity)
                    .setTextStyles(LabelTextStyle.from((13 * density).toInt(), Color.rgb(20, 24, 32), (3 * density).toInt(), Color.WHITE))
                layer.addLabel(LabelOptions.from(LatLng.from(pin.point.latitude, pin.point.longitude))
                    .setStyles(LabelStyles.from(style))
                    .setTexts(LabelTextBuilder().setTexts(pin.title)))
            }
        }
        val all = sketch.allPoints.map { LatLng.from(it.latitude, it.longitude) }.toTypedArray()
        if (all.size >= 2) map.moveCamera(CameraUpdateFactory.fitMapPoints(all, (72 * density).toInt()))
    }

    private fun dot(color: Int, size: Float): Bitmap {
        val px = size.toInt().coerceAtLeast(8)
        val bitmap = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = Color.WHITE
        canvas.drawCircle(px / 2f, px / 2f, px / 2f, paint)
        paint.color = color
        canvas.drawCircle(px / 2f, px / 2f, px / 2f - px * 0.18f, paint)
        return bitmap
    }

    private fun legend(ui: MakchaUi, sketch: RouteSketch): View {
        val row = ui.row()
        val lines = sketch.legs.filterNot(RouteLeg::walk).distinctBy(RouteLeg::line)
        for ((index, leg) in lines.withIndex()) {
            row.addView(ui.text(leg.line, 12, Color.WHITE, true).apply {
                background = ui.shape(leg.color ?: LineColors.of(leg.line), 8)
                setPadding(ui.dp(8), ui.dp(3), ui.dp(8), ui.dp(3))
            }, LinearLayout.LayoutParams(-2, -2).apply { if (index > 0) leftMargin = ui.dp(6) })
        }
        if (sketch.legs.any(RouteLeg::walk)) {
            row.addView(ui.text("회색 · 도보", 12, Palette.secondary), LinearLayout.LayoutParams(-2, -2).apply {
                leftMargin = ui.dp(10)
            })
        }
        return row
    }

    private fun explain(error: Exception): String {
        if (error is MapTimeoutException) {
            return "지도를 그리는 데 너무 오래 걸려 멈췄어요. 그래픽 성능이 낮은 환경(에뮬레이터 등)에서 생길 수 있어요."
        }
        val code = (error as? MapAuthException)?.errorCode
        val hash = runCatching { KakaoMapSdk.INSTANCE.hashKey }.getOrNull().orEmpty()
        return when (code) {
            401, MapAuthException.APP_KEY_INVALID_ERROR ->
                "카카오맵 인증에 실패했어요 ($code). 카카오 개발자 콘솔의 Android 플랫폼에 " +
                    "패키지명 $packageName 과 키 해시 $hash 를 등록했는지 확인하세요."
            403 -> "카카오맵 사용 권한이 없어요 (403). 콘솔의 [카카오맵] 사용 설정을 켜 주세요."
            MapAuthException.CONNECT_ERROR, MapAuthException.CONNECT_TIMEOUT_EXCEPTION,
            MapAuthException.SOCKET_TIMEOUT_EXCEPTION, MapAuthException.CONNECT_INITIATE_FAILURE ->
                "지도를 받아오지 못했어요. 인터넷 연결을 확인해 주세요."
            else -> "지도를 표시하지 못했어요 (${code ?: error.javaClass.simpleName}). ${error.message.orEmpty()}"
        }
    }

    private fun readSketch(): RouteSketch? =
        if (Build.VERSION.SDK_INT >= 33) intent.getSerializableExtra(SKETCH, RouteSketch::class.java)
        else @Suppress("DEPRECATION") (intent.getSerializableExtra(SKETCH) as? RouteSketch)
}
