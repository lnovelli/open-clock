package com.openclock;

import org.json.JSONObject;
import com.openclock.companion.CompanionProtocol;

/** Compatibility entry point: v3 now rejects fixed-instant snapshot rows. */
final class FixedInstantSnapshot {
    static JSONObject validate(JSONObject snapshot) throws Exception {
        return CompanionProtocol.validateSnapshot(snapshot);
    }
    private FixedInstantSnapshot() { }
}
