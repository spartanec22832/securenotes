package com.sfedu.securenotes.core.files

import com.sfedu.securenotes.data.local.validateAttachmentFields
import com.sfedu.securenotes.domain.model.AppFailure
import com.sfedu.securenotes.domain.model.AppResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger

class PickedAttachmentInputTest {

    private class TrackingInputStream(
        private val totalBytes: Long,
        private val maxBytesPerRead: Int = Int.MAX_VALUE,
        private val fakeAvailable: Int = 0,
        private val failAfterBytes: Long? = null
    ) : InputStream() {
        var bytesDelivered: Long = 0L
            private set
        val closeCount = AtomicInteger(0)

        override fun available(): Int = fakeAvailable

        override fun read(): Int {
            val single = ByteArray(1)
            val count = read(single, 0, 1)
            return if (count == -1) -1 else single[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (failAfterBytes != null && bytesDelivered >= failAfterBytes) {
                throw IOException("Simulated stream read failure")
            }
            if (bytesDelivered >= totalBytes) {
                return -1
            }
            val remaining = totalBytes - bytesDelivered
            val toRead = minOf(len.toLong(), remaining, maxBytesPerRead.toLong()).toInt()
            for (i in 0 until toRead) {
                b[off + i] = ((bytesDelivered + i) and 0xFF).toByte()
            }
            bytesDelivered += toRead
            return toRead
        }

        override fun close() {
            closeCount.incrementAndGet()
        }
    }

    private class BlockingInputStream(
        private val readStarted: CompletableDeferred<Unit>
    ) : InputStream() {
        val closeCount = AtomicInteger(0)
        @Volatile
        private var closed = false
        private val lock = Object()

        override fun read(): Int {
            val buf = ByteArray(1)
            val n = read(buf, 0, 1)
            return if (n == -1) -1 else buf[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            readStarted.complete(Unit)
            synchronized(lock) {
                while (!closed) {
                    try {
                        lock.wait(50L)
                    } catch (_: InterruptedException) {
                        throw IOException("Interrupted while reading")
                    }
                }
            }
            throw IOException("Stream closed while blocked in read")
        }

        override fun close() {
            closeCount.incrementAndGet()
            synchronized(lock) {
                closed = true
                lock.notifyAll()
            }
        }
    }

    @Test
    fun readsZeroOneAndExactLimitAndClosesStream() = runBlocking {
        val reader = PickedInputStreamReader(ioDispatcher = Dispatchers.Unconfined)

        // 0 bytes
        val emptyStream = TrackingInputStream(totalBytes = 0L, fakeAvailable = 12_345)
        assertEquals(AppResult.Success(0L), reader.read(emptyStream))
        assertEquals(1, emptyStream.closeCount.get())

        // 1 byte, misleading huge available()
        val oneByteStream = TrackingInputStream(totalBytes = 1L, fakeAvailable = Int.MAX_VALUE)
        val oneByteOut = ByteArrayOutputStream()
        assertEquals(AppResult.Success(1L), reader.copyTo(oneByteStream, oneByteOut))
        assertArrayEquals(byteArrayOf(0), oneByteOut.toByteArray())
        assertEquals(1, oneByteStream.closeCount.get())

        // Exact 50_000_000 bytes, misleading available() = 0
        val exactMaxStream = TrackingInputStream(
            totalBytes = MAX_ATTACHMENT_SIZE_BYTES,
            fakeAvailable = 0
        )
        var chunkBytesSum = 0L
        val exactResult = reader.read(exactMaxStream) { _, count ->
            chunkBytesSum += count
        }
        assertEquals(AppResult.Success(MAX_ATTACHMENT_SIZE_BYTES), exactResult)
        assertEquals(MAX_ATTACHMENT_SIZE_BYTES, chunkBytesSum)
        assertEquals(1, exactMaxStream.closeCount.get())
    }

    @Test
    fun rejectsStreamExceeding50MbEvenWithTrickleChunksAndFakeAvailable() = runBlocking {
        val reader = PickedInputStreamReader(
            ioDispatcher = Dispatchers.Unconfined,
            bufferSize = 8192
        )

        // 50_000_001 bytes delivered in small 7-byte chunks with fake available() = 100
        val overLimitStream = TrackingInputStream(
            totalBytes = MAX_ATTACHMENT_SIZE_BYTES + 1L,
            maxBytesPerRead = 7,
            fakeAvailable = 100
        )
        var emittedBytes = 0L
        val result = reader.read(overLimitStream) { _, count ->
            emittedBytes += count
        }

        assertEquals(AppResult.Failure(AppFailure.FILE_TOO_LARGE), result)
        assertTrue("Emitted bytes must never exceed limit", emittedBytes <= MAX_ATTACHMENT_SIZE_BYTES)
        assertEquals(1, overLimitStream.closeCount.get())
    }

    @Test
    fun rejectsSmallCustomLimitWhenFinalChunkCrossesBoundaryWithoutEmittingExcess() = runBlocking {
        val reader = PickedInputStreamReader(
            ioDispatcher = Dispatchers.Unconfined,
            bufferSize = 16
        )
        val data = ByteArray(25) { it.toByte() }
        val input = object : ByteArrayInputStream(data) {
            val closeCount = AtomicInteger(0)
            override fun close() {
                closeCount.incrementAndGet()
                super.close()
            }
        }
        val output = ByteArrayOutputStream()

        val result = reader.copyTo(input, output, maxBytes = 20L)

        assertEquals(AppResult.Failure(AppFailure.FILE_TOO_LARGE), result)
        assertTrue(output.size() <= 20)
        assertEquals(1, input.closeCount.get())
    }

    @Test
    fun closesInputStreamOnIoExceptionAndReturnsStorageFailure() = runBlocking {
        val reader = PickedInputStreamReader(ioDispatcher = Dispatchers.Unconfined)
        val failingStream = TrackingInputStream(
            totalBytes = 10_000L,
            maxBytesPerRead = 1024,
            failAfterBytes = 2048L
        )

        val result = reader.read(failingStream)

        assertEquals(AppResult.Failure(AppFailure.STORAGE_FAILURE), result)
        assertEquals(1, failingStream.closeCount.get())
    }

    @Test
    fun closesInputStreamWhenCoroutineCancelledDuringBlockedRead() = runBlocking {
        val reader = PickedInputStreamReader(ioDispatcher = Dispatchers.IO)
        val readStarted = CompletableDeferred<Unit>()
        val blockingStream = BlockingInputStream(readStarted)
        var caughtCancellation = false

        val job = launch(Dispatchers.Default) {
            try {
                reader.read(blockingStream)
            } catch (_: CancellationException) {
                caughtCancellation = true
            }
        }

        withTimeout(5_000L) { readStarted.await() }
        job.cancel()
        job.join()

        assertTrue(caughtCancellation)
        assertEquals(1, blockingStream.closeCount.get())
    }

    @Test
    fun closesInputStreamWhenJobIsAlreadyCancelledBeforeReadStarts() = runBlocking {
        val reader = PickedInputStreamReader(ioDispatcher = Dispatchers.IO)
        val stream = TrackingInputStream(totalBytes = 100L)

        val job = launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            reader.read(stream)
        }
        job.cancel()
        job.join()

        // Also test invoking read inside an already-cancelled coroutine context
        val cancellingJob = launch {
            kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.cancel()
            try {
                reader.read(stream)
            } catch (_: CancellationException) {
                // expected
            }
        }
        cancellingJob.join()

        assertEquals(1, stream.closeCount.get())
    }

    @Test
    fun sanitizesDisplayNameAgainstTraversalControlCharsAndEmptyValues() {
        val traversal = AttachmentMetadataSanitizer.sanitizeDisplayName("../etc/passwd")
        assertFalse(traversal.contains('/'))
        assertFalse(traversal.contains('\\'))
        assertTrue(traversal.isNotBlank())

        assertEquals("abc.txt", AttachmentMetadataSanitizer.sanitizeDisplayName("a/b\\c.txt"))
        assertEquals(
            "filename.txt",
            AttachmentMetadataSanitizer.sanitizeDisplayName("file\u0000\u0007\n\r\t\u001F\u007Fname.txt")
        )
        assertEquals("attachment", AttachmentMetadataSanitizer.sanitizeDisplayName(""))
        assertEquals("attachment", AttachmentMetadataSanitizer.sanitizeDisplayName("   \n\t "))
        assertEquals("attachment", AttachmentMetadataSanitizer.sanitizeDisplayName(null))
        assertEquals("attachment", AttachmentMetadataSanitizer.sanitizeDisplayName("/\\///"))
        assertEquals("attachment", AttachmentMetadataSanitizer.sanitizeDisplayName("."))
        assertEquals("attachment", AttachmentMetadataSanitizer.sanitizeDisplayName(".."))
        assertEquals("attachment", AttachmentMetadataSanitizer.sanitizeDisplayName("../.."))

        val longName = "a".repeat(300) + ".pdf"
        val truncated = AttachmentMetadataSanitizer.sanitizeDisplayName(longName)
        assertEquals(AttachmentMetadataSanitizer.MAX_DISPLAY_NAME_LENGTH, truncated.length)

        // Surrogate pair boundary: 254 'x' + 1 supplementary emoji (2 UTF-16 code units)
        val emoji = "\uD83D\uDCC4"
        val withSurrogateBoundary = "x".repeat(254) + emoji
        val truncatedSurrogate = AttachmentMetadataSanitizer.sanitizeDisplayName(withSurrogateBoundary)
        assertEquals(254, truncatedSurrogate.length)
        assertFalse(Character.isHighSurrogate(truncatedSurrogate.last()))

        assertEquals(
            "Отчёт 2026 (final).pdf",
            AttachmentMetadataSanitizer.sanitizeDisplayName("  Отчёт 2026 (final).pdf  ")
        )
    }

    @Test
    fun sanitizesMimeTypeAndRejectsControlCharactersAndMalformedValues() {
        assertEquals("image/png", AttachmentMetadataSanitizer.sanitizeMimeType("  IMAGE/PNG  "))
        assertEquals(
            "text/plain",
            AttachmentMetadataSanitizer.sanitizeMimeType("text/plain; charset=utf-8")
        )
        assertEquals(
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            AttachmentMetadataSanitizer.sanitizeMimeType(
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            )
        )
        assertEquals("image/svg+xml", AttachmentMetadataSanitizer.sanitizeMimeType("image/svg+xml"))

        assertNull(AttachmentMetadataSanitizer.sanitizeMimeType(null))
        assertNull(AttachmentMetadataSanitizer.sanitizeMimeType(""))
        assertNull(AttachmentMetadataSanitizer.sanitizeMimeType("   "))
        assertNull(AttachmentMetadataSanitizer.sanitizeMimeType("text/plain\n"))
        assertNull(AttachmentMetadataSanitizer.sanitizeMimeType("text/plain\r\nX-Injected: 1"))
        assertNull(AttachmentMetadataSanitizer.sanitizeMimeType("image/png\u0000"))
        assertNull(AttachmentMetadataSanitizer.sanitizeMimeType("image/png\u007F"))
        assertNull(AttachmentMetadataSanitizer.sanitizeMimeType("invalid"))
        assertNull(AttachmentMetadataSanitizer.sanitizeMimeType("text/"))
        assertNull(AttachmentMetadataSanitizer.sanitizeMimeType("/plain"))
        assertNull(AttachmentMetadataSanitizer.sanitizeMimeType("../etc"))
        assertNull(AttachmentMetadataSanitizer.sanitizeMimeType("text/plain/extra"))
        assertNull(AttachmentMetadataSanitizer.sanitizeMimeType("a".repeat(200) + "/plain"))
    }

    @Test
    fun sharedAttachmentSizeLimitMatchesStorageValidation() {
        assertEquals(50_000_000L, MAX_ATTACHMENT_SIZE_BYTES)
        assertTrue(isValidAttachmentSize(0L))
        assertTrue(isValidAttachmentSize(50_000_000L))
        assertFalse(isValidAttachmentSize(-1L))
        assertFalse(isValidAttachmentSize(50_000_001L))

        validateAttachmentFields(storageName = "valid-id", sizeBytes = 50_000_000L)
    }
}
