package dev.difme.exchange.matching;

import io.aeron.Subscription;
import io.aeron.logbuffer.ControlledFragmentHandler;
import io.aeron.logbuffer.Header;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.ringbuffer.RingBuffer;

/**
 * Moves opens and bids from an Aeron subscription onto the matching engine's intake ring. Run it on the engine's own
 * thread ({@code new CompositeAgent(bridge, engine)}): then the engine still has a single writer and nothing is shared
 * between threads but the ring. A full ring stops the poll (ABORT) and the message is read again on the next duty
 * cycle, so back pressure reaches the publishers through Aeron's flow control instead of dropping bids. Messages
 * that are not a well-formed SBE OpenAuction or Bid of this schema ({@link Wire#templateOf}) are counted and skipped;
 * the rest are copied onto the ring unchanged, with their template id as the ring's message type.
 */
public final class AeronBridge implements Agent {
    private final Subscription subscription;
    private final RingBuffer ring;
    private final int fragmentLimit;
    private long malformed;
    private final ControlledFragmentHandler handler = this::onFragment;

    public AeronBridge(Subscription subscription, RingBuffer ring, int fragmentLimit) {
        this.subscription = subscription;
        this.ring = ring;
        this.fragmentLimit = fragmentLimit;
    }

    @Override
    public int doWork() {
        return subscription.controlledPoll(handler, fragmentLimit);
    }

    @Override
    public String roleName() {
        return "matching-aeron-bridge";
    }

    /** Messages skipped because they were not a well-formed OPEN or BID. */
    public long malformed() {
        return malformed;
    }

    private ControlledFragmentHandler.Action onFragment(DirectBuffer buffer, int offset, int length, Header header) {
        int template = Wire.templateOf(buffer, offset, length);
        if (template == 0) {
            malformed++;
            return ControlledFragmentHandler.Action.CONTINUE;
        }
        return ring.write(template, buffer, offset, length)
                ? ControlledFragmentHandler.Action.CONTINUE : ControlledFragmentHandler.Action.ABORT;
    }
}
