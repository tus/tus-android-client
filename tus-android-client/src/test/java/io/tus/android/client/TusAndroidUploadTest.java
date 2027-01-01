package io.tus.android.client;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import org.junit.After;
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
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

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
        provider.displayName = provider.file.getName();
        provider.mimeType = "text/plain";
        try(FileOutputStream output = new FileOutputStream(provider.file)) {
            output.write("hello".getBytes("UTF-8"));
        }
    }

    @After
    public void tearDown() {
        for(Cursor cursor : provider.openedCursors) {
            assertTrue("cursor was not closed", cursor.isClosed());
        }
        for(TrackingParcelFileDescriptor fd : provider.openedDescriptors) {
            assertTrue("ParcelFileDescriptor was not closed", fd.closed);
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

    @Test
    public void shouldUploadWithoutFilenameWhenQueryReturnsNullCursor() throws Exception {
        provider.queryReturnsNull = true;
        assertUploadWithoutFilename();
    }

    @Test
    public void shouldUploadWithoutFilenameWhenQueryReturnsEmptyCursor() throws Exception {
        provider.emptyCursor = true;
        assertUploadWithoutFilename();
    }

    @Test
    public void shouldUploadWithoutFilenameWhenDisplayNameColumnIsMissing() throws Exception {
        provider.omitDisplayNameColumn = true;
        assertUploadWithoutFilename();
    }

    @Test
    public void shouldUploadWithoutFilenameWhenDisplayNameIsNull() throws Exception {
        provider.displayName = null;
        assertUploadWithoutFilename();
    }

    @Test
    public void shouldUploadWithoutFilenameWhenDisplayNameIsEmpty() throws Exception {
        provider.displayName = "";
        assertUploadWithoutFilename();
    }

    @Test
    public void shouldUploadWithoutFilenameWhenQueryThrows() throws Exception {
        provider.queryException = new UnsupportedOperationException("query not supported");
        assertUploadWithoutFilename();

        provider.queryException = new SecurityException("cannot query metadata");
        assertUploadWithoutFilename();
    }

    @Test
    public void shouldNotHideSecurityExceptionWhenContentCannotBeOpened() throws Exception {
        provider.queryException = new SecurityException("cannot query metadata");
        provider.openFileException = new SecurityException("cannot open content");
        try {
            new TusAndroidUpload(URI, RuntimeEnvironment.getApplication());
            fail("expected SecurityException");
        } catch(SecurityException expected) {
            assertEquals("cannot open content", expected.getMessage());
        }
    }

    @Test
    public void shouldThrowFileNotFoundExceptionWhenContentDoesNotExist() {
        provider.file = new File(folder.getRoot(), "missing.txt");
        try {
            new TusAndroidUpload(URI, RuntimeEnvironment.getApplication());
            fail("expected FileNotFoundException");
        } catch(FileNotFoundException expected) {
            // Expected; tearDown verifies the cursor was closed.
        }
    }

    @Test
    public void shouldThrowFileNotFoundExceptionWhenFileDescriptorIsNull() {
        provider.openFileReturnsNull = true;
        try {
            new TusAndroidUpload(URI, RuntimeEnvironment.getApplication());
            fail("expected FileNotFoundException");
        } catch(FileNotFoundException expected) {
            // Expected; tearDown verifies the cursor was closed.
        }
    }

    @Test
    public void shouldRejectFileUris() {
        try {
            new TusAndroidUpload(Uri.fromFile(provider.file), RuntimeEnvironment.getApplication());
            fail("expected FileNotFoundException");
        } catch(FileNotFoundException expected) {
            assertTrue(expected.getMessage().contains("content://"));
        }
    }

    @Test
    public void shouldCloseResourcesWhenOpenInputStreamFails() {
        provider.failOnSecondOpenFile = true;
        try {
            new TusAndroidUpload(URI, RuntimeEnvironment.getApplication());
            fail("expected FileNotFoundException");
        } catch(FileNotFoundException expected) {
            // tearDown verifies the cursor and first ParcelFileDescriptor were closed.
            assertEquals("content disappeared", expected.getMessage());
            assertEquals(2, provider.openFileCalls);
            assertEquals(1, provider.openedDescriptors.size());
        }
    }

    @Test
    public void shouldUploadPartOfFileWithAssetFileDescriptor() throws Exception {
        try(FileOutputStream output = new FileOutputStream(provider.file)) {
            output.write("prefix-hello-suffix".getBytes("UTF-8"));
        }
        provider.assetStartOffset = 7;
        provider.assetLength = 5;

        TusAndroidUpload upload = new TusAndroidUpload(URI, RuntimeEnvironment.getApplication());
        try {
            assertEquals(5, upload.getSize());
            assertEquals(FINGERPRINT_WITHOUT_TIME, upload.getFingerprint());

            byte[] content = new byte[10];
            assertEquals(5, upload.getInputStream().read(content));
            assertEquals("hello", new String(content, 0, 5, "UTF-8"));
            assertEquals(-1, upload.getInputStream().read(content));
        } finally {
            upload.getInputStream().close();
        }
    }

    @Test
    public void shouldUploadWholeFileWithDeclaredLength() throws Exception {
        provider.assetStartOffset = 0;
        provider.assetLength = 5;

        TusAndroidUpload upload = new TusAndroidUpload(URI, RuntimeEnvironment.getApplication());
        try {
            assertEquals(5, upload.getSize());
            assertEquals(FINGERPRINT_WITHOUT_TIME, upload.getFingerprint());

            byte[] content = new byte[10];
            assertEquals(5, upload.getInputStream().read(content));
            assertEquals("hello", new String(content, 0, 5, "UTF-8"));
            assertEquals(-1, upload.getInputStream().read(content));
        } finally {
            upload.getInputStream().close();
        }
    }

    @Test
    public void shouldUploadEmptyFileAndEmptySubFile() throws Exception {
        try(FileOutputStream output = new FileOutputStream(provider.file)) {
            // Empty file
        }
        TusAndroidUpload emptyWhole = new TusAndroidUpload(URI, RuntimeEnvironment.getApplication());
        try {
            assertEquals(0, emptyWhole.getSize());
            assertEquals(URI + "-0", emptyWhole.getFingerprint());
            assertEquals(-1, emptyWhole.getInputStream().read());
        } finally {
            emptyWhole.getInputStream().close();
        }

        try(FileOutputStream output = new FileOutputStream(provider.file)) {
            output.write("hello".getBytes("UTF-8"));
        }
        provider.assetStartOffset = 2;
        provider.assetLength = 0;
        TusAndroidUpload emptySubFile = new TusAndroidUpload(URI, RuntimeEnvironment.getApplication());
        try {
            assertEquals(0, emptySubFile.getSize());
            assertEquals(URI + "-0", emptySubFile.getFingerprint());
            assertEquals(-1, emptySubFile.getInputStream().read());
        } finally {
            emptySubFile.getInputStream().close();
        }
    }

    @Test
    public void shouldIncludeMimeTypeAsFiletype() throws Exception {
        TusAndroidUpload upload = new TusAndroidUpload(URI, RuntimeEnvironment.getApplication());
        try {
            assertEquals("hello.txt", upload.getMetadata().get("filename"));
            assertEquals("text/plain", upload.getMetadata().get("filetype"));
            assertTrue(upload.getEncodedMetadata().contains("filetype dGV4dC9wbGFpbg=="));
            assertEquals(FINGERPRINT_WITHOUT_TIME, upload.getFingerprint());
        } finally {
            upload.getInputStream().close();
        }
    }

    @Test
    public void shouldOmitFiletypeWhenMimeTypeIsNullOrEmpty() throws Exception {
        provider.mimeType = null;
        assertUploadWithoutFiletype();

        provider.mimeType = "";
        assertUploadWithoutFiletype();

        provider.displayName = null;
        provider.mimeType = null;
        TusAndroidUpload upload = new TusAndroidUpload(URI, RuntimeEnvironment.getApplication());
        try {
            assertTrue(upload.getMetadata().isEmpty());
            assertEquals("", upload.getEncodedMetadata());
        } finally {
            upload.getInputStream().close();
        }
    }

    @Test
    public void shouldOmitFiletypeWhenMimeTypeDoesNotDescribeTheContent() throws Exception {
        for(String type : new String[]{"vnd.android.cursor.item/download", "vnd.android.cursor.dir/image", "*/*", "image/*", "text/*; charset=utf-8"}) {
            provider.mimeType = type;
            assertUploadWithoutFiletype();
        }
    }

    @Test
    public void shouldKeepParametersOfMimeType() throws Exception {
        provider.mimeType = "text/plain; name*=UTF-8''hello.txt";
        TusAndroidUpload upload = new TusAndroidUpload(URI, RuntimeEnvironment.getApplication());
        upload.getInputStream().close();
        assertEquals(provider.mimeType, upload.getMetadata().get("filetype"));
    }

    @Test
    public void shouldOmitFiletypeWhenGetTypeThrows() throws Exception {
        provider.getTypeException = new IllegalArgumentException("unsupported URI");
        assertUploadWithoutFiletype();

        provider.getTypeException = new SecurityException("cannot query type");
        assertUploadWithoutFiletype();
    }

    @Test
    public void shouldReplaceMetadataWhenSetMetadataIsCalledAfterwards() throws Exception {
        TusAndroidUpload upload = new TusAndroidUpload(URI, RuntimeEnvironment.getApplication());
        try {
            assertEquals("text/plain", upload.getMetadata().get("filetype"));
            upload.setMetadata(Collections.singletonMap("custom", "value"));
            assertEquals(Collections.singletonMap("custom", "value"), upload.getMetadata());
            assertFalse(upload.getMetadata().containsKey("filetype"));
            assertFalse(upload.getMetadata().containsKey("filename"));
        } finally {
            upload.getInputStream().close();
        }
    }

    private void assertUploadWithoutFiletype() throws Exception {
        TusAndroidUpload upload = new TusAndroidUpload(URI, RuntimeEnvironment.getApplication());
        try {
            assertEquals(5, upload.getSize());
            assertEquals(FINGERPRINT_WITHOUT_TIME, upload.getFingerprint());
            assertEquals("hello.txt", upload.getMetadata().get("filename"));
            assertFalse(upload.getMetadata().containsKey("filetype"));
            assertEquals("filename aGVsbG8udHh0", upload.getEncodedMetadata());
        } finally {
            upload.getInputStream().close();
        }
    }

    private void assertUploadWithoutFilename() throws Exception {
        TusAndroidUpload upload = new TusAndroidUpload(URI, RuntimeEnvironment.getApplication());
        try {
            assertEquals(5, upload.getSize());
            assertEquals(FINGERPRINT_WITHOUT_TIME, upload.getFingerprint());
            assertEquals("filetype dGV4dC9wbGFpbg==", upload.getEncodedMetadata());
            assertFalse(upload.getMetadata().containsKey("filename"));

            byte[] content = new byte[10];
            assertEquals(5, upload.getInputStream().read(content));
            assertEquals("hello", new String(content, 0, 5, "UTF-8"));
        } finally {
            upload.getInputStream().close();
        }
    }

    private String createFingerprint() throws Exception {
        TusAndroidUpload upload = new TusAndroidUpload(URI, RuntimeEnvironment.getApplication());
        try {
            assertEquals(5, upload.getSize());
            assertEquals("hello.txt", upload.getMetadata().get("filename"));
            return upload.getFingerprint();
        } finally {
            upload.getInputStream().close();
        }
    }

    /**
     * Offers a file and, like MediaStore, throws if it is asked for a column which it does not know.
     */
    public static class TestProvider extends ContentProvider {
        private File file;
        private String displayName;
        private String mimeType;
        private String extraColumn;
        private Long extraValue;
        private boolean failWithoutProjection;
        private boolean queryReturnsNull;
        private boolean emptyCursor;
        private boolean omitDisplayNameColumn;
        private RuntimeException queryException;
        private RuntimeException getTypeException;
        private RuntimeException openFileException;
        private boolean openFileReturnsNull;
        private boolean failOnSecondOpenFile;
        private long assetStartOffset;
        private long assetLength = AssetFileDescriptor.UNKNOWN_LENGTH;
        private int openFileCalls;
        private final List<Cursor> openedCursors = new ArrayList<>();
        private final List<TrackingParcelFileDescriptor> openedDescriptors = new ArrayList<>();

        void setExtraColumn(String column, Long value) {
            extraColumn = column;
            extraValue = value;
        }

        @Override
        public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
            if(queryException != null) {
                throw queryException;
            }
            if(queryReturnsNull) {
                return null;
            }
            if(omitDisplayNameColumn) {
                MatrixCursor cursor = new MatrixCursor(new String[]{OpenableColumns.SIZE});
                if(!emptyCursor) {
                    cursor.addRow(new Object[]{file.length()});
                }
                openedCursors.add(cursor);
                return cursor;
            }
            if(projection == null) {
                if(failWithoutProjection) {
                    throw new IllegalArgumentException("projection is required");
                }
                projection = extraColumn == null
                        ? new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}
                        : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE, extraColumn};
            }

            MatrixCursor cursor = new MatrixCursor(projection);
            if(!emptyCursor) {
                MatrixCursor.RowBuilder row = cursor.newRow();
                for(String column : projection) {
                    if(column.equals(OpenableColumns.DISPLAY_NAME)) {
                        row.add(displayName);
                    } else if(column.equals(OpenableColumns.SIZE)) {
                        row.add(file.length());
                    } else if(column.equals(extraColumn)) {
                        row.add(extraValue);
                    } else {
                        throw new IllegalArgumentException("Invalid column " + column);
                    }
                }
            }
            openedCursors.add(cursor);
            return cursor;
        }

        @Override
        public AssetFileDescriptor openAssetFile(Uri uri, String mode) throws FileNotFoundException {
            if(assetLength != AssetFileDescriptor.UNKNOWN_LENGTH) {
                ParcelFileDescriptor fd = openFile(uri, mode);
                return fd == null ? null : new AssetFileDescriptor(fd, assetStartOffset, assetLength);
            }
            return super.openAssetFile(uri, mode);
        }

        @Override
        public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
            openFileCalls++;
            if(openFileException != null) {
                throw openFileException;
            }
            if(failOnSecondOpenFile && openFileCalls == 2) {
                throw new FileNotFoundException("content disappeared");
            }
            if(openFileReturnsNull) {
                return null;
            }
            TrackingParcelFileDescriptor fd = new TrackingParcelFileDescriptor(
                    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY));
            openedDescriptors.add(fd);
            return fd;
        }

        @Override
        public boolean onCreate() {
            return true;
        }

        @Override
        public String getType(Uri uri) {
            if(getTypeException != null) {
                throw getTypeException;
            }
            return mimeType;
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

    private static class TrackingParcelFileDescriptor extends ParcelFileDescriptor {
        private boolean closed;

        TrackingParcelFileDescriptor(ParcelFileDescriptor wrapped) {
            super(wrapped);
        }

        @Override
        public void close() throws IOException {
            closed = true;
            super.close();
        }
    }
}
