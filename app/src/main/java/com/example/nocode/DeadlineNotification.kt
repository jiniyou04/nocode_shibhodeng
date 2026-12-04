package com.example.nocode

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object DeadlineNotification {
    private const val CHANNEL = "last_train_countdown"
    private const val PREFERENCES = "last_train"
    private const val ID = 100
    private const val RUN = "deadline"
    private const val WALK = "walkDeadline"
    private const val ROUTE = "route"
    private const val OFFSET = "offset"

    /** 잠금화면 카운트다운 단계. 걷기 데드라인이 지나면 알림이 뛰기 데드라인('위험')으로 넘어간다. */
    enum class Stage { WALK, WARNING, RUN, DONE }

    fun stage(now: Long, walk: Long?, run: Long): Stage = when {
        run <= now -> Stage.DONE
        walk == null -> Stage.RUN
        walk > now -> Stage.WALK
        else -> Stage.WARNING
    }

    /**
     * [walk]가 null이면 처음부터 뛰기 기준으로 센다. [walk]·[run]은 실제 시계 기준 시각.
     * [offset]은 앱 시계 - 실제 시계(기준 시각을 골랐을 때)로, 알림에 적는 시각을 앱 시계에 맞추는 데만 쓴다.
     */
    fun show(context: Context, walk: Long?, run: Long, route: String, offset: Long = 0L): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled() || run <= System.currentTimeMillis()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL, "막차 출발 카운트다운", NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                setSound(null, null)
                enableVibration(false)
            }
            manager.createNotificationChannel(channel)
            if (manager.getNotificationChannel(CHANNEL).importance == NotificationManager.IMPORTANCE_NONE) {
                return false
            }
        }
        val editor = preferences(context).edit().putLong(RUN, run).putString(ROUTE, route).putLong(OFFSET, offset)
        if (walk != null) editor.putLong(WALK, walk) else editor.remove(WALK)
        editor.apply()
        return post(context)
    }

    /** 알람이 울렸을 때 다음 단계로 바꾸거나, 뛰기 데드라인까지 지났으면 내린다. */
    fun refresh(context: Context) {
        post(context)
    }

    fun cancel(context: Context) {
        context.getSystemService(AlarmManager::class.java).cancel(alarmIntent(context))
        context.getSystemService(NotificationManager::class.java).cancel(ID)
        preferences(context).edit().remove(RUN).remove(WALK).remove(ROUTE).remove(OFFSET).apply()
    }

    fun isActive(context: Context): Boolean =
        preferences(context).getLong(RUN, 0) > System.currentTimeMillis()

    private fun post(context: Context): Boolean {
        val saved = preferences(context)
        val run = saved.getLong(RUN, 0)
        val walk = if (saved.contains(WALK)) saved.getLong(WALK, 0) else null
        val route = saved.getString(ROUTE, null).orEmpty()
        val offset = saved.getLong(OFFSET, 0L)
        val now = System.currentTimeMillis()
        val stage = stage(now, walk, run)
        if (stage == Stage.DONE) {
            cancel(context)
            return false
        }
        val deadline = if (stage == Stage.WALK && walk != null) walk else run
        val title = when (stage) {
            Stage.WALK -> "막차 출발까지 · 보통 걸음"
            Stage.WARNING -> "위험 · 지금 뛰어야 탈 수 있어요"
            else -> "막차 출발까지 · 빠르게 뛰기"
        }
        // 알람이 늦게 울려도 뛰기 마감 시각은 보이도록 본문에 함께 적는다.
        val text = if (stage == Stage.WALK) "$route · 뛰면 ${clock(run + offset)}까지" else route
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        context.getSystemService(NotificationManager::class.java).notify(ID, NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_train_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setWhen(deadline)
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            .setTimeoutAfter((run - now).coerceAtLeast(1L))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_train_notification)
                .setContentTitle(title)
                .setWhen(deadline)
                .setUsesChronometer(true)
                .setChronometerCountDown(true)
                .build())
            .setContentIntent(open)
            .build())
        schedule(context, deadline)
        return true
    }

    private fun schedule(context: Context, at: Long) {
        val timer = context.getSystemService(AlarmManager::class.java)
        val intent = alarmIntent(context)
        val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || timer.canScheduleExactAlarms()
        try {
            if (exact) timer.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
            else timer.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
        } catch (_: SecurityException) {
            timer.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
        }
    }

    private fun clock(time: Long): String =
        SimpleDateFormat("HH:mm", Locale.KOREA).apply { timeZone = RailClock.seoul }.format(Date(time))

    private fun preferences(context: Context) =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    private fun alarmIntent(context: Context) = PendingIntent.getBroadcast(
        context, ID, Intent(context, DeadlineReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
}

class DeadlineReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        DeadlineNotification.refresh(context)
    }
}
