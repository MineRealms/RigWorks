package cn.minerealms.rigworks.unity.importing;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class UnityMorphAnimationParserTest {
    @Test void binaryAndEntirelyUnboundClipsRemainVisibleInDiagnostics(@org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        String guid="ab".repeat(16),binaryGuid="cd".repeat(16);
        var clip=directory.resolve("face.anim");
        java.nio.file.Files.writeString(clip,"""
                %YAML 1.1
                %TAG !u! tag:unity3d.com,2011:
                --- !u!74 &7400000
                AnimationClip:
                  m_Name: Face
                  m_FloatCurves:
                  - classID: 137
                    attribute: blendShape.Smile
                    path: MissingBody
                    curve:
                      m_Curve:
                      - {time: 0, value: 0}
                """);
        var binary=directory.resolve("binary.anim");java.nio.file.Files.write(binary,new byte[]{0,1,2,3});
        var entries=new java.util.LinkedHashMap<String,cn.minerealms.rigworks.unity.archive.UnityPackageEntry>();
        entries.put(guid,new cn.minerealms.rigworks.unity.archive.UnityPackageEntry(guid,guid,"Assets/face.anim",clip,null,java.nio.file.Files.size(clip),"",false));
        entries.put(binaryGuid,new cn.minerealms.rigworks.unity.archive.UnityPackageEntry(binaryGuid,binaryGuid,"Assets/binary.anim",binary,null,4,"",false));
        var graph=cn.minerealms.rigworks.unity.graph.UnityAssetGraph.analyze(entries,
                cn.minerealms.rigworks.unity.graph.UnityAssetGraph.Limits.defaults(),()->false);
        var result=UnityMorphAnimationParser.read(graph,Map.of(),()->false);
        assertTrue(result.clips().isEmpty());
        assertTrue(result.warnings().stream().anyMatch(value->value.startsWith("UNBOUND_ANIMATION_CURVES:")));
        assertTrue(result.warnings().stream().anyMatch(value->value.contains("Assets/binary.anim")));
        assertEquals(cn.minerealms.rigworks.unity.graph.UnityAssetGraph.Encoding.DEFERRED_ANIMATION,graph.entries().get(guid).encoding());
        var bound=UnityMorphAnimationParser.read(graph,Map.of("MissingBody","Body"),()->false);
        assertEquals(1,bound.clips().size());assertEquals("Body",bound.clips().get(0).curves().get(0).node());
    }
    @Test void largeAnimationLibrariesDoNotConsumeThePrefabInspectionBudget(@org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        String guid="ef".repeat(16);var clip=directory.resolve("large.anim");
        java.nio.file.Files.writeString(clip,"%YAML 1.1\n--- !u!74 &7400000\nAnimationClip:\n  m_PositionCurves:\n"+"  - {time: 0, value: 1}\n".repeat(60_000));
        var entry=new cn.minerealms.rigworks.unity.archive.UnityPackageEntry(guid,guid,"Assets/GoGo/large.anim",clip,null,java.nio.file.Files.size(clip),"",false);
        var limits=new cn.minerealms.rigworks.unity.graph.UnityAssetGraph.Limits(1024,1024,20,64,32,100,10);
        var graph=cn.minerealms.rigworks.unity.graph.UnityAssetGraph.analyze(Map.of(guid,entry),limits,()->false);
        assertFalse(graph.hasErrors());assertTrue(graph.entries().get(guid).objects().isEmpty());
        assertTrue(graph.diagnostics().stream().anyMatch(d->d.code().equals("DEFERRED_ANIMATION")));
        var result=UnityMorphAnimationParser.read(graph,Map.of(),()->false);
        assertTrue(result.clips().isEmpty());
        assertTrue(result.warnings().stream().anyMatch(w->w.contains("Assets/GoGo/large.anim")&&w.contains("byte budget")));
        assertThrows(java.io.InterruptedIOException.class,()->UnityMorphAnimationParser.read(graph,Map.of(),()->true));
    }
    @Test void hermitePercentagesAndStepTangentsHaveSourceSemantics() {
        var curve = parse(List.of(key(0,0,100,100), key(1,100,100,100))).curves().get(0);
        assertEquals(.25f, curve.sample(.25), 1e-6);
        assertEquals(0, curve.sample(-1));assertEquals(1, curve.sample(2));
        var step = parse(List.of(key(0,0,0,Float.POSITIVE_INFINITY), key(1,100,0,0))).curves().get(0);
        assertEquals(0, step.sample(.99));assertEquals(1,step.sample(1));
        assertEquals("Body", curve.node());assertEquals("Smile", curve.morph());
    }

    @Test void budgetsUnsupportedTangentsAndDuplicateTimesFailExplicitly() {
        var keys = List.of(key(0,0,0,0),key(1,100,0,0));
        assertThrows(IllegalArgumentException.class,()->UnityMorphAnimationParser.parse(fields(keys),1));
        assertThrows(IllegalArgumentException.class,()->parse(List.of(key(1,0,0,0),key(1,100,0,0))));
        assertThrows(IllegalArgumentException.class,()->parse(List.of(key(121,0,0,0))));
        var weighted = new java.util.HashMap<String,Object>(key(0,0,0,0));weighted.put("weightedMode",1);
        assertThrows(IllegalArgumentException.class,()->parse(List.of(weighted)));
    }

    private static UnityMorphAnimationParser.Clip parse(List<? extends Map<String,Object>> keys) {
        return UnityMorphAnimationParser.parse(fields(keys),100);
    }
    private static Map<String,Object> fields(List<? extends Map<String,Object>> keys) {
        return Map.of("m_Name","Smile","m_FloatCurves",List.of(Map.of("classID",137,"attribute","blendShape.Smile",
                "path","Body","curve",Map.of("m_Curve",keys))));
    }
    private static Map<String,Object> key(float time,float value,float inSlope,float outSlope) {
        return Map.of("time",time,"value",value,"inSlope",inSlope,"outSlope",outSlope);
    }
}
