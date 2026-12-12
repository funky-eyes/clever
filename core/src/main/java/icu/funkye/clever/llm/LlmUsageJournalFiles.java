package icu.funkye.clever.llm;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

/** One exclusively locked, authenticated journal per database and gateway instance. */
final class LlmUsageJournalFiles implements AutoCloseable {
    private static final Set<Path> OPEN = ConcurrentHashMap.newKeySet();
    private static final Pattern NAME = Pattern.compile("[0-9a-f]{16}\\.usage");
    private static final int MAX_BYTES = 256 * 1024;
    private static final int IV_BYTES = 12;
    private static final String OWNER = ".owner";
    private static final String TEMP = ".tmp";
    private static final String FILE_MODE = "rw-------";
    private final Path directory;
    private final SecretKeySpec key;
    private final byte[] context;
    private final SecureRandom random = new SecureRandom();
    private final FileLock lock;
    private byte[] identity;
    private long last;

    LlmUsageJournalFiles(Path directory, byte[] key, String backend) throws IOException {
        if (!directory.isAbsolute() || !directory.normalize().equals(directory))
            throw new IOException("Usage journal needs an absolute normalized directory");
        if (Files.notExists(directory, NOFOLLOW_LINKS)) {
            if (!directory.getParent().toRealPath().equals(directory.getParent())) throw unsafe();
            Files.createDirectory(
                    directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        }
        this.directory = directory;
        check(directory, true);
        this.key = new SecretKeySpec(key, "AES");
        this.context = ("clever-usage-v1\0" + backend + "\0" + directory).getBytes(StandardCharsets.UTF_8);
        if (!OPEN.add(directory)) throw new IOException("Usage journal already in use");
        var owner = directory.resolve(OWNER);
        FileChannel channel = null;
        try {
            boolean fresh = Files.notExists(owner, NOFOLLOW_LINKS);
            if (fresh) {
                try (var entries = Files.newDirectoryStream(directory)) {
                    if (entries.iterator().hasNext()) throw unsafe();
                }
            } else check(owner, false);
            channel = fresh ? create(owner) : FileChannel.open(owner, READ, WRITE, NOFOLLOW_LINKS);
            lock = channel.tryLock();
            if (lock == null) throw new IOException("Usage journal already in use");
            if (fresh) {
                byte[] id = new byte[32];
                random.nextBytes(id);
                writeFully(channel, seal(OWNER, id));
                syncDirectory();
                identity = id;
            } else {
                identity = unseal(OWNER, readFully(channel));
                if (identity.length != 32) throw unsafe();
            }
        } catch (IOException | RuntimeException e) {
            try {
                if (channel != null) channel.close();
            } finally {
                OPEN.remove(directory);
            }
            throw e;
        }
    }

    private static IOException unsafe() {
        return new IOException("Unsafe or invalid usage journal");
    }

    private static void check(Path path, boolean dir) throws IOException {
        var attributes = Files.readAttributes(path, PosixFileAttributes.class, NOFOLLOW_LINKS);
        if (!path.toRealPath().equals(path)
                || !attributes.owner().getName().equals(System.getProperty("user.name"))
                || !(dir ? attributes.isDirectory() : attributes.isRegularFile())
                || !attributes.permissions().equals(PosixFilePermissions.fromString(dir ? "rwx------" : FILE_MODE))
                || !dir && !Integer.valueOf(1).equals(Files.getAttribute(path, "unix:nlink", NOFOLLOW_LINKS)))
            throw unsafe();
    }

    private static FileChannel create(Path path) throws IOException {
        return FileChannel.open(
                path,
                Set.of(CREATE_NEW, READ, WRITE, NOFOLLOW_LINKS),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(FILE_MODE)));
    }

    List<String> recover(int capacity) throws IOException {
        var names = new ArrayList<String>();
        try (var entries = Files.newDirectoryStream(directory)) {
            for (var file : entries) {
                String name = file.getFileName().toString();
                if (name.equals(OWNER)) continue;
                boolean temporary = name.endsWith(TEMP);
                if (temporary) name = name.substring(0, name.length() - TEMP.length());
                if (!NAME.matcher(name).matches() || names.size() >= capacity) throw unsafe();
                long sequence = Long.parseUnsignedLong(name.substring(0, 16), 16);
                if (sequence <= 0 || sequence >= Long.MAX_VALUE - capacity) throw unsafe();
                last = Math.max(last, sequence);
                read(file, name);
                names.add(name);
            }
        }
        // A crash between force and rename may leave a complete, authenticated temporary file.
        names.sort(String::compareTo);
        String previous = null;
        for (var name : names) {
            if (name.equals(previous)) throw unsafe();
            previous = name;
        }
        for (var name : names) {
            var temp = directory.resolve(name + TEMP);
            if (Files.exists(temp, NOFOLLOW_LINKS)) Files.move(temp, directory.resolve(name), ATOMIC_MOVE);
        }
        syncDirectory();
        return names;
    }

    String next() {
        last = Math.incrementExact(last);
        return "%016x.usage".formatted(last);
    }

    void stage(String name, LlmUsageEvent.AttemptCompleted event) throws IOException {
        check(directory, true);
        var target = directory.resolve(name);
        var temp = directory.resolve(name + TEMP);
        if (Files.exists(target, NOFOLLOW_LINKS)) {
            // Directory fsync may have failed after a successful rename.
            if (!read(name).key().equals(event.key())) throw unsafe();
        } else {
            if (Files.exists(temp, NOFOLLOW_LINKS)) {
                if (!read(temp, name).key().equals(event.key())) throw unsafe();
            } else {
                byte[] envelope = seal(name, LlmUsageEventCodec.encode(event));
                try (var channel = create(temp)) {
                    try {
                        writeFully(channel, envelope);
                    } catch (IOException failure) {
                        Files.deleteIfExists(temp);
                        throw failure;
                    }
                }
            }
            Files.move(temp, target, ATOMIC_MOVE);
        }
    }

    LlmUsageEvent.AttemptCompleted read(String name) throws IOException {
        return read(directory.resolve(name), name);
    }

    private LlmUsageEvent.AttemptCompleted read(Path file, String name) throws IOException {
        check(file, false);
        try (var channel = FileChannel.open(file, READ, NOFOLLOW_LINKS)) {
            return LlmUsageEventCodec.decode(unseal(name, readFully(channel)));
        }
    }

    void acknowledge(String name) throws IOException {
        check(directory, true);
        Files.delete(directory.resolve(name));
    }

    void syncDirectory() throws IOException {
        try (var channel = FileChannel.open(directory, READ, NOFOLLOW_LINKS)) {
            channel.force(true);
        }
    }

    private static void writeFully(FileChannel channel, byte[] bytes) throws IOException {
        if (bytes.length > MAX_BYTES) throw unsafe();
        var buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining()) channel.write(buffer);
        channel.force(true);
    }

    private static byte[] readFully(FileChannel channel) throws IOException {
        long length = channel.size();
        if (length < IV_BYTES + 16 || length > MAX_BYTES) throw unsafe();
        var buffer = ByteBuffer.allocate((int) length);
        while (buffer.hasRemaining()) if (channel.read(buffer) < 0) throw unsafe();
        return buffer.array();
    }

    private byte[] seal(String name, byte[] plaintext) throws IOException {
        var nonce = new byte[IV_BYTES];
        random.nextBytes(nonce);
        byte[] data = crypt(Cipher.ENCRYPT_MODE, name, nonce, plaintext, 0);
        return ByteBuffer.allocate(nonce.length + data.length)
                .put(nonce)
                .put(data)
                .array();
    }

    private byte[] unseal(String name, byte[] bytes) throws IOException {
        return crypt(Cipher.DECRYPT_MODE, name, bytes, bytes, IV_BYTES);
    }

    private byte[] crypt(int mode, String name, byte[] nonce, byte[] input, int start) throws IOException {
        try {
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, key, new GCMParameterSpec(128, nonce, 0, IV_BYTES));
            cipher.updateAAD(context);
            if (identity != null) cipher.updateAAD(identity);
            cipher.updateAAD(name.getBytes(StandardCharsets.US_ASCII));
            return cipher.doFinal(input, start, input.length - start);
        } catch (GeneralSecurityException invalid) {
            throw new IOException("Usage journal authentication failed");
        }
    }

    @Override
    public void close() throws IOException {
        try {
            lock.channel().close();
        } finally {
            OPEN.remove(directory);
        }
    }
}
