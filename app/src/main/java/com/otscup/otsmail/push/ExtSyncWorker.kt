package com.otscup.otsmail.push

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.otscup.otsmail.BuildConfig
import com.otscup.otsmail.data.Api
import com.otscup.otsmail.data.ExtMailStore
import com.otscup.otsmail.data.ExtSync
import com.otscup.otsmail.data.ExtSyncError
import com.otscup.otsmail.data.MailCache
import com.otscup.otsmail.data.Session
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

/**
 * 第三方邮箱后台同步：WorkManager 周期兜底。
 *
 * 支持 IMAP IDLE 的账户仍由 [ExtIdleService] 即时唤醒；不支持 IDLE 的服务器
 * 不再在常驻服务里每 15 分钟轮询，改由这个周期任务在「有网」时拉取。
 * 唯一任务名 + KEEP：重复调用不会叠加排队。
 */
object ExtBackgroundSync {
    private const val PERIODIC = "otsmail-ext-sync-periodic"
    private const val ONCE = "otsmail-ext-sync-once"

    fun schedule(context: Context) {
        if (BuildConfig.DEMO) return
        val app = context.applicationContext
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val periodic = PeriodicWorkRequestBuilder<ExtSyncWorker>(15, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        runCatching {
            WorkManager.getInstance(app).enqueueUniquePeriodicWork(
                PERIODIC,
                ExistingPeriodicWorkPolicy.KEEP,
                periodic,
            )
        }
    }

    /** 手动刷新/绑定账户后补一次立即同步；已有任务在跑就沿用，不重复排。 */
    fun syncNow(context: Context) {
        if (BuildConfig.DEMO) return
        val app = context.applicationContext
        val request = OneTimeWorkRequestBuilder<ExtSyncWorker>()
            .setConstraints(
                Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        runCatching {
            WorkManager.getInstance(app).enqueueUniqueWork(ONCE, ExistingWorkPolicy.KEEP, request)
        }
    }

    fun cancel(context: Context) {
        val app = context.applicationContext
        runCatching {
            WorkManager.getInstance(app).cancelUniqueWork(PERIODIC)
            WorkManager.getInstance(app).cancelUniqueWork(ONCE)
        }
    }
}

class ExtSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (BuildConfig.DEMO) return Result.success()
        val app = applicationContext
        // WorkManager 可能在独立进程/冷进程启动：先把会话与本地库恢复到静态入口
        runCatching { Session(app).apply() }
        if (Api.token.isEmpty() || Api.base.isEmpty()) return Result.success()
        MailCache.init(app)
        ExtMailStore.init(app)
        return try {
            val report = ExtSync.runOnce(app)
            if (report.retryable) Result.retry() else Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val reason = ExtSyncError.reason(e)
            Log.w(TAG, "第三方邮箱同步失败：$reason", e)
            // 只有可重试的失败才交给 WorkManager 退避；永久性错误直接失败并记录原因，
            // 避免鉴权失效/账户被删这类问题无限指数退避
            if (ExtSync.isRetryable(e)) {
                Result.retry()
            } else {
                Result.failure(workDataOf(KEY_FAILURE to reason))
            }
        }
    }

    private companion object {
        const val TAG = "ExtSyncWorker"
        /** 永久性失败的原因，随 WorkInfo 输出，便于排查 */
        const val KEY_FAILURE = "failure_reason"
    }
}
