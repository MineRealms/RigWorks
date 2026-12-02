# Unity Avatar Import Plan

Status: source conversion implemented; secondary motion acceptance under revision,
2026-12-02. Archive inspection, effective text Prefabs, FBX identities and the
source-to-Workbench handoff are implemented. See the dated runtime audit for
the exact tested artifacts and the remaining cross-loader/shader gates.

Usage: [Unity import guide](../guides/UNITY_IMPORT.md). Evidence:
[2026-12-01 validation](UNITY_IMPORT_VALIDATION_2026-12-01.md).

## Decision

RigWorks can add import-time conversion of Unity/VRChat avatars into ordinary
RigWorks assets. The existing engine can consume the resulting skeleton,
skinning, Morphs and sampled clips. The source converter reconstructs a bounded
subset of text Prefabs; Animator Controllers and VRChat components are not
executed.

Use two cooperating import paths:

1. The primary in-game path uses Java for archive/dependency/Prefab/material
   semantics and existing native Assimp for FBX. It emits ordinary assets once.
2. An optional Unity Editor worker remains a development oracle and exporter
   for solved Humanoid animation and supported build-time transformations.

The worker is a conversion tool. Reopening or playing a converted `.rig.zip`
must not require Unity, a VRChat SDK, the original package or package scripts.
Unity-specific code belongs in RigWorks. AssimpLoader should receive only
reusable scene, material, animation and solver improvements.

## Current Integration Points

| Existing part | Reuse or required change |
| --- | --- |
| `character/importing/AvatarImportRegistry.java` | Implemented path-based preparation, a serial import owner, progress, cancellation and resource cleanup. Unity inspection has a separate service because it does not produce a playable scene. |
| `character/importing/AvatarImportHandler.java` | Existing YSM/MMD byte-array handlers remain compatible; streaming handlers can override path preparation. The legacy byte reader remains bounded at 256 MiB. |
| `character/client/MmdAvatarInstaller.java` | Reuse the prepare/validate/publish/rollback pattern. Give each prepared import its own result instead of copying its singleton `pending` field. |
| `character/core/CharacterProfile.java` | Emit humanoid roles, neutral/reference calibration, paired model/head orientation, action mapping and timing. |
| Workbench asset/package storage | Publish normal assets and sidecars, then export the existing `.rig.zip` format. Import metadata is provenance, not a new playback mode. |
| Existing Morph, IK, spring and rigid-body solvers | Translate supported semantic data with explicit approximation warnings. Avoid applying baked constraints twice. |

Existing RigWorks output includes the model, textures, `profile.json`, optional
Rig/physics/equipment definitions and ordinary behavior data. Keep Unity
dependencies and conversion diagnostics separate from playback assets.

## Archive And Resource Graph

`.unitypackage` is a gzip-compressed TAR containing per-resource directories,
usually `pathname`, `asset`, `asset.meta` and optional previews. It is distinct
from VPM/UPM packages and from a built Unity AssetBundle. See the
[avatar-tools format reference](https://andrewaltimit.github.io/avatar/reference/unitypackage.html).

The implementation uses Apache Commons Compress 1.28.0 and SnakeYAML Engine 2.9,
relocated into a private nested library to avoid Minecraft/mod dependency ABI
conflicts. Stage members by archive key because `pathname` may arrive
after the asset. Store paths, hashes and metadata in the index, not texture/FBX
payloads in heap memory.

Index both resource files and serialized objects:

- Resource identity: normalized GUID and original asset path.
- Object identity: resource GUID plus signed 64-bit local fileID.
- References: object identity, target identity, reference kind and source field.
- Diagnostics: missing dependencies, unknown component types, duplicate GUIDs,
  conflicting paths, unsupported encodings and unresolved object references.

GUID locates a resource; fileID locates an object or subasset inside it. Keep
local-only references distinct from external references. An FBX fileID may
identify a mesh, material, Avatar or clip; resolving only its GUID is insufficient.

Enforce configurable compressed/expanded/member/count budgets while streaming.
Reject links, path traversal, absolute/drive/UNC paths, duplicate members and
cross-platform case collisions. Preserve source Unicode names and original
relative texture layout. A failed job owns and removes only its staging files.

Use a bounded YAML parser and explicit Unity document/object handling. Unity
YAML is not a general-purpose object-construction instruction. Binary Unity
assets outside the supported static subset need the worker or a clear failure.

## Effective Avatar Conversion

Select a Prefab/root explicitly. A package can contain multiple avatars,
accessories, sample scenes and dependencies. Selecting the first FBX is unsafe.

| Source data | Conversion policy |
| --- | --- |
| Prefab hierarchy and overrides | Resolve selected hierarchy, renderer references, local transforms, enabled state and material overrides. Nested/variant Prefabs need effective-instance resolution. |
| MeshRenderer / SkinnedMeshRenderer | Preserve mesh primitives, bind poses, bone order, weights and attachment transforms. Static props may remain rigid nodes. Merge only compatible primitives. |
| Humanoid Avatar / ModelImporter | Prefer Unity's actual role mapping and reference pose; source names are a fallback. Calibrate arbitrary bone axes rather than assuming Minecraft arms-down. |
| Coordinate system | Apply handedness, winding, normal/tangent and inverse-bind conversion consistently once. Normalize feet and optional height with uniform scale; default height can follow RigWorks' 1.85-block authoring convention. |
| BlendShapes | Preserve names, vertex deltas, source neutral weights and sampled curves. Account for Unity weight units and multi-frame shapes; do not assume every shape is a single 0..100 target. |
| Material / texture references | Read original material parameters and imported texture semantics. Map base color, alpha, normal, emission and supported PBR channels through adapters. Report unsupported shader effects and UV sets. |
| Generic AnimationClip | Convert supported transform/Morph curves; bake constraints and imported settings when needed. |
| Humanoid AnimationClip | Evaluate with a compatible Unity Avatar and sample the solved transforms. Muscle curves are not ordinary bone Euler channels. |
| Avatar Descriptor | Convert supported blink, eye-look, viseme and expression metadata to ordinary RigWorks controls. Actual voice-driven lip sync needs an explicit runtime input provider. |
| PhysBone / colliders | Convert supported chains/colliders to available solvers. Gravity, stiffness and damping are not interchangeable numeric parameters between engines. |

Choose GLB as the first generated scene carrier because the current MMD path
already publishes it, with ordinary sidecars for data the carrier cannot hold.
FBX is also a possible future output, not a requirement for runtime support.

Material adapters must distinguish Unity Standard/URP, lilToon, Poiyomi and
unknown shaders. Copying HLSL or changing a material's shader name does not
implement its lighting in Minecraft. Texture color space, packed channels,
normal convention, tint, UV transform, transparency and render order all matter.
Generic AssimpLoader material extensions should be introduced only for an
identified missing capability.

For clips, retain root-motion policy, looping and action timing separately from
sampling. Start with configurable 30/60 Hz sampling, collapse constants and
reduce keys within stated positional/angular/Morph tolerances. Player movement
and attack clocks remain the authorities for synchronized actions.

## Controllers, Physics And Scripts

VRChat has layered controllers and built-in/custom parameters; extracting an
animation list does not reproduce the avatar's behavior. Translate a bounded
subset of transitions, masks, blend trees, parameters and expression toggles
into RigWorks data. Expose customization through JSON and existing behavior /
KubeJS hooks, using Java for shared evaluation and validation.

Document separately the initial unsupported behavior: arbitrary C# callbacks,
VRChat networking, tracking systems, shader animation, material swaps without
a target binding, and unimplemented controller behaviors. Unsupported features
must appear in a conversion report instead of silently becoming successful imports.

PhysBones provide secondary motion plus interactions such as grabbing and
posing. RigWorks can approximate supported hair/skirt chains; it does not
currently promise the same interaction, stretch, squash or collision behavior.
See the [official PhysBones documentation](https://creators.vrchat.com/common-components/physbones/).

Unknown component data must remain discoverable in diagnostics even when the
SDK type is missing. SDK/Modular Avatar/NDMF transformations require their real
dependencies and an explicit worker build stage; silently dropping those
components can produce a different avatar hierarchy.

## Worker, Cache And Performance

Support importing a user-selected object from an already open project as well
as a dedicated conversion project. Never inject arbitrary downloaded scripts
into the user's normal project. Archive inspection can run without executing
C#; worker execution uses a dedicated workspace and known dependencies.

VRChat's currently documented Editor is 2022.3.22f1. The open Unity 6.6 project
is useful for local preview/extraction, but does not prove SDK/build compatibility.
The installed `com.unity.pipeline` integration supports Unity 6; the 2022.3
worker needs its own compatible Editor C# entry point or batch bridge.
See [VRChat's current-version page](https://creators.vrchat.com/sdk/upgrade/current-unity-version/).

Key caches by source contents, selected object, resolved dependency hashes,
import settings, worker/converter versions and conversion options. Write a
complete validated result in staging, then atomically publish it. Interrupted
or cancelled imports retain the current avatar and never add a broken profile.

Keep conversion off the render thread, bound concurrent jobs and stream large
payloads. Do not perform archive scans, YAML parsing, Unity RPC or source
conversion per frame. Deduplicate textures/materials by content and semantics;
retain sparse Morph data and merge compatible draw primitives. Report actual
mesh/submesh, material, texture-memory, bone and animation budgets before import.
No new native dependency is needed for TAR/YAML inspection.

## Implementation Order And Gates

| Phase | Deliverable | Required gate |
| --- | --- | --- |
| P0 | Path-based import job; inspect/extract/analyze; GUID/fileID graph; dependency report and avatar selection | Synthetic malformed archives, ordered/unordered entries, missing SDK, collisions, bounded memory and cancellation; existing YSM/MMD unchanged. |
| P1 | Static supported subset and Unity worker mesh/skeleton/material export into a small shared intermediate representation | Bind-pose vertex/bounds comparisons, stable node IDs, correct texture/subasset references and explicit missing-feature report. |
| P2 | Humanoid mapping, source clips, Morph defaults and sampled animation | Numeric end-effector/pose checks at selected frames; no duplicate root transform, reversed knees, fixed closed eyes or feet below Y=0. |
| P3 | Descriptor expressions, supported secondary physics and controller subset | Per-feature fixtures; unsupported behaviors remain visible; no baked/live constraint duplication. |
| P4 | Workbench preview, per-model overrides, transactional installation and `.rig.zip` round trip | Reload the converted package without Unity or source package; error/cancel/reimport retains the last working avatar. |
| P5 | Actual Minecraft validation and performance budget | Supported Forge/NeoForge clients, current AssimpLoader, Oculus, real player actions, equipment and first person; warm texture wait and Rosetta evidence. |

### Current Progress

- P0: implemented. The LookDev page provides candidate selection, diagnostics,
  asset lists, report export and cancellation. The CLI also performs explicit
  extraction. Synthetic malformed-input and import-lifecycle tests pass on
  Forge 1.20.1 and NeoForge 1.21.1. The source-to-Workbench handoff was exercised
  in the NeoForge client, including import queued during its initial scan.
- P1: worker prototype tested with controlled meshes and VoidLily. Geometry,
  bind poses, compacted skin slots, stable names, supported materials and Morph
  defaults export through pinned UnityGLTF 2.25.1. The report preserves source
  shader and Humanoid metadata. Source conversion now has recursive effective
  Prefabs, variants, stripped aliases, array/property overrides and add/remove
  operations. Modern FBX IDs use the verified Unity xxHash64 rule; binary FBX
  OO connections recover original Morph order/defaults. A streaming GLB writer
  preserves skinning, sparse Morphs and source overrides with PBR adapters.
  The first avatar assembler supports one direct FBX skeleton, complete
  Humanoid metadata and exposed hierarchy. Other import settings fail clearly.
- P2: Humanoid mapping, Morph defaults and optional sampled Humanoid worker clips
  are tested with controlled fixtures. Text source AnimationClip BlendShape
  curves now support Hermite/step tangents and 30 Hz sampling. Transform,
  visibility, Muscle, weighted/compressed and binary curves remain unsupported
  and are diagnosed. VoidLily's acceptance package contains no source clips.
  Arms-down calibration uses actual skin bind matrices; live movement, shaders
  and physics are recorded separately in the runtime audit.
- P3: bounded approximate secondary motion is implemented for weighted,
  name-recognized hair and skirt bones using Bullet gravity and limited joints.
  The v12 VoidLily package selects 109 hair and 1 skirt bone, with linked rear
  hair chains and coarse torso collision proxies. This does not
  translate Unity PhysBone interaction/cloth semantics. Controllers, expression
  behavior, arbitrary C# and other source components remain unconverted.
- P4: the explicit `unityPackageAvatar` CLI generates a normal preview avatar
  ZIP with a RigWorks extension and profile. The VoidLily ZIP passed formal
  Workbench export/import with unchanged model hash and visual configuration.
  Source Morph defaults remain intact. Automatic GUI-to-Editor handoff,
  authoring overrides and end-to-end client installation remain pending for the
  Editor path. The source-conversion UI now opens its validated cached ZIP in
  the normal Workbench import flow. Cache identity includes model/material/meta
  contents, selection, converter version, height and import mode. Closing the
  page cancels conversion and defers archive cleanup until the reader releases it.
- P5: NeoForge 1.21.1 with Iris 1.8.12, Sodium 0.6.13 and
  Complementary Unbound r5.3 exercised source handoff, texture-ready,
  mode-cycle, GPU/CPU position parity and automated movement checks. The v5
  and v6 numerical passes were rejected by actual hair deformation screenshots.
  v12 completed movement/debug checks, and its Iris shader toggle retained
  visible textured geometry. Forge 1.20.1 with Oculus remains unverified live.
  See the audit for the measured scope and remaining gates.

Start P1/P2 with VoidLily and a small controlled Generic/Humanoid fixture.
Add fixtures with a nested Prefab, accessory skeleton, nonzero Morph default,
missing dependency and PhysBone chain before claiming general VRChat support.

### Source Conversion Follow-ups

- Repeat live acceptance on Forge/Oculus and with shaders disabled; exercise
  first person, equipment, reload, reimport and recovery. The accepted run used
  the reconstructed source fixture documented in the runtime audit.
- Resolve additional importer generations/settings, embedded FBX materials,
  added renderer/mesh references, multiple model skeletons and optimized nodes.
- Extend source Morph clips and add Transform/visibility clips; handle Humanoid Muscle
  animations with a separate solver or optional Editor bake, never Euler aliases.
- Add Descriptor blink/viseme/eye-look, supported controller/parameter/menu
  data and PhysBone adapters as ordinary RigWorks behavior/physics definitions.
- Improve exact shader/texture importer adapters, UV1, per-map UV transforms,
  normal encoding/strength and unsupported image formats.
- Keep native work driven by measured expensive tasks. GPU deformation and
  tangent generation address the observed Iris CPU hot path; no new C++ module
  was justified, and the heavy FBX parser already uses native Assimp.

## Evidence From The Open VoidLily Project

The live Unity 6000.6.11f1 Editor contains
`Assets/VoidLily/VoidLilyScene.unity` and the `VoidLily_V3` root. Inspection found
22 renderers and 35 distinct materials, mostly Hidden/lilToon shaders. Unity's
Inspector shows missing script references and a missing GestureManager Prefab.
These are concrete dependency gaps, not proof that the source geometry is bad.

For the requested Unity-only preview, generated material copies use
`Universal Render Pipeline/2D/Mesh2D-Lit-Default`; 27 have source main textures,
and the other eight originally had no main texture. All 35 materials resolve to a
supported shader, with no null material slots. Original materials remain intact.
The saved scene restore point is
`Assets/RigWorksPreview/VoidLily_20261130_153351/Before.unity`.
This is a preview repair, not a RigWorks conversion. Use original material
assets, not these simplified preview copies, as the conversion source.

## Research Notes

- [Unity 2022.3 serialized text format](https://docs.unity3d.com/2022.3/Documentation/Manual/FormatDescription.html): object IDs, class tags and references.
- [Unity 2022.3 package export manual](https://docs.unity3d.com/2022.3/Documentation/Manual/AssetPackagesCreate.html): the UI includes an "Include all scripts" option. It is not an `IncludeAllScripts` enum member in the checked `ExportPackageOptions` API; do not conflate the UI and API.
- [VRChat Animator parameters](https://creators.vrchat.com/avatars/animator-parameters/): source inputs and controller semantics need adaptation to Minecraft inputs.
- [AssetRipper](https://github.com/AssetRipper/AssetRipper): useful reference for serialized Unity resources/project reconstruction, currently GPL-3.0; avoid treating its source as a drop-in dependency without a license decision.
- [AssetStudio](https://github.com/Perfare/AssetStudio): useful reference for mesh/animation extraction from serialized assets and AssetBundles; MIT, with the original repository archived since 2023-01-21. It is not the primary reader for a source `.unitypackage`.
- The referenced avatar-tools reader buffers its full archive. Reuse its format findings, not that memory strategy.

The original shader preview was inspected live with zero errors and 17 existing
warnings at that time. Worker development subsequently encountered and fixed
C# compile errors; source lilToon import errors also appeared during dependency
refresh. The final geometry export ran with compilation healthy. See the dated
validation record for exact scope, counts and remaining gaps. Subsequent
Minecraft checks are recorded in the [runtime audit](UNITY_SOURCE_RUNTIME_AUDIT_2026-12-02.md).
