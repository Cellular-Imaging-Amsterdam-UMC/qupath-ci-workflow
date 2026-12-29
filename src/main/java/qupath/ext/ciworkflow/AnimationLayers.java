package qupath.ext.ciworkflow;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import static qupath.ext.ciworkflow.AnimationRecord.*;

/**
 * Binary presentation layers. Each layer is independently addressable, with at
 * most one direct reference to the first contour layer of the same field.
 * Uses exactly the existing display grid (tenths of a source pixel).
 */
final class AnimationLayers {
    private static final int MAGIC=0x43494c32; // CIL2
    private static final int MAX_BYTES=16<<20, MAX_MARKS=40000, MAX_PATHS=1_600_000;

    private AnimationLayers() {}

    static String key(int number) {
        return "layers/"+number+".bin";
    }

    private record Summary(int count,Map<String,Integer> classes,Map<String,Double> means,Map<String,Integer> samples) {}
    private record Base(int number,long offset,int length) {}

    /** A single temporary file for comparing outlines, regardless of plate size.
     * Only the first contour layer per image is indexed. Its absence affects
     * compression only. We always write a full layer if the index is unavailable.
     */
    static final class Writer implements AutoCloseable {
        private final Path folder;
        private final Map<String,Base> bases=new HashMap<>();
        private RandomAccessFile scratch;
        private Path temp;
        private boolean disabled;
        Writer(Path folder){this.folder=folder;}

        byte[] encode(String imageId,int number,Layer layer)throws IOException{
            var base=bases.get(imageId);
            if(disabled || layer.marks().stream().noneMatch(m->!m.path().isEmpty()))
                return pack(layer,0,Map.of());
            if(base!=null){
                try{
                    byte[] data=new byte[base.length()];
                    scratch.seek(base.offset());
                    scratch.readFully(data);
                    var original=unpack(data,null);
                    return pack(layer,base.number(),pathIndex(original));
                }catch(IOException ex){disable(ex);}
            }
            byte[] data=pack(layer,0,Map.of());
            if(!disabled){
                try{
                    if(scratch==null){
                        temp=Files.createTempFile(folder,".ci-outlines-",".tmp");
                        scratch=new RandomAccessFile(temp.toFile(),"rw");
                    }
                    long offset=scratch.length();
                    scratch.seek(offset);
                    scratch.write(data);
                    bases.put(imageId,new Base(number,offset,data.length));
                }catch(IOException ex){disable(ex);}
            }
            return data;
        }

        private void disable(IOException e){
            disabled=true;
            org.slf4j.LoggerFactory.getLogger(AnimationLayers.class)
                    .warn("Cannot reuse outlines. Storing self-contained animation layers.",e);
        }

        @Override public void close()throws IOException{
            bases.clear();
            try{if(scratch!=null)scratch.close();}
            finally{if(temp!=null)Files.deleteIfExists(temp);}
        }
    }

    private static Map<String,Integer> pathIndex(Layer layer){
        var paths=new HashMap<String,Integer>();
        for(int i=0;i<layer.marks().size();i++){
            var path=layer.marks().get(i).path();
            if(!path.isEmpty())paths.putIfAbsent(path,i);
        }
        return paths;
    }

    /** Rebase references within one replay, which may contain a subset of the
     * archived steps or layers from an earlier JSON recording. No references
     * can point outside this packet. Never alter the original marks. */
    static final class Replay {
        private Map<String,Integer> paths=Map.of();
        private int base;
        byte[] encode(int id,Layer layer)throws IOException{
            var payload=pack(layer,base,paths);
            if(base==0){
                paths=pathIndex(layer);
                if(!paths.isEmpty())base=id;
            }
            return payload;
        }
    }

    static Layer read(ZipFile zip,String path)throws IOException{
        if(!path.matches("layers/[1-9][0-9]*[.]bin"))throw invalid();
        return unpack(bytes(zip,path),zip);
    }
    private static byte[] bytes(ZipFile zip,String key)throws IOException{
        var item=zip.getEntry(key);
        if(item==null || item.getSize()<0 || item.getSize()>MAX_BYTES)throw invalid();
        try(var in=zip.getInputStream(item)){
            var payload=in.readNBytes((int)item.getSize()+1);
            var crc=new CRC32();
            crc.update(payload);
            if(payload.length!=item.getSize()||crc.getValue()!=item.getCrc())throw invalid();
            return payload;
        }
    }

    private static IOException invalid(){return new IOException("Invalid animation layer");}

    private static byte[] pack(Layer layer,int base,Map<String,Integer> known)throws IOException{
        var data=new ByteArrayOutputStream();
        var out=new DataOutputStream(data);
        out.writeInt(MAGIC);
        var summary=new Summary(layer.count(),layer.classes(),layer.means(),layer.samples());
        var json=GSON.toJson(summary).getBytes(StandardCharsets.UTF_8);
        out.writeInt(json.length);
        out.write(json);
        var marks=layer.marks();
        int n=marks.size();
        if(n>MAX_MARKS)throw invalid();
        out.writeInt(n);
        // Keep similar values together for the ZIP compressor.
        for(int column=0;column<4;column++){
            long previous=0;
            for(var m:marks){
                long value=switch(column){
                    case 0->m.t();case 1->m.z();
                    case 2->Math.round(m.x()*10);default->Math.round(m.y()*10);
                };
                signed(out,value-previous);
                previous=value;
            }
        }
        var palette=new LinkedHashMap<String,Integer>();
        for(var m:marks)palette.computeIfAbsent(m.color(),k->palette.size());
        out.writeInt(palette.size());
        for(var color:palette.keySet())out.writeUTF(color);
        for(var mark:marks)unsigned(out,palette.get(mark.color()));
        var ids=new int[n];
        boolean references=false;
        for(int i=0;i<n;i++){
            int index=known.getOrDefault(marks.get(i).path(),-1);
            ids[i]=index;
            if(index>=0)references=true;
        }
        out.writeInt(references?base:0);
        for(int i=0;i<n;i++){
            var path=marks.get(i).path();
            if(path.isEmpty())out.writeByte(0);
            else if(ids[i]>=0){
                out.writeByte(1);
                signed(out,ids[i]-i);
            }else writePath(out,path,marks.get(i));
        }
        if(data.size()>MAX_BYTES)throw invalid();
        return data.toByteArray();
    }

    private static Layer unpack(byte[] data,ZipFile zip)throws IOException{
        var in=new DataInputStream(new ByteArrayInputStream(data));
        if(in.readInt()!=MAGIC)throw invalid();
        int len=in.readInt();
        if(len<=0||len>in.available())throw invalid();
        Summary summary;
        try{
            summary=GSON.fromJson(new String(in.readNBytes(len),StandardCharsets.UTF_8),Summary.class);
        }catch(com.google.gson.JsonParseException e){throw invalid();}
        int n=in.readInt();
        if(n<0||n>MAX_MARKS||summary==null||summary.count()<n||summary.classes()==null||
                summary.means()==null||summary.samples()==null)throw invalid();
        long[][] coords=new long[4][n];
        for(int column=0;column<4;column++){
            long prior=0;
            for(int i=0;i<n;i++){
                prior+=signed(in);
                if(column<=1?(prior<Integer.MIN_VALUE||prior>Integer.MAX_VALUE):Math.abs(prior)>100_000_000_000L)
                    throw invalid();
                coords[column][i]=prior;
            }
        }
        int colors=in.readInt();
        if(colors<0||colors>n)throw invalid();
        String[] palette=new String[colors];
        for(int i=0;i<colors;i++){
            String color=in.readUTF();
            if(!color.matches("#[0-9a-fA-F]{6}"))throw invalid();
            palette[i]=color;
        }
        String[] paint=new String[n];
        for(int i=0;i<n;i++){
            long c=unsigned(in);
            if(c>=colors)throw invalid();
            paint[i]=palette[(int)c];
        }
        int base=in.readInt();
        if(base<0 || (base>0 && zip==null))throw invalid(); // no chains or cycles
        var original=base==0?List.<Mark>of():unpack(bytes(zip,key(base)),null).marks();
        var marks=new ArrayList<Mark>(n);
        int budget=MAX_PATHS;
        for(int i=0;i<n;i++){
            var x=coords[2][i];var y=coords[3][i];
            String path;
            int mode=in.readUnsignedByte();
            if(mode==0)path="";
            else if(mode==1){
                long at=i+signed(in);
                if(at<0||at>=original.size())throw invalid();
                path=original.get((int)at).path();
            }else if(mode==2||mode==3)path=readPath(in,x,y,mode==2?10:1,budget);
            else throw invalid();
            budget-=path.length();
            if(budget<0)throw invalid();
            marks.add(new Mark((int)coords[0][i],(int)coords[1][i],x/10.,y/10.,path,paint[i]));
        }
        if(in.available()!=0)throw invalid();
        return new Layer(summary.count(),marks,summary.classes(),summary.means(),summary.samples());
    }

    // Path opcodes use the same M/L/Z grammar as the recorder. Most mask edges
    // are short, whole-pixel moves and fit into one byte for both axes.
    private static void writePath(DataOutputStream out,String path,Mark mark)throws IOException{
        int grid=10;
        for(int i=1;i<=path.length();i++){
            if((i==path.length()||!Character.isDigit(path.charAt(i))) &&
                    Character.isDigit(path.charAt(i-1)) && path.charAt(i-1)!='0'){
                grid=1;break;
            }
        }
        out.writeByte(grid==10?2:3);
        long x=Math.round(mark.x()*10)/grid, y=Math.round(mark.y()*10)/grid;
        int cursor=0;
        while(cursor<path.length()){
            char op=path.charAt(cursor++);
            if(op=='Z'){out.writeByte(1);continue;}
            if(op!='M'&&op!='L')throw invalid();
            int split=path.indexOf(' ',cursor);
            if(split<0)throw invalid();
            int end=split+1;
            while(end<path.length()&&(path.charAt(end)=='-'||Character.isDigit(path.charAt(end))))end++;
            long nx=Long.parseLong(path,cursor,split,10)/grid;
            long ny=Long.parseLong(path,split+1,end,10)/grid;
            cursor=end;
            long dx=nx-x,dy=ny-y;
            if(op=='L'&&dx>=-7&&dx<=7&&dy>=-7&&dy<=7){
                out.writeByte((int)(4+15*(dx+7)+dy+7));
            }else{
                out.writeByte(op=='M'?2:3);
                signed(out,dx);
                signed(out,dy);
            }
            x=nx;y=ny;
        }
        out.writeByte(0);
    }

    private static String readPath(DataInputStream in,long cx,long cy,int grid,int budget)throws IOException{
        long x=cx/grid,y=cy/grid;
        var path=new StringBuilder();
        while(path.length()<=budget){
            int op=in.readUnsignedByte();
            if(op==0)return path.toString();
            if(op==1){path.append('Z');continue;}
            if(op>228)throw invalid();
            if(op<4){
                x+=signed(in);
                y+=signed(in);
            }else{
                x+=(op-4)/15-7;
                y+=(op-4)%15-7;
            }
            path.append(op==2?'M':'L').append(x*grid).append(' ').append(y*grid);
        }
        throw invalid();
    }

    private static void signed(DataOutputStream out,long n)throws IOException{
        unsigned(out,(n<<1)^(n>>63));
    }
    private static void unsigned(DataOutputStream out,long n)throws IOException{
        while(n>=128){
            out.writeByte((int)n|128);
            n>>>=7;
        }
        out.writeByte((int)n);
    }
    private static long unsigned(DataInputStream in)throws IOException{
        long value=0;
        for(int shift=0;shift<42;shift+=7){
            int b=in.readUnsignedByte();
            value|=(long)(b&127)<<shift;
            if(b<128)return value;
        }
        throw invalid();
    }
    private static long signed(DataInputStream in)throws IOException{
        long n=unsigned(in);
        return (n>>>1)^-(n&1);
    }
}
