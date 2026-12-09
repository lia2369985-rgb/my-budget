package com.monthlytracker.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.RemoteViews

class BudgetWidgetProvider : AppWidgetProvider() {

    companion object {
        const val ACTION_OPEN_ADD_MODAL = "com.monthlytracker.app.OPEN_ADD_MODAL"
        const val KEY_WIDGET_ENABLED = "widget_enabled"
        const val KEY_WIDGET_MONTH = "widget_month_label"
        const val KEY_WIDGET_SPENT = "widget_month_spent"
        const val KEY_WIDGET_REMAIN = "widget_month_remain"
        const val KEY_WIDGET_TODAY = "widget_today_spent"

        fun isEnabled(context: Context): Boolean {
            return context.getSharedPreferences(PaymentNotificationService.PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_WIDGET_ENABLED, false)
        }

        fun setEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PaymentNotificationService.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_WIDGET_ENABLED, enabled).apply()
            updateAllWidgets(context)
        }

        fun saveSummaryAndRefresh(
            context: Context,
            monthLabel: String,
            spentStr: String,
            remainStr: String,
            todayStr: String
        ) {
            val prefs = context.getSharedPreferences(PaymentNotificationService.PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putString(KEY_WIDGET_MONTH, monthLabel)
                .putString(KEY_WIDGET_SPENT, spentStr)
                .putString(KEY_WIDGET_REMAIN, remainStr)
                .putString(KEY_WIDGET_TODAY, todayStr)
                .apply()
            if (prefs.getBoolean(KEY_WIDGET_ENABLED, false)) {
                updateAllWidgets(context)
            }
        }

        fun updateAllWidgets(context: Context) {
            try {
                val mgr = AppWidgetManager.getInstance(context)
                val comp = ComponentName(context, BudgetWidgetProvider::class.java)
                val ids = mgr.getAppWidgetIds(comp)
                if (ids.isEmpty()) return
                for (id in ids) {
                    updateOneWidget(context, mgr, id)
                }
            } catch (_: Throwable) {
            }
        }

        fun requestPinWidget(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
            return try {
                val mgr = AppWidgetManager.getInstance(context)
                if (!mgr.isRequestPinAppWidgetSupported) return false
                val comp = ComponentName(context, BudgetWidgetProvider::class.java)
                mgr.requestPinAppWidget(comp, null, null)
            } catch (_: Throwable) {
                false
            }
        }

        private fun updateOneWidget(context: Context, mgr: AppWidgetManager, widgetId: Int) {
            val prefs = context.getSharedPreferences(PaymentNotificationService.PREFS_NAME, Context.MODE_PRIVATE)
            val enabled = prefs.getBoolean(KEY_WIDGET_ENABLED, false)
            val views = RemoteViews(context.packageName, R.layout.widget_budget)

            if (!enabled) {
                views.setTextViewText(R.id.widgetMonthTitle, "月度记账本 · 小组件未开启")
                views.setTextViewText(R.id.widgetSpentAmount, "已暂停同步")
                views.setTextViewText(R.id.widgetRemainText, "请在 App 设置中开启桌面小组件")
                views.setTextViewText(R.id.widgetTodayText, "")
            } else {
                val month = prefs.getString(KEY_WIDGET_MONTH, "本月") ?: "本月"
                val spent = prefs.getString(KEY_WIDGET_SPENT, "¥0.00") ?: "¥0.00"
                val remain = prefs.getString(KEY_WIDGET_REMAIN, "剩余预算 ¥0.00") ?: "剩余预算 ¥0.00"
                val today = prefs.getString(KEY_WIDGET_TODAY, "今日 ¥0.00") ?: "今日 ¥0.00"
                views.setTextViewText(R.id.widgetMonthTitle, "$month · 已花")
                views.setTextViewText(R.id.widgetSpentAmount, spent)
                views.setTextViewText(R.id.widgetRemainText, remain)
                views.setTextViewText(R.id.widgetTodayText, today)
            }

            val openAppIntent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val openAppPi = PendingIntent.getActivity(
                context, 2001, openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widgetRoot, openAppPi)

            val addIntent = Intent(context, MainActivity::class.java).apply {
                action = ACTION_OPEN_ADD_MODAL
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val addPi = PendingIntent.getActivity(
                context, 2002, addIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widgetAddBtn, addPi)

            mgr.updateAppWidget(widgetId, views)
        }
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            updateOneWidget(context, appWidgetManager, id)
        }
    }
}
