package com.skullcane.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Stream downloads run on their own thread (started in [start]), so they never depend on this
 * service. The service only keeps the app alive in the background and shows the notification.
 */
class HlsService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val name = intent?.getStringExtra(EXTRA_NAME) ?: "video"
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW)
        )
        val builder = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(name)
            .setContentText(getString(R.string.hls_starting))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(0, 0, true)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, builder.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, builder.build())
        }

        val service = this
        val gen = ++generation
        val handler = Handler(Looper.getMainLooper())
        handler.post(object : Runnable {
            override fun run() {
                if (gen != generation) return
                builder.setContentTitle(HlsState.name.ifEmpty { name })
                if (HlsState.active) {
                    val total = HlsState.total
                    if (total > 0) {
                        builder.setProgress(total, HlsState.done, false)
                            .setContentText(HlsState.phase + ": " + HlsState.done + " / " + total)
                    } else {
                        builder.setProgress(0, 0, true).setContentText(HlsState.phase)
                    }
                    nm.notify(NOTIF_ID, builder.build())
                    handler.postDelayed(this, 1000L)
                } else {
                    stopForeground(Service.STOP_FOREGROUND_DETACH)
                    val done = NotificationCompat.Builder(service, CHANNEL)
                        .setSmallIcon(android.R.drawable.stat_sys_download_done)
                        .setContentTitle(name)
                        .setContentText(HlsState.lastMessage)
                        .setAutoCancel(true)
                    val failed = HlsState.failedUrl
                    if (failed != null) {
                        val intent = ExternalDownloader.intentFor(failed, HlsState.failedReferer, HlsState.failedUa)
                            .firstOrNull { it.resolveActivity(service.packageManager) != null }
                            ?: ExternalDownloader.intentFor(failed, HlsState.failedReferer, HlsState.failedUa).first()
                        done.addAction(
                            0, getString(R.string.send_to_1dm),
                            PendingIntent.getActivity(service, 1, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                        )
                    }
                    nm.notify(NOTIF_ID, done.build())
                    stopSelf()
                }
            }
        })
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL = "streams"
        private const val NOTIF_ID = 4242
        private const val EXTRA_NAME = "name"

        @Volatile
        private var generation = 0

        /** Set by the browser while it is on screen: (message, stream url, referer, user agent). */
        @Volatile
        var failureListener: ((String, String, String?, String?) -> Unit)? = null

        private fun markFailed(url: String, referer: String?, ua: String?) {
            HlsState.failedUrl = url
            HlsState.failedReferer = referer
            HlsState.failedUa = ua
        }

        fun start(
            ctx: Context,
            url: String,
            referer: String?,
            ua: String?,
            name: String,
            maxHeight: Int = Int.MAX_VALUE
        ) {
            val app = ctx.applicationContext
            val id = java.util.UUID.randomUUID().toString()
            Downloads.submit(app, name) { begin(app, url, referer, ua, name, maxHeight, id) }
        }

        /** Continues an unfinished stream download from where it stopped. */
        fun resume(ctx: Context, s: HlsResume.State) {
            val app = ctx.applicationContext
            Downloads.submit(app, s.name) {
                begin(app, s.playlistUrl, s.referer, s.ua, s.name, s.maxHeight, s.id)
            }
        }

        private fun begin(
            app: Context,
            url: String,
            referer: String?,
            ua: String?,
            name: String,
            maxHeight: Int,
            resumeId: String
        ) {
            HlsState.begin(name)

            // The download itself: plain background thread, independent of the service.
            Thread {
                val message: String = try {
                    val file = Hls.download(app, url, referer, ua, name, maxHeight, resumeId) { _, _ -> }
                    app.getString(R.string.hls_done, file.name) + HlsState.note
                } catch (e: Hls.Unsupported) {
                    if (e.canRetryElsewhere) markFailed(url, referer, ua)
                    e.message ?: app.getString(R.string.hls_failed)
                } catch (e: Throwable) {
                    markFailed(url, referer, ua)
                    app.getString(R.string.hls_failed_why, e.message ?: e.javaClass.simpleName)
                }
                val canResume = HlsResume.load(app, resumeId) != null
                val shown = if (canResume) message + " " + app.getString(R.string.hls_can_resume) else message
                HlsState.finish(shown)
                val retry = HlsState.failedUrl
                Downloads.jobFinished()
                Handler(Looper.getMainLooper()).post {
                    val listener = failureListener
                    if (retry != null && listener != null) {
                        listener(shown, retry, referer, ua)
                    } else {
                        Toast.makeText(app, shown, Toast.LENGTH_LONG).show()
                    }
                }
            }.start()

            // Keep-alive and notification. If this cannot start, the download still runs.
            try {
                ContextCompat.startForegroundService(
                    app,
                    Intent(app, HlsService::class.java).putExtra(EXTRA_NAME, name)
                )
            } catch (e: Exception) {
                // Progress is still shown under Downloads.
            }
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(app, R.string.hls_started, Toast.LENGTH_LONG).show()
            }
        }
    }
}
