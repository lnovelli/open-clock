package com.openclock.companion;

import android.util.JsonReader;
import android.util.JsonToken;

import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import org.json.JSONObject;
import org.json.JSONArray;

/** Strict, side-independent v3 companion wire contract. */
public final class CompanionProtocol {
    public static final int VERSION = 3;
    public static final String COMMAND_PATH = "/openclock/v3/command";
    public static final String SNAPSHOT_PATH = "/openclock/v3/snapshot";
    public static final String SNAPSHOT_CHUNK_PREFIX = SNAPSHOT_PATH + "/";
    public static final String PHONE_CAPABILITY = "openclock_phone_v3";
    public static final String WATCH_CAPABILITY = "openclock_watch_v3";

    public static final String REQUEST_SNAPSHOT = "request_snapshot";
    public static final String COMMAND = "alarm_command";
    public static final String CREATE = "create";
    public static final String CREATE_STATUS = "create_status";
    public static final String MUTATE = "mutate";
    public static final String MUTATE_STATUS = "mutate_status";
    public static final String SNOOZE = "snooze";
    public static final String SNOOZE_STATUS = "snooze_status";
    public static final String DISMISS_ALL = "dismiss_all";
    public static final String PHONE_DISMISSED = "phone_dismissed";

    public static final int RECEIPT_CAPACITY = 128;
    public static final long WRITE_WINDOW = 15_000L;
    public static final long LOOKUP_RETENTION = 48 * 60 * 60_000L;
    public static final long COMMAND_LIFETIME = 20_000L;
    private static final long MAX_MESSAGE = 16 * 1024L;
    private static final Set<String> OPERATIONS = new HashSet<>(Arrays.asList(
            REQUEST_SNAPSHOT, COMMAND, CREATE, CREATE_STATUS, MUTATE, MUTATE_STATUS,
            SNOOZE, SNOOZE_STATUS, DISMISS_ALL, PHONE_DISMISSED));
    private static final Set<String> ROOT_KEYS = new HashSet<>(Arrays.asList(
            "version", "operation", "requestId", "owner", "epoch", "issuedAt",
            "expiresAt", "identity", "payload", "result"));
    private static final Set<String> IDENTITY_KEYS = new HashSet<>(Arrays.asList(
            "alarmId", "sessionToken", "occurrenceId"));

    public static final class Message {
        public final String operation, requestId, owner, epoch;
        public final long issuedAt, expiresAt;
        public final JSONObject identity, payload, result;

        Message(String operation, String requestId, String owner, String epoch,
                long issuedAt, long expiresAt, JSONObject identity, JSONObject payload,
                JSONObject result) {
            this.operation = operation;
            this.requestId = requestId;
            this.owner = owner;
            this.epoch = epoch;
            this.issuedAt = issuedAt;
            this.expiresAt = expiresAt;
            this.identity = identity;
            this.payload = payload;
            this.result = result;
        }

        public long alarmId() throws Exception { return integer(identity, "alarmId"); }
        public String sessionToken() { return identity.optString("sessionToken", ""); }
        public String occurrenceId() { return identity.optString("occurrenceId", ""); }
        public boolean reply() { return result != null; }

        public JSONObject snoozeRequest() throws Exception {
            if (!SNOOZE.equals(operation) && !SNOOZE_STATUS.equals(operation))
                throw new IllegalArgumentException("Not a snooze request");
            return new JSONObject().put("version", VERSION).put("requestId", requestId)
                    .put("owner", owner).put("epoch", epoch).put("id", alarmId())
                    .put("token", sessionToken()).put("occurrenceId", occurrenceId())
                    .put("minutes", integer(payload, "minutes")).put("issuedAt",
                    payload.has("requestIssuedAt") ? integer(payload,"requestIssuedAt") : issuedAt);
        }
    }

    public static Message request(String operation, String requestId, String owner, String epoch,
            long issuedAt, long expiresAt, JSONObject identity, JSONObject payload) throws Exception {
        return message(operation, requestId, owner, epoch, issuedAt, expiresAt, identity, payload, null);
    }

    public static Message result(Message request, JSONObject result) throws Exception {
        return message(request.operation, request.requestId, request.owner, request.epoch,
                request.issuedAt, request.expiresAt, request.identity, request.payload, result);
    }

    public static byte[] encode(Message message) throws Exception {
        validate(message);
        return new JSONObject().put("version", VERSION).put("operation", message.operation)
                .put("requestId", message.requestId).put("owner", message.owner).put("epoch", message.epoch)
                .put("issuedAt", message.issuedAt).put("expiresAt", message.expiresAt)
                .put("identity", message.identity).put("payload", message.payload)
                .put("result", message.result == null ? JSONObject.NULL : message.result)
                .toString().getBytes(StandardCharsets.UTF_8);
    }

    public static Message decode(byte[] bytes) throws Exception {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_MESSAGE)
            throw new IllegalArgumentException("Invalid companion message size");
        String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        rejectDuplicateKeys(text);
        JSONObject root = new JSONObject(text);
        requireKeys(root, ROOT_KEYS);
        if (integer(root, "version") != VERSION) throw new IllegalArgumentException("Wrong protocol version");
        JSONObject identity = root.getJSONObject("identity"), payload = root.getJSONObject("payload");
        requireAllowed(identity, IDENTITY_KEYS);
        Object rawResult = root.get("result");
        JSONObject result = rawResult == JSONObject.NULL ? null : root.getJSONObject("result");
        Message message = message(root.getString("operation"), root.getString("requestId"),
                root.getString("owner"), root.getString("epoch"), integer(root, "issuedAt"),
                integer(root, "expiresAt"), identity, payload, result);
        validate(message);
        return message;
    }

    public static boolean uuid(String value) {
        if (value == null) return false;
        try { return UUID.fromString(value).toString().equals(value); }
        catch (RuntimeException invalid) { return false; }
    }

    public static long integer(JSONObject object, String key) throws Exception {
        Object value = object.get(key);
        if (!(value instanceof Number)) throw new IllegalArgumentException("Invalid integer");
        return new java.math.BigDecimal(value.toString()).longValueExact();
    }

    /** V3 snapshots contain wall-clock schedules only. Reject fixed-instant
     * records rather than allowing a peer to reinterpret them as local time. */
    public static JSONObject validateSnapshot(JSONObject snapshot) throws Exception {
        JSONArray alarms = snapshot.getJSONArray("alarms");
        JSONArray active = snapshot.getJSONArray("active");
        JSONArray fallbacks = snapshot.optJSONArray("phoneFallbacks");
        if (alarms.length() > 500 || active.length() > 500
                || (fallbacks != null && fallbacks.length() > 500))
            throw new IllegalArgumentException("Too many phone alarms");
        JSONArray[] alarmRows = fallbacks == null
                ? new JSONArray[]{alarms, active} : new JSONArray[]{alarms, active, fallbacks};
        for (JSONArray rows : alarmRows) {
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.getJSONObject(i);
                if (row.has("targetAt") || row.has("_targetAt"))
                    throw new IllegalArgumentException("Unsupported fixed-instant alarm");
            }
        }
        return snapshot;
    }

    public static boolean sameSnooze(JSONObject first, JSONObject second) {
        for (String key : new String[]{"version", "owner", "requestId", "epoch", "id",
                "token", "occurrenceId", "minutes", "issuedAt"})
            if (!String.valueOf(first.opt(key)).equals(String.valueOf(second.opt(key)))) return false;
        return true;
    }

    public static void validateSnooze(JSONObject request) throws Exception {
        if (request.length() != 9 || !(request.opt("owner") instanceof String)
                || request.getString("owner").isEmpty() || request.getString("owner").length() > 256
                || integer(request, "version") != VERSION || !uuid(request.getString("requestId"))
                || !uuid(request.getString("epoch")) || !uuid(request.getString("token"))
                || !uuid(request.getString("occurrenceId")) || integer(request, "id") < 1
                || integer(request, "minutes") < 1 || integer(request, "minutes") > 1440
                || integer(request, "issuedAt") < 1)
            throw new IllegalArgumentException("Invalid snooze request");
    }

    private static Message message(String operation, String requestId, String owner, String epoch,
            long issuedAt, long expiresAt, JSONObject identity, JSONObject payload, JSONObject result) {
        return new Message(operation, requestId, owner, epoch, issuedAt, expiresAt,
                identity == null ? new JSONObject() : identity,
                payload == null ? new JSONObject() : payload, result);
    }

    private static void validate(Message message) throws Exception {
        if (!OPERATIONS.contains(message.operation) || !uuid(message.requestId)
                || message.owner == null || message.owner.isEmpty() || message.owner.length() > 256
                || !uuid(message.epoch) || message.issuedAt < 1
                || message.issuedAt > Long.MAX_VALUE - 10 * 60_000L
                || message.expiresAt <= message.issuedAt
                || message.expiresAt > message.issuedAt + 10 * 60_000L)
            throw new IllegalArgumentException("Invalid companion envelope");
        requireAllowed(message.identity, IDENTITY_KEYS);
        if (message.identity.has("alarmId") && integer(message.identity, "alarmId") < 1)
            throw new IllegalArgumentException("Invalid alarm identity");
        if (message.identity.has("sessionToken") && !uuid(message.identity.getString("sessionToken")))
            throw new IllegalArgumentException("Invalid session token");
        if (message.identity.has("occurrenceId") && !uuid(message.identity.getString("occurrenceId")))
            throw new IllegalArgumentException("Invalid occurrence identity");
        int identityCount = message.identity.length();
        if (identityCount != 0 && identityCount != 3)
            throw new IllegalArgumentException("Incomplete occurrence identity");
    }

    private static void requireAllowed(JSONObject object, Set<String> allowed) {
        java.util.Iterator<String> keys = object.keys();
        while (keys.hasNext()) if (!allowed.contains(keys.next()))
            throw new IllegalArgumentException("Unknown companion field");
    }

    private static void requireKeys(JSONObject object, Set<String> expected) {
        requireAllowed(object, expected);
        if (object.length() != expected.size()) throw new IllegalArgumentException("Incomplete companion envelope");
    }

    private static void rejectDuplicateKeys(String text) throws Exception {
        JsonReader reader = new JsonReader(new StringReader(text));
        reader.setLenient(false);
        scan(reader);
        if (reader.peek() != JsonToken.END_DOCUMENT) throw new IllegalArgumentException("Trailing JSON");
        reader.close();
    }

    private static void scan(JsonReader reader) throws Exception {
        switch (reader.peek()) {
            case BEGIN_OBJECT:
                reader.beginObject();
                Set<String> keys = new HashSet<>();
                while (reader.hasNext()) {
                    String key = reader.nextName();
                    if (!keys.add(key)) throw new IllegalArgumentException("Duplicate JSON field");
                    scan(reader);
                }
                reader.endObject(); break;
            case BEGIN_ARRAY:
                reader.beginArray(); while (reader.hasNext()) scan(reader); reader.endArray(); break;
            case STRING: reader.nextString(); break;
            case NUMBER: reader.nextString(); break;
            case BOOLEAN: reader.nextBoolean(); break;
            case NULL: reader.nextNull(); break;
            default: throw new IllegalArgumentException("Invalid JSON token");
        }
    }

    private CompanionProtocol() { }
}
