package cn.minerealms.rigworks.character.client;

import cn.minerealms.assimploader.AssimpLoader;
import cn.minerealms.assimploader.animation.AnimationState;
import cn.minerealms.assimploader.animation.ClientAnimationManager;
import cn.minerealms.assimploader.animation.ModelInstance;
import cn.minerealms.assimploader.animation.PoseSnapshot;
import cn.minerealms.rigworks.character.core.CharacterProfile;
import cn.minerealms.rigworks.character.core.CharacterEquipmentDefinition;
import cn.minerealms.rigworks.character.core.CharacterVisualConfig;
import cn.minerealms.rigworks.character.core.PlayerAnimationController;
import cn.minerealms.rigworks.character.motion.DefaultMotionController;
import cn.minerealms.assimploader.character.physics.BulletCharacterPhysics;
import cn.minerealms.assimploader.character.physics.CharacterPhysicsAsset;
import cn.minerealms.assimploader.character.solver.CharacterRigDefinition;
import cn.minerealms.assimploader.client.MinecraftInstanceWorldBinding;
import cn.minerealms.assimploader.config.AssimpLoaderConfig;
import cn.minerealms.assimploader.core.AssimpModelLoader;
import cn.minerealms.assimploader.core.AsyncModelLoader;
import cn.minerealms.assimploader.core.ModelImportMode;
import cn.minerealms.assimploader.model.AssimpScene;
import cn.minerealms.assimploader.render.AttachmentTrailRenderer;
import cn.minerealms.assimploader.render.ClientRenderResources;
import cn.minerealms.assimploader.render.base.BaseAssimpRenderer;
import cn.minerealms.assimploader.rendering.OculusEntityBufferCache;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.minecraft.util.Mth;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.RegisterClientCommandsEvent;
import net.minecraftforge.client.event.RegisterClientReloadListenersEvent;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.client.event.RenderPlayerEvent;
import net.minecraftforge.event.GameShuttingDownEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.config.ModConfigEvent;
import org.joml.Matrix4f;

import java.io.IOException;
import java.io.StringReader;
import java.util.concurrent.TimeUnit;

/** Optional local world renderer. All mutable state and animation owners live on the client thread. */
@Mod.EventBusSubscriber(modid = cn.minerealms.rigworks.RigWorks.MODID, value = Dist.CLIENT)
public final class LocalPlayerCharacter {
    public static final String DEFAULT_PROFILE = "rigworks:models/character/block_player/profile.json";
    public enum Status { DISABLED, WAITING_FOR_PLAYER, LOADING, READY, FAILED }
    public record Settings(boolean enabled, String profile, boolean groundPlacement, boolean effects) {}
    public record Diagnostics(Status status, String profile, String model, String requestedAnimation,
                              String selectedAnimation, long renderedPasses, long fallbacks, String failure,
                              String activeProfile, String modelHash, String source) {}

    public record RenderView(net.minecraft.client.player.AbstractClientPlayer player, CharacterProfile profile,
                             AssimpScene scene, AnimationState animation, CharacterEquipmentDefinition equipment,
                             cn.minerealms.assimploader.animation.PoseSnapshot snapshot) {}

    private static volatile Settings settings = new Settings(false, DEFAULT_PROFILE, true, false);
    private static Settings appliedSettings;
    private static cn.minerealms.rigworks.RigWorksConfig.CharacterAnimationMode appliedMode;
    private static boolean appliedPhysics;
    private static Binding active;
    private static LocalPlayer observedPlayer;
    private static Object observedLevel;
    private static Status status = Status.DISABLED;
    private static String failure = "";
    private static long request, loadingStarted, renderedPasses, fallbacks;
    private static boolean worldRender;
    private static Boolean ragdollOverride;
    private static final BaseAssimpRenderer RENDERER = new BaseAssimpRenderer() {
        @Override protected String getModelName() { return "local-player-character"; }
    };

    static {
        AssimpModelLoader.addCacheInvalidationListener(() -> Minecraft.getInstance().execute(LocalPlayerCharacter::reload));
    }

    private LocalPlayerCharacter() {}

    private static final class Binding implements AutoCloseable, CharacterEquipmentEditorSession.Target {
        final Object animationOwner = new Object();
        final LocalPlayer player;
        final Object level;
        final String profileId, configuredProfile;
        final CharacterProfile profile;
        final AssimpScene scene;
        final AnimationState animation;
        final PlayerAnimationController controller;
        final VanillaPlayerPoseDriver vanilla;
        final DefaultMotionController defaultMotion;
        final BulletCharacterPhysics physics;
        final CharacterPhysicsClientBinding physicsBinding;
        final CharacterRigDefinition.Installed rig;
        final CharacterEquipmentDefinition resourceEquipment;
        final CharacterEquipmentOverrides equipmentOverrides;
        final String rigSource, physicsSource, modelHash;
        final long generation=AssimpModelLoader.getResourceGeneration();
        CharacterVisualConfig.Transform visualRoot;
        CharacterVisualConfig.Options visualOptions;
        cn.minerealms.assimploader.workbench.model.WorkbenchDocument assetEdits;
        CharacterEquipmentDefinition equipment;
        final CharacterHandContacts contacts;
        final CharacterScriptRuntime.Session scripts;
        final OwnerAvatarSession avatar;
        final cn.minerealms.rigworks.ysm.runtime.YsmRuntimeInstance ysm;
        final MinecraftPlayerInputSampler inputs = new MinecraftPlayerInputSampler();

        Binding(LocalPlayer player, CharacterProfile profile, AssimpScene scene, String configuredProfile, CharacterVisualConfig shared) {
            this.player = player;
            this.level = player.level();
            this.configuredProfile = configuredProfile;
            this.profileId = new ResourceLocation(configuredProfile).toString();
            this.profile = profile;
            this.scene = scene;
            animation = ClientAnimationManager.getInstance().getOrCreateAnimationState(animationOwner, profile.model(), scene);
            if (animation == null) throw new IllegalArgumentException("Character needs a skeleton, animation or instance definition");
            try {
                controller = new PlayerAnimationController(profile, animation);
                defaultMotion = new DefaultMotionController(profile, animation);
                vanilla = new VanillaPlayerPoseDriver(profile, animation);
                var resources=Minecraft.getInstance().getResourceManager();
                modelHash=CharacterVisualSharing.cachedModelHash(resources,profile.model());
                if(modelHash==null)throw new IOException("Model identity is not ready");
                if(shared!=null&&!modelHash.equals(shared.modelHash()))throw new IOException("Shared character model hash mismatch");
                visualRoot=shared==null?CharacterVisualConfig.Transform.IDENTITY:shared.transform();
                assetEdits=shared==null?null:shared.assetEdits();
                visualOptions=shared==null?new CharacterVisualConfig.Options(handContactsEnabled(),physicsEnabled(),settings.groundPlacement(),settings.effects()):shared.options();
                resourceEquipment = CharacterEquipmentDefinition.resolve(profile, shared == null ? null : shared.equipment(),
                        reference -> resources.openAsReader(new ResourceLocation(reference)));
                validateEquipmentNodes(resourceEquipment);
                equipmentOverrides=new CharacterEquipmentOverrides(net.minecraftforge.fml.loading.FMLPaths.CONFIGDIR.get(),profileId);
                equipment=shared!=null?resourceEquipment:equipmentOverrides.loadOrDefault(resourceEquipment, candidate->{
                    validateEquipmentNodes(candidate);
                    if(!candidate.grips().isEmpty())new CharacterHandContacts(profile,candidate,scene);
                },(path,error)->AssimpLoader.LOGGER.warn("Ignoring invalid character equipment override {}; retaining resource equipment",path,error));
                validateEquipmentNodes(equipment);
                rigSource=shared!=null?shared.rig():profile.solverDefinition()==null?null:CharacterVisualConfig.canonicalResource(CharacterVisualSharing.resource(resources,profile.solverDefinition()));
                rig=rigSource==null?null:CharacterRigDefinition.read(new StringReader(rigSource)).install(animation);
                physicsSource=shared!=null?shared.physics():profile.physicsDefinition()==null?null:CharacterVisualConfig.canonicalResource(CharacterVisualSharing.resource(resources,profile.physicsDefinition()));
                contacts=equipment.grips().isEmpty()?null:new CharacterHandContacts(profile,equipment,scene,()->equipment);
                if(contacts!=null)animation.addModifier("rigworks:hand_contacts",contacts);
                if(physicsSource!=null && visualOptions.physics()) {
                    physics=new BulletCharacterPhysics(CharacterPhysicsAsset.read(new StringReader(physicsSource),scene),scene,(float)profile.scale());
                    physicsBinding=new CharacterPhysicsClientBinding(physics);
                    try {
                        physicsBinding.update(player,profile.modelYawDegrees());
                        animation.addModifier("character:physics",physics);
                    } catch(RuntimeException exception) {physics.close();throw exception;}
                } else {physics=null;physicsBinding=null;}
                if (animation.getModelInstance() != null) {
                    MinecraftInstanceWorldBinding.bind(animation.getModelInstance(), player,
                            value -> rotationScale(value.yBodyRot, profile),
                            value -> visualOptions.groundPlacement(), value -> visualOptions.effects());
                }
                scripts=new CharacterScriptRuntime.Session(animation,rig);
                avatar=new OwnerAvatarSession(player,profileId,profile,animation,rig,contacts,
                        ()->{defaultMotion.reset();controller.reset();vanilla.update(player,true);},
                        ()->{defaultMotion.reset();vanilla.updateCompatible(player,controller.updateCompatible(inputs.sample(player)));});
                ysm=cn.minerealms.rigworks.ysm.runtime.YsmRuntimeBridge.create(animation,player.getUUID());
                if(ysm!=null){defaultMotion.reset();controller.reset();vanilla.disable();}
                else if (animationMode() == cn.minerealms.rigworks.RigWorksConfig.CharacterAnimationMode.DEFAULT)
                    vanilla.updateCompatible(player, defaultMotion.update(inputs.sample(player), DefaultMotionItems.sample(player)));
                else if (animationMode() == cn.minerealms.rigworks.RigWorksConfig.CharacterAnimationMode.CLIPS)
                    vanilla.updateCompatible(player, controller.updateCompatible(inputs.sample(player)));
                else vanilla.update(player, true);
            } catch (IOException | RuntimeException exception) {
                ClientAnimationManager.getInstance().release(animationOwner);
                throw new IllegalArgumentException("Cannot initialize character solver/physics",exception);
            }
        }

        private void validateEquipmentNodes(CharacterEquipmentDefinition definition) {
            var mounts = new java.util.ArrayList<CharacterEquipmentDefinition.Mount>();
            mounts.add(definition.rightHand()); mounts.add(definition.leftHand()); mounts.addAll(definition.sockets().values());
            for (var rule : definition.overrides()) if (rule.mount() != null) mounts.add(rule.mount());
            for(var mount:mounts)
                if(mount!=null&&scene.findNodeByName(mount.node())==null)
                    throw new IllegalArgumentException("Unknown equipment node: "+mount.node());
        }
        @Override public boolean valid() {
            var client=Minecraft.getInstance();
            return active==this && settings.enabled() && settings.profile().equals(configuredProfile)
                    && client.player==player && client.level==level && !player.isRemoved() && !animation.isClosed();
        }
        @Override public String profileId(){return profileId;}
        @Override public CharacterEquipmentDefinition resource(){return resourceEquipment;}
        @Override public CharacterEquipmentDefinition equipment(){return equipment;}
        @Override public CharacterEquipmentOverrides overrides(){return equipmentOverrides;}
        @Override public void edited(){var config=currentVisualConfig();if(config!=null)CharacterVisualSharing.stage(profileId,config);}
        @Override public void saved(){
            var config=currentVisualConfig();
            try {if(config!=null)CharacterVisualSharing.save(profileId,config);}
            catch(java.io.IOException error){AssimpLoader.LOGGER.error("Cannot persist complete character configuration {}",profileId,error);}
            CharacterVisualSharing.changed();
        }
        @Override public void equipment(CharacterEquipmentDefinition value) {
            if(!Minecraft.getInstance().isSameThread())throw new IllegalStateException("Equipment preview requires the client thread");
            if(!valid())throw new IllegalStateException("Character binding changed while editing equipment");
            validateEquipmentNodes(value);
            if(!value.grips().equals(equipment.grips()))throw new IllegalArgumentException("Transform editing cannot replace grip rules");
            if((!java.util.Objects.equals(node(value.leftHand()),node(equipment.leftHand()))
                    ||!java.util.Objects.equals(node(value.rightHand()),node(equipment.rightHand())))&&!value.grips().isEmpty())
                new CharacterHandContacts(profile,value,scene);
            equipment=value;
        }
        private static String node(CharacterEquipmentDefinition.Mount mount){return mount==null?null:mount.node();}
        @Override public net.minecraft.world.phys.Vec3 focus(net.minecraft.world.entity.HumanoidArm arm,float partialTick) {
            var transform=equipmentTransform(this,arm,partialTick);
            var origin=CharacterWorkbenchPose.position(player,partialTick);
            return transform==null?origin.add(0,player.getBbHeight()*.5,0):origin.add(transform.m30(),transform.m31(),transform.m32());
        }

        @Override public void close() {
            if(ysm!=null)ysm.close();
            cn.minerealms.assimploader.workbench.client.WorkbenchRuntime.release(animation,scene);
            avatar.close();
            scripts.close();
            defaultMotion.close();
            vanilla.close();
            controller.close();
            ClientAnimationManager.getInstance().release(animationOwner);
        }
    }

    /** Current local playback is exposed for client diagnostics and character extensions, never server authority. */
    public static AnimationState currentAnimation() { return active == null ? null : active.animation; }
    public static cn.minerealms.rigworks.ysm.runtime.YsmRuntimeInstance currentYsmRuntime() {
        return active == null ? null : active.ysm;
    }
    public static void updateCurrentYsm(cn.minerealms.rigworks.character.core.PlayerVisualInput observation) {
        var binding=active;
        if(binding!=null&&binding.ysm!=null&&binding.valid())
            binding.ysm.update(binding.player,binding.equipment,observation==null?binding.inputs.sample(binding.player):observation);
    }
    public static ModelInstance currentInstance() { return active == null ? null : active.animation.getModelInstance(); }
    public static CharacterProfile currentProfile() { return active == null ? null : active.profile; }
    public static CharacterVisualConfig currentVisualConfig() {
        var binding=active;
        return binding==null||binding.animation.isClosed()?null:new CharacterVisualConfig(binding.profile,binding.equipment,
                binding.visualRoot,binding.modelHash,binding.rigSource,binding.physicsSource,binding.visualOptions,binding.assetEdits);
    }
    /** Root and socket edits only update matrices; structural rig/action edits replace the animation owner. */
    public static void applyVisualConfig(CharacterVisualConfig config) {
        var binding=active;
        if(binding!=null&&binding.valid()&&binding.profile.equals(config.profile())&&binding.modelHash.equals(config.modelHash())
                &&java.util.Objects.equals(binding.rigSource,config.rig())&&java.util.Objects.equals(binding.physicsSource,config.physics())
                &&binding.equipment.grips().equals(config.equipment().grips())&&binding.visualOptions.physics()==config.options().physics()) {
            binding.equipment(config.equipment());binding.visualRoot=config.transform();binding.visualOptions=config.options();binding.assetEdits=config.assetEdits();
            failure="";status=Status.READY;CharacterPackageClient.applicationReady(binding.player.getUUID());
        } else reloadVisual();
    }
    public static BulletCharacterPhysics currentPhysics() { return active == null ? null : active.physics; }
    public static CharacterRigDefinition.Installed currentRig() { return active == null ? null : active.rig; }
    public static VanillaPlayerPoseDriver currentVanillaDriver() { return active == null ? null : active.vanilla; }
    public static CharacterHandContacts currentHandContacts(){return active==null?null:active.contacts;}
    public static boolean isWorldRender() { return worldRender; }
    /** Observation only: first person, GUI, world and shadow consumers share completed playback. */
    public static RenderView view(net.minecraft.client.player.AbstractClientPlayer player, float partialTick) {
        if (player != Minecraft.getInstance().player) return RemotePlayerCharacters.view(player, partialTick);
        var binding = active;
        if (!settings.enabled() || binding == null || binding.player != player || binding.animation.isClosed()) return null;
        return new RenderView(player, binding.profile, binding.scene, binding.animation, binding.equipment,
                editedPose(binding,partialTick));
    }
    private static cn.minerealms.assimploader.animation.PoseSnapshot editedPose(Binding binding,float partialTick){
        try(var ignored=cn.minerealms.assimploader.workbench.client.WorkbenchRuntime.instance(binding.animation,binding.scene,binding.assetEdits,CharacterVisualSharing.textureSource(binding.configuredProfile))){
            return cn.minerealms.assimploader.workbench.client.WorkbenchRuntime.pose(binding.scene,CharacterWorkbenchPose.pose(binding.animation,partialTick));
        }
    }
    static cn.minerealms.assimploader.workbench.client.WorkbenchRuntime.InstanceScope renderEdits(net.minecraft.client.player.AbstractClientPlayer player){
        if(player!=Minecraft.getInstance().player)return RemotePlayerCharacters.renderEdits(player);
        return cn.minerealms.assimploader.workbench.client.WorkbenchRuntime.instance(active.animation,active.scene,active.assetEdits,CharacterVisualSharing.textureSource(active.configuredProfile));
    }

    static void renderEquipmentLayers(RenderView view, PoseStack poses, net.minecraft.client.renderer.MultiBufferSource buffers,
                                      int light, float partialTick) {
        if (AssimpLoaderConfig.getOrDefault(cn.minerealms.rigworks.RigWorksConfig.CLIENT.equipmentLayers::get, true))
            CharacterEquipmentLayers.render(view.player(), view.profile(), view.equipment(), view.snapshot(), poses, buffers, light, partialTick);
    }
    static CharacterEquipmentEditorSession.Target equipmentEditorTarget(){return active;}
    static boolean equipmentEditorAvailable(){
        var binding=active;
        return binding!=null&&binding.valid()&&binding.equipment.enabled()
                &&(binding.equipment.handMount(false)!=null||binding.equipment.handMount(true)!=null);
    }
    public static boolean handContactsEnabled(){return AssimpLoaderConfig.getOrDefault(cn.minerealms.rigworks.RigWorksConfig.CLIENT.handContacts::get,false);}
    public static void setHandContactsEnabled(boolean value){
        if(!cn.minerealms.rigworks.RigWorksConfig.tryUpdate(
                edit->edit.set(cn.minerealms.rigworks.RigWorksConfig.CLIENT.handContacts,value)))return;
        var visual=currentVisualConfig();if(visual!=null)CharacterVisualSharing.preview(settings.profile(),visual.withOptions(
                new CharacterVisualConfig.Options(value,visual.options().physics(),visual.options().groundPlacement(),visual.options().effects())));
    }
    /** Item socket in the rendered model frame, with double precision world translation kept outside the matrix. */
    public static Matrix4f equipmentTransform(net.minecraft.world.entity.HumanoidArm arm, float partialTick) {
        var binding = active;
        if (!settings.enabled() || binding == null || binding.animation.isClosed() || !binding.equipment.enabled()) return null;
        return equipmentTransform(binding,arm,partialTick);
    }
    private static Matrix4f equipmentTransform(Binding binding,net.minecraft.world.entity.HumanoidArm arm,float partialTick) {
        var mount = binding.equipment.handMount(arm == net.minecraft.world.entity.HumanoidArm.LEFT);
        if (mount == null) return null;
        float yaw = CharacterWorkbenchPose.yaw(Mth.rotLerp(partialTick, binding.player.yBodyRotO, binding.player.yBodyRot));
        var pose = editedPose(binding, partialTick);
        var frame=CharacterItemFrames.frame(binding.profile,mount,pose,CharacterItemFrames.isYsm(binding.profile,pose));
        return frame==null?null:displayTransform(binding, yaw, pose, true).mul(frame);
    }

    /** Wrist frame before item offsets, in world-relative metres with imported bone scale removed. */
    public static Matrix4f equipmentBoneTransform(net.minecraft.world.entity.HumanoidArm arm, float partialTick) {
        var binding = active;
        if (binding == null || binding.animation.isClosed()) return null;
        var mount = binding.equipment.handMount(arm == net.minecraft.world.entity.HumanoidArm.LEFT);
        if (mount == null) return null;
        var pose = editedPose(binding, partialTick);
        var bone = pose.getNodeTransform(mount.node());
        if (bone == null) return null;
        var frame = new Matrix4f().translationRotate(bone.getTranslation(new org.joml.Vector3f()),
                bone.getUnnormalizedRotation(new org.joml.Quaternionf()).normalize()).scale((float)(1/binding.profile.scale()));
        float yaw = CharacterWorkbenchPose.yaw(Mth.rotLerp(partialTick, binding.player.yBodyRotO, binding.player.yBodyRot));
        return displayTransform(binding, yaw, pose, true).mul(frame);
    }

    /** Posed bounds in the same world frame used by the character and its equipment. */
    static net.minecraft.world.phys.AABB visualBounds(float partialTick) {
        var binding = active;
        if (binding == null || binding.animation.isClosed()) return null;
        var pose = editedPose(binding, partialTick);
        var bounds = pose.getBounds();
        if (bounds == null) return null;
        float yaw = CharacterWorkbenchPose.yaw(Mth.rotLerp(partialTick, binding.player.yBodyRotO, binding.player.yBodyRot));
        var position = CharacterWorkbenchPose.position(binding.player, partialTick);
        return cn.minerealms.assimploader.render.ModelWorldBounds.transform(bounds, displayTransform(binding, yaw, pose, true),
                position.x, position.y, position.z);
    }

    private static Matrix4f displayTransform(Binding binding, float yaw, PoseSnapshot pose, boolean world) {
        var model = rotationScale(yaw, binding.profile);
        var offset = world ? CharacterWorkbenchPose.renderOffset(binding.player) : net.minecraft.world.phys.Vec3.ZERO;
        float lift = binding.visualOptions.groundPlacement() && binding.player.onGround()
                && !binding.player.isSwimming() && !binding.player.isSleeping()
                ? CharacterGrounding.verticalLift(pose, binding.profile, model, offset.y) : 0;
        return new Matrix4f().translation((float) offset.x, (float) offset.y + lift, (float) offset.z).mul(model);
    }
    public static cn.minerealms.rigworks.RigWorksConfig.CharacterAnimationMode animationMode() {
        return AssimpLoaderConfig.getOrDefault(cn.minerealms.rigworks.RigWorksConfig.CLIENT.animationMode::get,
                cn.minerealms.rigworks.RigWorksConfig.CharacterAnimationMode.VANILLA);
    }
    public static boolean physicsEnabled() {
        return AssimpLoaderConfig.getOrDefault(cn.minerealms.rigworks.RigWorksConfig.CLIENT.physicsEnabled::get, true);
    }
    public static void setAnimationMode(cn.minerealms.rigworks.RigWorksConfig.CharacterAnimationMode mode) {
        java.util.Objects.requireNonNull(mode);
        if (animationMode() == mode) return;
        var previous = animationMode();
        if(!cn.minerealms.rigworks.RigWorksConfig.tryUpdate(
                edit->edit.set(cn.minerealms.rigworks.RigWorksConfig.CLIENT.animationMode,mode)))return;
        AssimpLoader.LOGGER.info("Character motion mode: profile={} {} -> {} driver={}", settings.profile(), previous, mode,
                active != null && active.ysm != null ? "YSM asset actions" : mode);
        reloadVisual();
    }
    public static void setPhysicsEnabled(boolean enabled) {
        if(!cn.minerealms.rigworks.RigWorksConfig.tryUpdate(
                edit->edit.set(cn.minerealms.rigworks.RigWorksConfig.CLIENT.physicsEnabled,enabled)))return;
        var visual=currentVisualConfig();if(visual!=null)CharacterVisualSharing.preview(settings.profile(),visual.withOptions(
                new CharacterVisualConfig.Options(visual.options().handContacts(),enabled,visual.options().groundPlacement(),visual.options().effects())));
        else reload();
    }
    public static Settings settings() { return settings; }
    public static void configure(Settings value) {
        java.util.Objects.requireNonNull(value);
        new ResourceLocation(value.profile());
        settings=value;
    }
    public static void setRagdollOverride(Boolean value) { ragdollOverride=value; }
    static Boolean ragdollOverride() { return ragdollOverride; }

    public static Diagnostics diagnostics() {
        var selection = active == null ? null : active.controller.lastSelection();
        return new Diagnostics(status, settings.profile(), active == null ? "" : active.profile.model(),
                selection == null || selection.requested() == null ? "" : selection.requested().key(),
                selection == null || selection.animation() == null ? "" : selection.animation(),
                renderedPasses, fallbacks, failure, active == null ? "" : active.configuredProfile,
                active == null ? "" : active.modelHash,
                active == null || active.scene.getSourcePath() == null ? "" : active.scene.getSourcePath().toString());
    }

    public static void refreshConfiguration() {
        var config = cn.minerealms.rigworks.RigWorksConfig.CLIENT;
        settings = new Settings(AssimpLoaderConfig.getOrDefault(config.enabled::get, false),
                AssimpLoaderConfig.getOrDefault(config.profile::get, DEFAULT_PROFILE),
                AssimpLoaderConfig.getOrDefault(config.groundPlacement::get, true),
                AssimpLoaderConfig.getOrDefault(config.effects::get, false));
    }

    /** Explicit reload replaces staged previews with current author files. */
    public static void reloadSaved() {
        refreshConfiguration();CharacterVisualSharing.refreshSaved();reload();
    }
    /** Client-thread reset. A stale native decode may finish, but cannot publish or revive this owner. */
    public static void reload() {
        request++;
        retire();
        CharacterEquipmentLayers.clear();
        CharacterFirstPersonArms.clear();
        failure = "";
        status = settings.enabled() ? Status.WAITING_FOR_PLAYER : Status.DISABLED;
    }

    /** A configuration replacement keeps this owner's usable previous binding until initialization succeeds. */
    public static void reloadVisual() {
        if(!hasUsableBinding()){reload();return;}
        request++;failure="";status=Status.WAITING_FOR_PLAYER;
    }
    static boolean hasUsableBinding() {
        var client=Minecraft.getInstance();
        return settings.enabled()&&active!=null&&active.player==client.player&&active.level==client.level
                &&!active.animation.isClosed()
                &&active.scene==active.animation.getScene()&&active.generation==AssimpModelLoader.getResourceGeneration();
    }

    private static void retire() {
        if (active != null) active.close();
        active = null;
        ragdollOverride=null;
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void tick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        Minecraft minecraft = Minecraft.getInstance();
        Settings current = settings;
        boolean resourceChanged = appliedSettings == null || appliedSettings.enabled() != current.enabled()
                || !appliedSettings.profile().equals(current.profile()) || appliedMode != animationMode()
                || appliedPhysics != physicsEnabled();
        appliedSettings = current;
        appliedMode = animationMode();
        appliedPhysics = physicsEnabled();
        if (resourceChanged || observedPlayer != minecraft.player || observedLevel != minecraft.level) {
            boolean sameOwner=observedPlayer==minecraft.player&&observedLevel==minecraft.level;
            observedPlayer = minecraft.player;
            observedLevel = minecraft.level;
            if(sameOwner&&current.enabled())reloadVisual();else reload();
        }
        if (!current.enabled()) return;
        if (minecraft.player == null || minecraft.level == null) { status = Status.WAITING_FOR_PLAYER; return; }
        if (active != null && active.animation.isClosed()) reload();
        if (status == Status.WAITING_FOR_PLAYER) startLoad(minecraft.player);
        if (status == Status.LOADING && System.nanoTime() - loadingStarted > TimeUnit.SECONDS.toNanos(60)) {
            request++;
            failLoad("Character loading timed out; use /assimploader character reload to retry", null);
        }
        if (active == null || minecraft.isPaused()) return;
        if (CharacterWorkbenchPose.frozen()) {
            ClientAnimationManager.getInstance().markRendered(active.animation, 0);
            return;
        }
        try {
            var input=active.inputs.sample(active.player);
            if(active.contacts!=null)active.contacts.prepare(active.player,active.visualOptions.handContacts()
                    &&(active.physics==null||!active.physics.statistics().ragdoll()));
            if(active.ysm!=null) {
                active.defaultMotion.reset();active.avatar.reset();active.scripts.reset();active.controller.reset();active.vanilla.disable();
                active.ysm.update(active.player,active.equipment,input);
                active.vanilla.updateYsmItemCompatibility(active.player,active.ysm,input.flying());
            } else switch (animationMode()) {
                case VANILLA -> {
                    active.defaultMotion.reset();active.avatar.reset();active.scripts.reset();active.controller.reset();active.vanilla.update(active.player,true);
                }
                case SCRIPTED -> {
                    active.defaultMotion.reset();
                    active.vanilla.updateItemCompatibility(active.player,input.flying());
                    boolean handled;
                    if(active.avatar.present()) {active.scripts.reset();handled=active.avatar.run(input);}
                    else {active.avatar.reset();active.controller.reset();handled=active.scripts.run(active.player,active.profile,active.controller,input);}
                    if(!handled) {
                        if(active.contacts!=null)active.contacts.prepare(active.player,active.visualOptions.handContacts()
                                &&(active.physics==null||!active.physics.statistics().ragdoll()));
                        active.vanilla.update(active.player,true);
                    }
                }
                case CLIPS -> {
                    active.defaultMotion.reset();active.avatar.reset();active.scripts.reset();active.vanilla.updateCompatible(active.player, active.controller.updateCompatible(input));
                }
                case DEFAULT -> {
                    active.avatar.reset();active.scripts.reset();active.controller.reset();
                    active.vanilla.updateCompatible(active.player, active.defaultMotion.update(input, DefaultMotionItems.sample(active.player)));
                }
            }
            if(active.physicsBinding!=null)active.physicsBinding.update(active.player,active.profile.modelYawDegrees());
            // The existing NORMAL-priority ClientAnimationManager tick advances simulation exactly once.
            ClientAnimationManager.getInstance().markRendered(active.animation, 0);
        } catch (RuntimeException exception) {
            fail("Character input or animation selection failed", exception);
        }
    }

    private static void startLoad(LocalPlayer player) {
        status = Status.LOADING;
        loadingStarted = System.nanoTime();
        long token = ++request;
        long generation = AssimpModelLoader.getResourceGeneration();
        Minecraft minecraft = Minecraft.getInstance();
        var level = minecraft.level;
        var manager = minecraft.getResourceManager();
        String requestedProfile = settings.profile();
        try {
            ResourceLocation profileLocation = new ResourceLocation(requestedProfile);
            CharacterProfile profile;
            CharacterVisualConfig shared=CharacterVisualSharing.forProfile(requestedProfile);
            if(shared!=null)profile=shared.profile();
            else try (var reader = manager.openAsReader(profileLocation)) {
                char[] text = new char[65537];
                int size = 0, read;
                while (size < text.length && (read = reader.read(text, size, text.length - size)) != -1) size += read;
                if (size == text.length) throw new IOException("Character profile exceeds 64 KiB");
                profile = CharacterProfile.read(new StringReader(new String(text, 0, size)));
            }
            ResourceLocation model = new ResourceLocation(profile.model());
            var loadedVisual=new java.util.concurrent.atomic.AtomicReference<>(shared);
            String expectedHash=shared==null?"resource":shared.modelHash();
            var loadDiagnostic=new java.util.concurrent.atomic.AtomicReference<>(new CharacterLoadDiagnostic(
                    requestedProfile,model.toString(),model.toString(),null,shared==null?null:shared.modelHash(),null));
            AsyncModelLoader.decodeAsync("character:" + requestedProfile + ":" + expectedHash + "@" + generation,
                    () -> {
                        var source=shared==null?null:CharacterVisualSharing.textureSource(requestedProfile);
                        if(source==null)source=CharacterVisualOverrides.asset(model.toString());
                        loadDiagnostic.set(loadDiagnostic.get().resolved(model.toString(),source));
                        var resolved=shared==null?null:CharacterVisualSharing.recoverLocalModel(requestedProfile,shared);
                        loadedVisual.set(resolved);
                        String resolvedModel=resolved==null?profile.model():resolved.profile().model();
                        var resolvedSource=CharacterVisualOverrides.asset(resolvedModel);
                        if(resolvedSource==null)resolvedSource=source;
                        loadDiagnostic.set(loadDiagnostic.get().resolved(resolvedModel,resolvedSource));
                        String hash=CharacterVisualSharing.modelHash(manager,resolvedModel);
                        loadDiagnostic.set(loadDiagnostic.get().hashed(hash));
                        if(resolved!=null&&!hash.equals(resolved.modelHash()))throw new IOException("Character asset hash mismatch: "
                                +resolvedModel+"; expected "+resolved.modelHash()+"; actual "+hash);
                        return CharacterVisualSharing.loadModel(manager,new ResourceLocation(resolvedModel));
                    })
                    .whenComplete((scene, exception) -> minecraft.execute(() -> {
                        if (token != request || !settings.enabled() || !settings.profile().equals(requestedProfile)
                                || minecraft.player != player || minecraft.level != level) return;
                        if (generation != AssimpModelLoader.getResourceGeneration()) { reload(); return; }
                        if (exception != null) { failLoad(loadDiagnostic.get().message("Cannot load"), exception); return; }
                        try {
                            if (scene == null || scene.getMeshes().isEmpty()) throw new IOException("Character model contains no meshes");
                            ClientRenderResources.checkGeneration();
                            var resolved=loadedVisual.get();
                            Binding replacement = new Binding(player, resolved==null?profile:resolved.profile(), scene, requestedProfile, resolved);
                            retire();
                            active = replacement;
                            if(shared!=null&&resolved!=null&&!resolved.equals(shared)
                                    &&shared.equals(CharacterVisualSharing.forProfile(requestedProfile))) {
                                try {
                                    CharacterVisualOverrides.save(requestedProfile,resolved);
                                    CharacterVisualSharing.stage(requestedProfile,resolved);
                                }catch(IOException persistenceFailure) {
                                    AssimpLoader.LOGGER.warn("Loaded repaired character {}, but could not persist its local model identity",
                                            requestedProfile,persistenceFailure);
                                }
                            }
                            failure = "";
                            status = Status.READY;
                            CharacterPackageClient.applicationReady(player.getUUID());
                            AssimpLoader.LOGGER.info("Local character ready: {} ({}) SHA-256={} source={} clips={} mode={}",
                                    replacement.profile.model(), settings.profile(), replacement.modelHash, scene.getSourcePath(),
                                    scene.getAnimations().size(), animationMode());
                        } catch (IOException | RuntimeException initializationFailure) {
                            failLoad(loadDiagnostic.get().message("Cannot initialize"), initializationFailure);
                        }
                    }));
        } catch (IOException | RuntimeException exception) {
            failLoad("Cannot load character profile " + settings.profile(), exception);
        }
    }

    private static void failLoad(String message,Throwable exception) {
        if(hasUsableBinding()) {
            failure=failureMessage(message,exception)+"; still displaying previous profile "+active.configuredProfile
                    +" [model="+active.profile.model()+"; source="+(active.scene.getSourcePath()==null
                    ?"resource:"+active.profile.model():active.scene.getSourcePath())+"; SHA-256="+active.modelHash+"]";
            status=Status.FAILED;fallbacks++;
            CharacterPackageClient.applicationFailed(active.player.getUUID(),failure);
            if(exception==null)AssimpLoader.LOGGER.warn(failure);else AssimpLoader.LOGGER.warn(failure,exception);
        }else {
            fail(message,exception);
        }
    }

    private static void fail(String message, Throwable exception) {
        retire();
        failure = failureMessage(message,exception);
        status = Status.FAILED;
        fallbacks++;
        var player=Minecraft.getInstance().player;if(player!=null)CharacterPackageClient.applicationFailed(player.getUUID(),failure);
        if (exception == null) AssimpLoader.LOGGER.warn(failure);
        else AssimpLoader.LOGGER.warn(failure, exception);
    }

    private static String failureMessage(String message,Throwable exception) {
        if(exception==null)return message;
        Throwable cause=exception;
        for(int depth=0;depth<16&&cause.getCause()!=null&&cause.getCause()!=cause;depth++)cause=cause.getCause();
        String detail=cause.getMessage();
        return detail==null||detail.isBlank()||message.equals(detail)?message:message+": "+detail;
    }

    @SubscribeEvent public static void renderTick(TickEvent.RenderTickEvent event) { worldRender = false; }

    @SubscribeEvent public static void renderStage(RenderLevelStageEvent event) {
        if (event.getStage() == RenderLevelStageEvent.Stage.AFTER_SKY) worldRender = true;
        else if (event.getStage() == RenderLevelStageEvent.Stage.AFTER_LEVEL) worldRender = false;
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void renderPlayer(RenderPlayerEvent.Pre event) {
        Minecraft minecraft = Minecraft.getInstance();
        if (!settings.enabled() || active == null || event.getEntity() != minecraft.player
                || active.player != minecraft.player || worldRender && minecraft.options.getCameraType().isFirstPerson()
                || active.player.isInvisible() || active.player.isSpectator() || active.player.isRemoved()) return;
        ClientRenderResources.checkGeneration();
        if (active == null || active.animation.isClosed()) return;
        var binding = active;
        var poses = event.getPoseStack();
        poses.pushPose();
        try (var edits=renderEdits(binding.player)) {
            if (worldRender && CharacterWorkbenchPose.frozen()) {
                var display = CharacterWorkbenchPose.position(binding.player, event.getPartialTick());
                var actual = CharacterWorkbenchPose.interpolatedPosition(binding.player, event.getPartialTick());
                poses.translate(display.x - actual.x, display.y - actual.y, display.z - actual.z);
            }
            var snapshot = cn.minerealms.assimploader.workbench.client.WorkbenchRuntime.pose(binding.scene,CharacterWorkbenchPose.pose(binding.animation, event.getPartialTick()));
            float yaw = CharacterWorkbenchPose.yaw(Mth.rotLerp(event.getPartialTick(), binding.player.yBodyRotO, binding.player.yBodyRot));
            var displayTransform = displayTransform(binding, yaw, snapshot, worldRender);
            cn.minerealms.rigworks.util.PoseTransforms.multiply(poses, displayTransform);
            int overlay = LivingEntityRenderer.getOverlayCoords(binding.player, 0);
            if (OculusEntityBufferCache.renderPosed(binding.animation, snapshot, poses, event.getPackedLight(), overlay, false)) {
                // posed path handled the draw
            } else {
                RENDERER.renderScene(binding.scene, binding.animation, poses, event.getMultiBufferSource(),
                        event.getPackedLight(), overlay, event.getPartialTick());
            }
            CharacterHeldItemRenderer.render(binding.player, binding.equipment, snapshot, poses,
                    event.getMultiBufferSource(), event.getPackedLight(), overlay);
            renderEquipmentLayers(new RenderView(binding.player, binding.profile, binding.scene, binding.animation,
                    binding.equipment, snapshot), poses, event.getMultiBufferSource(), event.getPackedLight(), event.getPartialTick());
            if (binding.animation.getModelInstance() != null) {
                var displayPosition = CharacterWorkbenchPose.position(binding.player, event.getPartialTick());
                var world = new Matrix4f().translation((float) displayPosition.x, (float) displayPosition.y,
                        (float) displayPosition.z).mul(displayTransform);
                AttachmentTrailRenderer.render(binding.animation.getModelInstance(), poses, event.getMultiBufferSource(),
                        event.getPackedLight(), world);
            }
            renderedPasses++;
            event.setCanceled(true);
        } catch (RuntimeException exception) {
            fail("Character rendering failed; restored vanilla player", exception);
        } finally {
            poses.popPose();
        }
    }


    private static Matrix4f rotationScale(float bodyYaw, CharacterProfile profile) {
        var matrix=new Matrix4f().rotateY((float) Math.toRadians(profile.modelYawDegrees() - bodyYaw)).scale((float) profile.scale());
        if(active!=null&&active.profile==profile)matrix.mul(active.visualRoot.matrix());
        return matrix;
    }
    static void applyVisualRoot(PoseStack poses,CharacterVisualConfig.Transform root) {
        poses.translate(root.x(),root.y(),root.z());
        poses.mulPose(new org.joml.Quaternionf().rotationXYZ((float)Math.toRadians(root.rx()),(float)Math.toRadians(root.ry()),(float)Math.toRadians(root.rz())));
        poses.scale(root.sx(),root.sy(),root.sz());
    }

    @SubscribeEvent public static void logout(ClientPlayerNetworkEvent.LoggingOut event) {
        reload();
        observedPlayer = null;
        observedLevel = null;
        worldRender = false;
    }
    @SubscribeEvent public static void shutdown(GameShuttingDownEvent event) { reload(); }

    @SubscribeEvent public static void commands(RegisterClientCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("assimploader").then(Commands.literal("character")
                .executes(context -> {
                    context.getSource().sendSuccess(() -> Component.literal(diagnostics().toString()), false);
                    context.getSource().sendSuccess(() -> Component.literal("Mode="+animationMode()+" RigPhysics="+physicsEnabled()
                            +" controller="+CharacterScriptRuntime.active()+" scriptFailure="+CharacterScriptRuntime.failure()),false);
                    if(active!=null&&active.ysm==null&&animationMode()==cn.minerealms.rigworks.RigWorksConfig.CharacterAnimationMode.DEFAULT)
                        context.getSource().sendSuccess(()->Component.literal("Default="+active.defaultMotion.lastSelection()
                                +" ankleError="+active.defaultMotion.maxLegError()+" handError="+active.defaultMotion.maxHandError()),false);
                    if(currentPhysics()!=null)context.getSource().sendSuccess(()->Component.literal(currentPhysics().statistics().toString()),false);
                    if(currentHandContacts()!=null)context.getSource().sendSuccess(()->Component.literal(currentHandContacts().statistics().toString()),false);
                    return 1;
                }).then(Commands.literal("menu").executes(context -> {
                    Minecraft.getInstance().execute(() -> cn.minerealms.assimploader.client.ui.LookDevNavigation.open(cn.minerealms.assimploader.client.ui.LookDevNavigation.Page.PLAYER));
                    return 1;
                })).then(Commands.literal("enable").executes(context -> {setPersistentEnabled(true);return 1;}))
                .then(Commands.literal("behavior_reload").executes(context->{CharacterAvatarBehavior.refresh();return 1;}))
                .then(Commands.literal("share").executes(context->{CharacterVisualSharing.shareCurrent();context.getSource().sendSuccess(()->Component.literal(CharacterVisualSharing.status()),false);return 1;}))
                .then(motionCommands())
                .then(modeCommands())
                .then(Commands.literal("physics")
                    .then(Commands.literal("on").executes(context->{setPhysicsEnabled(true);return 1;}))
                    .then(Commands.literal("off").executes(context->{setPhysicsEnabled(false);return 1;})))
                .then(Commands.literal("contacts")
                    .then(Commands.literal("on").executes(context->{setHandContactsEnabled(true);return 1;}))
                    .then(Commands.literal("off").executes(context->{setHandContactsEnabled(false);return 1;})))
                .then(Commands.literal("disable").executes(context -> {setPersistentEnabled(false);return 1;}))
                .then(Commands.literal("profile").then(Commands.argument("resource",net.minecraft.commands.arguments.ResourceLocationArgument.id()).executes(context->{
                    if(!cn.minerealms.rigworks.RigWorksConfig.tryUpdate(edit->edit.set(cn.minerealms.rigworks.RigWorksConfig.CLIENT.profile,
                            net.minecraft.commands.arguments.ResourceLocationArgument.getId(context,"resource").toString())))return 0;
                    refreshConfiguration();reload();return 1;
                })))
                .then(Commands.literal("ragdoll")
                    .then(Commands.literal("on").executes(context->{setRagdollOverride(true);return 1;}))
                    .then(Commands.literal("off").executes(context->{setRagdollOverride(false);return 1;}))
                    .then(Commands.literal("auto").executes(context->{setRagdollOverride(null);return 1;})))
                .then(Commands.literal("morph").then(Commands.argument("name",StringArgumentType.string())
                    .suggests((context,builder)->net.minecraft.commands.SharedSuggestionProvider.suggest(currentRig()==null?java.util.Set.of():currentRig().morphs().names(),builder))
                    .then(Commands.argument("weight",FloatArgumentType.floatArg(-4,4)).executes(context->{
                        if(currentRig()==null)return 0;
                        String name=StringArgumentType.getString(context,"name");
                        if(!currentRig().morphs().names().contains(name)) {context.getSource().sendFailure(Component.literal("Unknown character morph: "+name));return 0;}
                        currentRig().morphs().setWeight(name,FloatArgumentType.getFloat(context,"weight"));return 1;
                    }))))
                .then(Commands.literal("reload").executes(context -> {
                    reloadSaved();
                    context.getSource().sendSuccess(() -> Component.literal("Character resources will reload on the next client tick"), false);
                    return 1;
                }))));
    }

    private static void setPersistentEnabled(boolean enabled) {
        if(!cn.minerealms.rigworks.RigWorksConfig.tryUpdate(
                edit->edit.set(cn.minerealms.rigworks.RigWorksConfig.CLIENT.enabled,enabled)))return;
        refreshConfiguration();reload();
    }

    private static com.mojang.brigadier.builder.LiteralArgumentBuilder<net.minecraft.commands.CommandSourceStack> modeCommands() {
        var command=Commands.literal("mode");
        for(var mode:cn.minerealms.rigworks.RigWorksConfig.CharacterAnimationMode.values()) {
            command.then(Commands.literal(mode.name().toLowerCase(java.util.Locale.ROOT)).executes(context->{
                setAnimationMode(mode);
                context.getSource().sendSuccess(()->Component.literal("Character animation mode: "+mode),false);
                return 1;
            }));
        }
        return command;
    }

    private static com.mojang.brigadier.builder.LiteralArgumentBuilder<net.minecraft.commands.CommandSourceStack> motionCommands() {
        return Commands.literal("motion")
                .then(Commands.literal("play").then(Commands.argument("name",StringArgumentType.string())
                    .suggests((context,builder)->net.minecraft.commands.SharedSuggestionProvider.suggest(currentRig()==null?java.util.Set.of():currentRig().motions().names(),builder))
                    .executes(context->playMotion(context,false))
                    .then(Commands.argument("loop",com.mojang.brigadier.arguments.BoolArgumentType.bool())
                        .executes(context->playMotion(context,com.mojang.brigadier.arguments.BoolArgumentType.getBool(context,"loop"))))))
                .then(Commands.literal("stop").executes(context->{if(currentRig()==null)return 0;currentRig().motions().reset();return 1;}))
                .then(Commands.literal("pause").executes(context->{if(currentRig()==null)return 0;currentRig().motions().pause();return 1;}))
                .then(Commands.literal("resume").executes(context->{if(currentRig()==null)return 0;currentRig().motions().resume();return 1;}))
                .then(Commands.literal("seek").then(Commands.argument("seconds",com.mojang.brigadier.arguments.DoubleArgumentType.doubleArg(0,86400))
                    .executes(context->{
                        if(currentRig()==null || currentRig().motions().currentName()==null) {
                            context.getSource().sendFailure(Component.literal("No active character motion"));return 0;
                        }
                        currentRig().motions().seek(com.mojang.brigadier.arguments.DoubleArgumentType.getDouble(context,"seconds"));return 1;
                    })));
    }

    private static int playMotion(com.mojang.brigadier.context.CommandContext<net.minecraft.commands.CommandSourceStack> context,boolean loop) {
        String name=StringArgumentType.getString(context,"name");
        if(currentRig()==null || !currentRig().motions().names().contains(name)) {
            context.getSource().sendFailure(Component.literal("Unknown character motion: "+name));return 0;
        }
        currentRig().motions().play(name,loop);return 1;
    }

    @Mod.EventBusSubscriber(modid = cn.minerealms.rigworks.RigWorks.MODID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.MOD)
    public static final class Registration {
        @SubscribeEvent public static void registerReload(RegisterClientReloadListenersEvent event) {
            event.registerReloadListener((ResourceManagerReloadListener) manager -> Minecraft.getInstance().execute(LocalPlayerCharacter::reloadSaved));
        }
        @SubscribeEvent public static void loaded(ModConfigEvent.Loading event) {
            if (event.getConfig().getSpec() == cn.minerealms.rigworks.RigWorksConfig.CLIENT_SPEC)
                cn.minerealms.rigworks.RigWorksConfig.attachClient(event.getConfig(),Minecraft.getInstance()::execute);
            changed(event);
        }
        @SubscribeEvent public static void reloaded(ModConfigEvent.Reloading event) { changed(event); }
        private static void changed(ModConfigEvent event) {
            if (event.getConfig().getSpec() == cn.minerealms.rigworks.RigWorksConfig.CLIENT_SPEC) refreshConfiguration();
        }
    }
}
