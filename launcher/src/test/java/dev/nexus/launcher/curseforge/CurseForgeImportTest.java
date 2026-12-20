package dev.nexus.launcher.curseforge;

import dev.nexus.launcher.core.FileUtil;
import dev.nexus.launcher.core.LauncherDirs;
import dev.nexus.launcher.game.LoaderType;
import dev.nexus.launcher.instance.Instance;
import dev.nexus.launcher.instance.InstanceManager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public final class CurseForgeImportTest {
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    private static void fail(RunnableIO r, String message) throws Exception {
        try { r.run(); throw new AssertionError("Expected rejection: " + message); } catch (IOException expected) { }
    }
    @FunctionalInterface interface RunnableIO { void run() throws Exception; }
    private static String manifest(String id, String refs) {
        return "{\"manifestType\":\"minecraftModpack\",\"manifestVersion\":1,\"name\":\"DREAD test\","
                + "\"minecraft\":{\"version\":\"1.19.2\",\"modLoaders\":[{\"id\":\"" + id + "\",\"primary\":true}]},"
                + "\"overrides\":\"overrides\",\"files\":" + refs + "}";
    }
    private static Path zip(Path dir, String file, String manifest, Map<String,String> entries) throws IOException {
        Path path=dir.resolve(file);
        try (ZipOutputStream out=new ZipOutputStream(Files.newOutputStream(path))) {
            entry(out,"manifest.json",manifest);
            for(var e:entries.entrySet()) entry(out,e.getKey(),e.getValue());
        }
        return path;
    }
    private static void entry(ZipOutputStream out,String name,String value) throws IOException {
        out.putNextEntry(new ZipEntry(name)); out.write(value.getBytes(StandardCharsets.UTF_8)); out.closeEntry();
    }
    public static void main(String[] args) throws Exception {
        Path temp=Files.createTempDirectory("nexus-cf-test-");
        try {
            System.setProperty("nexus.launcher.dir",temp.resolve("launcher").toString());
            LauncherDirs.init(); InstanceManager.reload();
            String refs="[{\"projectID\":42,\"fileID\":123,\"required\":true},{\"projectID\":44,\"fileID\":456,\"required\":false}]";
            Path good=zip(temp,"good.zip",manifest("forge-43.5.0",refs),Map.of("overrides/config/example.toml","hello"));
            var pack=CurseForgeImport.inspect(good);
            check(pack.mc().equals("1.19.2") && pack.loader()==LoaderType.FORGE && pack.loaderVersion().equals("1.19.2-43.5.0"),"DREAD loader");
            check(pack.requiredFiles()==1 && pack.optionalFiles()==1,"file counts");
            fail(() -> CurseForgeImport.importPack(good,pack,null),"missing mod directory");
            check(InstanceManager.all().isEmpty(),"no instance for incomplete import");
            try (var stages=Files.list(LauncherDirs.instances())) { check(stages.findAny().isEmpty(),"failed import removes staging"); }
            Path installed=temp.resolve("installed"); Files.createDirectories(installed.resolve("mods"));
            Files.writeString(installed.resolve("mods/a.jar"),"jar data"); Files.writeString(installed.resolve("mods/ignore.txt"),"not a jar");
            var result=CurseForgeImport.importPack(good,pack,installed);
            Instance i=result.instance();
            check(result.copiedModFiles()==1 && i.loaderVersion.equals("1.19.2-43.5.0"),"import metadata");
            check(Files.readString(i.modsDir().resolve("a.jar")).equals("jar data"),"mod copied");
            check(Files.readString(i.gameDir().resolve("config/example.toml")).equals("hello"),"override copied");
            check(!Files.exists(i.modsDir().resolve("ignore.txt")),"non-jar ignored");
            check("curseforge".equals(i.source) && i.curseForgeRequiredFiles==1,"source persisted");
            check(InstanceManager.reload().stream().anyMatch(x -> x.id.equals(i.id) && "curseforge".equals(x.source)),"reload");
            var second=CurseForgeImport.importPack(good,pack,installed);
            check(!second.instance().id.equals(i.id),"existing instance never overwritten");
            check(Files.readString(i.modsDir().resolve("a.jar")).equals("jar data"),"original remains intact");
            Path traversal=zip(temp,"traversal.zip",manifest("forge-43.5.0","[]"),Map.of("overrides/../../escape.txt","bad"));
            fail(() -> CurseForgeImport.importPack(traversal,CurseForgeImport.inspect(traversal),null),"zip slip");
            check(!Files.exists(temp.resolve("escape.txt")),"no traversal");
            for (String unsafe : new String[]{"overrides/mods/../evil.jar", "overrides/../evil", "overrides/C:/evil", "overrides/config/NUL.txt", "overrides/config/file.", "overrides/dir\\evil"}) {
                Path bad=zip(temp,"unsafe.zip",manifest("forge-43.5.0","[]"),Map.of(unsafe,"bad"));
                fail(() -> CurseForgeImport.importPack(bad,CurseForgeImport.inspect(bad),null),unsafe);
            }
            LinkedHashMap<String,String> duplicates=new LinkedHashMap<>();
            duplicates.put("overrides/config/Case.txt","a"); duplicates.put("overrides/config/case.txt","b");
            Path collision=zip(temp,"collision.zip",manifest("forge-43.5.0","[]"),duplicates);
            fail(() -> CurseForgeImport.importPack(collision,CurseForgeImport.inspect(collision),null),"case duplicate");
            Path conflict=zip(temp,"conflict.zip",manifest("forge-43.5.0",refs),Map.of("overrides/mods/a.jar","overwrite"));
            fail(() -> CurseForgeImport.importPack(conflict,CurseForgeImport.inspect(conflict),installed),"override collision");
            check(Files.readString(installed.resolve("mods/a.jar")).equals("jar data"),"source not modified");
            Path empty=zip(temp,"empty.zip",manifest("fabric-0.16.10","[]"),Map.of("overrides/options.txt","ok"));
            var e=CurseForgeImport.importPack(empty,CurseForgeImport.inspect(empty),null);
            check(e.instance().loaderType()==LoaderType.FABRIC && e.instance().loaderVersion.equals("0.16.10"),"fabric no refs");
            Path badloader=zip(temp,"badloader.zip",manifest("unknown-1.0","[]"),Map.of());
            fail(() -> CurseForgeImport.inspect(badloader),"unsupported loader");
            Path malformed=zip(temp,"malformed.zip","{\"manifestType\":null}",Map.of());
            fail(() -> CurseForgeImport.inspect(malformed),"malformed manifest");
            Path huge=zip(temp,"huge.zip"," ".repeat(2 * 1024 * 1024 + 1),Map.of());
            fail(() -> CurseForgeImport.inspect(huge),"oversized manifest");
            Path change=zip(temp,"changed.zip",manifest("forge-43.5.0",refs),Map.of());
            var preview=CurseForgeImport.inspect(change);
            zip(temp,"changed.zip",manifest("forge-43.5.0",refs.replace("123","999")),Map.of());
            fail(() -> CurseForgeImport.importPack(change,preview,installed),"manifest changed");
            check(InstanceManager.all().size()==3,"failures do not register instances");
            try (var stages=Files.list(LauncherDirs.instances())) { check(stages.noneMatch(p -> p.getFileName().toString().startsWith(".curseforge-import-")),"no leftovers"); }
            System.out.println("CurseForge import tests passed");
        } finally { FileUtil.deleteRecursively(temp); }
    }
}
