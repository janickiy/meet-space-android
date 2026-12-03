package com.meetspace.app

/** Snapshot matches before either ViewModel cancels jobs and removes the corresponding rows. */
internal inline fun <T> Collection<LocalOutgoingMessage>.confirmedBy(
    targetId: String,
    page: List<T>,
    ownRequestId: (T) -> String?,
): List<LocalOutgoingMessage> {
    if (isEmpty() || page.isEmpty()) return emptyList()
    val confirmed = page.mapNotNullTo(hashSetOf(), ownRequestId)
    return filter { it.targetId == targetId && it.clientRequestId in confirmed }
}

/** Failure and completion can both run, even after a discard or server acknowledgement. */
internal fun MutableMap<String, LocalOutgoingMessage>.markSendFailed(requestId: String) {
    val row = this[requestId] ?: return
    if (!row.failed || row.sending) this[requestId] = row.copy(failed = true, sending = false)
}
