package com.android.providers.contacts;

import android.Manifest;
import android.annotation.Nullable;
import android.content.ContentProvider;
import android.content.IContentProvider;
import android.content.pm.GosPackageState;
import android.content.pm.GosPackageStateFlag;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.ext.callscopes.CallLogScopesApi;
import android.ext.callscopes.CallLogScopesStorage;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.provider.BaseColumns;
import android.provider.CallLog;
import android.provider.CallLog.Calls;
import android.provider.ContactsContract;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import android.text.TextUtils;
import android.util.ArraySet;
import android.util.Log;
import android.util.LongArray;

import com.android.internal.app.RedirectedContentProvider;
import com.android.internal.util.ArrayUtils;

import java.util.Arrays;
import java.util.Objects;

import static android.ext.callscopes.CallLogScope.TYPE_CALL;
import static android.ext.callscopes.CallLogScope.TYPE_CONTACT;
import static android.ext.callscopes.CallLogScope.TYPE_NUMBER;

/**
 * Call log provider for apps that have Call Log Scopes enabled. It returns only the calls that
 * the user has allowed, and is read-only: writes are silently ignored by
 * {@link RedirectedContentProvider}.
 */
public class ScopedCallLogProvider extends RedirectedContentProvider {

    @Override
    public boolean onCreate() {
        TAG = "ScopedCallLogProvider";
        authorityOverride = CallLog.AUTHORITY;

        super.onCreate();
        return true;
    }

    private volatile CallLogProvider cachedCallLogProvider;
    private volatile ContactsProvider2 cachedContactsProvider;

    CallLogProvider callLogProvider() {
        CallLogProvider res = cachedCallLogProvider;
        if (res != null) {
            return res;
        }
        synchronized (this) {
            res = cachedCallLogProvider;
            if (res == null) {
                res = (CallLogProvider) acquireLocalProvider(CallLog.AUTHORITY);
                cachedCallLogProvider = res;
            }
            return res;
        }
    }

    ContactsProvider2 contactsProvider() {
        ContactsProvider2 res = cachedContactsProvider;
        if (res != null) {
            return res;
        }
        synchronized (this) {
            res = cachedContactsProvider;
            if (res == null) {
                res = (ContactsProvider2) acquireLocalProvider(ContactsContract.AUTHORITY);
                cachedContactsProvider = res;
            }
            return res;
        }
    }

    private ContentProvider acquireLocalProvider(String authority) {
        IContentProvider iprovider = requireContext().getContentResolver().acquireProvider(authority);
        return Objects.requireNonNull(ContentProvider.coerceToLocalContentProvider(iprovider));
    }

    private static void checkAccess(GosPackageState ps) {
        if (!ps.hasFlag(GosPackageStateFlag.CALL_LOG_SCOPES_ENABLED)) {
            throw new SecurityException();
        }
    }

    private GosPackageState getCallerGosPackageState() {
        return GosPackageState.get(Objects.requireNonNull(getCallingPackage()),
                requireContext().getUser());
    }

    @Override
    public Cursor queryInner(Uri uri, @Nullable String[] projection, @Nullable String selection,
                             @Nullable String[] selectionArgs, @Nullable String sortOrder) {
        GosPackageState callerPackageState = getCallerGosPackageState();
        checkAccess(callerPackageState);

        CallLogScopesStorage storage = CallLogScopesStorage.deserialize(callerPackageState);

        Uri sanitizedUri = sanitizeUri(uri);
        final long[] allowedCallIds;
        if (sanitizedUri == null) {
            // unsupported URI (e.g. calls/voip): return an empty cursor with the regular columns
            sanitizedUri = Calls.CONTENT_URI;
            allowedCallIds = new long[0];
        } else {
            // computed with cleared calling identity: the caller doesn't have access to the
            // contacts provider and to the call log provider
            allowedCallIds = Binder.withCleanCallingIdentity(() -> getAllowedCallIds(storage));
        }

        // LIMIT and OFFSET are applied after filtering, see below
        int limit = getIntParam(uri, Calls.LIMIT_PARAM_KEY);
        int offset = getIntParam(uri, Calls.OFFSET_PARAM_KEY);

        // The _id column is needed for filtering. It's removed from the result if the caller
        // didn't request it.
        String[] queryProjection = projection;
        boolean addedIdColumn = false;
        if (projection != null && !ArrayUtils.contains(projection, BaseColumns._ID)) {
            queryProjection = ArrayUtils.appendElement(String.class, projection, BaseColumns._ID);
            addedIdColumn = true;
        }

        // The query is performed with the caller's identity, which makes CallLogProvider apply
        // strict SQL grammar checks to the caller-supplied projection, selection and sort order,
        // and exclude voicemails.
        //
        // Allowed call IDs are intentionally not added to the selection: the caller-supplied
        // selection could escape from a combined selection (e.g. "1) OR (1"), since strict
        // grammar checks see only the combined string. Filtering is done on the results instead.
        try (Cursor c = callLogProvider().query(sanitizedUri, queryProjection, selection,
                selectionArgs, sortOrder)) {
            if (c == null) {
                return null;
            }
            // create a new cursor to prevent direct connection between the caller and the call
            // log provider, and to remove cursor extras
            return filterCursor(c, allowedCallIds, addedIdColumn, limit, offset);
        }
    }

    private static int getIntParam(Uri uri, String key) {
        String value = uri.getQueryParameter(key);
        if (value == null) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(value));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid " + key + " param: " + value);
        }
    }

    private static final int URI_CALLS = 0;
    private static final int URI_CALLS_ID = 1;
    private static final int URI_CALLS_FILTER = 2;

    /**
     * Rebuilds the URI from known-safe parts. Only query parameters that don't affect access
     * control are kept: e.g. the allow_voicemails parameter is dropped. LIMIT and OFFSET are
     * dropped too, since they are applied after filtering.
     *
     * @return null for unsupported URIs (e.g. calls/voip, call composer pictures)
     */
    @Nullable
    private static Uri sanitizeUri(Uri uri) {
        var b = new Uri.Builder()
                .scheme("content")
                .authority(CallLog.AUTHORITY)
                .appendPath("calls");

        var segments = uri.getPathSegments();
        int type = URI_CALLS;
        if (segments.size() == 2 && "calls".equals(segments.get(0))
                && TextUtils.isDigitsOnly(segments.get(1))) {
            type = URI_CALLS_ID;
        } else if (segments.size() == 3 && "calls".equals(segments.get(0))
                && "filter".equals(segments.get(1))) {
            type = URI_CALLS_FILTER;
        } else if (!(segments.size() == 1 && "calls".equals(segments.get(0)))) {
            return null;
        }

        switch (type) {
            case URI_CALLS_ID -> b.appendPath(segments.get(1));
            case URI_CALLS_FILTER -> b.appendPath("filter").appendPath(segments.get(2));
        }

        String includeVoip = uri.getQueryParameter(Calls.INCLUDE_VOIP_CALLS_PARAM_KEY);
        if (includeVoip != null) {
            b.appendQueryParameter(Calls.INCLUDE_VOIP_CALLS_PARAM_KEY, includeVoip);
        }
        return b.build();
    }

    private static final int CHARS_PER_ID = 20;
    private static final int DEFAULT_IDS_ARR_LEN = 50;

    /** Must be called with cleared calling identity. */
    long[] getAllowedCallIds(CallLogScopesStorage storage) {
        var ids = new LongArray(DEFAULT_IDS_ARR_LEN);
        ids.addAll(storage.getIds(TYPE_CALL));

        for (String number : getAllowedNumbers(storage)) {
            Uri uri = Uri.withAppendedPath(Calls.CONTENT_FILTER_URI, Uri.encode(number));
            long[] numberCallIds = queryIds(callLogProvider(), uri,
                    new String[] { BaseColumns._ID }, null);
            if (DEBUG) Log.d(TAG, "number " + number + " -> call IDs " + Arrays.toString(numberCallIds));
            ids.addAll(numberCallIds);
        }
        if (DEBUG) Log.d(TAG, "allowed call IDs " + Arrays.toString(ids.toArray()));
        return ids.toArray();
    }

    /** Phone numbers of TYPE_NUMBER and TYPE_CONTACT scopes. Must be called with cleared identity. */
    private ArraySet<String> getAllowedNumbers(CallLogScopesStorage storage) {
        var res = new ArraySet<String>();
        String[] proj = { Phone.NUMBER };

        long[] dataIds = storage.getIds(TYPE_NUMBER);
        if (dataIds.length != 0) {
            var sel = new StringBuilder();
            sel.append(BaseColumns._ID);
            appendSelectionList(dataIds, sel);
            queryStrings(contactsProvider(), Phone.CONTENT_URI, proj, sel.toString(), res);
        }

        long[] contactIds = storage.getIds(TYPE_CONTACT);
        if (contactIds.length != 0) {
            var sel = new StringBuilder();
            sel.append(Phone.CONTACT_ID);
            appendSelectionList(contactIds, sel);
            queryStrings(contactsProvider(), Phone.CONTENT_URI, proj, sel.toString(), res);
        }

        return res;
    }

    private static long[] queryIds(ContentProvider provider, Uri uri, String[] projection,
            @Nullable String selection) {
        try (Cursor c = provider.query(uri, projection, selection, null, null)) {
            if (c == null) {
                return new long[0];
            }
            var arr = new LongArray(c.getCount());
            // the provider is called directly, not through Binder: the cursor position might
            // have been moved by the provider (e.g. CallLogProvider moves it for filter queries)
            c.moveToPosition(-1);
            while (c.moveToNext()) {
                arr.add(c.getLong(0));
            }
            return arr.toArray();
        }
    }

    private static void queryStrings(ContentProvider provider, Uri uri, String[] projection,
            String selection, ArraySet<String> dst) {
        try (Cursor c = provider.query(uri, projection, selection, null, null)) {
            if (c == null) {
                return;
            }
            c.moveToPosition(-1);
            while (c.moveToNext()) {
                String s = c.getString(0);
                if (!TextUtils.isEmpty(s)) {
                    dst.add(s);
                }
            }
        }
    }

    static void appendSelectionList(long[] ids, StringBuilder dst) {
        ids = ids.clone();
        // needed for detecting duplicates
        Arrays.sort(ids);

        dst.ensureCapacity(dst.length() + 10 + (CHARS_PER_ID * ids.length));
        dst.append(" IN (");

        boolean firstIteration = true;
        long prevId = 0;
        for (long id : ids) {
            if (firstIteration) {
                firstIteration = false;
            } else {
                if (prevId == id) {
                    continue;
                }
                dst.append(',');
            }
            dst.append(id);
            prevId = id;
        }

        dst.append(')');
    }

    private MatrixCursor filterCursor(Cursor c, long[] allowedCallIds, boolean removeIdColumn,
            int limit, int offset) {
        final String[] srcColumnNames = c.getColumnNames();
        final int idColumnIdx = c.getColumnIndexOrThrow(BaseColumns._ID);

        final String[] columnNames;
        if (removeIdColumn) {
            columnNames = ArrayUtils.removeElement(String.class, srcColumnNames, BaseColumns._ID);
        } else {
            columnNames = srcColumnNames;
        }
        final int columnCount = columnNames.length;

        var mc = new MatrixCursor(columnNames);

        if (allowedCallIds.length != 0) {
            long[] sortedIds = allowedCallIds.clone();
            Arrays.sort(sortedIds);

            Object[] row = new Object[columnCount];
            int skipped = 0;
            int added = 0;

            // see queryIds()
            c.moveToPosition(-1);
            while (c.moveToNext()) {
                if (Arrays.binarySearch(sortedIds, c.getLong(idColumnIdx)) < 0) {
                    continue;
                }
                if (skipped < offset) {
                    ++skipped;
                    continue;
                }
                if (limit > 0 && added >= limit) {
                    break;
                }
                int dst = 0;
                for (int i = 0; i < srcColumnNames.length; ++i) {
                    if (removeIdColumn && i == idColumnIdx) {
                        continue;
                    }
                    row[dst++] = switch (c.getType(i)) {
                        case Cursor.FIELD_TYPE_INTEGER -> Long.valueOf(c.getLong(i));
                        case Cursor.FIELD_TYPE_FLOAT -> Double.valueOf(c.getDouble(i));
                        case Cursor.FIELD_TYPE_STRING -> c.getString(i);
                        case Cursor.FIELD_TYPE_BLOB -> c.getBlob(i);
                        default -> null;
                    };
                }
                mc.addRow(row);
                ++added;
            }
        }

        mc.setNotificationUri(requireContext().getContentResolver(), CallLog.CONTENT_URI);
        return mc;
    }

    private void checkCallLogScopesUiCaller() {
        // UI is implemented in PermissionController
        requireContext().enforceCallingPermission(Manifest.permission.GRANT_RUNTIME_PERMISSIONS, null);
    }

    @Nullable
    @Override
    public Bundle call(String method, @Nullable String arg, @Nullable Bundle extras) {
        Bundle superRes = super.call(method, arg, extras);

        switch (method) {
            case CallLogScopesApi.METHOD_GET_VIEW_MODEL: {
                checkCallLogScopesUiCaller();
                Objects.requireNonNull(arg);
                return Binder.withCleanCallingIdentity(() ->
                        CallLogScopesUiHelper.getAppScopesViewModel(this, arg));
            }
            case CallLogScopesApi.METHOD_GET_RECENT_CALLS: {
                checkCallLogScopesUiCaller();
                return Binder.withCleanCallingIdentity(() ->
                        CallLogScopesUiHelper.getRecentCalls(this));
            }
        }

        return superRes;
    }

    static Uri getUri(Uri base, long id) {
        return base.buildUpon().appendPath(Long.toString(id)).build();
    }

}
