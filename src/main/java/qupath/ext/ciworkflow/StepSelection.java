package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import java.util.*;

import static qupath.ext.ciworkflow.Workflow.*;

/** A workflow-local clipboard. Keep settings, including scripts, out of the web view and system clipboard. */
record StepSelection(List<Step> steps, List<Link> links, CanvasLayout layout) {
    record Paste(Workflow graph, List<String> ids) {}

    static StepSelection copy(Workflow graph, Set<String> selected) {
        if (selected.isEmpty()) throw new IllegalArgumentException("Select one or more steps.");
        for (String id : selected) graph.step(id);
        var steps = graph.steps().stream().filter(s -> selected.contains(s.id()))
                .map(s -> new Step(s.id(),s.kind(),s.x(),s.y(),s.settings(),s.bypass())).toList();
        var links = graph.links().stream().filter(l -> selected.contains(l.source()) && selected.contains(l.target())).toList();
        return new StepSelection(steps,links,graph.editor().retain(steps,links));
    }

    static JsonObject remap(Step step, Map<String,String> ids) {
        var settings=step.settings().deepCopy();
        if (step.kind()==Kind.EXTRA_MEASUREMENTS && settings.get("assignment") instanceof JsonObject assignment) {
            for (String key : List.of("childStep","parentStep")) {
                if (assignment.get(key) instanceof com.google.gson.JsonPrimitive value && ids.containsKey(value.getAsString()))
                    assignment.addProperty(key,ids.get(value.getAsString()));
            }
        }
        return settings;
    }

    Paste paste(Workflow graph, double x, double y, boolean snap) {
        var existing=graph.steps().stream().filter(s -> s.kind()==Kind.INPUT).findFirst();
        var ids = new LinkedHashMap<String,String>();
        var fresh = new ArrayList<String>();
        for (var step : steps) {
            if (step.kind()==Kind.INPUT && existing.isPresent()) {
                if (steps.size()==1 || !existing.get().settings().equals(step.settings()))
                    throw new IllegalArgumentException("Only one Project images step is allowed. Select the processing steps instead.");
                ids.put(step.id(),existing.get().id());
                continue;
            }
            String id=step.id().substring(0,Math.min(46,step.id().length()))+"-"+UUID.randomUUID().toString().substring(0,12);
            ids.put(step.id(),id);
            fresh.add(id);
        }
        if (graph.steps().size()+fresh.size()>40 || graph.links().size()+links.size()>150)
            throw new IllegalArgumentException("Pasting would exceed the limit of 40 steps or 150 connections.");
        double dx=x-steps.stream().mapToDouble(Step::x).min().orElseThrow();
        double dy=y-steps.stream().mapToDouble(Step::y).min().orElseThrow();
        var next=new ArrayList<>(graph.steps());
        var wires=new ArrayList<>(graph.links());
        var view=graph.editor();
        for (var step : steps) {
            String id=ids.get(step.id());
            if (!fresh.contains(id)) continue;
            double px=step.x()+dx, py=step.y()+dy;
            if (snap) {px=Math.round(px/20)*20;py=Math.round(py/20)*20;}
            next.add(new Step(id,step.kind(),px,py,remap(step,ids),step.bypass()));
            var box=layout.boxes().get(step.id());
            if (box!=null) view=view.box(id,box);
        }
        for (var link : links) {
            var copy=new Link(ids.get(link.source()),ids.get(link.target()),link.port());
            wires.add(copy);
            var points=layout.routes().get(CanvasLayout.key(link));
            if (points!=null && fresh.contains(copy.source())) view=view.route(CanvasLayout.key(copy),
                    points.stream().map(p -> new CanvasLayout.Point(shift(p.x(),dx,snap),shift(p.y(),dy,snap))).toList());
        }
        for (var group : layout.groups()) {
            var members=group.members().stream().map(ids::get).toList();
            view=view.group(null,new CanvasLayout.Group(group.title(),members,group.collapsed()));
        }
        return new Paste(new Workflow(1,next,wires,view),List.copyOf(fresh));
    }

    private static double shift(double value,double delta,boolean snap) {
        double n=Math.clamp(value+delta,0,9000);
        return snap ? Math.round(n/20)*20 : n;
    }

    static Workflow remove(Workflow graph, Set<String> ids) {
        if (ids.isEmpty()) throw new IllegalArgumentException("Select one or more steps.");
        for (String id : ids) graph.step(id);
        var remaining=graph.steps().stream().filter(s -> !ids.contains(s.id())).toList();
        if (remaining.stream().noneMatch(s -> s.kind().isSource()))
            throw new IllegalArgumentException("Keep at least one source. Deselect Project images or an HCS plate.");
        var links=graph.links().stream().filter(l -> !ids.contains(l.source()) && !ids.contains(l.target())).toList();
        var old=graph.editor();
        var groups=new ArrayList<CanvasLayout.Group>();
        for (var group : old.groups()) {
            var kept=group.members().stream().filter(id -> !ids.contains(id)).toList();
            if (kept.size()>=2) groups.add(new CanvasLayout.Group(group.title(),kept,group.collapsed()));
        }
        return new Workflow(1,remaining,links,new CanvasLayout(old.boxes(),old.routes(),groups));
    }
}
