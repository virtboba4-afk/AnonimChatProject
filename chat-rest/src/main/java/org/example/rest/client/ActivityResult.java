package org.example.rest.client;

import java.util.List;

/** Полный ответ (degraded=false) или частичный: пустой список и причина деградации. */
public record ActivityResult(List<ActivityEntry> entries, boolean degraded, DegradationReason reason) {

    public static ActivityResult full(List<ActivityEntry> entries) {
        return new ActivityResult(entries, false, null);
    }

    public static ActivityResult degraded(DegradationReason reason) {
        return new ActivityResult(List.of(), true, reason);
    }
}
