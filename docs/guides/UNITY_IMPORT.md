# Unity Avatar Import

RigWorks can convert a supported source `.unitypackage` into an ordinary
avatar ZIP inside Minecraft. Java handles the archive, Prefab and material
semantics; the existing native Assimp importer reads FBX geometry. Conversion
runs once and is cached on disk. Unity Editor is optional.

## Supported Scope

| Tool | Available output | Current boundary |
| --- | --- | --- |
| RigWorks package inspection | Streaming `.unitypackage` extraction, GUID/fileID graph, avatar candidates, missing dependencies and JSON reports | Does not reconstruct the effective avatar or install a player profile. |
| In-game source conversion | Effective text Prefab, one FBX skeleton, skinning, neutral Morph weights, source material adapters, 21 Humanoid roles and a normal `.rig.zip` | Binary FBX with `fileIdsGeneration=2`, complete ModelImporter Humanoid mapping, unoptimized hierarchy; see limits below. |
| Optional Unity worker | GLB meshes, skinning, supported textures/materials, Morph defaults, stable node names, Humanoid mapping and optional sampled clips | Shader approximation, avatar-specific animation checks, calibration and behavior support remain separate gates. |
| Existing RigWorks model import | Open the generated GLB in the normal Workbench | Role mapping, reference axes, feet/height, equipment and behavior still need authoring before gameplay acceptance. |

Unity packages, VPM packages and AssetBundles are different inputs. The package
reader accepts the traditional gzip/TAR `.unitypackage` format. It does not
install dependencies or run source C#, DLLs or Editor scripts.

## Inspect A Package

Press `L`, then open **RigWorks > Unity import**. Use **Open package**, review
**Avatars**, **Diagnostics** and **Assets**, and select the intended avatar.
**Save report** writes a report under `rigworks/import-reports/` in the game
directory. Selecting a candidate does not apply it to the player.

Inspection runs off the render thread, supports cancellation, and releases its
temporary extraction when the page closes or another package is selected.
Missing SDK scripts, unresolved FBX subassets, nested Prefabs and binary
serialized assets are reported rather than silently discarded.

## Convert In Minecraft

Select an entry under **Avatars**, then **Import avatar**. The converter writes
a validated ZIP under `rigworks/cache/unity-avatars/` and opens it in the normal
Workbench avatar import flow. The working player profile is retained until
that flow applies a valid avatar. Height defaults to 1.85 blocks with uniform
scaling and feet alignment. Choose `DEFAULT` for Minecraft body actions.

**FBX content only** is an explicit reduced import: it keeps one directly
referenced Humanoid FBX instance, its transforms, active renderers, material
slots and neutral BlendShape overrides. Nested Prefabs and added objects or
components are excluded and recorded in provenance. Use this for source packs
whose optional assembly/behavior Prefabs are unavailable. It can omit authored
accessories; it does not reconstruct missing content. Full Prefab mode reports
missing source Prefabs as errors.

Current conversion boundaries:

- One FBX skeleton; binary FBX, modern deterministic imported-object IDs and
  an exposed, unambiguous node hierarchy. Optimized or pivot-helper hierarchies
  and unsupported import settings fail with source context.
- Source `.mat` slots, Standard/URP inputs and approximate saved lilToon/Poiyomi
  inputs. Base color, alpha, normals, emission, AO and metallic/smoothness
  channels are supported. Shader-specific lighting, MatCap and outlines are
  not reproduced. UV0 is available; UV1 and differing per-map UV transforms
  require additional adapters.
- BlendShape source order and neutral weights are retained, including verified
  Blender FBX aliases. Text `.anim` BlendShape curves support Hermite/step
  tangents and Unity percentage weights, sampled at 30 Hz into selectable clips.
  Transform, visibility, Muscle, weighted/compressed and binary clips remain
  unsupported by this path and produce diagnostics. The optional Editor worker
  can sample supported solved clips.
- Controllers, expressions behavior, PhysBones, contacts, Modular Avatar/NDMF
  build steps and arbitrary C# remain unconverted. Diagnostics accompany the
  package; no source scripts run inside Minecraft.

Named, weighted hair/bang/ponytail and skirt/dress bones receive an approximate
gravity setup using the existing Bullet solver. It is limited to 112 hair and
32 skirt bones within a 120-body authoring budget, eight 1/120-second substeps
per update and coarse head/torso/hip/thigh contacts. Remaining bones retain
animation. The generated physics option and
definition are editable through the normal avatar workflow. This is bone
secondary motion; it does not reproduce source PhysBone parameters, grabbing,
cloth stretching or a cloth mesh solver. Unrecognized bone names require
manual physics authoring.

Converter `source-fbx-prefab-12` preserves chain lengths and caps global
rotation changes to 0.14 radians for hair and 0.18 for skirts. Springs account for
body inertia and gravity; abrupt root turns reset attached bodies. Earlier
converted packages retain their authored settings: reconvert them to receive
these conservative defaults. The reusable physics `maxPoseAngle` field defaults
to pi for existing definitions and does not constrain active ragdolls.
Generated bodies use `ROTATION`: chain roots attach to the animated parent,
and descendants attach to the preceding simulated link. Parent-first anchor
projection preserves link lengths across pose changes and skipped simulation
substeps. Unlinked ROTATION bodies pivot at the animated bone origin. VoidLily
now includes 109 weighted hair bones, including the previously omitted rear
hair chains; reconvert older packages to regenerate their physics definition.

The cache includes source contents, `.meta` bytes, selected object, converter
version, height and import mode. A repeated import verifies and reuses the ZIP.
The resulting avatar contains portable model/textures and ordinary RigWorks
configuration; playback does not read the original Unity package.

The equivalent offline entry point is:

```powershell
.\gradlew.bat ':1.21.1-neoforge:unityConvert' `
  '-PunityPackage=G:/Avatars/Avatar.unitypackage' `
  '-PunityAvatarOutput=build/unity-source/avatar.rig.zip' `
  '-PunityCandidate=0' '-PunityHeight=1.85' `
  '-PassimpLoaderDir=H:/MinecraftMods/AssimpLoader' --console=plain
```

Set `-PunityMode=fbx` for the explicit FBX-only projection; the default is
`prefab`. `unityYamlNodes` also applies here. Source conversion uses a 768 MiB
CLI heap, streams geometry BIN to disk, copies suitable PNG images and
normalizes JPEG images to PNG. Images requiring channel conversion are processed one
material at a time with pixel/byte budgets. These are resource limits, not a
measured performance guarantee.

## Runtime Materials And Performance

The standalone AssimpLoader bounds decoded source images to one quarter of
`textureCacheSizeMB` and prepared material planes to three quarters, including
queued work and debug views. Each scene targets at most 128 MiB of planes and
2048 pixels per dimension, reduced further for many materials. Constant PBR
planes remain small. Source dimensions are checked before subsampled decoding.
Failures log the affected image/material; a missing map is distinct from a
material still preparing.

Iris/Oculus world draws retain the shader pack's ENTITY format and pass state.
With GL 4.3, `gpuSkinningEnabled` and `computeSkinningEnabled`, posed buffers
update bone skinning and tangents on the GPU. Large Morph libraries use a
bounded bind-geometry cache updated when weights change. CPU submission remains
the fallback for unsupported capabilities or exhausted budgets. Existing config
files can retain `computeSkinningEnabled=false`; new configs enable it.

See the [runtime audit](../development/UNITY_SOURCE_RUNTIME_AUDIT_2026-12-02.md)
for tested versions, evidence and remaining acceptance gates. Successful GPU
dispatches alone do not establish correct pixels or a particular frame rate.

For inspection without launching Minecraft:

```powershell
.\gradlew.bat ':1.21.1-neoforge:unityInspect' `
  '-PunityPackage=G:/Avatars/Avatar.unitypackage' `
  '-PunityReport=build/unity-inspection/avatar.json' `
  '-PassimpLoaderDir=H:/MinecraftMods/AssimpLoader' --console=plain
```

Optional properties:

| Property | Meaning |
| --- | --- |
| `unityExtract` | New output directory for reconstructed `Assets`/`Packages` files and `.meta` files. Existing directories are not overwritten. |
| `unityStaging` | Parent of the job's temporary extraction directory. |
| `unityCandidate` | Candidate index to record in the report. |
| `unityYamlNodes` | Explicit YAML node budget, at most 8,000,000. |

The task also exists on `1.20.1-forge`. Quote task names and `-P...` arguments
when invoking Gradle from PowerShell. Reports use create-new semantics; choose a
new report path for each run.

## Resource Budgets

The `[unityImport]` section of `rigworks-client.toml` configures compressed,
expanded, single-member, entry-count, metadata and YAML limits. Defaults include:

| Limit | Default |
| --- | --- |
| Compressed package | 2 GiB |
| Total expanded data | 8 GiB |
| One member | 1 GiB |
| Archive entries | 100,000 |
| Metadata member | 2 MiB |
| One YAML resource | 16 MiB |
| Total YAML bytes | 64 MiB |
| YAML nodes | 2,000,000 |
| One deferred `.anim` clip | 1 MiB / 100,000 YAML events |
| Total deferred animation reads | 16 MiB |

Payloads stream to disk. Graph objects still consume heap, so a very large YAML
resource can reach the node budget even when its package is small. A budget
failure identifies the limit; raise it deliberately after checking the source.
Animation bodies are excluded from initial graph inspection; their object
references remain unresolved until a clip is explicitly decoded during
conversion.
The CLI task uses a 512 MiB heap. Archive links, escaping paths, duplicate or
case-colliding names and invalid object identities are rejected independently
of these budgets.

## Export From Unity

The [optional Editor worker](../../tools/unity-worker/README.md) is a local UPM
package. It uses pinned Khronos UnityGLTF 2.25.1 and requires a project where the
desired avatar is already imported. Use the source's matching Unity/SDK setup
when effective build behavior matters. Installing a package into Unity can
execute its Editor code; the static RigWorks inspector does not authorize or
perform that step.

Select the original avatar root and choose
**Tools > RigWorks > Export selected avatar source...**. The worker writes a new
directory containing:

```text
model.glb
rigworks-unity-source.json
```

Use **Export selected avatar (1.85 + clips)...** for uniformly scaled and
grounded geometry with 30 Hz source clips. The API also supports 60 Hz and
explicit clip selection. Transform/Morph curves and valid-Avatar Humanoid poses
can be sampled. Events, object/material references and visibility tracks are
omitted with diagnostics. Controllers and constraints are not evaluated.

The report links source hierarchy identities to unique exported node names and
records Unity's actual Humanoid mapping. Its `neutralRotation` is the emitted
local quaternion, not a ready-made RigWorks `referenceRotation` or
`nativeRotation`. Calibrate against imported skin bind data as described in
[Custom Rig Native Pose Calibration](CUSTOM_RIG_NATIVE_CALIBRATION.md).

Exports use a render-only copy with native Unity components. The source scene,
meshes, materials and script components are preserved. Unused null skin slots
are removed from the copy; a missing bone that carries weight fails conversion.
Material parameters are approximated by UnityGLTF. This does not reproduce
lilToon, Poiyomi, VRChat controllers, PhysBones or arbitrary shader effects.

Open `model.glb` using the ordinary Workbench model importer. Consult the report
before setting roles and axes. The source report is conversion provenance,
not itself a `profile.json` or a `.rig.zip`. Author and export a normal RigWorks
avatar package through the existing Workbench workflow, or use the explicit
preview-package step below for supported normalized worker output.
For normalized output, use profile scale `1` to retain the authored height;
ordinary model autodiscovery can otherwise suggest its own scale. Source facial
clips do not supply Minecraft locomotion, item poses or player-action timing.

## Build A Preview Avatar Package

For normalized worker 0.2.0 / UnityGLTF 2.25.1 output with all 21 Humanoid roles:

```powershell
.\gradlew.bat ':1.21.1-neoforge:unityPackageAvatar' `
  '-PunityWorkerSource=C:/AvatarExports/VoidLily' `
  '-PunityAvatarOutput=C:/AvatarExports/VoidLily-preview.rig.zip' `
  '-PassimpLoaderDir=H:/MinecraftMods/AssimpLoader' --console=plain
```

The tool checks the GLB against the report's SHA-256, uses actual imported
`SkinBindPose` matrices to calibrate both arm segments downward and derives
head-local forward. It keeps profile scale `1`, source Morph weights and the
original model bytes. It does not copy report quaternions into axis calibration.
Degenerate, reflected or nonuniform arm/head calibration frames fail; authored
nonuniform scales elsewhere remain unchanged and require pose review.

It writes a new ordinary Workbench ZIP with a RigWorks extension, embedded
profile/equipment configuration and conversion limits. Existing ZIPs are never
overwritten. The tool reimports its package and checks model SHA-256, visual
configuration, humanoid nodes and mesh/clip counts before publishing. It runs
with a 512 MiB Java heap and uses streamed hashing/copying. Source scripts,
absolute source paths and unrelated project files are not included.

Import this ZIP through **RigWorks > Import avatar**. Select `DEFAULT` to use
the shared Java motion library, or `Vanilla` for native pose retargeting. Source
expressions stay available as clips; no facial clip is assigned to a player body
action. The package has no converted PhysBones or controller behavior, and
equipment mounts require visual adjustment. This step is an offline preview
package, not Minecraft gameplay acceptance. The **Unity import** inspection
page does not launch the Editor worker. Its source converter is a separate
producer using the same package validation and shared bind-pose calibration.

## Validation

Use the [avatar validation workflow](AVATAR_VALIDATION_WORKFLOW.md) for imported
skin bounds, Morph defaults and clip sampling, followed by actual player-action
checks. A successful archive inspection or GLB load does not prove working
Minecraft motion, equipment or physics.

Implementation status and the remaining conversion phases are tracked in the
[Unity import plan](../development/UNITY_AVATAR_IMPORT_PLAN.md).
