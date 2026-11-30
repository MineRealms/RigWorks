package cn.minerealms.rigworks.character.importing;

import cn.minerealms.assimploader.model.AssimpScene;

import java.io.IOException;

/** One prepared import owns its staged resources until publication or cancellation has finished. */
public interface PreparedAvatarImport extends AutoCloseable {
    AssimpScene scene();
    void apply() throws IOException;
    @Override default void close() throws IOException {}
}
