package com.meetspace.app

import com.meetspace.core.model.AppFailure
import com.meetspace.core.model.FailureKind

/** Main-thread history per feed. A fresh first page starts a new chain.
 * Limit memory even when the user scrolls through a long, sliding window of messages. */
internal class PageCursorHistory {
    private val recent = ArrayDeque<String>()

    fun accept(requested: String?, next: String?) {
        if (requested == null || requested != recent.lastOrNull()) {
            clear()
            if (requested != null) recent.addLast(requested)
        }
        if (next == null) {
            clear()
            return
        }
        if (next in recent) {
            throw AppFailure(FailureKind.INVALID_RESPONSE, "Сервер повторил страницу. Обновите список.")
        }
        if (recent.size == 64) recent.removeFirst()
        recent.addLast(next)
    }

    fun clear() = recent.clear()
}
