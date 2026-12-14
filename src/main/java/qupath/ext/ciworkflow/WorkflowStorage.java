package qupath.ext.ciworkflow;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Finalize only the stores created in the current step. Original input paths are never passed in. */
final class WorkflowStorage {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(WorkflowStorage.class);

    static void compact(Path folder, boolean hcs, BooleanSupplier cancelled, Consumer<String> progress) {
        try {
            var root = folder.toRealPath();
            var stores = new ArrayList<Path>();
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                    if (dir.equals(root)) return FileVisitResult.CONTINUE;
                    if (dir.getFileName().toString().startsWith(".")) return FileVisitResult.SKIP_SUBTREE;
                    if (!dir.getFileName().toString().endsWith(".ome.zarr")) return FileVisitResult.CONTINUE;
                    if (dir.toRealPath().startsWith(root) && Files.isRegularFile(dir.resolve(".zgroup")))
                        stores.add(dir);
                    return FileVisitResult.SKIP_SUBTREE;
                }
            });
            if (!stores.isEmpty()) compact(root,stores,hcs,cancelled,progress);
        } catch (CancellationException ex) {
            throw ex;
        } catch (IOException ex) {
            LOG.warn("Compact OME-Zarr unavailable. Using the native writer layout.",ex);
        }
    }

    private static void compact(Path root, List<Path> stores, boolean hcs, BooleanSupplier cancelled, Consumer<String> progress)
            throws IOException {
        var python = System.getenv("QUPATH_FULL_PYTHON");
        if (python == null || python.isBlank()) python = "python";
        var log = root.resolve("ngff-storage.log");
        var work = Files.createTempDirectory(root,".ngff-");
        var script = work.resolve("compact_ngff.py");
        try (var stream = WorkflowStorage.class.getResourceAsStream("compact_ngff.py")) {
            if (stream == null) throw new IOException("Missing compact_ngff.py");
            Files.copy(stream,script);
        }
        Process process = null;
        try {
            process = new ProcessBuilder(python,"-X","utf8","-u",script.toString(),"--worker")
                    .redirectError(ProcessBuilder.Redirect.appendTo(log.toFile())).start();
            var in = process.inputReader(StandardCharsets.UTF_8);
            try (var out = process.outputWriter(StandardCharsets.UTF_8)) {
                for (int i=0; i<stores.size(); i++) {
                    if (cancelled.getAsBoolean()) throw new CancellationException();
                    var source = stores.get(i);
                    var staged = work.resolve("output-"+i+".ome.zarr");
                    progress.accept("Compact OME-Zarr · "+(i+1)+" / "+stores.size());
                    out.write(new com.google.gson.Gson().toJson(List.of(source.toString(),staged.toString(),hcs)));
                    out.newLine();
                    out.flush();
                    var response = new FutureTask<>(in::readLine);
                    Thread.ofVirtual().start(response);
                    String status;
                    for (;;) {
                        try { status=response.get(200,TimeUnit.MILLISECONDS); break; }
                        catch(TimeoutException timeout) {
                            if (cancelled.getAsBoolean()) throw new CancellationException();
                        }
                    }
                    if (status==null) throw new IOException("Check Python dependencies in "+log);
                    if (!status.equals("READY") || !Files.isRegularFile(staged.resolve(".zattrs"))) {
                        Files.writeString(log,source+" · native layout · "+status+"\n",StandardOpenOption.APPEND);
                        continue;
                    }
                    publish(root,source,staged,work.resolve("previous-"+i));
                    Files.writeString(log,source.getFileName()+" · compact\n",StandardOpenOption.APPEND);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException();
        } catch (ExecutionException problem) {
            throw new IOException(problem.getCause());
        } finally {
            if (process!=null && process.isAlive()) {
                try { if(!process.waitFor(2,TimeUnit.SECONDS)) process.destroyForcibly().waitFor(); }
                catch (InterruptedException stop) { process.destroyForcibly(); Thread.currentThread().interrupt(); }
            }
            Files.deleteIfExists(script);
            boolean empty;
            try (var files=Files.list(work)) { empty=files.findAny().isEmpty(); }
            if (empty) Files.deleteIfExists(work);
        }
    }

    private static void publish(Path root, Path source, Path staged, Path previous) throws IOException {
        if (!source.toRealPath().startsWith(root) || !staged.toRealPath().startsWith(root)
                || !previous.getParent().toRealPath().startsWith(root) || Files.exists(previous))
            throw new IOException("Unexpected OME-Zarr staging path");
        Files.move(source,previous,StandardCopyOption.ATOMIC_MOVE);
        try {
            Files.move(staged,source,StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException problem) {
            try { Files.move(previous,source,StandardCopyOption.ATOMIC_MOVE); }
            catch (IOException rollback) {
                rollback.addSuppressed(problem);
                throw new IllegalStateException("Restore original store from "+previous,rollback);
            }
            throw problem;
        }
        if (!previous.toRealPath().startsWith(root)) throw new IOException("Unexpected backup path");
        try (var files = Files.walk(previous)) {
            for (var file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
        }
    }

    private WorkflowStorage() {}
}
