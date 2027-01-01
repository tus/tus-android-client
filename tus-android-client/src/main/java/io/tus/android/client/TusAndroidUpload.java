package io.tus.android.client;

import android.annotation.SuppressLint;
import android.content.ContentResolver;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.Log;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

import io.tus.java.client.TusUpload;

public class TusAndroidUpload extends TusUpload {
    /**
     * Create a new TusUpload object for the content behind the supplied URI. The corresponding
     * InputStream, size and fingerprint will be automatically set. The filename and filetype
     * metadata will also be set if the content provider offers a display name or MIME type.
     * The fingerprint consists of the URI, the size and, if the content provider offers it, the
     * modification time, so an upload is not resumed if the modification time has changed since. Use
     * setFingerprint() if you can identify the content better, or if the modification time can
     * change although the content does not, for example because it is exported again before each
     * attempt.
     * If the provider does not know the size, for example because it creates the content while it is
     * read, getSize() is -1. Call setSize() with the right size before the upload starts, or the
     * server refuses it.
     *
     * @param uri The content:// URI whose content should be later uploaded.
     * @param context Context used for accessing the content.
     * @throws FileNotFoundException Thrown if the content cannot be found.
     */
    public TusAndroidUpload(Uri uri, Context context) throws FileNotFoundException {
        // Other apps can send a file:// URI of a private file of this app, for example to a share
        // target, so never upload one. Apps can use TusUpload(File) for their own files.
        if(!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
            throw new FileNotFoundException("only content:// URIs are supported, use TusUpload(File) for files");
        }

        ContentResolver resolver = context.getContentResolver();

        // Read this before opening the content. If it is replaced in between, the next attempt sees
        // another modification time and starts over, instead of resuming with the new content.
        long lastModified = getLastModified(resolver, uri);

        // On some files, ContentResolver#query will report the wrong filesize
        // even though the InputStream reads the correct length. This discrepancy
        // causes mismatching upload offsets when the upload should be finished.
        // Using the stat size from a file descriptor seems to always report the
        // correct filesize. AssetFileDescriptor#getLength() returns it, unless the
        // content is only a part of a file and the provider declares its length.
        // See https://github.com/tus/tus-android-client/issues/25
        // See https://stackoverflow.com/questions/21882322/how-to-correctly-get-the-file-size-of-an-android-net-uri
        AssetFileDescriptor fd = resolver.openAssetFileDescriptor(uri, "r");
        if(fd == null) {
            throw new FileNotFoundException();
        }
        long size;
        try {
            size = fd.getLength();
        } finally {
            try {
                fd.close();
            } catch (IOException e) {
                Log.e("TusAndroidUpload", "unable to close AssetFileDescriptor", e);
            }
        }

        String name = getDisplayName(resolver, uri);
        String mimeType = getMimeType(resolver, uri);

        InputStream inputStream = resolver.openInputStream(uri);
        if(inputStream == null) {
            throw new FileNotFoundException();
        }

        setSize(size);
        setInputStream(inputStream);

        String fingerprint = String.format("%s-%d", uri.toString(), size);
        if(lastModified > 0) {
            fingerprint += "-" + lastModified;
        }
        setFingerprint(fingerprint);

        Map<String, String> metadata = new HashMap<>();
        if(name != null && !name.isEmpty()) {
            metadata.put("filename", name);
        }
        if(mimeType != null) {
            metadata.put("filetype", mimeType);
        }
        setMetadata(metadata);
    }

    /**
     * Get the MIME type of the content, if its provider offers one. Types which do not describe the
     * content itself are ignored: the types of database rows, which for example the download
     * provider returns if it does not know the type of a file, and ranges such as image/*.
     *
     * @return The MIME type or null if it is unknown.
     */
    private static String getMimeType(ContentResolver resolver, Uri uri) {
        try {
            String mimeType = resolver.getType(uri);
            if(mimeType == null || mimeType.isEmpty() || mimeType.contains("/*")
                    || mimeType.startsWith("vnd.android.cursor.")) {
                return null;
            }
            return mimeType;
        } catch(RuntimeException e) {
            Log.w("TusAndroidUpload", "unable to query MIME type", e);
            return null;
        }
    }

    /**
     * Get the display name of the content, if its provider offers one.
     *
     * @return The display name or null if it is unknown.
     */
    private static String getDisplayName(ContentResolver resolver, Uri uri) {
        Cursor cursor = null;
        try {
            cursor = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if(cursor == null || !cursor.moveToFirst()) {
                return null;
            }

            int nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
            if(nameIndex == -1 || cursor.isNull(nameIndex)) {
                return null;
            }
            return cursor.getString(nameIndex);
        } catch(RuntimeException e) {
            Log.w("TusAndroidUpload", "unable to query display name", e);
            return null;
        } finally {
            if(cursor != null) {
                cursor.close();
            }
        }
    }

    /**
     * Get the modification time of the content, if its provider offers one. The unit depends on the
     * provider (milliseconds for documents, seconds for MediaStore), so the value is only useful for
     * comparing it with an earlier one of the same URI.
     *
     * @return The modification time or 0 if it is unknown.
     */
    @SuppressLint("InlinedApi") // The column names are constants, so they work on every API level.
    private static long getLastModified(ContentResolver resolver, Uri uri) {
        // Providers may throw if they are asked for a column which they do not know, so ask for all
        // columns. This is a separate query, so that a failure does not prevent the upload.
        Cursor cursor = null;
        try {
            cursor = resolver.query(uri, null, null, null, null);
            if(cursor == null || !cursor.moveToFirst()) {
                return 0;
            }

            String[] columns = {
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                    MediaStore.MediaColumns.DATE_MODIFIED
            };
            for(String column : columns) {
                int index = cursor.getColumnIndex(column);
                // A missing value (null) is returned as 0 or throws, depending on the cursor.
                if(index != -1 && !cursor.isNull(index) && cursor.getLong(index) > 0) {
                    return cursor.getLong(index);
                }
            }
        } catch(RuntimeException e) {
            Log.w("TusAndroidUpload", "unable to query modification time", e);
        } finally {
            if(cursor != null) {
                cursor.close();
            }
        }
        return 0;
    }
}
