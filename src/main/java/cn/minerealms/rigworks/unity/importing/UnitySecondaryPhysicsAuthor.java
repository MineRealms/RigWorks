package cn.minerealms.rigworks.unity.importing;

import cn.minerealms.assimploader.animation.PoseGraph;
import cn.minerealms.assimploader.animation.SkinBindPose;
import cn.minerealms.assimploader.character.physics.CharacterPhysicsAsset;
import cn.minerealms.assimploader.model.AssimpNode;
import cn.minerealms.assimploader.model.AssimpScene;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.io.StringReader;
import java.util.*;

/** Bounded hair/skirt approximation using the existing Bullet runtime, independent of Unity scripts. */
public final class UnitySecondaryPhysicsAuthor {
    public record Result(String physics, int hair, int skirt, List<String> warnings) {
        public Result { warnings = List.copyOf(warnings); }
    }
    private UnitySecondaryPhysicsAuthor() {}

    public static Result author(AssimpScene scene, Map<String, String> humanoid) {
        var nodes = new ArrayList<AssimpNode>();
        var parents = new IdentityHashMap<AssimpNode, AssimpNode>();
        collect(scene.getRootNode(), null, nodes, parents);
        var graph = new PoseGraph(scene.getRootNode(), SkinBindPose.locals(scene));
        var weighted = new HashSet<String>();
        for (var mesh : scene.getMeshes()) weighted.addAll(mesh.getBoneOffsets().keySet());
        var protectedNodes = new HashSet<>(humanoid.values());
        var root = new JsonObject(); root.addProperty("version", 1);
        root.add("gravity", vector(new Vector3f(0, -9.81f, 0)));
        root.addProperty("fixedStep", 1d / 120); root.addProperty("maxSubsteps", 8);
        root.addProperty("solverIterations", 8); root.addProperty("maxWorldBoxes", 0);
        var bodies = new JsonArray(); var joints = new JsonArray();
        root.add("bodies", bodies); root.add("joints", joints);
        var bodyIds = new IdentityHashMap<AssimpNode, String>();
        int hair = 0, skirt = 0; boolean truncated = false;
        for (var node : nodes) {
            String name = node.getName(); int kind = kind(name);
            if (kind == 0 || !weighted.contains(name) || protectedNodes.contains(name)) continue;
            AssimpNode parent = parents.get(node);
            if (parent == null) continue;
            if ((kind == 1 ? hair >= 112 : skirt >= 32) || bodies.size() >= 120) { truncated = true; continue; }
            Vector3f origin = graph.position(name), end = null;
            for (var child : node.getChildren()) {
                Vector3f candidate = graph.position(child.getName());
                if (candidate.distanceSquared(origin) > 1e-8f) { end = candidate; break; }
            }
            if (end == null && kind(parent.getName()) == kind)
                end = new Vector3f(origin).add(new Vector3f(origin).sub(graph.position(parent.getName())).mul(.7f));
            if (end == null) continue;
            float length = origin.distance(end);
            if (!Float.isFinite(length) || length < .005f || length > .6f) continue;
            AssimpNode anchor=parent;
            while(!bodyIds.containsKey(anchor)&&kind(anchor.getName())==kind&&!protectedNodes.contains(anchor.getName())&&parents.get(anchor)!=null)
                anchor=parents.get(anchor);
            String parentId = bodyIds.get(anchor);
            if (parentId == null) {
                parentId = "anchor_" + bodies.size(); bodyIds.put(anchor, parentId);
                float anchorRadius = anchor.getName().equals(humanoid.get("head")) ? .10f
                        : anchor.getName().equals(humanoid.get("hips")) ? .065f : .003f;
                bodies.add(body(parentId, anchor.getName(), "FOLLOW", new Vector3f(), new Quaternionf(), anchorRadius, 0));
            }
            String id = "secondary_" + bodies.size();
            Vector3f direction = new Vector3f(end).sub(origin);
            graph.global(name).getUnnormalizedRotation(new Quaternionf()).normalize().invert().transform(direction);
            float radius = Math.max(.003f, Math.min(kind == 1 ? .012f : .018f, length * .12f));
            var secondary=body(id, name, "ROTATION", new Vector3f(direction).mul(.5f),
                    new Quaternionf().rotationTo(new Vector3f(0, 1, 0), new Vector3f(direction).normalize()).normalize(),
                    radius, Math.max(0, length - radius * 2));
            secondary.addProperty("maxPoseAngle", kind==1 ? .14f : .18f);
            bodies.add(secondary);bodyIds.put(node,id);
            var joint = new JsonObject(); joint.addProperty("id", "joint_" + joints.size());
            joint.addProperty("bodyA", parentId); joint.addProperty("bodyB", id); joint.addProperty("anchorBone", name);
            float angle = kind == 1 ? .16f : .22f;
            joint.add("angularLower", vector(new Vector3f(-angle))); joint.add("angularUpper", vector(new Vector3f(angle)));
            joint.addProperty("disableLinkedCollision", true);
            float inertia=.02f*(length*length/12+radius*radius/4);
            float frequency=(float)(2*Math.PI*4);
            float stiffness=Math.max(inertia*frequency*frequency,.02f*9.81f*length/(2*.06f));
            var spring = new JsonObject(); spring.add("angularStiffness", vector(new Vector3f(stiffness)));
            spring.add("angularDamping", vector(new Vector3f(2*.95f*(float)Math.sqrt(stiffness*inertia)))); spring.addProperty("maxForce", .1f);
            joint.add("spring", spring); joints.add(joint);
            if (kind == 1) hair++; else skirt++;
        }
        if (hair + skirt == 0) return new Result(null, 0, 0, List.of());
        // Only coarse body contacts; hair/skirt self-collision is excluded to bound solver cost.
        for (String role : List.of("head", "hips", "left_thigh", "right_thigh")) {
            String node = humanoid.get(role);
            if (node == null || bodyIds.keySet().stream().anyMatch(n -> n.getName().equals(node))) continue;
            bodies.add(body("contact_" + role, node, "FOLLOW", new Vector3f(), new Quaternionf(),
                    role.equals("head") ? .10f : .065f, role.contains("thigh") ? .18f : 0));
        }
        torsoContact(bodies, graph, humanoid, "spine", "hips", "chest");
        torsoContact(bodies, graph, humanoid, "chest", "spine", "neck");
        String json = root.toString();
        CharacterPhysicsAsset.read(new StringReader(json), scene);
        var warnings = new ArrayList<String>();
        warnings.add("APPROXIMATE_SECONDARY_PHYSICS: hair=" + hair + " skirt=" + skirt
                + "; name-selected weighted chains, gravity, fixed link lengths and capped rotation; not source PhysBone semantics");
        if (truncated) warnings.add("SECONDARY_PHYSICS_BUDGET: at most 112 hair and 32 skirt bones within 120 bodies; remaining bones keep animation");
        return new Result(json, hair, skirt, warnings);
    }

    static int kind(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.contains("hair") || lower.contains("bang") || lower.contains("ponytail")) return 1;
        if (lower.contains("skirt") || lower.contains("dress")) return 2;
        return 0;
    }

    private static void torsoContact(JsonArray bodies, PoseGraph graph, Map<String, String> humanoid,
                                     String role, String lower, String upper) {
        String bone = humanoid.get(role), start = humanoid.get(lower), end = humanoid.get(upper);
        if (bone == null || start == null || end == null) return;
        Vector3f a = graph.position(start), b = graph.position(end);
        float length = a.distance(b);
        if (!Float.isFinite(length) || length < .02f || length > .8f) return;
        Quaternionf inverse = graph.global(bone).getUnnormalizedRotation(new Quaternionf()).normalize().invert();
        Vector3f center = inverse.transform(new Vector3f(a).add(b).mul(.5f).sub(graph.position(bone)));
        Vector3f direction = inverse.transform(new Vector3f(b).sub(a)).normalize();
        float radius = Math.max(.045f, Math.min(.10f, length * .35f));
        bodies.add(body("contact_" + role, bone, "FOLLOW", center,
                new Quaternionf().rotationTo(new Vector3f(0, 1, 0), direction).normalize(),
                radius, Math.max(0, length - radius * 2)));
    }

    private static JsonObject body(String id, String node, String mode, Vector3f position, Quaternionf rotation,
                                   float radius, float length) {
        var result = new JsonObject(); result.addProperty("id", id); result.addProperty("bone", node);
        result.addProperty("mode", mode); result.addProperty("shape", length > 0 ? "CAPSULE" : "SPHERE");
        result.add("size", vector(new Vector3f(radius, length, 0))); result.add("position", vector(position));
        var q = new JsonArray(); q.add(rotation.x); q.add(rotation.y); q.add(rotation.z); q.add(rotation.w); result.add("rotation", q);
        result.addProperty("mass", .02f); result.addProperty("linearDamping", .3f); result.addProperty("angularDamping", .6f);
        result.addProperty("group", mode.equals("FOLLOW") ? 1 : 2); result.addProperty("mask", mode.equals("FOLLOW") ? 2 : 1);
        result.addProperty("ragdoll", false);
        return result;
    }
    private static JsonArray vector(Vector3f vector) {
        var result = new JsonArray(); result.add(vector.x); result.add(vector.y); result.add(vector.z); return result;
    }
    private static void collect(AssimpNode node, AssimpNode parent, List<AssimpNode> nodes, Map<AssimpNode, AssimpNode> parents) {
        nodes.add(node); parents.put(node, parent);
        for (var child : node.getChildren()) collect(child, node, nodes, parents);
    }
}
