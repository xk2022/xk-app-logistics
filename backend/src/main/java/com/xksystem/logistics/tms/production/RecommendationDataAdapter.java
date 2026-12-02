package com.xksystem.logistics.tms.production;

import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.function.Supplier;

/** Unregistered read-only prototype. No production qualification or activation. */
public final class RecommendationDataAdapter {
    public record History(long count, Instant last) {}
    public record Facts(UUID driver, UUID tractor, UUID trailer, boolean administrativelyAvailable,
                        boolean occupied, History history) {}

    @FunctionalInterface
    public interface Reader {
        Optional<Facts> read(UUID driver, UUID tractor, UUID trailer, Instant start, Instant end);

        /**
         * The default supports pure in-memory readers only. A persistent reader
         * must override this with its consistent database transaction boundary.
         */
        default <T> T inSnapshot(Supplier<T> work) { return work.get(); }
    }

    /** Explicit engineering fixture input, never an approved customer policy. */
    public record SyntheticAssessment(RecommendationEngine.Qualification qualification, boolean fixedPair) {}

    private final Reader reader;
    private final RecommendationEngine engine=new RecommendationEngine();

    public RecommendationDataAdapter(Reader reader) { this.reader=Objects.requireNonNull(reader); }

    public List<Facts> inspect(List<List<UUID>> combinations, Instant start, Instant end) {
        var requested=validate(combinations,start,end);
        return reader.inSnapshot(() -> inspectSnapshot(requested,start,end));
    }

    /**
     * Production policy and legal qualifications are unconfirmed. Administrative
     * facts must never promote UNKNOWN to VERIFIED or authorize dispatch.
     */
    public RecommendationEngine.Result recommend(List<List<UUID>> combinations, Instant start, Instant end, int limit) {
        return evaluateSynthetic(combinations,start,end,limit,
            facts -> new SyntheticAssessment(RecommendationEngine.Qualification.UNKNOWN,false));
    }

    /**
     * Isolated synthetic engineering evaluation only. No Spring bean, HTTP route,
     * policy activation flag or dispatch writer registers this prototype. The
     * caller supplies explicit synthetic qualifications; none are inferred from
     * FMS availability, dates, diagnostic history or a draft policy version.
     */
    public RecommendationEngine.Result evaluateSynthetic(List<List<UUID>> combinations, Instant start, Instant end,
                                                         int limit, Function<Facts,SyntheticAssessment> assessments) {
        var requested=validate(combinations,start,end);
        if (limit<1 || limit>100) throw new IllegalArgumentException("bounds");
        Objects.requireNonNull(assessments);
        return reader.inSnapshot(() -> {
            var candidates=new ArrayList<RecommendationEngine.Candidate>();
            for (var facts:inspectSnapshot(requested,start,end)) {
                var assessment=assessments.apply(facts);
                var qualification=assessment==null?RecommendationEngine.Qualification.UNKNOWN:assessment.qualification();
                candidates.add(new RecommendationEngine.Candidate(facts.driver(),facts.tractor(),facts.trailer(),
                    qualification,true,assessment!=null && assessment.fixedPair(),
                    Math.toIntExact(facts.history().count()),facts.history().last()));
            }
            // Assembly, assessment and the pure core all finish before leaving
            // the same snapshot. No facts are re-read in a later transaction.
            return engine.evaluateSynthetic(candidates,limit);
        });
    }

    private List<Facts> inspectSnapshot(List<List<UUID>> combinations, Instant start, Instant end) {
        var result=new ArrayList<Facts>();
        for (var ids:combinations) {
            var found=reader.read(ids.get(0),ids.get(1),ids.get(2),start,end);
            if (found==null) throw new IllegalStateException("missing source result");
            if (found.isEmpty()) continue;
            var facts=found.get();
            if (!ids.equals(Arrays.asList(facts.driver(),facts.tractor(),facts.trailer())))
                throw new IllegalStateException("identity mismatch");
            var history=facts.history();
            // Invalid/overflowing aggregates cannot become a smaller engine load.
            // A positive window count requires its latest timestamp inside the
            // window; a zero count permits only older history or no history.
            // These are aggregate invariants, not an approved workload policy.
            boolean validHistory=history!=null && history.count()>=0 && history.count()<=Integer.MAX_VALUE
                && (history.count()==0
                    ? history.last()==null || history.last().isBefore(start)
                    : history.last()!=null && !history.last().isBefore(start))
                && (history.last()==null || history.last().isBefore(end));
            if (facts.administrativelyAvailable() && !facts.occupied() && validHistory) result.add(facts);
        }
        return List.copyOf(result);
    }

    private static List<List<UUID>> validate(List<List<UUID>> combinations, Instant start, Instant end) {
        Objects.requireNonNull(combinations);
        if (combinations.size()>100 || start==null || end==null || !start.isBefore(end))
            throw new IllegalArgumentException("bounds");
        var seen=new HashSet<List<UUID>>();
        var requested=new ArrayList<List<UUID>>();
        for (var ids:combinations) {
            if (ids==null || ids.size()!=3 || ids.stream().anyMatch(Objects::isNull) || ids.get(1).equals(ids.get(2)))
                throw new IllegalArgumentException("invalid combination");
            var copy=List.copyOf(ids);
            if (!seen.add(copy)) throw new IllegalArgumentException("duplicate combination");
            requested.add(copy);
        }
        return List.copyOf(requested);
    }

    /** Inspection and synthetic results are not approved production recommendations. */
    public boolean productionApproved() { return false; }
}
