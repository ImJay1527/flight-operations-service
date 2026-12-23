package pt.isep.sidis.flightops.saga;

/**
 * States of the "Schedule Flight Operation" (SFO) saga. The steps, in order:
 * <pre>
 *   T1 (here)      create the flight PENDING              compensable  (compensation: REJECTED)
 *   T2 (Airports)  route, certification, R2, slot          compensable  (compensation: ReleaseSlot)
 *   T3 (Aircraft)  reserve the aircraft (38 min turnaround) pivot        (after it, the saga only goes forward)
 *   T4 (here)      the flight becomes SCHEDULED            retriable    (repeated until it succeeds)
 *
 *   BOOKING_T1 --ok--> AWAITING_T2 --RESERVED--> AWAITING_T3 --RESERVED--> CONFIRMING --T4--> SCHEDULED
 *       |                   |                         |
 *       | refused           | REJECTED                | REJECTED
 *       v                   v                         v
 *    REJECTED <--T1 comp-- REJECTING <--RELEASED-- COMPENSATING_T2  (ReleaseSlot sent)
 *
 *   SCHEDULED --flight cancelled--> RELEASING_T3 --RELEASED--> RELEASING_T2 --RELEASED--> CANCELED
 * </pre>
 * The last line is not a compensation of the saga, which had ended: the flight was cancelled later, so what its saga
 * reserved in the other services is given back, in the reverse order.
 * The steps that change other services are commands and replies through the message broker; T1, T4 and the
 * compensation of T1 are local (on the instance that holds the aircraft's flights).
 */
public enum SagaState {
    /** T1 running: the flight is being created PENDING. */
    BOOKING_T1,
    /** ReserveSlot sent to Airports &amp; Routes, waiting for its reply. */
    AWAITING_T2,
    /** ReserveAircraft sent to Aircraft &amp; Maintenance, waiting for its reply. */
    AWAITING_T3,
    /** T4 to do: the flight becomes SCHEDULED (retried until it succeeds). */
    CONFIRMING,
    /** T3 refused: ReleaseSlot sent to Airports &amp; Routes, waiting for its reply. */
    COMPENSATING_T2,
    /** Compensation of T1 to do: the flight becomes REJECTED (retried until it succeeds). */
    REJECTING,
    /** The flight was cancelled: ReleaseAircraft sent to Aircraft &amp; Maintenance, waiting for its reply. */
    RELEASING_T3,
    /** The flight was cancelled: ReleaseSlot sent to Airports &amp; Routes, waiting for its reply. */
    RELEASING_T2,
    /** Finished: the flight is SCHEDULED (it moves on only if the flight is cancelled later). */
    SCHEDULED,
    /** Finished: the flight was cancelled, and its slot and aircraft were released. */
    CANCELED,
    /** Finished: the flight was rejected and every completed step compensated. */
    REJECTED;

    public boolean isFinished() {
        return this == SCHEDULED || this == REJECTED || this == CANCELED;
    }

    /** A command was sent and the saga waits for the participant's reply. */
    public boolean awaitsReply() {
        return this == AWAITING_T2 || this == AWAITING_T3 || this == COMPENSATING_T2 || this == RELEASING_T3
                || this == RELEASING_T2;
    }

    /** A local step is left (T4 or the compensation of T1): any replica may do it. */
    public boolean hasLocalStep() {
        return this == CONFIRMING || this == REJECTING;
    }
}
