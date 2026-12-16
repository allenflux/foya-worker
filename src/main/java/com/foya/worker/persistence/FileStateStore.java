package com.foya.worker.persistence;

import com.foya.worker.FilesSupport;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** Legacy import source and compatibility adapter for file-based tests. */
public record FileStateStore(Path directory) implements StateStore {
    @Override public byte[] read(String name) throws IOException {
        StateStore.checkName(name);
        Path file = directory.resolve(name);
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isRegularFile(file)) throw new IOException("状态文档无法读取：" + name);
        return Files.readAllBytes(file);
    }

    @Override public void write(String name, Object value) throws IOException {
        StateStore.checkName(name);
        FilesSupport.writeJson(directory.resolve(name), value);
    }
}
