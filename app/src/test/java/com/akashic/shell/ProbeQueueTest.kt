package com.akashic.shell

import org.junit.Test
import java.util.concurrent.FutureTask

class ProbeQueueTest {
    private var now = 1000L
    private val tasks = mutableListOf<Pair<Long, FutureTask<Unit>>>()
    private val queue = ProbeQueue { delay, read ->
        FutureTask<Unit> { read() }.also { tasks.add(now + delay to it) }
    }

    @Test fun quickActionsReplaceOneSettlingSampleAndRefreshCannotPostponeIt() {
        val observed = mutableListOf<Int>()
        queue.request(now, true) { observed.add(1) }
        now += 108
        queue.request(now, true) { observed.add(2) }
        now += 196
        queue.request(now, true) { observed.add(3) }
        now += 20
        queue.request(now, false) { observed.add(4) }
        val pending = tasks.filterNot { it.second.isCancelled }
        check(pending.single().first == 1304L + 320)
        for ((_, task) in tasks) task.run()
        check(observed == listOf(3))
        queue.request(1953, false) { observed.add(5) }
        queue.request(1954, false) { observed.add(6) }
        tasks.last().second.run()
        check(observed == listOf(3, 6))
    }

    @Test fun invalidationDropsPendingAndInFlightResultsEvenIfPermissionReturns() {
        val observed = mutableListOf<Int>()
        queue.request(now, true) { observed.add(1) }
        queue.invalidate()
        tasks.single().second.run()
        queue.request(now, true) { current ->
            queue.invalidate()
            queue.request(now, true) { observed.add(3) }
            if (current()) observed.add(2)
        }
        tasks.last().second.run()
        tasks.last().second.run()
        check(observed == listOf(3))
    }
}
