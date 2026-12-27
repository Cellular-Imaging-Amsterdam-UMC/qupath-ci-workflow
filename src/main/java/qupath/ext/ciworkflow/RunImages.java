package qupath.ext.ciworkflow;

import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageServers;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.function.BooleanSupplier;

/** Reopen only verified local OME-Zarr pixels. Never transplant an old hierarchy. */
record RunImages(String key,String inputs,List<Item> items) {
    record Item(String relative,String name,ImageData.ImageType type,String stains,
                Map<String,String> metadata,String stamp){}

    private static String fingerprint(Path dir,Path copy,BooleanSupplier stop)throws Exception{
        if(!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS)||!dir.toString().endsWith(".zarr"))
            throw new IOException("Missing Zarr output");
        var digest=java.security.MessageDigest.getInstance("SHA-256");
        try(var stream=Files.walk(dir)){
            for(var p:stream.sorted().toList()){
                WorkflowImageSettings.check(stop);
                if(Files.isSymbolicLink(p))throw new IOException("Linked Zarr data");
                var rel=dir.relativize(p);
                if(Files.isDirectory(p)){
                    if(copy!=null)Files.createDirectories(copy.resolve(rel));
                }else{
                    if(!Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS))throw new IOException("Unexpected Zarr component");
                    RunMemory.add(digest,rel,Files.size(p),Files.getLastModifiedTime(p));
                    if(copy!=null)Files.copy(p,copy.resolve(rel),StandardCopyOption.COPY_ATTRIBUTES);
                }
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    static RunImages capture(String key,String inputs,Path folder,List<ProjectImageEntry<BufferedImage>> outputs,
                             BooleanSupplier stop)throws Exception{
        var items=new ArrayList<Item>();
        for(var e:outputs){
            if(e.getURIs().size()!=1)return null;
            var path=Path.of(e.getURIs().iterator().next()).toRealPath();
            if(!path.startsWith(folder.toRealPath()))return null;
            var data=e.readImageData();
            try(var server=data.getServer()){
                var stains=data.getColorDeconvolutionStains();
                var text=stains==null?null:qupath.lib.io.GsonTools.getInstance().toJson(stains);
                items.add(new Item(folder.toRealPath().relativize(path).toString(),e.getImageName(),data.getImageType(),
                        text,Map.copyOf(e.getMetadata()),fingerprint(path,null,stop)));
            }
        }
        return new RunImages(key,inputs,items);
    }

    List<ProjectImageEntry<BufferedImage>> restore(QuPathGUI gui,Project<BufferedImage> project,Path original,
            Path folder,BooleanSupplier stop)throws Exception{
        if(items.isEmpty()||!original.toRealPath().equals(original.toAbsolutePath().normalize()))return null;
        for(var item:items){
            var dir=original.resolve(item.relative()).normalize();
            if(!dir.startsWith(original)||!dir.toRealPath().equals(dir)||!fingerprint(dir,null,stop).equals(item.stamp()))return null;
        }
        // Independent copies let a user delete either run without breaking the other.
        Files.createDirectory(folder);
        var builders=new ArrayList<qupath.lib.images.servers.ImageServerBuilder.ServerBuilder<BufferedImage>>();
        for(var item:items){
            var path=folder.resolve(item.relative());
            if(!fingerprint(original.resolve(item.relative()),path,stop).equals(item.stamp()))
                throw new IOException("Cached pixels changed during copying.");
            try(var server=ImageServers.buildServer(path.toUri())){builders.add(server.getBuilder());}
        }
        java.util.concurrent.Callable<List<ProjectImageEntry<BufferedImage>>> add=()->{
            if(gui!=null && gui.getProject()!=project)throw new IOException("Active project changed.");
            var added=new ArrayList<ProjectImageEntry<BufferedImage>>();
            try{
                for(int i=0;i<items.size();i++){
                    WorkflowImageSettings.check(stop);
                    var item=items.get(i);
                    var entry=project.addImage(builders.get(i));
                    added.add(entry);
                    entry.setImageName(item.name());
                    entry.getMetadata().putAll(item.metadata());
                    var data=entry.readImageData();
                    try(var server=data.getServer()){
                        data.setImageType(item.type());
                        if(item.stains()!=null)data.setColorDeconvolutionStains(qupath.lib.io.GsonTools.getInstance()
                                .fromJson(item.stains(),qupath.lib.color.ColorDeconvolutionStains.class));
                        WorkflowTiming.restore(folder.resolve(item.relative()),data);
                        entry.saveImageData(data);
                    }
                }
                project.syncChanges();
                if(gui!=null)gui.refreshProject();
                return List.copyOf(added);
            }catch(Exception e){
                project.removeAllImages(added,false);project.syncChanges();throw e;
            }
        };
        return gui==null?add.call():WorkflowImageObjects.applyOnFx(add);
    }
}
