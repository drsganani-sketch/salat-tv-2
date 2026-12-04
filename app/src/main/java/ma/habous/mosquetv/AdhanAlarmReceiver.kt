package ma.habous.mosquetv

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import org.json.JSONObject
import java.util.Calendar

class AdhanAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        @Suppress("DEPRECATION")
        val wakeLock = powerManager.newWakeLock(
            PowerManager.FULL_WAKE_LOCK
                or PowerManager.ACQUIRE_CAUSES_WAKEUP
                or PowerManager.ON_AFTER_RELEASE,
            "ma.habous.mosquetv:AdhanWakeLock"
        )
        wakeLock.acquire(15_000L)

        // Launch Mosque Prayer App to foreground (triggers HDMI-CEC wake on compatible TVs)
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK
                    or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    or Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            putExtra("TRIGGER_ADHAN", true)
            putExtra("PRAYER_KEY", intent.getStringExtra("PRAYER_KEY") ?: "")
        }
        context.startActivity(launchIntent)
    }

    companion object {
        fun scheduleAllFromJson(context: Context, scheduleJson: String) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val root = JSONObject(scheduleJson)
            if (!root.optBoolean("wakeTvOnAdhan", true)) return

            val alarms = root.optJSONArray("alarms") ?: return
            val nowMs = System.currentTimeMillis()

            for (i in 0 until alarms.length()) {
                val item = alarms.getJSONObject(i)
                val wakeSeconds = item.getInt("wakeSeconds")
                val prayerKey = item.getString("prayer")

                val cal = Calendar.getInstance().apply {
                    set(Calendar.HOUR_OF_DAY, wakeSeconds / 3600)
                    set(Calendar.MINUTE, (wakeSeconds % 3600) / 60)
                    set(Calendar.SECOND, wakeSeconds % 60)
                    set(Calendar.MILLISECOND, 0)
                }
                if (cal.timeInMillis <= nowMs) continue

                val intent = Intent(context, AdhanAlarmReceiver::class.java).apply {
                    putExtra("PRAYER_KEY", prayerKey)
                }
                val pi = PendingIntent.getBroadcast(
                    context,
                    1000 + i,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, cal.timeInMillis, pi)
                } else {
                    alarmManager.setExact(AlarmManager.RTC_WAKEUP, cal.timeInMillis, pi)
                }
            }
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val prefs = context.getSharedPreferences("morocco_adhan_prefs", Context.MODE_PRIVATE)
        val savedJson = prefs.getString("last_schedule_json", null) ?: return
        AdhanAlarmReceiver.scheduleAllFromJson(context, savedJson)
    }
}
