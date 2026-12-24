package io.panas.drive;

import java.io.IOException;
import java.nio.file.Path;

interface Remote {
    Page changes(String cursor) throws IOException;
    void download(Entry entry, Path target) throws IOException;
    Entry upload(String path, Path source, String revision) throws IOException;
    Entry mkdir(String path) throws IOException;
    void delete(String path, String revision) throws IOException;
}
