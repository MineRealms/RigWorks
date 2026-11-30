package cn.minerealms.rigworks.unity.importing;

import cn.minerealms.assimploader.model.AssimpScene;
import cn.minerealms.rigworks.character.core.CharacterVisualConfig;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Validates the pinned Editor producer before handing calibration to the shared author. */
public final class UnityWorkerAvatarAuthor {
    public record Result(CharacterVisualConfig visual, JsonObject provenance) {
        public Result { Objects.requireNonNull(visual); provenance = Objects.requireNonNull(provenance).deepCopy(); }
        @Override public JsonObject provenance() { return provenance.deepCopy(); }
    }

    private UnityWorkerAvatarAuthor() {}

    public static Result author(AssimpScene scene, JsonObject report, String modelResource, String modelHash) {
        Objects.requireNonNull(report, "Unity worker report");
        validateReport(report, modelHash);
        var roles = new LinkedHashMap<String, String>();
        var bindings = object(report, "humanoid");
        if (bindings.size() != 21) throw invalid("Expected all 21 Humanoid roles, without additional roles");
        bindings.entrySet().forEach(entry -> roles.put(entry.getKey(), text(object(bindings, entry.getKey()), "node")));
        var result = UnityAvatarAuthor.author(scene, roles, modelResource, modelHash,
                number(object(report, "normalization"), "targetHeight"));
        var provenance = result.provenance();
        provenance.addProperty("workerVersion", text(report, "workerVersion"));
        return new Result(result.visual(), provenance);
    }

    private static void validateReport(JsonObject report, String modelHash) {
        if (!"rigworks.unity-source".equals(text(report, "format")) || number(report, "version") != 1)
            throw invalid("Unsupported Unity worker report");
        if (!"0.2.0".equals(text(report, "workerVersion"))
                || !"UnityGLTF".equals(text(object(report, "exporter"), "name"))
                || !"2.25.1".equals(text(object(report, "exporter"), "version")))
            throw invalid("Unsupported worker/exporter version; coordinate conversion must be reviewed");
        for (var expected : Map.of("coordinates", "gltf_2_right_handed", "units", "source_unity_units",
                "sourceLocalForward", "+Z_before_exporter_conversion", "neutralRotationSpace", "gltf_current_local_xyzw").entrySet())
            if (!expected.getValue().equals(text(report, expected.getKey()))) throw invalid("Unsupported " + expected.getKey());
        if (!bool(report, "rootTranslationRemoved") || !bool(report, "targetHeightApplied"))
            throw invalid("Worker model must have its root translation removed and target height applied");
        if (modelHash == null || !modelHash.matches("[a-f0-9]{64}") || !modelHash.equals(text(report, "modelSha256")))
            throw invalid("Worker report does not match the model SHA-256");
        var normalization = object(report, "normalization");
        double target = number(normalization, "targetHeight"), source = number(normalization, "sourceHeight"),
                scale = number(normalization, "uniformScale");
        number(normalization, "feetOffset");
        if (target < .001 || target > 100 || source <= 1e-6 || scale <= 1e-6
                || Math.abs(source * scale - target) > 2e-4 * target
                || !"export_copy_before_handedness_conversion".equals(text(normalization, "space")))
            throw invalid("Invalid normalized Unity worker dimensions");
    }

    private static JsonObject object(JsonObject value, String field) {
        JsonElement element = value.get(field);
        if (element == null || !element.isJsonObject()) throw invalid("Expected object: " + field);
        return element.getAsJsonObject();
    }
    private static String text(JsonObject value, String field) {
        JsonElement element = value.get(field);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString() || element.getAsString().isBlank())
            throw invalid("Expected nonempty text: " + field);
        return element.getAsString();
    }
    private static double number(JsonObject value, String field) {
        JsonElement element = value.get(field);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()
                || !Double.isFinite(element.getAsDouble())) throw invalid("Expected finite number: " + field);
        return element.getAsDouble();
    }
    private static boolean bool(JsonObject value, String field) {
        JsonElement element = value.get(field);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isBoolean()) throw invalid("Expected boolean: " + field);
        return element.getAsBoolean();
    }
    private static IllegalArgumentException invalid(String message) { return new IllegalArgumentException("Unity avatar: " + message); }
}
