package cn.minerealms.rigworks.unity.importing;

import cn.minerealms.assimploader.model.AssimpMesh;
import org.joml.Matrix4f;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Evaluated avatar in Unity's left-handed basis; source mesh arrays remain owned by AssimpScene. */
public record UnityAvatarScene(List<Node> nodes, Map<String, String> humanoid, List<String> warnings) {
    public UnityAvatarScene {
        nodes = List.copyOf(nodes);
        humanoid = Collections.unmodifiableMap(new LinkedHashMap<>(humanoid));
        warnings = List.copyOf(warnings);
    }

    /** Parents precede children. Inactive geometry is omitted, but its skeleton can remain referenced. */
    public record Node(String name, int parent, Matrix4f local, List<Primitive> primitives) {
        public Node { local = new Matrix4f(local); primitives = List.copyOf(primitives); }
        @Override public Matrix4f local() { return new Matrix4f(local); }
    }

    /** Mesh units, deltas and inverse-bind translations are scaled together by importerScale. */
    public record Primitive(AssimpMesh mesh, double importerScale,
                            UnityMaterialAdapter.Material material, Map<String, Double> morphWeights) {
        public Primitive {
            if (!Double.isFinite(importerScale) || importerScale <= 0) throw new IllegalArgumentException("Invalid importer scale");
            morphWeights = Collections.unmodifiableMap(new LinkedHashMap<>(morphWeights));
        }
    }
}
