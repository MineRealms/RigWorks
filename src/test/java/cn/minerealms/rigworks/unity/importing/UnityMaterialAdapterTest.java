package cn.minerealms.rigworks.unity.importing;

import cn.minerealms.rigworks.unity.archive.UnityPackageEntry;
import cn.minerealms.rigworks.unity.graph.UnityAssetGraph;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class UnityMaterialAdapterTest {
    private static final String MAT = "ab".repeat(16), TEX = "cd".repeat(16), SHADER = "ef".repeat(16);
    @TempDir Path temporary;

    @Test void readsSerializedUrpInputsAndRetainsPackedChannelAndUvSemantics() throws Exception {
        var graph = graph("Assets/Universal Render Pipeline/Lit.shader", """
                  m_TexEnvs:
                  - _BaseMap:
                      m_Texture: {fileID: 2800000, guid: %s, type: 3}
                      m_Scale: {x: 2, y: 3}
                      m_Offset: {x: 0.25, y: -0.5}
                  - _MetallicGlossMap:
                      m_Texture: {fileID: 2800000, guid: %s, type: 3}
                  m_Floats:
                  - _Metallic: 0.7
                  - _Smoothness: 0.8
                  - _AlphaClip: 1
                  - _Cutoff: 0.4
                  - _Cull: 0
                  m_Colors:
                  - _BaseColor: {r: 0.1, g: 0.2, b: 0.3, a: 0.9}
                  - _EmissionColor: {r: 3, g: 2, b: 1, a: 1}
                """.formatted(TEX, TEX));
        var material = UnityMaterialAdapter.read(graph, graph.entries().get(MAT), 2100000);
        assertEquals(UnityMaterialAdapter.Family.URP, material.family());
        assertEquals(new UnityMaterialAdapter.Color(.1f, .2f, .3f, .9f), material.baseColor());
        assertEquals(.2f, material.roughness(), 1e-6); assertEquals(.7f, material.metallic());
        assertEquals(3, material.emission().r()); assertEquals(UnityMaterialAdapter.Alpha.MASK, material.alpha());
        assertEquals(.4f, material.cutoff()); assertTrue(material.doubleSided());
        var albedo = material.textures().get("albedo");
        assertTrue(albedo.srgb()); assertEquals(2, albedo.scaleX()); assertEquals(-.5f, albedo.offsetY());
        var roughness = material.textures().get("roughness");
        assertEquals(3, roughness.channel()); assertTrue(roughness.invert()); assertFalse(roughness.srgb());
        assertEquals(.8f, roughness.gain()); assertEquals(.2f, roughness.bias(), 1e-6f);
        assertEquals(0, material.textures().get("metallic").channel()); assertTrue(material.warnings().isEmpty());
    }

    @Test void unknownShaderAndMissingTextureAreExplicitDiagnostics() throws Exception {
        var graph = graph("Assets/Custom/Fire.shader", """
                  m_TexEnvs:
                  - _MainTex:
                      m_Texture: {fileID: 2800000, guid: 11111111111111111111111111111111, type: 3}
                  m_Floats: []
                  m_Colors: []
                """);
        var material = UnityMaterialAdapter.read(graph, graph.entries().get(MAT), 2100000);
        assertTrue(material.textures().isEmpty());
        assertEquals(2, material.warnings().size());
        assertTrue(material.warnings().get(0).startsWith("UNSUPPORTED_SHADER"));
        assertTrue(material.warnings().get(1).startsWith("MISSING_TEXTURE"));
    }

    @Test void missingShaderStillConvertsSavedBaseMapColorAndSmoothness() throws Exception {
        var graph = graph("Assets/Missing/Custom.shader", """
                  m_TexEnvs:
                  - _BaseMap:
                      m_Texture: {fileID: 2800000, guid: %s, type: 3}
                  m_Floats:
                  - _Smoothness: 0.9
                  m_Colors:
                  - _BaseColor: {r: 0.2, g: 0.4, b: 0.6, a: 1}
                """.formatted(TEX));
        var material = UnityMaterialAdapter.read(graph, graph.entries().get(MAT), 2100000);
        assertEquals(UnityMaterialAdapter.Family.UNKNOWN, material.family());
        assertEquals(new UnityMaterialAdapter.Color(.2f,.4f,.6f,1), material.baseColor());
        assertEquals(.1f, material.roughness(), 1e-6);
        assertEquals(TEX, material.textures().get("albedo").guid());
        assertTrue(material.warnings().get(0).startsWith("UNSUPPORTED_SHADER"));
    }

    @Test void toonShaderSavedModeAndCutoutShaderIdentityKeepCoverage() throws Exception {
        for (String shader : java.util.List.of("Assets/Poiyomi/Toon.shader", "Assets/lilToon/lilToonCutout.shader")) {
            var graph = graph(shader, """
                      m_Floats:
                      - _Mode: 1
                      - _Cutoff: 0.3
                    """);
            var material = UnityMaterialAdapter.read(graph, graph.entries().get(MAT), 2100000);
            assertEquals(UnityMaterialAdapter.Alpha.MASK, material.alpha());
            assertEquals(.3f, material.cutoff());
        }
    }

    @Test void duplicatePropertiesFailBeforeTheyCanChangeTheImportedAppearance() throws Exception {
        var graph = graph("Assets/lilToon/lilToon.shader", """
                  m_Floats:
                  - _Cutoff: 0.1
                  - _Cutoff: 0.9
                """);
        var error = assertThrows(java.io.IOException.class,
                () -> UnityMaterialAdapter.read(graph, graph.entries().get(MAT), 2100000));
        assertTrue(error.getMessage().contains("Assets/Avatar.mat"));
        assertTrue(error.getMessage().contains("Duplicate"));
    }

    private UnityAssetGraph graph(String shaderPath, String properties) throws Exception {
        var entries = new LinkedHashMap<String, UnityPackageEntry>();
        Path material = temporary.resolve("material-" + System.nanoTime() + ".mat");
        Files.writeString(material, "%YAML 1.1\n%TAG !u! tag:unity3d.com,2011:\n--- !u!21 &2100000\nMaterial:\n"
                + "  m_Name: Avatar\n  m_Shader: {fileID: 4800000, guid: " + SHADER + ", type: 3}\n"
                + "  m_SavedProperties:\n" + properties.indent(2));
        entries.put(MAT, entry(MAT, "Assets/Avatar.mat", material));
        Path texture = temporary.resolve("texture.png"); Files.write(texture, new byte[]{1});
        entries.put(TEX, entry(TEX, "Assets/Texture.png", texture));
        entries.put(SHADER, entry(SHADER, shaderPath, null));
        return UnityAssetGraph.analyze(entries, UnityAssetGraph.Limits.defaults(), () -> false);
    }
    private static UnityPackageEntry entry(String guid, String path, Path file) throws Exception {
        return new UnityPackageEntry(guid, guid, path, file, null, file == null ? 0 : Files.size(file), "", false);
    }
}
