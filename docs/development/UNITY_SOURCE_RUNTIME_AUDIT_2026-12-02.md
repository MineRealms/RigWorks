# Unity Source Import Runtime Audit

Date: 2026-12-02. Repositories: RigWorks and the standalone AssimpLoader at
`H:/MinecraftMods/AssimpLoader`. Builds use that explicit engine path, not the
older pinned submodule. Generated archives, reports, captures and recordings
remain under ignored build/run directories.

Engine implementation commit: `564c5fc` (standalone AssimpLoader).

## Scope And Rejected Results

The VoidLily fixture was reconstructed from the local Unity source project as
`build/unity-source/VoidLily-source-fixture.unitypackage`. It is not evidence
that an arbitrary original avatar package converts completely. Full Prefab
conversion correctly fails for missing third-party FaceEmo content; explicit
FBX-only conversion omits 42 assembly additions with provenance.

The v5 numerical acceptance was invalid: screenshots showed detached hair and
an invisible standing avatar. A replay of that package measured a joint gap of
40.77 metres after three seconds. Implicit spring integration reduced the same
old-package replay to 0.024 metres. V6 subsequently passed numeric checks but
user movement still produced excessive hair rotation. Its 58 FPS median is
not accepted visual/performance evidence. V7's fixed-body experiment was also
rejected by the stronger joint regression.

Finite matrices, GPU/CPU parity and dispatch counts do not prove correct
visible geometry. The acceptance now measures joint attachment, feet-based
grounding and bounds while walking, jumping and turning, then exercises physics
debug geometry. Screenshots remain a separate mandatory visual gate.

## Implemented Fixes

- Workbench import requests made during its initial scan are queued and run
  after the scan. Import start, completion, rejection and failures are logged.
- Text effective Prefabs, supported overrides and one imported Humanoid FBX
  export into a normal Workbench avatar ZIP. Cache identity includes source,
  metadata, selection, mode, height and converter version; cached outputs are
  integrity checked and published transactionally.
- Saved Standard/URP/lilToon/Poiyomi material inputs become approximate PBR
  inputs. This does not execute or reproduce the original shader program.
  JPEG inputs are normalized; large textures are decoded/downsampled within
  explicit budgets. Prepared material and decoded image caches are bounded.
- Morph bounds and bind geometry are cached by weights. Large Morph libraries
  retain GPU bone skinning through cached blended geometry. Iris ENTITY buffers
  retain the shader pack's vertex format and tangents, including shadow passes.
- Spring forces use implicit PD integration with inverse mass/inertia. Generated
  hair/skirt chains use inertia/gravity-aware restoring forces, conservative
  angular limits and a hard pose rotation cap. ROTATION mode attaches chain
  roots to animation and descendants to their simulated parent links. A
  parent-first projection preserves joint anchors without pinning every hair
  pivot to the animated head. Unlinked bodies retain animated-pivot behavior.
  The v12 authoring budget includes all 109 recognized weighted VoidLily hair
  bones plus one skirt bone; upper/lower torso proxies supplement head/hip/leg
  contacts. This is a coarse bone approximation, not mesh collision or cloth.
  Eight 1/120-second substeps cover one 50ms client tick. Root turns over 60
  degrees reset attached bodies; active ragdolls retain their free motion.
- Ground placement uses mapped foot/toe influence bounds. Hair or accessories
  below the feet no longer lift the entire avatar out of the camera.
- Non-YSM imports can switch DEFAULT/VANILLA/SCRIPTED/CLIPS without destroying
  the last working binding before the replacement is ready. YSM retains its
  dedicated action runtime. A mode with no authored clips does not invent clips.

## Debug Button Crash

At 01:44:07, enabling physics collision geometry triggered
`NoClassDefFoundError: DebugGeometryRenderer$1`. The class exists in the current
dev JAR, but that shared JAR was repackaged while the older client was running.
This is consistent with a stale open ZIP/class-loader view during late class
loading. Development JARs now use source-content fingerprints and existing
fingerprinted artifacts are not rewritten by later builds. A deliberate clean
of build outputs still requires closing development clients first.

Crash teardown exposed an independent lifecycle bug: closing the motion
controller republished a pose after physics had already closed. AnimationState
now marks itself closed and detaches its evaluation plan before releasing
modifiers. Remaining modifiers are released even if an earlier close fails.
The regression reproduces controller callbacks after physics close.

Local crash evidence:
`run-unity-shader-audit-final-20261201/crash-reports/crash-2026-12-02_01.44.07-client.txt`.

## Gura Package

`G:/DOWNLOAD-EDGE/10690-gawr-gura-4.unitypackage` (79,238,146 bytes) previously
exhausted the global YAML node budget in GoGo's `go_long_sitting.anim`.
Inspection now leaves animation payloads on disk and records
`DEFERRED_ANIMATION`; those payloads and their references are not claimed to be
fully inspected. Conversion reads one clip at a time with limits of 1 MiB and
100,000 YAML events per clip, plus 16 MiB of total animation reads. Oversized,
malformed or unsupported clips produce contextual diagnostics.

TESTED_OFFLINE: the unchanged original package now inspects with 396 assets,
5,702 eager objects, 34,454 references and two avatar candidates, using the
normal 512 MiB inspection heap. Zero inspection errors does not mean complete
dependencies: 3,228 warnings remain, chiefly missing references/source scripts.
Report: `build/unity-source/gura-inspection-v7.json`.

The attempted FBX-only conversion fails explicitly with
`requires exactly one direct Humanoid FBX instance; found 0`. This package's
Prefab layout needs an additional conversion adapter; playable Gura conversion
is not accepted by this report.

## Verification

TESTED_OFFLINE:

- Focused Unity/import/grounding tests and integration compilation on Forge
  1.20.1 and NeoForge 1.21.1; both module-boundary checks.
- Engine animation, physics, material, texture-budget/cache, model and renderer
  regressions on both nodes. Opt-in hidden OpenGL scatter/compute tests were
  run separately with five tests and zero skips/failures per node.
- The real-package physics replay is opt-in via `RIGWORKS_PHYSICS_PACKAGE`.
  It includes 600 frames of walking, jumps and discontinuous turns; generic
  physics and small fixture tests run without external assets.

The v10 client acceptance stopped at stage 8: crouching detached a secondary
joint by 0.0864m. The 20Hz source-package regression also reproduced the defect
under DEFAULT crouch/stand animation. Raising the solver budget alone was
insufficient; pinning each ROTATION body's bone pivot fixed detachment but
made rear hair rigid. The old 32-hair selection also omitted the later rear
chains. The v11 live run was rejected for rigid rear hair; its movement probe
was interrupted by a Rosetta confirmation and is not an accepted movement
result. The probe now excludes time spent in a blocking game screen.

The v12 real-package replay checks 600 frames at 20Hz with DEFAULT walking,
crouching, jumping, head motion and discontinuous root turns. It requires
actual chain displacement, fixed bone lengths within 0.0001m, bounded global
rotation and attached joint anchors. Before torso proxies, maximum pivot
displacement was 0.110m and maximum joint gap 0.00000025m. The torso build
produced the same 0.110m displacement and 0.00000025m maximum gap on both nodes.
The separate long-rear-tip assertion measured 0.1077m displacement from the
animated head pose; this prevents moving bangs from masking rigid rear hair.

At 13:17:32, the v12 NeoForge client completed its automated acceptance:
116 bodies and 110 joints; 5.17m movement plus jumps and rapid turns; maximum
joint gap 0.000000245m; maximum ground lift 0.0474m; three seconds of physics
debug drawing without a crash. All 35 used F5 materials were ready. GPU/CPU
position error was 0.000000239m with 169 Morph targets; 37 GPU buffers remained
active with no cache budget fallback. Non-YSM DEFAULT/VANILLA/SCRIPTED/CLIPS
all rendered. The movement FPS median was 41 with all diagnostic lines enabled;
this is not a debug-disabled performance claim. Numeric acceptance alone does
not prove the whole rear hair mesh has usable skin weights or avoids clipping.

The isolated NeoForge setup uses Iris 1.8.12, Sodium 0.6.13 and Complementary
Unbound r5.3 HIGH, a 3 GiB heap and exactly one matching ModernUI, F3Tweaker and
Rosetta dev JAR. Rosetta remains loopback-bound and token-authenticated, with
visible per-session player confirmation. Tokens are excluded from reports.

TESTED_LIVE visual captures, all through the confirmed Rosetta ACTION session,
under `run-unity-shader-audit-final-20261201/screenshots/`:

- `2026-12-02_13.20.25.png`: physics diagnostic geometry survived.
- `2026-12-02_13.31.02.png`: settled rear view, diagnostic lines off.
- `2026-12-02_13.32.35.png` and `2026-12-02_13.33.54.png`: rear view at
  upward/downward head pitch, without the previous stretched geometry.
- `2026-12-02_13.36.21.png`: Iris shaders disabled; textured avatar remained
  visible. Complementary Unbound was subsequently restored. This is a visual
  toggle check, not a full shader-disabled action/performance benchmark.

At 13:25 an agent-authored read-only server probe incorrectly submitted a task
to the same server thread and waited on it. A thread dump confirmed that
diagnostic deadlock. Interrupting only that generated probe's Future.get wait
restored normal ticks at 13:27, without terminating the game or changing world
blocks. This was a diagnostic error after the movement acceptance, not avatar
physics or renderer performance evidence.

UNVERIFIED_LIVE: Forge/Oculus, the complete player
action/equipment matrix, reload/world transitions and arbitrary avatars.

## Remaining Conversion Boundaries

Source Transform/visibility/Humanoid Muscle/compressed/binary animation,
Animator Controllers, expression behavior and exact PhysBone/cloth semantics
are incomplete. Text BlendShape curves support a bounded Hermite/step subset.
The source fixture has no clips, so its live mode cycle proves binding/render
continuity rather than source animation playback. UV1, differing per-map UV
transforms and exact toon/MatCap/outline rendering remain adapter work.

Archive paths, links, YAML aliases/tags/depth, decoded images, cache integrity
and cancellation are bounded by the existing importer guards and regression
tests. This is not a claim that native parsers are sandboxed or that all
third-party avatar inputs have been security-audited. Source C#/DLLs never run
through the static converter. Assimp's native FBX parser remains in process.

No new C++ `unity_import` module was added. The captured CPU profile identified
Iris tangent/vertex submission and CPU skinning as the main runtime costs;
GPU deformation/caching addresses those measured paths. FBX parsing already
uses native Assimp. Moving unmeasured YAML or file operations to C++ would not
establish a frame-rate improvement.
