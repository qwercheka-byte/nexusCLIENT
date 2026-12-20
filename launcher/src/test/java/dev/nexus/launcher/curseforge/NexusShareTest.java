package dev.nexus.launcher.curseforge;

import com.google.gson.JsonObject;
import dev.nexus.launcher.core.FileUtil;
import dev.nexus.launcher.core.Json;
import dev.nexus.launcher.core.LauncherDirs;
import dev.nexus.launcher.game.LoaderType;
import dev.nexus.launcher.instance.Instance;
import dev.nexus.launcher.instance.InstanceManager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

public final class NexusShareTest {
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    @FunctionalInterface interface IO { void run() throws Exception; }
    private static void reject(IO action, String message) throws Exception {
        try { action.run(); throw new AssertionError("Expected rejection: " + message); } catch (IOException expected) { }
    }
    private static void write(Path p, String text) throws IOException { Files.createDirectories(p.getParent()); Files.writeString(p,text); }
    private static Map<String,byte[]> entries(Path zip) throws IOException {
        Map<String,byte[]> all=new HashMap<>();
        try (ZipFile f=new ZipFile(zip.toFile())) {
            var it=f.entries(); while(it.hasMoreElements()) { var e=it.nextElement(); try(var in=f.getInputStream(e)) { all.put(e.getName(),in.readAllBytes()); } }
        }
        return all;
    }
    private static Path rewrite(Path path,Map<String,byte[]> entries) throws IOException {
        try (ZipOutputStream z=new ZipOutputStream(Files.newOutputStream(path))) {
            for (var entry:entries.entrySet()) { z.putNextEntry(new ZipEntry(entry.getKey())); z.write(entry.getValue()); z.closeEntry(); }
        }
        return path;
    }
    public static void main(String[] args) throws Exception {
        Path root=Files.createTempDirectory("nexus-share-test-");
        try {
            System.setProperty("nexus.launcher.dir",root.resolve("launcher").toString()); LauncherDirs.init(); InstanceManager.reload();
            Path source=root.resolve("DREAD"); Files.createDirectories(source);
            write(source.resolve("manifest.json"),"{\"manifestType\":\"minecraftModpack\",\"manifestVersion\":1,\"name\":\"DREAD 3.1.2\",\"minecraft\":{\"version\":\"1.19.2\",\"modLoaders\":[{\"id\":\"forge-43.5.0\",\"primary\":true}]},\"overrides\":\"overrides\",\"files\":[{\"projectID\":1,\"fileID\":2,\"required\":true}]}");
            write(source.resolve("mods/test.jar"),"real test bytes"); write(source.resolve("mods/disabled.jar.disabled"),"disabled");
            write(source.resolve("config/settings.toml"),"pack settings"); write(source.resolve("defaultconfigs/server.toml"),"server settings");
            write(source.resolve("resourcepacks/art.zip"),"resource"); write(source.resolve("tacz/gunpack.zip"),"guns");
            write(source.resolve("DREAD Reborn biome generation/custom.txt"),"extra");
            write(source.resolve("saves/private/level.dat"),"PRIVATE WORLD"); write(source.resolve("logs/latest.log"),"PRIVATE LOG");
            write(source.resolve("servers.dat"),"PRIVATE SERVER"); write(source.resolve("minecraftinstance.json"),"PRIVATE DATA");
            NexusShare.Metadata metadata=NexusShare.metadata(source);
            check(metadata.mc().equals("1.19.2") && metadata.loader()==LoaderType.FORGE && metadata.loaderVersion().equals("1.19.2-43.5.0"),"CurseForge metadata");
            List<NexusShare.Choice> choices=NexusShare.choices(source);
            check(choices.stream().anyMatch(c->c.name().equals("mods") && c.defaultSelected()),"mods selected");
            check(choices.stream().anyMatch(c->c.name().equals("config") && c.defaultSelected()),"config selected");
            check(choices.stream().anyMatch(c->c.name().equals("saves") && !c.defaultSelected()),"world excluded by default");
            check(choices.stream().anyMatch(c->c.name().equals("servers.dat") && !c.defaultSelected()),"server excluded by default");
            check(choices.stream().noneMatch(c->c.name().equals("minecraftinstance.json")),"profile never exported");
            Path zip=root.resolve("send.zip");
            NexusShare.export(source,metadata,Set.of("mods","config","defaultconfigs","resourcepacks","tacz","DREAD Reborn biome generation"),zip);
            check(NexusShare.isShare(zip),"format detected"); var p=NexusShare.inspect(zip);
            check(p.mods()==1 && p.files().size()==7 && p.metadata().equals(metadata),"manifest accurately describes selected files");
            Map<String,byte[]> contents=entries(zip);
            check(!contents.containsKey("minecraft/saves/private/level.dat") && !contents.containsKey("minecraft/servers.dat") && !contents.containsKey("minecraft/minecraftinstance.json"),"private items absent");
            var inst=NexusShare.importPack(zip,p);
            check(inst.loaderType()==LoaderType.FORGE && inst.loaderVersion.equals("1.19.2-43.5.0") && inst.source.equals("nexus-share"),"imported loader and source");
            check(Files.readString(inst.gameDir().resolve("mods/test.jar")).equals("real test bytes"),"mod matches");
            check(Files.readString(inst.gameDir().resolve("config/settings.toml")).equals("pack settings"),"config matches");
            check(Files.exists(inst.gameDir().resolve("mods/disabled.jar.disabled")),"disabled mod preserved");
            check(Files.exists(inst.gameDir().resolve("DREAD Reborn biome generation/custom.txt")),"custom folder preserved");
            check(!Files.exists(inst.gameDir().resolve("saves/private/level.dat")),"world omitted");
            check(InstanceManager.reload().stream().anyMatch(i->i.id.equals(inst.id) && i.source.equals("nexus-share")),"import persisted");
            var duplicate=NexusShare.importPack(zip,p); check(!inst.id.equals(duplicate.id),"does not overwrite");
            write(root.resolve("existing.zip"),"untouched");
            reject(() -> NexusShare.export(source,metadata,Set.of("mods"),root.resolve("existing.zip")),"existing destination");
            check(Files.readString(root.resolve("existing.zip")).equals("untouched"),"existing destination intact");
            reject(() -> NexusShare.export(source,metadata,Set.of("mods"),source.resolve("unsafe.zip")),"destination inside source");
            reject(() -> NexusShare.export(source,metadata,Set.of("../other"),root.resolve("unsafe.zip")),"unsafe selected path");
            reject(() -> NexusShare.export(source,metadata,Set.of("minecraftinstance.json"),root.resolve("unsafe.zip")),"private launcher metadata");
            reject(() -> NexusShare.export(source,metadata,Set.of("missing"),root.resolve("missing.zip")),"missing source");
            check(!Files.exists(root.resolve("missing.zip")),"failed export leaves no ZIP");
            Map<String,byte[]> modified=new HashMap<>(contents); modified.put("minecraft/mods/test.jar", "fake test bytes".getBytes(StandardCharsets.UTF_8));
            Path damaged=rewrite(root.resolve("damaged.zip"),modified); var damagedPreview=NexusShare.inspect(damaged);
            int before=InstanceManager.all().size(); reject(() -> NexusShare.importPack(damaged,damagedPreview),"digest mismatch");
            check(InstanceManager.all().size()==before,"corrupt ZIP rollback");
            try (var s=Files.list(LauncherDirs.instances())) { check(s.noneMatch(x->x.getFileName().toString().startsWith(".curseforge-import-")),"no leftover staging"); }
            Map<String,byte[]> traversing=new HashMap<>(contents);
            JsonObject obj=Json.parseObject(new String(traversing.get("nexus-share.json"),StandardCharsets.UTF_8));
            obj.getAsJsonArray("files").get(0).getAsJsonObject().addProperty("path","../escape");
            traversing.put("nexus-share.json",Json.GSON.toJson(obj).getBytes(StandardCharsets.UTF_8));
            Path slip=rewrite(root.resolve("slip.zip"),traversing); reject(() -> NexusShare.inspect(slip),"zip slip");
            check(!Files.exists(root.resolve("escape")),"no escaped file");
            Instance vanilla=InstanceManager.create("Vanilla", "1.20.1", LoaderType.VANILLA, null, "violet");
            write(vanilla.gameDir().resolve("config/test.txt"),"test");
            Path vanillaZip=root.resolve("vanilla.zip"); NexusShare.export(vanilla.gameDir(),NexusShare.metadata(vanilla),Set.of("config"),vanillaZip);
            check(NexusShare.importPack(vanillaZip,NexusShare.inspect(vanillaZip)).loaderType()==LoaderType.VANILLA,"native vanilla instance");
            try {
                Files.createSymbolicLink(source.resolve("config/link"),root.resolve("existing.zip"));
                reject(() -> NexusShare.export(source,metadata,Set.of("config"),root.resolve("symlink.zip")),"symbolic link");
                check(!Files.exists(root.resolve("symlink.zip")),"no partial symlink export");
            } catch (UnsupportedOperationException | SecurityException e) { /* Windows may not allow symlinks. */ }
              catch (IOException e) { /* Windows may require elevated rights for symlinks. */ }
            System.out.println("Nexus share archive tests passed");
        } finally { FileUtil.deleteRecursively(root); }
    }
}
