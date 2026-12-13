package com.akashic.shell

import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicLong

/** Requests arrive on the main thread. A running read must also check its token before publishing. */
internal class ProbeQueue(private val schedule: (Long, () -> Unit) -> Future<*>) {
    private val generation = AtomicLong()
    private var queued: Future<*>? = null
    private var lastProbe = 0L

    fun invalidate() {
        generation.incrementAndGet()
        if (queued?.cancel(false) == true) CaptureStats.invalidated.incrementAndGet()
        queued = null
    }

    /** A refresh cannot postpone a pending check. A new action replaces it. */
    fun request(now: Long, urgent: Boolean, read: (current: () -> Boolean) -> Unit) {
        if (!urgent && (queued?.isDone == false || now - lastProbe < 650)) {
            CaptureStats.throttled.incrementAndGet()
            return
        }
        val token = generation.incrementAndGet()
        if (queued?.cancel(false) == true) CaptureStats.superseded.incrementAndGet()
        lastProbe = now
        queued = schedule(320) {
            if (generation.get() == token) read { generation.get() == token }
        }
    }
}
