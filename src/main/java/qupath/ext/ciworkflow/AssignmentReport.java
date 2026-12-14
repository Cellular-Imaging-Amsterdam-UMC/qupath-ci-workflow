package qupath.ext.ciworkflow;

import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.layout.BorderPane;
import javafx.scene.web.WebView;
import javafx.stage.Stage;
import qupath.lib.projects.ProjectImageEntry;
import qupath.ext.ciworkflow.ObjectAssignment.Counts;
import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.nio.file.*;
import java.io.IOException;
import java.util.*;
import java.util.List;
import java.util.regex.Pattern;

/** Per-image counts with pooled denominators, never averages of percentages. */
final class AssignmentReport {
    private static final Pattern WELL=Pattern.compile("([A-Za-z]{1,2})0*([1-9][0-9]{0,2})");
    private record Row(String name, String group, String well, String plate, String field, Counts counts){}
    private record Key(String plate,String well){}
    private static String esc(String s){
        return s.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;");
    }
    private static String csv(String s){return "\""+s.replace("\"","\"\"")+"\"";}
    private static String pct(double n){return Double.isFinite(n)?String.format(Locale.ROOT,"%.2f",n):"n/a";}
    private static Counts sum(List<Row> rows){
        return rows.stream().map(Row::counts).reduce(new Counts(0,0,0,0),Counts::plus);
    }
    private static String numbers(Counts c){
        return ","+c.targets()+","+c.positive()+","+c.detections()+","+c.assigned()+","
                +(c.targets()==0?"":Double.toString(c.percentage()))+"\n";
    }

    static void write(Path folder,List<ProjectImageEntry<BufferedImage>> entries,List<Counts> counts,
                      ObjectAssignment.Options opt)throws IOException {
        var wells=new LinkedHashMap<Key,List<Row>>();
        var groups=new TreeMap<String,List<Row>>();
        var rows=new ArrayList<Row>();
        String cols=",Targets,Positive,Detections,Assigned,Percent\n";
        var fields=new StringBuilder("Image,Group,Plate,Well,Field"+cols);
        var summary=new StringBuilder("Category,Plate,Name,Fields"+cols);
        var sources=new LinkedHashMap<String,Integer>();
        for(int i=0;i<entries.size();i++){
            var entry=entries.get(i);
            var m=entry.getMetadata();
            String plate=m.getOrDefault("HCS plate","");
            String source=m.getOrDefault("HCS plate source",plate);
            int number=sources.computeIfAbsent(source,k->sources.size()+1);
            if(!plate.isBlank())plate=number+" · "+plate;
            var r=new Row(entry.getImageName(),ImageGroups.name(entry),m.getOrDefault("HCS well",""),plate,
                    m.getOrDefault("HCS field",m.getOrDefault("Field",entry.getID())),counts.get(i));
            rows.add(r);
            if(!r.group.isBlank())groups.computeIfAbsent(r.group,k->new ArrayList<>()).add(r);
            if(!r.well.isBlank())wells.computeIfAbsent(new Key(r.plate,r.well),k->new ArrayList<>()).add(r);
            fields.append(csv(r.name)+","+csv(r.group)+","+csv(r.plate)+","+csv(r.well)+","+csv(r.field)+numbers(r.counts));
        }
        var total=sum(rows);
        var title=opt.prefix()+" · Positive "+opt.target().toString().toLowerCase(Locale.ROOT);
        String caption=total.positive()+" / "+total.targets()+" positive   ·   "+total.assigned()+" / "+total.detections()
                +" detections assigned   ·   "+rows.size()+" images";
        var html=new StringBuilder("<!doctype html><meta charset=utf-8><title>Object assignment</title><style>"
                +"body{font:15px system-ui,sans-serif;margin:24px;color:#183d39;background:#fff}img,svg{width:100%;height:auto}table{width:100%;border-collapse:collapse}"
                +"td,th{padding:7px;text-align:right;border-bottom:1px solid #dfece7}td:first-child,th:first-child{text-align:left}th{background:#e2f1ee}p{line-height:1.55}</style>");
        html.append("<h2>").append(esc(title)).append("</h2><p>").append(esc(caption)).append("</p><p>")
                .append(esc(opt.rule().toString())).append(" · Minimum count ").append(opt.minimum())
                .append(". Percentages pool all targets in the selected fields. Grey wells have no selected data. n/a means no targets.</p>");
        if(!groups.isEmpty()){
            var items=new ArrayList<>(groups.entrySet());
            for(int start=0;start<items.size();start+=100){
                var page=new LinkedHashMap<String,List<Row>>();
                for(var group:items.subList(start,Math.min(start+100,items.size())))page.put(group.getKey(),group.getValue());
                var bars=bars(title,page);
                bars.save(folder,start==0?"groups":"groups-"+(start/100+1),html);
            }
            table(html,"Image groups");
            for(var item:groups.entrySet())row(html,summary,"Group","",item.getKey(),item.getValue());
            html.append("</table>");
        }
        int index=0;
        var plates=new LinkedHashMap<String,Map<String,List<Row>>>();
        wells.forEach((key,value)->plates.computeIfAbsent(key.plate,k->new TreeMap<>()).put(key.well,value));
        for(var plate:plates.entrySet()){
            var map=heatmap(title,plate.getKey(),plate.getValue());
            if(map!=null)map.save(folder,"plate-"+(++index),html);
            table(html,"Wells · "+plate.getKey());
            for(var item:plate.getValue().entrySet())row(html,summary,"Well",plate.getKey(),item.getKey(),item.getValue());
            html.append("</table>");
        }
        if(groups.isEmpty()&&wells.isEmpty()){
            table(html,"Images");
            for(var r:rows)row(html,summary,"Image","",r.name,List.of(r));
            html.append("</table>");
        }
        Files.writeString(folder.resolve("fields.csv"),fields);
        Files.writeString(folder.resolve("summary.csv"),summary);
        Files.writeString(folder.resolve("assignment.html"),html);
    }
    private static void table(StringBuilder html,String name){
        html.append("<h3>").append(esc(name)).append("</h3><table><tr><th>Name</th><th>Fields</th><th>Targets</th><th>Positive</th><th>Assigned</th><th>Detections</th><th>%</th></tr>");
    }
    private static void row(StringBuilder html,StringBuilder csv,String category,String plate,String name,List<Row> rows){
        var c=sum(rows);
        csv.append(category+","+csv(plate)+","+csv(name)+","+rows.size()+numbers(c));
        html.append("<tr><td>"+esc(name)+"</td><td>"+rows.size()+"</td><td>"+c.targets()+"</td><td>"+c.positive()+"</td><td>"
                +c.assigned()+"</td><td>"+c.detections()+"</td><td>"+pct(c.percentage())+"</td></tr>");
    }
    private static final String INK="#163c3b";
    private static class Figure {
        final BufferedImage image;
        final Graphics2D g;
        final StringBuilder svg=new StringBuilder();
        Figure(int width,int height,String title){
            image=new BufferedImage(width,height,BufferedImage.TYPE_INT_RGB);
            g=image.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON);
            svg.append("<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 "+width+" "+height+"'>");
            rect(0,0,width,height,"#ffffff",0);
            text(24,36,title,23,INK,false);
        }
        void rect(int x,int y,int w,int h,String color,int radius){
            g.setColor(Color.decode(color));g.fillRoundRect(x,y,w,h,2*radius,2*radius);
            svg.append("<rect x='"+x+"' y='"+y+"' width='"+w+"' height='"+h+"' rx='"+radius+"' fill='"+color+"'/>");
        }
        void text(int x,int y,String text,int size,String color,boolean center){
            g.setColor(Color.decode(color));
            g.setFont(new Font("SansSerif",Font.BOLD,size));
            g.drawString(text,x-(center?g.getFontMetrics().stringWidth(text)/2:0),y);
            svg.append("<text x='"+x+"' y='"+y+"' fill='"+color+"' text-anchor='"+(center?"middle":"start")+
                    "' font-family='sans-serif' font-weight='bold' font-size='"+size+"'>"+esc(text)+"</text>");
        }
        void save(Path folder,String name,StringBuilder html)throws IOException {
            svg.append("</svg>");g.dispose();
            html.append(svg);
            Files.writeString(folder.resolve(name+".svg"),svg);
            ImageIO.write(image,"PNG",folder.resolve(name+".png").toFile());
        }
    }
    private static Figure bars(String title,Map<String,List<Row>> groups){
        var fig=new Figure(1050,100+52*groups.size(),title);
        fig.text(24,68,"Pooled percentage per group   ·   dots show individual fields",15,INK,false);
        int y=84;
        double max=groups.values().stream().flatMap(List::stream).mapToDouble(r->r.counts.percentage()).filter(Double::isFinite).max().orElse(100);
        double scale=650/Math.max(1,max);
        for(var item:groups.entrySet()){
            String name=item.getKey();
            var c=sum(item.getValue());
            fig.text(24,y+22,name.length()>22?name.substring(0,20)+"…":name,16,INK,false);
            fig.rect(265,y,650,32,"#e6efee",6);
            fig.rect(265,y,(int)Math.round(scale*c.percentage()),32,"#21847d",6);
            int i=0;
            for(var row:item.getValue()){
                if(!Double.isFinite(row.counts.percentage()))continue;
                int x=265+(int)Math.round(scale*row.counts.percentage());
                int dy=y+16+((i++%3)-1)*7;
                fig.rect(x-5,dy-5,10,10,INK,5);fig.rect(x-3,dy-3,6,6,"#ffffff",3);
            }
            fig.text(940,y+22,pct(c.percentage())+(c.targets()>0?"%":""),18,INK,false);
            y+=52;
        }
        return fig;
    }
    private static Figure heatmap(String title,String plate,Map<String,List<Row>> wells){
        int height=0,width=0;
        var values=new HashMap<Integer,Counts>();
        double max=0;
        for(var item:wells.entrySet()){
            var m=WELL.matcher(item.getKey());
            if(!m.matches())return null;
            int y=0;
            for(char ch:m.group(1).toUpperCase(Locale.ROOT).toCharArray())y=y*26+ch-'A'+1;
            int x=Integer.parseInt(m.group(2));
            if(y>32||x>48)return null;
            width=Math.max(width,x);height=Math.max(height,y);
            var count=sum(item.getValue());
            if(count.targets()>0)max=Math.max(max,count.percentage());
            values.put(y*100+x,count);
        }
        int size=Math.max(width,(height*3+1)/2);
        width=size<=6?6:size<=12?12:size<=24?24:48;
        height=width*2/3;
        max=Math.max(5,Math.ceil(max/5)*5);
        var fig=new Figure(Math.max(840,92+width*60),168+height*48,title);
        fig.text(24,65,plate.isBlank()?"Selected wells":plate,16,INK,false);
        for(int x=1;x<=width;x++)fig.text(x*60+20,100,""+x,15,INK,true);
        for(int y=1;y<=height;y++){
            fig.text(26,90+y*48,y>26?"A"+(char)('A'+y-27):""+(char)('A'+y-1),15,INK,true);
            for(int x=1;x<=width;x++){
                var c=values.get(y*100+x);
                int left=x*60-8,top=y*48+62;
                double ratio=c==null||c.targets()==0?0:c.percentage()/max;
                String fill=c==null?"#e9efee":c.targets()==0?"#c3d1d1":shade(ratio);
                fig.rect(left,top,56,44,fill,7);
                if(c!=null)fig.text(left+28,top+27,c.targets()==0?"n/a":String.format(Locale.ROOT,"%.1f",c.percentage()),14,
                        ratio>.53||c.targets()==0?INK:"#ffffff",true);
            }
        }
        int y=height*48+124;
        fig.text(24,y+14,"0%",14,INK,false);
        for(int i=0;i<200;i++)fig.rect(62+i*2,y,2,16,shade(i/199.),0);
        fig.text(472,y+14,(int)max+"%     Grey = no selected field",14,INK,false);
        return fig;
    }
    private static String shade(double r){
        int a=r<.5?0x352160:0x168e8a,b=r<.5?0x168e8a:0xf9df60;
        double f=Math.clamp(2*r-(r<.5?0:1),0,1);
        int color=0;
        for(int k=0;k<24;k+=8)color|=(int)Math.round(((a>>k)&255)*(1-f)+((b>>k)&255)*f)<<k;
        return String.format(Locale.ROOT,"#%06x",color);
    }
    static void show(Stage owner,Path report){
        var stage=new Stage();stage.initOwner(owner);stage.setTitle("Object assignment results");
        WorkflowIcon.apply(stage);
        var view=new WebView();
        view.getEngine().setJavaScriptEnabled(false);
        view.getEngine().load(report.toUri().toString());
        var open=CiUi.button("Open folder");
        open.setOnAction(e->{
            try {java.awt.Desktop.getDesktop().open(report.getParent().toFile());}
            catch(Exception ex){new javafx.scene.control.Alert(javafx.scene.control.Alert.AlertType.ERROR,ex.getMessage()).show();}
        });
        var title=new Label("Object assignment",WorkflowIcon.view(26));
        var heading=new javafx.scene.layout.HBox(12,title,open);
        heading.setPadding(new javafx.geometry.Insets(10));
        stage.setScene(new Scene(new BorderPane(view,heading,null,null,null),960,690));
        stage.show();
    }
    private AssignmentReport(){}
}
