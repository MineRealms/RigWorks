package cn.minerealms.rigworks.unity.archive;

import java.nio.file.Path;

/** File metadata only; asset and meta payloads stay on disk for the archive's lifetime. */
public record UnityPackageEntry(String archiveKey, String guid, String assetPath, Path asset, Path meta,
                                long bytes, String sha256, boolean directory) {
}
