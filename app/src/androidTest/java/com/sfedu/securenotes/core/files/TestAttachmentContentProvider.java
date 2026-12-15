package com.sfedu.securenotes.core.files;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.List;

/**
 * Pure-Java test {@link ContentProvider} running in the instrumentation APK to test real
 * cross-process {@link android.content.ContentResolver} interactions over {@code content://} URIs.
 */
public final class TestAttachmentContentProvider extends ContentProvider {

    public static final String AUTHORITY = "com.sfedu.securenotes.test.attachments";

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(
        Uri uri,
        String[] projection,
        String selection,
        String[] selectionArgs,
        String sortOrder
    ) {
        String kind = pathKind(uri);
        if ("denied".equals(kind)) {
            throw new SecurityException("Simulated denied URI query");
        }
        if ("missing".equals(kind) || kind == null) {
            return null;
        }

        String[] columns = (projection != null && projection.length > 0)
            ? projection
            : new String[] { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE };

        String displayName = uri.getQueryParameter("displayName");
        String reportedSizeRaw = uri.getQueryParameter("reportedSize");
        Long reportedSize = reportedSizeRaw != null ? Long.parseLong(reportedSizeRaw) : null;

        MatrixCursor cursor = new MatrixCursor(columns, 1);
        Object[] row = new Object[columns.length];
        for (int i = 0; i < columns.length; i++) {
            String col = columns[i];
            if (OpenableColumns.DISPLAY_NAME.equals(col)) {
                row[i] = displayName;
            } else if (OpenableColumns.SIZE.equals(col)) {
                row[i] = reportedSize;
            }
        }
        cursor.addRow(row);
        return cursor;
    }

    @Override
    public String getType(Uri uri) {
        String kind = pathKind(uri);
        if ("denied".equals(kind)) {
            throw new SecurityException("Simulated denied URI getType");
        }
        return uri.getQueryParameter("mimeType");
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        String kind = pathKind(uri);
        if ("denied".equals(kind)) {
            throw new SecurityException("Simulated denied URI open");
        }
        if ("file".equals(kind)) {
            File file = resolveBackingFile(uri);
            if (mode != null && mode.contains("w")) {
                File parent = file.getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs()) {
                    throw new FileNotFoundException("Cannot create test cache directory");
                }
                return ParcelFileDescriptor.open(
                    file,
                    ParcelFileDescriptor.MODE_CREATE
                        | ParcelFileDescriptor.MODE_WRITE_ONLY
                        | ParcelFileDescriptor.MODE_TRUNCATE
                );
            }
            if (!file.exists()) {
                throw new FileNotFoundException("Test file not found");
            }
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        }
        if ("stream".equals(kind)) {
            String sizeRaw = uri.getQueryParameter("size");
            long streamSize = sizeRaw != null ? Long.parseLong(sizeRaw) : 0L;
            return openStreamingPipe(streamSize);
        }
        throw new FileNotFoundException("Unknown test URI");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        if ("file".equals(pathKind(uri))) {
            try {
                File file = resolveBackingFile(uri);
                return file.exists() && file.delete() ? 1 : 0;
            } catch (FileNotFoundException ignored) {
                return 0;
            }
        }
        return 0;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }

    private ParcelFileDescriptor openStreamingPipe(final long streamSize) throws FileNotFoundException {
        final ParcelFileDescriptor[] pipe;
        try {
            pipe = ParcelFileDescriptor.createPipe();
        } catch (IOException e) {
            FileNotFoundException fnf = new FileNotFoundException("Failed to create test pipe");
            fnf.initCause(e);
            throw fnf;
        }
        final ParcelFileDescriptor readSide = pipe[0];
        final ParcelFileDescriptor writeSide = pipe[1];

        Thread writer = new Thread(new Runnable() {
            @Override
            public void run() {
                try (FileOutputStream out = new FileOutputStream(writeSide.getFileDescriptor())) {
                    byte[] chunk = new byte[64 * 1024];
                    for (int i = 0; i < chunk.length; i++) {
                        chunk[i] = 0x41;
                    }
                    long remaining = streamSize;
                    while (remaining > 0L) {
                        int toWrite = (int) Math.min(chunk.length, remaining);
                        out.write(chunk, 0, toWrite);
                        remaining -= toWrite;
                    }
                    out.flush();
                } catch (IOException ignored) {
                    // Expected when the reader aborts early after hitting the 50 MB limit.
                } finally {
                    try {
                        writeSide.close();
                    } catch (IOException ignored) {
                        // Best-effort cleanup.
                    }
                }
            }
        }, "test-attachment-pipe");
        writer.setDaemon(true);
        writer.start();

        return readSide;
    }

    private String pathKind(Uri uri) {
        if (!AUTHORITY.equals(uri.getAuthority())) {
            return null;
        }
        List<String> segments = uri.getPathSegments();
        return segments.isEmpty() ? null : segments.get(0);
    }

    private File resolveBackingFile(Uri uri) throws FileNotFoundException {
        Context ctx = getContext();
        if (ctx == null) {
            throw new FileNotFoundException("Provider context unavailable");
        }
        List<String> segments = uri.getPathSegments();
        if (segments.size() < 2) {
            throw new FileNotFoundException("Missing file key");
        }
        String sanitizedKey = segments.get(1).replaceAll("[^a-zA-Z0-9._-]", "_");
        File dir = new File(ctx.getCacheDir(), "provider_files");
        return new File(dir, sanitizedKey);
    }
}
