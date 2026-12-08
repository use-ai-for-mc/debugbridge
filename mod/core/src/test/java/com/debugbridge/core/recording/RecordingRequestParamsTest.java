package com.debugbridge.core.recording;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

class RecordingRequestParamsTest {

    @Test
    void acceptsExplicitFramesIntervalAndDownscale() {
        var obj = JsonParser.parseString("{\"frames\":6,\"interval\":250,\"downscale\":4}")
                .getAsJsonObject();
        RecordingRequest req = RecordingRequestParams.fromPayload("req-1", obj);
        assertEquals(6, req.frames);
        assertEquals(250L, req.intervalMs);
        assertEquals(4, req.downscale);
    }

    @Test
    void derivesFramesFromDurationMsAndInterval() {
        var obj =
                JsonParser.parseString("{\"durationMs\":2000,\"interval\":200}").getAsJsonObject();
        RecordingRequest req = RecordingRequestParams.fromPayload("req-2", obj);
        assertEquals(10, req.frames);
        assertEquals(200L, req.intervalMs);

        var obj2 = JsonParser.parseString("{\"durationMs\":1500,\"interval\":250,\"downscale\":4}")
                .getAsJsonObject();
        RecordingRequest req2 = RecordingRequestParams.fromPayload("req-3", obj2);
        assertEquals(6, req2.frames);
        assertEquals(250L, req2.intervalMs);
        assertEquals(4, req2.downscale);
    }

    @Test
    void derivesFramesFromDurationMsOnlyWith150MsDefaultInterval() {
        var obj = JsonParser.parseString("{\"durationMs\":2000}").getAsJsonObject();
        RecordingRequest req = RecordingRequestParams.fromPayload("req-4", obj);
        assertEquals(150L, req.intervalMs);
        assertEquals(13, req.frames);
    }

    @Test
    void acceptsSnakeCaseDurationAndIntervalAliases() {
        var obj = JsonParser.parseString("{\"duration_ms\":1000,\"interval_ms\":250}")
                .getAsJsonObject();
        RecordingRequest req = RecordingRequestParams.fromPayload("req-5", obj);
        assertEquals(4, req.frames);
        assertEquals(250L, req.intervalMs);
    }

    @Test
    void explicitFramesTakesPrecedenceOverDurationMs() {
        var obj = JsonParser.parseString("{\"frames\":5,\"durationMs\":2000,\"interval\":100}")
                .getAsJsonObject();
        RecordingRequest req = RecordingRequestParams.fromPayload("req-6", obj);
        assertEquals(5, req.frames);
        assertEquals(100L, req.intervalMs);
    }

    @Test
    void rejectsMissingBothFramesAndDurationMs() {
        var empty = JsonParser.parseString("{\"interval\":200}").getAsJsonObject();
        var ex = assertThrows(IllegalArgumentException.class, () -> RecordingRequestParams.fromPayload("req-7", empty));
        assertTrue(ex.getMessage().contains("durationMs"));
    }

    @Test
    void rejectsDurationMsCombinedWithFrameInterval() {
        var obj = JsonParser.parseString("{\"durationMs\":2000,\"interval\":\"frame\"}")
                .getAsJsonObject();
        assertThrows(IllegalArgumentException.class, () -> RecordingRequestParams.fromPayload("req-8", obj));
    }

    @Test
    void rejectsDerivedFramesExceedingMaxOrInvalidDuration() {
        var tooMany =
                JsonParser.parseString("{\"durationMs\":10000,\"interval\":10}").getAsJsonObject();
        assertThrows(IllegalArgumentException.class, () -> RecordingRequestParams.fromPayload("req-9", tooMany));

        var zeroDur = JsonParser.parseString("{\"durationMs\":0}").getAsJsonObject();
        assertThrows(IllegalArgumentException.class, () -> RecordingRequestParams.fromPayload("req-10", zeroDur));
    }
}
