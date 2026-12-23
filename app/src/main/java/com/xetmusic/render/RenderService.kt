package com.xetmusic.render

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager

/** Foreground service: render tetap jalan saat layar mati / aplikasi ditutup dari recent apps. */
class RenderService : Service() {
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val cfg = RenderBus.config
        if (cfg == null || RenderBus.running) {
            stopSelf()
            return START_NOT_STICKY
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CH, "Render video", NotificationManager.IMPORTANCE_LOW))
        startForeground(ID, buildNotif("Menyiapkan render…", 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "xetmusic:render")
        wake?.acquire(6 * 60 * 60 * 1000L)

        RenderBus.running = true
        RenderBus.cancel = false
        RenderBus.percent = 0
        RenderBus.text = "Memulai…"
        RenderBus.result = null
        RenderBus.error = null

        val app = applicationContext
        val resume = RenderBus.resume
        RenderBus.resume = false
        Thread({
            var lastNotif = 0L
            val ticker = Thread {
                try {
                    while (RenderBus.running) {
                        val now = System.currentTimeMillis()
                        if (now - lastNotif > 1000) {
                            lastNotif = now
                            nm.notify(ID, buildNotif(RenderBus.text, RenderBus.percent))
                        }
                        Thread.sleep(500)
                    }
                } catch (ignored: InterruptedException) {
                }
            }
            ticker.start()
            try {
                val uri = RenderEngine(app, cfg).run(resume)
                RenderBus.percent = 100
                RenderBus.text = "Selesai. Tersimpan di Movies/XetMusic"
                RenderBus.result = uri
            } catch (c: CancelledException) {
                RenderBus.text = "Dibatalkan"
                RenderBus.error = "Render dibatalkan"
                try { RenderJob.discardOut(app); RenderJob.clear(app) } catch (ignored: Throwable) {}
            } catch (t: Throwable) {
                val top = t.stackTrace.take(3).joinToString("\n") { "  at " + it.className.substringAfterLast('.') + "." + it.methodName + ":" + it.lineNumber }
                RenderBus.error = t.javaClass.simpleName + ": " + (t.message ?: "") + "\n" + top
                RenderBus.text = "Gagal"
                val saved = try { RenderJob.savedFrames(app, cfg.fps) } catch (x: Throwable) { 0 }
                if (saved > 0) {
                    RenderBus.error = RenderBus.error + "\n\nProgres tersimpan sampai ±frame $saved. Buka aplikasi lalu tekan 'Lanjutkan render terputus'."
                } else {
                    try { RenderJob.clear(app) } catch (ignored: Throwable) {}
                }
            } finally {
                RenderBus.running = false
                ticker.interrupt()
                try { wake?.release() } catch (ignored: Exception) {}
                nm.notify(ID, buildNotif(RenderBus.error ?: RenderBus.text, 100, false))
                stopForeground(STOP_FOREGROUND_DETACH)
                stopSelf()
            }
        }, "xet-render").start()
        return START_NOT_STICKY
    }

    private fun buildNotif(text: String, pct: Int, ongoing: Boolean = true): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val b = Notification.Builder(this, CH)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Xet Music Render")
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(ongoing)
        if (ongoing) b.setProgress(100, pct, false)
        return b.build()
    }

    companion object {
        const val CH = "render"
        const val ID = 42
    }
}
