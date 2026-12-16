package top.yuxingyizhou.reader

import android.app.job.*
import android.content.ComponentName
import android.os.PersistableBundle
import kotlinx.coroutines.*

private const val FEEDS_JOB = 801

internal fun scheduleFeeds(db: LocalLibrary) {
    val scheduler = db.context.getSystemService(JobScheduler::class.java)
    if (!db.prefs.getBoolean("auto",false)) {
        scheduler.cancel(FEEDS_JOB)
        return
    }
    scheduler.schedule(JobInfo.Builder(FEEDS_JOB,ComponentName(db.context,FeedService::class.java))
        .setExtras(PersistableBundle().apply { putString("owner",db.owner) })
        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
        .setPeriodic(60*60*1000L).build())
}

class FeedService : JobService() {
    private var job: Job? = null
    override fun onStartJob(params: JobParameters): Boolean {
        val owner=params.extras.getString("owner") ?: return false
        job=CoroutineScope(Dispatchers.IO).launch {
            try {
                LocalLibrary(applicationContext,owner).use { db ->
                    if (getSystemService(android.net.ConnectivityManager::class.java).let {
                        it.getNetworkCapabilities(it.activeNetwork)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                    } == true) for (s in db.rss.sources().filterNot { it.paused }) {
                        ensureActive()
                        if (!db.prefs.getBoolean("auto",false)) break
                        runCatching { db.rss.feed(checkNotNull(s.url),true,null) }
                    }
                }
            } finally { if (isActive) jobFinished(params,false) }
        }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean { job?.cancel();return false }
}
