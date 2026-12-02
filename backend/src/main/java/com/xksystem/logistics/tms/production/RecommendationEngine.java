package com.xksystem.logistics.tms.production;
import java.time.Instant;
import java.util.*;
/** Pure synthetic evaluation; no production activation or trusted data adapter. */
public final class RecommendationEngine {
    public enum Qualification { VERIFIED, REJECTED, UNKNOWN }
    public record Candidate(UUID driver, UUID tractor, UUID trailer, Qualification qualification,
                            boolean available, boolean fixedPair, int dailyAssignments, Instant lastAssignment) {}
    public record Result(List<Candidate> candidates, boolean truncated) {}
    private static final int MAX_INPUT = 10000;
    public Result evaluateSynthetic(List<Candidate> input, int limit) {
        Objects.requireNonNull(input);
        if (limit < 1 || limit > 100 || input.size() > MAX_INPUT) throw new IllegalArgumentException("bounds");
        var seen = new HashSet<List<UUID>>();
        var eligible = new ArrayList<Candidate>();
        for (var c : input) {
            if (c == null || c.driver() == null || c.tractor() == null || c.trailer() == null || c.tractor().equals(c.trailer()) || c.dailyAssignments() < 0) continue;
            if (!seen.add(List.of(c.driver(), c.tractor(), c.trailer()))) throw new IllegalArgumentException("duplicate combination");
            if (c.qualification() != Qualification.VERIFIED || !c.available()) continue;
            eligible.add(c);
        }
        // Null history is unknown, not proof of never having been assigned.
        eligible.sort(Comparator.comparing(Candidate::fixedPair).reversed()
            .thenComparingInt(Candidate::dailyAssignments)
            .thenComparing(Candidate::lastAssignment, Comparator.nullsLast(Comparator.naturalOrder())));
        return new Result(List.copyOf(eligible.subList(0, Math.min(limit, eligible.size()))), eligible.size() > limit);
    }
}
