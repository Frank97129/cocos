package com.cocos.sdk

import android.os.Handler
import android.os.SystemClock
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal class SdkIo(private val main: Handler) {
    private val worker = ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS, LinkedBlockingQueue()) { action ->
        Thread(action, "CocosSdk-IO")
    }

    private class Callbacks<Value>(
        val progress: (Int) -> Unit,
        val result: (Result<Value>) -> Unit
    )

    fun <Value> submit(
        code: GameErrorCode,
        callback: (Result<Value>) -> Unit,
        progress: (Int) -> Unit = {},
        operation: (GameTask, (Int) -> Unit) -> Value
    ): GameTask {
        val task = GameTask()
        val callbacks = AtomicReference<Callbacks<Value>?>(Callbacks(progress, callback))
        val work = Runnable {
            if (task.cancelled) return@Runnable
            val result = try {
                Result.success(operation(task) { percent ->
                    if (!task.cancelled) main.postAtTime({
                        if (!task.cancelled) callbacks.get()?.progress?.invoke(percent)
                    }, task, SystemClock.uptimeMillis())
                })
            } catch (error: Exception) {
                Result.failure(error.asGameError(code))
            } catch (error: LinkageError) {
                Result.failure(error.asGameError(code))
            }
            if (!task.cancelled) main.postAtTime({
                task.cleanup.set(null)
                val target = callbacks.getAndSet(null)
                if (!task.cancelled) target?.result?.invoke(result)
            }, task, SystemClock.uptimeMillis())
        }
        task.cleanup.set {
            callbacks.set(null)
            worker.remove(work)
            main.removeCallbacksAndMessages(task)
        }
        worker.execute(work)
        return task
    }
}
