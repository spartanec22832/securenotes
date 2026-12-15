package com.sfedu.securenotes.core.files

import com.sfedu.securenotes.domain.model.AppFailure
import com.sfedu.securenotes.domain.model.AppResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Streams bytes from an untrusted [InputStream] on [ioDispatcher], counting actually read bytes
 * without trusting `InputStream.available()` or declared content lengths.
 *
 * Always closes [input] once in `finally`, including on limit overflow, I/O failure, and
 * coroutine cancellation.
 */
internal class PickedInputStreamReader(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val bufferSize: Int = DEFAULT_CHUNK_SIZE_BYTES
) {
    init {
        require(bufferSize > 0) { "bufferSize must be positive" }
    }

    suspend fun read(
        input: InputStream,
        maxBytes: Long = MAX_ATTACHMENT_SIZE_BYTES,
        onChunk: (buffer: ByteArray, bytesRead: Int) -> Unit = { _, _ -> }
    ): AppResult<Long> {
        val closeOnce = AtomicBoolean(false)
        fun closeInputOnce() {
            if (closeOnce.compareAndSet(false, true)) {
                try {
                    input.close()
                } catch (_: IOException) {
                    // Best-effort cleanup; primary read result or failure takes precedence.
                }
            }
        }

        if (maxBytes < 0L) {
            closeInputOnce()
            return AppResult.Failure(AppFailure.INVALID_INPUT)
        }

        return try {
            coroutineScope {
                val readDeferred = async(ioDispatcher) {
                    try {
                        var totalBytesRead = 0L
                        val buffer = ByteArray(bufferSize)
                        while (true) {
                            coroutineContext.ensureActive()
                            val bytesRead = input.read(buffer)
                            if (bytesRead == -1) {
                                break
                            }
                            if (bytesRead == 0) {
                                continue
                            }
                            val remaining = maxBytes - totalBytesRead
                            if (bytesRead.toLong() > remaining) {
                                return@async AppResult.Failure(AppFailure.FILE_TOO_LARGE)
                            }
                            totalBytesRead += bytesRead
                            onChunk(buffer, bytesRead)
                        }
                        coroutineContext.ensureActive()
                        AppResult.Success(totalBytesRead)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: IOException) {
                        coroutineContext.ensureActive()
                        AppResult.Failure(AppFailure.STORAGE_FAILURE)
                    } catch (_: SecurityException) {
                        AppResult.Failure(AppFailure.INVALID_INPUT)
                    } catch (_: Exception) {
                        AppResult.Failure(AppFailure.INTERNAL_ERROR)
                    } finally {
                        closeInputOnce()
                    }
                }

                try {
                    readDeferred.await()
                } catch (e: CancellationException) {
                    closeInputOnce()
                    throw e
                }
            }
        } finally {
            closeInputOnce()
        }
    }

    suspend fun copyTo(
        input: InputStream,
        output: OutputStream,
        maxBytes: Long = MAX_ATTACHMENT_SIZE_BYTES
    ): AppResult<Long> = read(input, maxBytes) { buffer, bytesRead ->
        output.write(buffer, 0, bytesRead)
    }

    companion object {
        const val DEFAULT_CHUNK_SIZE_BYTES: Int = 16 * 1024
    }
}
