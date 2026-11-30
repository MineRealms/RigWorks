# Unity Import Validation, 2026-12-01

This record separates Java inspection, live Unity export and offline engine
loading. It is not Minecraft gameplay acceptance.

## Java Inspection And Packaging

`TESTED_OFFLINE`: 63 focused tests passed on each of `1.20.1-forge` and
`1.21.1-neoforge`, covering the Unity archive/graph/service and existing avatar
import lifecycle. Both nodes also passed `verifyBundledJar`, including the
private relocated import library in standalone and engine-bundled packaging.

```powershell
.\gradlew.bat ':1.21.1-neoforge:test' `
  '--tests=cn.minerealms.rigworks.unity.*' `
  '--tests=cn.minerealms.rigworks.character.importing.*' `
  ':1.21.1-neoforge:verifyBundledJar' `
  '-PassimpLoaderDir=H:/MinecraftMods/AssimpLoader' --console=plain
```

The equivalent command passed for `1.20.1-forge`. No new test invokes package
C# or starts Unity. Existing unrelated full-suite tests were not rerun.

A real 79,238,146-byte `10690-gawr-gura-4.unitypackage` was inspected with the CLI:

- 396 indexed resources, 56,925 object references and two avatar candidates.
- 3,228 diagnostics, including missing dependencies; candidate discovery is
  not proof of a complete avatar.
- The default 2,000,000-node YAML budget rejected the largest resource and
  cleaned its staging. An explicit 8,000,000-node budget completed in the CLI's
  512 MiB heap. This is one input, not a general memory benchmark.
- The report is local at `build/unity-inspection/gura-20261201.json`.

## Live Unity Geometry Worker

`TESTED_LIVE` applies here to Unity Editor execution, not Minecraft:

- Editor 6000.6.11f1, Unity CLI 1.1.0, Unity Pipeline 1.0.1.
- UnityGLTF 2.25.1, pinned commit
  `83f59f16035fc4c45343b16ca65088573a12f671`.
- Exported original `Assets/VoidLily/Prefab/VoidLily_V3.prefab`, retaining
  original materials rather than the simplified Unity preview copies.
- Five worker fixture checks executed through Pipeline `script run`: stable
  duplicate names/source preservation, nonzero skin/Morph defaults, missing
  material cleanup, unused missing-bone compaction, weighted missing-bone
  rejection. These did not run through Test Runner discovery because the live
  project's manifest did not enable the package's test assembly. Later additions
  brought the executed total to 14: seven geometry/normalization checks and
  seven animation checks, including real GLB time/position/rotation/Morph
  values, event/object-track omission, budgets, ambiguous targets, solved
  Humanoid motion and strictly increasing single-frame clip times.

The geometry-only output is at `build/unity-worker/voidlily-20261201/`:

| Output | Observed value |
| --- | --- |
| GLB bytes | 16,442,768 |
| SHA-256 | `4a61090a063e4fdab5f1b6c7526e7938ae8d067337ab7f5f42a7ce54da93fdcb` |
| Source hierarchy nodes | 312 |
| Renderers / source vertices | 22 / 77,217 |
| Source materials | 35 |
| Source Morphs | 172 |
| Humanoid roles | 21 |
| Clip inventory | 27; not emitted in this geometry-only export |

All 22 skins contained unused bone slots that required compaction. Only copied
meshes were modified. Weighted unresolved bones fail rather than being removed.
The report contains 35 shader approximation warnings and 41 missing-script
locations. It explicitly marks behavior and avatar calibration incomplete.

Package refresh exposed existing lilToon/DX12 shader compilation errors. Worker
iteration also produced C# errors, which were fixed before export. The final
recompile reported `failed=false` and Unity's current console error count was
zero; this does not erase the historical errors or establish source shader
compatibility. No original shader/material asset was rewritten by the worker.

## AssimpLoader Scene Check

`TESTED_OFFLINE`: the ordinary avatar validation tool loaded the generated GLB
through the current standalone AssimpLoader on `1.21.1-neoforge`:

- 37 mesh primitives and 36 materials after submesh/default-material expansion.
- 250 distinct weighted bones; finite skinning and bind bounds.
- Zero emitted clips in this initial geometry-only export.
- Nonzero Morph defaults survived. The engine lists 1,862 per-primitive Morph
  entries because a split primitive repeats its source mesh's target list;
  this is not 1,862 unique authored expressions.

Unity `SkinnedMeshRenderer.BakeMesh` bounds were compared with imported bind-pose
bounds after the same root translation removal and handedness conversion:

| | Unity baked | Engine imported |
| --- | --- | --- |
| Minimum XYZ | `[-0.77452296, 0.00359023362, -0.193146944]` | `[-0.7745239, 0.004027526, -0.1931468]` |
| Maximum XYZ | `[0.77452594, 1.82615924, 0.5043875]` | `[0.7745271, 1.8261594, 0.5043871]` |
| Height | `1.822569` | `1.8221319` |

Maximum axis-coordinate difference is approximately 0.00044 source units. This
compares bounds, not every vertex or animation frame. Height was not normalized
to 1.85 blocks. Local machine reports are `engine-inspection.json` and
`unity-baked-bounds.json` beside the GLB; generated/source avatar assets are not
committed to the repository.

### Sampled Clips And Normalized Output

Worker 0.2 also exported actual animation accessors through UnityGLTF. A known
one-second fixture was loaded by the engine with one skeletal and one Morph
channel. At 0%, 50% and 99.9%, observed X translation was `0, -1, -1.998` and
Morph weight was `0.25, 0.5, 0.74949998`. At 50%, rotation was
`[0, 0, -0.38268346, 0.9238795]`, matching the expected converted 45-degree
rotation. UnityGLTF mirrors X; the engine's glTF import also reflects Z. The
comparison uses both transformations. The first inspection accidentally named
a nonexistent sample joint; it was rerun using the exact exported joint name
and `sample_node_known=true` before these pose values were accepted.

The final VoidLily output is
`build/unity-worker/voidlily-1.85-final-20261201/`:

| Output | Observed value |
| --- | --- |
| GLB bytes | 16,463,884 |
| SHA-256 | `26d81ccce8e2e196ad21322745903f790938c468c1810525ab7a0c0677213466` |
| Nodes | 313, including the generated normalization parent |
| Imported mesh primitives / weighted bones | 37 / 250 |
| Emitted clips | 13 expression/shape clips |
| Omitted clips | 14 accessory visibility clips, with reasons |
| Requested height | 1.85 units, uniform scale `1.01505077` |
| Engine neutral bounds Y / height | `0.00044388254 .. 1.8500003` / `1.8495563` |

These source clips are facial/shape presets rather than Minecraft locomotion.
The importer no longer suggests Morph-only clips as body actions. The explicit
normalization layer leaves an approximately 0.00044-unit engine skin/Morph
bound difference; it does not establish foot IK contact or neutral-axis
calibration. Profile scale must remain `1` to preserve this authored height.

The single-frame expression data exposed a duplicate-float-time bug in the
initial sampler. It was fixed and covered by the seventh animation fixture;
the final export has two strictly ordered samples per expression. Earlier
experimental output directories are retained locally as evidence, not release
artifacts.

## Preview Avatar Package And DEFAULT Motion

`TESTED_OFFLINE`: `UnityWorkerAvatarAuthor` derives both arm-segment
corrections and head-local forward from actual skin bind data. Seven fixtures
cover differing scene/bind poses, source preservation, strict role/ancestry/hash
checks, invalid calibration frames and preservation of nonuniform leg binds.
Five package-entry fixtures cover existing output, missing input, malformed
reports, duplicate keys and depth limits. All 12 passed on both game nodes;
together with the previous 63 focused cases, 75 cases per node have passed
across the recorded runs. Both bundled-JAR structure checks passed again.

The first package invocation lacked the engine's additional runtime classpath;
the Gradle task now includes it. The next attempt rejected VoidLily's authored
knee scale `1.00000012, 1.00000036, 1.00667131`. Calibration now checks unchanged
branches as finite positive affine matrices and preserves them. Only arm/head
frames being automatically calibrated require uniform orthogonal bases.
The corresponding regression passes; the source model was not rewritten.

`unityPackageAvatar` completed with a 512 MiB heap and published:

```text
build/unity-worker/VoidLily-1.85-preview.rig.zip
```

Observed ZIP size: 11,302,540 bytes. It contains the unchanged GLB, a normal
Workbench manifest/document, embedded RigWorks visual/profile/equipment data
and conversion provenance. The tool used the formal Workbench exporter and
importer, checked the model hash, visual digest, humanoid node references and
mesh/clip inventory, and removed its private temporary projects. No Unity
project or unrelated adjacent inspection files are packaged.

The package was extracted locally to
`build/unity-worker/voidlily-package-roundtrip-20261201/` and checked with the
ordinary avatar validator using its actual profile. Twelve DEFAULT input
scenarios ran for 21 ticks each: stand, walk, run, crouch, crouch-walk, jump,
swimming, bow, crossbow, sword, tool and left shield. Matrices remained finite;
maximum ankle goal error was `4.966386e-7` units, and maximum paired-hand goal
error was `4.204795e-7` units. These are solver target errors, not measured
shoe-floor or weapon-grip errors. Final crouch mesh minimum Y was
`-0.0024024807`; exact floor contact remains unverified. Native overlays,
equipment rendering and physics were outside this offline check.

The four arm direction errors were at most `8.650092e-8`, with segment lengths
preserved to approximately `1.4e-7` units. Head-local forward is approximately
`[0, -1.192093e-7, -1]`, paired with model yaw 180 degrees. Profile scale remains
1; DEFAULT motion can change pose height from the normalized neutral height.
Morph defaults remain in the GLB, and the action clip mapping is empty so facial
expressions cannot become body actions. Physics is disabled until converted.

`UNVERIFIED_LIVE`: no Minecraft client was launched. The package is a preview,
not a completed VRChat avatar conversion. Unity console check found no errors
since cursor 203; current console errors were zero and compilation was healthy.
Background auto-tick was restored to its prior disabled setting.

## Remaining Gates

`UNVERIFIED_LIVE`: Minecraft Workbench appearance, calibrated player actions,
equipment, first person, shaders and multiplayer behavior. Also outstanding are
avatar-specific clip/contact validation, controller/descriptor/physics conversion,
material-family adapters and GUI handoff to the Editor worker. Offline preview
package publication and round-trip verification are implemented; live
installation and full avatar acceptance are not.

The current report's `rigWorksAvatarComplete=false` is intentional.
