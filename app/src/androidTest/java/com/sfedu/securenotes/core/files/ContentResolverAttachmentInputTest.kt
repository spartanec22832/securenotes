package com.sfedu.securenotes.core.files

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sfedu.securenotes.app.AppContainer
import com.sfedu.securenotes.domain.model.AppFailure
import com.sfedu.securenotes.domain.model.AppResult
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(AndroidJUnit4::class)
class ContentResolverAttachmentInputTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var appContainer: AppContainer
    private val createdProviderUris = mutableListOf<Uri>()
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        appContainer = AppContainer(context)
        tempDir = File(context.cacheDir, "sn40_test_${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        createdProviderUris.forEach { uri ->
            runCatching { context.contentResolver.delete(uri, null, null) }
        }
        createdProviderUris.clear()
        tempDir.deleteRecursively()
    }

    @Test
    fun appManifestDoesNotDeclareBroadStoragePermissions() {
        val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.GET_PERMISSIONS
            )
        }

        val requested = packageInfo.requestedPermissions?.toSet().orEmpty()
        assertFalse(requested.contains(Manifest.permission.READ_EXTERNAL_STORAGE))
        assertFalse(requested.contains(Manifest.permission.WRITE_EXTERNAL_STORAGE))
        assertFalse(requested.contains(Manifest.permission.MANAGE_EXTERNAL_STORAGE))
    }

    @Test
    fun readsFileViaRealContentResolverAndSanitizesUntrustedMetadata() = runBlocking {
        val payloadBytes = "Secure Notes attachment content".toByteArray(Charsets.UTF_8)
        val uri = buildProviderUri(
            path = "file/sample.txt",
            displayName = "../etc/passwd",
            reportedSize = payloadBytes.size.toLong(),
            mimeType = "  TEXT/Plain; charset=utf-8  "
        )
        createdProviderUris += uri

        context.contentResolver.openOutputStream(uri, "w")!!.use { out ->
            out.write(payloadBytes)
        }

        val output = ByteArrayOutputStream()
        val copied = appContainer.contentResolverInputSource.copyTo(uri, output)
        assertEquals(AppResult.Success(payloadBytes.size.toLong()), copied)
        assertArrayEquals(payloadBytes, output.toByteArray())

        val metaResult = appContainer.contentResolverInputSource.readMetadata(uri)
        assertTrue(metaResult is AppResult.Success)
        val metadata = (metaResult as AppResult.Success).value
        assertFalse(metadata.displayName.contains('/'))
        assertFalse(metadata.displayName.contains('\\'))
        assertTrue(metadata.displayName.isNotBlank())
        assertEquals("text/plain", metadata.mimeType)
    }

    @Test
    fun enforces50MbByteLimitEvenWhenProviderReportsSmallerSize() = runBlocking {
        val exactMaxUri = buildProviderUri(
            path = "stream",
            displayName = "exact.bin",
            reportedSize = 10L,
            mimeType = "application/octet-stream",
            streamSizeBytes = MAX_ATTACHMENT_SIZE_BYTES
        )
        val exactResult = appContainer.contentResolverInputSource.readWithMetadata(exactMaxUri)
        assertTrue(exactResult is AppResult.Success)
        assertEquals(MAX_ATTACHMENT_SIZE_BYTES, (exactResult as AppResult.Success).value.sizeBytes)

        val overMaxUri = buildProviderUri(
            path = "stream",
            displayName = "a/b\\c\u0000.bin",
            reportedSize = 12L,
            mimeType = "text/plain\r\nX-Evil: 1",
            streamSizeBytes = MAX_ATTACHMENT_SIZE_BYTES + 1L
        )

        val metaResult = appContainer.contentResolverInputSource.readMetadata(overMaxUri)
        assertTrue(metaResult is AppResult.Success)
        val sanitizedMeta = (metaResult as AppResult.Success).value
        assertEquals("abc.bin", sanitizedMeta.displayName)
        assertNull(sanitizedMeta.mimeType)

        val readResult = appContainer.contentResolverInputSource.read(overMaxUri)
        assertEquals(AppResult.Failure(AppFailure.FILE_TOO_LARGE), readResult)
    }

    @Test
    fun mapsMissingDeniedAndUnsupportedUrisToInvalidInput() = runBlocking {
        val missingUri = Uri.parse("content://${TestAttachmentContentProvider.AUTHORITY}/missing")
        assertEquals(
            AppResult.Failure(AppFailure.INVALID_INPUT),
            appContainer.contentResolverInputSource.read(missingUri)
        )

        val deniedUri = Uri.parse("content://${TestAttachmentContentProvider.AUTHORITY}/denied")
        assertEquals(
            AppResult.Failure(AppFailure.INVALID_INPUT),
            appContainer.contentResolverInputSource.readWithMetadata(deniedUri)
        )

        val fileUri = Uri.fromFile(File(tempDir, "local.txt").apply { writeText("test") })
        assertEquals(
            AppResult.Failure(AppFailure.INVALID_INPUT),
            appContainer.contentResolverInputSource.read(fileUri)
        )

        assertEquals(
            AppResult.Failure(AppFailure.INVALID_INPUT),
            appContainer.contentResolverInputSource.read(Uri.EMPTY)
        )
    }

    private fun buildProviderUri(
        path: String,
        displayName: String? = null,
        reportedSize: Long? = null,
        mimeType: String? = null,
        streamSizeBytes: Long? = null
    ): Uri {
        val builder = Uri.Builder()
            .scheme("content")
            .authority(TestAttachmentContentProvider.AUTHORITY)
            .appendEncodedPath(path)
        if (displayName != null) {
            builder.appendQueryParameter("displayName", displayName)
        }
        if (reportedSize != null) {
            builder.appendQueryParameter("reportedSize", reportedSize.toString())
        }
        if (mimeType != null) {
            builder.appendQueryParameter("mimeType", mimeType)
        }
        if (streamSizeBytes != null) {
            builder.appendQueryParameter("size", streamSizeBytes.toString())
        }
        return builder.build()
    }
}
