
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * SHA-256 content hashing for cache invalidation.
 * Each base-step manifest records the hash of its inputs;
 * the step is skipped when all input hashes match.
 */
public class ContentHasher {

    /** Files from this size on (a GWAS, not a locus's own files) are hashed once until their size or time changes. */
    private static final long REMEMBER_FROM_BYTES = 16L << 20;
    private static final Map<String, FutureTask<String>> REMEMBERED = new ConcurrentHashMap<>();
    private static final int MAX_REMEMBERED = 500;

    public static String hashFile(File file) throws IOException {
        if (!file.exists()) return "MISSING";
        if (file.length() < REMEMBER_FROM_BYTES) return computeHash(file);
        String key = file.getAbsolutePath() + "|" + file.length() + "|" + Files.getLastModifiedTime(file.toPath()).toMillis();
        if (REMEMBERED.size() > MAX_REMEMBERED) REMEMBERED.clear();
        // Loci prepared in parallel ask for the same GWAS: the first reads it, the others wait for that one file only
        FutureTask<String> mine = new FutureTask<>(() -> computeHash(file));
        FutureTask<String> task = REMEMBERED.putIfAbsent(key, mine);
        if (task == null) { task = mine; mine.run(); }
        try { return task.get(); }
        catch (ExecutionException e) {
            REMEMBERED.remove(key, task);
            throw new IOException("Could not hash " + file.getName() + ": " + e.getCause().getMessage(), e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while hashing " + file.getName(), e);
        }
    }

    private static String computeHash(File file) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[1 << 16];
            try (InputStream is = new FileInputStream(file)) {
                int n;
                while ((n = is.read(buf)) > 0) md.update(buf, 0, n);
            }
            return hexString(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }

    public static String hashString(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(value.getBytes("UTF-8"));
            return hexString(md.digest());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static String combineHashes(String... hashes) {
        return hashString(String.join("|", hashes));
    }

    public static String combineHashes(List<String> hashes) {
        return hashString(String.join("|", hashes));
    }

    private static String hexString(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }
}
