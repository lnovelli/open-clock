package com.openclock;

import java.util.Objects;
import java.util.UUID;

/** Immutable exact identity for one published phone occurrence. */
final class PhoneOccurrenceKey {
    final String ownerNode;
    final String publisherEpoch;
    final long alarmId;
    final String sessionToken;
    final String occurrenceId;

    private PhoneOccurrenceKey(String ownerNode, String publisherEpoch, long alarmId,
                                String sessionToken, String occurrenceId) {
        this.ownerNode = ownerNode;
        this.publisherEpoch = publisherEpoch;
        this.alarmId = alarmId;
        this.sessionToken = sessionToken;
        this.occurrenceId = occurrenceId;
    }

    static PhoneOccurrenceKey of(String ownerNode, String publisherEpoch, long alarmId,
                                 String sessionToken, String occurrenceId) {
        if (ownerNode == null || ownerNode.isEmpty() || ownerNode.length() > 256 || alarmId <= 0
                || !canonicalUuid(publisherEpoch) || !canonicalUuid(sessionToken)
                || !canonicalUuid(occurrenceId)) return null;
        return new PhoneOccurrenceKey(ownerNode, publisherEpoch, alarmId, sessionToken, occurrenceId);
    }

    static PhoneOccurrenceKey fromMirror(org.json.JSONObject identity) {
        if (identity == null) return null;
        return of(identity.optString("node", ""), identity.optString("epoch", ""),
                identity.optLong("id", -1), identity.optString("token", ""),
                identity.optString("occurrenceId", ""));
    }

    static PhoneOccurrenceKey fromSnoozeRecord(org.json.JSONObject record) {
        if (record == null) return null;
        String token = record.optString("phoneToken", record.optString("token", ""));
        return of(record.optString("node", ""), record.optString("epoch", ""),
                record.optLong("phoneId", record.optLong("id", -1)), token,
                record.optString("occurrenceId", ""));
    }

    org.json.JSONObject journalIdentity(long expiresAt) throws org.json.JSONException {
        return new org.json.JSONObject().put("node", ownerNode).put("epoch", publisherEpoch)
                .put("id", alarmId).put("token", sessionToken).put("occurrenceId", occurrenceId)
                .put("expiresAt", expiresAt);
    }

    org.json.JSONObject protocolIdentity() throws org.json.JSONException {
        return new org.json.JSONObject().put("alarmId", alarmId)
                .put("sessionToken", sessionToken).put("occurrenceId", occurrenceId);
    }

    private static boolean canonicalUuid(String value) {
        try { return value != null && UUID.fromString(value).toString().equals(value); }
        catch (IllegalArgumentException invalid) { return false; }
    }

    @Override public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof PhoneOccurrenceKey)) return false;
        PhoneOccurrenceKey that = (PhoneOccurrenceKey) other;
        return alarmId == that.alarmId && ownerNode.equals(that.ownerNode)
                && publisherEpoch.equals(that.publisherEpoch) && sessionToken.equals(that.sessionToken)
                && occurrenceId.equals(that.occurrenceId);
    }

    @Override public int hashCode() {
        return Objects.hash(ownerNode, publisherEpoch, alarmId, sessionToken, occurrenceId);
    }
}
