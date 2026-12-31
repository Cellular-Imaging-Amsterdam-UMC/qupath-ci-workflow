package qupath.ext.ciworkflow;

import qupath.lib.images.ImageData;
import qupath.lib.images.servers.WrappedBufferedImageServer;
import qupath.lib.projects.ProjectImageEntry;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicInteger;

/** Run with java -ea after compiling against the workflow JAR and QuPath app libraries. */
public final class InputAutosaveTest {
    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        var image = new BufferedImage(30, 20, BufferedImage.TYPE_BYTE_GRAY);
        try (var server = new WrappedBufferedImageServer("Synthetic", image)) {
            var data = new ImageData<>(server, ImageData.ImageType.FLUORESCENCE);
            var attempts = new AtomicInteger();
            var entry = (ProjectImageEntry<BufferedImage>)Proxy.newProxyInstance(
                    ProjectImageEntry.class.getClassLoader(), new Class<?>[]{ProjectImageEntry.class},
                    (proxy, method, params) -> switch (method.getName()) {
                        case "getImageName" -> "Edited slide";
                        case "saveImageData" -> {
                            assert params[0] == data;
                            data.setChanged(false);
                            if (attempts.incrementAndGet()==1) throw new IOException("Storage unavailable");
                            yield null;
                        }
                        default -> throw new AssertionError(method.getName());
                    });
            data.setChanged(true);
            try {
                WorkflowImageObjects.saveInput(entry, data);
                throw new AssertionError("Save failure was ignored");
            } catch (IOException expected) {
                assert expected.getMessage().contains("Edited slide") && expected.getMessage().contains("Storage unavailable");
                assert data.isChanged() && attempts.get()==1;
            }
            WorkflowImageObjects.saveInput(entry, data);
            assert !data.isChanged() && attempts.get()==2;
        }
        System.out.println("INPUT_AUTOSAVE_FAILURE_AND_RETRY_OK");
    }
}
