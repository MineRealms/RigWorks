using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Security.Cryptography;
using System.Text;
using Newtonsoft.Json;
using Newtonsoft.Json.Linq;
using UnityEditor;
using UnityEditor.PackageManager;
using UnityEditor.SceneManagement;
using UnityEngine;
using UnityEngine.Rendering;
using UnityEngine.SceneManagement;
using UnityGLTF;
using UnityGLTF.Plugins;
using Object = UnityEngine.Object;
using PackageInfo = UnityEditor.PackageManager.PackageInfo;

namespace RigWorks.UnityWorker
{
    /// <summary>Explicit geometry extraction. Does not instantiate source components or run avatar build pipelines.</summary>
    public static class RigWorksAvatarWorker
    {
        public const string WorkerVersion = "0.2.0";
        public const string UnityGltfVersion = "2.25.1";
        private const int MaxNodes = 32768;
        private const int MaxMaterials = 4096;
        private const long MaxVertices = 4_000_000;
        private const long MaxMorphVertexDeltas = 8_000_000;
        private const long MaxTexturePixels = 64L * 1024 * 1024;
        private const long MaxGlbBytes = 1024L * 1024 * 1024;

        private static readonly Dictionary<string, HumanBodyBones> Roles = new Dictionary<string, HumanBodyBones>
        {
            { "hips", HumanBodyBones.Hips }, { "spine", HumanBodyBones.Spine }, { "chest", HumanBodyBones.Chest },
            { "neck", HumanBodyBones.Neck }, { "head", HumanBodyBones.Head },
            { "left_shoulder", HumanBodyBones.LeftShoulder }, { "right_shoulder", HumanBodyBones.RightShoulder },
            { "left_upper_arm", HumanBodyBones.LeftUpperArm }, { "right_upper_arm", HumanBodyBones.RightUpperArm },
            { "left_forearm", HumanBodyBones.LeftLowerArm }, { "right_forearm", HumanBodyBones.RightLowerArm },
            { "left_hand", HumanBodyBones.LeftHand }, { "right_hand", HumanBodyBones.RightHand },
            { "left_thigh", HumanBodyBones.LeftUpperLeg }, { "right_thigh", HumanBodyBones.RightUpperLeg },
            { "left_shin", HumanBodyBones.LeftLowerLeg }, { "right_shin", HumanBodyBones.RightLowerLeg },
            { "left_foot", HumanBodyBones.LeftFoot }, { "right_foot", HumanBodyBones.RightFoot }
        };

        [MenuItem("Tools/RigWorks/Export selected avatar source...")]
        public static void ExportSelected()
        {
            string parent = EditorUtility.OpenFolderPanel("RigWorks source export parent", "", "");
            if (string.IsNullOrEmpty(parent)) return;
            string destination = Path.Combine(parent, "rigworks-unity-" + DateTime.UtcNow.ToString("yyyyMMdd-HHmmss", CultureInfo.InvariantCulture));
            try { ExportSelectedTo(destination); }
            catch (Exception error) { Debug.LogException(error); throw; }
        }

        [MenuItem("Tools/RigWorks/Export selected avatar source...", true)]
        private static bool CanExportSelected() { return Selection.activeGameObject && !EditorApplication.isPlayingOrWillChangePlaymode; }

        [MenuItem("Tools/RigWorks/Export selected avatar (1.85 + clips)...")]
        public static void ExportSelectedNormalized()
        {
            if (!Selection.activeGameObject) throw new InvalidOperationException("Select one avatar hierarchy root first.");
            string parent = EditorUtility.OpenFolderPanel("RigWorks source export parent", "", "");
            if (string.IsNullOrEmpty(parent)) return;
            string destination = Path.Combine(parent, "rigworks-unity-" + DateTime.UtcNow.ToString("yyyyMMdd-HHmmss", CultureInfo.InvariantCulture));
            try { ExportNormalized(Selection.activeGameObject, destination, 1.85f, new UnityAnimationExportOptions()); }
            catch (Exception error) { Debug.LogException(error); throw; }
        }

        [MenuItem("Tools/RigWorks/Export selected avatar (1.85 + clips)...", true)]
        private static bool CanExportSelectedNormalized() { return CanExportSelected(); }

        public static string ExportSelectedTo(string outputDirectory)
        {
            if (!Selection.activeGameObject) throw new InvalidOperationException("Select one avatar hierarchy root first.");
            return Export(Selection.activeGameObject, outputDirectory);
        }

        public static string ExportByGlobalId(string globalObjectId, string outputDirectory)
        {
            if (!GlobalObjectId.TryParse(globalObjectId, out GlobalObjectId id)) throw new ArgumentException("Invalid Unity GlobalObjectId.");
            Object source = GlobalObjectId.GlobalObjectIdentifierToObjectSlow(id);
            GameObject gameObject = source as GameObject;
            if (!gameObject && source is Component component) gameObject = component.gameObject;
            if (!gameObject) throw new InvalidOperationException("Avatar object is not loaded. Open its scene explicitly before exporting.");
            return Export(gameObject, outputDirectory);
        }

        /// <summary>Batch entry reads an existing loaded root. It intentionally does not open/import a scene or package.</summary>
        public static void BatchExport()
        {
            try
            {
                string[] args = Environment.GetCommandLineArgs();
                ExportByGlobalId(Argument(args, "-rigworksRoot"), Argument(args, "-rigworksOutput"));
                if (Application.isBatchMode) EditorApplication.Exit(0);
            }
            catch (Exception error)
            {
                Debug.LogException(error);
                if (Application.isBatchMode) EditorApplication.Exit(1);
                throw;
            }
        }

        private static string Argument(string[] args, string name)
        {
            int index = Array.IndexOf(args, name);
            if (index < 0 || index + 1 >= args.Length || string.IsNullOrWhiteSpace(args[index + 1]))
                throw new ArgumentException("Missing worker argument " + name);
            return args[index + 1];
        }

        /// <summary>Writes a new directory with model.glb and rigworks-unity-source.json; existing paths are never overwritten.</summary>
        public static string Export(GameObject sourceRoot, string outputDirectory)
        {
            return Export(sourceRoot, outputDirectory, null);
        }

        public static string Export(GameObject sourceRoot, string outputDirectory, UnityAnimationExportOptions animationOptions)
        {
            return ExportCore(sourceRoot, outputDirectory, animationOptions, null);
        }

        /// <summary>Uniformly normalizes visible neutral geometry and feet in an owned parent, without editing the source or clips.</summary>
        public static string ExportNormalized(GameObject sourceRoot, string outputDirectory, float targetHeight,
            UnityAnimationExportOptions animationOptions = null)
        {
            if (float.IsNaN(targetHeight) || float.IsInfinity(targetHeight) || targetHeight < .1f || targetHeight > 10)
                throw new ArgumentOutOfRangeException(nameof(targetHeight), "Target height must be between 0.1 and 10 units.");
            return ExportCore(sourceRoot, outputDirectory, animationOptions, targetHeight);
        }

        private static string ExportCore(GameObject sourceRoot, string outputDirectory, UnityAnimationExportOptions animationOptions, float? targetHeight)
        {
            if (!sourceRoot) throw new ArgumentNullException(nameof(sourceRoot));
            animationOptions?.Validate();
            if (EditorApplication.isPlayingOrWillChangePlaymode || EditorApplication.isCompiling || EditorApplication.isUpdating)
                throw new InvalidOperationException("Export requires an idle Editor in Edit Mode.");
            PackageInfo package = PackageInfo.FindForAssembly(typeof(GLTFSceneExporter).Assembly);
            if (package == null || package.version != UnityGltfVersion)
                throw new InvalidOperationException("RigWorks worker requires UnityGLTF " + UnityGltfVersion + "; found " + (package?.version ?? "unknown"));
            ValidateExporterHooks();
            string destination = Path.GetFullPath(outputDirectory);
            string project = Path.GetFullPath(Path.Combine(Application.dataPath, ".."));
            if (Inside(destination, Path.Combine(project, "Assets")) || Inside(destination, Path.Combine(project, "Packages"))
                || Inside(destination, Path.Combine(project, "Library")))
                throw new ArgumentException("Export outside Assets, Packages and Library to avoid import callbacks.");
            if (Directory.Exists(destination) || File.Exists(destination)) throw new IOException("Output already exists: " + destination);
            string parent = Path.GetDirectoryName(destination);
            if (string.IsNullOrEmpty(parent)) throw new ArgumentException("Output requires a parent directory.");
            Directory.CreateDirectory(parent);
            string staging = Path.Combine(parent, ".rigworks-unity-" + Guid.NewGuid().ToString("N"));
            Directory.CreateDirectory(staging);
            Scene preview = EditorSceneManager.NewPreviewScene();
            var owned = new List<Object>();
            GLTFSettings settings = null;
            bool published = false;
            try
            {
                var job = new ExportJob(sourceRoot, preview, owned);
                job.Build();
                if (targetHeight.HasValue) job.Normalize(targetHeight.Value);
                settings = ScriptableObject.CreateInstance<GLTFSettings>();
                settings.hideFlags = HideFlags.HideAndDontSave;
                // No exporter feature plugins or project-specific material/animation extensions.
                owned.AddRange(settings.ExportPlugins.Cast<Object>());
                owned.AddRange(settings.ImportPlugins.Cast<Object>());
                settings.ExportPlugins.Clear();
                settings.ImportPlugins.Clear();
                settings.ExportNames = true;
                settings.ExportFullPath = false;
                settings.ExportAnimations = false;
                settings.ExportDisabledGameObjects = true;
                settings.UseMainCameraVisibility = false;
                settings.BakeSkinnedMeshes = false;
                settings.BlendShapeExportProperties = GLTFSettings.BlendShapeExportPropertyFlags.PositionOnly
                    | GLTFSettings.BlendShapeExportPropertyFlags.Normal | GLTFSettings.BlendShapeExportPropertyFlags.Tangent;
                settings.BlendShapeExportSparseAccessors = true;
                var context = new ExportContext(settings) { TreatEmptyRootAsScene = false, ExportLayers = -1 };
                context.AfterNodeExport = (exporter, gltf, transform, node) => job.ExportedNode(transform, node);
                context.AfterSceneExport = (exporter, gltf) => {
                    job.FinishNodes(gltf);
                    if (animationOptions != null && animationOptions.Enabled) job.ExportAnimations(exporter, gltf, animationOptions);
                };
                var sceneExporter = new GLTFSceneExporter(new[] { job.CloneRoot }, context);
                sceneExporter.SaveGLB(staging, "model");
                string model = Path.Combine(staging, "model.glb");
                ValidateGlb(model);
                JObject report = job.Report();
                report["modelSha256"] = HashFile(model);
                report["modelBytes"] = new FileInfo(model).Length;
                File.WriteAllText(Path.Combine(staging, "rigworks-unity-source.json"), report.ToString(Formatting.Indented), new UTF8Encoding(false));
                Directory.Move(staging, destination);
                published = true;
                Debug.Log("RigWorks exported avatar source to " + destination + ". Review the report for supported clips and unconverted behavior.");
                return Path.Combine(destination, "rigworks-unity-source.json");
            }
            finally
            {
                if (preview.IsValid()) EditorSceneManager.ClosePreviewScene(preview);
                foreach (Object item in owned) if (item) Object.DestroyImmediate(item);
                if (settings) Object.DestroyImmediate(settings);
                if (!published && Directory.Exists(staging)) Directory.Delete(staging, true);
            }
        }

        private static bool Inside(string path, string directory)
        {
            StringComparison comparison = Application.platform == RuntimePlatform.WindowsEditor ? StringComparison.OrdinalIgnoreCase : StringComparison.Ordinal;
            string normalized = Path.GetFullPath(directory).TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar);
            return path.Equals(normalized, comparison) || path.StartsWith(normalized + Path.DirectorySeparatorChar, comparison);
        }

        private static void ValidateExporterHooks()
        {
            // GLTFSettings.OnEnable discovers plugins, so inspect ownership before constructing settings.
            foreach (Type type in TypeCache.GetTypesDerivedFrom<GLTFPlugin>())
            {
                if (type.IsAbstract) continue;
                PackageInfo owner = PackageInfo.FindForAssembly(type.Assembly);
                if (owner == null || owner.name != "org.khronos.unitygltf" || owner.version != UnityGltfVersion)
                    throw new InvalidOperationException("Source project has a custom UnityGLTF plugin. Use a dedicated worker project: " + type.FullName);
            }
            foreach (FieldInfo field in typeof(GLTFSceneExporter).GetFields(BindingFlags.Static | BindingFlags.Public | BindingFlags.NonPublic))
                if (typeof(Delegate).IsAssignableFrom(field.FieldType) && field.GetValue(null) != null)
                    throw new InvalidOperationException("UnityGLTF has a registered static callback. Use a dedicated worker project: " + field.Name);
        }

        private static void ValidateGlb(string path)
        {
            using (var stream = File.OpenRead(path))
            using (var reader = new BinaryReader(stream))
            {
                if (stream.Length < 20 || stream.Length > MaxGlbBytes || reader.ReadUInt32() != 0x46546c67
                    || reader.ReadUInt32() != 2 || reader.ReadUInt32() != stream.Length)
                    throw new IOException("UnityGLTF did not produce a supported bounded glTF 2.0 binary.");
            }
        }

        private static string HashFile(string path)
        {
            using (var input = File.OpenRead(path)) using (var sha = SHA256.Create()) return Hex(sha.ComputeHash(input));
        }

        private static string Hex(byte[] bytes) { return BitConverter.ToString(bytes).Replace("-", "").ToLowerInvariant(); }
        private static JArray Vec(Vector3 value) { return new JArray(value.x, value.y, value.z); }
        private static JArray Quat(Quaternion value) { return new JArray(value.x, value.y, value.z, value.w); }
        private static void Finite(float value) { if (float.IsNaN(value) || float.IsInfinity(value)) throw new InvalidOperationException("Non-finite avatar transform or Morph weight."); }

        private sealed class ExportJob
        {
            private readonly GameObject source;
            private readonly Scene preview;
            private readonly List<Object> owned;
            private readonly Dictionary<Transform, Transform> clones = new Dictionary<Transform, Transform>();
            private readonly Dictionary<Transform, JObject> nodeReports = new Dictionary<Transform, JObject>();
            private readonly Dictionary<GLTF.Schema.Node, JObject> emittedNodes = new Dictionary<GLTF.Schema.Node, JObject>();
            private readonly Dictionary<Material, Material> materialClones = new Dictionary<Material, Material>();
            private readonly Dictionary<Material, string> materialIds = new Dictionary<Material, string>();
            private readonly JArray nodes = new JArray(), meshes = new JArray(), materials = new JArray(), clips = new JArray(), warnings = new JArray();
            private readonly JObject humanoid = new JObject();
            private JObject normalization;
            private readonly HashSet<string> warningKeys = new HashSet<string>();
            private readonly HashSet<string> exportedNames = new HashSet<string>(StringComparer.Ordinal);
            private readonly HashSet<Texture> countedTextures = new HashSet<Texture>();
            private long vertices, morphVertexDeltas, texturePixels;
            private bool animationRequested;
            private int exportedClips;
            public Transform CloneRoot { get; private set; }

            public ExportJob(GameObject source, Scene preview, List<Object> owned) { this.source = source; this.preview = preview; this.owned = owned; }

            public void Build()
            {
                if (source.GetComponentsInChildren<Transform>(true).Length > MaxNodes) throw new InvalidOperationException("Avatar exceeds worker node budget.");
                CloneRoot = CloneHierarchy(source.transform, null, "0", 0);
                foreach (var pair in clones) CopyRenderers(pair.Key, pair.Value);
                if (meshes.Count == 0) throw new InvalidOperationException("Selected root has no supported enabled mesh renderers.");
                InventoryComponents();
                InventoryClips();
                MapHumanoid();
                Warn("POSE_NOT_CALIBRATED", "", "Exported local rotations describe the current scene pose. RigWorks reference/native axis calibration is still required.");
                Warn("BEHAVIOR_NOT_CONVERTED", "", "Animator controllers, constraints, physics and VRChat behavior are not evaluated or converted by the source worker.");
            }

            private Transform CloneHierarchy(Transform original, Transform parent, string stablePath, int depth)
            {
                if (depth > 128) throw new InvalidOperationException("Avatar exceeds worker hierarchy-depth budget.");
                string hint = new string(original.name.Where(c => char.IsLetterOrDigit(c) || c == '_').Take(24).ToArray());
                string identity = stablePath + ":" + original.name;
                string id;
                using (var sha = SHA256.Create()) id = "rw_" + Hex(sha.ComputeHash(Encoding.UTF8.GetBytes(identity))).Substring(0, 20) + "_" + hint;
                if (!exportedNames.Add(id)) throw new InvalidOperationException("Export node identity collision.");
                var gameObject = new GameObject(id);
                gameObject.SetActive(false);
                gameObject.hideFlags = HideFlags.HideAndDontSave;
                if (parent) gameObject.transform.SetParent(parent, false);
                else SceneManager.MoveGameObjectToScene(gameObject, preview);
                Transform clone = gameObject.transform;
                Vector3 position = parent ? original.localPosition : Vector3.zero;
                Quaternion rotation = original.localRotation;
                Vector3 scale = original.localScale;
                foreach (float value in new[] { position.x, position.y, position.z, rotation.x, rotation.y, rotation.z, rotation.w, scale.x, scale.y, scale.z }) Finite(value);
                clone.localPosition = position; clone.localRotation = rotation; clone.localScale = scale;
                clones.Add(original, clone);
                var report = new JObject
                {
                    ["node"] = id, ["sourceName"] = original.name, ["sourcePath"] = RelativePath(original),
                    ["sourceObjectId"] = GlobalObjectId.GetGlobalObjectIdSlow(original.gameObject).ToString(),
                    ["activeSelf"] = original.gameObject.activeSelf, ["activeInHierarchy"] = original.gameObject.activeInHierarchy,
                    ["unityLocalTranslation"] = Vec(original.localPosition), ["unityLocalRotation"] = Quat(original.localRotation), ["unityLocalScale"] = Vec(original.localScale)
                };
                nodes.Add(report); nodeReports.Add(clone, report);
                for (int i = 0; i < original.childCount; i++) CloneHierarchy(original.GetChild(i), clone, stablePath + "/" + i.ToString(CultureInfo.InvariantCulture) + ":" + original.GetChild(i).name, depth + 1);
                return clone;
            }

            private void CopyRenderers(Transform original, Transform clone)
            {
                foreach (Renderer renderer in original.GetComponents<Renderer>())
                {
                    if (!renderer.enabled || !ActiveWithinRoot(original))
                    {
                        Warn("HIDDEN_RENDERER_OMITTED", RelativePath(original), "Initially disabled/inactive geometry is omitted; expression toggles are not converted.");
                        continue;
                    }
                    if (renderer is SkinnedMeshRenderer skinned)
                    {
                        if (!skinned.sharedMesh) { Warn("MISSING_MESH", RelativePath(original), "SkinnedMeshRenderer has no mesh."); continue; }
                        Mesh exportedMesh = CompactSkin(skinned, out Transform[] bones);
                        var target = clone.gameObject.AddComponent<SkinnedMeshRenderer>();
                        target.sharedMesh = exportedMesh;
                        target.bones = bones;
                        target.rootBone = skinned.rootBone && clones.ContainsKey(skinned.rootBone) ? clones[skinned.rootBone] : null;
                        target.sharedMaterials = CopyMaterials(skinned.sharedMaterials);
                        target.localBounds = skinned.localBounds;
                        target.updateWhenOffscreen = true;
                        for (int i = 0; i < target.sharedMesh.blendShapeCount; i++)
                        {
                            float weight = skinned.GetBlendShapeWeight(i); Finite(weight); target.SetBlendShapeWeight(i, weight);
                        }
                        InventoryMesh(exportedMesh, original, target, target.sharedMaterials);
                    }
                    else if (renderer is MeshRenderer)
                    {
                        MeshFilter filter = original.GetComponent<MeshFilter>();
                        if (!filter || !filter.sharedMesh) { Warn("MISSING_MESH", RelativePath(original), "MeshRenderer has no MeshFilter mesh."); continue; }
                        clone.gameObject.AddComponent<MeshFilter>().sharedMesh = filter.sharedMesh;
                        var target = clone.gameObject.AddComponent<MeshRenderer>(); target.sharedMaterials = CopyMaterials(renderer.sharedMaterials);
                        InventoryMesh(filter.sharedMesh, original, null, target.sharedMaterials);
                    }
                    else Warn("RENDERER_NOT_CONVERTED", RelativePath(original), renderer.GetType().FullName + " is not supported by the source worker.");
                }
            }

            private Material[] CopyMaterials(Material[] originals)
            {
                var result = new Material[originals.Length];
                for (int i = 0; i < originals.Length; i++)
                {
                    Material original = originals[i];
                    if (!original) throw new InvalidOperationException("Renderer contains a missing material slot.");
                    if (!materialClones.TryGetValue(original, out Material clone))
                    {
                        if (materialClones.Count >= MaxMaterials) throw new InvalidOperationException("Avatar exceeds worker material budget.");
                        clone = new Material(original) { hideFlags = HideFlags.HideAndDontSave };
                        materialClones.Add(original, clone); owned.Add(clone);
                        string id = "material_" + materials.Count.ToString(CultureInfo.InvariantCulture);
                        materialIds.Add(clone, id);
                        materials.Add(MaterialReport(original, id));
                    }
                    result[i] = clone;
                }
                return result;
            }

            private Mesh CompactSkin(SkinnedMeshRenderer renderer, out Transform[] exportedBones)
            {
                Mesh mesh = renderer.sharedMesh;
                Transform[] originalBones = renderer.bones;
                Matrix4x4[] bindPoses = mesh.bindposes;
                var used = new SortedSet<int>();
                var sourceWeights = mesh.GetAllBoneWeights();
                var sourceCounts = mesh.GetBonesPerVertex();
                {
                    foreach (var weight in sourceWeights)
                    {
                        Finite(weight.weight);
                        if (weight.weight < 0) throw new InvalidOperationException("Negative skin weight in " + RelativePath(renderer.transform));
                        if (weight.weight == 0) continue;
                        if (weight.boneIndex < 0 || weight.boneIndex >= originalBones.Length || weight.boneIndex >= bindPoses.Length
                            || !originalBones[weight.boneIndex] || !clones.ContainsKey(originalBones[weight.boneIndex]))
                            throw new InvalidOperationException("Weighted skin bone is missing or outside the selected root: " + RelativePath(renderer.transform) + " index=" + weight.boneIndex);
                        used.Add(weight.boneIndex);
                    }
                    if (sourceCounts.Any(count => count > 4))
                        Warn("SKIN_INFLUENCE_APPROXIMATION", RelativePath(renderer.transform), "Source has more than four weights on some vertices; current export/runtime may reduce influences.");
                    exportedBones = used.Select(index => clones[originalBones[index]]).ToArray();
                    if (used.Count == originalBones.Length && bindPoses.Length == originalBones.Length) return mesh;
                    if (used.Count == 0)
                    {
                        Warn("SKIN_WITHOUT_WEIGHTS", RelativePath(renderer.transform), "Mesh has no weighted vertices; exported as rigid geometry.");
                        return mesh;
                    }
                    var remap = new Dictionary<int, int>();
                    int destination = 0;
                    foreach (int index in used) remap.Add(index, destination++);
                    // Mesh getters expose borrowed views; copy before a mesh mutation invalidates them.
                    var compactWeights = new Unity.Collections.NativeArray<BoneWeight1>(sourceWeights, Unity.Collections.Allocator.Temp);
                    var compactCounts = new Unity.Collections.NativeArray<byte>(sourceCounts, Unity.Collections.Allocator.Temp);
                    try
                    {
                        for (int index = 0; index < compactWeights.Length; index++)
                        {
                            BoneWeight1 weight = compactWeights[index];
                            weight.boneIndex = weight.weight > 0 ? remap[weight.boneIndex] : 0;
                            compactWeights[index] = weight;
                        }
                        Mesh result = Object.Instantiate(mesh);
                        result.name = mesh.name;
                        result.hideFlags = HideFlags.HideAndDontSave;
                        owned.Add(result);
                        result.bindposes = used.Select(index => bindPoses[index]).ToArray();
                        result.SetBoneWeights(compactCounts, compactWeights);
                        Warn("UNUSED_BONE_SLOTS_REMOVED", RelativePath(renderer.transform), "Compacted " + originalBones.Length + " source bone slots to " + used.Count + " weighted bones without changing bind transforms.");
                        return result;
                    }
                    finally { compactCounts.Dispose(); compactWeights.Dispose(); }
                }
            }

            private bool ActiveWithinRoot(Transform transform)
            {
                for (var current = transform; current; current = current.parent)
                {
                    if (!current.gameObject.activeSelf) return false;
                    if (current == source.transform) return true;
                }
                return false;
            }

            private JObject MaterialReport(Material material, string id)
            {
                string shader = material.shader ? material.shader.name : "";
                bool standard = shader == "Standard" || shader == "Standard (Specular setup)" || shader == "Universal Render Pipeline/Lit"
                    || shader == "Universal Render Pipeline/Unlit" || shader == "Unlit/Texture" || shader.StartsWith("UnityGLTF/", StringComparison.Ordinal);
                if (!standard) Warn("SHADER_APPROXIMATION", AssetDatabase.GetAssetPath(material), "Shader '" + shader + "' is not a validated RigWorks material adapter; GLB approximation requires review.");
                var textures = new JArray();
                foreach (string property in material.GetTexturePropertyNames())
                {
                    Texture texture = material.GetTexture(property);
                    if (!texture) continue;
                    if (countedTextures.Add(texture))
                    {
                        texturePixels += (long)texture.width * texture.height;
                        if (texturePixels > MaxTexturePixels) throw new InvalidOperationException("Avatar exceeds worker texture-pixel budget.");
                    }
                    string path = AssetDatabase.GetAssetPath(texture);
                    var importer = string.IsNullOrEmpty(path) ? null : AssetImporter.GetAtPath(path) as TextureImporter;
                    textures.Add(new JObject
                    {
                        ["property"] = property, ["name"] = texture.name, ["assetPath"] = path, ["width"] = texture.width, ["height"] = texture.height,
                        ["scale"] = new JArray(material.GetTextureScale(property).x, material.GetTextureScale(property).y),
                        ["offset"] = new JArray(material.GetTextureOffset(property).x, material.GetTextureOffset(property).y),
                        ["sRGB"] = importer ? (JToken)new JValue(importer.sRGBTexture) : JValue.CreateNull(),
                        ["textureType"] = importer ? importer.textureType.ToString() : "unknown"
                    });
                }
                return new JObject { ["id"] = id, ["name"] = material.name, ["assetPath"] = AssetDatabase.GetAssetPath(material),
                    ["shader"] = shader, ["validatedAdapter"] = standard, ["renderQueue"] = material.renderQueue, ["textures"] = textures };
            }

            private void InventoryMesh(Mesh mesh, Transform original, SkinnedMeshRenderer skin, Material[] exportedMaterials)
            {
                vertices += mesh.vertexCount;
                if (vertices > MaxVertices) throw new InvalidOperationException("Avatar exceeds worker vertex budget.");
                morphVertexDeltas += (long)mesh.vertexCount * mesh.blendShapeCount;
                if (morphVertexDeltas > MaxMorphVertexDeltas) throw new InvalidOperationException("Avatar exceeds worker Morph vertex budget.");
                var shapes = new JArray();
                for (int i = 0; i < mesh.blendShapeCount; i++)
                {
                    var frames = new JArray();
                    for (int frame = 0; frame < mesh.GetBlendShapeFrameCount(i); frame++) frames.Add(mesh.GetBlendShapeFrameWeight(i, frame));
                    if (frames.Count != 1) Warn("MULTIFRAME_MORPH_APPROXIMATION", RelativePath(original), "Morph '" + mesh.GetBlendShapeName(i) + "' uses multiple frames; UnityGLTF exports its final frame.");
                    if (frames.Count == 0 || Math.Abs(frames.Last.Value<float>()) < 1e-8f) throw new InvalidOperationException("Morph has no usable final frame weight: " + mesh.GetBlendShapeName(i));
                    shapes.Add(new JObject { ["name"] = mesh.GetBlendShapeName(i), ["frameWeights"] = frames,
                        ["unityNeutralWeight"] = skin ? skin.GetBlendShapeWeight(i) : 0,
                        ["gltfNeutralWeight"] = skin ? skin.GetBlendShapeWeight(i) / frames.Last.Value<float>() : 0 });
                }
                var submeshes = new JArray();
                for (int i = 0; i < mesh.subMeshCount; i++)
                {
                    MeshTopology topology = mesh.GetTopology(i);
                    if (topology != MeshTopology.Triangles) Warn("NON_TRIANGLE_TOPOLOGY", RelativePath(original), "Submesh topology is " + topology + "; inspect Assimp support.");
                    submeshes.Add(new JObject { ["index"] = i, ["topology"] = topology.ToString(), ["indices"] = mesh.GetIndexCount(i),
                        ["material"] = i < exportedMaterials.Length ? materialIds[exportedMaterials[i]] : "" });
                }
                if (mesh.subMeshCount != exportedMaterials.Length) Warn("MATERIAL_SLOT_COUNT", RelativePath(original), "Submesh and material-slot counts differ.");
                meshes.Add(new JObject { ["node"] = clones[original].name, ["name"] = mesh.name, ["assetPath"] = AssetDatabase.GetAssetPath(mesh),
                    ["vertices"] = mesh.vertexCount, ["submeshes"] = submeshes, ["skinned"] = skin != null, ["bones"] = skin ? skin.bones.Length : 0,
                    ["bindPoses"] = mesh.bindposes.Length, ["morphs"] = shapes, ["boundsCenter"] = Vec(mesh.bounds.center), ["boundsSize"] = Vec(mesh.bounds.size) });
            }

            private void InventoryComponents()
            {
                foreach (var pair in clones)
                {
                    int missing = GameObjectUtility.GetMonoBehavioursWithMissingScriptCount(pair.Key.gameObject);
                    if (missing > 0) Warn("MISSING_SCRIPT", RelativePath(pair.Key), missing + " missing script component(s); source behavior cannot be recovered from the live type system.");
                    foreach (Component component in pair.Key.GetComponents<Component>())
                    {
                        if (!component || component is Transform || component is Renderer || component is MeshFilter) continue;
                        string type = component.GetType().FullName ?? component.GetType().Name;
                        if (component is Animator) { Warn("ANIMATOR_NOT_CONVERTED", RelativePath(pair.Key), "Animator is inventoried; no state machine or build callbacks are evaluated."); continue; }
                        if (type.StartsWith("VRC.", StringComparison.Ordinal) || type.StartsWith("VRCSDK", StringComparison.Ordinal))
                            Warn("VRCHAT_BEHAVIOR_NOT_CONVERTED", RelativePath(pair.Key), type + " requires a future semantic adapter.");
                        else if (component is MonoBehaviour) Warn("SCRIPT_NOT_EXECUTED", RelativePath(pair.Key), type + " is omitted from the render-only clone.");
                        else Warn("COMPONENT_NOT_CONVERTED", RelativePath(pair.Key), type + " is omitted from the render-only clone.");
                    }
                }
            }

            private void InventoryClips()
            {
                var found = new HashSet<AnimationClip>();
                foreach (var animator in source.GetComponentsInChildren<Animator>(true))
                    if (animator.runtimeAnimatorController) foreach (AnimationClip clip in animator.runtimeAnimatorController.animationClips) if (clip) found.Add(clip);
                foreach (Animation animation in source.GetComponentsInChildren<Animation>(true))
                    foreach (AnimationState state in animation) if (state.clip) found.Add(state.clip);
                foreach (AnimationClip clip in found.OrderBy(c => AssetDatabase.GetAssetPath(c), StringComparer.Ordinal).ThenBy(c => c.name, StringComparer.Ordinal))
                {
                    var properties = AnimationUtility.GetCurveBindings(clip);
                    int unsupported = properties.Count(binding => binding.type != typeof(Transform)
                        && !(binding.type == typeof(SkinnedMeshRenderer) && binding.propertyName.StartsWith("blendShape.", StringComparison.Ordinal)));
                    clips.Add(new JObject { ["name"] = clip.name, ["assetPath"] = AssetDatabase.GetAssetPath(clip), ["lengthSeconds"] = clip.length,
                        ["frameRate"] = clip.frameRate, ["humanoid"] = clip.isHumanMotion, ["looping"] = clip.isLooping,
                        ["floatCurves"] = properties.Length, ["objectCurves"] = AnimationUtility.GetObjectReferenceCurveBindings(clip).Length,
                        ["events"] = AnimationUtility.GetAnimationEvents(clip).Length, ["unsupportedFloatCurves"] = unsupported, ["exported"] = false });
                }
            }

            private void MapHumanoid()
            {
                Animator[] animators = source.GetComponentsInChildren<Animator>(true).Where(a => a.avatar && a.avatar.isValid && a.avatar.isHuman).ToArray();
                if (animators.Length != 1) { Warn("HUMANOID_MAPPING_REQUIRED", "", "Expected exactly one valid Humanoid Animator; found " + animators.Length + ". Generic roles need manual mapping."); return; }
                Animator animator = animators[0];
                humanoid["root"] = new JObject { ["node"] = CloneRoot.name, ["source"] = "selected_root" };
                humanoid["body"] = new JObject { ["node"] = CloneRoot.name, ["source"] = "selected_root" };
                foreach (var role in Roles)
                {
                    Transform bone = animator.GetBoneTransform(role.Value);
                    if (!bone || !clones.ContainsKey(bone)) continue;
                    humanoid[role.Key] = new JObject { ["node"] = clones[bone].name, ["source"] = "Unity_Humanoid_Avatar", ["unityBone"] = role.Value.ToString() };
                }
            }

            public void Normalize(float targetHeight)
            {
                if (nodes.Count >= MaxNodes) throw new InvalidOperationException("Normalization exceeds worker node budget.");
                Vector3 minimum = Vector3.one * float.PositiveInfinity;
                Vector3 maximum = Vector3.one * float.NegativeInfinity;
                var points = new List<Vector3>();
                foreach (Renderer renderer in CloneRoot.GetComponentsInChildren<Renderer>(true))
                {
                    Mesh baked = null;
                    Mesh mesh;
                    try
                    {
                        if (renderer is SkinnedMeshRenderer skin)
                        {
                            baked = new Mesh();
                            skin.BakeMesh(baked);
                            mesh = baked;
                        }
                        else mesh = renderer.GetComponent<MeshFilter>()?.sharedMesh;
                        if (!mesh) continue;
                        points.Clear();
                        mesh.GetVertices(points);
                        Matrix4x4 matrix = renderer.transform.localToWorldMatrix;
                        foreach (Vector3 vertex in points)
                        {
                            Vector3 point = matrix.MultiplyPoint3x4(vertex);
                            Finite(point.x); Finite(point.y); Finite(point.z);
                            minimum = Vector3.Min(minimum, point);
                            maximum = Vector3.Max(maximum, point);
                        }
                    }
                    finally { if (baked) Object.DestroyImmediate(baked); }
                }
                float height = maximum.y - minimum.y;
                Finite(height);
                if (height < 1e-5f) throw new InvalidOperationException("Visible neutral geometry has no usable height.");
                float scale = targetHeight / height;
                Finite(scale);
                var parent = new GameObject("rw_unity_normalization") { hideFlags = HideFlags.HideAndDontSave };
                SceneManager.MoveGameObjectToScene(parent, preview);
                Transform previousRoot = CloneRoot;
                previousRoot.SetParent(parent.transform, false);
                parent.transform.localScale = Vector3.one * scale;
                parent.transform.localPosition = new Vector3(0, -minimum.y * scale, 0);
                CloneRoot = parent.transform;
                var report = new JObject { ["node"] = parent.name, ["sourceName"] = "", ["sourcePath"] = "",
                    ["generated"] = "uniform_height_and_feet", ["activeSelf"] = true };
                nodeReports.Add(CloneRoot, report);
                nodes.Add(report);
                if (humanoid.ContainsKey("root")) humanoid["root"] = new JObject { ["node"] = parent.name, ["source"] = "generated_normalization_root" };
                normalization = new JObject { ["targetHeight"] = targetHeight, ["sourceHeight"] = height,
                    ["uniformScale"] = scale, ["sourceBoundsMin"] = Vec(minimum), ["sourceBoundsMax"] = Vec(maximum),
                    ["feetOffset"] = -minimum.y * scale, ["space"] = "export_copy_before_handedness_conversion" };
            }

            public void ExportedNode(Transform clone, GLTF.Schema.Node node)
            {
                if (!nodeReports.TryGetValue(clone, out JObject report)) return;
                emittedNodes.Add(node, report);
                report["gltfLocalTranslation"] = new JArray(node.Translation.X, node.Translation.Y, node.Translation.Z);
                report["gltfLocalRotation"] = new JArray(node.Rotation.X, node.Rotation.Y, node.Rotation.Z, node.Rotation.W);
                report["gltfLocalScale"] = new JArray(node.Scale.X, node.Scale.Y, node.Scale.Z);
            }

            public void FinishNodes(GLTF.Schema.GLTFRoot gltf)
            {
                for (int index = 0; index < gltf.Nodes.Count; index++)
                    if (emittedNodes.TryGetValue(gltf.Nodes[index], out JObject report)) report["nodeIndex"] = index;
            }

            public void ExportAnimations(GLTFSceneExporter exporter, GLTF.Schema.GLTFRoot gltf, UnityAnimationExportOptions options)
            {
                animationRequested = true;
                clips.Clear();
                exportedClips = UnityAvatarAnimationExporter.Export(source, clones, exporter, gltf, options, clips, Warn);
            }

            public JObject Report()
            {
                foreach (var pair in clones)
                    if (!nodeReports[pair.Value].ContainsKey("nodeIndex")) Warn("NODE_NOT_EXPORTED", RelativePath(pair.Key), "UnityGLTF did not emit this source node.");
                foreach (JProperty role in humanoid.Properties())
                {
                    JObject node = nodes.OfType<JObject>().FirstOrDefault(n => n.Value<string>("node") == role.Value.Value<string>("node"));
                    if (node != null && node.ContainsKey("nodeIndex"))
                    {
                        role.Value["nodeIndex"] = node["nodeIndex"].DeepClone();
                        role.Value["neutralRotation"] = node["gltfLocalRotation"].DeepClone();
                    }
                }
                return new JObject
                {
                    ["format"] = "rigworks.unity-source", ["version"] = 1, ["workerVersion"] = WorkerVersion,
                    ["unityVersion"] = Application.unityVersion, ["exporter"] = new JObject { ["name"] = "UnityGLTF", ["version"] = UnityGltfVersion },
                    ["model"] = "model.glb", ["sourceRootName"] = source.name,
                    ["sourceRootId"] = GlobalObjectId.GetGlobalObjectIdSlow(source).ToString(), ["sourceScene"] = source.scene.path,
                    ["poseKind"] = "current_scene_pose", ["calibrationStatus"] = "uncalibrated", ["neutralRotationSpace"] = "gltf_current_local_xyzw",
                    ["coordinates"] = "gltf_2_right_handed", ["units"] = "source_unity_units", ["rootTranslationRemoved"] = true,
                    ["sourceLocalForward"] = "+Z_before_exporter_conversion", ["targetHeightApplied"] = normalization != null,
                    ["normalization"] = normalization,
                    ["nodes"] = nodes, ["humanoid"] = humanoid, ["meshes"] = meshes, ["materials"] = materials, ["clips"] = clips, ["warnings"] = warnings,
                    ["animationExportRequested"] = animationRequested, ["animationClipsExported"] = exportedClips > 0,
                    ["exportedClipCount"] = exportedClips, ["controllerConversionComplete"] = false, ["physicsConversionComplete"] = false,
                    ["rigWorksAvatarComplete"] = false
                };
            }

            private string RelativePath(Transform transform)
            {
                var names = new Stack<string>();
                while (transform && transform != source.transform) { names.Push(transform.name); transform = transform.parent; }
                return string.Join("/", names);
            }

            private void Warn(string code, string path, string message)
            {
                string identity = code + ":" + path + ":" + message;
                if (warningKeys.Add(identity)) warnings.Add(new JObject { ["code"] = code, ["path"] = path, ["message"] = message });
            }
        }
    }
}
