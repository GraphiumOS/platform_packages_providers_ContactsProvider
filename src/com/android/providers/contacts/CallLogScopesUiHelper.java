package com.android.providers.contacts;

import android.content.Context;
import android.content.pm.GosPackageState;
import android.content.res.Resources;
import android.database.Cursor;
import android.ext.callscopes.CallLogScope;
import android.ext.callscopes.CallLogScopesApi;
import android.ext.callscopes.CallLogScopesStorage;
import android.net.Uri;
import android.os.Bundle;
import android.provider.BaseColumns;
import android.provider.CallLog.Calls;
import android.provider.ContactsContract;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import android.text.TextUtils;
import android.text.format.DateUtils;

import java.util.ArrayList;

import static android.ext.callscopes.CallLogScope.TYPE_CALL;
import static android.ext.callscopes.CallLogScope.TYPE_CONTACT;
import static android.ext.callscopes.CallLogScope.TYPE_NUMBER;
import static com.android.providers.contacts.ScopedCallLogProvider.getUri;

// Helper methods for the Call Log Scopes UI in PermissionController. All methods are called with
// cleared calling identity, after the caller was checked to be PermissionController.
class CallLogScopesUiHelper {
    private static final int MAX_RECENT_CALLS = 100;

    private static final String[] CALL_PROJECTION = {
            Calls._ID,
            Calls.NUMBER,
            Calls.NUMBER_PRESENTATION,
            Calls.CACHED_NAME,
            Calls.TYPE,
            Calls.DATE,
    };

    static Bundle getAppScopesViewModel(ScopedCallLogProvider p, String packageName) {
        Context ctx = p.requireContext();
        CallLogScopesStorage scopes = CallLogScopesStorage
                .deserialize(GosPackageState.get(packageName, ctx.getUser()));

        var result = new Bundle();

        for (int type = 0; type < CallLogScope.TYPE_COUNT; ++type) {
            long[] ids = scopes.getIds(type);
            var list = new ArrayList<CallLogScope>(ids.length);

            for (long id : ids) {
                CallLogScope scope = switch (type) {
                    case TYPE_CALL -> getCallScope(p, id);
                    case TYPE_CONTACT -> getContactScope(p, id);
                    case TYPE_NUMBER -> getNumberScope(p, id);
                    default -> throw new IllegalStateException();
                };
                // title == null means that the item was deleted, UI shows it as a missing item
                list.add(scope != null ? scope : new CallLogScope(type, id, null, null, null));
            }

            if (!list.isEmpty()) {
                result.putParcelableArrayList(Integer.toString(type), list);
            }
        }

        return result;
    }

    static Bundle getRecentCalls(ScopedCallLogProvider p) {
        Uri uri = Calls.CONTENT_URI.buildUpon()
                .appendQueryParameter(Calls.LIMIT_PARAM_KEY, Integer.toString(MAX_RECENT_CALLS))
                .build();
        var list = new ArrayList<CallLogScope>();
        try (Cursor c = p.callLogProvider().query(uri, CALL_PROJECTION, null, null,
                Calls.DATE + " DESC")) {
            if (c != null) {
                // called directly, not through Binder, cursor position might have been moved
                c.moveToPosition(-1);
                while (c.moveToNext()) {
                    list.add(callScopeFromCursor(p.requireContext(), c));
                }
            }
        }
        var res = new Bundle();
        res.putParcelableArrayList(CallLogScopesApi.KEY_RESULT, list);
        return res;
    }

    private static CallLogScope getCallScope(ScopedCallLogProvider p, long callId) {
        try (Cursor c = p.callLogProvider().query(getUri(Calls.CONTENT_URI, callId),
                CALL_PROJECTION, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                return callScopeFromCursor(p.requireContext(), c);
            }
        }
        return null;
    }

    private static CallLogScope callScopeFromCursor(Context ctx, Cursor c) {
        long id = c.getLong(0);
        String number = c.getString(1);
        int presentation = c.getInt(2);
        String cachedName = c.getString(3);
        int callType = c.getInt(4);
        long date = c.getLong(5);

        String formattedNumber = presentation == Calls.PRESENTATION_ALLOWED
                && !TextUtils.isEmpty(number)
                ? number : ctx.getString(R.string.callscopes_unknown_number);

        String title;
        String summary;
        String dateStr = DateUtils.formatDateTime(ctx, date, DateUtils.FORMAT_SHOW_DATE
                | DateUtils.FORMAT_SHOW_TIME | DateUtils.FORMAT_ABBREV_ALL);
        String typeStr = ctx.getString(getCallTypeLabel(callType));
        if (!TextUtils.isEmpty(cachedName)) {
            title = cachedName;
            summary = formattedNumber + "\n" + typeStr + " · " + dateStr;
        } else {
            title = formattedNumber;
            summary = typeStr + " · " + dateStr;
        }
        return new CallLogScope(TYPE_CALL, id, title, summary, null);
    }

    private static int getCallTypeLabel(int callType) {
        return switch (callType) {
            case Calls.INCOMING_TYPE -> R.string.callscopes_call_type_incoming;
            case Calls.OUTGOING_TYPE -> R.string.callscopes_call_type_outgoing;
            case Calls.MISSED_TYPE -> R.string.callscopes_call_type_missed;
            case Calls.VOICEMAIL_TYPE -> R.string.callscopes_call_type_voicemail;
            case Calls.REJECTED_TYPE -> R.string.callscopes_call_type_rejected;
            case Calls.BLOCKED_TYPE -> R.string.callscopes_call_type_blocked;
            case Calls.ANSWERED_EXTERNALLY_TYPE -> R.string.callscopes_call_type_answered_externally;
            default -> R.string.callscopes_call_type_other;
        };
    }

    private static CallLogScope getContactScope(ScopedCallLogProvider p, long contactId) {
        Uri uri = getUri(ContactsContract.Contacts.CONTENT_URI, contactId);
        String[] proj = { ContactsContract.Contacts.DISPLAY_NAME_PRIMARY };
        try (Cursor c = p.contactsProvider().query(uri, proj, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String name = c.getString(0);
                return new CallLogScope(TYPE_CONTACT, contactId, name != null ? name : "",
                        null, uri);
            }
        }
        return null;
    }

    private static CallLogScope getNumberScope(ScopedCallLogProvider p, long dataId) {
        String[] proj = { Phone.NUMBER, Phone.TYPE, Phone.LABEL, Phone.DISPLAY_NAME_PRIMARY,
                Phone.CONTACT_ID };
        String sel = BaseColumns._ID + "=" + dataId;
        try (Cursor c = p.contactsProvider().query(Phone.CONTENT_URI, proj, sel, null, null)) {
            if (c != null && c.moveToFirst()) {
                String number = c.getString(0);
                Resources res = p.requireContext().getResources();
                CharSequence typeLabel = Phone.getTypeLabel(res, c.getInt(1), c.getString(2));
                String name = c.getString(3);
                long contactId = c.getLong(4);
                return new CallLogScope(TYPE_NUMBER, dataId,
                        name != null ? name : number,
                        typeLabel + ": " + number,
                        getUri(ContactsContract.Contacts.CONTENT_URI, contactId));
            }
        }
        return null;
    }
}
