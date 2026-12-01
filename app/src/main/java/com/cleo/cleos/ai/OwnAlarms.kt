package com.cleo.cleos.ai

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.RingtoneManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.cleo.cleos.AlarmRingActivity
import com.cleo.cleos.R
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID

/**
 * Cleos 自己的闹钟：兜底给那些没有能接 SET_ALARM 的时钟 App 的手机（比如纯血鸿蒙上，
 * 系统时钟是鸿蒙原生的，对安卓世界不可见）。用 AlarmManager 的 setAlarmClock 到点响铃，
 * 弹全屏响铃页，不依赖任何别的 App，也不需要 Cleos 在前台。
 */
object OwnAlarms {
    private const val PREFS = "cleos_own_alarms"
    private const val KEY = "alarms"
    private const val CHANNEL = "cleos_alarm_ring"
    private const val NOTIFY_ID = 9301
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    data class OwnAlarm(
        val id: String,
        val hour: Int,
        val minute: Int,
        val label: String = "",
        /** Calendar days: SUNDAY=1..SATURDAY=7; empty = one-off. */
        val days: List<Int> = emptyList(),
        /** epoch millis of the next ring. */
        val next: Long = 0,
        /** true = timer, one-off, counted from seconds. */
        val timer: Boolean = false,
    )

    fun find(context: Context, id: String?): OwnAlarm? =
        id?.let { want -> load(context).firstOrNull { it.id == want } }

    /** 设置页的闹钟列表。 */
    fun list(context: Context): List<OwnAlarm> = load(context)

    /** 删掉一个闹钟或计时器（设置页用）。 */
    fun remove(context: Context, id: String) {
        val list = load(context)
        val a = list.firstOrNull { it.id == id } ?: return
        save(context, list.filterNot { it.id == id })
        manager(context)?.let { am -> am.cancel(pending(context, a)) }
        cancelNotify(context)
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun load(context: Context): MutableList<OwnAlarm> = runCatching {
        json.decodeFromString<List<OwnAlarm>>(prefs(context).getString(KEY, "[]") ?: "[]").toMutableList()
    }.getOrDefault(mutableListOf())

    private fun save(context: Context, list: List<OwnAlarm>) {
        prefs(context).edit().putString(KEY, json.encodeToString(list)).apply()
    }

    /** Next ring after [afterMillis] for hour/minute/days, or null when it never rings. */
    fun nextRing(hour: Int, minute: Int, days: List<Int>, afterMillis: Long, zone: ZoneId): Long? {
        val time = LocalTime.of(hour, minute)
        var t = LocalDateTime.ofInstant(Instant.ofEpochMilli(afterMillis), zone).with(time).withSecond(0).withNano(0)
        if (!t.atZone(zone).toInstant().isAfter(Instant.ofEpochMilli(afterMillis))) t = t.plusDays(1)
        if (days.isEmpty()) return t.atZone(zone).toInstant().toEpochMilli()
        // Calendar SUNDAY=1..SATURDAY=7 -> DayOfWeek MONDAY=1..SUNDAY=7.
        val wanted = days.map { DayOfWeek.of(it % 7 + 1) }.toSet()
        repeat(8) {
            if (t.dayOfWeek in wanted) return t.atZone(zone).toInstant().toEpochMilli()
            t = t.plusDays(1)
        }
        return null
    }

    fun scheduleAlarm(context: Context, hour: Int, minute: Int, label: String, days: List<Int>): Boolean {
        val zone = ZoneId.systemDefault()
        val next = nextRing(hour, minute, days, System.currentTimeMillis(), zone) ?: return false
        // Same time+days+label replaces the old one instead of piling up.
        val list = load(context).filterNot {
            !it.timer && it.hour == hour && it.minute == minute && it.days == days && it.label == label
        }.toMutableList()
        val alarm = OwnAlarm(id = UUID.randomUUID().toString(), hour = hour, minute = minute, label = label, days = days, next = next)
        list.add(alarm)
        save(context, list)
        setClock(context, alarm)
        return true
    }

    fun scheduleTimer(context: Context, seconds: Int, label: String): Boolean {
        val at = System.currentTimeMillis() + seconds * 1000L
        val alarm = OwnAlarm(id = UUID.randomUUID().toString(), hour = 0, minute = 0, label = label, next = at, timer = true)
        val list = load(context).also { it.add(alarm) }
        save(context, list)
        setClock(context, alarm)
        return true
    }

    fun snooze(context: Context, id: String, minutes: Int = 10) {
        val list = load(context)
        val i = list.indexOfFirst { it.id == id }
        cancelNotify(context)
        if (i < 0) return
        val snoozed = list[i].copy(next = System.currentTimeMillis() + minutes * 60_000L)
        list[i] = snoozed
        save(context, list)
        setClock(context, snoozed)
    }

    /** Stop ringing: one-off alarms and timers are removed, repeating ones wait for their next day. */
    fun dismiss(context: Context, id: String) {
        val list = load(context)
        val a = list.firstOrNull { it.id == id }
        cancelNotify(context)
        if (a == null) return
        if (a.days.isEmpty()) {
            save(context, list.filterNot { it.id == id })
        } else {
            val zone = ZoneId.systemDefault()
            val next = nextRing(a.hour, a.minute, a.days, System.currentTimeMillis(), zone)
            save(context, list.map { if (it.id == id) it.copy(next = next ?: 0) else it })
            if (next != null) setClock(context, a.copy(next = next))
        }
    }

    /** After boot or clock change: drop what is gone, reschedule the rest. */
    fun restore(context: Context) {
        val zone = ZoneId.systemDefault()
        val now = System.currentTimeMillis()
        val updated = load(context).mapNotNull { a ->
            when {
                a.timer -> a.takeIf { it.next > now }
                else -> nextRing(a.hour, a.minute, a.days, now, zone)?.let { a.copy(next = it) }
            }
        }
        save(context, updated)
        updated.forEach { setClock(context, it) }
    }

    /** The alarm rang: show it, and repeating ones schedule their next day. */
    fun onRing(context: Context, id: String) {
        val list = load(context)
        val a = list.firstOrNull { it.id == id } ?: return
        notify(context, a)
        if (a.days.isNotEmpty()) {
            val zone = ZoneId.systemDefault()
            val next = nextRing(a.hour, a.minute, a.days, System.currentTimeMillis(), zone)
            if (next != null) {
                save(context, list.map { if (it.id == id) it.copy(next = next) else it })
                setClock(context, a.copy(next = next))
            }
        }
    }

    private fun manager(context: Context) = context.getSystemService(AlarmManager::class.java)

    private fun pending(context: Context, a: OwnAlarm): PendingIntent = PendingIntent.getBroadcast(
        context, a.id.hashCode(),
        Intent(context, AlarmReceiver::class.java).setAction(AlarmReceiver.ACTION_RING).putExtra("id", a.id),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun setClock(context: Context, a: OwnAlarm) {
        val am = manager(context) ?: return
        val pi = pending(context, a)
        am.cancel(pi)
        if (a.next <= System.currentTimeMillis()) return
        val show = PendingIntent.getActivity(context, 9302,
            Intent(context, AlarmRingActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        try {
            if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
                am.setAlarmClock(AlarmManager.AlarmClockInfo(a.next, show), pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, a.next, pi)
            }
        } catch (_: SecurityException) {
            runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, a.next, pi) }
        }
    }

    private fun cancelNotify(context: Context) {
        runCatching { NotificationManagerCompat.from(context).cancel(NOTIFY_ID) }
    }

    private fun notify(context: Context, a: OwnAlarm) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "闹钟", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Cleos 的闹钟和计时器到点响铃"
            setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM), null)
            enableVibration(true)
            setBypassDnd(true)
        })
        val full = PendingIntent.getActivity(context, 9303,
            Intent(context, AlarmRingActivity::class.java).putExtra("id", a.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getBroadcast(context, 9304,
            Intent(context, AlarmReceiver::class.java).setAction(AlarmReceiver.ACTION_STOP).putExtra("id", a.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val snooze = PendingIntent.getBroadcast(context, 9305,
            Intent(context, AlarmReceiver::class.java).setAction(AlarmReceiver.ACTION_SNOOZE).putExtra("id", a.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val title = if (a.timer) "计时器到了" else "闹钟"
        val text = a.label.ifBlank { if (a.timer) "时间到" else "到点了" }
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(title)
            .setContentText(text)
            .setFullScreenIntent(full, true)
            .setContentIntent(full)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .setAutoCancel(false)
            .addAction(0, "贪睡 10 分钟", snooze)
            .addAction(0, "关闭", stop)
        runCatching { NotificationManagerCompat.from(context).notify(NOTIFY_ID, n.build()) }
    }
}

/** Receives the ring, the notification buttons, and boot/clock changes. */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra("id")
        when (intent.action) {
            ACTION_RING -> if (id != null) OwnAlarms.onRing(context, id)
            ACTION_STOP -> OwnAlarms.dismiss(context, id ?: return)
            ACTION_SNOOZE -> OwnAlarms.snooze(context, id ?: return)
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED ->
                OwnAlarms.restore(context)
        }
    }
    companion object {
        const val ACTION_RING = "cleos.alarm.RING"
        const val ACTION_STOP = "cleos.alarm.STOP"
        const val ACTION_SNOOZE = "cleos.alarm.SNOOZE"
    }
}
