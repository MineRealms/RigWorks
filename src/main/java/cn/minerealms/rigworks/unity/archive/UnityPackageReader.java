package cn.minerealms.rigworks.unity.archive;

import cn.minerealms.rigworks.internal.apache.commons.compress.archivers.tar.TarArchiveEntry;
import cn.minerealms.rigworks.internal.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import cn.minerealms.rigworks.internal.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/** Bounded streaming extraction of Unity's source asset package format; no package code is run. */
public final class UnityPackageReader {
    private static final long MAX_CONFIG_BYTES = 1L << 40;
    private static final int BUFFER_BYTES = 65536;
    private static final Set<String> MEMBERS = Set.of("asset", "asset.meta", "pathname", "preview.png");
    private static final Set<String> PROJECT_ROOTS = Set.of("Assets", "Packages", "ProjectSettings");
    private static final Pattern GUID = Pattern.compile("[a-fA-F0-9]{32}");
    private static final Pattern META_GUID = Pattern.compile("(?m)^guid:[ \\t]*([a-fA-F0-9]{32})[ \\t]*(?:#.*)?$");
    private static final Pattern FOLDER = Pattern.compile("(?m)^folderAsset:[ \\t]*yes[ \\t]*$");

    public record Limits(long maxCompressedBytes, long maxExpandedBytes, long maxMemberBytes,
                         int maxEntries, int maxMetadataBytes) {
        public Limits {
            if (maxCompressedBytes < 1 || maxCompressedBytes > MAX_CONFIG_BYTES
                    || maxExpandedBytes < 1 || maxExpandedBytes > MAX_CONFIG_BYTES
                    || maxMemberBytes < 1 || maxMemberBytes > maxExpandedBytes
                    || maxEntries < 1 || maxEntries > 1_000_000
                    || maxMetadataBytes < 1 || maxMetadataBytes > 16 * 1024 * 1024
                    || maxMetadataBytes > maxMemberBytes)
                throw new IllegalArgumentException("Invalid UnityPackage extraction limits");
        }

        public static Limits defaults() {
            return new Limits(2L << 30, 8L << 30, 1L << 30, 100_000, 2 * 1024 * 1024);
        }
    }

    private record Check(long bytes, String sha256) {}
    private record Member(String key, String name, boolean directory) {}
    private record Restored(String key, String guid, String path, Path sourceAsset, Path sourceMeta,
                            Check check, boolean directory) {}
    private static final class Staged {
        final String key;
        final Map<String, Path> files = new HashMap<>();
        Check asset;
        Staged(String key) { this.key = key; }
    }

    private UnityPackageReader() {}

    public static UnityPackageArchive extract(Path source, Path stagingParent) throws IOException {
        return extract(source, stagingParent, Limits.defaults(), () -> false);
    }

    public static UnityPackageArchive extract(Path source, Path stagingParent, Limits limits,
                                               BooleanSupplier cancelled) throws IOException {
        Objects.requireNonNull(source, "UnityPackage source");
        Objects.requireNonNull(stagingParent, "UnityPackage staging parent");
        Objects.requireNonNull(limits, "UnityPackage limits");
        Objects.requireNonNull(cancelled, "UnityPackage cancellation");
        checkCancelled(cancelled);
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("UnityPackage source must be a regular file: " + source);
        long compressedBytes = Files.size(source);
        if (compressedBytes < 1 || compressedBytes > limits.maxCompressedBytes())
            throw new IOException("UnityPackage source exceeds its compressed size budget: " + source);
        Path parent = stagingParent.toAbsolutePath().normalize();
        Files.createDirectories(parent);
        if (Files.isSymbolicLink(parent)) throw new IOException("UnityPackage staging parent cannot be a symbolic link");
        parent = parent.toRealPath();
        Path staging = Files.createTempDirectory(parent, ".unity-package-");
        boolean complete = false;
        Throwable failure = null;
        try {
            var staged = unpack(source, staging, limits, cancelled);
            var warnings = new ArrayList<String>();
            var entries = restore(staged, staging, limits, cancelled, warnings);
            var result = new UnityPackageArchive(staging, parent, entries, warnings);
            complete = true;
            return result;
        } catch (IllegalArgumentException | IllegalStateException invalid) {
            var error = new IOException("Invalid UnityPackage: " + source + ": " + invalid.getMessage(), invalid);
            failure = error;
            throw error;
        } catch (IOException | RuntimeException | Error error) {
            failure = error;
            throw error;
        } finally {
            if (!complete) {
                try { UnityPackageArchive.removeOwned(staging, parent); }
                catch (IOException cleanup) {
                    if (failure == null) throw cleanup;
                    failure.addSuppressed(cleanup);
                }
            }
        }
    }

    private static Map<String, Staged> unpack(Path source, Path staging, Limits limits,
                                               BooleanSupplier cancelled) throws IOException {
        var staged = new LinkedHashMap<String, Staged>();
        var names = new HashSet<String>();
        var spelling = new HashMap<String, String>();
        Path members = Files.createDirectory(staging.resolve("members"));
        try (var file = new BufferedInputStream(Files.newInputStream(source), BUFFER_BYTES);
             var compressed = new LimitedInputStream(file, Math.min(limits.maxCompressedBytes(), limits.maxMetadataBytes()), cancelled, "gzip header")) {
            // The first gzip header has its own small bound, including optional filename/comment fields.
            try (var gzip = GzipCompressorInputStream.builder().setInputStream(compressed).setDecompressConcatenated(false).get()) {
                compressed.limit = limits.maxCompressedBytes();
                try (var expanded = new LimitedInputStream(gzip, limits.maxExpandedBytes(), cancelled, "expanded archive");
                     var tar = new GuardedTarInputStream(expanded, limits, cancelled)) {
                    for (TarArchiveEntry entry; (entry = tar.getNextEntry()) != null;) {
                        checkCancelled(cancelled);
                        Member member = member(entry);
                        if (member == null) continue;
                        String unique = member.key() + (member.name().isEmpty() ? "" : "/" + member.name());
                        if (!names.add(unique.toLowerCase(Locale.ROOT)))
                            throw new IOException("Duplicate or case-conflicting UnityPackage member: " + unique);
                        String previous = spelling.putIfAbsent(member.key().toLowerCase(Locale.ROOT), member.key());
                        if (previous != null && !previous.equals(member.key()))
                            throw new IOException("Case-conflicting UnityPackage archive key: " + member.key());
                        var resource = staged.computeIfAbsent(member.key().toLowerCase(Locale.ROOT), ignored -> new Staged(member.key()));
                        if (member.directory()) continue;
                        long budget = (member.name().equals("pathname") || member.name().equals("asset.meta"))
                                ? limits.maxMetadataBytes() : limits.maxMemberBytes();
                        if (entry.getSize() < 0 || entry.getSize() > budget)
                            throw new IOException("UnityPackage member exceeds its size budget: " + unique);
                        Path folder = members.resolve(member.key());
                        Files.createDirectories(folder);
                        Path output = folder.resolve(member.name());
                        Check check;
                        try (var out = Files.newOutputStream(output, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                            check = copy(tar, out, entry.getSize(), cancelled, unique);
                        }
                        resource.files.put(member.name(), output);
                        if (member.name().equals("asset")) resource.asset = check;
                    }
                    // TAR parsing stops at its end marker; drain gzip to verify the CRC/trailer and reject trailing payload.
                    byte[] buffer = new byte[BUFFER_BYTES];
                    for (int count; (count = expanded.read(buffer)) != -1;)
                        for (int index = 0; index < count; index++)
                            if (buffer[index] != 0) throw new IOException("Nonzero data after UnityPackage TAR end marker");
                    if (compressed.read() != -1) throw new IOException("Trailing data or concatenated gzip members in UnityPackage");
                }
            }
        }
        if (staged.isEmpty()) throw new IOException("UnityPackage contains no resource entries");
        return staged;
    }

    private static Member member(TarArchiveEntry entry) throws IOException {
        if (entry.isSparse() || entry.isSymbolicLink() || entry.isLink() || (!entry.isFile() && !entry.isDirectory()))
            throw new IOException("UnityPackage cannot contain links, sparse entries or special files");
        String raw = entry.getName();
        if (entry.isDirectory() && (raw.equals("./") || raw.equals("."))) return null;
        validateMemberName(raw);
        String name = raw.startsWith("./") ? raw.substring(2) : raw;
        if (entry.isDirectory() && name.endsWith("/")) name = name.substring(0, name.length() - 1);
        String[] parts = name.split("/", -1);
        if (!GUID.matcher(parts[0]).matches() || (entry.isDirectory() ? parts.length != 1 : parts.length != 2 || !MEMBERS.contains(parts[1])))
            throw new IOException("Unsupported UnityPackage archive member: " + raw);
        if (entry.isDirectory() && entry.getSize() != 0) throw new IOException("Nonempty UnityPackage directory member");
        return new Member(parts[0], parts.length == 1 ? "" : parts[1], entry.isDirectory());
    }

    private static void validateMemberName(String raw) throws IOException {
        String name = raw.startsWith("./") ? raw.substring(2) : raw;
        if (name.endsWith("/")) name = name.substring(0, name.length() - 1);
        String[] parts = name.split("/", -1);
        if (name.length() > 128 || parts.length > 2 || !GUID.matcher(parts[0]).matches()
                || (parts.length == 2 && !MEMBERS.contains(parts[1])))
            throw new IOException("Unsafe or unsupported UnityPackage archive member: " + raw);
    }

    private static Map<String, UnityPackageEntry> restore(Map<String, Staged> resources, Path staging, Limits limits,
                                                          BooleanSupplier cancelled, List<String> warnings) throws IOException {
        var restored = new ArrayList<Restored>();
        var byPath = new HashSet<String>();
        var targets = new HashMap<String, Boolean>();
        var spelling = new HashMap<String, String>();
        for (var resource : resources.values()) {
            checkCancelled(cancelled);
            Path pathname = resource.files.get("pathname");
            if (pathname == null) throw new IOException("UnityPackage resource lacks pathname: " + resource.key);
            String text = decode(pathname, limits.maxMetadataBytes());
            List<String> lines = text.lines().filter(line -> !line.isBlank()).toList();
            if (lines.isEmpty()) throw new IOException("Empty UnityPackage pathname: " + resource.key);
            String path = projectPath(lines.get(0));
            if (lines.size() > 1) warnings.add("Ignored trailing pathname lines for " + path);
            if (!byPath.add(fold(path))) throw new IOException("Duplicate or case-conflicting UnityPackage asset path: " + path);
            Path meta = resource.files.get("asset.meta"), asset = resource.files.get("asset");
            String guid = resource.key.toLowerCase(Locale.ROOT);
            boolean folder = false;
            if (meta != null) {
                String metadata = decode(meta, limits.maxMetadataBytes());
                var matcher = META_GUID.matcher(metadata);
                if (!matcher.find()) throw new IOException("UnityPackage meta lacks a valid GUID: " + path);
                String actual = matcher.group(1).toLowerCase(Locale.ROOT);
                if (matcher.find()) throw new IOException("Duplicate UnityPackage meta GUID: " + path);
                if (!guid.equals(actual)) throw new IOException("UnityPackage archive key and meta GUID differ: " + path);
                folder = FOLDER.matcher(metadata).find();
            } else {
                warnings.add("Missing .meta; using archive GUID for " + path);
            }
            if (asset == null && !folder) throw new IOException("UnityPackage resource lacks asset bytes and folder metadata: " + path);
            if (asset != null && folder) throw new IOException("UnityPackage folder unexpectedly contains asset bytes: " + path);
            claim(path, folder, targets, spelling);
            if (meta != null) claim(path + ".meta", false, targets, spelling);
            restored.add(new Restored(resource.key, guid, path, asset, meta, resource.asset, folder));
        }
        Path project = Files.createDirectory(staging.resolve("project"));
        var entries = new LinkedHashMap<String, UnityPackageEntry>();
        for (var resource : restored) {
            checkCancelled(cancelled);
            Path target = project.resolve(resource.path()).normalize();
            if (!target.startsWith(project)) throw new IOException("UnityPackage target escapes its extraction");
            if (resource.directory()) Files.createDirectories(target);
            else {
                Files.createDirectories(target.getParent());
                Files.move(resource.sourceAsset(), target);
            }
            Path meta = null;
            if (resource.sourceMeta() != null) {
                meta = target.resolveSibling(target.getFileName() + ".meta");
                Files.createDirectories(meta.getParent());
                Files.move(resource.sourceMeta(), meta);
            }
            Check check = resource.check();
            var entry = new UnityPackageEntry(resource.key(), resource.guid(), resource.path(),
                    resource.directory() ? null : target, meta, check == null ? 0 : check.bytes(),
                    check == null ? "" : check.sha256(), resource.directory());
            entries.put(entry.guid(), entry);
        }
        return entries;
    }

    private static String projectPath(String value) throws IOException {
        if (value.isBlank() || value.length() > 1024 || value.startsWith("/") || value.indexOf('\\') >= 0 || value.indexOf(':') >= 0)
            throw new IOException("Unsafe UnityPackage project path: " + value);
        String[] parts = value.split("/", -1);
        if (parts.length > 32 || !PROJECT_ROOTS.contains(parts[0]))
            throw new IOException("UnityPackage path must be beneath Assets, Packages or ProjectSettings: " + value);
        for (String part : parts) {
            if (part.isBlank() || part.equals(".") || part.equals("..") || part.endsWith(".") || part.endsWith(" ")
                    || part.chars().anyMatch(c -> c < 32 || c == 127 || "<>\"|?*".indexOf(c) >= 0))
                throw new IOException("Unsafe UnityPackage project path component: " + value);
            String stem = part.split("\\.", 2)[0].toUpperCase(Locale.ROOT);
            if (stem.matches("CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|COM[1-9\u00b9\u00b2\u00b3]|LPT[1-9\u00b9\u00b2\u00b3]"))
                throw new IOException("Reserved UnityPackage project filename: " + value);
        }
        return value;
    }

    private static void claim(String path, boolean directory, Map<String, Boolean> targets,
                              Map<String, String> spelling) throws IOException {
        String prefix = "";
        String[] parts = path.split("/");
        for (int index = 0; index < parts.length; index++) {
            prefix = prefix.isEmpty() ? parts[index] : prefix + "/" + parts[index];
            String key = fold(prefix);
            String previous = spelling.putIfAbsent(key, prefix);
            if (previous != null && !previous.equals(prefix)) throw new IOException("Case/Unicode-conflicting UnityPackage path: " + path);
            boolean isDirectory = index < parts.length - 1 || directory;
            Boolean prior = targets.putIfAbsent(key, isDirectory);
            if (prior != null && (!prior || !isDirectory)) throw new IOException("UnityPackage file/directory or meta path collision: " + path);
        }
    }

    private static String fold(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }

    private static String decode(Path path, int maximum) throws IOException {
        try (var input = Files.newInputStream(path)) {
            byte[] bytes = input.readNBytes(maximum + 1);
            if (bytes.length > maximum) throw new IOException("UnityPackage metadata exceeds its size budget");
            String result = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            if (result.startsWith("\ufeff")) result = result.substring(1);
            if (result.indexOf('\0') >= 0) throw new IOException("NUL in UnityPackage metadata");
            return result;
        } catch (CharacterCodingException invalid) {
            throw new IOException("Invalid UTF-8 UnityPackage metadata: " + path.getFileName(), invalid);
        }
    }

    private static Check copy(InputStream input, OutputStream output, long expected, BooleanSupplier cancelled,
                               String member) throws IOException {
        MessageDigest digest = digest();
        byte[] buffer = new byte[BUFFER_BYTES];
        long bytes = 0;
        for (int count; (count = input.read(buffer)) != -1;) {
            checkCancelled(cancelled);
            if (count > expected - bytes) throw new IOException("UnityPackage member grew past its declared size: " + member);
            output.write(buffer, 0, count);
            digest.update(buffer, 0, count);
            bytes += count;
        }
        if (bytes != expected) throw new EOFException("Truncated UnityPackage member: " + member);
        return new Check(bytes, HexFormat.of().formatHex(digest.digest()));
    }

    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static void checkCancelled(BooleanSupplier cancelled) throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean())
            throw new InterruptedIOException("UnityPackage import cancelled");
    }

    private static final class LimitedInputStream extends FilterInputStream {
        private final BooleanSupplier cancelled;
        private final String budget;
        private long count, markedCount, limit;

        LimitedInputStream(InputStream input, long limit, BooleanSupplier cancelled, String budget) {
            super(input);
            this.limit = limit;
            this.cancelled = cancelled;
            this.budget = budget;
        }
        @Override public int read() throws IOException {
            checkCancelled(cancelled);
            int value = in.read();
            if (value >= 0) add(1);
            return value;
        }
        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            checkCancelled(cancelled);
            int actual = in.read(bytes, offset, (int) Math.min(length, limit - count + 1));
            if (actual > 0) add(actual);
            return actual;
        }
        private void add(long bytes) throws IOException {
            if (bytes > limit - count) throw new IOException("UnityPackage exceeds its " + budget + " size budget");
            count += bytes;
        }
        @Override public long skip(long bytes) throws IOException {
            if (bytes <= 0) return 0;
            byte[] buffer = new byte[(int) Math.min(BUFFER_BYTES, bytes)];
            long skipped = 0;
            while (skipped < bytes) {
                int next = read(buffer, 0, (int) Math.min(buffer.length, bytes - skipped));
                if (next < 0) break;
                skipped += next;
            }
            return skipped;
        }
        @Override public synchronized void mark(int readlimit) { in.mark(readlimit); markedCount = count; }
        @Override public synchronized void reset() throws IOException { in.reset(); count = markedCount; }
    }

    // Inspect extension headers with the library before it allocates PAX/long-name data or sparse tables.
    private static final class GuardedTarInputStream extends TarArchiveInputStream {
        private final Limits limits;
        private final BooleanSupplier cancelled;
        private int headers, endMarkers, depth;
        private TarArchiveEntry bufferedPaxEntry;
        private ByteArrayInputStream bufferedPax;

        GuardedTarInputStream(InputStream input, Limits limits, BooleanSupplier cancelled) {
            super(input, 512, 512, StandardCharsets.UTF_8.name());
            this.limits = limits;
            this.cancelled = cancelled;
        }
        @Override public TarArchiveEntry getNextEntry() throws IOException {
            if (++depth > 32) { depth--; throw new IOException("UnityPackage TAR extension headers are nested too deeply"); }
            try { return super.getNextEntry(); }
            finally { depth--; }
        }
        @Override protected byte[] getLongNameData() throws IOException {
            byte[] bytes = super.getLongNameData();
            if (bytes != null) validateMemberName(utf8(bytes));
            return bytes;
        }
        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            TarArchiveEntry entry = getCurrentEntry();
            if (entry != null && (entry.isPaxHeader() || entry.isGlobalPaxHeader())) {
                if (bufferedPaxEntry != entry) {
                    if (entry.getSize() > limits.maxMetadataBytes()) throw new IOException("UnityPackage PAX metadata exceeds its size budget");
                    byte[] metadata = new byte[(int) entry.getSize()];
                    int cursor = 0;
                    while (cursor < metadata.length) {
                        int count = super.read(metadata, cursor, metadata.length - cursor);
                        if (count < 0) throw new EOFException("Truncated UnityPackage PAX metadata");
                        cursor += count;
                    }
                    validatePax(metadata);
                    bufferedPaxEntry = entry;
                    bufferedPax = new ByteArrayInputStream(metadata);
                }
                return bufferedPax.read(bytes, offset, length);
            }
            bufferedPax = null;
            bufferedPaxEntry = null;
            return super.read(bytes, offset, length);
        }
        private static String utf8(byte[] bytes) throws IOException {
            try {
                return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            } catch (CharacterCodingException invalid) {
                throw new IOException("Invalid UTF-8 UnityPackage TAR extension metadata", invalid);
            }
        }
        private static void validatePax(byte[] metadata) throws IOException {
            // Apache consumes PAX path fields through setName(), which can strip absolute-path prefixes.
            // Validate their original bounded records before giving them to the library's PAX parser.
            for (int start = 0; start < metadata.length;) {
                int at = start;
                long size = 0;
                while (at < metadata.length && metadata[at] >= '0' && metadata[at] <= '9') {
                    size = size * 10 + metadata[at++] - '0';
                    if (size > metadata.length) throw new IOException("Invalid UnityPackage PAX record length");
                }
                if (at == start || at >= metadata.length || metadata[at++] != ' ' || size <= at - start
                        || size > metadata.length - start || metadata[start + (int) size - 1] != '\n')
                    throw new IOException("Invalid UnityPackage PAX record");
                String field = utf8(java.util.Arrays.copyOfRange(metadata, at, start + (int) size - 1));
                int equals = field.indexOf('=');
                if (equals < 1 || field.indexOf('\0') >= 0) throw new IOException("Invalid UnityPackage PAX field");
                String key = field.substring(0, equals);
                if (key.equals("path")) validateMemberName(field.substring(equals + 1));
                if (key.equals("linkpath") || key.startsWith("GNU.sparse") || key.equals("SCHILY.realsize"))
                    throw new IOException("UnityPackage cannot contain link or sparse PAX metadata");
                start += (int) size;
            }
        }
        @Override protected byte[] readRecord() throws IOException {
            checkCancelled(cancelled);
            byte[] record = super.readRecord();
            if (record == null) throw new EOFException("Truncated UnityPackage TAR end marker");
            boolean zero = true;
            for (byte value : record) if (value != 0) { zero = false; break; }
            if (zero) { endMarkers++; return record; }
            if (endMarkers != 0) throw new IOException("Data after UnityPackage TAR end marker");
            if (++headers > limits.maxEntries()) throw new IOException("UnityPackage exceeds its archive member count budget");
            TarArchiveEntry entry;
            try { entry = new TarArchiveEntry(record); }
            catch (IllegalArgumentException invalid) { throw new IOException("Invalid UnityPackage TAR header", invalid); }
            if (!entry.isCheckSumOK()) throw new IOException("UnityPackage TAR header checksum mismatch");
            boolean extension = entry.isPaxHeader() || entry.isGlobalPaxHeader() || entry.isGNULongNameEntry() || entry.isGNULongLinkEntry();
            if (entry.isSparse() || entry.isGNULongLinkEntry() || (!extension && !entry.isFile() && !entry.isDirectory()))
                throw new IOException("UnityPackage cannot contain links, sparse entries or special files");
            long maximum = extension ? limits.maxMetadataBytes() : limits.maxMemberBytes();
            if (entry.getSize() < 0 || entry.getSize() > maximum)
                throw new IOException("UnityPackage TAR header exceeds its member/metadata size budget");
            return record;
        }
    }
}
