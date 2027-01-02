package ie.gaus.rocksteady.internal.bytecode;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.*;
import java.util.function.Supplier;
import java.util.zip.CRC32C;

/**
 * File-run cache of generated classes. Only use a private, trusted code directory. The checksum
 * detects stale entries and accidental corruption, not malicious writers.
 */
public final class DiskCodeCache {
  public static final ScopedValue<DiskCodeCache> ACTIVE = ScopedValue.newInstance();
  private static final Set<PosixFilePermission> PRIVATE =
      PosixFilePermissions.fromString("rwx------");
  private static final Set<OpenOption> WRITE_OPTIONS =
      Set.of(
          StandardOpenOption.CREATE,
          StandardOpenOption.WRITE,
          StandardOpenOption.TRUNCATE_EXISTING,
          LinkOption.NOFOLLOW_LINKS);
  private static final FileAttribute<?> FILE_PERMISSIONS =
      PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
  private final Path dir;
  private int hits, misses;

  public int hits() {
    return hits;
  }

  public int misses() {
    return misses;
  }

  private DiskCodeCache(Path dir) {
    this.dir = dir;
  }

  public static DiskCodeCache open() {
    String location =
        System.getProperty(
            "rocksteady.cacheDir", System.getProperty("user.home") + "/.rocksteady-cache");
    if (!location.isBlank()) {
      try {
        Path dir = Path.of(location).toAbsolutePath();
        if (!Files.exists(dir))
          Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(PRIVATE));
        var attr = Files.readAttributes(dir, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attr.isDirectory()
            && attr.permissions().equals(PRIVATE)
            && attr.owner().getName().equals(System.getProperty("user.name")))
          return new DiskCodeCache(dir);
      } catch (IOException | UnsupportedOperationException | InvalidPathException ignored) {
      }
    }
    return new DiskCodeCache(null);
  }

  public static byte[] load(Supplier<String> key, Supplier<byte[]> generate) {
    var cache = ACTIVE.isBound() ? ACTIVE.get() : null;
    if (cache == null || cache.dir == null) return generate.get();
    return cache.read(key.get(), generate);
  }

  private byte[] read(String key, Supplier<byte[]> generate) {
    // Compare the entire compilation key, even when two keys map to the
    // same slot. Bump the ABI whenever generated runtime contracts change.
    // Generated classes link to this package, even if a host reuses its cache directory.
    byte[] id =
        ("rocksteady/200/" + Runtime.version().feature() + "/" + key)
            .getBytes(StandardCharsets.UTF_8);
    if (id.length > TierPolicy.DISK_ENTRY_BYTES) return generate.get();
    CRC32C crc = new CRC32C();
    crc.update(id);
    Path file = dir.resolve((crc.getValue() & (TierPolicy.DISK_SLOTS - 1)) + ".bin");
    int header = 8 + id.length;
    try {
      if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
          && Files.size(file) <= TierPolicy.DISK_ENTRY_BYTES + header) {
        byte[] data = Files.readAllBytes(file);
        if (data.length > header
            && ByteBuffer.wrap(data).getInt() == id.length
            && Arrays.equals(data, 8, header, id, 0, id.length)) {
          crc.reset();
          crc.update(data, header, data.length - header);
          if ((int) crc.getValue() == ByteBuffer.wrap(data).getInt(4)) {
            hits++;
            return Arrays.copyOfRange(data, header, data.length);
          }
        }
      }
    } catch (IOException ignored) {
    }
    misses++;
    byte[] bytes = generate.get();
    if (bytes.length > TierPolicy.DISK_ENTRY_BYTES) return bytes;
    // Written in place: a reader that sees a torn or interleaved entry fails the key or checksum
    // comparison and treats it as a miss, so a rename buys nothing but start-up time.
    crc.reset();
    crc.update(bytes);
    var entry =
        ByteBuffer.allocate(header + bytes.length)
            .putInt(id.length)
            .putInt((int) crc.getValue())
            .put(id)
            .put(bytes)
            .flip();
    try (var out = Files.newByteChannel(file, WRITE_OPTIONS, FILE_PERMISSIONS)) {
      while (entry.hasRemaining()) out.write(entry);
    } catch (IOException | UnsupportedOperationException ignored) {
    }
    return bytes;
  }
}
