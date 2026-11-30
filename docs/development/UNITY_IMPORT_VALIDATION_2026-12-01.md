# Unity Import Validation, 2026-12-01

This record separates Java inspection, live Unity export and offline engine
loading. It is not Minecraft gameplay acceptance.

## Java Inspection And Packaging

`TESTED_OFFLINE`: 58 focused tests passed on each of `1.20.1-forge` and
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
  project's manifest did not enable the package's test assembly.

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
| Minimum XYZ | `[-0.77452594, 0.00359023362, -0.193146944]` | `[-0.7745239, 0.004027526, -0.1931468]` |
| Maximum XYZ | `[0.77452296, 1.82615924, 0.5043875]` | `[0.7745271, 1.8261594, 0.5043871]` |
| Height | `1.822569` | `1.8221319` |

Maximum axis-coordinate difference is approximately 0.00044 source units. This
compares bounds, not every vertex or animation frame. Height was not normalized
to 1.85 blocks. Local machine reports are `engine-inspection.json` and
`unity-baked-bounds.json` beside the GLB; generated/source avatar assets are not
committed to the repository.

## Remaining Gates

`UNVERIFIED_LIVE`: Minecraft Workbench appearance, calibrated player actions,
equipment, first person, shaders and multiplayer behavior. Also outstanding are
source-clip solving, controller/descriptor/physics conversion, material-family
adapters and transactional publication of a completed avatar package.

The current report's `rigWorksAvatarComplete=false` is intentional.
