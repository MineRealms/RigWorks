package cn.minerealms.rigworks.unity.importing;

import cn.minerealms.assimploader.AssimpLoader;
import cn.minerealms.rigworks.character.importing.AvatarImportControl;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Set;

/** The same source converter used by the in-game import page, without a Minecraft window. */
public final class UnityConvertCli {
    private UnityConvertCli() {}
    public static void main(String[] args) throws IOException {
        var values = new LinkedHashMap<String, String>();
        Set<String> supported = Set.of("--package", "--output", "--candidate", "--height", "--yaml-nodes", "--mode");
        for (int i = 0; i < args.length; i += 2)
            if (i + 1 >= args.length || !supported.contains(args[i]) || values.putIfAbsent(args[i], args[i + 1]) != null)
                throw new IllegalArgumentException("Usage: --package source.unitypackage --output avatar.rig.zip [--candidate index] [--height 1.85]");
        if (!values.containsKey("--package") || !values.containsKey("--output"))
            throw new IllegalArgumentException("Source package and new output ZIP are required");
        var control = new AvatarImportControl();
        Path source = Path.of(values.get("--package")), output = Path.of(values.get("--output")).toAbsolutePath();
        var options = UnityImportOptions.defaults();
        if (values.containsKey("--yaml-nodes")) {
            var limit = options.graph();
            options = new UnityImportOptions(options.archive(), new cn.minerealms.rigworks.unity.graph.UnityAssetGraph.Limits(
                    limit.maxFileBytes(), limit.maxTotalBytes(), limit.maxDocuments(), limit.maxDepth(),
                    Integer.parseInt(values.get("--yaml-nodes")), limit.maxReferences(), limit.maxDiagnostics()));
        }
        try (var inspection = UnityImportService.inspect(source, output.getParent().resolve(".unity-staging"), options, control)) {
            int index = Integer.parseInt(values.getOrDefault("--candidate", "0"));
            if (index < 0 || index >= inspection.graph().candidates().size()) throw new IOException("Choose an indexed avatar candidate; count=" + inspection.graph().candidates().size());
            var result = UnityAvatarConverter.convert(inspection.graph(), inspection.graph().candidates().get(index),
                    output, Double.parseDouble(values.getOrDefault("--height", "1.85")),
                    mode(values.getOrDefault("--mode", "prefab")), control);
            System.out.println("Converted avatar: " + result.archive() + " nodes=" + result.nodes() + " primitives=" + result.primitives());
            System.out.println("Model SHA-256: " + result.modelSha256());
            result.warnings().forEach(warning -> System.out.println("  " + warning));
            System.out.println("Offline conversion passed. Minecraft rendering, actions and equipment remain unverified.");
        } catch (IOException | RuntimeException failure) {
            AssimpLoader.LOGGER.error("Unity source conversion failed source={} output={} stage={}", source, output, control.progress().stage(), failure);
            throw failure;
        }
    }
    private static boolean mode(String value) {
        return switch (value) { case "prefab" -> false; case "fbx" -> true;
            default -> throw new IllegalArgumentException("Unity conversion mode must be prefab or fbx"); };
    }
}
