package com.sfedu.securenotes.core.files

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import com.sfedu.securenotes.domain.model.AppFailure
import com.sfedu.securenotes.domain.model.AppResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

internal data class PickedAttachmentPayload(
    val metadata: PickedAttachmentMetadata,
    val sizeBytes: Long
)

internal interface AttachmentStreamSource {
    suspend fun copyTo(
        uri: Uri,
        output: OutputStream,
        maxBytes: Long
    ): AppResult<Long>

    suspend fun <T> withOpenInputStream(
        uri: Uri,
        block: suspend (InputStream) -> AppResult<T>
    ): AppResult<T>
}

/**
 * Reads `content://` picker URIs via [ContentResolver] on [ioDispatcher], sanitizing untrusted
 * metadata and enforcing [MAX_ATTACHMENT_SIZE_BYTES] on actually read stream bytes.
 */
internal class ContentResolverInputSource(
    private val contentResolver: ContentResolver,
    private val streamReader: PickedInputStreamReader,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : AttachmentStreamSource {
    suspend fun readMetadata(uri: Uri): AppResult<PickedAttachmentMetadata> {
        if (!isSupportedContentUri(uri)) {
            return AppResult.Failure(AppFailure.INVALID_INPUT)
        }

        return withContext(ioDispatcher) {
            var rawDisplayName: String? = null
            try {
                contentResolver.query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0 && cursor.moveToFirst() && !cursor.isNull(nameIndex)) {
                        rawDisplayName = cursor.getString(nameIndex)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: SecurityException) {
                return@withContext AppResult.Failure(AppFailure.INVALID_INPUT)
            } catch (_: IllegalArgumentException) {
                // Provider may reject column projection; fall back to URI path segment.
            } catch (_: UnsupportedOperationException) {
                // Provider may not implement query().
            } catch (_: Exception) {
                return@withContext AppResult.Failure(AppFailure.INTERNAL_ERROR)
            }

            val rawMimeType = try {
                contentResolver.getType(uri)
            } catch (e: CancellationException) {
                throw e
            } catch (_: SecurityException) {
                return@withContext AppResult.Failure(AppFailure.INVALID_INPUT)
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: Exception) {
                return@withContext AppResult.Failure(AppFailure.INTERNAL_ERROR)
            }

            AppResult.Success(
                AttachmentMetadataSanitizer.sanitize(
                    displayName = rawDisplayName ?: uri.lastPathSegment,
                    mimeType = rawMimeType
                )
            )
        }
    }

    suspend fun read(
        uri: Uri,
        maxBytes: Long = MAX_ATTACHMENT_SIZE_BYTES,
        onChunk: (buffer: ByteArray, bytesRead: Int) -> Unit = { _, _ -> }
    ): AppResult<Long> {
        if (!isSupportedContentUri(uri) || maxBytes < 0L) {
            return AppResult.Failure(AppFailure.INVALID_INPUT)
        }

        return withContext(ioDispatcher) {
            val stream = when (val opened = openContentStream(uri)) {
                is AppResult.Success -> opened.value
                is AppResult.Failure -> return@withContext opened
            }
            streamReader.read(stream, maxBytes, onChunk)
        }
    }

    override suspend fun <T> withOpenInputStream(
        uri: Uri,
        block: suspend (InputStream) -> AppResult<T>
    ): AppResult<T> {
        if (!isSupportedContentUri(uri)) {
            return AppResult.Failure(AppFailure.INVALID_INPUT)
        }

        return withContext(ioDispatcher) {
            val stream = when (val opened = openContentStream(uri)) {
                is AppResult.Success -> opened.value
                is AppResult.Failure -> return@withContext opened
            }

            val closeOnce = AtomicBoolean(false)
            fun closeStreamOnce() {
                if (closeOnce.compareAndSet(false, true)) {
                    try {
                        stream.close()
                    } catch (_: IOException) {
                        // Best-effort cleanup; primary operation result takes precedence.
                    }
                }
            }

            val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                if (cause != null) {
                    closeStreamOnce()
                }
            }

            try {
                block(stream)
            } finally {
                cancelHandle?.dispose()
                closeStreamOnce()
            }
        }
    }

    private fun openContentStream(uri: Uri): AppResult<InputStream> {
        val stream = try {
            contentResolver.openInputStream(uri)
        } catch (e: CancellationException) {
            throw e
        } catch (_: FileNotFoundException) {
            return AppResult.Failure(AppFailure.INVALID_INPUT)
        } catch (_: SecurityException) {
            return AppResult.Failure(AppFailure.INVALID_INPUT)
        } catch (_: IllegalArgumentException) {
            return AppResult.Failure(AppFailure.INVALID_INPUT)
        } catch (_: IOException) {
            return AppResult.Failure(AppFailure.STORAGE_FAILURE)
        } catch (_: Exception) {
            return AppResult.Failure(AppFailure.INTERNAL_ERROR)
        } ?: return AppResult.Failure(AppFailure.INVALID_INPUT)
        return AppResult.Success(stream)
    }

    override suspend fun copyTo(
        uri: Uri,
        output: OutputStream,
        maxBytes: Long
    ): AppResult<Long> = read(uri, maxBytes) { buffer, bytesRead ->
        output.write(buffer, 0, bytesRead)
    }

    suspend fun copyTo(
        uri: Uri,
        output: OutputStream
    ): AppResult<Long> = copyTo(uri, output, MAX_ATTACHMENT_SIZE_BYTES)

    suspend fun readWithMetadata(
        uri: Uri,
        maxBytes: Long = MAX_ATTACHMENT_SIZE_BYTES,
        onChunk: (buffer: ByteArray, bytesRead: Int) -> Unit = { _, _ -> }
    ): AppResult<PickedAttachmentPayload> {
        val metadata = when (val metaResult = readMetadata(uri)) {
            is AppResult.Failure -> return metaResult
            is AppResult.Success -> metaResult.value
        }

        return when (val sizeResult = read(uri, maxBytes, onChunk)) {
            is AppResult.Failure -> sizeResult
            is AppResult.Success -> AppResult.Success(
                PickedAttachmentPayload(
                    metadata = metadata,
                    sizeBytes = sizeResult.value
                )
            )
        }
    }

    private fun isSupportedContentUri(uri: Uri): Boolean =
        uri != Uri.EMPTY &&
            uri.scheme?.equals(ContentResolver.SCHEME_CONTENT, ignoreCase = true) == true
}
