package io.github.guilhermetonin.youauto

import android.os.Handler
import android.os.Looper
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Process-wide bounded executors to avoid spawning unbounded raw threads and repeatedly creating
 * main-looper Handlers. Daemon threads never block process or JVM test shutdown.
 */
internal object AppExecutors {
    private const val IO_THREADS = 2
    private const val IO_QUEUE_CAPACITY = 32
    private val threadIndex = AtomicInteger(1)

    val io: ExecutorService = ThreadPoolExecutor(
        IO_THREADS,
        IO_THREADS,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(IO_QUEUE_CAPACITY),
        ThreadFactory { runnable ->
            Thread(runnable, "youauto-io-${threadIndex.getAndIncrement()}").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY - 1
            }
        },
        ThreadPoolExecutor.AbortPolicy(),
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    val mainExecutor: Executor = Executor { runnable -> postMain(runnable) }

    fun postMain(runnable: Runnable) {
        if (Looper.myLooper() == Looper.getMainLooper()) runnable.run()
        else mainHandler.post(runnable)
    }

    /** Submits [task] to the bounded I/O pool; invokes [onRejected] instead of throwing when saturated. */
    fun executeIo(onRejected: (() -> Unit)? = null, task: () -> Unit): Boolean = try {
        io.execute(task)
        true
    } catch (_: RejectedExecutionException) {
        onRejected?.invoke()
        false
    }
}
