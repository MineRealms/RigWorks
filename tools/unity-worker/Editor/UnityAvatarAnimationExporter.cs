using System;
using System.Collections.Generic;
using System.Globalization;
using System.Linq;
using Newtonsoft.Json.Linq;
using UnityEditor;
using UnityEngine;
using UnityEngine.Animations;
using UnityEngine.Playables;
using UnityGLTF;
using Object = UnityEngine.Object;

namespace RigWorks.UnityWorker
{
    public sealed class UnityAnimationSource
    {
        public AnimationClip Clip;
        public GameObject BindingRoot;
        public UnityAnimationSource(AnimationClip clip, GameObject bindingRoot) { Clip = clip; BindingRoot = bindingRoot; }
    }

    /// <summary>Import-time budgets count scalar sample values, including complete Morph weight vectors.</summary>
    public sealed class UnityAnimationExportOptions
    {
        public bool Enabled = true;
        public int SampleRate = 30;
        public int MaxClips = 64;
        public float MaxClipSeconds = 300;
        public int MaxFramesPerClip = 18001;
        public int MaxBindingsPerClip = 8192;
        public long MaxSourceKeys = 2_000_000;
        public long MaxSampleValues = 4_000_000;
        public bool IncludeHumanoid = true;
        // Null discovers clips from existing Animator/Animation components without evaluating their controllers.
        public UnityAnimationSource[] Sources;

        public void Validate()
        {
            if ((SampleRate != 30 && SampleRate != 60) || MaxClips < 1 || MaxClips > 256
                || MaxClipSeconds <= 0 || MaxClipSeconds > 3600 || float.IsNaN(MaxClipSeconds)
                || MaxFramesPerClip < 2 || MaxFramesPerClip > 216001 || MaxBindingsPerClip < 1 || MaxBindingsPerClip > 32768
                || MaxSourceKeys < 1 || MaxSourceKeys > 8_000_000 || MaxSampleValues < 1 || MaxSampleValues > 16_000_000)
                throw new ArgumentException("Invalid Unity animation export options or budgets.");
        }
    }

    /// <summary>Samples sanitized native-component copies; UnityGLTF alone writes all glTF animation data.</summary>
    internal static class UnityAvatarAnimationExporter
    {
        private sealed class BudgetException : InvalidOperationException { public BudgetException(string message) : base(message) {} }
        private sealed class ClipException : InvalidOperationException { public ClipException(string message) : base(message) {} }
        private sealed class Budget
        {
            private readonly UnityAnimationExportOptions options;
            private long keys, samples;
            public Budget(UnityAnimationExportOptions options) { this.options = options; }
            public void Keys(int count) { keys = checked(keys + count); if (keys > options.MaxSourceKeys) throw new BudgetException("Animation source-key budget exceeded."); }
            public void Samples(long count) { samples = checked(samples + count); if (samples > options.MaxSampleValues) throw new BudgetException("Animation sampled-value budget exceeded."); }
        }

        private sealed class Pose
        {
            public readonly Transform Node;
            public readonly string Name;
            public readonly bool Active;
            public readonly Vector3 Position, Scale;
            public readonly Quaternion Rotation;
            public readonly SkinnedMeshRenderer Skin;
            public readonly float[] Weights;
            public Pose(Transform node)
            {
                Node = node; Name = node.name; Active = node.gameObject.activeSelf;
                Position = node.localPosition; Rotation = node.localRotation; Scale = node.localScale;
                Skin = node.GetComponent<SkinnedMeshRenderer>();
                Weights = Skin && Skin.sharedMesh ? Enumerable.Range(0, Skin.sharedMesh.blendShapeCount).Select(Skin.GetBlendShapeWeight).ToArray() : Array.Empty<float>();
            }
            public void Restore()
            {
                if (!Node) return;
                Node.name = Name; Node.localPosition = Position; Node.localRotation = Rotation; Node.localScale = Scale;
                for (int i = 0; i < Weights.Length; i++) Skin.SetBlendShapeWeight(i, Weights[i]);
                Node.gameObject.SetActive(Active);
            }
        }

        private sealed class Track
        {
            public Transform Node;
            public bool Position, Rotation, Scale, Morph;
            public SkinnedMeshRenderer Skin;
            public object[] Positions, Rotations, Scales, Weights;
            private Quaternion previous;

            public long Scalars { get { return (Position ? 3 : 0) + (Rotation ? 4 : 0) + (Scale ? 3 : 0) + (Morph ? Skin.sharedMesh.blendShapeCount : 0); } }
            public void Allocate(int frames)
            {
                if (Position) Positions = new object[frames];
                if (Rotation) Rotations = new object[frames];
                if (Scale) Scales = new object[frames];
                if (Morph) Weights = new object[frames];
            }
            public void Capture(int frame, Vector3 rootOffset, Transform selectedRoot)
            {
                if (Position) { Vector3 value = Node.localPosition - (Node == selectedRoot ? rootOffset : Vector3.zero); Check(value); Positions[frame] = value; }
                if (Rotation)
                {
                    Quaternion value = Node.localRotation;
                    Check(value.x); Check(value.y); Check(value.z); Check(value.w);
                    float length = Mathf.Sqrt(Quaternion.Dot(value, value));
                    if (length < 1e-8f) throw new ClipException("Animation produces a zero-length quaternion.");
                    value = new Quaternion(value.x / length, value.y / length, value.z / length, value.w / length);
                    if (frame > 0 && Quaternion.Dot(previous, value) < 0) value = new Quaternion(-value.x, -value.y, -value.z, -value.w);
                    previous = value; Rotations[frame] = value;
                }
                if (Scale) { Check(Node.localScale); Scales[frame] = Node.localScale; }
                if (Morph)
                {
                    var values = new float[Skin.sharedMesh.blendShapeCount];
                    for (int i = 0; i < values.Length; i++) { values[i] = Skin.GetBlendShapeWeight(i); Check(values[i]); }
                    Weights[frame] = values;
                }
            }
            public void Write(GLTFSceneExporter exporter, GLTF.Schema.GLTFAnimation animation, float[] times)
            {
                if (Position) exporter.AddAnimationData(Node, "translation", animation, times, Positions);
                if (Rotation) exporter.AddAnimationData(Node, "rotation", animation, times, Rotations);
                if (Scale) exporter.AddAnimationData(Node, "scale", animation, times, Scales);
                if (Morph) exporter.AddAnimationData(Skin, "weights", animation, times, Weights);
            }
        }

        private static readonly HashSet<string> HumanCurves = MuscleNames();
        private static HashSet<string> MuscleNames()
        {
            var names = new HashSet<string>(HumanTrait.MuscleName, StringComparer.Ordinal);
            var handles = new MuscleHandle[MuscleHandle.muscleHandleCount];
            MuscleHandle.GetMuscleHandles(handles);
            foreach (var handle in handles) names.Add(handle.name);
            foreach (string prefix in new[] { "MotionT", "MotionQ", "RootT", "RootQ", "LeftFootT", "LeftFootQ", "RightFootT", "RightFootQ", "LeftHandT", "LeftHandQ", "RightHandT", "RightHandQ" })
                foreach (char axis in "xyzw") names.Add(prefix + "." + axis);
            return names;
        }

        public static int Export(GameObject sourceRoot, IDictionary<Transform, Transform> clones, GLTFSceneExporter exporter,
            GLTF.Schema.GLTFRoot gltf, UnityAnimationExportOptions options, JArray reports, Action<string, string, string> warn)
        {
            var sources = Discover(sourceRoot, options);
            if (sources.Count > options.MaxClips) throw new BudgetException("Animation clip-count budget exceeded.");
            var poses = clones.Values.Select(node => new Pose(node)).ToArray();
            Transform selectedRoot = clones[sourceRoot.transform];
            var budget = new Budget(options);
            var names = new HashSet<string>(StringComparer.Ordinal);
            int exported = 0;
            foreach (UnityAnimationSource request in sources)
            {
                AnimationClip clip = request.Clip;
                var report = Inventory(request, options.SampleRate);
                reports.Add(report);
                AnimationClip clean = null;
                Animator evaluationAnimator = null;
                PlayableGraph graph = default;
                try
                {
                    if (!request.BindingRoot || !clones.ContainsKey(request.BindingRoot.transform)) throw new ClipException("Animation binding root is outside the selected avatar.");
                    if (!clip || !IsFinite(clip.length) || clip.length < 0 || clip.length > options.MaxClipSeconds) throw new BudgetException("Animation duration budget exceeded or clip is invalid.");
                    int frames = FrameCount(clip.length, options.SampleRate);
                    if (frames > options.MaxFramesPerClip) throw new BudgetException("Animation frame-count budget exceeded.");
                    foreach (Pose pose in poses) pose.Restore();
                    var tracks = new Dictionary<Transform, Track>();
                    clean = Sanitize(request, clones, tracks, budget, options, report, warn);
                    Transform bindingClone = clones[request.BindingRoot.transform];
                    if (clip.isHumanMotion)
                    {
                        if (!options.IncludeHumanoid) throw new ClipException("Humanoid export is disabled by options.");
                        Animator original = request.BindingRoot.GetComponent<Animator>();
                        if (!original || !original.avatar || !original.avatar.isValid || !original.avatar.isHuman)
                            throw new ClipException("Humanoid clip requires a valid Human Avatar on its binding root.");
                        foreach (var pair in clones) { pair.Value.name = pair.Key.name; pair.Value.gameObject.SetActive(true); }
                        evaluationAnimator = bindingClone.gameObject.AddComponent<Animator>();
                        evaluationAnimator.avatar = original.avatar;
                        evaluationAnimator.runtimeAnimatorController = null;
                        evaluationAnimator.fireEvents = false;
                        evaluationAnimator.applyRootMotion = false;
                        evaluationAnimator.cullingMode = AnimatorCullingMode.AlwaysAnimate;
                        evaluationAnimator.Rebind();
                        if (!evaluationAnimator.isHuman || !evaluationAnimator.avatar.isValid) throw new ClipException("Avatar could not bind to the native evaluation copy.");
                        for (int bone = 0; bone < (int)HumanBodyBones.LastBone; bone++)
                        {
                            Transform sourceBone = original.GetBoneTransform((HumanBodyBones)bone);
                            Transform targetBone = evaluationAnimator.GetBoneTransform((HumanBodyBones)bone);
                            if (sourceBone && (!clones.ContainsKey(sourceBone) || targetBone != clones[sourceBone]))
                                throw new ClipException("Avatar bone mapping differs on evaluation copy: " + (HumanBodyBones)bone);
                            if (targetBone) { Track track = GetTrack(tracks, targetBone); track.Position = track.Rotation = track.Scale = true; }
                        }
                        graph = PlayableGraph.Create("RigWorks isolated Humanoid sampling");
                        graph.SetTimeUpdateMode(DirectorUpdateMode.Manual);
                        var playable = AnimationClipPlayable.Create(graph, clean);
                        playable.SetApplyFootIK(false); playable.SetApplyPlayableIK(false); playable.SetSpeed(0);
                        var output = AnimationPlayableOutput.Create(graph, "RigWorks clip", evaluationAnimator);
                        output.SetSourcePlayable(playable); graph.Play();
                        Sample(tracks.Values, frames, clip.length, options.SampleRate, selectedRoot, budget, report, time =>
                        {
                            playable.SetTime(time); graph.Evaluate(0);
                        });
                    }
                    else Sample(tracks.Values, frames, clip.length, options.SampleRate, selectedRoot, budget, report,
                        time => clean.SampleAnimation(bindingClone.gameObject, time));
                    // Restore stable export names and neutral values before UnityGLTF resolves targets.
                    foreach (Pose pose in poses) pose.Restore();
                    string name = string.IsNullOrWhiteSpace(clip.name) ? "clip" : clip.name;
                    string candidate = name; int suffix = 2;
                    while (!names.Add(candidate)) candidate = name + "_" + (suffix++).ToString(CultureInfo.InvariantCulture);
                    var animation = new GLTF.Schema.GLTFAnimation { Name = candidate };
                    float[] times = Times(frames, clip.length, options.SampleRate);
                    foreach (Track track in tracks.Values) track.Write(exporter, animation, times);
                    if (animation.Channels == null || animation.Channels.Count == 0) throw new ClipException("Clip has no exported supported channels.");
                    gltf.Animations.Add(animation);
                    report["exported"] = true; report["exportedName"] = candidate; report["channels"] = animation.Channels.Count;
                    report["status"] = report.Value<int>("unsupportedTracks") > 0 ? "partial" : "exported";
                    exported++;
                }
                catch (BudgetException) { throw; }
                catch (Exception error)
                {
                    report["exported"] = false; report["status"] = "unsupported"; report["reason"] = error.Message;
                    warn("ANIMATION_CLIP_NOT_EXPORTED", clip ? clip.name : "", error.Message);
                }
                finally
                {
                    if (graph.IsValid()) graph.Destroy();
                    if (evaluationAnimator) Object.DestroyImmediate(evaluationAnimator);
                    foreach (Pose pose in poses) pose.Restore();
                    if (clean) Object.DestroyImmediate(clean);
                }
            }
            return exported;
        }

        private static List<UnityAnimationSource> Discover(GameObject root, UnityAnimationExportOptions options)
        {
            var result = new List<UnityAnimationSource>();
            var found = new HashSet<(AnimationClip, GameObject)>();
            void Add(AnimationClip clip, GameObject bindingRoot) { if (clip && found.Add((clip, bindingRoot))) result.Add(new UnityAnimationSource(clip, bindingRoot)); }
            if (options.Sources != null)
            {
                foreach (UnityAnimationSource source in options.Sources)
                {
                    if (source == null || !source.Clip) throw new ArgumentException("Explicit animation selection contains a missing clip.");
                    Add(source.Clip, source.BindingRoot ? source.BindingRoot : root);
                }
            }
            else
            {
                foreach (Animator animator in root.GetComponentsInChildren<Animator>(true))
                    if (animator.runtimeAnimatorController) foreach (AnimationClip clip in animator.runtimeAnimatorController.animationClips) Add(clip, animator.gameObject);
                foreach (UnityEngine.Animation animation in root.GetComponentsInChildren<UnityEngine.Animation>(true))
                    foreach (AnimationState state in animation) Add(state.clip, animation.gameObject);
            }
            return result;
        }

        private static JObject Inventory(UnityAnimationSource request, int rate)
        {
            AnimationClip clip = request.Clip;
            return new JObject { ["name"] = clip ? clip.name : "", ["assetPath"] = clip ? AssetDatabase.GetAssetPath(clip) : "",
                ["bindingRoot"] = request.BindingRoot ? request.BindingRoot.name : "", ["lengthSeconds"] = clip ? clip.length : 0,
                ["frameRate"] = clip ? clip.frameRate : 0, ["humanoid"] = clip && clip.isHumanMotion, ["looping"] = clip && clip.isLooping,
                ["sampleRate"] = rate, ["rootMotion"] = "selected_root_translation_relative_to_first_sample",
                ["exported"] = false, ["unsupportedTracks"] = 0, ["status"] = "pending" };
        }

        private static AnimationClip Sanitize(UnityAnimationSource request, IDictionary<Transform, Transform> clones, Dictionary<Transform, Track> tracks,
            Budget budget, UnityAnimationExportOptions options, JObject report, Action<string, string, string> warn)
        {
            AnimationClip source = request.Clip;
            EditorCurveBinding[] bindings = AnimationUtility.GetCurveBindings(source);
            if (bindings.Length > options.MaxBindingsPerClip) throw new BudgetException("Animation binding-count budget exceeded.");
            AnimationClip clean = source.isHumanMotion ? Object.Instantiate(source) : new AnimationClip();
            try
            {
                clean.name = source.name; clean.hideFlags = HideFlags.HideAndDontSave; clean.frameRate = options.SampleRate;
                clean.wrapMode = WrapMode.ClampForever;
                AnimationUtility.SetAnimationEvents(clean, Array.Empty<AnimationEvent>());
                var settings = AnimationUtility.GetAnimationClipSettings(clean); settings.loopTime = false;
                AnimationUtility.SetAnimationClipSettings(clean, settings);
                EditorCurveBinding[] objectBindings = AnimationUtility.GetObjectReferenceCurveBindings(source);
                if ((long)bindings.Length + objectBindings.Length > options.MaxBindingsPerClip) throw new BudgetException("Animation binding-count budget exceeded.");
                foreach (EditorCurveBinding binding in objectBindings) AnimationUtility.SetObjectReferenceCurve(clean, binding, null);
                report["eventsStripped"] = AnimationUtility.GetAnimationEvents(source).Length;
                if (report.Value<int>("eventsStripped") > 0) warn("ANIMATION_EVENTS_STRIPPED", source.name, "Animation events are removed and never invoked by the worker.");
                report["objectTracksOmitted"] = objectBindings.Length;
                int unsupported = objectBindings.Length;
                if (objectBindings.Length > 0) warn("ANIMATION_OBJECT_TRACKS_OMITTED", source.name, "Object/material reference curves are not converted.");
                foreach (EditorCurveBinding binding in bindings)
                {
                    AnimationCurve curve = AnimationUtility.GetEditorCurve(source, binding);
                    if (curve == null) continue;
                    budget.Keys(curve.length);
                    bool human = source.isHumanMotion && binding.type == typeof(Animator) && string.IsNullOrEmpty(binding.path) && HumanCurves.Contains(binding.propertyName);
                    Transform original = human ? null : Resolve(request.BindingRoot.transform, binding.path);
                    Transform clone = original && clones.TryGetValue(original, out Transform mapped) ? mapped : null;
                    bool transform = clone && binding.type == typeof(Transform) && TransformProperty(binding.propertyName);
                    bool morph = clone && binding.type == typeof(SkinnedMeshRenderer) && binding.propertyName.StartsWith("blendShape.", StringComparison.Ordinal)
                        && clone.GetComponent<SkinnedMeshRenderer>() && clone.GetComponent<SkinnedMeshRenderer>().sharedMesh.GetBlendShapeIndex(binding.propertyName.Substring(11)) >= 0;
                    if (!human && !transform && !morph)
                    {
                        unsupported++;
                        if (source.isHumanMotion) AnimationUtility.SetEditorCurve(clean, binding, null);
                        warn("ANIMATION_TRACK_OMITTED", source.name, binding.path + ":" + binding.propertyName + " (" + (binding.type?.FullName ?? "missing type") + ") is not a supported target/property.");
                        continue;
                    }
                    if (!human)
                    {
                        Track track = GetTrack(tracks, clone);
                        if (morph) { track.Morph = true; track.Skin = clone.GetComponent<SkinnedMeshRenderer>(); }
                        else if (binding.propertyName.StartsWith("m_LocalPosition.", StringComparison.Ordinal)) track.Position = true;
                        else if (binding.propertyName.StartsWith("m_LocalScale.", StringComparison.Ordinal)) track.Scale = true;
                        else track.Rotation = true;
                    }
                    if (!source.isHumanMotion)
                    {
                        var remapped = EditorCurveBinding.FloatCurve(AnimationUtility.CalculateTransformPath(clone, clones[request.BindingRoot.transform]), binding.type, binding.propertyName);
                        AnimationUtility.SetEditorCurve(clean, remapped, new AnimationCurve(curve.keys) { preWrapMode = curve.preWrapMode, postWrapMode = curve.postWrapMode });
                    }
                }
                report["unsupportedTracks"] = unsupported;
                if (source.isHumanMotion && !clean.isHumanMotion) throw new ClipException("Sanitized clip lost its Humanoid motion data.");
                if (!source.isHumanMotion && tracks.Count == 0) throw new ClipException("No supported Transform or Morph curves remain after sanitization.");
                return clean;
            }
            catch { Object.DestroyImmediate(clean); throw; }
        }

        private static Transform Resolve(Transform root, string path)
        {
            Transform current = root;
            if (string.IsNullOrEmpty(path)) return current;
            foreach (string name in path.Split('/'))
            {
                Transform next = null;
                for (int i = 0; i < current.childCount; i++) if (current.GetChild(i).name == name)
                {
                    if (next) throw new ClipException("Ambiguous animation path: " + path);
                    next = current.GetChild(i);
                }
                if (!next) return null;
                current = next;
            }
            return current;
        }

        private static bool TransformProperty(string property)
        {
            int dot = property.LastIndexOf('.');
            if (dot < 0 || dot != property.Length - 2) return false;
            string prefix = property.Substring(0, dot); char axis = property[property.Length - 1];
            if (prefix == "m_LocalRotation") return "xyzw".Contains(axis);
            return "xyz".Contains(axis) && (prefix == "m_LocalPosition" || prefix == "m_LocalScale"
                || prefix == "localEulerAnglesRaw" || prefix == "localEulerAnglesBaked" || prefix == "localEulerAngles");
        }

        private static Track GetTrack(Dictionary<Transform, Track> tracks, Transform node)
        {
            if (!tracks.TryGetValue(node, out Track track)) { track = new Track { Node = node }; tracks.Add(node, track); }
            return track;
        }

        private static float[] Times(int frames, float length, int rate)
        {
            var times = new float[frames];
            for (int i = 0; i < frames; i++) times[i] = i == frames - 1 ? length : (float)i / rate;
            return times;
        }

        private static int FrameCount(float length, int rate)
        {
            if (length == 0) return 1;
            int frames = checked((int)Math.Ceiling((double)length * rate) + 1);
            // Source float endpoints such as 1/60 can round to the preceding sample itself.
            while (frames > 2 && BitConverter.SingleToInt32Bits((float)(frames - 2) / rate) >= BitConverter.SingleToInt32Bits(length)) frames--;
            return frames;
        }

        private static void Sample(IEnumerable<Track> trackEnumerable, int frames, float length, int rate, Transform selectedRoot, Budget budget, JObject report, Action<float> evaluate)
        {
            Track[] tracks = trackEnumerable.ToArray();
            budget.Samples(checked(tracks.Sum(track => track.Scalars) * frames));
            foreach (Track track in tracks) track.Allocate(frames);
            Vector3 offset = Vector3.zero;
            float[] times = Times(frames, length, rate);
            for (int i = 0; i < frames; i++)
            {
                evaluate(times[i]);
                if (i == 0) offset = selectedRoot.localPosition;
                foreach (Track track in tracks) track.Capture(i, offset, selectedRoot);
            }
            report["samples"] = frames;
            report["sampledScalarValues"] = tracks.Sum(track => track.Scalars) * frames;
        }

        private static bool IsFinite(float value) { return !float.IsNaN(value) && !float.IsInfinity(value); }
        private static void Check(float value) { if (!IsFinite(value)) throw new ClipException("Animation produces a non-finite value."); }
        private static void Check(Vector3 value) { Check(value.x); Check(value.y); Check(value.z); }
    }
}
