package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import qupath.lib.images.servers.ImageServer;
import qupath.lib.objects.PathObject;
import qupath.lib.regions.RegionRequest;
import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.util.*;

final class SpotPreview {
    record Result(byte[] bytes,String caption){}
    static int frame(JsonObject cfg,int count){
        int frame=cfg.get("previewFrame").getAsInt();
        if(frame>count)throw new IllegalArgumentException("Preview frame exceeds the movie length.");
        return frame==0?count/2:frame-1;
    }
    static Result draw(ImageServer<BufferedImage> server,Collection<PathObject> objects,JsonObject cfg,int t,int objectT,boolean overlay)throws IOException{
        int band=cfg.get("channel").getAsInt()-1;
        double down=Math.max(1,Math.max(server.getWidth(),server.getHeight())/720.);
        var plane=server.readRegion(RegionRequest.createInstance(server.getPath(),down,0,0,server.getWidth(),server.getHeight(),0,t));
        int w=plane.getWidth(),h=plane.getHeight();
        var values=plane.getRaster().getSamples(0,0,w,h,band,(float[])null);
        var sorted=values.clone();Arrays.sort(sorted);
        double lo=sorted[sorted.length/100],hi=sorted[(int)(.9997*(sorted.length-1))];
        var thumb=new BufferedImage(w,h,BufferedImage.TYPE_INT_RGB);
        for(int i=0;i<values.length;i++)thumb.setRGB(i%w,i/w,(int)Math.clamp((values[i]-lo)*255./Math.max(1e-10,hi-lo),0.,255.)*0x010101);
        var g=thumb.createGraphics();
        int count=0;
        boolean tracking=cfg.get("tracking").getAsBoolean();
        var transform=java.awt.geom.AffineTransform.getScaleInstance((double)w/server.getWidth(),(double)h/server.getHeight());
        try{
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON);
            g.setStroke(new BasicStroke(1.6f,BasicStroke.CAP_ROUND,BasicStroke.JOIN_ROUND));
            if(overlay)for(var obj:objects){
                var roi=obj.getROI();
                if(roi==null||roi.getT()!=objectT||!WorkflowSpots.owned(obj,WorkflowSpots.prefix(cfg)))continue;
                if(WorkflowSpots.trail(obj)){
                    if(tracking){g.setColor(new Color(0xffbf50));g.draw(transform.createTransformedShape(roi.getShape()));}
                    continue;
                }
                if(tracking&&!obj.getMeasurementList().containsKey(WorkflowSpots.ID))continue;
                count++;
                g.setColor(new Color(!tracking?0x51e9ff:Objects.toString(obj.getPathClass(),"").endsWith(" linked")?0x60f7aa:0xec95dd));
                double x=w*roi.getCentroidX()/server.getWidth(),y=h*roi.getCentroidY()/server.getHeight();
                g.draw(new java.awt.geom.Ellipse2D.Double(x-3,y-3,6,6));
            }
        }finally{g.dispose();}
        var bytes=new ByteArrayOutputStream();
        ImageIO.write(thumb,"png",bytes);
        return new Result(bytes.toByteArray(),"Frame "+(t+1)+" · "+count+(tracking?" linked spots":" spots"));
    }
    private SpotPreview(){}
}
