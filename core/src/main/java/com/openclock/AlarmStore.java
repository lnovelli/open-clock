package com.openclock;

import android.content.Context;
import android.content.Intent;
import org.json.*;
import java.util.Set;

/**
 * Stable static entry point for the shared alarm engine.
 * Implementation is split by repository, codec/schedule, session/recovery,
 * and companion journal responsibilities under this class's monitor.
 */
public final class AlarmStore {
    static final long RING_TIMEOUT = 10 * 60_000L;
    static final long RETRY_DELAY = 5 * 60_000L;
    static final int PHONE_DISMISSAL_LIMIT = 128;
    static final int PHONE_SNOOZE_LINEAGE_LIMIT = 8;

    static final class WatchUiSnapshot {
        JSONArray alarms, active, fallback, snoozes, selectionAlarms, selectionActive;
        String accessProblem, fallbackProblem, phoneNode, phoneEpoch;
        long phoneRevision, phonePublished;
        boolean accepted(JSONObject snapshot) {
            try {
                return !phoneNode.isEmpty() && phoneEpoch.equals(snapshot.getString("epoch"))
                    && phoneRevision==snapshot.getLong("revision") && phonePublished==snapshot.getLong("updatedAt");
            } catch(Exception e) { return false; }
        }
    }
    static final class WearSnoozeRejectedException extends IllegalArgumentException {
        WearSnoozeRejectedException(String reason) { super(reason); }
    }
    static final class WearReceiptCapacityException extends IllegalStateException {
        WearReceiptCapacityException() { super("Wear receipt capacity reached"); }
    }

    public static synchronized boolean incompatibleStorageExists(Context c) {
        try { return AlarmStoreRepository.incompatibleStorageExists(c); } catch(RuntimeException ignored) { return false; }
    }
    static synchronized JSONObject state(Context c) { return AlarmStoreRepository.state(c); }
    static String storageProblem(Context c) { return AlarmStoreRepository.storageProblem(c); }
    static JSONObject find(JSONArray list, long id) { return AlarmStoreRepository.find(list, id); }
    static JSONObject publicAlarm(JSONObject a) throws JSONException { return AlarmStoreCodec.publicAlarm(a); }
    public static synchronized JSONArray alarms(Context c) { return AlarmStoreCodec.alarms(c); }
    public static synchronized JSONArray groups(Context c) { return AlarmStoreCodec.groups(c); }
    static synchronized JSONObject identityDetails(Context c,long id) throws Exception { return AlarmStoreCodec.identityDetails(c, id); }
    static synchronized void syncPhoneFallback(Context c, String node, JSONObject snapshot) throws Exception { AlarmPhoneFallback.syncPhoneFallback(c, node, snapshot); }
    static boolean localPhoneSnooze(JSONObject old) { return AlarmPhoneFallback.localPhoneSnooze(old); }
    static synchronized boolean phoneSnapshotAllowed(Context c,String node,JSONObject snapshot) { return AlarmPhoneFallback.phoneSnapshotAllowed(c, node, snapshot); }
    static synchronized boolean phoneSnapshotAccepted(Context c,String node,JSONObject snapshot) { return AlarmPhoneFallback.phoneSnapshotAccepted(c, node, snapshot); }
    static synchronized String phoneFallbackProblem(Context c) { return AlarmPhoneFallback.phoneFallbackProblem(c); }
    static synchronized JSONObject wearSnapshot(Context c) throws Exception { return AlarmCompanionStore.wearSnapshot(c); }
    static WatchUiSnapshot watchUiSnapshot(Context c) throws Exception { return AlarmCompanionStore.watchUiSnapshot(c); }
    static synchronized void wearSetEnabled(Context c,long revision,long id,boolean enabled,long expiresAt) throws Exception { AlarmCompanionStore.wearSetEnabled(c, revision, id, enabled, expiresAt); }
    static synchronized JSONObject wearSnoozeReceipt(Context c,String node,JSONObject request) throws Exception { return AlarmCompanionStore.wearSnoozeReceipt(c, node, request); }
    static synchronized JSONObject wearSnooze(Context c,String node,JSONObject request) throws Exception { return AlarmCompanionStore.wearSnooze(c, node, request); }
    static synchronized void wearFinish(Context c,long id,String token,String occurrence,boolean snooze,long expiresAt) throws Exception { AlarmCompanionStore.wearFinish(c, id, token, occurrence, snooze, expiresAt); }
    static void validateFixedSchedule(JSONObject row) throws JSONException { AlarmStoreCodec.validateFixedSchedule(row); }
    public static synchronized JSONObject saveAlarm(Context c, JSONObject input) throws Exception { return AlarmSchedule.saveAlarm(c, input); }
    static synchronized void saveAbsoluteAlarm(Context c,JSONObject options,long targetAt) throws Exception { AlarmSchedule.saveAbsoluteAlarm(c, options, targetAt); }
    static synchronized JSONObject triggerNow(Context c, JSONObject input) throws Exception { return AlarmSchedule.triggerNow(c, input); }
    static synchronized JSONObject wearCreate(Context c, JSONObject input, String node, String requestId, long expiresAt, long deadlineElapsed) throws Exception { return AlarmSchedule.wearCreate(c, input, node, requestId, expiresAt, deadlineElapsed); }
    static synchronized JSONObject wearCreateReceipt(Context c,String node,String requestId) throws Exception { return AlarmSchedule.wearCreateReceipt(c, node, requestId); }
    static void validateWearPatch(JSONObject patch) throws Exception { AlarmStoreCodec.validateWearPatch(patch); }
    static String wearMutationFingerprint(String op,long id,long revision,JSONObject patch) throws Exception { return AlarmStoreCodec.wearMutationFingerprint(op, id, revision, patch); }
    static synchronized JSONObject wearMutationReceipt(Context c,String node,String epoch,String requestId) throws Exception { return AlarmSchedule.wearMutationReceipt(c, node, epoch, requestId); }
    static synchronized JSONObject wearMutation(Context c,String node,String epoch,String requestId,String op,long id,long revision,JSONObject patch,long expiresAt,long deadlineElapsed) throws Exception { return AlarmSchedule.wearMutation(c, node, epoch, requestId, op, id, revision, patch, expiresAt, deadlineElapsed); }
    public static synchronized void deleteAlarm(Context c,long id) throws Exception { AlarmSchedule.deleteAlarm(c, id); }
    public static synchronized JSONObject saveGroup(Context c,JSONObject input) throws Exception { return AlarmSchedule.saveGroup(c, input); }
    public static synchronized void deleteGroup(Context c,long id) throws Exception { AlarmSchedule.deleteGroup(c, id); }
    public static boolean canScheduleExactAlarms(Context c) { return AlarmSchedule.canScheduleExactAlarms(c); }
    public static String accessProblem(Context c) { return AlarmSchedule.accessProblem(c); }
    static Intent triggerIntent(Context c,JSONObject a) { return AlarmSchedule.triggerIntent(c, a); }
    public static synchronized void rescheduleAll(Context c) { AlarmSchedule.rescheduleAll(c); }
    public static synchronized void rescheduleAll(Context c,boolean zoneChanged) { AlarmSchedule.rescheduleAll(c,zoneChanged); }
    static String message(Exception e) { return AlarmSchedule.message(e); }
    static synchronized boolean fire(Context c,long id,String token) throws Exception { return AlarmSession.fire(c, id, token); }
    static synchronized JSONArray active(Context c) { return AlarmSession.active(c); }
    static synchronized JSONObject active(Context c,long id,String token) { return AlarmSession.active(c, id, token); }
    static boolean requestsSound(JSONObject a) { return AlarmSession.requestsSound(a); }
    static synchronized boolean muteCurrent(Context c,long id,String token) throws Exception { return AlarmSession.muteCurrent(c, id, token); }
    static boolean canSnooze(JSONObject a) { return AlarmSession.canSnooze(a); }
    static synchronized void finish(Context c,long id,String token,boolean snooze) throws Exception { AlarmSession.finish(c, id, token, snooze); }
    static synchronized void finish(Context c,long id,String token,boolean snooze,Integer minutesOverride) throws Exception { AlarmSession.finish(c, id, token, snooze, minutesOverride); }
    static synchronized boolean acceptPhoneDismissal(Context c,String node,String epoch,long phoneId,String occurrence) throws Exception { return AlarmCompanionJournals.acceptPhoneDismissal(c, node, epoch, phoneId, occurrence); }
    static synchronized boolean shakeDismissAll(Context c,JSONArray identities,JSONArray localSessions) throws Exception { return AlarmCompanionJournals.shakeDismissAll(c, identities, localSessions); }
    static synchronized JSONObject dismissMirror(Context c,JSONObject identity) throws Exception { return AlarmCompanionJournals.dismissMirror(c, identity); }
    static synchronized Set<String> mirrorDismissalKeys(Context c) { return AlarmCompanionJournals.mirrorDismissalKeys(c); }
    static synchronized Set<String> consumedPhoneOccurrences(Context c,String node,String epoch) { return AlarmCompanionJournals.consumedPhoneOccurrences(c, node, epoch); }
    static synchronized void finishMirrorFallbackEffects(Context c,JSONObject result) throws Exception { AlarmCompanionJournals.finishMirrorFallbackEffects(c, result); }
    static boolean addGenericDismissal(JSONObject s) throws JSONException { return AlarmCompanionJournals.addGenericDismissal(s); }
    static synchronized JSONArray genericDismissals(Context c) { return AlarmCompanionJournals.genericDismissals(c); }
    static long genericDismissalDelay(JSONObject item) { return AlarmCompanionJournals.genericDismissalDelay(item); }
    static synchronized JSONObject claimGenericDismissal(Context c,String requestId) throws Exception { return AlarmCompanionJournals.claimGenericDismissal(c, requestId); }
    static synchronized void finishGenericAttempt(Context c,String req,int attempt,boolean sent) throws Exception { AlarmCompanionJournals.finishGenericAttempt(c, req, attempt, sent); }
    static synchronized boolean bindGenericNode(Context c,String req,String node) throws Exception { return AlarmCompanionJournals.bindGenericNode(c, req, node); }
    static synchronized void acknowledgeGenericDismissal(Context c,String node,String req,long created,long expires) throws Exception { AlarmCompanionJournals.acknowledgeGenericDismissal(c, node, req, created, expires); }
    static synchronized void reconcileDismissedNotifications(Context c) throws Exception { AlarmCompanionJournals.reconcileDismissedNotifications(c); }
    static synchronized boolean wearDismissAll(Context c,String node,String req,long created,long expires) throws Exception { return AlarmCompanionJournals.wearDismissAll(c, node, req, created, expires); }
    static long remainingSessionMillis(JSONObject session) { return AlarmSession.remainingSessionMillis(session); }
    static boolean validSession(Context c,JSONObject session,long now) { return AlarmSession.validSession(c, session, now); }
    static synchronized void expireSessions(Context c) throws Exception { AlarmSession.expireSessions(c); }
    static synchronized void recoverPending(Context c) { AlarmSession.recoverPending(c); }
    static synchronized void recoverRinging(Context c) { AlarmSession.recoverRinging(c); }
    static void refreshService(Context c) { AlarmSession.refreshService(c); }
    static synchronized JSONObject beginWatchSnooze(Context c,JSONObject template,long localId,String token,JSONObject identity,int minutes) throws Exception { return AlarmWatchSnooze.beginWatchSnooze(c, template, localId, token, identity, minutes); }
    static synchronized JSONArray watchSnoozeRequests(Context c) throws Exception { return AlarmWatchSnooze.watchSnoozeRequests(c); }
    static synchronized JSONObject completeWatchSnooze(Context c,String requestId,JSONObject receipt,boolean mirrorStillActive) throws Exception { return AlarmWatchSnooze.completeWatchSnooze(c, requestId, receipt, mirrorStillActive); }
    static synchronized JSONArray phoneFallbackAlarms(Context c) throws Exception { return AlarmWatchSnooze.phoneFallbackAlarms(c); }

    private AlarmStore() {}
}
