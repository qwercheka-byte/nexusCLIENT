package dev.nexus.launcher.friends;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.nexus.launcher.core.FileUtil;
import dev.nexus.launcher.core.Json;
import dev.nexus.launcher.core.LauncherDirs;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/** Client for the optional friends service. Identity is separate from Minecraft accounts. */
public final class FriendsClient {
    private static final HttpClient HTTP = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(15)).build();
    private static final long MAX_FILE = 1024L * 1024 * 1024;
    private static final int MAX_JSON = 2 * 1024 * 1024;
    private final Identity identity;

    public record Identity(String server, String id, String name, String token) {
        @Override public String toString() { return "Identity[server=" + server + ", id=" + id + ", name=" + name + ", token=<redacted>]"; }
    }
    public record Friend(String id, String name) { @Override public String toString() { return name + "  ·  " + id; } }
    public record Directory(List<Friend> friends, List<Friend> incoming, List<Friend> outgoing) {}
    public record Message(long id, String sender, String text, long created, String fileId, long size, String sha256) {}
    public static final class ServiceException extends IOException {
        private final String code;
        private final int status;
        ServiceException(String code, int status) { super("Friends service: " + code + " (HTTP " + status + ")"); this.code=code; this.status=status; }
        public String code() { return code; }
        public int status() { return status; }
    }

    private FriendsClient(Identity identity) { this.identity = identity; }
    public Identity identity() { return identity; }

    /** Only after explicit confirmation; it does not delete the remote account or its messages. */
    public void forget() throws IOException {
        FriendsClient saved = load();
        if (saved == null || !identity.equals(saved.identity)) throw new IOException("Friends identity changed; not deleting it");
        Files.delete(file());
    }
    private static Path file() { return LauncherDirs.root().resolve("friends-identity.json"); }

    /** A damaged identity is an error, not permission to silently replace the user's account. */
    public static FriendsClient load() throws IOException {
        if (!Files.exists(file(), LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isRegularFile(file(), LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid identity file");
        try (InputStream in = Files.newInputStream(file(), LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = in.readNBytes(8193);
            if (bytes.length > 8192) throw new IOException("Friends identity file is too large");
            JsonObject o = Json.parseObject(new String(bytes, StandardCharsets.UTF_8));
            Identity id = new Identity(o.get("server").getAsString(), o.get("id").getAsString(),
                    o.get("name").getAsString(), o.get("token").getAsString());
            validate(id);
            return new FriendsClient(id);
        } catch (RuntimeException e) { throw new IOException("Invalid friends identity file", e); }
    }
    public static FriendsClient register(String server, String name) throws IOException {
        if (Files.exists(file(), LinkOption.NOFOLLOW_LINKS)) throw new IOException("A friends identity already exists");
        server = serverUrl(server);
        if (name == null || name.isBlank() || name.trim().length() > 32) throw new IOException("Invalid display name");
        JsonObject request = new JsonObject(); request.addProperty("name", name.trim());
        JsonObject result = callJson(server, null, "POST", "/v1/register", request);
        try {
            Identity id = new Identity(server, result.get("id").getAsString(), result.get("name").getAsString(), result.get("token").getAsString());
            validate(id);
            // Refuse replacement even if a second registration races on the same machine.
            Path temp = Files.createTempFile(LauncherDirs.root(), ".friends-identity-", ".tmp");
            try {
                FileUtil.ownerOnly(temp);
                JsonObject saved = new JsonObject();
                saved.addProperty("server", id.server()); saved.addProperty("id", id.id());
                saved.addProperty("name", id.name()); saved.addProperty("token", id.token());
                Files.writeString(temp, Json.GSON.toJson(saved), StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING);
                Files.move(temp, file());
                FileUtil.ownerOnly(file());
            } finally { Files.deleteIfExists(temp); }
            return new FriendsClient(id);
        } catch (RuntimeException e) { throw new IOException("Invalid registration response", e); }
    }
    public static String serverUrl(String value) throws IOException {
        try {
            URI uri = URI.create(value == null ? "" : value.trim());
            String host = uri.getHost();
            if (host == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                    || (uri.getPath() != null && !uri.getPath().isEmpty() && !uri.getPath().equals("/"))
                    || uri.getPort() == 0 || uri.getPort() > 65535)
                throw new IOException("Enter an HTTPS server address without a path");
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            boolean local = host.equalsIgnoreCase("localhost") || host.equals("127.0.0.1") || host.equals("[::1]") || host.equals("::1");
            if (!scheme.equals("https") && !(scheme.equals("http") && local))
                throw new IOException("HTTPS is required (HTTP is permitted only for local testing)");
            String normalized = uri.toString();
            return normalized.endsWith("/") ? normalized.substring(0, normalized.length()-1) : normalized;
        } catch (IllegalArgumentException e) { throw new IOException("Invalid server address", e); }
    }
    private static void validate(Identity id) throws IOException {
        if (id == null || !serverUrl(id.server()).equals(id.server()) || !validId(id.id()) || id.name() == null
                || id.name().isBlank() || id.name().length() > 32 || id.token() == null || !id.token().matches("[A-Za-z0-9_-]{40,64}"))
            throw new IOException("Invalid friends identity");
    }
    public static boolean validId(String id) { return id != null && id.matches("NX-[A-F0-9]{12}"); }
    private static void checkId(String id) throws IOException { if (!validId(id)) throw new IOException("Invalid friend ID"); }

    public Directory directory() throws IOException {
        JsonObject o = call("GET", "/v1/friends", null);
        try { return new Directory(friends(o.getAsJsonArray("friends")), friends(o.getAsJsonArray("incoming")), friends(o.getAsJsonArray("outgoing"))); }
        catch (RuntimeException e) { throw new IOException("Invalid friends response", e); }
    }
    private static List<Friend> friends(JsonArray a) {
        if (a == null || a.size() > 10000) throw new IllegalArgumentException();
        List<Friend> out = new ArrayList<>();
        for (JsonElement e : a) {
            JsonObject o=e.getAsJsonObject(); String id=o.get("id").getAsString(), name=o.get("name").getAsString();
            if (!validId(id) || name.length() > 32 || name.isBlank()) throw new IllegalArgumentException();
            out.add(new Friend(id,name));
        }
        return List.copyOf(out);
    }
    public void requestFriend(String peer) throws IOException {
        checkId(peer); JsonObject o=new JsonObject(); o.addProperty("id",peer); call("POST", "/v1/requests",o);
    }
    public void acceptFriend(String peer) throws IOException { checkId(peer); call("POST", "/v1/requests/"+peer+"/accept",new JsonObject()); }
    public void declineFriend(String peer) throws IOException { checkId(peer); call("POST", "/v1/requests/"+peer+"/decline",new JsonObject()); }
    public void cancelRequest(String peer) throws IOException { checkId(peer); call("POST", "/v1/requests/"+peer+"/cancel",new JsonObject()); }
    public void removeFriend(String peer) throws IOException { checkId(peer); call("POST", "/v1/friends/"+peer+"/remove",new JsonObject()); }
    public List<Message> messages(String peer) throws IOException {
        checkId(peer); JsonObject o=call("GET", "/v1/messages/"+peer,null);
        try {
            JsonArray array=o.getAsJsonArray("messages");
            if (array == null || array.size()>100) throw new IllegalArgumentException();
            List<Message> out=new ArrayList<>();
            for (JsonElement el:array) {
                JsonObject m=el.getAsJsonObject();
                String sender=m.get("sender").getAsString(), text=m.get("text").getAsString();
                String fileId=m.has("file_id") && !m.get("file_id").isJsonNull() ? m.get("file_id").getAsString() : null;
                long size=m.has("size") && !m.get("size").isJsonNull() ? m.get("size").getAsLong() : 0;
                String hash=m.has("sha256") && !m.get("sha256").isJsonNull() ? m.get("sha256").getAsString() : null;
                if ((!sender.equals(identity.id()) && !sender.equals(peer)) || text.length()>4000 || size<0 || size>MAX_FILE
                        || (fileId != null && (!fileId.matches("[a-f0-9]{32}") || hash == null || !hash.matches("[a-f0-9]{64}")))) throw new IllegalArgumentException();
                out.add(new Message(m.get("id").getAsLong(),sender,text,m.get("created").getAsLong(),fileId,size,hash));
            }
            return List.copyOf(out);
        } catch (RuntimeException e) { throw new IOException("Invalid message response", e); }
    }
    public void send(String peer, String text) throws IOException {
        checkId(peer); if (text == null || text.isBlank() || text.length()>4000) throw new IOException("Invalid message");
        JsonObject o=new JsonObject(); o.addProperty("text", text); call("POST","/v1/messages/"+peer,o);
    }
    public void upload(String peer, Path file) throws IOException {
        checkId(peer);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file)<4 || Files.size(file)>MAX_FILE)
            throw new IOException("ZIP must be a regular file no larger than 1 GiB");
        try (InputStream in=Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] magic=in.readNBytes(4);
            if (magic.length != 4 || magic[0]!='P' || magic[1]!='K' || !((magic[2]==3 && magic[3]==4) || (magic[2]==5 && magic[3]==6)))
                throw new IOException("Choose a ZIP file");
        }
        HttpRequest req=request(identity.server(),identity.token(),"/v1/files/"+peer,Duration.ofMinutes(30))
                .header("Content-Type","application/zip").POST(HttpRequest.BodyPublishers.ofFile(file)).build();
        HttpResponse<InputStream> response=send(req);
        try (InputStream in=response.body()) { responseJson(response.statusCode(), in); }
    }
    public void download(Message message, Path target) throws IOException {
        if (message.fileId()==null || !message.fileId().matches("[a-f0-9]{32}") || message.sha256()==null
                || !message.sha256().matches("[a-f0-9]{64}") || message.size()<0 || message.size()>MAX_FILE)
            throw new IOException("Invalid attachment");
        Path dest=target.toAbsolutePath().normalize();
        Path parent=dest.getParent();
        if (parent==null || !Files.isDirectory(parent) || Files.exists(dest,LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Choose a new file name in an existing folder");
        Path temp=Files.createTempFile(parent,".nexus-friend-download-",".tmp");
        try {
            HttpRequest req=request(identity.server(),identity.token(),"/v1/download/"+message.fileId(),Duration.ofMinutes(30)).GET().build();
            HttpResponse<InputStream> response=send(req);
            try (InputStream in=response.body()) {
                if (response.statusCode()!=200) { responseJson(response.statusCode(),in); throw new IOException("Unexpected response"); }
                long declared=response.headers().firstValueAsLong("Content-Length").orElse(-1);
                if (declared!=message.size()) throw new IOException("Attachment size mismatch");
                MessageDigest digest=sha256(); long total=0;
                try (OutputStream out=Files.newOutputStream(temp,StandardOpenOption.TRUNCATE_EXISTING)) {
                    byte[] buf=new byte[65536]; int n;
                    while ((n=in.read(buf))!=-1) {
                        total+=n; if (total>message.size() || total>MAX_FILE) throw new IOException("Attachment too large");
                        digest.update(buf,0,n); out.write(buf,0,n);
                    }
                }
                if (total!=message.size() || !HexFormat.of().formatHex(digest.digest()).equals(message.sha256()))
                    throw new IOException("Incomplete or corrupted attachment");
            }
            Files.move(temp,dest);
        } finally { Files.deleteIfExists(temp); }
    }
    private JsonObject call(String method,String path,JsonObject value) throws IOException {
        return callJson(identity.server(),identity.token(),method,path,value);
    }
    private static JsonObject callJson(String server,String token,String method,String path,JsonObject value) throws IOException {
        HttpRequest.Builder builder=request(server,token,path,Duration.ofSeconds(45));
        if (method.equals("GET")) builder.GET();
        else builder.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(value.toString(),StandardCharsets.UTF_8));
        HttpResponse<InputStream> response=send(builder.build());
        try (InputStream in=response.body()) { return responseJson(response.statusCode(),in); }
    }
    private static HttpRequest.Builder request(String server,String token,String path,Duration timeout) {
        HttpRequest.Builder b=HttpRequest.newBuilder(URI.create(server+path)).timeout(timeout).header("Accept","application/json");
        if (token!=null) b.header("Authorization","Bearer "+token);
        return b;
    }
    private static HttpResponse<InputStream> send(HttpRequest request) throws IOException {
        try { return HTTP.send(request,HttpResponse.BodyHandlers.ofInputStream()); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new InterruptedIOException("Request interrupted"); }
    }
    private static JsonObject responseJson(int status,InputStream in) throws IOException {
        byte[] bytes=in.readNBytes(MAX_JSON+1);
        if (bytes.length>MAX_JSON) throw new IOException("Server response too large");
        JsonObject result;
        try { result=Json.parseObject(new String(bytes,StandardCharsets.UTF_8)); }
        catch (RuntimeException e) { throw new IOException("Invalid server response", e); }
        if (status/100 != 2) {
            String code=Json.str(result,"error","server_error");
            if (!code.matches("[a-z_]{1,64}")) code="server_error";
            throw new ServiceException(code, status);
        }
        return result;
    }
    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); } catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
}
