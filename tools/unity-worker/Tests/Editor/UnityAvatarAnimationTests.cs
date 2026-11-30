using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text;
using Newtonsoft.Json.Linq;
using NUnit.Framework;
using UnityEditor;
using UnityEditor.SceneManagement;
using UnityEngine;
using UnityEngine.SceneManagement;
using Object = UnityEngine.Object;

namespace RigWorks.UnityWorker.Tests
{
    public sealed class UnityAvatarAnimationTests
    {
        private Scene scene;
        private GameObject root;
        private Mesh mesh;
        private Material material;
        private string temporary;
        private readonly List<Object> owned = new List<Object>();

        public static int RunValidation()
        {
            string[] methods = { nameof(GenericClipExportsSixtyHzPoseAndPreservesSource), nameof(MorphSamplingPreservesUnanimatedShapeAndNormalizesFrameWeight),
                nameof(UnsupportedTracksAndEventsAreNotApplied), nameof(BudgetFailureDoesNotPublishAndRestoresSource),
                nameof(AmbiguousBindingsAreDiagnosedInsteadOfGuessing), nameof(HumanoidClipUsesAvatarSolvedPose),
                nameof(SingleFrameClipHasStrictlyIncreasingTimeKeys) };
            foreach (string method in methods)
            {
                var fixture = new UnityAvatarAnimationTests();
                try { fixture.SetUp(); typeof(UnityAvatarAnimationTests).GetMethod(method).Invoke(fixture, null); }
                catch (System.Reflection.TargetInvocationException error) {
                    throw new InvalidOperationException(method + ": " + (error.InnerException?.Message ?? error.Message), error.InnerException ?? error);
                }
                finally { fixture.TearDown(); }
            }
            return methods.Length;
        }

        [SetUp]
        public void SetUp()
        {
            scene = EditorSceneManager.NewPreviewScene(); root = new GameObject("Animation fixture");
            SceneManager.MoveGameObjectToScene(root, scene); root.transform.localPosition = new Vector3(12, 3, -5);
            Shader shader = Shader.Find("Standard"); if (!shader) shader = Shader.Find("Universal Render Pipeline/Lit");
            Assert.That(shader, Is.Not.Null); material = new Material(shader);
            mesh = new Mesh { name = "AnimationTriangle", vertices = new[] { Vector3.zero, Vector3.right, Vector3.up },
                triangles = new[] { 0, 1, 2 }, uv = new[] { Vector2.zero, Vector2.right, Vector2.up } };
            mesh.RecalculateNormals(); mesh.RecalculateBounds();
            temporary = Path.Combine(Path.GetTempPath(), "rigworks-animation-test-" + Guid.NewGuid().ToString("N")); Directory.CreateDirectory(temporary);
        }

        [TearDown]
        public void TearDown()
        {
            if (scene.IsValid()) EditorSceneManager.ClosePreviewScene(scene);
            foreach (Object item in owned) if (item) Object.DestroyImmediate(item);
            owned.Clear(); if (mesh) Object.DestroyImmediate(mesh); if (material) Object.DestroyImmediate(material);
            if (Directory.Exists(temporary)) Directory.Delete(temporary, true);
        }

        [Test]
        public void GenericClipExportsSixtyHzPoseAndPreservesSource()
        {
            GameObject body = MeshObject("Body");
            AnimationClip clip = Clip("Move");
            Curve(clip, "Body", typeof(Transform), "m_LocalPosition.x", 0, 2);
            Curve(clip, "Body", typeof(Transform), "m_LocalPosition.z", 0, 3);
            Curve(clip, "Body", typeof(Transform), "localEulerAnglesRaw.y", 0, 90);
            Curve(clip, "", typeof(Transform), "m_LocalPosition.x", 12, 14);
            Vector3 original = root.transform.localPosition;
            var result = Export(clip, 60);
            int node = Node(result.Report, "Body");
            float[] times = result.Glb.Input(node, "translation");
            Assert.That(times.Length, Is.EqualTo(61)); Assert.That(times[30], Is.EqualTo(.5f).Within(1e-6)); Assert.That(times.Last(), Is.EqualTo(1));
            float[] positions = result.Glb.Output(node, "translation");
            Assert.That(positions[30 * 3], Is.EqualTo(-1).Within(1e-5), "UnityGLTF reflects X once.");
            Assert.That(positions[30 * 3 + 2], Is.EqualTo(1.5f).Within(1e-5));
            float[] rotations = result.Glb.Output(node, "rotation");
            var actual = new Quaternion(rotations[120], rotations[121], rotations[122], rotations[123]);
            Assert.That(Mathf.Abs(Quaternion.Dot(actual, new Quaternion(0, -Mathf.Sin(Mathf.PI / 8), 0, Mathf.Cos(Mathf.PI / 8)))), Is.GreaterThan(.99999f));
            float[] rootMotion = result.Glb.Output(Node(result.Report, root.name), "translation");
            Assert.That(rootMotion[0], Is.EqualTo(0).Within(1e-6)); Assert.That(rootMotion[90], Is.EqualTo(-1).Within(1e-5));
            Assert.That(root.transform.localPosition, Is.EqualTo(original)); Assert.That(body.transform.localPosition, Is.EqualTo(Vector3.zero));
            Assert.That(body.transform.localRotation, Is.EqualTo(Quaternion.identity));
            Assert.That(AnimationUtility.GetEditorCurve(clip, EditorCurveBinding.FloatCurve("Body", typeof(Transform), "m_LocalPosition.x")).Evaluate(.5f), Is.EqualTo(1));
            Assert.That(result.Report["clips"][0].Value<bool>("exported"), Is.True);
            Assert.That(result.Report["clips"][0].Value<string>("status"), Is.EqualTo("exported"));
        }

        [Test]
        public void MorphSamplingPreservesUnanimatedShapeAndNormalizesFrameWeight()
        {
            Transform bone = Child("Bone", root.transform, Vector3.zero);
            Transform body = Child("Body", root.transform, Vector3.zero);
            mesh.bindposes = new[] { bone.worldToLocalMatrix * body.localToWorldMatrix };
            mesh.boneWeights = Enumerable.Range(0, 3).Select(_ => new BoneWeight { boneIndex0 = 0, weight0 = 1 }).ToArray();
            mesh.AddBlendShapeFrame("Smile", 50, new[] { Vector3.up * .1f, Vector3.zero, Vector3.zero }, new Vector3[3], new Vector3[3]);
            mesh.AddBlendShapeFrame("Other", 100, new[] { Vector3.zero, Vector3.up * .1f, Vector3.zero }, new Vector3[3], new Vector3[3]);
            var skin = body.gameObject.AddComponent<SkinnedMeshRenderer>(); skin.sharedMesh = mesh; skin.bones = new[] { bone }; skin.rootBone = bone; skin.sharedMaterial = material;
            skin.SetBlendShapeWeight(0, 10); skin.SetBlendShapeWeight(1, 25);
            AnimationClip clip = Clip("Smile"); Curve(clip, "Body", typeof(SkinnedMeshRenderer), "blendShape.Smile", 0, 50);
            var result = Export(clip, 30);
            float[] weights = result.Glb.Output(Node(result.Report, "Body"), "weights");
            Assert.That(weights.Length, Is.EqualTo(62)); Assert.That(weights[30], Is.EqualTo(.5f).Within(1e-5));
            Assert.That(weights[31], Is.EqualTo(.25f).Within(1e-5)); Assert.That(weights[60], Is.EqualTo(1).Within(1e-5));
            Assert.That(skin.GetBlendShapeWeight(0), Is.EqualTo(10)); Assert.That(skin.GetBlendShapeWeight(1), Is.EqualTo(25));
        }

        [Test]
        public void UnsupportedTracksAndEventsAreNotApplied()
        {
            GameObject body = MeshObject("Body"); AnimationClip clip = Clip("Mixed");
            Curve(clip, "Body", typeof(Transform), "m_LocalPosition.y", 0, 1);
            Curve(clip, "Body", typeof(GameObject), "m_IsActive", 1, 0);
            AnimationUtility.SetAnimationEvents(clip, new[] { new AnimationEvent { time = .5f, functionName = "ForbiddenSourceCallback" } });
            AnimationUtility.SetObjectReferenceCurve(clip, EditorCurveBinding.PPtrCurve("Body", typeof(MeshRenderer), "m_Materials.Array.data[0]"),
                new[] { new ObjectReferenceKeyframe { time = 0, value = material } });
            var result = Export(clip, 30);
            Assert.That(result.Report["clips"][0].Value<string>("status"), Is.EqualTo("partial"));
            Assert.That(result.Report["clips"][0].Value<int>("eventsStripped"), Is.EqualTo(1));
            Assert.That(result.Report["clips"][0].Value<int>("objectTracksOmitted"), Is.EqualTo(1));
            Assert.That(result.Report["clips"][0].Value<int>("unsupportedTracks"), Is.EqualTo(2));
            Assert.That(body.activeSelf, Is.True); Assert.That(body.GetComponent<MeshRenderer>().sharedMaterial, Is.SameAs(material));
            Assert.That(AnimationUtility.GetAnimationEvents(clip).Length, Is.EqualTo(1));
        }

        [Test]
        public void BudgetFailureDoesNotPublishAndRestoresSource()
        {
            MeshObject("Body"); AnimationClip clip = Clip("Too many samples"); Curve(clip, "Body", typeof(Transform), "m_LocalPosition.x", 0, 1);
            var options = new UnityAnimationExportOptions { MaxSampleValues = 1, Sources = new[] { new UnityAnimationSource(clip, root) } };
            Vector3 before = root.transform.localPosition;
            Assert.Catch<InvalidOperationException>(() => RigWorksAvatarWorker.Export(root, Path.Combine(temporary, "budget"), options));
            Assert.That(Directory.GetFileSystemEntries(temporary), Is.Empty); Assert.That(root.transform.localPosition, Is.EqualTo(before));
        }

        [Test]
        public void AmbiguousBindingsAreDiagnosedInsteadOfGuessing()
        {
            MeshObject("Body"); MeshObject("Body"); AnimationClip clip = Clip("Ambiguous"); Curve(clip, "Body", typeof(Transform), "m_LocalPosition.x", 0, 1);
            var result = Export(clip, 30);
            Assert.That(result.Report["clips"][0].Value<bool>("exported"), Is.False);
            Assert.That(result.Report["clips"][0].Value<string>("reason"), Does.Contain("Ambiguous"));
            Assert.That(result.Report.Value<bool>("animationClipsExported"), Is.False);
            Assert.That(result.Glb.Json["animations"] == null || !result.Glb.Json["animations"].Any(), Is.True);
        }

        [Test]
        public void HumanoidClipUsesAvatarSolvedPose()
        {
            var bones = HumanSkeleton();
            var human = bones.Select(pair => new HumanBone { boneName = pair.Value.name, humanName = HumanTrait.BoneName[(int)pair.Key],
                limit = new HumanLimit { useDefaultValues = true } }).ToArray();
            var skeleton = root.GetComponentsInChildren<Transform>(true).Select(t => new SkeletonBone { name = t.name,
                position = t.localPosition, rotation = t.localRotation, scale = t.localScale }).ToArray();
            Avatar avatar = AvatarBuilder.BuildHumanAvatar(root, new HumanDescription { human = human, skeleton = skeleton,
                upperArmTwist = .5f, lowerArmTwist = .5f, upperLegTwist = .5f, lowerLegTwist = .5f, armStretch = .05f, legStretch = .05f, feetSpacing = 0 });
            owned.Add(avatar); Assert.That(avatar.isValid && avatar.isHuman, Is.True, "Fixture Avatar must bind a real Human skeleton.");
            Animator animator = root.AddComponent<Animator>(); animator.avatar = avatar; animator.fireEvents = false;
            MeshObject("Body"); AnimationClip clip = Clip("Arm muscle");
            int muscle = HumanTrait.MuscleFromBone((int)HumanBodyBones.LeftUpperArm, 0);
            Assert.That(muscle, Is.GreaterThanOrEqualTo(0)); Curve(clip, "", typeof(Animator), HumanTrait.MuscleName[muscle], 0, .75f);
            Assert.That(clip.isHumanMotion, Is.True, "Fixture must contain Unity Humanoid muscle motion.");
            Quaternion before = bones[HumanBodyBones.LeftUpperArm].localRotation;
            var result = Export(clip, 30);
            Assert.That(result.Report["clips"][0].Value<bool>("exported"), Is.True, result.Report["clips"][0].ToString());
            float[] values = result.Glb.Output(Node(result.Report, bones[HumanBodyBones.LeftUpperArm].name), "rotation");
            Quaternion first = new Quaternion(values[0], values[1], values[2], values[3]);
            Quaternion last = new Quaternion(values[values.Length - 4], values[values.Length - 3], values[values.Length - 2], values[values.Length - 1]);
            Assert.That(Quaternion.Angle(first, last), Is.GreaterThan(5), "Muscle evaluation must solve moving bone rotations.");
            Assert.That(bones[HumanBodyBones.LeftUpperArm].localRotation, Is.EqualTo(before));
            Assert.That(animator.runtimeAnimatorController, Is.Null);
        }

        private Dictionary<HumanBodyBones, Transform> HumanSkeleton()
        {
            var bones = new Dictionary<HumanBodyBones, Transform>();
            Transform Add(HumanBodyBones role, Transform parent, Vector3 position)
            { Transform bone = Child(role.ToString(), parent, position); bones.Add(role, bone); return bone; }
            Transform hips = Add(HumanBodyBones.Hips, root.transform, new Vector3(0, 1, 0));
            Transform spine = Add(HumanBodyBones.Spine, hips, new Vector3(0, .2f, 0));
            Transform chest = Add(HumanBodyBones.Chest, spine, new Vector3(0, .2f, 0));
            Transform neck = Add(HumanBodyBones.Neck, chest, new Vector3(0, .2f, 0)); Add(HumanBodyBones.Head, neck, new Vector3(0, .15f, 0));
            foreach (bool left in new[] { true, false })
            {
                float side = left ? 1 : -1;
                Transform arm = Add(left ? HumanBodyBones.LeftUpperArm : HumanBodyBones.RightUpperArm, chest, new Vector3(side * .2f, .15f, 0));
                Transform forearm = Add(left ? HumanBodyBones.LeftLowerArm : HumanBodyBones.RightLowerArm, arm, new Vector3(side * .3f, 0, 0));
                Add(left ? HumanBodyBones.LeftHand : HumanBodyBones.RightHand, forearm, new Vector3(side * .3f, 0, 0));
                Transform leg = Add(left ? HumanBodyBones.LeftUpperLeg : HumanBodyBones.RightUpperLeg, hips, new Vector3(side * .1f, 0, 0));
                Transform shin = Add(left ? HumanBodyBones.LeftLowerLeg : HumanBodyBones.RightLowerLeg, leg, new Vector3(0, -.45f, 0));
                Add(left ? HumanBodyBones.LeftFoot : HumanBodyBones.RightFoot, shin, new Vector3(0, -.45f, .05f));
            }
            return bones;
        }

        [Test]
        public void SingleFrameClipHasStrictlyIncreasingTimeKeys()
        {
            MeshObject("Body");
            AnimationClip clip = Clip("Single frame");
            float end = 1f / 60;
            AnimationUtility.SetEditorCurve(clip, EditorCurveBinding.FloatCurve("Body", typeof(Transform), "m_LocalPosition.x"),
                AnimationCurve.Linear(0, 0, end, 1));
            var result = Export(clip, 60);
            float[] times = result.Glb.Input(Node(result.Report, "Body"), "translation");
            Assert.That(times.Length, Is.EqualTo(2));
            Assert.That(times[1], Is.EqualTo(end));
            Assert.That(times[1], Is.GreaterThan(times[0]));
        }

        private (JObject Report, GlbData Glb) Export(AnimationClip clip, int rate)
        {
            string report = RigWorksAvatarWorker.Export(root, Path.Combine(temporary, "export"), new UnityAnimationExportOptions
                { SampleRate = rate, Sources = new[] { new UnityAnimationSource(clip, root) } });
            return (JObject.Parse(File.ReadAllText(report)), new GlbData(Path.Combine(Path.GetDirectoryName(report), "model.glb")));
        }
        private static int Node(JObject report, string sourceName) { return report["nodes"].Single(n => n.Value<string>("sourceName") == sourceName).Value<int>("nodeIndex"); }
        private AnimationClip Clip(string name) { var clip = new AnimationClip { name = name }; owned.Add(clip); return clip; }
        private static void Curve(AnimationClip clip, string path, Type type, string property, float from, float to)
        { AnimationUtility.SetEditorCurve(clip, EditorCurveBinding.FloatCurve(path, type, property), AnimationCurve.Linear(0, from, 1, to)); }
        private static Transform Child(string name, Transform parent, Vector3 position)
        { var child = new GameObject(name); child.transform.SetParent(parent, false); child.transform.localPosition = position; return child.transform; }
        private GameObject MeshObject(string name)
        {
            Transform child = Child(name, root.transform, Vector3.zero); child.gameObject.AddComponent<MeshFilter>().sharedMesh = mesh;
            child.gameObject.AddComponent<MeshRenderer>().sharedMaterial = material; return child.gameObject;
        }

        private sealed class GlbData
        {
            public readonly JObject Json;
            private readonly byte[] binary;
            public GlbData(string file)
            {
                using (var stream = File.OpenRead(file)) using (var reader = new BinaryReader(stream))
                {
                    Assert.That(reader.ReadUInt32(), Is.EqualTo(0x46546c67)); Assert.That(reader.ReadUInt32(), Is.EqualTo(2)); reader.ReadUInt32();
                    int bytes = reader.ReadInt32(); Assert.That(reader.ReadUInt32(), Is.EqualTo(0x4e4f534a));
                    Json = JObject.Parse(Encoding.UTF8.GetString(reader.ReadBytes(bytes)).TrimEnd(' ', '\0'));
                    int binaryBytes = reader.ReadInt32(); Assert.That(reader.ReadUInt32(), Is.EqualTo(0x004e4942)); binary = reader.ReadBytes(binaryBytes);
                }
            }
            public float[] Input(int node, string path) { return Read(Sampler(node, path).Value<int>("input")); }
            public float[] Output(int node, string path) { return Read(Sampler(node, path).Value<int>("output")); }
            private JToken Sampler(int node, string path)
            {
                JToken animation = Json["animations"][0];
                JToken channel = animation["channels"].Single(c => c["target"].Value<int>("node") == node && c["target"].Value<string>("path") == path);
                return animation["samplers"][channel.Value<int>("sampler")];
            }
            private float[] Read(int index)
            {
                JToken accessor = Json["accessors"][index], view = Json["bufferViews"][accessor.Value<int>("bufferView")];
                Assert.That(accessor.Value<int>("componentType"), Is.EqualTo(5126));
                string type = accessor.Value<string>("type"); int width = type == "SCALAR" ? 1 : type == "VEC3" ? 3 : type == "VEC4" ? 4 : throw new InvalidDataException(type);
                int count = accessor.Value<int>("count"), offset = view.Value<int?>("byteOffset").GetValueOrDefault() + accessor.Value<int?>("byteOffset").GetValueOrDefault();
                int stride = view.Value<int?>("byteStride") ?? width * 4;
                var result = new float[count * width];
                for (int i = 0; i < count; i++) for (int j = 0; j < width; j++) result[i * width + j] = BitConverter.ToSingle(binary, offset + i * stride + j * 4);
                return result;
            }
        }
    }
}
