package qupath.ext.ciworkflow;

import javafx.animation.PauseTransition;
import javafx.util.Duration;
import java.util.*;

/** One FX-thread transport per linked detector, image and frame range. */
final class SpotTimeline {
    record State(String id,int frame,boolean playing,long revision){}
    private final PauseTransition tick=new PauseTransition(Duration.millis(125));
    private final Set<SpotPlayer> players=new LinkedHashSet<>();
    private final int count;
    private Runnable notifyCanvas;
    private long painted=-1;
    private volatile State state;

    SpotTimeline(int count,int initial){
        this.count=count;
        state=new State(UUID.randomUUID().toString(),initial,false,0);
        tick.setOnFinished(e->{
            if(!state.playing())return;
            if(ready())change((state.frame()+1)%count,true);
            else pause();
        });
    }

    State state(){return state;}
    boolean unused(){return players.isEmpty()&&notifyCanvas==null;}

    void canvas(Runnable signal){
        if(signal==null && notifyCanvas!=null){
            notifyCanvas=null;
            pause();
            painted=-1;
        }else notifyCanvas=signal;
    }

    void join(SpotPlayer player){
        players.add(player);
        player.follow(state);
        schedule();
    }

    void leave(SpotPlayer player){
        players.remove(player);
        pause();
    }

    void play(){if(count>1)change(state.frame(),true);}
    void pause(){change(state.frame(),false);}
    void seek(int frame){if(frame>=0&&frame<count)change(frame,false);}

    private void change(int frame,boolean playing){
        if(frame==state.frame() && playing==state.playing())return;
        tick.stop();
        state=new State(state.id(),frame,playing,state.revision()+1);
        for(var player:players)player.follow(state);
        if(notifyCanvas!=null)notifyCanvas.run();
        schedule();
    }

    void painted(long revision){
        if(revision!=state.revision()||painted==revision)return;
        painted=revision;
        schedule();
    }

    private boolean ready(){
        return (notifyCanvas==null || painted==state.revision())
                && players.stream().allMatch(p->p.showing(state.frame()));
    }

    // Back-pressure: allow one outstanding frame. A missing canvas or failed
    // image cannot keep the clock running forever.
    void schedule(){
        if(!state.playing())return;
        tick.stop();
        tick.setDuration(Duration.millis(ready()?125:5000));
        tick.playFromStart();
    }
}
