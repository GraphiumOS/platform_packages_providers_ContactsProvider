package com.android.providers.contacts;

import android.annotation.Nullable;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.provider.CallLog;

import com.android.internal.app.CallLogScopes;
import com.android.internal.app.RedirectedContentProvider;

/**
 * Empty, read-only replacement of CallComposerLocationProvider for apps that have Call Log Scopes
 * enabled. These apps assume that they have READ_CALL_LOG, which the real provider requires.
 */
public class CallComposerLocationProviderStub extends RedirectedContentProvider {

    @Override
    public boolean onCreate() {
        TAG = "CallComposerLocationProviderStub";
        authorityOverride = CallLogScopes.CALL_COMPOSER_LOCATIONS_AUTHORITY;
        super.onCreate();
        return true;
    }

    private static final String[] COLUMNS = {
            CallLog.Locations._ID,
            CallLog.Locations.LATITUDE,
            CallLog.Locations.LONGITUDE,
    };

    @Override
    public Cursor queryInner(Uri uri, @Nullable String[] projection, @Nullable String selection,
                             @Nullable String[] selectionArgs, @Nullable String sortOrder) {
        return new MatrixCursor(projection != null ? projection : COLUMNS, 0);
    }
}
