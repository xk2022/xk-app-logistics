package com.xksystem.logistics.tms.production;
import java.time.Instant;
import java.util.*;
/** Unregistered read-only prototype. No production qualification or activation. */
public final class RecommendationDataAdapter {
    public record History(long count, Instant last) {}
    public record Facts(UUID driver, UUID tractor, UUID trailer, boolean administrativelyAvailable, boolean occupied, History history) {}
    public interface Reader { Optional<Facts> read(UUID driver, UUID tractor, UUID trailer, Instant start, Instant end); }
    private final Reader reader;
    public RecommendationDataAdapter(Reader reader) { this.reader=Objects.requireNonNull(reader); }
    public List<Facts> inspect(List<List<UUID>> combinations, Instant start, Instant end) {
        Objects.requireNonNull(combinations);
        if (combinations.size()>100 || start==null || end==null || !start.isBefore(end)) throw new IllegalArgumentException("bounds");
        var seen=new HashSet<List<UUID>>();
        var result=new ArrayList<Facts>();
        for (var ids:combinations) {
            if(ids==null || ids.size()!=3 || ids.stream().anyMatch(Objects::isNull) || ids.get(1).equals(ids.get(2))) throw new IllegalArgumentException("invalid combination");
            if(!seen.add(List.copyOf(ids))) throw new IllegalArgumentException("duplicate combination");
            var f=reader.read(ids.get(0),ids.get(1),ids.get(2),start,end);
            if(f.isEmpty()) continue;
            var v=f.get();
            if(!ids.equals(Arrays.asList(v.driver(),v.tractor(),v.trailer()))) throw new IllegalStateException("identity mismatch");
            if(v.administrativelyAvailable() && !v.occupied() && v.history()!=null && v.history().count()>=0) result.add(v);
        }
        return List.copyOf(result);
    }
    /** Inspection facts are not recommendations. No approved policy exists. */
    public boolean productionApproved() { return false; }
}
