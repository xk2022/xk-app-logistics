import com.xksystem.logistics.tms.production.RecommendationEngine;
import com.xksystem.logistics.tms.production.RecommendationEngine.*;
import java.time.Instant;
import java.util.*;
public class RecommendationEngineCheck {
    static int count;
    static void check(boolean ok) { if (!ok) throw new AssertionError("check "+count); count++; }
    static Candidate c(int id, Qualification q, boolean available, boolean fixed, int load, String last) {
        return new Candidate(new UUID(0,id),new UUID(1,id),new UUID(2,id),q,available,fixed,load,last==null?null:Instant.parse(last));
    }
    public static void main(String[] args) {
        var e=new RecommendationEngine();
        var a=c(1,Qualification.VERIFIED,true,true,9,"2026-12-01T00:00:00Z");
        var b=c(2,Qualification.VERIFIED,true,false,0,"2026-11-01T00:00:00Z");
        var d=c(3,Qualification.VERIFIED,true,false,0,"2026-11-02T00:00:00Z");
        var f=c(4,Qualification.VERIFIED,true,false,1,"2026-10-01T00:00:00Z");
        check(e.evaluateSynthetic(List.of(f,d,b,a),100).candidates().equals(List.of(a,b,d,f)));
        check(e.evaluateSynthetic(List.of(c(5,Qualification.UNKNOWN,true,true,0,null)),1).candidates().isEmpty());
        check(e.evaluateSynthetic(List.of(c(6,Qualification.REJECTED,true,true,0,null)),1).candidates().isEmpty());
        check(e.evaluateSynthetic(List.of(c(7,Qualification.VERIFIED,false,true,0,null)),1).candidates().isEmpty());
        check(e.evaluateSynthetic(List.of(c(8,Qualification.VERIFIED,true,true,-1,null)),1).candidates().isEmpty());
        check(e.evaluateSynthetic(List.of(a,b),1).truncated());
        check(!e.evaluateSynthetic(List.of(a),1).truncated());
        check(e.evaluateSynthetic(List.of(),1).candidates().isEmpty());
        try { e.evaluateSynthetic(List.of(a,a),2); throw new AssertionError(); } catch(IllegalArgumentException expected){count++;}
        try { e.evaluateSynthetic(List.of(a),0); throw new AssertionError(); } catch(IllegalArgumentException expected){count++;}
        check(e.evaluateSynthetic(List.of(c(9,Qualification.VERIFIED,true,false,0,null),b),2).candidates().getFirst().equals(b));
        System.out.println("PASS: "+count+" synthetic checks");
    }
}
