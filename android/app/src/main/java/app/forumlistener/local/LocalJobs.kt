package app.forumlistener.local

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
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.forumlistener.ListenerApp
import app.forumlistener.MainActivity
import app.forumlistener.R
import app.forumlistener.data.JobNotifications
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * Runs phone-only jobs one at a time, like the server's worker thread. While jobs are queued or
 * running, [LocalJobService] keeps the app alive in the foreground (with a notification that
 * shows the progress), so a digest finishes with the screen off.
 */
class LocalJobs(private val context: Context, private val store: LocalStore, private val runner: () -> LocalJobRunner) {
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "local-jobs").apply { isDaemon = true } }
    /** The job running now, for the notification. */
    val current = AtomicReference<String?>(null)
    @Volatile var onFinished: (JobRow) -> Unit = {}
    /** Tests run queued jobs with [runQueuedNow] instead. */
    @Volatile var paused = false

    /** Starts work on queued jobs (called whenever one is queued, and when the app starts). */
    fun wake() {
        if (paused || store.listJobs(activeOnly = true).none { it.status == "queued" }) return
        try {
            ContextCompat.startForegroundService(context, Intent(context, LocalJobService::class.java))
        } catch (e: Exception) {
            // Android doesn't let a background app start a foreground service: run while the process lives.
            submit {}
        }
    }

    /** Runs queued jobs until none are left, then [done] (on the jobs thread). */
    fun submit(done: () -> Unit) {
        executor.execute {
            try {
                drain()
            } finally {
                done()
            }
        }
    }

    /** Runs the queued jobs on this thread (tests). */
    fun runQueuedNow() = drain()

    private fun drain() {
        while (true) {
            val job = store.claimNextJob() ?: return
            current.set(job.id)
            try {
                runner().run(job)
            } finally {
                current.set(null)
                store.flush()
            }
            store.getJob(job.id)?.let { onFinished(it) }
        }
    }

    /** Asks the running job to stop (Android's time limit for background work was reached). */
    fun stopRunning() {
        current.get()?.let { store.requestCancel(it) }
    }
}

/** Keeps the process in the foreground while phone-only jobs run. */
class LocalJobService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private val ticker = android.os.Handler(android.os.Looper.getMainLooper())
    private val update = object : Runnable {
        override fun run() {
            notifyProgress()
            ticker.postDelayed(this, UPDATE_MS)
        }
    }

    private val container get() = (application as ListenerApp).container

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel(this)
        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "forumlistener:local-jobs")
            .apply { setReferenceCounted(false) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(null), type)
        wakeLock?.acquire(WAKE_LOCK_MAX_MS)
        ticker.removeCallbacks(update)
        ticker.post(update)
        val local = container.local
        local.jobs.submit {
            ticker.post {
                // Stops only if no newer start came in (that one runs its own drain).
                if (stopSelfResult(startId)) {
                    ticker.removeCallbacks(update)
                    wakeLock?.let { if (it.isHeld) it.release() }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android limits background data work to a few hours a day: stop the job (it can be retried).
        container.local.jobs.stopRunning()
        stopSelf()
    }

    override fun onDestroy() {
        ticker.removeCallbacks(update)
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    private fun notifyProgress() {
        val local = container.local
        val job = local.jobs.current.get()?.let { local.store.getJob(it) }
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(job))
    }

    private fun notification(job: JobRow?): Notification {
        val title = job?.let { jobTitle(container.local.store, it) }?.ifBlank { null }
        val route = job?.let { "job:${it.id}" }
        val intent = Intent(this, MainActivity::class.java)
            .setAction(Intent.ACTION_VIEW)
            .apply { if (route != null) putExtra(MainActivity.EXTRA_ROUTE, route) }
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pending = PendingIntent.getActivity(this, NOTIFICATION_ID, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL_WORK)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(if (job?.kind == "audio") "Recording an episode" else "Making a digest")
            .setContentText(listOfNotNull(title, job?.message?.ifBlank { null }).joinToString(" · ").ifEmpty { "Starting…" })
            .setProgress(100, ((job?.progress ?: 0.0) * 100).toInt(), job == null)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(pending)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    companion object {
        const val CHANNEL_WORK = "work"
        private const val NOTIFICATION_ID = 4101
        private const val UPDATE_MS = 2000L
        private const val WAKE_LOCK_MAX_MS = 3 * 60 * 60 * 1000L

        fun createChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CHANNEL_WORK, "Digests being made", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shown while this phone makes a digest or records an episode."
                },
            )
        }
    }
}

/** Posts "ready" (or "couldn't finish") when a phone-only job ends while the app is in the background. */
internal fun notifyFinished(context: Context, store: LocalStore, job: JobRow) {
    val app = context.applicationContext as? ListenerApp ?: return
    if (app.inForeground) return
    JobNotifications.finished(context, jobPayload(store, job, withTitle = true))
}
