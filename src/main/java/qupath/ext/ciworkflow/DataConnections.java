package qupath.ext.ciworkflow;

import com.google.gson.JsonPrimitive;
import java.util.*;

import static qupath.ext.ciworkflow.Workflow.*;

/** Data is a presentation of typed links. The persisted graph and the runner always use the v1 ports. */
final class DataConnections {
    private DataConnections() {}

    static boolean data(Link link) { return link.port() != Port.RESULTS; }
    static String key(Link link) { return link.source()+"/"+link.target()+"/DATA"; }

    static boolean needsMeasurement(Step target) {
        var settings=target.settings();
        return target.kind()==Kind.FILTER_OBJECTS && (settings.has("minimum") || settings.has("maximum")) &&
                (!settings.has("valueSource") || new JsonPrimitive("MEASUREMENT").equals(settings.get("valueSource")));
    }

    /** Prefer the most informative compatible route. Object-only consumers keep the object subset of a plate. */
    static Port choose(Step source,Step target,Set<Port> active) {
        var accepted=EnumSet.noneOf(Port.class);
        accepted.addAll(target.kind().inputs());
        accepted.retainAll(source.outputs());
        accepted.remove(Port.RESULTS);
        if(accepted.isEmpty())
            throw new IllegalArgumentException(source.kind().label+" cannot supply the data required by "+target.kind().label+".");
        boolean objectsFirst=switch(target.kind()){
            case FILTER_OBJECTS -> !needsMeasurement(target);
            case MEASURE_OBJECTS, EXTRA_MEASUREMENTS, CONFLUENCE -> true;
            case IMAGE_PREPARATION -> new JsonPrimitive("ANNOTATIONS").equals(target.settings().get("crop"));
            default -> false;
        };
        // A plate's image set can be larger than its set of fields with labels.
        if (source.kind()==Kind.HCS_PLATE && accepted.contains(Port.IMAGES) && !objectsFirst
                && target.kind()!=Kind.OBJECT_CLASSIFIER && target.kind()!=Kind.FILTER_OBJECTS)
            return Port.IMAGES;
        var preference = objectsFirst ? List.of(Port.OBJECTS,Port.MEASUREMENTS,Port.IMAGES)
                : List.of(Port.MEASUREMENTS,Port.OBJECTS,Port.IMAGES);
        if (needsMeasurement(target) && accepted.contains(Port.MEASUREMENTS) && !source.bypass())
            return Port.MEASUREMENTS; // Keep a visible setup error if the requested measurements are off.
        for (var port : preference) if (accepted.contains(port) && active.contains(port)) return port;
        // An unconfigured producer can be wired before the user chooses settings.
        return preference.stream().filter(accepted::contains).findFirst().orElseThrow();
    }

    static Workflow connect(Workflow graph, String from, String to, String oldFrom, String oldTo) {
        var source=graph.step(from);
        var target=graph.step(to);
        var old=between(graph,oldFrom,oldTo);
        if (oldFrom!=null && (old.isEmpty() || !from.equals(oldFrom) && !to.equals(oldTo)))
            throw new IllegalArgumentException("Connection changed. Please try again.");
        if (!between(graph,from,to).isEmpty())throw new IllegalArgumentException("These steps already have a Data connection.");
        var ports=new HashMap<String,EnumSet<Port>>();
        graph.inspect(kind->true,ports);
        var active=ports.get(from);
        var links=new ArrayList<>(graph.links());
        int index=old.isEmpty()?links.size():links.indexOf(old.getFirst());
        links.removeAll(old);
        var view=graph.editor();
        // Keep compatible legacy channels and their individual bends on a reconnect.
        boolean retain=old.size()>1 && old.stream().allMatch(l->active.contains(l.port())
                && target.kind().inputs().contains(l.port()));
        List<Link> replacements;
        if (retain) replacements=old.stream().map(l->new Link(from,to,l.port())).toList();
        else if ((target.kind()==Kind.HCS_PLATE_QUALITY || target.kind()==Kind.CONFLUENCE)
                && active.contains(Port.IMAGES) && active.contains(Port.OBJECTS))
            replacements=List.of(new Link(from,to,Port.IMAGES),new Link(from,to,Port.OBJECTS));
        else replacements=List.of(new Link(from,to,choose(source,target,active)));
        links.addAll(index,replacements);
        for(int i=0;i<replacements.size() && i<old.size();i++){
            var points=view.routes().get(CanvasLayout.key(old.get(i)));
            if(points!=null)view=view.route(CanvasLayout.key(replacements.get(i)),points);
        }
        return new Workflow(1,graph.steps(),links,view);
    }

    static List<Link> between(Workflow graph,String from,String to) {
        return graph.links().stream().filter(l->data(l) && l.source().equals(from) && l.target().equals(to)).toList();
    }

    static Workflow disconnect(Workflow graph,String from,String to) {
        var remove=between(graph,from,to);
        return new Workflow(1,graph.steps(),graph.links().stream().filter(l->!remove.contains(l)).toList(),graph.editor());
    }
}
