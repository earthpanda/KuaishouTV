package com.ai.playback.sample.test;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/** Test-only provider with its own UID. Serves one generated video from its private storage. */
public final class FixtureProvider extends ContentProvider {
    private File fixture;

    @Override public boolean onCreate() {
        fixture = new File(getContext().getFilesDir(), "fixture.mp4");
        try (InputStream input = getContext().getAssets().open("fixture.mp4")) {
            Files.copy(input, fixture.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (Exception failure) { throw new IllegalStateException("Cannot prepare fixture", failure); }
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"/fixture.mp4".equals(uri.getPath()) || !"r".equals(mode)) throw new FileNotFoundException("Unknown test fixture");
        return ParcelFileDescriptor.open(fixture, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public String getType(Uri uri) { return "video/mp4"; }
    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        MatrixCursor cursor = new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        cursor.addRow(new Object[]{"fixture.mp4", fixture.length()});
        return cursor;
    }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String where, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String where, String[] args) { throw new UnsupportedOperationException(); }
}
