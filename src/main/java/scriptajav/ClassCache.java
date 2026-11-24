package scriptajav;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.*;
import java.util.*;
import java.util.function.Supplier;

/**
 * File-run cache of generated classes. Only use a private, trusted code directory. The digest
 * detects stale entries and accidental corruption, not malicious writers.
 */
final class ClassCache {
  static final ScopedValue<ClassCache> ACTIVE = ScopedValue.newInstance();
  private static final int LIMIT = 65536;
  private static final Set<PosixFilePermission> PRIVATE =
      PosixFilePermissions.fromString("rwx------");
  private final Path dir;
  int hits, misses;

  private ClassCache(Path dir) {
    this.dir = dir;
  }

  static ClassCache open() {
    String location =
        System.getProperty(
            "scriptajav.cacheDir", System.getProperty("user.home") + "/.scriptajav-cache");
    if (!location.isBlank()) {
      try {
        Path dir = Path.of(location).toAbsolutePath();
        Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(PRIVATE));
        var attr = Files.readAttributes(dir, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attr.isDirectory()
            && attr.permissions().equals(PRIVATE)
            && attr.owner().getName().equals(System.getProperty("user.name")))
          return new ClassCache(dir);
      } catch (IOException | UnsupportedOperationException | InvalidPathException ignored) {
      }
    }
    return new ClassCache(null);
  }

  static byte[] load(Supplier<String> key, Supplier<byte[]> generate) {
    var cache = ACTIVE.isBound() ? ACTIVE.get() : null;
    if (cache == null || cache.dir == null) return generate.get();
    return cache.read(key.get(), generate);
  }

  private byte[] read(String key, Supplier<byte[]> generate) {
    MessageDigest hash;
    try {
      hash = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
    // Bump the ABI whenever code generation or the generated runtime contract changes.
    byte[] id =
        hash.digest(
            ("sj1/" + Runtime.version().feature() + "/" + key).getBytes(StandardCharsets.UTF_8));
    // Direct mapped, bounded to 1024 slots. Validate the full key on every hit.
    int index = (((id[0] & 255) << 8) | (id[1] & 255)) & 1023;
    Path file = dir.resolve(index + ".bin");
    try {
      if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) <= LIMIT + 32) {
        byte[] record = Files.readAllBytes(file);
        if (record.length > 32) {
          hash.update(id);
          hash.update(record, 32, record.length - 32);
          if (Arrays.equals(hash.digest(), 0, 32, record, 0, 32)) {
            hits++;
            return Arrays.copyOfRange(record, 32, record.length);
          }
        }
      }
    } catch (IOException ignored) {
    }
    misses++;
    byte[] bytes = generate.get();
    if (bytes.length > LIMIT) return bytes;
    try {
      Path tmp = Files.createTempFile(dir, "write-", ".tmp");
      try {
        hash.update(id);
        try (var out = Files.newOutputStream(tmp)) {
          out.write(hash.digest(bytes));
          out.write(bytes);
        }
        Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } finally {
        Files.deleteIfExists(tmp);
      }
    } catch (IOException ignored) {
    }
    return bytes;
  }
}
