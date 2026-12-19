package com.gba.emulator.shell.ui;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Read-only, synthetic document trees owned by the test APK's UID. Keep this
 * process independent of the target APK's classes, Kotlin runtime and files.
 */
public final class LibraryFixtureProvider extends ContentProvider {
    static final String TARGET = "com.gba.emulator.shell.debug";
    static final String AUTHORITY = TARGET + ".test.library";
    static final String ORIGINAL = "original";
    static final String MOVED = "moved";

    /** The caller cannot choose a package, path, grant flags or any payload. */
    public static final class Grants extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            if (context.getPackageManager().checkSignatures(context.getPackageName(), TARGET)
                    != PackageManager.SIGNATURE_MATCH) return;
            String tree = intent.getStringExtra("tree");
            if (!ORIGINAL.equals(tree) && !MOVED.equals(tree)) return;
            Uri root = DocumentsContract.buildTreeDocumentUri(AUTHORITY, tree);
            if ("grant".equals(intent.getAction())) {
                context.grantUriPermission(TARGET, root, Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            } else if (MOVED.equals(tree) && "temporary".equals(intent.getAction())) {
                context.grantUriPermission(TARGET, root, Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
            } else if ("revoke".equals(intent.getAction())) {
                context.revokeUriPermission(TARGET, root, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } else return;
            setResultCode(Activity.RESULT_OK);
        }
    }

    @Override public boolean onCreate() { return true; }

    private static void row(MatrixCursor cursor, String name) {
        MatrixCursor.RowBuilder row = cursor.newRow();
        for (String column : cursor.getColumnNames()) {
            switch (column) {
                case Document.COLUMN_DOCUMENT_ID:
                case Document.COLUMN_DISPLAY_NAME: row.add(name); break;
                case Document.COLUMN_MIME_TYPE:
                    row.add("folder.gba".equals(name) ? Document.MIME_TYPE_DIR : "application/octet-stream");
                    break;
                case Document.COLUMN_SIZE: row.add("bad.gba".equals(name) ? 2 : 256); break;
                default: row.add(null);
            }
        }
    }

    @Override public Cursor query(Uri uri, String[] columns, String where, String[] args, String order) {
        MatrixCursor rows = new MatrixCursor(columns == null
                ? new String[]{Document.COLUMN_DISPLAY_NAME, Document.COLUMN_SIZE} : columns);
        if ("children".equals(uri.getLastPathSegment())) {
            if (ORIGINAL.equals(DocumentsContract.getTreeDocumentId(uri))) {
                row(rows, "first.GBA");
                row(rows, "duplicate.gba");
                row(rows, "bad.gba");
                row(rows, "folder.gba");
                row(rows, "ignore.txt");
            } else {
                row(rows, "relinked.gba");
            }
        } else {
            row(rows, DocumentsContract.getDocumentId(uri));
        }
        return rows;
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("Read only");
        String name = DocumentsContract.getDocumentId(uri);
        byte[] bytes = new byte[256];
        byte[] title = "GRANTTEST".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(title, 0, bytes, 0xA0, title.length);
        bytes[0xB2] = (byte) 0x96;
        int sum = 0x19;
        for (int i = 0xA0; i < 0xBD; i++) sum += bytes[i];
        bytes[0xBD] = (byte) -sum;
        System.arraycopy("SRAM_V".getBytes(StandardCharsets.US_ASCII), 0, bytes, 0xC0, 6);
        try {
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            // The entire fixture is smaller than a pipe buffer.
            try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                out.write(bytes, 0, "bad.gba".equals(name) ? 2 : bytes.length);
            }
            return pipe[0];
        } catch (IOException failure) {
            throw new FileNotFoundException(failure.toString());
        }
    }

    @Override public String getType(Uri uri) { return "application/octet-stream"; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String where, String[] args) { return 0; }
    @Override public int delete(Uri uri, String where, String[] args) { return 0; }
}
