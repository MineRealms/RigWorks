package cn.minerealms.rigworks.unity.archive;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Owns one temporary extraction, without retaining asset bytes or following links on cleanup. */
public final class UnityPackageArchive implements AutoCloseable {
    private final Path root, owner;
    private final Map<String, UnityPackageEntry> byGuid, byPath;
    private final List<String> warnings;
    private boolean closed;

    UnityPackageArchive(Path root, Path owner, Map<String, UnityPackageEntry> entries, List<String> warnings) {
        this.root = root;
        this.owner = owner;
        byGuid = Collections.unmodifiableMap(new LinkedHashMap<>(entries));
        var paths = new LinkedHashMap<String, UnityPackageEntry>();
        entries.values().forEach(entry -> paths.put(entry.assetPath(), entry));
        byPath = Collections.unmodifiableMap(paths);
        this.warnings = List.copyOf(warnings);
    }

    public Path root() { return root; }
    public Path projectRoot() { return root.resolve("project"); }
    public Map<String, UnityPackageEntry> byGuid() { return byGuid; }
    public Map<String, UnityPackageEntry> byPath() { return byPath; }
    public List<String> warnings() { return warnings; }

    @Override public synchronized void close() throws IOException {
        if (!closed) {
            removeOwned(root, owner);
            closed = true;
        }
    }

    static void removeOwned(Path directory, Path owner) throws IOException {
        Path owned = directory.toAbsolutePath().normalize();
        if (!owner.toAbsolutePath().normalize().equals(owned.getParent())
                || !owned.getFileName().toString().startsWith(".unity-package-") || Files.isSymbolicLink(owned))
            throw new IOException("Refusing cleanup outside owned UnityPackage staging: " + owned);
        if (!Files.exists(owned, LinkOption.NOFOLLOW_LINKS)) return;
        Files.walkFileTree(owned, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path directory, IOException error) throws IOException {
                if (error != null) throw error;
                Files.delete(directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
