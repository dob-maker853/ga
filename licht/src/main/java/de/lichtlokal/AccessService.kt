package de.lichtlokal

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.ServiceCompat

/**
 * Hält die App am Leben, während eine Lampe kurz Internet bekommt – auch wenn die App dabei in den
 * Hintergrund geht oder der Bildschirm aus ist. Die eigentliche Arbeit läuft im ViewModel; dieser
 * Dienst zeigt nur die (von Android vorgeschriebene) Benachrichtigung und endet, sobald alle
 * Freigaben wieder gesperrt sind.
 */
class AccessService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var startedAt = 0L

    /** Beendet sich selbst, sobald keine Freigabe mehr läuft (spätestens nach 10 min). */
    private val watcher = object : Runnable {
        override fun run() {
            if (AccessRegistry.active.isEmpty() || System.currentTimeMillis() - startedAt > 10 * 60_000L) {
                ServiceCompat.stopForeground(this@AccessService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            } else {
                handler.postDelayed(this, 1000)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        handler.removeCallbacks(watcher)
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: "Lampe wird verbunden …"
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Verbindungsaufbau", NotificationManager.IMPORTANCE_LOW))
        }
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("Licht lokal")
            .setContentText(text)
            .setOngoing(true)
            .build()
        ServiceCompat.startForeground(
            this, 1, n,
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
        // erst *nach* startForeground prüfen, ob noch etwas läuft – so wird nie vor startForeground gestoppt
        startedAt = System.currentTimeMillis()
        handler.removeCallbacks(watcher)
        handler.postDelayed(watcher, 1000)
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL = "verbindungsaufbau"
        private const val EXTRA_TEXT = "text"

        fun start(context: Context, text: String) {
            runCatching {
                context.startForegroundService(Intent(context, AccessService::class.java).putExtra(EXTRA_TEXT, text))
            }
        }

    }
}
