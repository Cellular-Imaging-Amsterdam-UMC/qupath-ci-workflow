package qupath.ext.ciworkflow;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.function.Consumer;

final class GraphEndpoint implements AutoCloseable {
    private final ServerSocket server;
    private final String base;
    private final String origin;
    private final byte[] html;
    private final Consumer<String> command;
    private record Snapshot(long revision, byte[] bytes) {}
    private volatile Snapshot state = new Snapshot(0, "{}".getBytes(StandardCharsets.UTF_8));
    private volatile int rendered;
    private volatile long lastPoll=System.nanoTime();
    long silentSeconds(){return (System.nanoTime()-lastPoll)/1_000_000_000L;}
    private volatile java.util.Map<String,byte[]> images=java.util.Map.of();
    private volatile java.util.Map<String,byte[]> trialImages=java.util.Map.of();
    void trialImages(java.util.Map<String,byte[]> images){trialImages=images;}
    private volatile java.util.Map<String,SpotFrames> movies=java.util.Map.of();
    private java.util.Set<SpotTimeline> timelines=java.util.Set.of();
    private long spotRevision;
    synchronized void signalSpots(){spotRevision++;notifyAll();}

    // Time updates have their own small long poll. Never resend the graph or
    // run the editor layout for a playback tick.
    private synchronized byte[] spotState(long since) throws InterruptedException {
        if(since==spotRevision && !server.isClosed())wait(1000);
        return AnimationRecord.GSON.toJson(java.util.Map.of("revision",spotRevision,"clocks",
                timelines.stream().map(SpotTimeline::state).toList())).getBytes(StandardCharsets.UTF_8);
    }

    void previews(java.util.Map<String,byte[]> images) {previews(images,java.util.Map.of(),java.util.Set.of());}
    synchronized void previews(java.util.Map<String,byte[]> images,java.util.Map<String,SpotFrames> movies,
                               java.util.Set<SpotTimeline> visible) {
        if(!timelines.equals(visible)){
            timelines=java.util.Set.copyOf(visible);
            signalSpots();
        }
        this.images=images;
        this.movies=movies;
    }

    GraphEndpoint(byte[] html, Consumer<String> command) throws IOException {
        this.html = html;
        this.command = command;
        var token = new byte[24];
        new SecureRandom().nextBytes(token);
        base = "/" + HexFormat.of().formatHex(token) + "/";
        server = new ServerSocket();
        server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 12);
        origin = "http://127.0.0.1:" + server.getLocalPort();
        Thread.ofVirtual().name("ci-workflow-canvas").start(this::serve);
    }

    String page() { return origin + base; }
    synchronized void update(String data) {
        var bytes = data.getBytes(StandardCharsets.UTF_8);
        if (!java.util.Arrays.equals(bytes,state.bytes())) state = new Snapshot(state.revision()+1,bytes);
    }
    int rendered() { return rendered; }
    private int generation;
    synchronized void resetRendered(int generation) {
        this.generation=generation;
        rendered=0;
        lastPoll=System.nanoTime();
    }
    private synchronized void acknowledge(String payload){
        var fields=payload.split(":",2);
        if(fields.length==2 && Integer.parseInt(fields[0])==generation)
            rendered=Math.clamp(Integer.parseInt(fields[1]),0,40);
    }

    private void serve() {
        while (!server.isClosed()) {
            try {
                var socket = server.accept();
                Thread.ofVirtual().start(() -> handle(socket));
            } catch (IOException ignored) {
                if (server.isClosed()) return;
            }
        }
    }

    private void handle(Socket socket) {
        try (socket) {
            socket.setSoTimeout(3000);
            var in = new BufferedInputStream(socket.getInputStream());
            var out = socket.getOutputStream();
            var first = line(in).split(" ");
            if (first.length != 3) return;
            int length = 0;
            String source = "", host = "";
            for (int i = 0; i < 40; i++) {
                String header = line(in);
                if (header.isEmpty()) break;
                int colon = header.indexOf(':');
                if (colon < 1) return;
                var key = header.substring(0, colon);
                var val = header.substring(colon + 1).strip();
                if (key.equalsIgnoreCase("Content-Length")) length = Integer.parseInt(val);
                if (key.equalsIgnoreCase("Origin")) source = val;
                if (key.equalsIgnoreCase("Host")) host = val;
            }
            if (!host.equals("127.0.0.1:" + server.getLocalPort())) return;
            if (first[0].equals("GET") && first[1].equals(base)) {
                response(out, "200 OK", "text/html", html);
            } else if(first[0].equals("GET") && first[1].startsWith(base+"spot-time?since=")){
                try{
                    var revision=Long.parseLong(first[1].substring((base+"spot-time?since=").length()));
                    response(out,"200 OK","application/json",spotState(revision));
                }catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
            } else if (first[0].equals("GET") && first[1].startsWith(base+"preview/")) {
                var key=first[1].substring((base+"preview/").length());
                var image=images.get(key);
                if(image==null)image=trialImages.get(key);
                int slash=key.indexOf('/');
                if(image==null && slash>0){
                    var movie=movies.get(key.substring(0,slash));
                    if(movie!=null)try{
                        image=movie.read(Integer.parseInt(key.substring(slash+1))).bytes();
                    }catch(IOException|RuntimeException ex){
                        response(out,"404 Not Found","text/plain",new byte[0]);
                        return;
                    }
                }
                if(image==null) response(out,"404 Not Found","text/plain",new byte[0]);
                else response(out,"200 OK",image.length>0 && image[0]==(byte)0x89 ? "image/png" : "image/jpeg",image);
            } else if (first[0].equals("GET") && (first[1].equals(base + "state") || first[1].startsWith(base+"state?since="))) {
                lastPoll=System.nanoTime();
                var current = state;
                if (first[1].equals(base+"state?since="+current.revision()))
                    response(out,"204 No Content","application/json",new byte[0]);
                else response(out,"200 OK","application/json",current.bytes(),"X-CI-Revision: "+current.revision()+"\r\n");
            } else if (first[0].equals("GET") && first[1].equals(base + "rendered")) {
                response(out, "200 OK", "text/plain", Integer.toString(rendered).getBytes(StandardCharsets.UTF_8));
            } else if (first[0].equals("POST") && source.equals(origin) && length > 0
                    && length <= (first[1].equals(base + "command") ? 256 * 1024 : 4096)) {
                // A single undoable layout can contain up to 150 links with 20 points each.
                byte[] body = in.readNBytes(length);
                if (body.length != length) return;
                var payload = new String(body, StandardCharsets.UTF_8);
                if (first[1].equals(base + "command")) command.accept(payload);
                else if (first[1].equals(base + "rendered")) acknowledge(payload);
                else return;
                response(out, "200 OK", "application/json", new byte[]{'{', '}'});
            } else {
                response(out, "404 Not Found", "text/plain", new byte[0]);
            }
        } catch (IOException | RuntimeException ignored) {
            // Incomplete and malformed browser requests do not alter the graph.
        }
    }

    private static String line(InputStream in) throws IOException {
        var result = new ByteArrayOutputStream();
        for (int i = 0; i < 8192; i++) {
            int value = in.read();
            if (value < 0) throw new EOFException();
            if (value == '\n') return result.toString(StandardCharsets.US_ASCII).stripTrailing();
            result.write(value);
        }
        throw new IOException("HTTP header too long.");
    }

    private static void response(OutputStream out, String status, String type, byte[] body) throws IOException {
        response(out,status,type,body,"");
    }

    private static void response(OutputStream out, String status, String type, byte[] body, String headers) throws IOException {
        out.write(("HTTP/1.1 " + status + "\r\n" + headers + "Content-Type: " + type + "; charset=utf-8\r\nContent-Length: " +
                body.length + "\r\nConnection: close\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\n" +
                "X-Content-Type-Options: nosniff\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    @Override public void close() throws IOException { previews(java.util.Map.of()); server.close(); }
}
