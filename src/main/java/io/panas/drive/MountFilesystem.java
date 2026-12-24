package io.panas.drive;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import jnr.constants.platform.OpenFlags;
import jnr.ffi.Pointer;
import ru.serce.jnrfuse.ErrorCodes;
import ru.serce.jnrfuse.FuseFillDir;
import ru.serce.jnrfuse.FuseStubFS;
import ru.serce.jnrfuse.struct.FileStat;
import ru.serce.jnrfuse.struct.FuseFileInfo;
import ru.serce.jnrfuse.struct.Statvfs;

final class MountFilesystem extends FuseStubFS {
    private static final int BUFFER_SIZE = 128 * 1024;
    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    private final VirtualDrive drive;
    private final CompletableFuture<Void> ready = new CompletableFuture<>();
    private final ConcurrentHashMap<Long, Handle> handles = new ConcurrentHashMap<>();
    private final AtomicLong handleIds = new AtomicLong();
    private Thread worker;

    MountFilesystem(VirtualDrive drive) {
        this.drive = drive;
    }

    void start() throws IOException {
        jnr.ffi.Platform.OS platform = jnr.ffi.Platform.getNativePlatform().getOS();
        if (platform == jnr.ffi.Platform.OS.WINDOWS) {
            if (!drive.mount.toString().matches("[A-Za-z]:\\\\") || Files.exists(drive.mount)) {
                throw new IOException("An unused drive letter is required: " + drive.mount);
            }
        } else {
            Files.createDirectories(drive.mount);
            try (var files = Files.list(drive.mount)) {
                if (files.findAny().isPresent()) {
                    throw new IOException("Mount directory is not empty: " + drive.mount);
                }
            }
        }
        List<String> options = new ArrayList<>();
        if (platform == jnr.ffi.Platform.OS.WINDOWS) {
            options.addAll(List.of("-o", "FileInfoTimeout=0,DirInfoTimeout=0,volname=PaNas Drive"));
        } else {
            options.addAll(List.of("-o", "attr_timeout=0,entry_timeout=0,negative_timeout=0"));
            if (platform == jnr.ffi.Platform.OS.DARWIN) {
                options.addAll(List.of("-o", "volname=PaNas Drive"));
            }
        }
        if (drive.readOnly) {
            options.addAll(List.of("-o", "ro"));
        }
        worker = Thread.ofPlatform().daemon().name("panas-drive-fuse").start(() -> {
            try {
                mount(drive.mount, true, false, options.toArray(String[]::new));
                ready.completeExceptionally(new IOException("FUSE exited before mounting"));
            } catch (RuntimeException | LinkageError failure) {
                ready.completeExceptionally(failure);
            }
        });
        try {
            ready.get(15, TimeUnit.SECONDS);
            if (platform == jnr.ffi.Platform.OS.WINDOWS) {
                for (int attempt = 0; !Files.isDirectory(drive.mount); attempt++) {
                    if (attempt == 100 || !worker.isAlive()) {
                        throw new IOException("WinFsp did not publish the drive");
                    }
                    Thread.sleep(50);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while mounting " + drive.mount, interrupted);
        } catch (ExecutionException | TimeoutException failure) {
            throw new IOException("Failed to mount " + drive.mount, failure);
        }
    }

    void stop() throws IOException {
        if (worker == null || !worker.isAlive()) {
            closeHandles();
            return;
        }
        try {
            umount();
            worker.join(5000);
            if (worker.isAlive()) {
                throw new IOException("FUSE did not unmount " + drive.mount);
            }
            closeHandles();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while unmounting " + drive.mount, interrupted);
        } catch (RuntimeException failure) {
            throw new IOException("Failed to unmount " + drive.mount, failure);
        }
    }

    private void closeHandles() throws IOException {
        IOException failure = null;
        for (Handle handle : handles.values()) {
            try {
                handle.close();
            } catch (IOException closeFailure) {
                if (failure == null) {
                    failure = closeFailure;
                } else {
                    failure.addSuppressed(closeFailure);
                }
            }
        }
        handles.clear();
        if (failure != null) {
            throw failure;
        }
    }

    @Override
    public Pointer init(Pointer connection) {
        ready.complete(null);
        return null;
    }

    @Override
    protected String getFSName() {
        return "PaNas Drive";
    }

    boolean busy(String path) {
        return handles.values().stream().anyMatch(handle ->
                path.isEmpty() || handle.path.equals(path) || handle.path.startsWith(path + "/"));
    }

    @Override
    public int getattr(String path, FileStat stat) {
        return access(path, relative -> {
            Path local = drive.local(relative);
            Entry entry = drive.remote(relative);
            boolean directory;
            long size;
            long modified;
            if (Files.exists(local, LinkOption.NOFOLLOW_LINKS)) {
                BasicFileAttributes attributes = Files.readAttributes(local, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                if (!attributes.isDirectory() && !attributes.isRegularFile()) {
                    return -ErrorCodes.ENOENT();
                }
                directory = attributes.isDirectory();
                size = attributes.size();
                modified = attributes.lastModifiedTime().to(TimeUnit.NANOSECONDS);
            } else if (entry != null) {
                directory = entry.directory();
                size = entry.size();
                modified = entry.modifiedNs();
            } else {
                return -ErrorCodes.ENOENT();
            }
            stat.st_mode.set((directory ? FileStat.S_IFDIR : FileStat.S_IFREG)
                    | FileStat.ALL_READ | (directory ? FileStat.S_IXUGO : 0)
                    | (drive.readOnly ? 0 : FileStat.S_IWUSR));
            stat.st_nlink.set(directory ? 2 : 1);
            stat.st_size.set(directory ? 0 : size);
            stat.st_mtim.tv_sec.set(Math.floorDiv(modified, NANOS_PER_SECOND));
            stat.st_mtim.tv_nsec.set(Math.floorMod(modified, NANOS_PER_SECOND));
            stat.st_atim.tv_sec.set(stat.st_mtim.tv_sec.longValue());
            stat.st_atim.tv_nsec.set(stat.st_mtim.tv_nsec.longValue());
            stat.st_ctim.tv_sec.set(stat.st_mtim.tv_sec.longValue());
            stat.st_ctim.tv_nsec.set(stat.st_mtim.tv_nsec.longValue());
            var context = getContext();
            stat.st_uid.set(context.uid.longValue());
            stat.st_gid.set(context.gid.longValue());
            return 0;
        });
    }

    @Override
    public int readdir(String path, Pointer buffer, FuseFillDir fill, long offset, FuseFileInfo info) {
        return access(path, relative -> {
            if (!directory(relative)) {
                return -ErrorCodes.ENOTDIR();
            }
            List<String> names = new ArrayList<>(List.of(".", ".."));
            names.addAll(drive.children(relative).stream().sorted().toList());
            for (int index = Math.toIntExact(offset); index < names.size(); index++) {
                if (fill.apply(buffer, names.get(index), null, index + 1L) != 0) {
                    break;
                }
            }
            return 0;
        });
    }

    @Override
    public int open(String path, FuseFileInfo info) {
        return access(path, relative -> {
            boolean writable = (info.flags.intValue() & 3) != OpenFlags.O_RDONLY.intValue();
            if (drive.readOnly && writable) {
                return -ErrorCodes.EROFS();
            }
            if (directory(relative)) {
                return -ErrorCodes.EISDIR();
            }
            if (!exists(relative)) {
                return -ErrorCodes.ENOENT();
            }
            // WinFsp also opens a handle to query attributes. Only content I/O should fetch bytes.
            register(relative, info, null, writable);
            return 0;
        });
    }

    @Override
    public int create(String path, long mode, FuseFileInfo info) {
        return writeAccess(path, relative -> {
            Path local = drive.local(relative);
            if (exists(relative)) {
                return -ErrorCodes.EEXIST();
            }
            FileChannel channel = FileChannel.open(local, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.READ, StandardOpenOption.WRITE);
            register(relative, info, channel, true);
            return 0;
        });
    }

    private void register(String path, FuseFileInfo info, FileChannel channel, boolean writable) {
        long id = handleIds.incrementAndGet();
        handles.put(id, new Handle(path, channel, writable,
                (info.flags.intValue() & OpenFlags.O_APPEND.intValue()) != 0));
        info.fh.set(id);
    }

    @Override
    public int read(String path, Pointer buffer, long size, long offset, FuseFileInfo info) {
        return withHandle(info, handle -> {
            byte[] data = new byte[(int) Math.min(size, BUFFER_SIZE)];
            int transferred = 0;
            while (transferred < size) {
                int limit = (int) Math.min(data.length, size - transferred);
                int count = handle.channel().read(ByteBuffer.wrap(data, 0, limit), offset + transferred);
                if (count <= 0) {
                    break;
                }
                buffer.put(transferred, data, 0, count);
                transferred += count;
            }
            return transferred;
        });
    }

    @Override
    public int write(String path, Pointer buffer, long size, long offset, FuseFileInfo info) {
        if (drive.readOnly) {
            return -ErrorCodes.EROFS();
        }
        return withHandle(info, handle -> {
            if (!handle.writable) {
                return -ErrorCodes.EBADF();
            }
            synchronized (drive) {
                long position = handle.append ? handle.channel().size() : offset;
                byte[] data = new byte[(int) Math.min(size, BUFFER_SIZE)];
                int transferred = 0;
                while (transferred < size) {
                    int limit = (int) Math.min(data.length, size - transferred);
                    buffer.get(transferred, data, 0, limit);
                    int count = handle.channel().write(ByteBuffer.wrap(data, 0, limit), position + transferred);
                    if (count <= 0) {
                        break;
                    }
                    transferred += count;
                }
                return transferred;
            }
        });
    }

    @Override
    public int release(String path, FuseFileInfo info) {
        return translate(() -> {
            long id = info.fh.longValue();
            Handle handle = handles.get(id);
            if (handle != null) {
                try {
                    handle.close();
                } finally {
                    handles.remove(id);
                }
            }
            return 0;
        });
    }

    @Override
    public int fsync(String path, int dataOnly, FuseFileInfo info) {
        return withHandle(info, handle -> {
            if (handle.file != null) {
                handle.file.force(dataOnly == 0);
            }
            return 0;
        });
    }

    @Override
    public int truncate(String path, long length) {
        return writeAccess(path, relative -> {
            if (directory(relative)) {
                return -ErrorCodes.EISDIR();
            }
            try (FileChannel channel = FileChannel.open(drive.hydrate(relative), StandardOpenOption.WRITE)) {
                resize(channel, length);
            }
            return 0;
        });
    }

    @Override
    public int ftruncate(String path, long length, FuseFileInfo info) {
        if (drive.readOnly) {
            return -ErrorCodes.EROFS();
        }
        return withHandle(info, handle -> {
            if (!handle.writable) {
                return -ErrorCodes.EBADF();
            }
            synchronized (drive) {
                resize(handle.channel(), length);
            }
            return 0;
        });
    }

    private static void resize(FileChannel channel, long length) throws IOException {
        if (length > channel.size()) {
            channel.write(ByteBuffer.wrap(new byte[1]), length - 1);
        } else {
            channel.truncate(length);
        }
    }

    @Override
    public int mkdir(String path, long mode) {
        return writeAccess(path, relative -> {
            if (exists(relative)) {
                return -ErrorCodes.EEXIST();
            }
            Files.createDirectory(drive.local(relative));
            return 0;
        });
    }

    @Override
    public int unlink(String path) {
        return remove(path, false);
    }

    @Override
    public int rmdir(String path) {
        return remove(path, true);
    }

    private int remove(String path, boolean directory) {
        return writeAccess(path, relative -> {
            if (relative.isEmpty() || busy(relative)) {
                return -ErrorCodes.EBUSY();
            }
            if (!exists(relative)) {
                return -ErrorCodes.ENOENT();
            }
            if (directory != directory(relative)) {
                return directory ? -ErrorCodes.ENOTDIR() : -ErrorCodes.EISDIR();
            }
            if (directory && !drive.children(relative).isEmpty()) {
                return -ErrorCodes.ENOTEMPTY();
            }
            Path local = drive.local(relative);
            drive.mutate(relative, false, () -> Files.deleteIfExists(local));
            return 0;
        });
    }

    @Override
    public int rename(String oldPath, String newPath) {
        return writeAccess(oldPath, source -> {
            String destination = relative(newPath);
            if (source.isEmpty() || destination.isEmpty() || busy(source) || busy(destination)) {
                return -ErrorCodes.EBUSY();
            }
            if (!exists(source)) {
                return -ErrorCodes.ENOENT();
            }
            if (source.equals(destination)) {
                return 0;
            }
            if (destination.startsWith(source + "/")) {
                return -ErrorCodes.EINVAL();
            }
            boolean directory = directory(source);
            if (exists(destination)) {
                if (directory != directory(destination)) {
                    return directory ? -ErrorCodes.ENOTDIR() : -ErrorCodes.EISDIR();
                }
                if (directory && !drive.children(destination).isEmpty()) {
                    return -ErrorCodes.ENOTEMPTY();
                }
            }
            drive.hydrateTree(source);
            Path from = drive.local(source);
            Path to = drive.local(destination);
            drive.mutate(source, true, () -> Files.move(from, to, StandardCopyOption.REPLACE_EXISTING));
            return 0;
        });
    }

    @Override
    public int statfs(String path, Statvfs stat) {
        return translate(() -> {
            var store = Files.getFileStore(drive.cache);
            long block = store.getBlockSize();
            stat.f_bsize.set(block);
            stat.f_frsize.set(block);
            stat.f_blocks.set(store.getTotalSpace() / block);
            stat.f_bfree.set(store.getUnallocatedSpace() / block);
            stat.f_bavail.set(store.getUsableSpace() / block);
            stat.f_namemax.set(255);
            return 0;
        });
    }

    private boolean directory(String path) throws IOException {
        Path local = drive.local(path);
        if (Files.exists(local, LinkOption.NOFOLLOW_LINKS)) {
            return Files.isDirectory(local, LinkOption.NOFOLLOW_LINKS);
        }
        Entry entry = drive.remote(path);
        return entry != null && entry.directory();
    }

    private boolean exists(String path) throws IOException {
        return drive.remote(path) != null || Files.exists(drive.local(path), LinkOption.NOFOLLOW_LINKS);
    }

    private int access(String path, PathOperation operation) {
        return translate(() -> {
            synchronized (drive) {
                String relative = relative(path);
                drive.local(relative);
                return operation.apply(relative);
            }
        });
    }

    private int writeAccess(String path, PathOperation operation) {
        return drive.readOnly ? -ErrorCodes.EROFS() : access(path, operation);
    }

    private static String relative(String path) {
        if (!path.startsWith("/")) {
            throw new IllegalArgumentException("Invalid FUSE path");
        }
        return path.substring(1);
    }

    private int withHandle(FuseFileInfo info, HandleOperation operation) {
        return translate(() -> {
            Handle handle = handles.get(info.fh.longValue());
            return handle == null ? -ErrorCodes.EBADF() : operation.apply(handle);
        });
    }

    private static int translate(Operation operation) {
        try {
            return operation.apply();
        } catch (NoSuchFileException missing) {
            return -ErrorCodes.ENOENT();
        } catch (FileAlreadyExistsException collision) {
            return -ErrorCodes.EEXIST();
        } catch (DirectoryNotEmptyException nonempty) {
            return -ErrorCodes.ENOTEMPTY();
        } catch (AccessDeniedException denied) {
            return -ErrorCodes.EACCES();
        } catch (IllegalArgumentException invalid) {
            return -ErrorCodes.EINVAL();
        } catch (IOException | RuntimeException failure) {
            return -ErrorCodes.EIO();
        }
    }

    private final class Handle implements AutoCloseable {
        private final String path;
        private final boolean writable;
        private final boolean append;
        private volatile FileChannel file;

        Handle(String path, FileChannel file, boolean writable, boolean append) {
            this.path = path;
            this.file = file;
            this.writable = writable;
            this.append = append;
        }

        FileChannel channel() throws IOException {
            if (file == null) {
                synchronized (drive) {
                    if (file == null) {
                        Path local = drive.hydrate(path);
                        file = writable
                                ? FileChannel.open(local, StandardOpenOption.READ, StandardOpenOption.WRITE,
                                        LinkOption.NOFOLLOW_LINKS)
                                : FileChannel.open(local, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
                    }
                }
            }
            return file;
        }

        @Override
        public void close() throws IOException {
            if (file != null) {
                file.close();
            }
        }
    }

    @FunctionalInterface
    private interface Operation {
        int apply() throws IOException;
    }

    @FunctionalInterface
    private interface PathOperation {
        int apply(String relative) throws IOException;
    }

    @FunctionalInterface
    private interface HandleOperation {
        int apply(Handle handle) throws IOException;
    }
}
