package cn.minerealms.rigworks.unity.importing;

import cn.minerealms.rigworks.character.importing.AvatarImportControl;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Set;

/** Standalone offline inspector: no Minecraft, Unity Editor, SDK or native model loader is initialized. */
public final class UnityImportCli {
    private UnityImportCli() {}

    public static void main(String[] args) throws IOException {
        var values = new LinkedHashMap<String, String>();
        Set<String> supported = Set.of("--package", "--report", "--staging", "--extract", "--candidate", "--yaml-nodes");
        for (int index = 0; index < args.length; index += 2) {
            if (!supported.contains(args[index]) || index + 1 >= args.length || values.putIfAbsent(args[index], args[index + 1]) != null)
                throw new IllegalArgumentException("Usage: --package source.unitypackage --report report.json [--extract new-directory] [--candidate index] [--staging directory]");
        }
        if (!values.containsKey("--package") || !values.containsKey("--report"))
            throw new IllegalArgumentException("Both --package and --report are required");
        Path report = Path.of(values.get("--report")).toAbsolutePath().normalize();
        Path staging = values.containsKey("--staging") ? Path.of(values.get("--staging")) : report.getParent().resolve(".unity-staging");
        var control = new AvatarImportControl();
        var options = UnityImportOptions.defaults();
        if (values.containsKey("--yaml-nodes")) {
            var limits = options.graph();
            options = new UnityImportOptions(options.archive(), new cn.minerealms.rigworks.unity.graph.UnityAssetGraph.Limits(
                    limits.maxFileBytes(), limits.maxTotalBytes(), limits.maxDocuments(), limits.maxDepth(),
                    Integer.parseInt(values.get("--yaml-nodes")), limits.maxReferences(), limits.maxDiagnostics()));
        }
        try (var inspection = UnityImportService.inspect(Path.of(values.get("--package")), staging, options, control)) {
            var graph = inspection.graph();
            var selected = values.containsKey("--candidate") ? graph.candidates().get(Integer.parseInt(values.get("--candidate"))) : null;
            if (values.containsKey("--extract")) inspection.copyProject(Path.of(values.get("--extract")), control);
            inspection.writeReport(report, selected, control);
            System.out.println("Unity inspection: assets=" + graph.entries().size() + " references=" + graph.references().size()
                    + " candidates=" + graph.candidates().size() + " diagnostics=" + graph.diagnostics().size());
            for (int index = 0; index < Math.min(20, graph.candidates().size()); index++) {
                var candidate = graph.candidates().get(index);
                System.out.println("  [" + index + "] " + candidate.rootName() + " | " + candidate.assetPath()
                        + " | dependencies=" + (candidate.dependenciesComplete() ? "resolved" : "incomplete")
                        + " | worker=" + candidate.needsUnityWorker());
            }
            System.out.println("Report: " + report);
            if (graph.hasErrors()) throw new IOException("Unity inspection contains resource errors; see the written report");
        }
    }
}
