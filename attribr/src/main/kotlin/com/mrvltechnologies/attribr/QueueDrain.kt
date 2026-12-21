package com.mrvltechnologies.attribr

/**
 * FIFO drain of the persisted [EventQueue], extracted from `Attribr.flushQueue` so the consent-generation rules
 * are unit-testable with a controlled transport.
 *
 * The drain works from a snapshot ([EventQueue.peek]) taken at the start and may then block for a long time
 * inside [send]. Withdrawal purges *storage*, but not that snapshot. So every non-erasure item is re-checked
 * against BOTH the live consent state and the consent generation the drain started under: a withdraw → regrant
 * that happens while the drain is suspended must not make the old snapshot sendable again.
 *
 * Rules:
 *  - Explicit erasure (DELETE attribr-delete-user-data) is always delivered, regardless of consent/generation.
 *  - A stale non-erasure item is skipped (not removed, not counted as a failed attempt). Scanning continues so a
 *    later erasure item is still delivered.
 *  - A result that arrives after the generation moved on is never applied (no markFailed on a purged id).
 *  - A failure caused by consent suppression ([ConsentUnavailableException]) is not a delivery failure.
 */
internal object QueueDrain {
    fun isErasure(event: QueuedEvent): Boolean =
        event.method == "DELETE" && event.endpoint == "attribr-delete-user-data"

    fun run(
        queue: EventQueue,
        logger: AttribrLogger,
        isGranted: () -> Boolean,
        generation: () -> Long,
        send: (QueuedEvent) -> NetworkResult,
    ) {
        val origin = generation()
        val pending = queue.peek()
        if (pending.isEmpty()) return
        logger.info("Flushing ${pending.size} queued event(s)")

        fun current() = isGranted() && generation() == origin

        for (event in pending) {
            val erasure = isErasure(event)
            if (!erasure && !current()) continue

            val result = send(event)

            when (result) {
                is NetworkResult.Success -> {
                    logger.debug("Flushed event ${event.id} (${event.kind.value})")
                    queue.remove(event.id)
                }
                is NetworkResult.Failure -> {
                    if (result.error is ConsentUnavailableException || (!erasure && !current())) {
                        logger.debug("Flush of event ${event.id} suppressed by consent — not retried or requeued")
                    } else {
                        logger.debug("Flush failed for event ${event.id} — keeping in queue")
                        queue.markFailed(event.id)
                    }
                }
            }
        }
    }
}
