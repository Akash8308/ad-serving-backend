package com.adserve.events;

import com.adserve.shared.CampaignId;
import com.adserve.shared.ReservationId;
import com.adserve.tracking.domain.TrackingEvent;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Instant;

/**
 * JSON form of {@link TrackingMessage}, written by hand rather than by data binding so the wire format cannot drift
 * when a Java type changes. Decoding is strict: anything unexpected is a {@link MalformedTrackingMessage}.
 */
public final class TrackingMessageCodec {
    private final ObjectMapper mapper;

    public TrackingMessageCodec(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public String encode(TrackingMessage message) {
        ObjectNode node = mapper.createObjectNode();
        node.put("schemaVersion", TrackingMessage.SCHEMA_VERSION);
        node.put("eventId", message.eventId());
        node.put("type", message.type().name());
        node.put("campaignId", message.campaignId().toString());
        node.put("reservationId", message.reservationId().toString());
        node.put("occurredAt", message.occurredAt().toString());
        try {
            return mapper.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot encode tracking message " + message.eventId(), e);
        }
    }

    public TrackingMessage decode(String json) {
        if (json == null || json.isBlank()) {
            throw new MalformedTrackingMessage("empty tracking message");
        }
        JsonNode node;
        try {
            node = mapper.readTree(json);
        } catch (JsonProcessingException e) {
            throw new MalformedTrackingMessage("tracking message is not valid JSON", e);
        }
        if (node == null || !node.isObject()) {
            throw new MalformedTrackingMessage("tracking message must be a JSON object");
        }
        JsonNode version = node.get("schemaVersion");
        if (version == null || !version.isInt() || version.intValue() != TrackingMessage.SCHEMA_VERSION) {
            throw new MalformedTrackingMessage("unsupported schemaVersion: " + version);
        }
        try {
            return new TrackingMessage(
                    text(node, "eventId"),
                    TrackingEvent.Type.valueOf(text(node, "type")),
                    CampaignId.of(text(node, "campaignId")),
                    ReservationId.of(text(node, "reservationId")),
                    Instant.parse(text(node, "occurredAt")));
        } catch (MalformedTrackingMessage e) {
            throw e;
        } catch (RuntimeException e) {
            throw new MalformedTrackingMessage("invalid tracking message: " + e.getMessage(), e);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.textValue().isBlank()) {
            throw new MalformedTrackingMessage("missing field " + field);
        }
        return value.textValue();
    }
}
