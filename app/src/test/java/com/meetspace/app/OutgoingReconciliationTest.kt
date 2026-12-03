package com.meetspace.app

import org.junit.Assert.*
import org.junit.Test

class OutgoingReconciliationTest {
    private fun row(id: String, room: String = "room") = LocalOutgoingMessage(
        id, OutgoingMessageKind.CONVERSATION, room, "text", "self", "Sender",
    )

    @Test fun confirmationsRespectTargetAndSenderAndSurviveRemovalDuringIteration() {
        val rows = listOf(row("a"), row("b"), row("c"), row("d", "elsewhere")).associateByTo(linkedMapOf()) { it.clientRequestId }
        val page = listOf("b", "a", "b", "d").map { row(it) } + row("c").copy(senderId = "other")
        val confirmed = rows.values.confirmedBy("room", page) { if (it.senderId == "self") it.clientRequestId else null }
        assertEquals(listOf("a", "b"), confirmed.map { it.clientRequestId })
        confirmed.forEach { rows.remove(it.clientRequestId) }
        assertEquals(setOf("c", "d"), rows.keys)
    }

    @Test fun eachReceiptIsReadOnceAndAnEmptyOutboxSkipsThePage() {
        val page = (1..100).map { it.toString() }
        var reads = 0
        val rows = (1..100).map { row("local-$it") }
        assertTrue(rows.confirmedBy("room", page) { reads++; it }.isEmpty())
        assertEquals(page.size, reads)
        assertTrue(emptyList<LocalOutgoingMessage>().confirmedBy("room", page) { error("Unexpected scan") }.isEmpty())
    }

    @Test fun repeatedFailureIsIdempotentAndCannotRestoreARemovedMessage() {
        val original = row("a").copy(replyTo = "parent")
        val rows = mutableMapOf("a" to original)
        rows.markSendFailed("a")
        val failed = rows.getValue("a")
        assertEquals(original.copy(failed = true, sending = false), failed)
        rows.markSendFailed("a")
        assertSame(failed, rows.getValue("a"))
        rows.remove("a")
        rows.markSendFailed("a")
        assertTrue(rows.isEmpty())
    }
}
