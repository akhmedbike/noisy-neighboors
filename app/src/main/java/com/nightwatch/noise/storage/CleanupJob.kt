package com.nightwatch.noise.storage

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log
import com.nightwatch.noise.App
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class CleanupJob : JobService() {
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val graph = App.graph(this)
        val settings = graph.settings.state.value
        if (settings.cleanupIntervalDays == 0) return false
        work = graph.appScope.launch(Dispatchers.Main) {
            val retry = withContext(Dispatchers.IO) {
                runCatching {
                    graph.storage.deleteExpired(settings.retentionDays) {
                        val current = graph.settings.state.value
                        isActive && current.cleanupIntervalDays != 0 && current.retentionDays == settings.retentionDays
                    }
                    graph.hub.storage.value = graph.storage.usage(graph.settings.state.value.storageLimit)
                }.onFailure { Log.e("NightWatch", "Archive cleanup failed", it) }.isFailure
            }
            jobFinished(params, retry)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        return true
    }

    companion object {
        private const val ID = 105

        fun schedule(context: Context, days: Int) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            val pending = scheduler.getPendingJob(ID)
            if (days == 0) {
                if (pending != null) scheduler.cancel(ID)
                return
            }
            val interval = TimeUnit.DAYS.toMillis(days.toLong())
            if (pending?.intervalMillis == interval) return
            val job = JobInfo.Builder(ID, ComponentName(context, CleanupJob::class.java))
                .setPeriodic(interval, TimeUnit.MINUTES.toMillis(30))
                .setPersisted(true)
                .build()
            if (scheduler.schedule(job) == JobScheduler.RESULT_FAILURE) {
                Log.e("NightWatch", "Could not schedule archive cleanup")
            }
        }
    }
}
