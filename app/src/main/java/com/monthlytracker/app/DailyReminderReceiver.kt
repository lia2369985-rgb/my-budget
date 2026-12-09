package com.monthlytracker.app

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import java.util.Calendar

class DailyReminderReceiver : BroadcastReceiver() {

    companion object {
        const val KEY_DAILY_REMINDER = "daily_reminder_enabled"
        const val CHANNEL_ID = "daily_reminder_channel"
        const val NOTIF_ID = 20268
        private const val REQ_CODE = 20269

        fun isEnabled(context: Context): Boolean {
            return context.getSharedPreferences(PaymentNotificationService.PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_DAILY_REMINDER, false)
        }

        fun setEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PaymentNotificationService.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_DAILY_REMINDER, enabled).apply()
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, DailyReminderReceiver::class.java)
            val pi = PendingIntent.getBroadcast(
                context, REQ_CODE, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            if (!enabled) {
                try { am.cancel(pi) } catch (_: Throwable) {}
                return
            }
            val cal = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, 21)
                set(Calendar.MINUTE, 30)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
                if (timeInMillis <= System.currentTimeMillis()) {
                    add(Calendar.DAY_OF_YEAR, 1)
                }
            }
            try {
                am.setInexactRepeating(
                    AlarmManager.RTC_WAKEUP,
                    cal.timeInMillis,
                    AlarmManager.INTERVAL_DAY,
                    pi
                )
            } catch (_: Throwable) {
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (!isEnabled(context)) return
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "每日记账轻提醒",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "每晚 21:30 轻提醒核对今日现金或红包收支"
                }
                nm.createNotificationChannel(ch)
            }
            val openIntent = Intent(context, MainActivity::class.java).apply {
                action = BudgetWidgetProvider.ACTION_OPEN_ADD_MODAL
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val pi = PendingIntent.getActivity(
                context, NOTIF_ID, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("晚间记账小提醒")
                .setContentText("今天有漏记的现金、红包或转账吗？点此 3 秒补录")
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setContentIntent(pi)
                .build()
            nm.notify(NOTIF_ID, notification)
        } catch (_: Throwable) {
        }
    }
}
