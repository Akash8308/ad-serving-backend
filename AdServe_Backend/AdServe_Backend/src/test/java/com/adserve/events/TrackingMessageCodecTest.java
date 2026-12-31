package com.adserve.events;

import com.adserve.shared.CampaignId;
import com.adserve.shared.ReservationId;
import com.adserve.tracking.domain.TrackingEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

import static com.adserve.testsupport.TestData.NOW;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TrackingMessageCodecTest {
    private final TrackingMessageCodec codec = new TrackingMessageCodec(new ObjectMapper());

    @Test
    void roundTripsAndKeysByReservation() {
        ReservationId rid = ReservationId.newId();
        TrackingMessage click = TrackingMessage.click(rid, CampaignId.newId(), NOW);
        String json = codec.encode(click);
        assertTrue(json.contains("\"schemaVersion\":1"), json);
        assertEquals(click, codec.decode(json));
        assertEquals(rid + ":CLK", click.eventId());
        assertEquals(rid.toString(), click.key());
        assertEquals(TrackingEvent.Type.CLICK, click.toEvent().type());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "   ",
            "not json",
            "[1,2]",
            "{}",
            "{\"schemaVersion\":2,\"eventId\":\"e\",\"type\":\"CLICK\",\"campaignId\":\"00000000-0000-0000-0000-000000000001\",\"reservationId\":\"00000000-0000-0000-0000-000000000002\",\"occurredAt\":\"2026-11-02T10:00:00Z\"}",
            "{\"schemaVersion\":\"1\",\"eventId\":\"e\",\"type\":\"CLICK\",\"campaignId\":\"00000000-0000-0000-0000-000000000001\",\"reservationId\":\"00000000-0000-0000-0000-000000000002\",\"occurredAt\":\"2026-11-02T10:00:00Z\"}",
            "{\"schemaVersion\":1,\"type\":\"CLICK\",\"campaignId\":\"00000000-0000-0000-0000-000000000001\",\"reservationId\":\"00000000-0000-0000-0000-000000000002\",\"occurredAt\":\"2026-11-02T10:00:00Z\"}",
            "{\"schemaVersion\":1,\"eventId\":\"e\",\"type\":\"VIEW\",\"campaignId\":\"00000000-0000-0000-0000-000000000001\",\"reservationId\":\"00000000-0000-0000-0000-000000000002\",\"occurredAt\":\"2026-11-02T10:00:00Z\"}",
            "{\"schemaVersion\":1,\"eventId\":\"e\",\"type\":\"CLICK\",\"campaignId\":\"nope\",\"reservationId\":\"00000000-0000-0000-0000-000000000002\",\"occurredAt\":\"2026-11-02T10:00:00Z\"}",
            "{\"schemaVersion\":1,\"eventId\":\"e\",\"type\":\"CLICK\",\"campaignId\":\"00000000-0000-0000-0000-000000000001\",\"reservationId\":\"00000000-0000-0000-0000-000000000002\",\"occurredAt\":\"yesterday\"}",
            "{\"schemaVersion\":1,\"eventId\":7,\"type\":\"CLICK\",\"campaignId\":\"00000000-0000-0000-0000-000000000001\",\"reservationId\":\"00000000-0000-0000-0000-000000000002\",\"occurredAt\":\"2026-11-02T10:00:00Z\"}"
    })
    void anythingUnexpectedIsMalformed(String json) {
        assertThrows(MalformedTrackingMessage.class, () -> codec.decode(json));
    }

    @Test
    void nullIsMalformed() {
        assertThrows(MalformedTrackingMessage.class, () -> codec.decode(null));
    }
}
