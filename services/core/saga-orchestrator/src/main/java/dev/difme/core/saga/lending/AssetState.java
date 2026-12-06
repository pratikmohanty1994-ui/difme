package dev.difme.core.saga.lending;

import java.util.Map;
import java.util.Set;

/**
 * What the portfolio run remembers about individual loans beyond the NPA date (ADR-025): loans identified as loss
 * (by the bank's officers, an auditor or an RBI inspection), loans written off with the balance last seen (so a fall
 * is a recovery), and restructured loans with the date of their restructuring.
 */
public record AssetState(Set<String> lossIdentified, Map<String, Long> writtenOff, Map<String, String> restructuredOn) {
    public static final AssetState EMPTY = new AssetState(Set.of(), Map.of(), Map.of());

    public AssetState {
        lossIdentified = lossIdentified == null ? Set.of() : Set.copyOf(lossIdentified);
        writtenOff = writtenOff == null ? Map.of() : Map.copyOf(writtenOff);
        restructuredOn = restructuredOn == null ? Map.of() : Map.copyOf(restructuredOn);
    }

    public AssetState withLoss(String loanId) {
        var s = new java.util.HashSet<>(lossIdentified);
        s.add(loanId);
        return new AssetState(s, writtenOff, restructuredOn);
    }

    public AssetState withRestructured(String loanId, String date) {
        var m = new java.util.HashMap<>(restructuredOn);
        m.put(loanId, date);
        return new AssetState(lossIdentified, writtenOff, m);
    }
}
