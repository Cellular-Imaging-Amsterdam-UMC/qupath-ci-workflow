package qupath.ext.ciworkflow;

import qupath.lib.images.servers.*;
import qupath.lib.regions.RegionRequest;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.*;
import static qupath.ext.ciworkflow.AnimationRecord.Ref;

/** Bounded display sampling. Stretch is fixed within a channel and series. */
final class AnimationFrames {
    record Series(int width,int height,int planes,int times,double pixelWidth,double pixelHeight,List<Integer> t,List<Integer> z,
                  List<String> clock,List<Integer> frames,String channel){}
    private final Map<String,Series> cache=new HashMap<>();
    // HCS steps often display the same field as a composite and as individual
    // channels. Keep at most one bounded static plane, never a plate or time stack.
    private record Plane(String id,String file,ImageServerMetadata metadata,BufferedImage tile,Series series){}
    private Plane lastPlane;
    private final AnimationRun source;
    final List<String> media=new ArrayList<>();
    private final int size,limit;
    static final long MEDIA_LIMIT=110_000_000L;
    private long bytes,projected;
    boolean estimating;

    // Sample display data with the same renderer and codec as the real export.
    // Count each encoded series once even when several scenes reuse it.
    int samples(int count){return estimating?Math.min(3,count):count;}
    void extrapolate(long before,int wanted,int sampled){
        if(estimating && sampled>0 && wanted>sampled)
            projected+=Math.round((bytes-before)*(double)(wanted-sampled)/sampled);
    }
    long projectedBytes(){return bytes+projected;}
    final Runnable check;
    final Consumer<String> status;
    AnimationFrames(AnimationRun source,int size,int limit,Runnable check,Consumer<String> status){
        this.source=source;this.size=size;this.limit=limit;this.check=check;this.status=status;
    }

    long bytes(){return bytes;}
    int put(byte[] image,String mime)throws IOException{
        if(bytes+image.length>MEDIA_LIMIT)throw new Full();
        bytes+=image.length;
        media.add("data:image/"+mime+";base64,"+Base64.getEncoder().encodeToString(image));
        return media.size()-1;
    }
    static final class Full extends IOException{
        Full(){super("Presentation exceeds the size limit. Choose fewer frames or a smaller image size.");}
    }
    static int sample(int i,int length,int count){
        return count==1?length/2:(int)Math.round((double)i*(length-1)/(count-1));
    }
    Series load(Ref ref,String channel,boolean firstZ)throws Exception{
        var key=List.of(ref.id(),ref.file(),Objects.toString(channel,""),String.valueOf(firstZ)).toString();
        if(cache.containsKey(key))return cache.get(key);
        if(lastPlane!=null && lastPlane.id.equals(ref.id()) && lastPlane.file.equals(ref.file())){
            var meta=lastPlane.metadata;
            int only=channelIndex(meta,channel);
            var prior=lastPlane.series;
            if(only<0 && prior.channel().isEmpty())return prior;
            int frame=encode(display(meta,lastPlane.tile,only,new HashMap<>()));
            var result=new Series(prior.width,prior.height,1,1,prior.pixelWidth,prior.pixelHeight,
                    prior.t,prior.z,prior.clock,List.of(frame),only<0?"":channel);
            cache.put(key,result);
            return result;
        }
        var entry=source.entry(ref);
        var path=source.data(ref);
        if(path==null&&entry==null)throw new IOException("Image no longer available.");
        try(var server=path!=null ? ImageServers.buildServer(path.toUri()):entry.getServerBuilder().build()){
            int w=server.getWidth(),h=server.getHeight(),nt=server.nTimepoints(),nz=server.nZSlices();
            int wanted=Math.min(limit,nt>1?nt:firstZ?1:nz),count=samples(wanted);
            long before=bytes;
            double ds=Math.max(1,Math.max(w,h)/(double)size);
            List<Integer> frames=new ArrayList<>(),times=new ArrayList<>(),planes=new ArrayList<>();
            var clock=new ArrayList<String>();
            var cal=server.getPixelCalibration();
            double pixel=cal.getPixelWidthMicrons();
            int only=channelIndex(server.getMetadata(),channel);
            BufferedImage still=null;
            var ranges=new HashMap<Integer,double[]>();
            for(int i=0;i<count;i++){
                check.run();
                if(count>1)status.accept("Reading frame "+(i+1)+" of "+count);
                int t=nt>1?sample(i,nt,count):0;
                int z=firstZ?0:nt>1?nz/2:sample(i,nz,count);
                var tile=server.readRegion(RegionRequest.createInstance(server.getPath(),ds,0,0,w,h,z,t));
                if(nt==1 && nz==1 && (long)tile.getWidth()*tile.getHeight()*server.nChannels()<=16_000_000L)
                    still=tile;
                frames.add(encode(display(server.getMetadata(),tile,only,ranges)));times.add(t);planes.add(z);
                double seconds=cal.getTimepoint(t);
                if(Double.isFinite(seconds)&&cal.getTimeUnit()!=null)seconds*=cal.getTimeUnit().toNanos(1)/1e9;
                clock.add(nt>1&&Double.isFinite(seconds)?String.format(Locale.ROOT,"%.2f s",seconds):"");
            }
            extrapolate(before,wanted,count);
            double y=cal.getPixelHeightMicrons();
            var series=new Series(w,h,nz,nt,Double.isFinite(pixel)&&pixel>0?pixel:0,Double.isFinite(y)&&y>0?y:0,times,planes,clock,frames,only<0?"":channel);
            if(still!=null)lastPlane=new Plane(ref.id(),ref.file(),server.getMetadata(),still,series);
            cache.put(key,series);
            return series;
        }
    }

    private static int channelIndex(ImageServerMetadata metadata,String channel){
        if(channel!=null)for(int i=0;i<metadata.getSizeC();i++)
            if(channel.equals(metadata.getChannel(i).getName()))return i;
        return -1;
    }

    private int encode(BufferedImage rgb)throws IOException{
        var out=new ByteArrayOutputStream();
        ImageIO.write(rgb,"jpg",out);
        return put(out.toByteArray(),"jpeg");
    }

    static BufferedImage display(ImageServerMetadata server,BufferedImage tile,int only,Map<Integer,double[]> ranges){
        int w=tile.getWidth(),h=tile.getHeight();
        var rgb=new BufferedImage(w,h,BufferedImage.TYPE_INT_RGB);
        if(server.isRGB() && only<0){
            var g=rgb.createGraphics();
            try{g.drawImage(tile,0,0,null);}finally{g.dispose();}
            return rgb;
        }
        int[] pixels=new int[w*h];
        var raster=tile.getRaster();
        for(int c=0;c<Math.min(server.getSizeC(),raster.getNumBands());c++){
            if(only>=0 && c!=only)continue;
            var raw=raster.getSamples(0,0,w,h,c,(float[])null);
            var range=ranges.get(c);
            if(range==null){
                int stride=Math.max(1,raw.length/65000),n=0;
                float[] sample=new float[1+raw.length/stride];
                for(int j=0;j<raw.length;j+=stride)if(Float.isFinite(raw[j]))sample[n++]=raw[j];
                if(n==0)continue;
                Arrays.sort(sample,0,n);
                double lo=sample[n/100],hi=sample[(int)(.998*n)];
                if(!(hi>lo)){lo=sample[0];hi=sample[n-1];}
                if(!(hi>lo))continue;
                range=new double[]{lo,255/(hi-lo)};
                ranges.put(c,range);
            }
            Integer color=server.getChannel(c).getColor();
            int tint=only>=0||server.getSizeC()==1||color==null||(color&0xffffff)==0?0xffffff:color;
            for(int i=0;i<raw.length;i++){
                int level=(int)Math.clamp((raw[i]-range[0])*range[1],0,255);
                int prior=pixels[i],mixed=0;
                for(int bit=0;bit<=16;bit+=8)mixed|=Math.min(255,((prior>>bit)&255)+level*((tint>>bit)&255)/255)<<bit;
                pixels[i]=mixed;
            }
        }
        rgb.setRGB(0,0,w,h,pixels,0,w);return rgb;
    }
}
