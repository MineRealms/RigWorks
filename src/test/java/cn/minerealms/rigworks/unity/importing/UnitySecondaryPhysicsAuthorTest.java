package cn.minerealms.rigworks.unity.importing;

import cn.minerealms.assimploader.character.physics.BulletCharacterPhysics;
import cn.minerealms.assimploader.character.physics.CharacterPhysicsAsset;
import cn.minerealms.assimploader.core.AssimpModelLoader;
import cn.minerealms.assimploader.core.ModelImportMode;
import org.junit.jupiter.api.Test;

import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class UnitySecondaryPhysicsAuthorTest {
    @Test void sourceAvatarSecondaryJointsStayAttachedWhileWalking() throws Exception {
        String configured=System.getenv("RIGWORKS_PHYSICS_PACKAGE");
        org.junit.jupiter.api.Assumptions.assumeTrue(configured!=null,"Set RIGWORKS_PHYSICS_PACKAGE for the source-avatar regression");
        try(var archive=new java.util.zip.ZipFile(configured)) {
            byte[] model;
            try(var input=archive.getInputStream(archive.getEntry("assets/model.glb"))){model=input.readAllBytes();}
            var scene=new AssimpModelLoader().loadModelFromMemory("secondary.glb",model,ModelImportMode.DYNAMIC);
            assertNotNull(scene);model=null;
            String json;
            try(var input=archive.getInputStream(archive.getEntry("extensions/rigworks/unity/physics.json"))){json=new String(input.readAllBytes(),StandardCharsets.UTF_8);}
            var definition=CharacterPhysicsAsset.read(new StringReader(json),scene);
            if(scene.getRootNode().find("Chest")!=null)
                assertTrue(definition.bodies().stream().anyMatch(body->"contact_chest".equals(body.id())),"Rear hair needs an upper-torso collision proxy");
            if(scene.getRootNode().find("_yure_hair_h_R10a")!=null)
                assertTrue(definition.bodies().stream().anyMatch(body->"_yure_hair_h_R10a".equals(body.bone())),"Rear hair was truncated by the secondary-body budget");
            cn.minerealms.rigworks.character.core.CharacterProfile profile;
            try(var input=new java.io.InputStreamReader(archive.getInputStream(archive.getEntry("extensions/rigworks/unity/profile.json")),StandardCharsets.UTF_8)) {
                profile=cn.minerealms.rigworks.character.core.CharacterProfile.read(input);
            }
            var bind=cn.minerealms.assimploader.animation.SkinBindPose.locals(scene);
            var bodyDefinitions=new java.util.HashMap<String,cn.minerealms.assimploader.character.physics.CharacterPhysicsDefinition.Body>();
            definition.bodies().forEach(body->bodyDefinitions.put(body.id(),body));
            float maxAnchorError=0,maxDisplacement=0,maxRearDisplacement=0;
            String worst="";
            try(var physics=new BulletCharacterPhysics(definition,scene,1);
                var animation=new cn.minerealms.assimploader.animation.AnimationState("source-secondary",scene);
                var motion=new cn.minerealms.rigworks.character.motion.DefaultMotionController(profile,animation)) {
                for(int frame=0;frame<600;frame++) {
                    var locals=new LinkedHashMap<>(bind);
                    motion.update(cn.minerealms.rigworks.character.core.PlayerVisualInput.builder(frame,frame*.05)
                            .crouching(frame/20%2==1).motion(frame/40%2==1?3:0,0,0).build());
                    motion.apply(scene,locals,1d/20);
                    if(locals.containsKey("Head"))locals.put("Head",new org.joml.Matrix4f(locals.get("Head"))
                            .rotateY((float)Math.sin(frame*.08)*.9f).rotateX((float)Math.sin(frame*.13)*.7f));
                    var original=new cn.minerealms.assimploader.animation.PoseGraph(scene.getRootNode(),new LinkedHashMap<>(locals));
                    float yaw=(float)Math.sin(frame*.03)*.2f+(frame/120%2)*(float)Math.PI;
                    physics.setFrame(new org.joml.Matrix4f().rotateY(yaw),Math.sin(frame*.02)*2,Math.max(0,Math.sin(frame*.07))*.6,0);
                    physics.advance(locals,frame==0?0:1d/20);
                    for(var joint:definition.joints()) {
                        var a=physics.bodyTransform(joint.bodyA()).mul(joint.frameA()).getTranslation(new org.joml.Vector3f());
                        var b=physics.bodyTransform(joint.bodyB()).mul(joint.frameB()).getTranslation(new org.joml.Vector3f());
                        float error=a.distance(b);
                        if(error>maxAnchorError){maxAnchorError=error;worst=joint.id()+" frame="+frame;}
                    }
                    var graph=new cn.minerealms.assimploader.animation.PoseGraph(scene.getRootNode(),locals);
                    for(var joint:definition.joints()) {
                        var parent=bodyDefinitions.get(joint.bodyA()).bone();var child=bodyDefinitions.get(joint.bodyB()).bone();
                        float rest=original.position(parent).distance(original.position(child));
                        float actual=graph.position(parent).distance(graph.position(child));
                        assertEquals(rest,actual,.0001f,"Secondary bone length changed: "+child+" frame="+frame);
                    }
                    for(var body:definition.bodies())if(body.mode()!=cn.minerealms.assimploader.character.physics.CharacterPhysicsDefinition.Mode.FOLLOW) {
                        float displacement=graph.position(body.bone()).distance(original.position(body.bone()));
                        maxDisplacement=Math.max(maxDisplacement,displacement);
                        if("_yure_hair_R01d".equals(body.bone()))maxRearDisplacement=Math.max(maxRearDisplacement,displacement);
                        if(body.maxPoseAngle()<1) {
                            var reference=original.global(body.bone()).getUnnormalizedRotation(new org.joml.Quaternionf()).normalize();
                            var posed=graph.global(body.bone()).getUnnormalizedRotation(new org.joml.Quaternionf()).normalize();
                            float angle=(float)(2*Math.acos(Math.min(1,Math.abs(reference.dot(posed)))));
                            assertTrue(angle<body.maxPoseAngle()+.002f,"Exaggerated secondary rotation: "+body.bone()+" angle="+angle);
                        }
                    }
                }
                assertEquals(0,physics.statistics().droppedSeconds(),1e-6,"A normal 20Hz client tick must fit the solver budget");
            }
            System.out.println("Secondary regression anchorError="+maxAnchorError+" displacement="+maxDisplacement+" rearTipDisplacement="+maxRearDisplacement+" worst="+worst);
            assertTrue(maxAnchorError<.05f,"Detached secondary joint: "+maxAnchorError+" "+worst);
            assertTrue(maxDisplacement<1,"Secondary bone escaped avatar: "+maxDisplacement);
            if(scene.getRootNode().find("_yure_hair_R01d")!=null)
                assertTrue(maxRearDisplacement>.005f,"The long rear hair tip remained rigidly pinned to the head");
            if(definition.joints().stream().anyMatch(joint->bodyDefinitions.get(joint.bodyA()).mode()==cn.minerealms.assimploader.character.physics.CharacterPhysicsDefinition.Mode.ROTATION))
                assertTrue(maxDisplacement>.005f,"Secondary chains remained rigidly pinned to the animated head");
        }
    }
    @Test void weightedHairAndSkirtProduceBoundedIndependentGravityActors() {
        var scene = new AssimpModelLoader().loadModelFromMemory("secondary.gltf", fixture(), ModelImportMode.DYNAMIC);
        assertNotNull(scene);
        var authored = UnitySecondaryPhysicsAuthor.author(scene, Map.of("head", "Root"));
        assertEquals(1, authored.hair()); assertEquals(1, authored.skirt()); assertNotNull(authored.physics());
        var definition = CharacterPhysicsAsset.read(new StringReader(authored.physics()), scene);
        assertEquals(8, definition.maxSubsteps()); assertEquals(1d/120,definition.fixedStep());assertEquals(0, definition.maxWorldBoxes());
        assertEquals(2, definition.joints().size());
        assertTrue(definition.bodies().stream().filter(body->body.id().startsWith("secondary_")).allMatch(body->
                body.mode()==cn.minerealms.assimploader.character.physics.CharacterPhysicsDefinition.Mode.ROTATION && body.maxPoseAngle()<=.18f));
        var locals = new LinkedHashMap<String, org.joml.Matrix4f>();
        try (var physics = new BulletCharacterPhysics(definition, scene, 1)) {
            physics.advance(locals, 0);
            physics.applyImpulse("secondary_1", new org.joml.Vector3f(.001f, 0, .001f));
            for (int i = 0; i < 30; i++) { locals.clear(); physics.advance(locals, 1d/60); }
            assertTrue(locals.containsKey("Hair")); assertTrue(locals.containsKey("Skirt"));
            assertTrue(locals.values().stream().allMatch(org.joml.Matrix4f::isFinite));
            assertTrue(physics.statistics().totalSubsteps() > 0);
            var graph=new cn.minerealms.assimploader.animation.PoseGraph(scene.getRootNode(),locals);
            var original=new cn.minerealms.assimploader.animation.PoseGraph(scene.getRootNode(),Map.of());
            for(var body:definition.bodies())if(body.id().startsWith("secondary_")) {
                assertEquals(0,graph.position(body.bone()).distance(original.position(body.bone())),.00001);
                var rotation=graph.global(body.bone()).getUnnormalizedRotation(new org.joml.Quaternionf()).normalize();
                assertTrue(rotation.angle()<=body.maxPoseAngle()+.001f);
            }
        }
        assertNull(UnitySecondaryPhysicsAuthor.author(scene, Map.of("head", "Hair", "hips", "Skirt")).physics());
    }

    private static byte[] fixture() {
        var data = ByteBuffer.allocate(236).order(ByteOrder.LITTLE_ENDIAN);
        for (float n : new float[]{0,0,0, 1,0,0, 0,1,0}) data.putFloat(n);
        for (int i = 0; i < 3; i++) { data.putShort((short)(i==2?1:0)); for(int j=0;j<3;j++) data.putShort((short)0); }
        for (int i = 0; i < 3; i++) for (float n : new float[]{1,0,0,0}) data.putFloat(n);
        for (int i = 0; i < 2; i++) for (float n : new org.joml.Matrix4f().get(new float[16])) data.putFloat(n);
        return """
                {"asset":{"version":"2.0"},"buffers":[{"byteLength":236,"uri":"data:application/octet-stream;base64,%s"}],
                "bufferViews":[{"buffer":0,"byteLength":36},{"buffer":0,"byteOffset":36,"byteLength":24},
                 {"buffer":0,"byteOffset":60,"byteLength":48},{"buffer":0,"byteOffset":108,"byteLength":128}],
                "accessors":[{"bufferView":0,"componentType":5126,"count":3,"type":"VEC3","min":[0,0,0],"max":[1,1,0]},
                 {"bufferView":1,"componentType":5123,"count":3,"type":"VEC4"},{"bufferView":2,"componentType":5126,"count":3,"type":"VEC4"},
                 {"bufferView":3,"componentType":5126,"count":2,"type":"MAT4"}],
                "meshes":[{"primitives":[{"attributes":{"POSITION":0,"JOINTS_0":1,"WEIGHTS_0":2}}]}],
                "nodes":[{"name":"Root","children":[1,3,5]},
                 {"name":"Hair","translation":[0,1,0.12],"children":[2]},{"name":"HairTip","translation":[0,-0.15,0.04]},
                 {"name":"Skirt","translation":[0,0.6,0.1],"children":[4]},{"name":"SkirtTip","translation":[0,-0.2,0.05]},
                 {"name":"Mesh","mesh":0,"skin":0}],"skins":[{"joints":[1,3],"inverseBindMatrices":3}],
                "scenes":[{"nodes":[0]}],"scene":0}
                """.formatted(Base64.getEncoder().encodeToString(data.array())).getBytes(StandardCharsets.UTF_8);
    }
}
