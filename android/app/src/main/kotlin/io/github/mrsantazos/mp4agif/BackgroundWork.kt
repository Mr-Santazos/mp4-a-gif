package io.github.mrsantazos.mp4agif

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log

/**
 * Mantiene la app en marcha mientras convierte o descarga, aunque se cambie de aplicación o se apague la pantalla:
 * sin un servicio en primer plano, Android la congela. A cambio, exige enseñar una notificación.
 */
class BackgroundWork : Service() {
    private var lock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        startForeground(RUNNING, notification(this), type)
        synchronized(tasks) {
            service = this
            if (tasks.isEmpty()) stopSelf()
            else if (lock == null) {
                lock = getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mp4agif:trabajo").apply { acquire(MAX_MS) }
            }
        }
        return START_NOT_STICKY
    }

    /** Android 15 limita las horas de trabajo en segundo plano al día. La conversión sigue si la app está delante. */
    override fun onTimeout(startId: Int, fgsType: Int) = stopSelf()

    override fun onDestroy() {
        synchronized(tasks) { if (service === this) service = null }
        lock?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    companion object {
        private const val RUNNING = 1
        private const val FINISHED = 2
        private const val MAX_MS = 6 * 3600 * 1000L

        private class Task(val title: String, var progress: Double? = null)

        private val tasks = LinkedHashMap<String, Task>()
        private var service: BackgroundWork? = null
        private var updated = 0L

        /** Si la app está a la vista no hace falta avisar de que ha terminado. */
        @Volatile var appVisible = false

        fun begin(context: Context, key: String, title: String) {
            synchronized(tasks) { tasks[key] = Task(title) }
            context.getSystemService(NotificationManager::class.java).cancel(FINISHED)
            try {
                context.startForegroundService(Intent(context, BackgroundWork::class.java))
            } catch (e: IllegalStateException) {
                // Android no deja empezar con la app oculta: el trabajo sigue al volver a ella
                Log.w("BackgroundWork", "begin", e)
            }
        }

        fun progress(context: Context, key: String, progress: Double) {
            synchronized(tasks) {
                val task = tasks[key] ?: return
                task.progress = progress
                val now = SystemClock.elapsedRealtime()
                if (service == null || now - updated < 1000) return
                updated = now
                context.getSystemService(NotificationManager::class.java).notify(RUNNING, notification(context))
            }
        }

        /** result: lo que se avisa si la app no está a la vista, o null para no avisar. */
        fun end(context: Context, key: String, result: String?) {
            synchronized(tasks) {
                if (tasks.remove(key) == null) return
                // si el servicio aún no ha arrancado, se para él solo al ver que no queda trabajo
                if (tasks.isEmpty()) service?.stopSelf()
            }
            if (result != null && !appVisible) {
                context.getSystemService(NotificationManager::class.java)
                    .notify(FINISHED, base(context, FINISHED_CHANNEL).setContentTitle(result).setAutoCancel(true).build())
            }
        }

        private const val RUNNING_CHANNEL = "trabajo"
        private const val FINISHED_CHANNEL = "terminado"

        private fun notification(context: Context): Notification = synchronized(tasks) {
            val task = tasks.values.firstOrNull()
            val percent = task?.progress?.let { (it * 100).toInt() }
            base(context, RUNNING_CHANNEL)
                .setContentTitle(task?.title ?: context.getString(R.string.app_name))
                .setContentText(percent?.let { "$it %" })
                .setProgress(100, percent ?: 0, percent == null)
                .setOngoing(true).setOnlyAlertOnce(true).build()
        }

        private fun base(context: Context, channel: String): Notification.Builder {
            context.getSystemService(NotificationManager::class.java).createNotificationChannels(
                listOf(
                    NotificationChannel(RUNNING_CHANNEL, context.getString(R.string.channel_running), NotificationManager.IMPORTANCE_LOW),
                    NotificationChannel(FINISHED_CHANNEL, context.getString(R.string.channel_finished), NotificationManager.IMPORTANCE_DEFAULT),
                )
            )
            val open = Intent(context, MainActivity::class.java)
            return Notification.Builder(context, channel).setSmallIcon(R.drawable.ic_notification)
                .setContentIntent(PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE))
        }
    }
}
