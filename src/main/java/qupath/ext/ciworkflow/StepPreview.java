package qupath.ext.ciworkflow;

import qupath.lib.projects.ProjectImageEntry;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.nio.file.*;
import java.io.*;
import java.util.zip.ZipFile;
import javax.imageio.ImageIO;

final class StepPreview {
    static byte[] render(ProjectImageEntry<BufferedImage> entry, Path archive, boolean objects) throws Exception {
        BufferedImage image=null;
        if(archive!=null && Files.isRegularFile(archive) && archive.getFileName().toString().endsWith(".png")){
            image=ImageIO.read(archive.toFile());
        } else if (archive!=null && Files.isRegularFile(archive)) {
            try(var zip=new ZipFile(archive.toFile())) {
                var png=zip.stream().filter(z->z.getName().endsWith(".png") && z.getSize()>0 && z.getSize()<16_000_000).findFirst();
                if(png.isPresent())try(var in=zip.getInputStream(png.get());var data=ImageIO.createImageInputStream(in)){
                    var readers=ImageIO.getImageReaders(data);
                    if(readers.hasNext()){
                        var reader=readers.next();
                        try {
                            reader.setInput(data);
                            int scale=Math.max(1,Math.max(reader.getWidth(0),reader.getHeight(0))/720);
                            var opts=reader.getDefaultReadParam();
                            opts.setSourceSubsampling(scale,scale,0,0);
                            image=reader.read(0,opts);
                        } finally {reader.dispose();}
                    }
                }
            }
        }
        boolean overlay=image==null && objects;
        if(image==null && entry!=null) {
            image=entry.getThumbnail();
            if(image==null || dark(image)) {
                try(var server=entry.getServerBuilder().build()) {
                    if(image==null) image=qupath.lib.gui.commands.ProjectCommands.getThumbnailRGB(server);
                    if(image==null || dark(image)) image=contrast(server);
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
                if(meta!=null) {
                    var hierarchy=entry.readHierarchy();
                    g.setColor(new Color(70,255,190,185));
                    int count=0;
                    for(var obj:hierarchy.getDetectionObjects()){
                        var roi=obj.getROI();
                        if(roi==null || roi.getZ()!=0 || roi.getT()!=0)continue;
                        g.fillOval((int)(roi.getCentroidX()*w/meta.getWidth())-1,(int)(roi.getCentroidY()*h/meta.getHeight())-1,3,3);
                        if(++count==10000) break;
                    }
                }
            }
        }finally{g.dispose();}
        var bytes=new ByteArrayOutputStream();
        ImageIO.write(thumb,"jpg",bytes);
        return bytes.toByteArray();
    }

    private static boolean dark(BufferedImage image) {
        for(int y=0;y<image.getHeight();y+=2)
            for(int x=0;x<image.getWidth();x+=2)
                if((image.getRGB(x,y)&0x00f0f0f0)!=0)return false;
        return true;
    }

    /** Display-only stretch for floating point or low-signal thumbnails. */
    private static BufferedImage contrast(qupath.lib.images.servers.ImageServer<BufferedImage> server) throws IOException {
        double down=Math.max(1,Math.max(server.getWidth(),server.getHeight())/720.0);
        var req=qupath.lib.regions.RegionRequest.createInstance(server.getPath(),down,0,0,
                server.getWidth(),server.getHeight(),0,0);
        var sample=server.readRegion(req);
        if(server.isRGB())return sample;
        int w=sample.getWidth(),h=sample.getHeight();
        var rgb=new int[w*h];
        var raster=sample.getRaster();
        for(int band=0;band<Math.min(server.nChannels(),raster.getNumBands());band++){
            var values=raster.getSamples(0,0,w,h,band,(float[])null);
            float min=Float.POSITIVE_INFINITY,max=Float.NEGATIVE_INFINITY;
            for(float v:values)if(Float.isFinite(v)){min=Math.min(v,min);max=Math.max(v,max);}
            if(!(max>min))continue;
            var channel=server.getChannel(band).getColor();
            int color=channel==null || (channel&0xffffff)==0 ? 0xffffff : channel;
            for(int i=0;i<values.length;i++){
                double fraction=(values[i]-min)/(max-min);
                for(int bit=0;bit<=16;bit+=8){
                    int value=(int)Math.round(fraction*((color>>bit)&255));
                    rgb[i]|=Math.max((rgb[i]>>bit)&255,value)<<bit;
                }
            }
        }
        var result=new BufferedImage(w,h,BufferedImage.TYPE_INT_RGB);
        result.setRGB(0,0,w,h,rgb,0,w);
        return result;
    }
}
