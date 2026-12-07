package com.example.aimpwrapped.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.service.notification.NotificationListenerService
import androidx.core.app.NotificationManagerCompat
import com.example.aimpwrapped.AppLocale

object BackgroundProtectionHelper {

    fun isBatteryOptimizationIgnored(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun isNotificationAccessGranted(context: Context): Boolean {
        return NotificationManagerCompat
            .getEnabledListenerPackages(context)
            .contains(context.packageName)
    }

    fun ensureListenerBound(context: Context) {
        if (!isNotificationAccessGranted(context)) return
        if (!AimpListenerService.isServiceConnected && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching {
                NotificationListenerService.requestRebind(
                    ComponentName(context.applicationContext, AimpListenerService::class.java)
                )
            }
        }
    }

    fun openBatteryOptimizationSettings(context: Context) {
        val pkgUri = Uri.parse("package:${context.packageName}")

        if (!isBatteryOptimizationIgnored(context)) {
            val directIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (tryStartActivity(context, directIntent)) return
        }

        val listIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (tryStartActivity(context, listIntent)) return

        val appDetailsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        tryStartActivity(context, appDetailsIntent)
    }

    private fun tryStartActivity(context: Context, intent: Intent): Boolean {
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun getStatusSummary(context: Context): Pair<String, Boolean> {
        val notifGranted = isNotificationAccessGranted(context)
        val listenerConnected = AimpListenerService.isServiceConnected
        val batteryIgnored = isBatteryOptimizationIgnored(context)

        val listenerLine = when {
            !notifGranted -> AppLocale.tr(
                "• Detector: notification access missing",
                "• Détecteur : accès aux notifications manquant",
                "• Детектор: нет доступа к уведомлениям"
            )
            listenerConnected -> AppLocale.tr(
                "• Detector: active in background",
                "• Détecteur : actif en arrière-plan",
                "• Детектор: активен в фоне"
            )
            else -> AppLocale.tr(
                "• Detector: reconnecting…",
                "• Détecteur : reconnexion en cours…",
                "• Детектор: переподключение…"
            )
        }

        val batteryLine = if (batteryIgnored) {
            AppLocale.tr(
                "• Battery: unrestricted (protected)",
                "• Batterie : sans restriction (protégé)",
                "• Батарея: без ограничений (защищено)"
            )
        } else {
            AppLocale.tr(
                "• Battery: optimized (may sleep in background)",
                "• Batterie : optimisée (risque de mise en veille)",
                "• Батарея: оптимизирована (возможен сон в фоне)"
            )
        }

        return Pair("$listenerLine\n$batteryLine", notifGranted && batteryIgnored)
    }
}