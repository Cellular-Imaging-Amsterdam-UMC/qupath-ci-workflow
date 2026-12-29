package qupath.ext.ciworkflow;

import com.google.gson.JsonParser;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.nio.file.*;
import java.util.zip.*;
import static qupath.ext.ciworkflow.AnimationRecord.*;

/** Standalone regression test, using display geometry rather than rendered pixels. */
public class AnimationLayersTest {
    private static void require(boolean passed,String what){
        if(!passed)throw new AssertionError(what);
    }
    private static void write(ZipOutputStream zip,int id,byte[] bytes)throws IOException{
        zip.putNextEntry(new ZipEntry(AnimationLayers.key(id)));
        zip.write(bytes);
        zip.closeEntry();
    }
    private static Layer layer(List<Mark> marks){
        return new Layer(marks.size(),marks,Map.of("Cél · α",marks.size()),
                Map.of("Mean µm",7.375),Map.of("Mean µm",marks.size()));
    }
    private static List<Mark> generate(){
        var rng=new Random(244192);
        var marks=new ArrayList<Mark>();
        for(int i=0;i<2048;i++){
            int grid=(i%3)==0?1:10;
            int x=15000+rng.nextInt(30000),y=-200+rng.nextInt(30000);
            var path=new StringBuilder("M").append(x*grid).append(' ').append(y*grid);
            for(int j=0;j<20;j++){
                x+=rng.nextInt(17)-8;
                y+=rng.nextInt(17)-8;
                path.append('L').append(x*grid).append(' ').append(y*grid);
            }
            path.append("ZM-50 180L0 0L260 30Z");
            marks.add(new Mark(i/51,i%7,x*grid/10.,y*grid/10.,path.toString(),"#63ffd0"));
        }
        marks.add(new Mark(155,-1,500000000.2,0,"M-89 42L88 8L0 -500Z","#b04f19"));
        return marks;
    }
    /** Decode the wire format independently of the HTML reader and require exact marks. */
    private static void replay(Path dir, List<Layer> layers)throws Exception{
        var scenes=new ArrayList<Map<String,Object>>();
        scenes.add(Map.of("step","input"));
        for(var layer:layers)scenes.add(Map.of("step","measure","layer",layer));
        String name="Série Δ · 03";
        var packet=AnimationExport.fieldPacket(name,scenes,List.of("image"));
        var file=dir.resolve("packet.zip");
        int[] lengths=new int[layers.size()];
        try(var raw=new GZIPInputStream(new ByteArrayInputStream(packet));
                var in=new DataInputStream(raw);
                var zip=new ZipOutputStream(Files.newOutputStream(file))){
            require(in.readInt()==0x43494632,"CIF2 signature");
            String json=new String(in.readNBytes(in.readInt()),StandardCharsets.UTF_8);
            var manifest=JsonParser.parseString(json).getAsJsonObject();
            require(manifest.get("input").getAsString().equals(name),"UTF-8 input label");
            var list=manifest.getAsJsonArray("scenes");
            require(!list.get(0).getAsJsonObject().has("block"),"Image-only scene should stay unchanged");
            for(int i=0;i<layers.size();i++){
                var scene=list.get(i+1).getAsJsonObject();
                require(!scene.has("layer") && scenes.get(i+1).get("layer")==layers.get(i),"Source mutation or duplicate JSON layer");
                var block=scene.getAsJsonArray("block");
                int key=block.get(0).getAsInt();
                require(key==i+1,"Packet-local block IDs");
                lengths[i]=block.get(1).getAsInt();
                write(zip,key,in.readNBytes(lengths[i]));
            }
            require(in.read()==-1,"Unexpected trailing bytes");
        }
        try(var zip=new ZipFile(file.toFile())){
            for(int i=0;i<layers.size();i++)
                require(layers.get(i).equals(AnimationLayers.read(zip,AnimationLayers.key(i+1))),"Replay changed layer "+i);
        }
        require(lengths[2]<lengths[1]/2,"Missed reused contours in a reordered layer");
        Files.delete(file);
    }

    public static void main(String[] args)throws Exception{
        var dir=Files.createTempDirectory("ci-layer-test");
        var file=dir.resolve("layers.zip");
        var marks=generate();
        var later=new ArrayList<Mark>();
        for(int i=marks.size()-1;i>=0;i--){
            var m=marks.get(i);
            later.add(new Mark(m.t()+1,3,m.x(),m.y(),i%29==0?"M10 10L20 30Z":m.path(),"#00ffde"));
        }
        var dense=new ArrayList<Mark>();
        for(int i=0;i<40000;i++)dense.add(new Mark(i%7,i%31,i*.5,i*1.5,"","#02fabc"));
        var layers=List.of(layer(marks),layer(later),layer(later),layer(List.of()),layer(dense));
        try(var writer=new AnimationLayers.Writer(dir);
            var zip=new ZipOutputStream(Files.newOutputStream(file))){
            int compact=0;
            for(int i=0;i<layers.size();i++){
                byte[] data=writer.encode(i<2?"field-A":"field-B",i+1,layers.get(i));
                if(i==1)compact=data.length;
                if(i==2)require(data.length>compact*2,"Expected reuse of identical paths");
                write(zip,i+1,data);
            }
            write(zip,6,new byte[]{0,0,0,1});
        }
        try(var files=Files.list(dir)){
            require(files.count()==1,"A temporary file remained");
        }
        try(var zip=new ZipFile(file.toFile())){
            for(int i=layers.size()-1;i>=0;i--)
                require(AnimationLayers.read(zip,AnimationLayers.key(i+1)).equals(layers.get(i)),"Incorrect layer "+i);
            try{
                AnimationLayers.read(zip,AnimationLayers.key(6));
                throw new AssertionError("Corruption accepted");
            }catch(IOException expected){}
        }
        Files.delete(file);
        // Empty first layer, changed order, colours and time point, then a point-only layer.
        replay(dir,List.of(layers.get(3),layers.get(0),layers.get(1),layers.get(4)));
        Files.delete(dir);
        System.out.println("ANIMATION_LAYERS_OK");
    }
}
