package cn.minerealms.rigworks.character.importing;

import cn.minerealms.assimploader.model.AssimpScene;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * Format-agnostic avatar import contract. RigWorks owns the UI, configuration and application;
 * an implementation only knows how to turn bytes of its formats into an {@link AssimpScene}
 * ({@link #load}) and how to install that scene as a character ({@link #apply}).
 */
public interface AvatarImportHandler {
    /** Stable identifier used for handler-scoped picking and dispatch. */
    String id();

    /** Lower-case file extensions this handler accepts, without the leading dot. */
    List<String> extensions();

    /** Decode on the import worker, without touching client state; return {@code null} on failure. */
    AssimpScene load(String name, byte[] bytes) throws IOException;

    default AssimpScene load(AvatarImportContext source) throws IOException {
        return load(source.name(), source.bytes());
    }

    /** Apply the prepared scene to the current character on the client thread. */
    void apply(String name, byte[] bytes, AssimpScene scene) throws IOException;

    default void apply(AvatarImportContext source, AssimpScene scene) throws IOException {
        apply(source.name(), source.bytes(), scene);
    }

    /** Archive handlers override this to stream directly from disk instead of allocating source bytes. */
    default PreparedAvatarImport prepare(Path file, AvatarImportControl control) throws IOException {
        control.checkCancelled();
        AvatarImportContext source = AvatarImportContext.from(file, AvatarImportRegistry.readSource(file, control));
        control.update(AvatarImportControl.Stage.PREPARING, 0, 0, "Preparing " + source.name());
        AssimpScene scene = load(source);
        if (scene == null) throw new IOException("Import produced no scene: " + source.name());
        return new PreparedAvatarImport() {
            @Override public AssimpScene scene() { return scene; }
            @Override public void apply() throws IOException { AvatarImportHandler.this.apply(source, scene); }
        };
    }
}
