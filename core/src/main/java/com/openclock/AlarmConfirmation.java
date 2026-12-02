package com.openclock;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import org.json.JSONObject;

/** Formats the committed next trigger, not a separately calculated schedule. */
final class AlarmConfirmation {
    private static final long MINUTE = 60_000L, DAY = 24 * 60 * MINUTE;

    /** Watch confirmations contain timing only, in the watch's local zone. */
    static String message(JSONObject alarm, long now, ZoneId zone, Locale locale) {
        return message(alarm.optLong("nextTriggerAt", 0), now, zone, locale);
    }

    /** Phone confirmations also describe the saved output and explicit zone settings. */
    static String phoneMessage(JSONObject alarm, long now, ZoneId zone, Locale locale) {
        String timeZone = alarm.isNull("timeZone") ? "" : alarm.optString("timeZone", "");
        ZoneId displayZone = timeZone.isEmpty() ? zone : ZoneId.of(timeZone);
        String text = message(alarm.optLong("nextTriggerAt", 0), now, displayZone, locale);
        if (text == null) return null;
        text += " · Sound " + (alarm.optBoolean("sound") ? "on" : "off")
                + " · Vibration " + (alarm.optBoolean("vibrate") ? "on" : "off");
        if (!timeZone.isEmpty()) text += " · " + timeZone;
        return text;
    }

    static String message(long triggerAt, long now, ZoneId zone, Locale locale) {
        if (triggerAt <= now) return null;
        long delay = triggerAt - now;
        if (delay < DAY) {
            // Round up partial minutes so an imminent alarm never appears overdue.
            long minutes = (delay + MINUTE - 1) / MINUTE;
            long hours = minutes / 60, remainder = minutes % 60;
            String duration = hours == 0 ? quantity(remainder, "minute")
                    : remainder == 0 ? quantity(hours, "hour")
                    : quantity(hours, "hour") + " and " + quantity(remainder, "minute");
            return "Alarm set in " + duration;
        }
        String date = DateTimeFormatter.ofPattern("HH:mm 'on' EEEE, MMMM d, uuuu", locale)
                .format(Instant.ofEpochMilli(triggerAt).atZone(zone));
        return "Alarm set for " + date;
    }

    private static String quantity(long value, String unit) {
        return value + " " + unit + (value == 1 ? "" : "s");
    }
    private AlarmConfirmation() { }
}