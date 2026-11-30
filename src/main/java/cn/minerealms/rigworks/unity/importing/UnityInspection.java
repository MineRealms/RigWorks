package cn.minerealms.rigworks.unity.importing;

import cn.minerealms.rigworks.character.importing.AvatarImportControl;
import cn.minerealms.rigworks.unity.archive.UnityPackageArchive;
import cn.minerealms.rigworks.unity.graph.UnityAssetGraph;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.stream.JsonWriter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;

/** Owns extracted payloads until the inspection is closed, exported, or handed to a worker. */
public final class UnityInspection implements AutoCloseable {
    private static final Gson JSON = new GsonBuilder().disableHtmlEscaping().create();
    private final Path source;
    private final UnityPackageArchive archive;
    private final UnityAssetGraph graph;

    UnityInspection(Path source, UnityPackageArchive archive, UnityAssetGraph graph) {
        this.source = source.toAbsolutePath().normalize();
        this.archive = archive;
        this.graph = graph;
    }

    public Path source() { return source; }
    public UnityPackageArchive archive() { return archive; }
    public UnityAssetGraph graph() { return graph; }

    /** Streams the full index/references instead of allocating another copy of the resource graph. */
    public void writeReport(Path target, UnityAssetGraph.AvatarCandidate selected, AvatarImportControl control) throws IOException {
        if (selected != null && !graph.candidates().contains(selected)) throw new IOException("Unknown Unity Avatar candidate");
        Path file = target.toAbsolutePath().normalize();
        Files.createDirectories(file.getParent());
        boolean created = false, complete = false;
        try {
            try (var output = Files.newBufferedWriter(file, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
                 var writer = new JsonWriter(output)) {
                created = true;
                writer.beginObject();
                writer.name("inspection"); JSON.toJson(graph.summary(), writer);
                writer.name("sourceName").value(source.getFileName().toString());
                writer.name("selectedAvatar"); JSON.toJson(JSON.toJsonTree(selected), writer);
                writer.name("archiveWarnings"); JSON.toJson(JSON.toJsonTree(archive.warnings()), writer);
                writer.name("assets").beginArray();
                for (var asset : graph.entries().values()) {
                    control.checkCancelled();
                    var entry = asset.entry();
                    writer.beginObject();
                    writer.name("guid").value(entry.guid()); writer.name("path").value(entry.assetPath());
                    writer.name("bytes").value(entry.bytes()); writer.name("sha256").value(entry.sha256());
                    writer.name("kind").value(asset.kind().name()); writer.name("encoding").value(asset.encoding().name());
                    writer.name("objects").beginArray();
                    for (var object : asset.objects().values()) {
                        writer.beginObject(); writer.name("fileId").value(object.fileId());
                        writer.name("classId").value(object.classId()); writer.name("type").value(object.type()); writer.endObject();
                    }
                    writer.endArray(); writer.endObject();
                }
                writer.endArray().name("references").beginArray();
                for (var reference : graph.references()) {
                    control.checkCancelled();
                    JSON.toJson(JSON.toJsonTree(reference), writer);
                }
                writer.endArray().name("diagnostics").beginArray();
                for (var diagnostic : graph.diagnostics()) {
                    control.checkCancelled();
                    JSON.toJson(JSON.toJsonTree(diagnostic), writer);
                }
                writer.endArray().endObject();
                control.checkCancelled();
            }
            complete = true;
        } finally {
            if (created && !complete) Files.deleteIfExists(file);
        }
    }

    /** Explicit CLI extraction only. Never overwrites an existing project or executes its scripts. */
    public void copyProject(Path target, AvatarImportControl control) throws IOException {
        Path destination = target.toAbsolutePath().normalize();
        Path sourceRoot = archive.projectRoot().toAbsolutePath().normalize();
        if (destination.startsWith(archive.root()) || archive.root().startsWith(destination))
            throw new IOException("Extraction destination overlaps Unity staging");
        Files.createDirectories(destination.getParent());
        Files.createDirectory(destination);
        boolean complete = false;
        try {
            Files.walkFileTree(sourceRoot, new SimpleFileVisitor<>() {
                @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                    control.checkCancelled();
                    if (!directory.equals(sourceRoot)) Files.createDirectory(destination.resolve(sourceRoot.relativize(directory)));
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                    control.checkCancelled();
                    if (!attributes.isRegularFile() || Files.isSymbolicLink(file)) throw new IOException("Non-regular extracted Unity asset");
                    Path output = destination.resolve(sourceRoot.relativize(file));
                    try (var input = Files.newInputStream(file); var stream = Files.newOutputStream(output, StandardOpenOption.CREATE_NEW)) {
                        byte[] buffer = new byte[65536];
                        for (int count; (count = input.read(buffer)) >= 0;) {
                            control.checkCancelled();
                            stream.write(buffer, 0, count);
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
            control.checkCancelled();
            complete = true;
        } finally {
            if (!complete) removeCreatedProject(destination);
        }
    }

    private static void removeCreatedProject(Path destination) throws IOException {
        if (Files.isSymbolicLink(destination) || !Files.isDirectory(destination, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Extraction destination changed during cleanup: " + destination);
        Files.walkFileTree(destination, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.delete(file); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path directory, IOException error) throws IOException {
                if (error != null) throw error;
                Files.delete(directory); return FileVisitResult.CONTINUE;
            }
        });
    }

    @Override public void close() throws IOException { archive.close(); }
}
