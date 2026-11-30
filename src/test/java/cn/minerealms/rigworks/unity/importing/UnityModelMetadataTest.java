package cn.minerealms.rigworks.unity.importing;

import cn.minerealms.rigworks.unity.archive.UnityPackageEntry;
import cn.minerealms.rigworks.unity.graph.UnityAssetGraph;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class UnityModelMetadataTest {
    @Test void readsActualNestedImporterLayoutAndExactHumanoidNames() throws Exception {
        var metadata = UnityModelMetadata.read(asset(Map.of("meshes", Map.of("globalScale", "1.3", "useFileScale", "1",
                        "bakeAxisConversion", "0"), "animations", Map.of("optimizeGameObjects", "1"), "animationType", "3",
                "humanDescription", Map.of("human", List.of(Map.of("humanName", "Hips", "boneName", "Bip001 Pelvis"),
                        Map.of("humanName", "LeftLowerArm", "boneName", "Left elbow"))))));
        assertEquals(1.3, metadata.globalScale()); assertTrue(metadata.useFileScale());
        assertFalse(metadata.bakeAxisConversion()); assertTrue(metadata.optimizeGameObjects());
        assertEquals(3, metadata.animationType());
        assertEquals(Map.of("Hips", "Bip001 Pelvis", "LeftLowerArm", "Left elbow"), metadata.humanBones());
        assertThrows(UnsupportedOperationException.class, () -> metadata.humanBones().clear());
    }

    @Test void defaultsDoNotInventAHumanoidMapping() throws Exception {
        var metadata = UnityModelMetadata.read(asset(Map.of()));
        assertEquals(1, metadata.globalScale()); assertTrue(metadata.useFileScale());
        assertEquals(2, metadata.animationType()); assertTrue(metadata.humanBones().isEmpty());
    }

    @Test void duplicateRolesAndMalformedNumericSettingsHaveAssetContext() {
        for (Map<String, Object> importer : List.<Map<String, Object>>of(
                Map.of("meshes", Map.of("globalScale", "NaN")),
                Map.of("meshes", Map.of("globalScale", "0")),
                Map.of("meshes", Map.of("useFileScale", "2")),
                Map.of("animationType", "1.5"),
                Map.of("animationType", "4"),
                Map.of("humanDescription", Map.of("human", List.of(Map.of("humanName", "Hips", "boneName", "A"),
                        Map.of("humanName", "Hips", "boneName", "B")))))) {
            var error = assertThrows(IOException.class, () -> UnityModelMetadata.read(asset(importer)));
            assertTrue(error.getMessage().contains("Assets/Avatar.fbx"), error.getMessage());
        }
    }

    private static UnityAssetGraph.Asset asset(Map<String, Object> importer) {
        var entry = new UnityPackageEntry("ab".repeat(16), "ab".repeat(16), "Assets/Avatar.fbx", null, null, 0, "", false);
        return new UnityAssetGraph.Asset(entry, UnityAssetGraph.Kind.MODEL, UnityAssetGraph.Encoding.SOURCE_OR_BINARY,
                Map.of(), Map.of("ModelImporter", importer));
    }
}
