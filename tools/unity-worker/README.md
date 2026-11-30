# Unity Avatar Worker

Optional Editor-only source exporter for Unity 2022.3 and Unity 6. It exports the
selected effective hierarchy through Khronos UnityGLTF, including meshes,
skinning, supported materials/textures and Morph targets. The source scene and
assets are not edited.

Worker 0.2 produces `model.glb` and `rigworks-unity-source.json`, with optional
sampled Transform/Morph and solved Humanoid clips. It does not yet produce a
completed RigWorks avatar ZIP. Controllers, constraints, PhysBones, contacts,
expression behavior and arbitrary C# remain unsupported. No
VRChat/NDMF/Modular Avatar build pipeline is run.

## Setup

Use a dedicated conversion project with source dependencies you trust. Installing
or importing a Unity package can compile/run its Editor scripts before this
worker runs; this exporter is not a sandbox for an untrusted Unity project.
Inspect `.unitypackage` archives in RigWorks first. Retain the original material
assets, rather than using preview-only shader replacements as export input.

Install UnityGLTF's released **2.25.1**, pinned to release commit
`83f59f16035fc4c45343b16ca65088573a12f671`, then this folder as a local UPM package.
For example, add these entries to the conversion project's existing
`Packages/manifest.json` dependencies:

```json
{
  "org.khronos.unitygltf": "https://github.com/KhronosGroup/UnityGLTF.git#83f59f16035fc4c45343b16ca65088573a12f671",
  "cn.minerealms.rigworks.unity-worker": "file:H:/MinecraftMods/RigWorks/tools/unity-worker"
}
```

The example is a dependency fragment, not a replacement manifest. UnityGLTF is
MIT licensed and declares Unity 2022.3 as its minimum version. The worker rejects
other UnityGLTF versions until their APIs and output are validated. No Unity or
third-party source is vendored in this tool.

## Export

1. Open the desired scene and select the avatar hierarchy root explicitly. Keep
   the intended neutral pose; an A/T pose is not automatically an arms-down pose.
2. Choose **Tools > RigWorks > Export selected avatar source...** and select an
   output parent outside `Assets`, `Packages` and `Library`.
3. The worker publishes a new `rigworks-unity-<UTC timestamp>` directory only
   after GLB validation and report writing. Failures remove their own staging.
4. Review report warnings and the GLB before converting it to a RigWorks profile.

Alternatively, **Tools > RigWorks > Export selected avatar (1.85 + clips)...**
normalizes visible neutral geometry to a uniform 1.85-unit height, grounds its
lowest vertex and requests associated clips at 30 Hz. Normalization uses an
owned parent, preserving original meshes, bind poses, animation channels and
source transforms. The report records its exact bounds, scale and offset.

For an already loaded root, Unity Pipeline/C# callers can use:

```csharp
RigWorks.UnityWorker.RigWorksAvatarWorker.ExportSelectedTo("H:/Exports/voidlily-source");
// Or use a GlobalObjectId from the loaded scene:
RigWorks.UnityWorker.RigWorksAvatarWorker.ExportByGlobalId(rootGlobalObjectId, outputDirectory);
// Normalized geometry plus explicit 60 Hz clip export:
RigWorks.UnityWorker.RigWorksAvatarWorker.ExportNormalized(root, outputDirectory, 1.85f,
    new RigWorks.UnityWorker.UnityAnimationExportOptions { SampleRate = 60 });
```

`BatchExport` is an `-executeMethod` entry point with `-rigworksRoot <GlobalObjectId>`
and `-rigworksOutput <new directory>`. The target scene must already be loaded;
this entry point deliberately does not import packages or open scenes implicitly.
Use the matching Editor version and a dedicated worker project.

## Output Contract

`rigworks-unity-source.json` version 1 is an import-time report, not a playback
dependency or a `profile.json`:

| Field | Meaning |
| --- | --- |
| `format`, `version`, `workerVersion`, `unityVersion`, `exporter` | Versioned conversion provenance. |
| `model`, `modelSha256`, `modelBytes` | Relative GLB carrier and its content identity. |
| `nodes[]` | Stable unique exported names, source hierarchy paths/GlobalObjectIds, GLB node indices, original and emitted local TRS. |
| `humanoid.<role>` | Actual Unity Humanoid mapping to exported node name/index, with observed neutral local XYZW quaternion. Generic rigs require explicit role mapping. |
| `meshes[]` | Vertex/submesh/bone counts, material IDs, bounds, Morph names/frame weights and current neutral weights. |
| `materials[]` | Source shader, validation flag, texture semantics/color space, UV transforms and dimensions. |
| `clips[]` | Inventory or sampled output: timing, looping, binding root, emitted name, channels, samples and exported/partial/unsupported status. |
| `normalization` | Optional generated root, target/source height, neutral bounds, uniform scale and feet offset. |
| `warnings[]` | Missing scripts, approximated shaders, unsupported behavior and conversion gaps. |
| `rigWorksAvatarComplete` | Always `false` in this starter. |

`neutralRotation` is the exact quaternion emitted by UnityGLTF, in glTF local
coordinates. It is **not** RigWorks `referenceRotation` or `nativeRotation`.
`poseKind: current_scene_pose` and `calibrationStatus: uncalibrated` make this
distinction explicit. Preserve this data for later calibration and end-effector
validation. The geometry-only overload removes root local translation and
retains source local rotation/scale. `ExportNormalized` adds uniform height/feet
normalization; it does not calibrate anatomical axes. Ancestor transforms
outside the selected root are excluded.

The worker builds a render-only preview hierarchy with new native Unity
components; it never clones source MonoBehaviours, Animator controllers,
constraints, physics components, audio or animation events. Original meshes and
textures are read by the exporter; materials are copied in memory. Unique names
are derived from hierarchy names and sibling indices, so duplicate source names
are supported, and identical hierarchies produce identical exported names.

Initially hidden renderers are omitted, with a diagnostic, because expression
visibility toggles are not converted. UnityGLTF exports the final frame of a
multi-frame BlendShape; these cases receive an approximation warning. Missing
weighted skin bones or material slots fail the job instead of publishing broken
geometry. Unused bone slots are compacted in an owned mesh copy, with weights
and bind poses remapped together; original meshes remain unchanged. Unity's
borrowed weight-array views are copied before changing that owned mesh.

No custom UnityGLTF plugins or registered static exporter callbacks are accepted.
All exporter feature plugins are disabled for this stage. Source C#, DLLs,
animation events and component payloads are not copied to output. Behavior
diagnostics contain type names only. Limits are 32,768 nodes, 128 hierarchy levels,
4 million renderer vertices, 8 million Morph vertex deltas, 4,096 materials,
64 million distinct texture pixels and a 1 GiB GLB.
UnityGLTF still uses in-memory export buffers; these are import-time limits, not
a streaming-memory guarantee.

## Sampled Clips

`Export(root, output)` stays geometry-only. Pass `UnityAnimationExportOptions`
to the overload, or to `ExportNormalized`, to request sampled clips. A null
`Sources` list discovers clips referenced by Animator/legacy Animation components.
For a selection independent of controllers:

```csharp
var options = new RigWorks.UnityWorker.UnityAnimationExportOptions {
    SampleRate = 60,
    Sources = new[] { new RigWorks.UnityWorker.UnityAnimationSource(clip, bindingRoot) }
};
RigWorks.UnityWorker.RigWorksAvatarWorker.Export(root, outputDirectory, options);
```

Generic Transform/Morph curves are copied into sanitized clips targeting the
render-only hierarchy. Humanoid muscle curves require a valid matching Human
Avatar; a temporary native Animator and manually evaluated ClipPlayable solve
the pose on the copy. Controller transitions, foot/playable IK, constraints and
source callbacks are not evaluated. Source events are stripped. Material/object
references, visibility and unsupported component tracks are diagnosed and
omitted. Clips with no supported channels are not emitted.

Sampling supports exactly 30 or 60 Hz, retains the final time and avoids duplicate
float endpoint keys. Quaternion signs remain continuous; Morph values use the
exported shape's frame weight. Selected-root translation is relative to the
first sample. It does not drive Minecraft movement. Looping and source timing
remain in the report for action authoring. This stage does not perform lossy
key reduction; sample budgets bound the one-time conversion cost.

Default limits are 64 clips, 300 seconds per clip, 18,001 frames per clip, 8,192
bindings per clip, two million source keys and four million sampled scalar
values. Invalid budgets fail; individual unsupported clips retain their reason
in the report. A source expression named `Sleep` is not automatically a
Minecraft sleeping pose. Map actual body-motion clips explicitly after
calibration; Morph-only clips are excluded from automatic body-action hints.

## Validation

The geometry exporter compiled and ran in Unity 6000.6.11f1 with pinned
UnityGLTF 2.25.1. Fourteen fixture checks passed through Unity Pipeline's `script run`
entry point: stable duplicate names/source preservation, skin/Morph defaults,
missing material cleanup, unused missing-bone compaction and weighted
missing-bone rejection, normalized static/skinned bounds, animation samples and
Humanoid evaluation. Tests live under `Tests/Editor`; add
`"testables": ["cn.minerealms.rigworks.unity-worker"]` to the conversion
project's manifest to expose the assembly in Unity Test Runner. Test Runner
discovery itself was not exercised in the live project.

VoidLily's original Prefab exported 22 renderers, 312 nodes, 35 materials and 172
source Morphs. The resulting GLB loaded through the actual AssimpLoader; its
bind bounds differed from Unity's baked bounds by at most about 0.00044 source
units. The [dated validation record](../../docs/development/UNITY_IMPORT_VALIDATION_2026-12-01.md)
records source/hash, counts, known errors and exact verification limits.

VoidLily's normalized sample also exported 13 expression/shape clips which the
actual engine loaded. Fourteen accessory visibility clips were diagnosed as
unsupported. These are source expressions, not Minecraft locomotion presets.

Normalized output with all 21 Humanoid roles can be passed to the Java
`unityPackageAvatar` task. It uses actual imported skin bind matrices for a
separate arms-down/head-forward calibration, then creates and reimports an
ordinary preview avatar ZIP. See [the package guide](../../docs/guides/UNITY_IMPORT.md#build-a-preview-avatar-package).
The worker report's local rotations are not calibration inputs.

Unity 2022.3 compilation, avatar-specific contact validation,
shader equivalence and Minecraft gameplay remain separate gates. A successful GLB
write does not establish controller, physics or player-action compatibility.

## API Sources

- [UnityGLTF 2.25.1 release](https://github.com/KhronosGroup/UnityGLTF/releases/tag/release/2.25.1)
- [Pinned package metadata](https://github.com/KhronosGroup/UnityGLTF/blob/83f59f16035fc4c45343b16ca65088573a12f671/package.json)
- [Public ExportContext / GLTFSceneExporter API](https://github.com/KhronosGroup/UnityGLTF/blob/83f59f16035fc4c45343b16ca65088573a12f671/Runtime/Scripts/GLTFSceneExporter.cs)
- [Morph export implementation](https://github.com/KhronosGroup/UnityGLTF/blob/83f59f16035fc4c45343b16ca65088573a12f671/Runtime/Scripts/SceneExporter/ExporterMeshes.cs)
- [UnityGLTF license](https://github.com/KhronosGroup/UnityGLTF/blob/83f59f16035fc4c45343b16ca65088573a12f671/LICENSE)
