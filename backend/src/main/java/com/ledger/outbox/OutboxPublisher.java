package com.ledger.outbox;

/**
 * Delivers an outbox event to the outside world. Implementations must throw if delivery
 * fails; the relay then leaves the event unpublished and retries it on the next poll.
 * Delivery is at-least-once, so consumers must de-duplicate on {@link OutboxEvent#eventId()}.
 */
public interface OutboxPublisher {

    void publish(OutboxEvent event);
}
