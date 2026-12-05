package com.joker.fake.location.utils

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 进程级的「一次性小任务」执行器。
 *
 * 原来三处各自 `Thread(...).start()`：
 * - [com.joker.fake.location.service.MockStateStore.cleanStaleTestProviders]（清残留 provider）
 * - `MockCleanupReceiver`（看门狗清理）
 * - `FakeApplication`（补齐并推送默认开关）
 *
 * 裸线程的问题不是性能，而是**不可控**：没有名字（除了我们手动起的）、无法观测排队、
 * 两个清理任务可能并发跑（一个删到一半另一个又删）。单线程 + 守护线程之后：
 * 顺序执行天然互斥，且不阻止进程退出。
 *
 * @author Joker
 * @since 2026-12-02
 */
object BackgroundExecutors {

    /**
     * 顺序执行的一次性任务线程（不在主线程、不是无限队列的分发者）
     */
    private val single: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "background-once").apply { isDaemon = true }
    }

    /**
     * 提交一个后台任务；任务内部异常自行捕获（这里不做兜底，避免把错误吞掉）
     */
    @JvmStatic
    fun execute(task: Runnable) {
        single.execute(task)
    }
}
