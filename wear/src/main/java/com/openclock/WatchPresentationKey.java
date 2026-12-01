package com.openclock;

import java.util.Objects;
import java.util.UUID;

/** Exact watch-side presentation source; never identifies a different session by alarm ID. */
final class WatchPresentationKey {
    enum Source { LOCAL, MIRROR }

    final Source source;
    final long alarmId;
    final String sessionToken;

    private WatchPresentationKey(Source source, long alarmId, String sessionToken) {
        this.source = source;
        this.alarmId = alarmId;
        this.sessionToken = sessionToken;
    }

    static WatchPresentationKey local(long alarmId, String sessionToken) {
        return of(Source.LOCAL, alarmId, sessionToken);
    }

    static WatchPresentationKey mirror(long alarmId, String sessionToken) {
        return of(Source.MIRROR, alarmId, sessionToken);
    }

    static WatchPresentationKey fromLocal(org.json.JSONObject alarm) {
        if (alarm == null) return null;
        org.json.JSONObject active = alarm.optJSONObject("_active");
        return active == null ? null : local(alarm.optLong("id", -1), active.optString("token", ""));
    }

    static WatchPresentationKey fromMirror(org.json.JSONObject alarm) {
        return alarm == null ? null : mirror(alarm.optLong("id", -1), alarm.optString("token", ""));
    }

    private static WatchPresentationKey of(Source source, long alarmId, String sessionToken) {
        try {
            if (source == null || alarmId <= 0 || sessionToken == null
                    || !UUID.fromString(sessionToken).toString().equals(sessionToken)) return null;
        } catch (IllegalArgumentException invalid) { return null; }
        return new WatchPresentationKey(source, alarmId, sessionToken);
    }

    @Override public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof WatchPresentationKey)) return false;
        WatchPresentationKey that = (WatchPresentationKey) other;
        return alarmId == that.alarmId && source == that.source && sessionToken.equals(that.sessionToken);
    }

    @Override public int hashCode() {
        return Objects.hash(source, alarmId, sessionToken);
    }
}
