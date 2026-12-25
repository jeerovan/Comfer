package com.jeerovan.comfer

import android.app.job.JobParameters
import android.app.job.JobService

/** Jobs owned by this service are independent of WorkManager's startup reconciliation. */
class QuotaFixtureService : JobService() {
    override fun onStartJob(params: JobParameters) = false
    override fun onStopJob(params: JobParameters) = false
}
