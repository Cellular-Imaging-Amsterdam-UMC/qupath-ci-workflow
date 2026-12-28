package qupath.ext.ciworkflow;

import java.io.IOException;
import java.util.*;

/** One opt-in contact sheet for the selected project source. No other metadata leaves the project. */
record AnimationCohort(String focus, List<Member> members, int total, boolean currentLabels) {
    record Member(String key,String entryId,String label,String group,String bio,String tech,int thumbnail){}

    private static String condition(AnimationRecord.Design design){
        return design.condition().isBlank()?"Ungrouped":design.condition();
    }
    private static Map<String,List<AnimationRun.Input>> groups(AnimationRun run, AnimationRun.Input start){
        var byGroup=new LinkedHashMap<String,List<AnimationRun.Input>>();
        for(var item:run.inputs)if(item.step().equals(start.step()))
            byGroup.computeIfAbsent(condition(run.design(item)),k->new ArrayList<>()).add(item);
        return byGroup;
    }
    static List<Integer> counts(AnimationRun run,AnimationRun.Input start){
        return groups(run,start).values().stream().map(List::size).toList();
    }
    static AnimationCohort build(AnimationRun run,AnimationRun.Input start,AnimationFrames pool,int limit)throws IOException{
        var all=groups(run,start);
        int total=all.values().stream().mapToInt(List::size).sum();
        var members=new ArrayList<Member>();
        boolean current=false;
        for(var group:all.values()){
            int other=limit-(group.contains(start)?1:0);
            for(var item:group){
                if(!item.equals(start)&&other--<=0)continue;
                pool.check.run();
                var d=run.design(item);
                var e=run.entry(item.ref());
                var key=item.ref().id();
                current|=!run.design.containsKey(key);
                int thumbnail=e==null?-1:AnimationPlate.thumbnail(e,pool);
                members.add(new Member(key,key,item.ref().name(),condition(d),d.biological(),d.technical(),thumbnail));
            }
        }
        return new AnimationCohort(start.ref().id(),members,total,current);
    }
}
