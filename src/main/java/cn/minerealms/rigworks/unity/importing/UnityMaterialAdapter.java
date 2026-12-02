package cn.minerealms.rigworks.unity.importing;

import cn.minerealms.rigworks.unity.graph.UnityAssetGraph;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Converts serialized material inputs; textures remain on disk until the scene writer consumes them. */
public final class UnityMaterialAdapter {
    public enum Family { STANDARD, URP, LILTOON, POIYOMI, UNKNOWN }
    public enum Alpha { OPAQUE, MASK, BLEND }
    public record Color(float r, float g, float b, float a) {}
    public record Texture(Path path, String guid, float scaleX, float scaleY, float offsetX, float offsetY,
                          int channel, boolean invert, boolean srgb, float gain, float bias) {
        public Texture(Path path, String guid, float scaleX, float scaleY, float offsetX, float offsetY,
                       int channel, boolean invert, boolean srgb) {
            this(path, guid, scaleX, scaleY, offsetX, offsetY, channel, invert, srgb, 1, 0);
        }
        public Texture {
            java.util.Objects.requireNonNull(path); java.util.Objects.requireNonNull(guid);
            if (channel < 0 || channel > 3 || !Float.isFinite(gain) || !Float.isFinite(bias))
                throw new IllegalArgumentException("Invalid material texture channel conversion");
        }
        Texture remap(float gain, float bias) {
            return new Texture(path, guid, scaleX, scaleY, offsetX, offsetY, channel, invert, srgb, gain, bias);
        }
    }
    public record Material(String name, Family family, Color baseColor, Color emission, float metallic,
                           float roughness, Alpha alpha, float cutoff, boolean doubleSided,
                           Map<String, Texture> textures, List<String> warnings) {
        public Material {
            textures = Collections.unmodifiableMap(new LinkedHashMap<>(textures)); warnings = List.copyOf(warnings);
        }
    }

    private UnityMaterialAdapter() {}

    public static Material read(UnityAssetGraph graph, UnityAssetGraph.Asset asset, long fileId) throws IOException {
        if (asset.kind() != UnityAssetGraph.Kind.MATERIAL) throw new IOException("Expected material: " + asset.entry().assetPath());
        var object = asset.objects().get(fileId);
        if (object == null || object.classId() != 21) throw new IOException("Missing material object " + asset.entry().assetPath() + ":" + fileId);
        try {
            var fields = object.fields();
            if (referenceId(fields.get("m_Parent")) != 0)
                throw new IllegalArgumentException("Material variants require parent-property resolution");
            var saved = map(fields.get("m_SavedProperties"), "m_SavedProperties");
            var floats = properties(saved.get("m_Floats")); floats.putAll(properties(saved.get("m_Ints")));
            var colors = properties(saved.get("m_Colors")); var environments = properties(saved.get("m_TexEnvs"));
            var warnings = new ArrayList<String>();
            String shader = shaderIdentity(graph, fields.get("m_Shader"));
            Family family = family(shader);
            if (family == Family.UNKNOWN) warnings.add("UNSUPPORTED_SHADER: " + shader + "; using saved base material inputs");
            if (family == Family.LILTOON || family == Family.POIYOMI)
                warnings.add("APPROXIMATE_SHADER: " + family + "; toon, MatCap, outline and shader-specific effects require adapters");
            boolean urp = family == Family.URP || family == Family.UNKNOWN && environments.containsKey("_BaseMap");
            Color base = color(colors.getOrDefault(urp ? "_BaseColor" : "_Color",
                    colors.get(urp ? "_Color" : "_BaseColor")), new Color(1, 1, 1, 1), false);
            Color emission = color(colors.get("_EmissionColor"), new Color(0, 0, 0, 1), true);
            float metallic = unit(number(floats.get("_Metallic"), 0));
            float smoothness = unit(number(floats.getOrDefault(urp ? "_Smoothness" : "_Glossiness",
                    floats.get(urp ? "_Glossiness" : "_Smoothness")), .5f));
            var textures = new LinkedHashMap<String, Texture>();
            texture(graph, environments, textures, "albedo", urp ? List.of("_BaseMap", "_MainTex") : List.of("_MainTex", "_BaseMap"), 0, false, true, warnings);
            texture(graph, environments, textures, "normal", List.of("_BumpMap"), 0, false, false, warnings);
            texture(graph, environments, textures, "metallic", List.of("_MetallicGlossMap"), 0, false, false, warnings);
            texture(graph, environments, textures, "roughness", List.of("_MetallicGlossMap"), 3, true, false, warnings);
            texture(graph, environments, textures, "occlusion", List.of("_OcclusionMap"), 1, false, false, warnings);
            texture(graph, environments, textures, "emissive", List.of("_EmissionMap"), 0, false, true, warnings);
            if (number(floats.get("_SmoothnessTextureChannel"), 0) == 1) {
                textures.remove("roughness");
                texture(graph, environments, textures, "roughness", urp ? List.of("_BaseMap", "_MainTex") : List.of("_MainTex", "_BaseMap"),
                        3, true, false, warnings);
            }
            float mapSmoothness = unit(number(floats.get(urp ? "_Smoothness" : "_GlossMapScale"), urp ? .5f : 1));
            textures.computeIfPresent("roughness", (slot, texture) -> texture.remap(mapSmoothness, 1 - mapSmoothness));
            float aoStrength = unit(number(floats.get("_OcclusionStrength"), 1));
            textures.computeIfPresent("occlusion", (slot, texture) -> texture.remap(aoStrength, 1 - aoStrength));
            if (textures.containsKey("normal") && number(floats.get("_BumpScale"), 1) != 1)
                warnings.add("APPROXIMATE_NORMAL_STRENGTH: " + number(floats.get("_BumpScale"), 1) + "; unit strength used");
            if ((family == Family.STANDARD || family == Family.URP) && fields.get("m_ValidKeywords") instanceof List<?> keywords
                    && !keywords.contains("_EMISSION") && !String.valueOf(fields.getOrDefault("m_ShaderKeywords", "")).contains("_EMISSION")) {
                emission = new Color(0, 0, 0, 1); textures.remove("emissive");
            }
            boolean cutout = number(floats.get("_AlphaClip"), 0) > .5f;
            boolean blend = number(floats.get("_Surface"), 0) > .5f;
            float mode = number(floats.get("_Mode"), 0); cutout |= mode == 1; blend |= mode == 2 || mode == 3;
            if (family == Family.LILTOON) {
                float renderingMode = number(floats.get("_RenderingMode"), 0); cutout |= renderingMode == 1; blend |= renderingMode >= 2;
                cutout |= shader.toLowerCase(Locale.ROOT).contains("cutout");
                blend |= shader.toLowerCase(Locale.ROOT).contains("transparent");
            }
            Object keywords = fields.get("m_ValidKeywords");
            if (keywords instanceof List<?> list) { cutout |= list.contains("_ALPHATEST_ON"); blend |= list.contains("_SURFACE_TYPE_TRANSPARENT"); }
            var legacyKeywords = List.of(String.valueOf(fields.getOrDefault("m_ShaderKeywords", "")).trim().split("\\s+"));
            cutout |= legacyKeywords.contains("_ALPHATEST_ON");
            blend |= legacyKeywords.contains("_ALPHABLEND_ON") || legacyKeywords.contains("_ALPHAPREMULTIPLY_ON");
            Alpha alpha = cutout ? Alpha.MASK : blend ? Alpha.BLEND : Alpha.OPAQUE;
            return new Material(String.valueOf(fields.getOrDefault("m_Name", asset.entry().assetPath())), family,
                    base, emission, metallic, 1 - smoothness, alpha, unit(number(floats.get("_Cutoff"), .5f)),
                    number(floats.get("_Cull"), 2) == 0, textures, warnings);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid Unity material asset=" + asset.entry().assetPath() + " fileID=" + fileId + ": " + invalid.getMessage(), invalid);
        }
    }

    private static String shaderIdentity(UnityAssetGraph graph, Object value) {
        if (value instanceof Map<?, ?> reference) {
            String guid = String.valueOf(reference.getOrDefault("guid", null)).toLowerCase(Locale.ROOT);
            var shader = graph.entries().get(guid);
            if (shader != null) return shader.entry().assetPath();
            if (referenceId(reference) == 46 && (guid.equals("null") || guid.matches("0+")
                    || guid.equals("0000000000000000f000000000000000"))) return "Standard";
            return guid + ":" + referenceId(reference);
        }
        return "missing";
    }
    private static Family family(String shader) {
        String value = shader.toLowerCase(Locale.ROOT);
        if (value.contains("liltoon")) return Family.LILTOON;
        if (value.contains("poiyomi") || value.contains(".poiyomi")) return Family.POIYOMI;
        if (value.contains("universal") || value.contains("urp")) return Family.URP;
        if (value.equals("standard") || value.endsWith("/standard.shader")) return Family.STANDARD;
        return Family.UNKNOWN;
    }
    private static void texture(UnityAssetGraph graph, Map<String, Object> environments, Map<String, Texture> target,
                                String slot, List<String> properties, int channel, boolean invert, boolean srgb, List<String> warnings) {
        for (String property : properties) {
            Object input = environments.get(property);
            if (input == null) continue;
            var environment = map(input, property); Object referenceValue = environment.get("m_Texture");
            if (referenceId(referenceValue) == 0) continue;
            var reference = map(referenceValue, property + ".m_Texture");
            String guid = String.valueOf(reference.get("guid")).toLowerCase(Locale.ROOT);
            var asset = graph.entries().get(guid);
            if (asset == null || asset.kind() != UnityAssetGraph.Kind.TEXTURE || asset.entry().asset() == null) {
                warnings.add("MISSING_TEXTURE: " + property + " guid=" + guid); continue;
            }
            var scale = environment.containsKey("m_Scale") ? map(environment.get("m_Scale"), "m_Scale") : Map.of();
            var offset = environment.containsKey("m_Offset") ? map(environment.get("m_Offset"), "m_Offset") : Map.of();
            target.put(slot, new Texture(asset.entry().asset(), guid, number(scale.get("x"), 1), number(scale.get("y"), 1),
                    number(offset.get("x"), 0), number(offset.get("y"), 0), channel, invert, srgb));
            return;
        }
    }
    private static Map<String, Object> properties(Object value) {
        var result = new LinkedHashMap<String, Object>();
        if (value == null) return result;
        if (!(value instanceof List<?> list)) throw new IllegalArgumentException("Expected material property array");
        for (Object item : list) {
            var entry = map(item, "material property");
            if (entry.size() != 1) throw new IllegalArgumentException("Expected one name per material property");
            var property = entry.entrySet().iterator().next();
            if (!(property.getKey() instanceof String key) || result.putIfAbsent(key, property.getValue()) != null)
                throw new IllegalArgumentException("Duplicate or invalid material property " + property.getKey());
        }
        return result;
    }
    private static Color color(Object value, Color fallback, boolean hdr) {
        if (value == null) return fallback;
        var map = map(value, "color");
        float r = number(map.get("r"), fallback.r()), g = number(map.get("g"), fallback.g()), b = number(map.get("b"), fallback.b());
        if (r < 0 || g < 0 || b < 0 || r > (hdr ? 65504 : 1) || g > (hdr ? 65504 : 1) || b > (hdr ? 65504 : 1))
            throw new IllegalArgumentException("Unsupported material color range");
        return new Color(r, g, b, unit(number(map.get("a"), fallback.a())));
    }
    private static Map<?, ?> map(Object value, String field) {
        if (!(value instanceof Map<?, ?> map)) throw new IllegalArgumentException("Expected object " + field);
        return map;
    }
    private static long referenceId(Object value) {
        if (!(value instanceof Map<?, ?> map) || !map.containsKey("fileID")) return 0;
        try { return Long.parseLong(String.valueOf(map.get("fileID"))); }
        catch (NumberFormatException invalid) { throw new IllegalArgumentException("Invalid material reference fileID"); }
    }
    private static float number(Object value, float fallback) {
        if (value == null) return fallback;
        float result;
        try { result = value instanceof Number number ? number.floatValue() : Float.parseFloat((String) value); }
        catch (RuntimeException invalid) { throw new IllegalArgumentException("Expected numeric material property"); }
        if (!Float.isFinite(result)) throw new IllegalArgumentException("Non-finite material property");
        return result;
    }
    private static float unit(float value) {
        if (value < 0 || value > 1) throw new IllegalArgumentException("Material property outside [0,1]");
        return value;
    }
}
