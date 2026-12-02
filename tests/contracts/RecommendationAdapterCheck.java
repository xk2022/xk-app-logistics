import com.xksystem.logistics.tms.production.RecommendationDataAdapter;
import com.xksystem.logistics.tms.production.RecommendationDataAdapter.*;
import java.time.Instant;
import java.util.*;
public class RecommendationAdapterCheck {
    static int n;
    static void check(boolean b){if(!b)throw new AssertionError();n++;}
    static void rejects(Runnable r){try{r.run();throw new AssertionError();}catch(IllegalArgumentException|IllegalStateException e){n++;}}
    public static void main(String[] args){
        var ids=List.of(new UUID(0,1),new UUID(0,2),new UUID(0,3));
        var start=Instant.EPOCH;var end=start.plusSeconds(86400);
        var a=new RecommendationDataAdapter((d,t,l,s,e)->Optional.of(new Facts(d,t,l,true,false,new History(2,s))));
        check(a.inspect(List.of(ids),start,end).size()==1);
        check(!a.productionApproved());
        check(a.inspect(List.of(),start,end).isEmpty());
        rejects(()->a.inspect(List.of(ids,ids),start,end));
        rejects(()->a.inspect(List.of(List.of(ids.get(0),ids.get(1),ids.get(1))),start,end));
        rejects(()->a.inspect(Collections.nCopies(101,ids),start,end));
        rejects(()->a.inspect(List.of(ids),end,start));
        check(new RecommendationDataAdapter((d,t,l,s,e)->Optional.empty()).inspect(List.of(ids),start,end).isEmpty());
        check(new RecommendationDataAdapter((d,t,l,s,e)->Optional.of(new Facts(d,t,l,true,true,new History(0,null)))).inspect(List.of(ids),start,end).isEmpty());
        check(new RecommendationDataAdapter((d,t,l,s,e)->Optional.of(new Facts(d,t,l,false,false,new History(0,null)))).inspect(List.of(ids),start,end).isEmpty());
        rejects(()->new RecommendationDataAdapter((d,t,l,s,e)->{throw new IllegalStateException("source failure");}).inspect(List.of(ids),start,end));
        rejects(()->new RecommendationDataAdapter((d,t,l,s,e)->Optional.of(new Facts(t,d,l,true,false,new History(0,null)))).inspect(List.of(ids),start,end));
        System.out.println("PASS: "+n+" adapter checks");
    }
}
