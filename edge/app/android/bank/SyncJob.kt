// The bank's app while it is closed (ADR-016; src-tauri/src/background.rs does the work): Android starts this job when the
// phone has a network, after the app was left and about every quarter of an hour. It says what waits as a notification.
package dev.difme.background

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlin.concurrent.thread
import org.json.JSONObject

class SyncJob : JobService() {
  private external fun sync(dir: String): String
  private external fun stop()

  override fun onStartJob(job: JobParameters): Boolean {
    thread(name = "difme-sync") {
      val again = try {
        System.loadLibrary("difme_edge_app_lib")
        val found = JSONObject(sync(applicationInfo.dataDir))
        if (found.has("error")) throw IllegalStateException(found.getString("error"))
        val notices = found.getJSONArray("notices")
        for (i in 0 until notices.length()) notices.getJSONObject(i).let { show(it.getString("title"), it.getString("message")) }
        val pending = found.getInt("pending")
        Log.i(TAG, "synced: $pending waiting, ${notices.length()} notices")
        pending > 0
      } catch (e: Throwable) {
        Log.w(TAG, "not synced: ${e.message}")
        true
      }
      jobFinished(job, again && job.jobId == SOON)  // the regular one comes round by itself
    }
    return true
  }

  override fun onStopJob(job: JobParameters): Boolean {
    try { stop() } catch (_: UnsatisfiedLinkError) { /* it had not begun */ }
    return true
  }

  private fun show(title: String, text: String) {
    if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
    val all = getSystemService(NotificationManager::class.java)
    if (Build.VERSION.SDK_INT >= 26) all.createNotificationChannel(NotificationChannel(CHANNEL, "From your bank", NotificationManager.IMPORTANCE_HIGH))
    val open = packageManager.getLaunchIntentForPackage(packageName)?.let { PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE) }
    all.notify((title + text).hashCode(), NotificationCompat.Builder(this, CHANNEL).setSmallIcon(applicationInfo.icon)
      .setContentTitle(title).setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
      .setPriority(NotificationCompat.PRIORITY_HIGH).setContentIntent(open).setAutoCancel(true).build())
  }

  companion object {
    private const val TAG = "DifmeSync"
    private const val CHANNEL = "bank"
    private const val SOON = 1601
    private const val REGULAR = 1602

    /** The app was left: what waits goes out as soon as there is a network, and from now on regularly. */
    fun plan(context: Context) {
      val jobs = context.getSystemService(JobScheduler::class.java)
      val me = ComponentName(context, SyncJob::class.java)
      jobs.schedule(JobInfo.Builder(SOON, me).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL).build())
      if (jobs.getPendingJob(REGULAR) == null) {
        jobs.schedule(JobInfo.Builder(REGULAR, me).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPeriodic(15 * 60_000L).setPersisted(true).build())
      }
    }
  }
}
