package cn.minerealms.rigworks.character.client;

import cn.minerealms.assimploader.render.ModelWorldBounds;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4fc;

/** Visual-only grounding correction for animated geometry; it never changes entity position or collision. */
final class CharacterGrounding {
    private CharacterGrounding() {}

    static float verticalLift(cn.minerealms.assimploader.animation.PoseSnapshot pose,
                              cn.minerealms.rigworks.character.core.CharacterProfile profile,
                              Matrix4fc modelTransform,double renderOffsetY) {
        var feet=new java.util.HashSet<String>();
        for(String role:java.util.List.of("left_foot","right_foot","left_toes","right_toes")) {
            var bone=profile.bone(role);if(bone!=null)feet.add(bone.node());
        }
        var support=feet.isEmpty()?null:pose.getBoneInfluenceBounds(feet);
        return verticalLift(support==null?pose.getBounds():support,modelTransform,renderOffsetY);
    }

    static float verticalLift(AABB localPoseBounds, Matrix4fc modelTransform) {
        return verticalLift(localPoseBounds, modelTransform, 0);
    }

    static float verticalLift(AABB localPoseBounds, Matrix4fc modelTransform, double renderOffsetY) {
        if (localPoseBounds == null) return 0;
        var transformed = ModelWorldBounds.transform(localPoseBounds, modelTransform, 0, 0, 0);
        return (float) Math.max(0, -transformed.minY - renderOffsetY);
    }
}
