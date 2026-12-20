package dev.nexus.launcher.curseforge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.nexus.launcher.core.FileUtil;
import dev.nexus.launcher.core.Json;
import dev.nexus.launcher.core.LauncherDirs;
import dev.nexus.launcher.game.LoaderType;
import dev.nexus.launcher.instance.Instance;
import dev.nexus.launcher.instance.InstanceManager;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** Self-contained Nexus share archives; no account, launcher installation, or network data is copied implicitly. */
public final class NexusShare {
    private static final String MANIFEST = "nexus-share.json";
    private static final String PREFIX = "minecraft/";
    private static final int MAX_FILES = 19_999;
    private static final int MAX_MANIFEST = 4 * 1024 * 1024;
    private static final long MAX_FILE = 512L * 1024 * 1024;
    private static final long MAX_TOTAL = 4L * 1024 * 1024 * 1024;
    private static final Set<String> DEFAULTS = Set.of("mods", "config", "defaultconfigs", "resourcepacks", "shaderpacks", "datapacks", "kubejs", "scripts", "global_packs", "openloader", "tacz", "patchouli_books", "patches");
    private static final Set<String> NEVER = Set.of("manifest.json", "minecraftinstance.json", "instance.json", "accounts.json", "settings.json", "usercache.json");

    public record Metadata(String name, String mc, LoaderType loader, String loaderVersion) {}
    public record Item(String path, long size, String sha256) {}
    public record Preview(Metadata metadata, List<Item> files, long bytes) {
        public Preview { files = List.copyOf(files); }
        public int mods() { return (int) files.stream().filter(f -> f.path().toLowerCase(Locale.ROOT).startsWith("mods/") && f.path().toLowerCase(Locale.ROOT).endsWith(".jar")).count(); }
    }
    public record Choice(String name, boolean defaultSelected) {}
    private NexusShare() {}

    public static Metadata metadata(Instance instance) throws IOException {
        LoaderType loader;
        try { loader = LoaderType.valueOf(instance.loader); }
        catch (IllegalArgumentException | NullPointerException e) { throw new IOException("Invalid instance loader", e); }
        Metadata result = new Metadata(instance.name, instance.mcVersion, loader, instance.loaderVersion);
        validate(result);
        return result;
    }
    public static Metadata metadata(Path installedPack) throws IOException {
        requireDirectory(installedPack);
        CurseForgeImport.Pack pack = CurseForgeImport.inspectManifest(installedPack.resolve("manifest.json"));
        Metadata result = new Metadata(pack.name(), pack.mc(), pack.loader(), pack.loaderVersion());
        validate(result);
        return result;
    }
    public static List<Choice> choices(Path source) throws IOException {
        requireDirectory(source);
        List<Choice> out = new ArrayList<>();
        try (var entries = Files.newDirectoryStream(source)) {
            for (Path p : entries) {
                String name = p.getFileName().toString();
                if (NEVER.contains(name.toLowerCase(Locale.ROOT))) continue;
                CurseForgeImport.safePath(name);
                if (Files.isSymbolicLink(p)) continue;
                if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) continue;
                if (out.size() >= 1000) throw new IOException("Too many top-level files and folders");
                out.add(new Choice(name, Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) && DEFAULTS.contains(name.toLowerCase(Locale.ROOT))));
            }
        }
        out.sort((a,b) -> a.name().compareToIgnoreCase(b.name()));
        return List.copyOf(out);
    }
    public static void export(Path source, Metadata metadata, Set<String> selections, Path target) throws IOException {
        requireDirectory(source); validate(metadata);
        if (selections == null || selections.isEmpty()) throw new IOException("Select at least one file or folder");
        Path root = source.toRealPath();
        Path requested = target.toAbsolutePath().normalize();
        Path requestedParent = requested.getParent();
        if (requestedParent == null || !Files.isDirectory(requestedParent)) throw new IOException("Destination folder does not exist");
        Path parent = requestedParent.toRealPath();
        Path dest = parent.resolve(requested.getFileName());
        if (dest.startsWith(root)) throw new IOException("Save the ZIP outside the source pack folder");
        if (Files.exists(dest, LinkOption.NOFOLLOW_LINKS)) throw new IOException("The destination already exists; choose another file name");
        Set<String> seenNames = new HashSet<>();
        for (String selection : selections) {
            CurseForgeImport.safePath(selection);
            if (selection.contains("/") || NEVER.contains(selection.toLowerCase(Locale.ROOT)) || !seenNames.add(selection.toLowerCase(Locale.ROOT)))
                throw new IOException("Invalid selected item: " + selection);
        }
        Path temp = Files.createTempFile(parent, ".nexus-share-", ".tmp");
        try {
            List<Item> files = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            long[] total = {0};
            try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(temp, StandardOpenOption.TRUNCATE_EXISTING))) {
                for (String selection : selections.stream().sorted().toList()) {
                    Path selected = root.resolve(selection);
                    if (!Files.exists(selected, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Selected item no longer exists: " + selection);
                    Files.walkFileTree(selected, new SimpleFileVisitor<>() {
                        @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                            if (attrs.isSymbolicLink()) throw new IOException("Symbolic links are not supported: " + dir);
                            return FileVisitResult.CONTINUE;
                        }
                        @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                            if (!attrs.isRegularFile() || attrs.isSymbolicLink()) throw new IOException("Symbolic links or special files are not supported: " + file);
                            String relative = root.relativize(file).toString().replace(file.getFileSystem().getSeparator(), "/");
                            CurseForgeImport.safePath(relative);
                            if (!seen.add(relative.toLowerCase(Locale.ROOT))) throw new IOException("Duplicate file path: " + relative);
                            if (files.size() >= MAX_FILES || attrs.size() > MAX_FILE) throw new IOException("Export exceeds file count or size limit");
                            zip.putNextEntry(new ZipEntry(PREFIX + relative));
                            MessageDigest md = sha256();
                            long size;
                            try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                                size = transfer(in, zip, md, total);
                            }
                            zip.closeEntry();
                            files.add(new Item(relative, size, HexFormat.of().formatHex(md.digest())));
                            return FileVisitResult.CONTINUE;
                        }
                    });
                }
                byte[] manifest = manifest(metadata, files).getBytes(StandardCharsets.UTF_8);
                if (manifest.length > MAX_MANIFEST) throw new IOException("Too many files or file names too long");
                zip.putNextEntry(new ZipEntry(MANIFEST)); zip.write(manifest); zip.closeEntry();
            }
            // No replace: an existing export or user file must never be truncated.
            Files.move(temp, dest);
        } finally { Files.deleteIfExists(temp); }
    }
    private static String manifest(Metadata metadata, List<Item> files) {
        JsonObject root = new JsonObject(); root.addProperty("format", "nexus-share"); root.addProperty("version", 1);
        root.addProperty("name", metadata.name()); root.addProperty("minecraft", metadata.mc());
        root.addProperty("loader", metadata.loader().name());
        if (metadata.loaderVersion() != null) root.addProperty("loaderVersion", metadata.loaderVersion());
        JsonArray array = new JsonArray();
        for (Item item : files) {
            JsonObject f = new JsonObject(); f.addProperty("path", item.path()); f.addProperty("size", item.size()); f.addProperty("sha256", item.sha256()); array.add(f);
        }
        root.add("files", array);
        return Json.GSON.toJson(root);
    }
    public static boolean isShare(Path path) throws IOException {
        try (ZipFile zip = new ZipFile(path.toFile())) { return zip.getEntry(MANIFEST) != null; }
    }
    public static Preview inspect(Path path) throws IOException {
        try (ZipFile zip = new ZipFile(path.toFile())) { return inspect(zip); }
    }
    private static Preview inspect(ZipFile zip) throws IOException {
        ZipEntry manifest = null; int count = 0;
        Set<String> entries = new HashSet<>();
        var all = zip.entries();
        while (all.hasMoreElements()) {
            ZipEntry e = all.nextElement();
            if (++count > MAX_FILES + 1) throw new IOException("Too many ZIP entries");
            if (e.isDirectory() || !entries.add(e.getName())) throw new IOException("Invalid or duplicate ZIP entry");
            if (e.getName().equals(MANIFEST)) manifest = e;
        }
        if (manifest == null) throw new IOException("Missing nexus-share.json");
        JsonObject obj;
        try (InputStream in = zip.getInputStream(manifest)) {
            byte[] b = in.readNBytes(MAX_MANIFEST+1);
            if (b.length > MAX_MANIFEST) throw new IOException("Share manifest is too large");
            obj = Json.parseObject(new String(b, StandardCharsets.UTF_8));
        } catch (RuntimeException e) { throw new IOException("Invalid share manifest", e); }
        try {
            if (!"nexus-share".equals(obj.get("format").getAsString()) || obj.get("version").getAsInt() != 1)
                throw new IOException("Unsupported Nexus archive format");
            LoaderType loader = LoaderType.valueOf(obj.get("loader").getAsString());
            Metadata metadata = new Metadata(obj.get("name").getAsString(), obj.get("minecraft").getAsString(), loader,
                    obj.has("loaderVersion") ? obj.get("loaderVersion").getAsString() : null);
            validate(metadata);
            JsonArray data = obj.getAsJsonArray("files");
            if (data == null || data.size() > MAX_FILES) throw new IOException("Invalid share file list");
            List<Item> files = new ArrayList<>(); Set<String> paths = new HashSet<>(); long total = 0;
            for (JsonElement value : data) {
                JsonObject f = value.getAsJsonObject(); String name=f.get("path").getAsString();
                long size=f.get("size").getAsLong(); String digest=f.get("sha256").getAsString();
                CurseForgeImport.safePath(name);
                if (!paths.add(name.toLowerCase(Locale.ROOT)) || size < 0 || size > MAX_FILE || !digest.matches("[0-9a-f]{64}"))
                    throw new IOException("Invalid share file entry");
                total += size; if (total > MAX_TOTAL) throw new IOException("Share archive exceeds size limit");
                ZipEntry entry = zip.getEntry(PREFIX + name);
                if (entry == null || entry.getSize() != size) throw new IOException("Missing or wrong-sized file: " + name);
                files.add(new Item(name, size, digest));
            }
            if (entries.size() != files.size()+1) throw new IOException("Unexpected or missing archive entries");
            return new Preview(metadata, files, total);
        } catch (RuntimeException e) { throw new IOException("Invalid share manifest fields", e); }
    }
    public static Instance importPack(Path archive, Preview preview) throws IOException {
        Path stage = Files.createTempDirectory(LauncherDirs.instances(), ".curseforge-import-");
        try {
            Path game = stage.resolve("minecraft"); Files.createDirectories(game.resolve("mods"));
            long[] total = {0};
            try (ZipFile zip = new ZipFile(archive.toFile())) {
                Preview actual = inspect(zip);
                if (!actual.equals(preview)) throw new IOException("Archive changed; select it again");
                for (Item item : actual.files()) {
                    Path out = game.resolve(item.path()).normalize();
                    if (!out.startsWith(game)) throw new IOException("Unsafe archive path");
                    Files.createDirectories(out.getParent());
                    MessageDigest md = sha256(); long size;
                    try (InputStream in = zip.getInputStream(zip.getEntry(PREFIX + item.path()));
                         OutputStream dest = Files.newOutputStream(out, StandardOpenOption.CREATE_NEW)) {
                        size = transfer(in, dest, md, total);
                    }
                    if (size != item.size() || !HexFormat.of().formatHex(md.digest()).equals(item.sha256()))
                        throw new IOException("Damaged or modified file: " + item.path());
                }
                Metadata m=actual.metadata();
                return InstanceManager.createShared(stage,m.name(),m.mc(),m.loader(),m.loaderVersion(),actual.mods());
            }
        } finally { FileUtil.deleteRecursively(stage); }
    }
    private static void validate(Metadata m) throws IOException {
        if (m == null || m.name() == null || m.name().isBlank() || m.name().length() > 100 || m.mc() == null
                || !m.mc().matches("[0-9A-Za-z][0-9A-Za-z._+-]{0,63}") || m.mc().contains("..") || m.loader() == null)
            throw new IOException("Invalid pack metadata");
        if (m.loader() != LoaderType.VANILLA && (m.loaderVersion() == null || !m.loaderVersion().matches("[0-9A-Za-z][0-9A-Za-z._+-]{0,100}") || m.loaderVersion().contains("..")))
            throw new IOException("Missing or invalid loader version");
        if (m.loader() == LoaderType.VANILLA && m.loaderVersion() != null && !m.loaderVersion().isBlank())
            throw new IOException("Vanilla pack must not specify a loader version");
    }
    private static void requireDirectory(Path path) throws IOException {
        if (path == null || Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Select a real pack folder (not a symbolic link)");
    }
    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    private static long transfer(InputStream in, OutputStream out, MessageDigest digest, long[] total) throws IOException {
        byte[] buf = new byte[65536]; int n; long size=0;
        while ((n=in.read(buf)) != -1) {
            size += n; total[0] += n;
            if (size > MAX_FILE || total[0] > MAX_TOTAL) throw new IOException("Archive exceeds size limit");
            digest.update(buf, 0, n); out.write(buf, 0, n);
        }
        return size;
    }
}
