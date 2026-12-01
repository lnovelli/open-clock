package com.openclock;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import org.json.*;
import java.time.ZoneId;
import java.util.*;

final class AlarmStoreCodec {
    static JSONObject publicAlarm(JSONObject a) throws JSONException {
        JSONObject out = new JSONObject(a.toString());
        Iterator<String> keys = out.keys(); List<String> remove = new ArrayList<>();
        while(keys.hasNext()) { String k=keys.next(); if(k.startsWith("_")) remove.add(k); }
        for(String k:remove) out.remove(k);
        if(a.has("_targetAt")) out.put("targetAt",a.getLong("_targetAt"));
        out.put("nextTriggerAt", a.optLong("_nextAt",0));
        if(a.optBoolean("_watchOnlySnooze")) out.put("watchOnlySnooze",true).put("ownershipWarning","Watch-only snooze; phone may still ring");
        // Expose pending snooze independently of the ordinary alarm time. Keep
        // due/queued snoozes visible until fire, disable, or recovery clears them.
        out.put("snoozedUntil", a.optBoolean("enabled") && !a.has("_active") ? a.optLong("_snoozeAt",0) : 0);
        out.put("schedulingError", a.opt("_error") == null ? JSONObject.NULL : a.opt("_error"));
        return out;
    }
    static JSONArray alarms(Context c) {
        synchronized(AlarmStore.class) {
            try {
                return AlarmStoreCodec.publicAlarms(AlarmStoreRepository.state(c).getJSONArray("alarms"),AlarmSchedule.accessProblem(c));
            } catch(Exception e) { throw new IllegalStateException(e); }

        }
    }
    static JSONArray publicAlarms(JSONArray source,String problem) throws JSONException {
        JSONArray result=new JSONArray();
        for(int i=0;i<source.length();i++) {
            JSONObject stored=source.getJSONObject(i);
            if(stored.optBoolean("_phoneFallback")) continue;
            JSONObject a=AlarmStoreCodec.publicAlarm(stored);
            if(a.optBoolean("enabled")&&problem!=null) a.put("schedulingError",problem).put("nextTriggerAt",0);
            result.put(a);
        }
        return result;
    }
    static JSONArray groups(Context c) {
        synchronized(AlarmStore.class) {
            try {
                JSONArray stored=AlarmStoreRepository.state(c).getJSONArray("groups"), result=new JSONArray();
                for(int i=0;i<stored.length();i++) {
                    JSONObject group=new JSONObject(stored.getJSONObject(i).toString());
                    List<String> remove=new ArrayList<>(); Iterator<String> keys=group.keys();
                    while(keys.hasNext()) { String key=keys.next(); if(key.startsWith("_")) remove.add(key); }
                    for(String key:remove) group.remove(key);
                    result.put(group);
                }
                return result;
            }
            catch(JSONException e) { throw new IllegalStateException(e); }

        }
    }
    /** Read-only local identity details for the current schema. */
    static JSONObject identityDetails(Context c,long id) throws Exception {
        synchronized(AlarmStore.class) {
            JSONObject alarm=AlarmStoreRepository.find(AlarmStoreRepository.state(c).getJSONArray("alarms"),id);
            if(alarm==null||alarm.optBoolean("_phoneFallback")) throw new IllegalArgumentException("Alarm no longer exists");
            return new JSONObject().put("id",id).put("uuid",alarm.getString("_uuid"))
                .put("revision",alarm.getLong("_revision"))
                .put("origin",alarm.has("_origin")?new JSONObject(alarm.getJSONObject("_origin").toString()):JSONObject.NULL);

        }
    }
    static long integer(JSONObject a,String key,long def,long min,long max) throws Exception {
        if(!a.has(key)) return def;
        Object v=a.get(key);
        if(!(v instanceof Number)) throw new IllegalArgumentException(key+" must be an integer");
        long n;
        try { n=new java.math.BigDecimal(v.toString()).longValueExact(); }
        catch(ArithmeticException|NumberFormatException e) { throw new IllegalArgumentException(key+" must be an integer"); }
        if(n<min||n>max) throw new IllegalArgumentException(key+" is out of range");
        return n;
    }
    static boolean bool(JSONObject a,String key,boolean def) throws Exception {
        if(!a.has(key)) return def;
        if(!(a.get(key) instanceof Boolean)) throw new IllegalArgumentException(key+" must be boolean");
        return a.getBoolean(key);
    }
    static String text(JSONObject a,String key,String def,int max) throws Exception {
        if(!a.has(key)) return def;
        if(!(a.get(key) instanceof String)) throw new IllegalArgumentException(key+" must be text");
        String s=a.getString(key).trim(); if(s.length()>max) throw new IllegalArgumentException(key+" is too long");
        return s;
    }
    static JSONObject canonical(JSONObject input, JSONObject old, long id, JSONArray groups) throws Exception {
        JSONObject x = old==null ? new JSONObject() : AlarmStoreCodec.publicAlarm(old);
        Iterator<String> keys=input.keys(); while(keys.hasNext()) { String k=keys.next(); if(!k.startsWith("_")) x.put(k,input.get(k)); }
        JSONObject a=new JSONObject(); a.put("id",id);
        if(!x.has("hour")||!x.has("minute")) throw new IllegalArgumentException("hour and minute are required");
        a.put("hour",AlarmStoreCodec.integer(x,"hour",0,0,23)); a.put("minute",AlarmStoreCodec.integer(x,"minute",0,0,59));
        a.put("label",AlarmStoreCodec.text(x,"label","",200));
        for(String key:new String[]{"enabled","sound","vibrate","snoozeEnabled"})
            a.put(key,AlarmStoreCodec.bool(x,key,!"sound".equals(key)));
        a.put("snoozeMinutes",AlarmStoreCodec.integer(x,"snoozeMinutes",5,1,1440));
        a.put("snoozeCount",AlarmStoreCodec.integer(x,"snoozeCount",3,0,1000));
        String date=null;
        if(x.has("date")&&!x.isNull("date")) { date=AlarmStoreCodec.text(x,"date",null,10); AlarmTimes.parseDate(date); }
        a.put("date",date==null?JSONObject.NULL:date);
        Set<Integer> days=new TreeSet<>();
        if(x.has("days")) {
            if(!(x.get("days") instanceof JSONArray)) throw new IllegalArgumentException("days must be an array");
            JSONArray ds=x.getJSONArray("days"); if(ds.length()>7) throw new IllegalArgumentException("At most seven weekdays");
            for(int i=0;i<ds.length();i++) { JSONObject v=new JSONObject().put("day",ds.get(i)); days.add((int)AlarmStoreCodec.integer(v,"day",0,1,7)); }
        }
        if(date!=null&&!days.isEmpty()) throw new IllegalArgumentException("A specific date cannot repeat by weekday");
        JSONArray ds=new JSONArray(); for(int day:days) ds.put(day); a.put("days",ds);
        Object group=JSONObject.NULL;
        if(x.has("groupId")&&!x.isNull("groupId")) {
            long g=AlarmStoreCodec.integer(x,"groupId",0,1,Long.MAX_VALUE);
            if(AlarmStoreRepository.find(groups,g)==null) throw new IllegalArgumentException("Group does not exist");
            group=g;
        }
        a.put("groupId",group);
        String pattern=AlarmStoreCodec.text(x,"vibrationPattern","basic",16);
        if(!Arrays.asList("basic","pulse","heartbeat").contains(pattern)) throw new IllegalArgumentException("Unknown vibrationPattern");
        a.put("vibrationPattern",pattern);
        Object zoneValue=x.opt("timeZone"); String timeZone=null;
        if(zoneValue!=null && zoneValue!=JSONObject.NULL) {
            if(!(zoneValue instanceof String)) throw new IllegalArgumentException("timeZone must be text or null");
            timeZone=((String)zoneValue).trim();
            if(timeZone.length()>64) throw new IllegalArgumentException("timeZone is too long");
            try { java.time.ZoneId.of(timeZone); } catch(Exception failure) { throw new IllegalArgumentException("Unknown time zone"); }
        }
        a.put("timeZone",timeZone==null?JSONObject.NULL:timeZone);
        // Never accept private input, but preserve EVERY persisted runtime field on edits.
        if(old!=null) { Iterator<String> runtime=old.keys(); while(runtime.hasNext()) {
            String key=runtime.next(); if(key.startsWith("_")) a.put(key,old.get(key));
        }}
        return a;
    }
    /** The fixed schedule's public projection is UTC; persistence uses _targetAt only. */
    static void validateFixedSchedule(JSONObject row) throws JSONException {
        if(!row.has("_targetAt")) return;
        Object value=row.get("_targetAt");
        if(!(value instanceof Integer||value instanceof Long)) throw new IllegalArgumentException("Invalid fixed instant");
        long at=((Number)value).longValue();
        if(at<=0||at>AlarmTimes.MAX_TARGET_AT) throw new IllegalArgumentException("Invalid fixed instant");
        java.time.ZonedDateTime utc=AlarmTimes.utc(at);
        if(utc.getHour()!=row.getInt("hour")||utc.getMinute()!=row.getInt("minute")
                ||!utc.toLocalDate().toString().equals(row.getString("date"))||row.getJSONArray("days").length()!=0)
            throw new IllegalArgumentException("Invalid fixed instant projection");
        if(!row.optBoolean("_phoneFallback")&&row.has("_token")
                &&row.getLong("_nextAt")!=row.optLong("_snoozeAt",at))
            throw new IllegalArgumentException("Invalid fixed instant generation");
    }
    static void importFixedSchedule(JSONObject source,JSONObject row) throws JSONException {
        if(source.has("targetAt")) {
            row.put("_targetAt",source.get("targetAt"));
            AlarmStoreCodec.validateFixedSchedule(row);
        }
    }
    /** Strict public-field allowlist; never accept runtime fields from a peer. */
    static void validateWearPatch(JSONObject patch) throws Exception {
        if(patch==null||patch.length()==0||patch.length()>14) throw new IllegalArgumentException("Empty or invalid patch");
        Iterator<String> keys=patch.keys();
        while(keys.hasNext()) {
            String k=keys.next(); Object v=patch.get(k);
            switch(k) {
                case "hour": AlarmStoreCodec.integer(patch,k,0,0,23); break;
                case "minute": AlarmStoreCodec.integer(patch,k,0,0,59); break;
                case "snoozeMinutes": AlarmStoreCodec.integer(patch,k,0,1,1440); break;
                case "snoozeCount": AlarmStoreCodec.integer(patch,k,0,0,1000); break;
                case "groupId": if(v!=JSONObject.NULL) AlarmStoreCodec.integer(patch,k,0,1,Long.MAX_VALUE); break;
                case "enabled": case "sound": case "vibrate": case "snoozeEnabled":
                    if(!(v instanceof Boolean)) throw new IllegalArgumentException("Invalid boolean"); break;
                case "label":
                    if(!(v instanceof String)||((String)v).length()>200||!v.equals(((String)v).trim())) throw new IllegalArgumentException("Invalid label");
                    String label=(String)v;
                    for(int i=0;i<label.length();i++) {
                        char ch=label.charAt(i);
                        if(Character.isHighSurrogate(ch)) {
                            if(++i>=label.length()||!Character.isLowSurrogate(label.charAt(i))) throw new IllegalArgumentException("Invalid label text");
                        } else if(Character.isLowSurrogate(ch)) throw new IllegalArgumentException("Invalid label text");
                    } break;
                case "date":
                    if(v!=JSONObject.NULL) { if(!(v instanceof String)) throw new IllegalArgumentException("Invalid date"); AlarmTimes.parseDate((String)v); } break;
                case "timeZone":
                    if(v!=JSONObject.NULL) {
                        if(!(v instanceof String)||((String)v).length()>64||((String)v).trim().isEmpty()) throw new IllegalArgumentException("Invalid time zone");
                        try { java.time.ZoneId.of((String)v); } catch(Exception failure) { throw new IllegalArgumentException("Unknown time zone"); }
                    } break;
                case "vibrationPattern":
                    if(!(v instanceof String)||!Arrays.asList("basic","pulse","heartbeat").contains(v)) throw new IllegalArgumentException("Invalid pattern"); break;
                case "days":
                    if(!(v instanceof JSONArray)||((JSONArray)v).length()>7) throw new IllegalArgumentException("Invalid days");
                    Set<Long> days=new HashSet<>(); JSONArray arr=(JSONArray)v;
                    for(int i=0;i<arr.length();i++) {
                        Object d=arr.get(i); if(!(d instanceof Integer||d instanceof Long)) throw new IllegalArgumentException("Invalid day");
                        long day=((Number)d).longValue(); if(day<1||day>7||!days.add(day)) throw new IllegalArgumentException("Invalid day");
                    } break;
                default: throw new IllegalArgumentException("Unknown field");
            }
            if(Arrays.asList("hour","minute","snoozeMinutes","snoozeCount","groupId").contains(k)&&v!=JSONObject.NULL&&!(v instanceof Integer||v instanceof Long))
                throw new IllegalArgumentException("Invalid integer");
        }
    }
    static String wearMutationFingerprint(String op,long id,long revision,JSONObject patch) throws Exception {
        java.io.ByteArrayOutputStream bytes=new java.io.ByteArrayOutputStream();
        java.io.DataOutputStream out=new java.io.DataOutputStream(bytes);
        out.writeUTF(op); out.writeLong(id); out.writeLong(revision);
        if(patch==null) out.writeInt(-1);
        else {
            List<String> keys=new ArrayList<>(); Iterator<String> it=patch.keys(); while(it.hasNext()) keys.add(it.next());
            Collections.sort(keys); out.writeInt(keys.size());
            for(String key:keys) {
                Object value=patch.get(key); out.writeUTF(key);
                if(value==JSONObject.NULL) out.writeByte(0);
                else if(value instanceof String) { out.writeByte(1); out.writeUTF((String)value); }
                else if(value instanceof Boolean) { out.writeByte(2); out.writeBoolean((Boolean)value); }
                else if(value instanceof Integer||value instanceof Long) { out.writeByte(3); out.writeLong(((Number)value).longValue()); }
                else if(value instanceof JSONArray) {
                    JSONArray arr=(JSONArray)value; out.writeByte(4); out.writeInt(arr.length());
                    for(int i=0;i<arr.length();i++) out.writeLong(((Number)arr.get(i)).longValue());
                } else throw new IllegalArgumentException("Invalid fingerprint field");
            }
        }
        out.flush(); byte[] digest=java.security.MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray());
        StringBuilder hex=new StringBuilder(); for(byte b:digest) hex.append(String.format(Locale.ROOT,"%02x",b&255)); return hex.toString();
    }
    private AlarmStoreCodec() {}
}
