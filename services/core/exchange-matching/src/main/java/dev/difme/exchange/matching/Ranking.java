package dev.difme.exchange.matching;

import dev.difme.exchange.kernel.BidBook;

/**
 * A closed auction's ranking, best first: from the in-process engine's {@link BidBook} or decoded from the clustered
 * engine's AuctionClosed. Valid only during the callback that receives it (both are reused flyweights).
 */
public interface Ranking {
    /** Bids ranked (those at or under the buyer's maximum). */
    int ranked();

    int node(int rank);

    long ask(int rank);

    double score(int rank);

    /** A reusable view of a ranked book. */
    final class OfBook implements Ranking {
        private BidBook book;
        private int ranked;

        public OfBook wrap(BidBook book, int ranked) {
            this.book = book;
            this.ranked = ranked;
            return this;
        }

        @Override public int ranked() { return ranked; }
        @Override public int node(int rank) { return book.node(book.atRank(rank)); }
        @Override public long ask(int rank) { return book.ask(book.atRank(rank)); }
        @Override public double score(int rank) { return book.score(book.atRank(rank)); }
    }
}
