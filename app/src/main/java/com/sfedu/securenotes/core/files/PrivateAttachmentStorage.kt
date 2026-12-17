package com.sfedu.securenotes.core.files

import android.net.Uri
import com.sfedu.securenotes.crypto.api.CryptoResult
import com.sfedu.securenotes.crypto.api.FileCryptoReceipt
import com.sfedu.securenotes.data.repository.toAppFailure
import com.sfedu.securenotes.domain.model.AppFailure
import com.sfedu.securenotes.domain.model.AppResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID

internal data class StagedAttachmentFile(
    val stagingName: String,
    val sizeBytes: Long
)

internal data class ReconciliationReport(
    val deletedStagingCount: Int,
    val deletedOrphanAttachmentsCount: Int,
    val missingReferencedStorageNames: Set<String>
)

/**
 * Manages private application attachment files under `attachments/` and `staging/` inside [rootDir].
 *
 * Enforces strict path validation (no untrusted names or path traversal), exclusive staging file
 * creation (`CREATE_NEW`), `50_000_000`-byte streaming enforcement, `fd.sync()`, atomic promotion
 * to random internal names, and safe orphan reconciliation.
 */
internal class PrivateAttachmentStorage(
    rootDir: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val storageNameGenerator: () -> String = { UUID.randomUUID().toString() }
) {
    val attachmentsDir: File = File(rootDir, ATTACHMENTS_DIR_NAME)
    val stagingDir: File = File(rootDir, STAGING_DIR_NAME)

    private val gateLock = Any()
    private var activeOperations = 0
    private var exclusiveActive = false
    private val gateSignal = MutableStateFlow(0L)
    private val reconcileMutex = Mutex()

    fun isValidStorageName(storageName: String): Boolean {
        if (storageName.isBlank()) return false
        if (storageName == "." || storageName == "..") return false
        if (storageName.contains("..")) return false
        if (storageName.any { it.isISOControl() || it == '/' || it == '\\' }) return false
        return true
    }

    fun resolveAttachmentFile(storageName: String): File =
        resolveInsideDirectory(attachmentsDir, storageName)

    fun resolveStagingFile(storageName: String): File =
        resolveInsideDirectory(stagingDir, storageName)

    suspend fun <T> withActiveStorageOperation(block: suspend () -> T): T {
        while (true) {
            val observedSignal = synchronized(gateLock) {
                if (!exclusiveActive) {
                    activeOperations++
                    return@synchronized null
                }
                gateSignal.value
            } ?: break
            gateSignal.first { it != observedSignal }
        }
        return try {
            block()
        } finally {
            synchronized(gateLock) {
                activeOperations--
                gateSignal.value++
            }
        }
    }

    suspend fun stageFromUri(
        inputSource: AttachmentStreamSource,
        inputUri: Uri,
        maxBytes: Long = MAX_ATTACHMENT_SIZE_BYTES
    ): AppResult<StagedAttachmentFile> = stageInternal(maxBytes) { output, limit ->
        inputSource.copyTo(inputUri, output, limit)
    }

    suspend fun stageFromStream(
        streamReader: PickedInputStreamReader,
        input: InputStream,
        maxBytes: Long = MAX_ATTACHMENT_SIZE_BYTES
    ): AppResult<StagedAttachmentFile> = stageInternal(maxBytes) { output, limit ->
        streamReader.copyTo(input, output, limit)
    }

    /**
     * Prepares a fresh, non-existent random staging path in `staging/` for `:crypto`
     * (`CREATE_NEW`), executes [cryptoBlock], enforces [maxBytes] on `originalSizeBytes`,
     * and deletes the staging file on any error, limit violation, or cancellation.
     */
    suspend fun stageCryptoOperation(
        excludingNames: Set<String> = emptySet(),
        maxBytes: Long = MAX_ATTACHMENT_SIZE_BYTES,
        cryptoBlock: suspend (stagingFile: File) -> CryptoResult<FileCryptoReceipt>
    ): AppResult<StagedAttachmentFile> {
        if (maxBytes !in 0L..MAX_ATTACHMENT_SIZE_BYTES) {
            return AppResult.Failure(AppFailure.INVALID_INPUT)
        }
        return withContext(ioDispatcher) {
            val (stagingName, stagingFile) = try {
                ensureDirectoriesExist()
                val name = allocateUniqueStagingName(excludingNames)
                name to resolveStagingFile(name)
            } catch (e: CancellationException) {
                throw e
            } catch (_: IllegalArgumentException) {
                return@withContext AppResult.Failure(AppFailure.INVALID_INPUT)
            } catch (_: IOException) {
                return@withContext AppResult.Failure(AppFailure.STORAGE_FAILURE)
            } catch (_: SecurityException) {
                return@withContext AppResult.Failure(AppFailure.STORAGE_FAILURE)
            }

            var keepStaging = false
            try {
                when (val result = cryptoBlock(stagingFile)) {
                    is CryptoResult.Err -> AppResult.Failure(result.code.toAppFailure())
                    is CryptoResult.Ok -> {
                        val size = result.value.originalSizeBytes
                        when {
                            size > maxBytes -> AppResult.Failure(AppFailure.FILE_TOO_LARGE)
                            size < 0L -> AppResult.Failure(AppFailure.INTERNAL_ERROR)
                            !Files.isRegularFile(stagingFile.toPath()) -> AppResult.Failure(AppFailure.STORAGE_FAILURE)
                            else -> {
                                keepStaging = true
                                AppResult.Success(
                                    StagedAttachmentFile(
                                        stagingName = stagingName,
                                        sizeBytes = size
                                    )
                                )
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                AppResult.Failure(AppFailure.STORAGE_FAILURE)
            } catch (_: SecurityException) {
                AppResult.Failure(AppFailure.STORAGE_FAILURE)
            } catch (_: IllegalArgumentException) {
                AppResult.Failure(AppFailure.INVALID_INPUT)
            } catch (_: Exception) {
                AppResult.Failure(AppFailure.INTERNAL_ERROR)
            } finally {
                if (!keepStaging) {
                    runCatching { Files.deleteIfExists(stagingFile.toPath()) }
                }
            }
        }
    }

    suspend fun promoteStagingFile(
        stagingName: String,
        targetStorageName: String = generateDistinctStorageName(excluding = stagingName)
    ): AppResult<String> {
        if (!isValidStorageName(stagingName) || !isValidStorageName(targetStorageName)) {
            return AppResult.Failure(AppFailure.INVALID_INPUT)
        }
        return withContext(ioDispatcher) {
            val stagingFile = try {
                resolveStagingFile(stagingName)
            } catch (_: IllegalArgumentException) {
                return@withContext AppResult.Failure(AppFailure.INVALID_INPUT)
            }
            val targetFile = try {
                resolveAttachmentFile(targetStorageName)
            } catch (_: IllegalArgumentException) {
                runCatching { Files.deleteIfExists(stagingFile.toPath()) }
                return@withContext AppResult.Failure(AppFailure.INVALID_INPUT)
            }

            var promoted = false
            try {
                ensureDirectoriesExist()
                val stagingPath = stagingFile.toPath()
                val targetPath = targetFile.toPath()
                if (!Files.isRegularFile(stagingPath)) {
                    return@withContext AppResult.Failure(AppFailure.STORAGE_FAILURE)
                }
                if (Files.exists(targetPath)) {
                    return@withContext AppResult.Failure(AppFailure.STORAGE_FAILURE)
                }
                moveWithoutReplace(stagingPath, targetPath)
                syncDirectoryBestEffort(attachmentsDir.toPath())
                promoted = true
                AppResult.Success(targetStorageName)
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                AppResult.Failure(AppFailure.STORAGE_FAILURE)
            } catch (_: SecurityException) {
                AppResult.Failure(AppFailure.STORAGE_FAILURE)
            } catch (_: Exception) {
                AppResult.Failure(AppFailure.INTERNAL_ERROR)
            } finally {
                if (!promoted) {
                    runCatching { Files.deleteIfExists(stagingFile.toPath()) }
                }
            }
        }
    }

    suspend fun deleteStagingFile(storageName: String): AppResult<Unit> =
        deleteFileInDirectory(stagingDir, storageName)

    suspend fun deleteAttachmentFile(storageName: String): AppResult<Unit> =
        deleteFileInDirectory(attachmentsDir, storageName)

    suspend fun attachmentFileExists(storageName: String): Boolean {
        if (!isValidStorageName(storageName)) {
            return false
        }
        return withContext(ioDispatcher) {
            runCatching {
                Files.isRegularFile(resolveAttachmentFile(storageName).toPath())
            }.getOrDefault(false)
        }
    }

    suspend fun reconcileOrphanFiles(
        referencedStorageNames: Set<String>
    ): AppResult<ReconciliationReport> = reconcileOrphanFiles { referencedStorageNames }

    suspend fun reconcileOrphanFiles(
        referencedStorageNamesProvider: suspend () -> Set<String>
    ): AppResult<ReconciliationReport> = withContext(ioDispatcher) {
        withExclusiveReconciliation {
            try {
                ensureDirectoriesExist()
                val referenced = referencedStorageNamesProvider()

                var deletedStagingCount = 0
                stagingDir.listFiles()?.forEach { child ->
                    deleteEntryRecursively(child)
                    deletedStagingCount++
                }

                var deletedOrphanAttachmentsCount = 0
                attachmentsDir.listFiles()?.forEach { child ->
                    if (child.name !in referenced) {
                        deleteEntryRecursively(child)
                        deletedOrphanAttachmentsCount++
                    }
                }

                val missingReferenced = LinkedHashSet<String>()
                for (name in referenced) {
                    if (!isValidStorageName(name)) {
                        missingReferenced.add(name)
                    } else {
                        val file = resolveAttachmentFile(name)
                        if (!Files.isRegularFile(file.toPath())) {
                            missingReferenced.add(name)
                        }
                    }
                }

                AppResult.Success(
                    ReconciliationReport(
                        deletedStagingCount = deletedStagingCount,
                        deletedOrphanAttachmentsCount = deletedOrphanAttachmentsCount,
                        missingReferencedStorageNames = missingReferenced
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                AppResult.Failure(AppFailure.STORAGE_FAILURE)
            } catch (_: SecurityException) {
                AppResult.Failure(AppFailure.STORAGE_FAILURE)
            } catch (_: Exception) {
                AppResult.Failure(AppFailure.INTERNAL_ERROR)
            }
        }
    }

    private suspend fun stageInternal(
        maxBytes: Long,
        streamCopy: suspend (OutputStream, Long) -> AppResult<Long>
    ): AppResult<StagedAttachmentFile> {
        if (maxBytes !in 0L..MAX_ATTACHMENT_SIZE_BYTES) {
            return AppResult.Failure(AppFailure.INVALID_INPUT)
        }
        return withContext(ioDispatcher) {
            val stagingName = storageNameGenerator()
            val stagingFile = try {
                ensureDirectoriesExist()
                val resolved = resolveStagingFile(stagingName)
                Files.createFile(resolved.toPath())
                resolved
            } catch (e: CancellationException) {
                throw e
            } catch (_: IllegalArgumentException) {
                return@withContext AppResult.Failure(AppFailure.INVALID_INPUT)
            } catch (_: IOException) {
                return@withContext AppResult.Failure(AppFailure.STORAGE_FAILURE)
            } catch (_: SecurityException) {
                return@withContext AppResult.Failure(AppFailure.STORAGE_FAILURE)
            }

            var keepStaging = false
            try {
                val copyResult = FileOutputStream(stagingFile).use { output ->
                    val result = streamCopy(output, maxBytes)
                    if (result is AppResult.Success) {
                        output.flush()
                        output.fd.sync()
                    }
                    result
                }
                when (copyResult) {
                    is AppResult.Success -> {
                        if (copyResult.value !in 0L..maxBytes) {
                            AppResult.Failure(AppFailure.FILE_TOO_LARGE)
                        } else {
                            keepStaging = true
                            AppResult.Success(
                                StagedAttachmentFile(
                                    stagingName = stagingName,
                                    sizeBytes = copyResult.value
                                )
                            )
                        }
                    }
                    is AppResult.Failure -> copyResult
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                AppResult.Failure(AppFailure.STORAGE_FAILURE)
            } catch (_: SecurityException) {
                AppResult.Failure(AppFailure.INVALID_INPUT)
            } catch (_: IllegalArgumentException) {
                AppResult.Failure(AppFailure.INVALID_INPUT)
            } catch (_: Exception) {
                AppResult.Failure(AppFailure.INTERNAL_ERROR)
            } finally {
                if (!keepStaging) {
                    runCatching { Files.deleteIfExists(stagingFile.toPath()) }
                }
            }
        }
    }

    private suspend fun deleteFileInDirectory(
        directory: File,
        storageName: String
    ): AppResult<Unit> {
        if (!isValidStorageName(storageName)) {
            return AppResult.Failure(AppFailure.INVALID_INPUT)
        }
        return withContext(ioDispatcher) {
            try {
                val target = resolveInsideDirectory(directory, storageName)
                Files.deleteIfExists(target.toPath())
                AppResult.Success(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (_: IllegalArgumentException) {
                AppResult.Failure(AppFailure.INVALID_INPUT)
            } catch (_: IOException) {
                AppResult.Failure(AppFailure.STORAGE_FAILURE)
            } catch (_: SecurityException) {
                AppResult.Failure(AppFailure.STORAGE_FAILURE)
            }
        }
    }

    private suspend fun <T> withExclusiveReconciliation(block: suspend () -> T): T =
        reconcileMutex.withLock {
            while (true) {
                val observedSignal = synchronized(gateLock) {
                    if (!exclusiveActive && activeOperations == 0) {
                        exclusiveActive = true
                        return@synchronized null
                    }
                    gateSignal.value
                } ?: break
                gateSignal.first { it != observedSignal }
            }
            try {
                block()
            } finally {
                synchronized(gateLock) {
                    exclusiveActive = false
                    gateSignal.value++
                }
            }
        }

    private fun resolveInsideDirectory(directory: File, storageName: String): File {
        require(isValidStorageName(storageName)) { "Invalid attachment storageName" }
        val baseCanonical = directory.canonicalFile
        val candidateCanonical = File(baseCanonical, storageName).canonicalFile
        require(
            candidateCanonical.parentFile == baseCanonical &&
                candidateCanonical.name == storageName
        ) {
            "Attachment path escapes target directory"
        }
        return candidateCanonical
    }

    private fun ensureDirectoriesExist() {
        ensureDirectory(attachmentsDir)
        ensureDirectory(stagingDir)
    }

    private fun ensureDirectory(dir: File) {
        if (dir.exists()) {
            if (!dir.isDirectory) {
                throw IOException("Storage path exists and is not a directory: ${dir.name}")
            }
            return
        }
        if (!dir.mkdirs() && !dir.isDirectory) {
            throw IOException("Failed to create storage directory: ${dir.name}")
        }
    }

    private fun moveWithoutReplace(source: Path, target: Path) {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source, target)
        }
    }

    private fun syncDirectoryBestEffort(directory: Path) {
        try {
            FileChannel.open(directory, StandardOpenOption.READ).use { channel ->
                channel.force(true)
            }
        } catch (_: IOException) {
            // Directory fsync is not supported on all filesystems/platforms (e.g., Windows JVM).
        } catch (_: UnsupportedOperationException) {
            // Best-effort only.
        }
    }

    private fun deleteEntryRecursively(entry: File) {
        if (entry.isDirectory) {
            if (!entry.deleteRecursively() && entry.exists()) {
                throw IOException("Failed to delete directory entry")
            }
        } else {
            Files.deleteIfExists(entry.toPath())
        }
    }

    private fun generateDistinctStorageName(excluding: String): String {
        val first = storageNameGenerator()
        if (first != excluding) {
            return first
        }
        val second = storageNameGenerator()
        return if (second != excluding) second else UUID.randomUUID().toString()
    }

    private fun allocateUniqueStagingName(excludingNames: Set<String>): String {
        repeat(8) { index ->
            val candidate = if (index < 4) storageNameGenerator() else UUID.randomUUID().toString()
            if (isValidStorageName(candidate) &&
                candidate !in excludingNames &&
                !Files.exists(resolveStagingFile(candidate).toPath()) &&
                !Files.exists(resolveAttachmentFile(candidate).toPath())
            ) {
                return candidate
            }
        }
        throw IOException("Unable to allocate unique staging name")
    }

    companion object {
        const val ATTACHMENTS_DIR_NAME = "attachments"
        const val STAGING_DIR_NAME = "staging"
    }
}
