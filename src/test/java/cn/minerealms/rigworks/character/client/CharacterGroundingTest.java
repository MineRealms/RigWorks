package cn.minerealms.rigworks.character.client;

import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CharacterGroundingTest {
    @Test void secondaryHairCannotLiftTheWholeHumanoidAwayFromItsFeet() {
        var data=java.nio.ByteBuffer.allocate(236).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for(float value:new float[]{0,-.1f,0, .1f,0,0, 0,1,0})data.putFloat(value);
        for(int vertex=0;vertex<3;vertex++){data.putShort((short)(vertex==2?1:0));for(int slot=0;slot<3;slot++)data.putShort((short)0);}
        for(int vertex=0;vertex<3;vertex++)for(float weight:new float[]{1,0,0,0})data.putFloat(weight);
        for(int bone=0;bone<2;bone++)for(float value:new Matrix4f().get(new float[16]))data.putFloat(value);
        String source="""
                {"asset":{"version":"2.0"},"buffers":[{"byteLength":236,"uri":"data:application/octet-stream;base64,%s"}],
                "bufferViews":[{"buffer":0,"byteLength":36},{"buffer":0,"byteOffset":36,"byteLength":24},
                 {"buffer":0,"byteOffset":60,"byteLength":48},{"buffer":0,"byteOffset":108,"byteLength":128}],
                "accessors":[{"bufferView":0,"componentType":5126,"count":3,"type":"VEC3","min":[0,-0.1,0],"max":[0.1,1,0]},
                 {"bufferView":1,"componentType":5123,"count":3,"type":"VEC4"},{"bufferView":2,"componentType":5126,"count":3,"type":"VEC4"},
                 {"bufferView":3,"componentType":5126,"count":2,"type":"MAT4"}],
                "meshes":[{"primitives":[{"attributes":{"POSITION":0,"JOINTS_0":1,"WEIGHTS_0":2}}]}],
                "nodes":[{"name":"Root","children":[1,2,3]},{"name":"Foot"},{"name":"Hair"},{"name":"Mesh","mesh":0,"skin":0}],
                "skins":[{"joints":[1,2],"inverseBindMatrices":3}],"scenes":[{"nodes":[0]}],"scene":0}
                """.formatted(java.util.Base64.getEncoder().encodeToString(data.array()));
        var scene=new cn.minerealms.assimploader.core.AssimpModelLoader().loadModelFromMemory("feet.gltf",
                source.getBytes(java.nio.charset.StandardCharsets.UTF_8),cn.minerealms.assimploader.core.ModelImportMode.DYNAMIC);
        var pose=cn.minerealms.assimploader.animation.PoseSnapshot.capture(1,scene,java.util.Map.of("Hair",new Matrix4f().translation(0,-50,0)));
        var profile=cn.minerealms.rigworks.character.core.CharacterProfile.read(new java.io.StringReader(
                "{\"version\":1,\"model\":\"rigworks:test.glb\",\"humanoid\":{\"left_foot\":\"Foot\"}}"));
        assertEquals(49,vertical(pose.getBounds()),1e-5);
        assertEquals(.1,CharacterGrounding.verticalLift(pose,profile,new Matrix4f(),0),1e-5);
    }
    private static float vertical(AABB bounds){return CharacterGrounding.verticalLift(bounds,new Matrix4f());}
    @Test void liftsOnlyTheAmountTheTransformedPoseExtendsBelowTheFloor() {
        var bounds = new AABB(-.2, -.25, -.2, .2, 1.7, .2);
        assertEquals(.5, CharacterGrounding.verticalLift(bounds, new Matrix4f().scale(2)), 1e-6);
        assertEquals(0, CharacterGrounding.verticalLift(bounds, new Matrix4f().translate(0, .3f, 0)), 1e-6);
        assertEquals(0, CharacterGrounding.verticalLift(null, new Matrix4f()), 1e-6);
    }

    @Test void includesRootTranslationRotationScaleAndCrouchRenderOffset() {
        var bounds = new AABB(-.2, -.25, -.3, .2, 1.7, .3);
        var root = new Matrix4f().rotateY(.7f).scale(.5f).translate(0, -.4f, 0).scale(2, 1, 1);
        assertEquals(.45, CharacterGrounding.verticalLift(bounds, root, -.125), 1e-6);
        var rotated = new Matrix4f().rotateZ((float) Math.PI / 2);
        assertEquals(.325, CharacterGrounding.verticalLift(bounds, rotated, -.125), 1e-6);
        assertEquals(0, CharacterGrounding.verticalLift(bounds, new Matrix4f().translate(0, 1, 0), -.125), 1e-6);
    }
}
