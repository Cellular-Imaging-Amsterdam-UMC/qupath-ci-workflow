package qupath.ext.ciworkflow;

import java.util.*;

/** View data is deliberately separate from settings passed to adapters. */
record CanvasLayout(Map<String,Box> boxes, Map<String,List<Point>> routes, List<Group> groups) {
    record Box(boolean preview,int width,int extra) {
        Box {
            if (width<219 || width>1200 || extra<0 || extra>900)
                throw new IllegalArgumentException("Invalid block dimensions.");
        }
    }
    record Point(double x,double y) {
        Point {
            if (!(x>=0 && x<=9000 && y>=0 && y<=9000)) throw new IllegalArgumentException("Invalid routing point.");
        }
    }
    record Group(String title,List<String> members,boolean collapsed) {
        Group {
            title=title.strip();
            members=List.copyOf(members);
            if (title.isBlank() || title.length()>64 || members.size()<2 || members.size()>40)
                throw new IllegalArgumentException("Choose two or more steps and a name of up to 64 characters.");
        }
    }
    CanvasLayout() {this(Map.of(),Map.of(),List.of());}
    CanvasLayout {
        boxes=Map.copyOf(boxes);
        groups=List.copyOf(groups);
        var ids=new HashSet<String>();
        for (var group:groups) for (var id:group.members())
            if (!ids.add(id)) throw new IllegalArgumentException("Expand and ungroup the existing subworkflow first.");
        var copy=new HashMap<String,List<Point>>();
        routes.forEach((key,points)->{
            if (points.size()>20) throw new IllegalArgumentException("Up to 20 points per connection.");
            copy.put(key,List.copyOf(points));
        });
        routes=Map.copyOf(copy);
    }
    static String key(Workflow.Link link) {return link.source()+"/"+link.target()+"/"+link.port().name();}
    CanvasLayout retain(List<Workflow.Step> steps,List<Workflow.Link> links) {
        var b=new HashMap<String,Box>();
        var r=new HashMap<String,List<Point>>();
        var ids=new HashSet<String>();
        for (var step:steps) {
            ids.add(step.id());
            if(boxes.containsKey(step.id())) b.put(step.id(),boxes.get(step.id()));
        }
        for (var link:links) if(routes.containsKey(key(link))) r.put(key(link),routes.get(key(link)));
        return new CanvasLayout(b,r,groups.stream().filter(g->ids.containsAll(g.members())).toList());
    }
    CanvasLayout box(String id,Box value) {
        var b=new HashMap<>(boxes); b.put(id,value);
        return new CanvasLayout(b,routes,groups);
    }
    CanvasLayout route(String key,List<Point> points) {
        var r=new HashMap<>(routes);
        if(points.isEmpty()) r.remove(key); else r.put(key,points);
        return new CanvasLayout(boxes,r,groups);
    }
    CanvasLayout group(Group old,Group next) {
        var g=new ArrayList<>(groups);
        if(old!=null) g.remove(old);
        if(next!=null) g.add(next);
        return new CanvasLayout(boxes,routes,g);
    }
    Group find(String id) {return groups.stream().filter(g->g.members().contains(id)).findFirst().orElseThrow();}

    /** Move each step once, including hidden members of a folded card.
     * Each typed link retains its own saved bends, even on a bundled Data wire. */
    static Workflow moveTogether(Workflow graph, Set<String> ids, double dx, double dy) {
        if (ids.isEmpty() || !Double.isFinite(dx) || !Double.isFinite(dy))
            throw new IllegalArgumentException("Invalid selection move.");
        for (var id : ids) graph.step(id);
        var steps = graph.steps().stream().map(s -> !ids.contains(s.id()) ? s :
                new Workflow.Step(s.id(),s.kind(),s.x()+dx,s.y()+dy,s.settings(),s.bypass())).toList();
        var layout = graph.editor();
        var routes = new LinkedHashMap<>(layout.routes());
        for (var link : graph.links()) {
            if (!ids.contains(link.source()) || !ids.contains(link.target())) continue;
            routes.computeIfPresent(key(link), (k,points) -> points.stream().map(p ->
                    new Point(Math.clamp(p.x()+dx,0,9000), Math.clamp(p.y()+dy,0,9000))).toList());
        }
        return new Workflow(1,steps,graph.links(),new CanvasLayout(layout.boxes(),routes,layout.groups()));
    }

    static Workflow insert(Workflow graph, Workflow source, Group template, double x,double y) {
        return insert(graph, source, template, x, y, false);
    }

    static Workflow insert(Workflow graph, Workflow source, Group template, double x,double y,boolean snap) {
        var ids=new LinkedHashMap<String,String>();
        var steps=new ArrayList<>(graph.steps());
        var links=new ArrayList<>(graph.links());
        var layout=graph.editor();
        var original=template.members().stream().map(source::step).toList();
        double left=original.stream().mapToDouble(Workflow.Step::x).min().orElseThrow();
        double top=original.stream().mapToDouble(Workflow.Step::y).min().orElseThrow();
        for (var s:original) {
            if(s.kind().isSource()) throw new IllegalArgumentException("Keep image sources outside subworkflows.");
            var id="part-"+UUID.randomUUID().toString().substring(0,12);
            ids.put(s.id(),id);
        }
        for(var s:original){
            var id=ids.get(s.id());
            var settings=s.settings().deepCopy();
            if(s.kind()==Workflow.Kind.EXTRA_MEASUREMENTS && settings.get("assignment") instanceof com.google.gson.JsonObject filters){
                for(String key:List.of("childStep","parentStep")){
                    if(filters.has(key)){
                        String value=filters.get(key).getAsString();
                        filters.addProperty(key,ids.getOrDefault(value,value));
                    }
                }
            }
            double px = Math.min(8000,x+s.x()-left), py = Math.min(8000,y+s.y()-top);
            if (snap) {
                px = Math.round(px/20.0)*20;
                py = Math.round(py/20.0)*20;
            }
            steps.add(new Workflow.Step(id,s.kind(),px,py,settings,s.bypass()));
            var box=source.editor().boxes().get(s.id());
            if(box!=null) layout=layout.box(id,box);
        }
        for(var l:source.links()) if(ids.containsKey(l.source()) && ids.containsKey(l.target())){
            var link=new Workflow.Link(ids.get(l.source()),ids.get(l.target()),l.port());
            links.add(link);
            var points=source.editor().routes().get(key(l));
            if(points!=null) layout=layout.route(key(link),points.stream().map(p->new Point(
                    Math.clamp(x+p.x()-left,0,9000),Math.clamp(y+p.y()-top,0,9000))).toList());
        }
        return new Workflow(1,steps,links,layout.group(null,new Group(template.title(),List.copyOf(ids.values()),true)));
    }
}
