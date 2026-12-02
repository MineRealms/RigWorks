package cn.minerealms.rigworks.unity.importing;

import cn.minerealms.rigworks.unity.graph.UnityAssetGraph;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/** Source AnimationClip BlendShape curves. Controllers and arbitrary component properties are not executed. */
public final class UnityMorphAnimationParser {
    public record Key(double time, float value, float inSlope, float outSlope) {}
    public record Curve(String node, String morph, List<Key> keys) {
        public Curve { keys = List.copyOf(keys); }
        public float sample(double time) {
            if (time <= keys.get(0).time()) return keys.get(0).value() / 100;
            for (int i = 1; i < keys.size(); i++) {
                Key a = keys.get(i - 1), b = keys.get(i);
                if (time >= b.time()) continue;
                if (!Float.isFinite(a.outSlope()) || !Float.isFinite(b.inSlope())) return a.value() / 100;
                double dt = b.time() - a.time(), t = (time - a.time()) / dt, t2 = t * t, t3 = t2 * t;
                return (float) (((2*t3-3*t2+1)*a.value() + (t3-2*t2+t)*dt*a.outSlope()
                        + (-2*t3+3*t2)*b.value() + (t3-t2)*dt*b.inSlope()) / 100);
            }
            return keys.get(keys.size()-1).value() / 100;
        }
    }
    public record Clip(String name, double duration, List<Curve> curves) {
        public Clip { curves = List.copyOf(curves); }
    }
    public record Result(List<Clip> clips, List<String> warnings) {
        public Result { clips = List.copyOf(clips); warnings = List.copyOf(warnings); }
    }

    private UnityMorphAnimationParser() {}

    public static Result read(UnityAssetGraph graph, Map<String, String> nodes, BooleanSupplier cancelled) throws IOException {
        var clips = new ArrayList<Clip>(); var warnings = new ArrayList<String>();
        int remainingKeys = 100_000;
        long remainingBytes=16L*1024*1024;int deferredByBudget=0;
        for (var asset : graph.entries().values()) if (asset.kind() == UnityAssetGraph.Kind.ANIMATION) {
            if (cancelled.getAsBoolean()) throw new java.io.InterruptedIOException("Unity animation conversion cancelled");
            List<UnityAssetGraph.UnityObject> objects;
            try {
                if(asset.encoding()==UnityAssetGraph.Encoding.DEFERRED_ANIMATION) {
                    long size=java.nio.file.Files.size(asset.entry().asset());
                    if(size<=1024*1024) {
                        if(size>remainingBytes){deferredByBudget++;continue;}
                        remainingBytes-=size;
                    }
                }
                objects=UnityAssetGraph.readAnimation(asset,cancelled);
            } catch(java.io.InterruptedIOException cancelledRead){throw cancelledRead;}
            catch(IOException invalid) {
                warnings.add("UNCONVERTED_ANIMATION: "+asset.entry().assetPath()+" "+invalid.getMessage());continue;
            }
            if (objects.stream().noneMatch(object -> object.classId() == 74))
                warnings.add("UNCONVERTED_ANIMATION: " + asset.entry().assetPath() + " no supported text AnimationClip");
            for (var object : objects) if (object.classId() == 74) {
                String source = asset.entry().assetPath() + ":" + object.fileId();
                try {
                    var parsed = parse(object.fields(), remainingKeys);
                    remainingKeys -= parsed.curves().stream().mapToInt(curve -> curve.keys().size()).sum();
                    var bound = new ArrayList<Curve>();
                    for (var curve : parsed.curves()) {
                        String node = nodes.get(curve.node());
                        if (node != null) bound.add(new Curve(node, curve.morph(), curve.keys()));
                    }
                    if (!bound.isEmpty()) {
                        if (clips.size() >= 128) throw new IOException("Source Morph clip limit exceeded (128)");
                        String name = parsed.name() + "_" + asset.entry().guid().substring(0, 8) + "_" + object.fileId();
                        clips.add(new Clip(name, parsed.duration(), bound));
                    }
                    if (bound.size() != parsed.curves().size()) warnings.add("UNBOUND_ANIMATION_CURVES: " + source);
                    for (String field : List.of("m_PositionCurves", "m_RotationCurves", "m_ScaleCurves", "m_EulerCurves", "m_PPtrCurves"))
                        if (object.fields().get(field) instanceof List<?> list && !list.isEmpty())
                            warnings.add("UNCONVERTED_ANIMATION_CHANNEL: " + source + " " + field);
                } catch (IllegalArgumentException invalid) {
                    warnings.add("UNCONVERTED_ANIMATION: " + source + " " + invalid.getMessage());
                }
            }
        }
        if(deferredByBudget>0)warnings.add("ANIMATION_READ_BUDGET: skipped "+deferredByBudget+" clips after the 16 MiB conversion budget; Minecraft DEFAULT body motion remains available");
        return new Result(clips, warnings);
    }

    static Clip parse(Map<String, Object> fields, int maxKeys) {
        var curves = new ArrayList<Curve>(); double duration = 0; int count = 0;
        if (truth(fields.get("m_Compressed"))) throw invalid("Compressed curves require a decoder");
        var bindings = new java.util.HashSet<String>();
        for (Object value : array(fields.get("m_FloatCurves"))) {
            var curve = map(value); String attribute = String.valueOf(curve.get("attribute"));
            if (number(curve.get("classID"), 0, false) != 137 || !attribute.startsWith("blendShape."))
                throw invalid("Non-BlendShape float curves require a component adapter");
            String node = curve.containsKey("path") ? String.valueOf(curve.get("path")) : "", morph = attribute.substring(11);
            if (morph.isBlank() || !bindings.add(node + "\0" + morph)) throw invalid("Empty or duplicate Morph binding");
            if (curves.size() >= 512) throw invalid("Curve limit exceeded (512)");
            var keys = new ArrayList<Key>(); double previous = -1;
            for (Object entry : array(map(curve.get("curve")).get("m_Curve"))) {
                if (++count > maxKeys) throw invalid("Animation source key budget exceeded");
                var key = map(entry);
                if (number(key.get("weightedMode"), 0, false) != 0) throw invalid("Weighted tangents require a weighted-curve adapter");
                double time = number(key.get("time"), 0, false);
                float sample = number(key.get("value"), 0, false);
                if (time <= previous || time < 0 || time > 120 || Math.abs(sample) > 10_000)
                    throw invalid("Invalid key time, order, duration or Morph value");
                keys.add(new Key(time, sample, number(key.get("inSlope"), 0, true), number(key.get("outSlope"), 0, true)));
                previous = time; duration = Math.max(duration, time);
            }
            if (keys.isEmpty()) throw invalid("Empty Morph curve");
            curves.add(new Curve(node, morph, keys));
        }
        return new Clip(String.valueOf(fields.getOrDefault("m_Name", "UnityMorph")), duration, curves);
    }

    private static boolean truth(Object value) { return Boolean.TRUE.equals(value) || "1".equals(String.valueOf(value)); }
    private static List<?> array(Object value) {
        if (value == null) return List.of();
        if (value instanceof List<?> list) return list;
        throw invalid("Expected curve array");
    }
    private static Map<?, ?> map(Object value) {
        if (value instanceof Map<?, ?> map) return map;
        throw invalid("Expected curve object");
    }
    private static float number(Object value, float fallback, boolean infinity) {
        if (value == null) return fallback;
        String text = String.valueOf(value);
        if (infinity && (text.equals(".inf") || text.equals("Infinity"))) return Float.POSITIVE_INFINITY;
        float result;
        try { result = Float.parseFloat(text); } catch (NumberFormatException error) { throw invalid("Invalid curve number"); }
        if (Float.isNaN(result) || !infinity && !Float.isFinite(result)) throw invalid("Non-finite curve number");
        return result;
    }
    private static IllegalArgumentException invalid(String message) { return new IllegalArgumentException(message); }
}
