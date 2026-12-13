package com.kidsee.app.service

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.kidsee.app.KidSeeApp
import com.kidsee.app.MainActivity
import com.kidsee.core.ui.R
import timber.log.Timber

/**
 * Permanent Foreground Service for Child device.
 * Ensures the device remains 100% online, alive in RAM, and receptive to parent commands,
 * live screen streaming, and intercom audio even when backgrounded, after reboot, or with screen off.
 */
class KidSeeChildService : Service() {

    companion object {
        const val ACTION_START = "com.kidsee.app.START_CHILD_SERVICE"
        const val ACTION_STOP = "com.kidsee.app.STOP_CHILD_SERVICE"
        const val CHANNEL_ID = "kidsee_child_persistent_channel"
        const val NOTIFICATION_ID = 1002

        @Volatile
        var isRunning = false
            private set

        fun start(context: Context) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, KidSeeChildService::class.java).apply {
                action = ACTION_START
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appCtx.startForegroundService(intent)
                } else {
                    appCtx.startService(intent)
                }
                ChildKeepAliveWorker.schedule(appCtx)
            } catch (e: Exception) {
                Timber.e(e, "Failed to startForegroundService for KidSeeChildService, using WorkManager fallback")
                ChildKeepAliveWorker.schedule(appCtx)
                ChildKeepAliveWorker.triggerImmediate(appCtx)
                try {
                    (appCtx as? KidSeeApp)?.stateManager?.startChildServices()
                } catch (_: Exception) {}
            }
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, KidSeeChildService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                appCtx.stopService(intent)
            } catch (_: Exception) {}
            ChildKeepAliveWorker.cancel(appCtx)
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var isExplicitlyStopped = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        acquireLocks()
        Timber.d("KidSeeChildService created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            isExplicitlyStopped = true
            isRunning = false
            stopSelf()
            return START_NOT_STICKY
        }
        isExplicitlyStopped = false

        val notification = buildForegroundNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } catch (e: Exception) {
                Timber.w(e, "Failed combined FGS type, falling back to SPECIAL_USE")
                try {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    )
                } catch (e2: Exception) {
                    Timber.e(e2, "Failed SPECIAL_USE FGS type, using default startForeground")
                    startForeground(NOTIFICATION_ID, notification)
                }
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        isRunning = true

        // Ensure state manager services and LAN discovery server are active
        try {
            val app = application as? KidSeeApp
            app?.stateManager?.startChildServices()
        } catch (e: Exception) {
            Timber.e(e, "Error starting child services from KidSeeChildService")
        }

        Timber.d("KidSeeChildService running in foreground (START_STICKY)")
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        Timber.d("KidSeeChildService onTaskRemoved, scheduling auto-revival")
        if (!isExplicitlyStopped) {
            scheduleRestart()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        releaseLocks()
        Timber.d("KidSeeChildService destroyed (explicit=$isExplicitlyStopped)")
        if (!isExplicitlyStopped) {
            scheduleRestart()
        }
    }

    private fun scheduleRestart() {
        try {
            val restartIntent = Intent(applicationContext, BootReceiver::class.java).apply {
                action = BootReceiver.ACTION_RESTART_SERVICE
            }
            val pendingIntent = PendingIntent.getBroadcast(
                applicationContext,
                1001,
                restartIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val alarmManager = getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            val triggerAt = System.currentTimeMillis() + 1500L

            if (alarmManager != null) {
                when {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                        if (alarmManager.canScheduleExactAlarms()) {
                            alarmManager.setExactAndAllowWhileIdle(
                                AlarmManager.RTC_WAKEUP,
                                triggerAt,
                                pendingIntent
                            )
                        } else {
                            // Safe permission-free wakeup on Android 12-16
                            alarmManager.setAndAllowWhileIdle(
                                AlarmManager.RTC_WAKEUP,
                                triggerAt,
                                pendingIntent
                            )
                        }
                    }
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.M -> {
                        alarmManager.setExactAndAllowWhileIdle(
                            AlarmManager.RTC_WAKEUP,
                            triggerAt,
                            pendingIntent
                        )
                    }
                    else -> {
                        alarmManager.set(
                            AlarmManager.RTC_WAKEUP,
                            triggerAt,
                            pendingIntent
                        )
                    }
                }
            }
            ChildKeepAliveWorker.triggerImmediate(applicationContext)
            Timber.d("Scheduled automatic resurrection of KidSeeChildService via AlarmManager & WorkManager")
        } catch (e: Exception) {
            Timber.e(e, "Error scheduling KidSeeChildService restart")
            ChildKeepAliveWorker.triggerImmediate(applicationContext)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireLocks() {
        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = powerManager?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "KidSee::ChildServiceWakeLock"
            )?.apply {
                setReferenceCounted(false)
                acquire(24 * 60 * 60 * 1000L) // 24 hours max safeguard
            }

            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wifiManager?.createWifiLock(
                WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                "KidSee::ChildServiceWifiLock"
            )?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Timber.w(e, "Could not acquire wake/wifi locks")
        }
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
            wakeLock = null
            if (wifiLock?.isHeld == true) wifiLock?.release()
            wifiLock = null
        } catch (e: Exception) {
            Timber.w(e, "Error releasing wake/wifi locks")
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.child_persistent_service_channel),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.child_persistent_service_desc)
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun buildForegroundNotification(): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.child_persistent_notification_text))
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }
}
