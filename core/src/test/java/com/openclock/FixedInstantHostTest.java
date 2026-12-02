package com.openclock;

import com.openclock.companion.CompanionProtocol;
import org.json.JSONArray;
import org.json.JSONObject;

/** Focused JVM checks for the retired fixed-instant boundary. */
public final class FixedInstantHostTest {
    private static final String ALARM_UUID = "11111111-1111-4111-8111-111111111111";
    private static final String OPERATION_UUID = "22222222-2222-4222-8222-222222222222";

    public static void main(String[] args) throws Exception {
        rejectsFixedStorageRows();
        acceptsNamedZoneStateWithHistoricalFixedReceipt();
        rejectsFixedSnapshotRows();
        acceptsNamedZoneSnapshot();
        schedulesNamedZoneWallTime();
        rejectsRetiredFixedApi();
        System.out.println("FixedInstantHostTest: PASS");
    }

    private static void rejectsFixedStorageRows() throws Exception {
        for (String key : new String[]{"_targetAt", "targetAt"}) {
            JSONObject state = namedZoneState();
            state.getJSONArray("alarms").getJSONObject(0).put(key, 120_000L);
            expect(IllegalStateException.class, () -> AlarmIdentity.validateState(state));
        }
        expect(IllegalArgumentException.class, () -> AlarmStoreCodec.canonical(
                namedZoneAlarm().put("targetAt", 120_000L), null, 1, new JSONArray()));
    }

    private static void acceptsNamedZoneStateWithHistoricalFixedReceipt() throws Exception {
        JSONObject state = namedZoneState();
        JSONObject request = new JSONObject().put("op", "alarms.v2.createAbsolute")
                .put("alarmUuid", ALARM_UUID).put("operationId", OPERATION_UUID)
                .put("issuedAt", 1_000L).put("expiresAt", 60_000L).put("targetAt", 61_000L);
        JSONObject alarm = new JSONObject().put("id", 7).put("revision", 1)
                .put("uuid", ALARM_UUID).put("enabled", true)
                .put("schedulingError", JSONObject.NULL).put("targetAt", 61_000L)
                .put("nextTriggerAt", 61_000L).put("snoozedUntil", 0)
                .put("days", new JSONArray());
        JSONObject receipt = new JSONObject().put("operationId", OPERATION_UUID)
                .put("binding", request.toString()).put("issuedAt", 1_000L).put("expiresAt", 60_000L)
                .put("response", new JSONObject().put("operationId", OPERATION_UUID)
                        .put("ok", true).put("alarm", alarm));
        state.put("_binderClosedThrough", 0).put("_binderOperations", new JSONArray().put(receipt));
        AlarmIdentity.validateState(state);
    }

    private static void rejectsFixedSnapshotRows() throws Exception {
        for (String array : new String[]{"alarms", "active", "phoneFallbacks"}) {
            JSONObject snapshot = namedZoneSnapshot();
            snapshot.getJSONArray(array).put(new JSONObject().put("targetAt", 120_000L));
            expect(IllegalArgumentException.class,
                    () -> CompanionProtocol.validateSnapshot(snapshot));
            expect(IllegalArgumentException.class,
                    () -> FixedInstantSnapshot.validate(snapshot));
        }
    }

    private static void acceptsNamedZoneSnapshot() throws Exception {
        JSONObject snapshot = namedZoneSnapshot();
        if (CompanionProtocol.validateSnapshot(snapshot) != snapshot
                || FixedInstantSnapshot.validate(snapshot) != snapshot)
            throw new AssertionError("Normal snapshot changed during validation");
    }

    private static void schedulesNamedZoneWallTime() throws Exception {
        java.time.ZoneId zone = AlarmTimes.zone(namedZoneAlarm());
        long now = java.time.Instant.parse("2026-01-01T00:00:00Z").toEpochMilli();
        long expected = java.time.Instant.parse("2026-01-02T07:30:00Z").toEpochMilli();
        long actual = AlarmTimes.next(8, 30, "2026-01-02", java.util.Collections.emptySet(), now, zone);
        if (actual != expected) throw new AssertionError("Named zone scheduled at " + actual);
        expect(IllegalArgumentException.class, () -> AlarmTimes.next(2, 30, "2026-03-29",
                java.util.Collections.emptySet(), now, zone));
    }

    private static void rejectsRetiredFixedApi() throws Exception {
        for (String operation : new String[]{"alarms.v2.absolute.capabilities", "alarms.v2.createAbsolute"}) {
            synchronized (AlarmStore.class) {
                AlarmV2.Failure failure = expect(AlarmV2.Failure.class,
                        () -> AlarmV2.dispatch(null, new JSONObject().put("op", operation)));
                if (!"UNKNOWN_OPERATION".equals(failure.code))
                    throw new AssertionError("Unexpected API failure: " + failure.code);
            }
        }
    }

    private static JSONObject namedZoneState() {
        return new JSONObject().put("schemaVersion", AlarmStoreRepository.SCHEMA_VERSION)
                .put("alarms", new JSONArray().put(new JSONObject().put("id", 1)
                        .put("_uuid", "33333333-3333-4333-8333-333333333333")
                        .put("_revision", 1).put("timeZone", "Europe/Zurich")
                        .put("hour", 8).put("minute", 30)))
                .put("groups", new JSONArray()).put("nextId", 2);
    }

    private static JSONObject namedZoneAlarm() {
        return new JSONObject().put("hour", 8).put("minute", 30)
                .put("days", new JSONArray()).put("timeZone", "Europe/Zurich");
    }

    private static JSONObject namedZoneSnapshot() {
        return new JSONObject().put("alarms", new JSONArray().put(namedZoneAlarm()))
                .put("active", new JSONArray()).put("phoneFallbacks", new JSONArray());
    }

    private interface Checked { void run() throws Exception; }

    private static <T extends Throwable> T expect(Class<T> type, Checked action) throws Exception {
        try { action.run(); }
        catch (Throwable failure) {
            if (type.isInstance(failure)) return type.cast(failure);
            throw new AssertionError("Expected " + type.getSimpleName() + ", got " + failure, failure);
        }
        throw new AssertionError("Expected " + type.getSimpleName());
    }

    private FixedInstantHostTest() { }
}
