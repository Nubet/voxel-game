package com.norbertfila.core;

import com.norbertfila.diagnostics.JsonLine;
import com.norbertfila.persistence.SaveScheduler;

final class RuntimeTelemetry {
    private RuntimeTelemetry() {}

    static boolean enabled() {
        return Boolean.parseBoolean(System.getProperty("voxel.telemetry", "true"));
    }

    static JsonLine append(JsonLine record, WorldRuntime.Frame frame) {
        return append(record, frame, frame.metrics().save());
    }

    static JsonLine append(JsonLine record, WorldRuntime.Frame frame, SaveScheduler.Metrics save) {
        var m = frame.metrics();
        var s = m.streaming();
        var far = m.far();
        return record.put("session", frame.sessionId())
                .put("tick", frame.tick())
                .put("ready", frame.ready())
                .put("paused", frame.paused())
                .put("movementWaiting", m.movementWaiting())
                .put("movementWaitingTicks", m.movementWaitingTicks())
                .put("publishedAgeNs", System.nanoTime() - frame.publishedAt())
                .put("x", frame.eye().x())
                .put("y", frame.eye().y())
                .put("z", frame.eye().z())
                .put("residents", frame.residency().size())
                .put("generated", s.generatedResults())
                .put("emptySections", s.emptySections())
                .put("generationNs", s.generationNanos())
                .put("generationWaitNs", s.generationWaitNanos())
                .put("generationPending", s.generationOutstanding())
                .put("meshNs", s.meshNanos())
                .put("meshWaitNs", s.meshWaitNanos())
                .put("meshPending", s.meshOutstanding())
                .put("remeshPending", s.pendingRemesh())
                .put("discarded", s.discardedResults())
                .put("failedJobs", s.failedJobs())
                .put("outstandingAcks", m.outstandingAcks())
                .put("oldestAckNs", m.oldestAckNanos())
                .put("outstandingMeshBytes", m.outstandingMeshBytes())
                .put("farDesired", far.desired())
                .put("farFailed", far.failedBuilds())
                .put("farTiles", far.resident())
                .put("farPending", far.queued() + far.inFlight())
                .put("farBuildNs", far.buildNanos())
                .put("mobs", m.mobs())
                .put("dirtyChunks", m.dirtyChunks())
                .put("saveFailed", save.failed())
                .put("savedRevision", save.savedRevision())
                .put("saveNs", save.workerNanos())
                .put("pendingWater", frame.pendingWater())
                .put("tickNs", m.tickNanos())
                .put("streamingNs", m.streamingNanos())
                .put("lightNs", m.lightNanos())
                .put("waterNs", m.waterNanos())
                .put("mobNs", m.mobNanos())
                .put("publishNs", m.publishNanos());
    }
}
