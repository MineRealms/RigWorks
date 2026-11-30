using System;
using System.IO;
using System.Linq;
using Newtonsoft.Json.Linq;
using NUnit.Framework;
using UnityEditor.SceneManagement;
using UnityEngine;
using UnityEngine.SceneManagement;
using Object = UnityEngine.Object;

namespace RigWorks.UnityWorker.Tests
{
    public sealed class RigWorksAvatarWorkerTests
    {
        // Also supports Pipeline script-run when package tests are not enabled in manifest testables.
        public static int RunValidation()
        {
            string[] names = {
                nameof(ExportPreservesOriginalAndUsesStableUniqueNames),
                nameof(SkinnedMorphDefaultsAreReportedInUnityAndGltfUnits),
                nameof(MissingMaterialFailsWithoutPublishingOrLeavingStaging),
                nameof(UnusedMissingBonesAreCompactedWithoutMutatingSourceWeights),
                nameof(WeightedMissingBoneIsRejectedAndSourceIsPreserved),
                nameof(NormalizedCopyHasUniformHeightAndGroundOffset),
                nameof(NormalizationUsesSkinnedMorphGeometry)
            };
            foreach (string name in names)
            {
                var fixture = new RigWorksAvatarWorkerTests();
                try { fixture.SetUp(); typeof(RigWorksAvatarWorkerTests).GetMethod(name).Invoke(fixture, null); }
                finally { fixture.TearDown(); }
            }
            return names.Length;
        }

        private Scene scene;
        private GameObject source;
        private Mesh mesh;
        private Material material;
        private string temporary;

        [SetUp]
        public void SetUp()
        {
            scene = EditorSceneManager.NewPreviewScene();
            source = new GameObject("Fixture");
            SceneManager.MoveGameObjectToScene(source, scene);
            source.transform.localPosition = new Vector3(12, 3, -5);
            Shader shader = Shader.Find("Standard");
            if (!shader) shader = Shader.Find("Universal Render Pipeline/Lit");
            Assert.That(shader, Is.Not.Null, "Fixture needs a supported installed surface shader.");
            material = new Material(shader);
            mesh = new Mesh { name = "FixtureTriangle" };
            mesh.vertices = new[] { Vector3.zero, Vector3.right, Vector3.up };
            mesh.triangles = new[] { 0, 1, 2 };
            mesh.uv = new[] { Vector2.zero, Vector2.right, Vector2.up };
            mesh.RecalculateNormals(); mesh.RecalculateBounds();
            temporary = Path.Combine(Path.GetTempPath(), "rigworks-worker-test-" + Guid.NewGuid().ToString("N"));
            Directory.CreateDirectory(temporary);
        }

        [TearDown]
        public void TearDown()
        {
            if (scene.IsValid()) EditorSceneManager.ClosePreviewScene(scene);
            if (mesh) Object.DestroyImmediate(mesh);
            if (material) Object.DestroyImmediate(material);
            if (Directory.Exists(temporary)) Directory.Delete(temporary, true);
        }

        [Test]
        public void ExportPreservesOriginalAndUsesStableUniqueNames()
        {
            AddMesh("Duplicate"); AddMesh("Duplicate");
            Vector3 originalPosition = source.transform.localPosition;
            string first = RigWorksAvatarWorker.Export(source, Path.Combine(temporary, "first"));
            string second = RigWorksAvatarWorker.Export(source, Path.Combine(temporary, "second"));
            JObject a = JObject.Parse(File.ReadAllText(first));
            JObject b = JObject.Parse(File.ReadAllText(second));
            string[] names = a["nodes"].Select(n => n.Value<string>("node")).ToArray();
            Assert.That(names.Distinct(StringComparer.Ordinal).Count(), Is.EqualTo(names.Length));
            Assert.That(b["nodes"].Select(n => n.Value<string>("node")).ToArray(), Is.EqualTo(names));
            Assert.That(source.name, Is.EqualTo("Fixture"));
            Assert.That(source.transform.localPosition, Is.EqualTo(originalPosition));
            Assert.That(source.transform.GetChild(0).name, Is.EqualTo("Duplicate"));
            Assert.That(source.transform.GetChild(0).GetComponent<MeshRenderer>().sharedMaterial, Is.SameAs(material));
            Assert.That(a.Value<bool>("rigWorksAvatarComplete"), Is.False);
            Assert.That(a.Value<bool>("animationClipsExported"), Is.False);
            Assert.That(File.Exists(Path.Combine(Path.GetDirectoryName(first), "model.glb")), Is.True);
            Assert.Throws<IOException>(() => RigWorksAvatarWorker.Export(source, Path.GetDirectoryName(first)));
        }

        [Test]
        public void SkinnedMorphDefaultsAreReportedInUnityAndGltfUnits()
        {
            GameObject bone = new GameObject("Bone"); bone.transform.SetParent(source.transform, false);
            GameObject body = new GameObject("Body"); body.transform.SetParent(source.transform, false);
            mesh.bindposes = new[] { bone.transform.worldToLocalMatrix * body.transform.localToWorldMatrix };
            mesh.boneWeights = Enumerable.Range(0, 3).Select(_ => new BoneWeight { boneIndex0 = 0, weight0 = 1 }).ToArray();
            mesh.AddBlendShapeFrame("Smile", 100, new[] { Vector3.up * .1f, Vector3.zero, Vector3.zero }, new Vector3[3], new Vector3[3]);
            var skin = body.AddComponent<SkinnedMeshRenderer>();
            skin.sharedMesh = mesh; skin.bones = new[] { bone.transform }; skin.rootBone = bone.transform;
            skin.sharedMaterial = material; skin.SetBlendShapeWeight(0, 25);
            string result = RigWorksAvatarWorker.Export(source, Path.Combine(temporary, "skin"));
            JObject report = JObject.Parse(File.ReadAllText(result));
            JToken shape = report["meshes"][0]["morphs"][0];
            Assert.That(shape.Value<float>("unityNeutralWeight"), Is.EqualTo(25));
            Assert.That(shape.Value<float>("gltfNeutralWeight"), Is.EqualTo(.25f));
            Assert.That(skin.GetBlendShapeWeight(0), Is.EqualTo(25));
        }

        [Test]
        public void MissingMaterialFailsWithoutPublishingOrLeavingStaging()
        {
            GameObject child = AddMesh("Invalid"); child.GetComponent<MeshRenderer>().sharedMaterials = new Material[] { null };
            Assert.Throws<InvalidOperationException>(() => RigWorksAvatarWorker.Export(source, Path.Combine(temporary, "failed")));
            Assert.That(Directory.GetFileSystemEntries(temporary), Is.Empty);
        }

        [Test]
        public void UnusedMissingBonesAreCompactedWithoutMutatingSourceWeights()
        {
            GameObject bone = new GameObject("Bone"); bone.transform.SetParent(source.transform, false);
            GameObject body = new GameObject("Body"); body.transform.SetParent(source.transform, false);
            mesh.bindposes = new[] { Matrix4x4.identity, bone.transform.worldToLocalMatrix * body.transform.localToWorldMatrix };
            mesh.boneWeights = Enumerable.Range(0, 3).Select(_ => new BoneWeight { boneIndex0 = 1, weight0 = 1 }).ToArray();
            var skin = body.AddComponent<SkinnedMeshRenderer>();
            skin.sharedMesh = mesh; skin.bones = new[] { null, bone.transform }; skin.rootBone = bone.transform;
            skin.sharedMaterial = material;
            string result = RigWorksAvatarWorker.Export(source, Path.Combine(temporary, "compact"));
            JObject report = JObject.Parse(File.ReadAllText(result));
            Assert.That(report["meshes"][0].Value<int>("bones"), Is.EqualTo(1));
            Assert.That(report["meshes"][0].Value<int>("bindPoses"), Is.EqualTo(1));
            Assert.That(mesh.bindposes.Length, Is.EqualTo(2));
            Assert.That(mesh.boneWeights.All(weight => weight.boneIndex0 == 1 && weight.weight0 == 1), Is.True);
            Assert.That(skin.bones.Length, Is.EqualTo(2));
        }

        [Test]
        public void WeightedMissingBoneIsRejectedAndSourceIsPreserved()
        {
            GameObject body = new GameObject("Body"); body.transform.SetParent(source.transform, false);
            mesh.bindposes = new[] { Matrix4x4.identity };
            mesh.boneWeights = Enumerable.Range(0, 3).Select(_ => new BoneWeight { boneIndex0 = 0, weight0 = 1 }).ToArray();
            var skin = body.AddComponent<SkinnedMeshRenderer>();
            skin.sharedMesh = mesh; skin.bones = new Transform[] { null }; skin.sharedMaterial = material;
            Assert.Throws<InvalidOperationException>(() => RigWorksAvatarWorker.Export(source, Path.Combine(temporary, "missing-bone")));
            Assert.That(Directory.GetFileSystemEntries(temporary), Is.Empty);
            Assert.That(mesh.boneWeights.Length, Is.EqualTo(3));
        }

        [Test]
        public void NormalizedCopyHasUniformHeightAndGroundOffset()
        {
            GameObject body = AddMesh("Body");
            body.transform.localPosition = new Vector3(0, -.5f, 0);
            string path = RigWorksAvatarWorker.ExportNormalized(source, Path.Combine(temporary, "normalized"), 1.85f);
            JObject report = JObject.Parse(File.ReadAllText(path));
            Assert.That(report.Value<bool>("targetHeightApplied"), Is.True);
            Assert.That(report["normalization"].Value<float>("sourceHeight"), Is.EqualTo(1).Within(1e-6));
            JObject parent = report["nodes"].OfType<JObject>().Single(node => node.Value<string>("generated") == "uniform_height_and_feet");
            Assert.That(parent["gltfLocalScale"].Values<float>().ToArray(), Is.EqualTo(new[] { 1.85f, 1.85f, 1.85f }).Within(1e-6));
            Assert.That(parent["gltfLocalTranslation"][1].Value<float>(), Is.EqualTo(.925f).Within(1e-6));
            Assert.That(parent.Value<int>("nodeIndex"), Is.GreaterThanOrEqualTo(0));
            Assert.That(source.transform.localPosition, Is.EqualTo(new Vector3(12, 3, -5)));
            Assert.That(body.transform.localPosition.y, Is.EqualTo(-.5f));
            Assert.Throws<ArgumentOutOfRangeException>(() => RigWorksAvatarWorker.ExportNormalized(source, Path.Combine(temporary, "bad"), float.NaN));
            Assert.That(Directory.GetDirectories(temporary).Length, Is.EqualTo(1));
        }

        [Test]
        public void NormalizationUsesSkinnedMorphGeometry()
        {
            var bone = new GameObject("Joint").transform;
            bone.SetParent(source.transform, false);
            var body = new GameObject("Body"); body.transform.SetParent(source.transform, false);
            mesh.bindposes = new[] { Matrix4x4.identity };
            mesh.boneWeights = Enumerable.Range(0, 3).Select(_ => new BoneWeight { boneIndex0 = 0, weight0 = 1 }).ToArray();
            mesh.AddBlendShapeFrame("Stretch", 100, new[] { Vector3.zero, Vector3.zero, Vector3.up }, new Vector3[3], new Vector3[3]);
            var skin = body.AddComponent<SkinnedMeshRenderer>();
            skin.sharedMesh = mesh; skin.bones = new[] { bone }; skin.rootBone = bone; skin.sharedMaterial = material;
            skin.SetBlendShapeWeight(0, 50);
            string path = RigWorksAvatarWorker.ExportNormalized(source, Path.Combine(temporary, "normalized-skin"), 1.85f);
            JObject report = JObject.Parse(File.ReadAllText(path));
            Assert.That(report["normalization"].Value<float>("sourceHeight"), Is.EqualTo(1.5f).Within(1e-6));
            Assert.That(report["normalization"].Value<float>("uniformScale"), Is.EqualTo(1.85f / 1.5f).Within(1e-6));
            Assert.That(skin.GetBlendShapeWeight(0), Is.EqualTo(50));
            Assert.That(source.transform.parent, Is.Null);
            Assert.That(source.transform.localScale, Is.EqualTo(Vector3.one));
        }

        private GameObject AddMesh(string name)
        {
            GameObject child = new GameObject(name); child.transform.SetParent(source.transform, false);
            child.AddComponent<MeshFilter>().sharedMesh = mesh;
            child.AddComponent<MeshRenderer>().sharedMaterial = material;
            return child;
        }
    }
}
