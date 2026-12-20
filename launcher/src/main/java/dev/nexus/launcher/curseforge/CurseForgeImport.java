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
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Locale;
import java.util.List;
import java.util.ArrayList;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Imports official CurseForge exports. Referenced mods are copied from a user-selected installed pack. */
public final class CurseForgeImport {
    private static final int MAX_ENTRIES = 20_000;
    private static final int MAX_MANIFEST = 2 * 1024 * 1024;
    private static final long MAX_FILE = 512L * 1024 * 1024;
    private static final long MAX_TOTAL = 4L * 1024 * 1024 * 1024;
    private static final String WINDOWS_RESERVED = "(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\\..*)?";

    public record FileRef(long projectId, long fileId, boolean required) {}
    public record Pack(String name, String mc, LoaderType loader, String loaderVersion,
                       String overrides, List<FileRef> files) {
        public Pack { files = List.copyOf(files); }
        public int requiredFiles() { return (int) files.stream().filter(FileRef::required).count(); }
        public int optionalFiles() { return files.size() - requiredFiles(); }
    }
    public record Result(Instance instance, int copiedModFiles, int requiredFiles) {}
    private CurseForgeImport() {}

    public static Pack inspect(Path archive) throws IOException {
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            return readPack(zip);
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw new IOException("Invalid CurseForge manifest", e);
        }
    }

    private static Pack readPack(ZipFile zip) throws IOException {
        ZipEntry manifest = null;
        int entries = 0;
        var all = zip.entries();
        while (all.hasMoreElements()) {
            ZipEntry e = all.nextElement();
            if (++entries > MAX_ENTRIES) throw new IOException("Too many ZIP entries");
            if (e.getName().equals("manifest.json")) {
                if (manifest != null || e.isDirectory()) throw new IOException("Duplicate or invalid manifest.json");
                manifest = e;
            }
        }
        if (manifest == null) throw new IOException("ZIP does not contain manifest.json at its root");
        try (InputStream in = zip.getInputStream(manifest)) {
            return readManifest(in);
        }
    }

    /** Reads metadata from a CurseForge-installed modpack's manifest.json. */
    public static Pack inspectManifest(Path manifest) throws IOException {
        if (!Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("The selected folder does not contain manifest.json");
        try (InputStream in = Files.newInputStream(manifest)) {
            return readManifest(in);
        }
    }

    private static Pack readManifest(InputStream in) throws IOException {
        JsonObject o;
        try {
            byte[] bytes = in.readNBytes(MAX_MANIFEST + 1);
            if (bytes.length > MAX_MANIFEST) throw new IOException("Manifest is too large");
            o = Json.parseObject(new String(bytes, StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            throw new IOException("Invalid CurseForge manifest", e);
        }
        try {
            if (!"minecraftModpack".equals(string(o, "manifestType")) || o.get("manifestVersion").getAsInt() != 1)
                throw new IOException("Unsupported CurseForge manifest type or version");
            JsonObject mc = o.getAsJsonObject("minecraft");
            String minecraft = string(mc, "version");
            if (!minecraft.matches("[0-9A-Za-z][0-9A-Za-z._+-]{0,63}") || minecraft.contains(".."))
                throw new IOException("Invalid Minecraft version");
            JsonArray loaders = mc.getAsJsonArray("modLoaders");
            if (loaders == null || loaders.isEmpty()) throw new IOException("No mod loader in manifest");
            JsonObject selected = null;
            int primary = 0;
            for (JsonElement elem : loaders) {
                JsonObject candidate = elem.getAsJsonObject();
                if (candidate.has("primary") && candidate.get("primary").getAsBoolean()) { selected = candidate; primary++; }
            }
            if (primary > 1 || (primary == 0 && loaders.size() != 1)) throw new IOException("Ambiguous mod loader");
            if (selected == null) selected = loaders.get(0).getAsJsonObject();
            String id = string(selected, "id");
            int dash = id.indexOf('-');
            if (dash <= 0 || dash == id.length()-1) throw new IOException("Invalid mod loader ID");
            String type = id.substring(0, dash).toLowerCase(Locale.ROOT), version = id.substring(dash+1);
            if (!version.matches("[0-9A-Za-z][0-9A-Za-z._+-]{0,79}") || version.contains(".."))
                throw new IOException("Invalid mod loader version");
            LoaderType loader = switch (type) {
                case "forge" -> LoaderType.FORGE;
                case "fabric" -> LoaderType.FABRIC;
                case "quilt" -> LoaderType.QUILT;
                case "neoforge" -> LoaderType.NEOFORGE;
                default -> throw new IOException("Unsupported mod loader: " + type);
            };
            if (loader == LoaderType.FORGE && !version.startsWith(minecraft + "-")) version = minecraft + "-" + version;
            String overrides = o.has("overrides") ? string(o, "overrides") : "overrides";
            safePath(overrides);
            JsonArray files = o.getAsJsonArray("files");
            if (files == null || files.size() > MAX_ENTRIES) throw new IOException("Invalid mod file list");
            List<FileRef> refs = new ArrayList<>();
            Set<String> ids = new HashSet<>();
            for (JsonElement elem : files) {
                JsonObject file = elem.getAsJsonObject();
                long project=file.get("projectID").getAsLong(), idNum=file.get("fileID").getAsLong();
                if (project <= 0 || idNum <= 0 || !ids.add(project+":"+idNum)) throw new IOException("Invalid or duplicate mod reference");
                refs.add(new FileRef(project, idNum, !file.has("required") || file.get("required").getAsBoolean()));
            }
            String name = o.has("name") ? string(o, "name").trim() : "CurseForge";
            if (name.isBlank()) name="CurseForge";
            if (name.length() > 48) name=name.substring(0,48).trim();
            return new Pack(name, minecraft, loader, version, overrides, refs);
        } catch (RuntimeException e) {
            throw new IOException("Invalid CurseForge manifest fields", e);
        }
    }
    private static String string(JsonObject o, String key) { return o.get(key).getAsString(); }

    /**
     * Requires an installed pack folder if manifest references files. Actual project/version IDs cannot be
     * verified from JAR names; the UI explicitly warns the user to choose the exact pack and version.
     */
    public static Result importPack(Path archive, Pack preview, Path installedPackOrMods) throws IOException {
        if (preview.requiredFiles() > 0 && installedPackOrMods == null)
            throw new IOException("This archive references mods; select the installed CurseForge pack's mods folder");
        Path stage = Files.createTempDirectory(LauncherDirs.instances(), ".curseforge-import-");
        try {
            Path game = stage.resolve("minecraft");
            Files.createDirectories(game.resolve("mods"));
            Set<String> paths = new HashSet<>();
            long[] total = {0};
            int copied;
            try (ZipFile zip = new ZipFile(archive.toFile())) {
                Pack actual = readPack(zip);
                if (!actual.equals(preview)) throw new IOException("Manifest changed; select the ZIP again");
                copied = installedPackOrMods == null ? 0 : copyMods(installedPackOrMods, game, paths, total);
                if (actual.requiredFiles() > 0 && copied == 0)
                    throw new IOException("This archive references mods; select the installed CurseForge pack's mods folder");
                extractOverrides(zip, actual.overrides(), game, paths, total);
                Instance inst = InstanceManager.createImported(stage, actual.name(), actual.mc(), actual.loader(),
                        actual.loaderVersion(), actual.requiredFiles(), copied);
                return new Result(inst, copied, actual.requiredFiles());
            }
        } finally {
            FileUtil.deleteRecursively(stage);
        }
    }
    private static int copyMods(Path selected, Path game, Set<String> paths, long[] total) throws IOException {
        if (Files.isSymbolicLink(selected) || !Files.isDirectory(selected, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid mod folder");
        Path child=selected.resolve("mods");
        Path mods=Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS) ? child : selected;
        if (Files.isSymbolicLink(mods)) throw new IOException("Symbolic-link mod folder is not supported");
        int count=0;
        try (var stream = Files.newDirectoryStream(mods)) {
            for (Path source : stream) {
                if (!source.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")) continue;
                if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Non-regular mod file: " + source.getFileName());
                if (++count > MAX_ENTRIES) throw new IOException("Too many mod files");
                String relative="mods/"+source.getFileName();
                Path out=destination(game, relative, paths);
                try (InputStream in=Files.newInputStream(source); OutputStream dest=Files.newOutputStream(out, StandardOpenOption.CREATE_NEW)) {
                    transfer(in,dest,total);
                }
            }
        }
        return count;
    }
    private static void extractOverrides(ZipFile zip, String prefix, Path game, Set<String> paths, long[] total) throws IOException {
        String start = prefix + "/";
        var entries = zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry e = entries.nextElement();
            String name=e.getName();
            if (!name.startsWith(start) || name.equals(start)) continue;
            String relative=name.substring(start.length());
            if (e.isDirectory()) {
                safePath(relative.endsWith("/") ? relative.substring(0, relative.length()-1) : relative);
                continue;
            }
            if (e.getSize() > MAX_FILE) throw new IOException("Archive entry is too large: " + name);
            Path out=destination(game, relative, paths);
            Files.createDirectories(out.getParent());
            try (InputStream in=zip.getInputStream(e); OutputStream dest=Files.newOutputStream(out, StandardOpenOption.CREATE_NEW)) {
                transfer(in,dest,total);
            }
        }
    }
    private static Path destination(Path root, String name, Set<String> paths) throws IOException {
        safePath(name);
        if (!paths.add(name.toLowerCase(Locale.ROOT))) throw new IOException("Duplicate or conflicting file: " + name);
        Path out=root.resolve(name).normalize();
        if (!out.startsWith(root)) throw new IOException("Invalid archive path");
        Files.createDirectories(out.getParent());
        return out;
    }
    static void safePath(String name) throws IOException {
        if (name == null || name.isEmpty() || name.length()>1024 || name.startsWith("/") || name.indexOf('\\')>=0)
            throw new IOException("Unsafe archive path");
        for (String part : name.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..") || part.endsWith(".") || part.endsWith(" ")
                    || part.length()>240 || part.matches(WINDOWS_RESERVED) || part.matches(".*[\\x00-\\x1f:<>\"|?*].*"))
                throw new IOException("Unsafe archive path: " + name);
        }
    }
    private static void transfer(InputStream in, OutputStream out, long[] total) throws IOException {
        byte[] buffer=new byte[65536]; long one=0; int n;
        while ((n=in.read(buffer)) != -1) {
            one += n; total[0] += n;
            if (one > MAX_FILE || total[0] > MAX_TOTAL) throw new IOException("Import exceeds size limit");
            out.write(buffer,0,n);
        }
    }
}
