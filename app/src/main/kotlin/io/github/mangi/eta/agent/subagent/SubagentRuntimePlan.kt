package io.github.mangi.eta.agent.subagent

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRunController
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal data class SubagentRuntimePlan(
    val routingActive: Boolean,
    val groupId: String?,
    val maxConcurrent: Int,
    val maxAttempts: Int,
    val candidates: List<Candidate>,
) {
    data class Candidate(val modelId: String?, val config: AgentModelClient.ModelConfig)
}

/** Shared by all parent runs in the runtime process. A permit covers the entire child task. */
internal object SubagentConcurrency {
    private val lock = ReentrantLock()
    private val permitReleased = lock.newCondition()
    private var running = 0

    fun <T> withPermit(limit: Int, controller: AgentRunController, block: () -> T): T {
        while (true) {
            controller.throwIfCancelled()
            val acquired = lock.withLock {
                if (running < limit) {
                    running += 1
                    true
                } else {
                    permitReleased.await(100L, TimeUnit.MILLISECONDS)
                    false
                }
            }
            if (acquired) break
        }
        try {
            controller.throwIfCancelled()
            return block()
        } finally {
            lock.withLock {
                running -= 1
                permitReleased.signalAll()
            }
        }
    }
}
