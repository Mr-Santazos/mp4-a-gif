package io.github.mrsantazos.mp4agif

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log

/**
 * Mantiene la app y el wifi en marcha mientras hay algo en la tele: el vídeo sale del móvil, así que si se duerme, se corta.
 * Su notificación lleva los mandos.
 */
class CastService : Service() {
    private var power: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Cast.init(this)
        startForeground(ID, notification(this), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        service = this
        if (power == null) {
            power = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mp4agif:tele").apply { acquire(MAX_MS) }
            @Suppress("DEPRECATION") // el modo que lo sustituye solo funciona con la pantalla encendida
            wifi = getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "mp4agif:tele").apply { acquire() }
        }
        intent?.action?.let(Cast::control)
        update()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (service === this) service = null
        power?.takeIf { it.isHeld }?.release()
        wifi?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "CastService"
        private const val ID = 3
        private const val CHANNEL = "tele"
        private const val MAX_MS = 12 * 3600 * 1000L

        private val main = Handler(Looper.getMainLooper())
        private var service: CastService? = null

        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, CastService::class.java))
            } catch (e: IllegalStateException) {
                Log.w(TAG, "empezar", e)
            }
        }

        /** Pone al día la notificación, o la quita si ya no hay nada en la tele. */
        fun update() {
            main.removeCallbacks(refresh)
            main.post(refresh)
        }

        private val refresh = Runnable {
            val running = service ?: return@Runnable
            if (Cast.player.state().phase == CastPlayer.Phase.OFF) {
                service = null
                running.stopSelf()
            } else {
                running.getSystemService(NotificationManager::class.java).notify(ID, notification(running))
            }
        }

        private fun notification(context: Context): Notification {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.cast_channel), NotificationManager.IMPORTANCE_LOW)
            )
            val state = Cast.player.state()
            val name = state.device?.name.orEmpty()
            val connecting = state.phase == CastPlayer.Phase.CONNECTING || state.phase == CastPlayer.Phase.OFF
            fun action(icon: Int, text: Int, action: String) = Notification.Action.Builder(
                Icon.createWithResource(context, icon), context.getString(text), PendingIntent.getService(
                    context, 0, Intent(context, CastService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE
                )
            ).build()
            val builder = Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(if (connecting) context.getString(R.string.cast_connecting, name) else state.item?.title)
                .setContentText(if (connecting) null else context.getString(R.string.cast_on, name, state.index + 1, state.total))
                .setContentIntent(PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
                .setCategory(Notification.CATEGORY_TRANSPORT).setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
            // solo caben tres, y con la lista andando sola lo que más hace falta es pausar, saltar y parar
            if (state.phase == CastPlayer.Phase.PAUSED) builder.addAction(action(android.R.drawable.ic_media_play, R.string.cast_resume, "resume"))
            else builder.addAction(action(android.R.drawable.ic_media_pause, R.string.cast_pause, "pause"))
            builder.addAction(action(android.R.drawable.ic_media_next, R.string.cast_next, "next"))
            builder.addAction(action(android.R.drawable.ic_menu_close_clear_cancel, R.string.cast_stop, "stop"))
            return builder.build()
        }
    }
}
