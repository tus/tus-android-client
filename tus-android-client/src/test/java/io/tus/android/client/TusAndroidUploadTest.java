package io.tus.android.client;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;

import static org.junit.Assert.assertEquals;

@RunWith(RobolectricTestRunner.class)
public class TusAndroidUploadTest {
    private static final Uri URI = Uri.parse("content://io.tus.test/document/1");
    private static final String FINGERPRINT_WITHOUT_TIME = URI + "-5";

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private TestProvider provider;

    @Before
    public void setUp() throws Exception {
        provider = Robolectric.setupContentProvider(TestProvider.class, URI.getAuthority());
        provider.file = folder.newFile("hello.txt");
        try(FileOutputStream output = new FileOutputStream(provider.file)) {
            output.write("hello".getBytes("UTF-8"));
        }
    }

    @Test
    public void shouldIncludeModificationTimeOfDocuments() throws Exception {
        provider.setExtraColumn("last_modified", 1700000000123L);
        assertEquals(FINGERPRINT_WITHOUT_TIME + "-1700000000123", createFingerprint());
        // The fingerprint of unchanged content must be stable.
        assertEquals(FINGERPRINT_WITHOUT_TIME + "-1700000000123", createFingerprint());

        provider.setExtraColumn("last_modified", 1700000000124L);
        assertEquals(FINGERPRINT_WITHOUT_TIME + "-1700000000124", createFingerprint());
    }

    @Test
    public void shouldIncludeModificationTimeOfMedia() throws Exception {
        provider.setExtraColumn("date_modified", 1700000000L);
        assertEquals(FINGERPRINT_WITHOUT_TIME + "-1700000000", createFingerprint());
    }

    @Test
    public void shouldIgnoreUnknownModificationTime() throws Exception {
        // The provider has no such column.
        assertEquals(FINGERPRINT_WITHOUT_TIME, createFingerprint());

        provider.setExtraColumn("last_modified", null);
        assertEquals(FINGERPRINT_WITHOUT_TIME, createFingerprint());

        provider.setExtraColumn("last_modified", 0L);
        assertEquals(FINGERPRINT_WITHOUT_TIME, createFingerprint());
    }

    @Test
    public void shouldIgnoreFailureToQueryModificationTime() throws Exception {
        provider.failWithoutProjection = true;
        assertEquals(FINGERPRINT_WITHOUT_TIME, createFingerprint());
    }

    private String createFingerprint() throws Exception {
        TusAndroidUpload upload = new TusAndroidUpload(URI, RuntimeEnvironment.getApplication());
        upload.getInputStream().close();
        assertEquals(5, upload.getSize());
        assertEquals("hello.txt", upload.getMetadata().get("filename"));
        return upload.getFingerprint();
    }

    /**
     * Offers a file and, like MediaStore, throws if it is asked for a column which it does not know.
     */
    public static class TestProvider extends ContentProvider {
        private File file;
        private String extraColumn;
        private Long extraValue;
        private boolean failWithoutProjection;

        void setExtraColumn(String column, Long value) {
            extraColumn = column;
            extraValue = value;
        }

        @Override
        public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
            if(projection == null) {
                if(failWithoutProjection) {
                    throw new IllegalArgumentException("projection is required");
                }
                projection = extraColumn == null
                        ? new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}
                        : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE, extraColumn};
            }

            MatrixCursor cursor = new MatrixCursor(projection);
            MatrixCursor.RowBuilder row = cursor.newRow();
            for(String column : projection) {
                if(column.equals(OpenableColumns.DISPLAY_NAME)) {
                    row.add(file.getName());
                } else if(column.equals(OpenableColumns.SIZE)) {
                    row.add(file.length());
                } else if(column.equals(extraColumn)) {
                    row.add(extraValue);
                } else {
                    throw new IllegalArgumentException("Invalid column " + column);
                }
            }
            return cursor;
        }

        @Override
        public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        }

        @Override
        public boolean onCreate() {
            return true;
        }

        @Override
        public String getType(Uri uri) {
            return "text/plain";
        }

        @Override
        public Uri insert(Uri uri, ContentValues values) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int delete(Uri uri, String selection, String[] selectionArgs) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
            throw new UnsupportedOperationException();
        }
    }
}
