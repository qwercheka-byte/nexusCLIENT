package dev.nexus.launcher.friends;

import com.google.gson.JsonObject;
import dev.nexus.launcher.core.FileUtil;
import dev.nexus.launcher.core.Json;
import dev.nexus.launcher.core.LauncherDirs;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** End-to-end test against a local friends-server, launched by test_server.py. */
public final class FriendsClientIntegrationTest {
    private static void check(boolean ok,String message) { if(!ok) throw new AssertionError(message); }
    private static JsonObject request(String base,String path,String token,String json) throws Exception {
        HttpRequest.Builder b=HttpRequest.newBuilder(URI.create(base+path)).header("Content-Type","application/json");
        if(token!=null) b.header("Authorization","Bearer "+token);
        var res=HttpClient.newHttpClient().send(b.POST(HttpRequest.BodyPublishers.ofString(json)).build(),HttpResponse.BodyHandlers.ofString());
        check(res.statusCode()/100==2,"HTTP status: "+res.statusCode());
        return Json.parseObject(res.body());
    }
    public static void main(String[] args) throws Exception {
        if(args.length!=1) throw new IllegalArgumentException("Expected local server URL");
        Path root=Files.createTempDirectory("nexus-friends-client-");
        try {
            System.setProperty("nexus.launcher.dir",root.toString()); LauncherDirs.init();
            try { FriendsClient.serverUrl("http://example.com"); throw new AssertionError("Remote HTTP accepted"); } catch (IOException expected) { }
            try { FriendsClient.serverUrl("https://user:pass@example.com"); throw new AssertionError("Userinfo accepted"); } catch (IOException expected) { }
            check(FriendsClient.serverUrl("http://127.0.0.1:8765/").equals("http://127.0.0.1:8765"),"local normalization");
            check(FriendsClient.load()==null,"initial state");
            FriendsClient alice=FriendsClient.register(args[0],"Alice");
            check(!alice.identity().toString().contains(alice.identity().token()),"token redacted");
            check(FriendsClient.load().identity().id().equals(alice.identity().id()),"identity persisted");
            try { FriendsClient.register(args[0],"Replacement"); throw new AssertionError("identity overwritten"); } catch(IOException expected) { }
            JsonObject bob=request(args[0],"/v1/register",null,"{\"name\":\"Bob\"}");
            String id=bob.get("id").getAsString(), token=bob.get("token").getAsString();
            alice.requestFriend(id);
            request(args[0],"/v1/requests/"+alice.identity().id()+"/accept",token,"{}");
            check(alice.directory().friends().stream().anyMatch(f -> f.id().equals(id)),"friend accepted");
            alice.send(id,"Привет");
            check(alice.messages(id).stream().anyMatch(m -> m.text().equals("Привет")),"message roundtrip");
            Path zip=root.resolve("test.zip");
            try (ZipOutputStream out=new ZipOutputStream(Files.newOutputStream(zip))) {
                out.putNextEntry(new ZipEntry("test.txt")); out.write("zip data".getBytes()); out.closeEntry();
            }
            alice.upload(id,zip);
            var attachment=alice.messages(id).stream().filter(m -> m.fileId()!=null).findFirst().orElseThrow();
            Path saved=root.resolve("received.zip"); alice.download(attachment,saved);
            check(java.util.Arrays.equals(Files.readAllBytes(zip),Files.readAllBytes(saved)),"streamed ZIP roundtrip");
            try { alice.download(attachment,saved); throw new AssertionError("overwrote existing file"); } catch(IOException expected) { }
            check(java.util.Arrays.equals(Files.readAllBytes(zip),Files.readAllBytes(saved)),"original ZIP intact");
            var fake = new FriendsClient.Message(attachment.id(),attachment.sender(),attachment.text(),attachment.created(),
                    attachment.fileId(),attachment.size(),"0".repeat(64));
            Path damaged = root.resolve("damaged.zip");
            try { alice.download(fake,damaged); throw new AssertionError("corrupt download accepted"); } catch(IOException expected) { }
            check(!Files.exists(damaged),"failed download leaves no file");
            try (var files=Files.list(root)) {
                check(files.noneMatch(p -> p.getFileName().toString().startsWith(".nexus-friend-download-")),"no temporary files");
            }
            alice.removeFriend(id);
            check(alice.directory().friends().isEmpty(),"remove friend");
            try { alice.send(id,"cannot send"); throw new AssertionError("message sent to removed friend"); } catch(IOException expected) { }
            alice.forget(); check(FriendsClient.load()==null,"explicit profile disconnect");
            System.out.println("Java friends client integration passed");
        } finally { FileUtil.deleteRecursively(root); }
    }
}
