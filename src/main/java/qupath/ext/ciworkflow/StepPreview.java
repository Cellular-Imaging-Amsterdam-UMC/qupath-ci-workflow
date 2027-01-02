package qupath.ext.ciworkflow;

import qupath.lib.projects.ProjectImageEntry;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.nio.file.*;
import java.io.*;
import java.util.zip.ZipFile;
import javax.imageio.ImageIO;

final class StepPreview {
    record Chart(String title,String path) {}

    static java.util.List<Chart> charts(Path archive) throws IOException {
        try(var zip=new ZipFile(archive.toFile())){
            var run=zip.getEntry("run.json");
            if(run==null || run.getSize()<0 || run.getSize()>2_000_000)return java.util.List.of();
            var charts=new java.util.ArrayList<Chart>();
            try(var in=new InputStreamReader(zip.getInputStream(run),java.nio.charset.StandardCharsets.UTF_8)){
                var json=com.google.gson.JsonParser.parseReader(in).getAsJsonObject();
                if(json.has("artifacts"))for(var item:json.getAsJsonArray("artifacts")){
                    var a=item.getAsJsonObject();
                    if(!a.has("path")||!a.has("kind")||!java.util.Set.of("plot","image").contains(a.get("kind").getAsString()))continue;
                    var path=a.get("path").getAsString();
                    if(path.endsWith(".png"))charts.add(new Chart(a.has("title")?a.get("title").getAsString():"Plot",path));
                }
            }
            return java.util.List.copyOf(charts);
        }
    }

    // Fit the visible area in physical pixels. Also bound requests from a zoomed-in canvas.
    record PlotSize(int width, int height) {
        static final PlotSize DEFAULT = new PlotSize(720,720);
        PlotSize {
            width = Math.clamp(width, 1, 2560);
            height = Math.clamp(height, 1, 2560);
        }
    }

    private static byte[] readPlot(InputStream in, PlotSize size) throws IOException {
        try (var data = ImageIO.createImageInputStream(in)) {
            if (data == null) return null;
            var readers = ImageIO.getImageReaders(data);
            if (!readers.hasNext()) return null;
            var reader = readers.next();
            try {
                reader.setInput(data);
                int width=reader.getWidth(0),height=reader.getHeight(0);
                if(width<1 || height<1 || (long)width*height>24_000_000L)
                    throw new IOException("Preview exceeds the 24-megapixel limit.");
                // Decimating at decode time erases thin strokes and small type. Reduce in
                // filtered stages instead, then send only the fitted PNG to the WebView.
                double scale=Math.min(1, Math.min((double)size.width/width, (double)size.height/height));
                int w=Math.max(1,(int)Math.round(width*scale)), h=Math.max(1,(int)Math.round(height*scale));
                BufferedImage image=reader.read(0);
                do {
                    width=Math.max(w,(width+1)/2);
                    height=Math.max(h,(height+1)/2);
                    var scaled=new BufferedImage(width,height,BufferedImage.TYPE_INT_RGB);
                    var g=scaled.createGraphics();
                    try {
                        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                            width==w && height==h ? RenderingHints.VALUE_INTERPOLATION_BICUBIC
                                                  : RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                        g.drawImage(image,0,0,width,height,Color.WHITE,null);
                    } finally { g.dispose(); }
                    image=scaled;
                } while(width>w || height>h);
                var bytes=new ByteArrayOutputStream();
                ImageIO.write(image,"png",bytes);
                return bytes.toByteArray();
            } finally { reader.dispose(); }
        }
    }

    static byte[] render(ProjectImageEntry<BufferedImage> entry, Path archive, Workflow.Step step, boolean input, String plot) throws Exception {
        return render(entry,archive,step,input,plot,PlotSize.DEFAULT);
    }

    static byte[] render(ProjectImageEntry<BufferedImage> entry, Path archive, Workflow.Step step, boolean input, String plot, PlotSize size) throws Exception {
        if (archive != null && step.kind() == Workflow.Kind.SAVE_RESULTS) {
            var selected = plot == null ? SavedOutputPreview.read(archive).getFirst().path() : plot;
            var file = SavedOutputPreview.png(archive, selected);
            if (file != null) try (var in = Files.newInputStream(file)) { return readPlot(in,size); }
        } else if(archive!=null && Files.isRegularFile(archive) && archive.getFileName().toString().endsWith(".png")){
            try(var in=Files.newInputStream(archive)){return readPlot(in,size);}
        } else if (archive!=null && Files.isRegularFile(archive)) {
            try(var zip=new ZipFile(archive.toFile())) {
                var png=zip.stream().filter(z->(plot==null || plot.equals(z.getName())) && z.getName().endsWith(".png") && z.getSize()>0 && z.getSize()<16_000_000).findFirst();
                if(png.isPresent())try(var in=zip.getInputStream(png.get())){return readPlot(in,size);}
            }
        }
        if(entry!=null && !step.bypass() && (step.kind()==Workflow.Kind.SPOT_DETECTION || step.kind()==Workflow.Kind.SPOT_TRACKING)){
            var cfg=WorkflowSpots.settings(step.settings(),step.kind()==Workflow.Kind.SPOT_TRACKING);
            try(var server=entry.getServerBuilder().build()){
                int t=SpotPreview.frame(cfg,WorkflowSpots.count(server,cfg));
                return SpotPreview.draw(server,!input&&entry.hasImageData()?entry.readHierarchy().getDetectionObjects():java.util.List.of(),cfg,t,t,!input).bytes();
            }
        }
        BufferedImage image=null;
        boolean overlay=!input && !step.kind().isSource() && !step.bypass()
                && step.outputs().contains(Workflow.Port.OBJECTS);
        if(entry!=null) {
            var channel=channel(step);
            if(channel!=null) {
                try(var server=entry.getServerBuilder().build()){
                    image=contrast(server,channel);
                }
            }
            if(image==null)image=entry.getThumbnail();
            if(image==null || dark(image) && channel==null) {
                try(var server=entry.getServerBuilder().build()) {
                    if(image==null) image=qupath.lib.gui.commands.ProjectCommands.getThumbnailRGB(server);
                    if(image==null || dark(image)) image=contrast(server,null);
                }
            }
        }
        if(image==null)return null;
        double scale=Math.min(1,720.0/Math.max(image.getWidth(),image.getHeight()));
        int w=Math.max(1,(int)Math.round(scale*image.getWidth())),h=Math.max(1,(int)Math.round(scale*image.getHeight()));
        var thumb=new BufferedImage(w,h,BufferedImage.TYPE_INT_RGB);
        var g=thumb.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0,0,w,h);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(image,0,0,w,h,null);
            if(overlay && entry.hasImageData()) {
                var meta=entry.getServerBuilder().getMetadata().orElse(null);
                if(meta==null)try(var server=entry.getServerBuilder().build()){meta=server.getMetadata();}
                var hierarchy=entry.readHierarchy();
                double sx=(double)w/meta.getWidth(),sy=(double)h/meta.getHeight();
                var transform=java.awt.geom.AffineTransform.getScaleInstance(sx,sy);
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON);
                g.setStroke(new BasicStroke(1.6f));
                // Include every object. Draw subpixel detections as small translucent marks,
                // rather than opaque discs that hide the tissue on dense sections.
                boolean dense=hierarchy.nObjects()>10000;
                for(var obj:hierarchy.getFlattenedObjectList(null)){
                    var roi=obj.getROI();
                    if(roi==null||roi.getZ()!=0||roi.getT()!=0)continue;
                    if(step.kind()==Workflow.Kind.CHANNEL_THRESHOLD){
                        if(obj.isAnnotation() && step.id().equals(obj.getMetadata().get("CI Workflow step"))){
                            var shape=transform.createTransformedShape(roi.getShape());
                            g.setColor(new Color(25,210,171,76));g.fill(shape);
                            g.setColor(new Color(98,255,207));g.draw(shape);
                        }
                        continue;
                    }
                    if(step.kind()==Workflow.Kind.PIXELS && obj.isAnnotation() && obj.getPathClass()!=null
                            && obj.getPathClass().getColor()!=null && roi.isArea()){
                        var color=new Color(obj.getPathClass().getColor());
                        g.setColor(new Color(color.getRed(),color.getGreen(),color.getBlue(),170));
                        g.fill(transform.createTransformedShape(roi.getShape()));
                        continue;
                    }
                    if(step.kind()==Workflow.Kind.SEGMENTATION) {
                        if(!step.id().equals(obj.getMetadata().get("CI Workflow step")))continue;
                    } else if(!obj.isDetection())continue;
                    var color=obj.isCell()?new Color(81,245,183,210):new Color(255,118,92);
                    if(dense && roi.getBoundsWidth()*sx<5 && roi.getBoundsHeight()*sy<5){
                        g.setColor(new Color(color.getRed(),color.getGreen(),color.getBlue(),105));
                        g.fillRect((int)(roi.getCentroidX()*sx),(int)(roi.getCentroidY()*sy),1,1);
                        continue;
                    }
                    g.setColor(color);
                    if(roi.isPoint() || roi.getBoundsWidth()*sx<4 || roi.getBoundsHeight()*sy<4)
                        g.fillOval((int)Math.round(roi.getCentroidX()*sx)-4,(int)Math.round(roi.getCentroidY()*sy)-4,8,8);
                    else g.draw(transform.createTransformedShape(roi.getShape()));
                }
            }
        }finally{g.dispose();}
        var bytes=new ByteArrayOutputStream();
        ImageIO.write(thumb,"jpg",bytes);
        return bytes.toByteArray();
    }

    static String channel(Workflow.Step step) {
        if(step.kind()==Workflow.Kind.CHANNEL_THRESHOLD && !step.bypass() && step.settings().has("channel"))
            return step.settings().get("channel").getAsString();
        if(step.kind()!=Workflow.Kind.SEGMENTATION || step.bypass()
                || !(step.settings().get("channels") instanceof com.google.gson.JsonObject channels)
                || !(channels.get("primary") instanceof com.google.gson.JsonObject first))return null;
        for(var key:java.util.List.of("secondary","third"))
            if(channels.get(key) instanceof com.google.gson.JsonObject extra && extra.has("index") && extra.get("index").getAsInt()>=0)
                return null;
        return first.has("name")?first.get("name").getAsString():null;
    }

    private static boolean dark(BufferedImage image) {
        for(int y=0;y<image.getHeight();y+=2)
            for(int x=0;x<image.getWidth();x+=2)
                if((image.getRGB(x,y)&0x00f0f0f0)!=0)return false;
        return true;
    }

    /** Display-only stretch for floating point or low-signal thumbnails. */
    private static BufferedImage contrast(qupath.lib.images.servers.ImageServer<BufferedImage> server,String only) throws IOException {
        double down=Math.max(1,Math.max(server.getWidth(),server.getHeight())/720.0);
        var req=qupath.lib.regions.RegionRequest.createInstance(server.getPath(),down,0,0,
                server.getWidth(),server.getHeight(),0,0);
        var sample=server.readRegion(req);
        if(server.isRGB() && only==null)return sample;
        int w=sample.getWidth(),h=sample.getHeight();
        var rgb=new int[w*h];
        var raster=sample.getRaster();
        boolean matched=false;
        for(int band=0;band<Math.min(server.nChannels(),raster.getNumBands());band++){
            if(only!=null&&!only.equals(server.getChannel(band).getName()))continue;
            matched=true;
            var values=raster.getSamples(0,0,w,h,band,(float[])null);
            float min=Float.POSITIVE_INFINITY,max=Float.NEGATIVE_INFINITY;
            for(float v:values)if(Float.isFinite(v)){min=Math.min(v,min);max=Math.max(v,max);}
            if(!(max>min))continue;
            var channel=server.getChannel(band).getColor();
            int color=only!=null || channel==null || (channel&0xffffff)==0 ? 0xffffff : channel;
            for(int i=0;i<values.length;i++){
                double fraction=(values[i]-min)/(max-min);
                for(int bit=0;bit<=16;bit+=8){
                    int value=(int)Math.round(fraction*((color>>bit)&255));
                    rgb[i]|=Math.max((rgb[i]>>bit)&255,value)<<bit;
                }
            }
        }
        if(!matched)return null;
        var result=new BufferedImage(w,h,BufferedImage.TYPE_INT_RGB);
        result.setRGB(0,0,w,h,rgb,0,w);
        return result;
    }
}
