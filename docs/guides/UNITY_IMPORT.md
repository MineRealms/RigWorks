# Unity Avatar Import

Unity import currently has two separate tools: package inspection in RigWorks
and geometry export from an installed Unity Editor. They do not yet form a
one-click, fully calibrated VRChat-to-Minecraft avatar converter.

## Supported Scope

| Tool | Available output | Current boundary |
| --- | --- | --- |
| RigWorks package inspection | Streaming `.unitypackage` extraction, GUID/fileID graph, avatar candidates, missing dependencies and JSON reports | Does not reconstruct the effective avatar or install a player profile. |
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

Payloads stream to disk. Graph objects still consume heap, so a very large YAML
resource can reach the node budget even when its package is small. A budget
failure identifies the limit; raise it deliberately after checking the source.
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
page does not yet launch the Editor worker or install its result automatically.

## Validation

Use the [avatar validation workflow](AVATAR_VALIDATION_WORKFLOW.md) for imported
skin bounds, Morph defaults and clip sampling, followed by actual player-action
checks. A successful archive inspection or GLB load does not prove working
Minecraft motion, equipment or physics.

Implementation status and the remaining conversion phases are tracked in the
[Unity import plan](../development/UNITY_AVATAR_IMPORT_PLAN.md).
