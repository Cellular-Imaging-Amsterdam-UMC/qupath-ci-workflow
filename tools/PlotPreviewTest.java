package qupath.ext.ciworkflow;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.imageio.ImageIO;

/** Run with -ea and the QuPath app and workflow JARs. */
public class PlotPreviewTest {
    public static void main(String[] args) throws Exception {
        var archive=Files.createTempFile("plot-preview-", ".zip");
        try {
            var source=new BufferedImage(2175,1885,BufferedImage.TYPE_INT_ARGB);
            var g=source.createGraphics();
            try {
                g.setColor(Color.BLACK);
                // A one-pixel stroke between the rows selected by the former 4x subsampling.
                g.drawLine(0,101,2174,101);
            } finally { g.dispose(); }
            try(var out=new ZipOutputStream(Files.newOutputStream(archive))){
                out.putNextEntry(new ZipEntry("plot.png"));
                ImageIO.write(source,"png",out);
            }
            var step=Workflow.Step.create("plot",Workflow.Kind.ANALYSIS,0,0);
            for(int[] fit : new int[][]{{720,720,720,624},{1500,834,962,834},{3000,3000,2175,1885}}){
                var size=new StepPreview.PlotSize(fit[0],fit[1]);
                assert size.width()<=2560 && size.height()<=2560;
                var bytes=StepPreview.render(null,archive,step,false,"plot.png",size);
                assert bytes[0]==(byte)0x89 && bytes[1]=='P';
                var img=ImageIO.read(new ByteArrayInputStream(bytes));
                assert img.getWidth()==fit[2] && img.getHeight()==fit[3] : img.getWidth()+"x"+img.getHeight();
                assert img.getRGB(100,0)==Color.WHITE.getRGB();
                int darkest=255;
                for(int y=0;y<img.getHeight();y++)darkest=Math.min(darkest,img.getRGB(100,y)&255);
                assert darkest<235 : "Lost the stroke at "+img.getWidth();
            }
            System.out.println("PLOT_PREVIEW_OK");
        } finally { Files.deleteIfExists(archive); }
    }
}
