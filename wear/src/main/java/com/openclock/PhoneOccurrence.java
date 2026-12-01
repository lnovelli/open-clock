package com.openclock;

import java.util.UUID;

/** Identity-only join; never match a phone occurrence by time or numeric ID alone. */
final class PhoneOccurrence {
    private static boolean uuid(String value) {
        try { return value != null && UUID.fromString(value).toString().equals(value); }
        catch (IllegalArgumentException invalid) { return false; }
    }
    static boolean same(String node, String epoch, long id, String occurrence,
                        String otherNode, String otherEpoch, long otherId, String otherOccurrence) {
        return node != null && !node.isEmpty() && node.equals(otherNode)
                && uuid(epoch) && epoch.equals(otherEpoch) && id > 0 && id == otherId
                && uuid(occurrence) && occurrence.equals(otherOccurrence);
    }
    private PhoneOccurrence() { }
}
