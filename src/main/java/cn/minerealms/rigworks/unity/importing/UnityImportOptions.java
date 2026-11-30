package cn.minerealms.rigworks.unity.importing;

import cn.minerealms.rigworks.unity.archive.UnityPackageReader;
import cn.minerealms.rigworks.unity.graph.UnityAssetGraph;

import java.util.Objects;

/** Per-job snapshot; changing configuration cannot alter an in-flight import's limits. */
public record UnityImportOptions(UnityPackageReader.Limits archive, UnityAssetGraph.Limits graph) {
    public UnityImportOptions {
        Objects.requireNonNull(archive);
        Objects.requireNonNull(graph);
    }

    public static UnityImportOptions defaults() {
        return new UnityImportOptions(UnityPackageReader.Limits.defaults(), UnityAssetGraph.Limits.defaults());
    }
}
