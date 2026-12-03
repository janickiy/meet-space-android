package com.meetspace.app

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import android.util.Log
import com.meetspace.core.data.RecordingAccess
import com.meetspace.core.data.RecordingStream
import com.meetspace.core.model.ChatAttachment
import com.meetspace.core.model.Recording
import com.meetspace.core.model.RecordingFile
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test

class ThumbnailRequestsTest {
    @Test fun eightAvatarConsumersShareOneFetch() = runBlocking {
        val source = jpeg()
        val requests = Requests()
        AvatarImageLoader(user = { requests.fetch(); source.copyOf() }, group = { error("Unexpected group") }, isCurrent = { true }).use { loader ->
            assertShared("avatar", requests) { loader.load("viewer", "v1", false) }
        }
    }

    @Test fun eightAttachmentConsumersShareOneFetch() = runBlocking {
        val source = jpeg()
        val file = ChatAttachment("photo", "conversation", "photo.jpg", "image/jpeg", source.size.toLong(), "attached")
        val requests = Requests()
        ChatMediaLoader(download = { requests.fetch(); source.copyOf() }).use { loader ->
            assertShared("attachment", requests) { loader.thumbnail(file) }
        }
    }

    @Test fun eightRecordingPosterConsumersShareOneLeaseAndDecode() = runBlocking {
        val requests = Requests()
        val granted = AtomicInteger()
        val released = AtomicInteger()
        val decodes = AtomicInteger()
        val poster = RecordingFile("poster", "preview_jpg", "preview.jpg", "image/jpeg")
        val record = Recording("recording", "meeting", "composite", "ready", Instant.EPOCH, files = listOf(poster))
        RecordingPreviewLoader(open = { _, previewFile ->
            granted.incrementAndGet()
            object : RecordingAccess {
                override val file = previewFile
                override fun open(position: Long, length: Long?): RecordingStream = error("Expected copyTo")
                override suspend fun copyTo(destination: OutputStream, onProgress: (Long) -> Unit): Long {
                    requests.fetch()
                    destination.write(1)
                    return 1L
                }
                override fun close() { released.incrementAndGet() }
            }
        }, isCurrent = { true }, decode = {
            assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
            decodes.incrementAndGet()
            Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888)
        }).use { loader ->
            try { assertShared("poster", requests) { loader.load(record, poster) } }
            finally { Log.i(TAG, "poster leases opened=${granted.get()} closed=${released.get()} decodes=${decodes.get()}") }
            assertEquals(1, granted.get())
            assertEquals(1, released.get())
            assertEquals(1, decodes.get())
        }
    }

    @Test fun attachmentVersionChangeReloadsAndExpiredConversationCannotReuseTheCache() = runBlocking {
        val source = jpeg()
        val current = AtomicBoolean(true)
        val downloads = AtomicInteger()
        val file = ChatAttachment("photo", "conversation", "photo.jpg", "image/jpeg", source.size.toLong(), "attached", "v1")
        ChatMediaLoader(download = { downloads.incrementAndGet(); source.copyOf() }, isCurrent = current::get).use { loader ->
            val first = checkNotNull(loader.thumbnail(file))
            assertSame(first, loader.thumbnail(file))
            assertNotSame(first, loader.thumbnail(file.copy(checksum = "v2")))
            assertEquals(2, downloads.get())
            current.set(false)
            val failure = runCatching { loader.thumbnail(file) }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertEquals(2, downloads.get())
        }
    }

    @Test fun lastCancelledConsumerReleasesKeyAndPermitAndNewAccountCanFetch() = runBlocking {
        val source = jpeg()
        val current = AtomicBoolean(true)
        val sharedFirst = AtomicBoolean(true)
        val sharedEntered = CompletableDeferred<Unit>()
        val differentEntered = CompletableDeferred<Unit>()
        AvatarImageLoader(user = { id ->
            when {
                id == "different" -> { differentEntered.complete(Unit); awaitCancellation() }
                sharedFirst.getAndSet(false) -> { sharedEntered.complete(Unit); awaitCancellation() }
                else -> source.copyOf()
            }
        }, group = { error("Unexpected group") }, isCurrent = current::get).use { loader ->
            withTimeout(5_000) {
                val held = async { loader.load("different", "v1", false) }
                val cancelled = async { loader.load("same", "v1", false) }
                sharedEntered.await()
                differentEntered.await()
                cancelled.cancelAndJoin()
                assertNotNull(loader.load("same", "v1", false))
                held.cancelAndJoin()
            }
            current.set(false)
            assertNull(loader.load("same", "v1", false))
        }
        AvatarImageLoader(user = { jpeg(Color.BLUE) }, group = { error("Unexpected group") }, isCurrent = { true }).use { loader ->
            val fresh = checkNotNull(withTimeout(5_000) { loader.load("same", "v1", false) })
            assertTrue(Color.blue(fresh.getPixel(0, 0)) > 220)
        }
    }

    private suspend fun assertShared(label: String, requests: Requests, load: suspend () -> Bitmap?) = coroutineScope {
        withTimeout(10_000) {
            val consumers = List(8) { async(start = CoroutineStart.UNDISPATCHED) { load() } }
            requests.first.await()
            // Hold the first consumer until a duplicate fetch appears or until all others
            // have had time to reach the queue on the emulator's I/O dispatcher.
            withTimeoutOrNull(1_200) { requests.second.await() }
            requests.release.complete(Unit)
            val images = consumers.awaitAll()
            Log.i(TAG, "$label consumers=${images.size} fetches=${requests.count.get()}")
            assertEquals(1, requests.count.get())
            val first = checkNotNull(images.first())
            images.forEach { assertSame(first, it) }
        }
    }

    private class Requests {
        val count = AtomicInteger()
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        suspend fun fetch() {
            assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
            when (count.incrementAndGet()) {
                1 -> first.complete(Unit)
                2 -> second.complete(Unit)
            }
            release.await()
        }
    }

    private companion object {
        const val TAG = "MeetSpaceThumbnailAudit"

        fun jpeg(color: Int = Color.RED): ByteArray {
            val image = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
            image.eraseColor(color)
            return try {
                ByteArrayOutputStream().use { output ->
                    check(image.compress(Bitmap.CompressFormat.JPEG, 90, output))
                    output.toByteArray()
                }
            } finally { image.recycle() }
        }
    }
}
