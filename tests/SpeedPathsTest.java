import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** The faster read paths must give exactly what the plain ones give. */
public class SpeedPathsTest {
    private static int failures = 0;

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("speed_paths_test_");
        try {
            catalogLines(dir);
            panelChoice(dir);
            rememberedHash(dir);
            splitGwas(dir);
        } finally {
            try (java.util.stream.Stream<Path> w = Files.walk(dir)) {
                w.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
            }
        }
        if (failures > 0) { System.out.println("FAIL: " + failures + " test(s) failed"); System.exit(1); }
        System.out.println("PASS: all SpeedPaths tests passed");
    }

    /** Catalog rows shorter and longer than a read block, CRLF, non-ASCII, and a last row without a newline. */
    static void catalogLines(Path dir) throws Exception {
        StringBuilder tsv = new StringBuilder(catalogRow("H", "H", 0)).append("\r\n");
        int[] widths = {10, 2047, 2048, 2049, 9000};
        for (int i = 0; i < widths.length; i++) tsv.append(catalogRow("trait é" + i, "rs" + i, widths[i])).append("\r\n");
        tsv.append(catalogRow("last", "rs99", 5000));
        Path f = dir.resolve("catalog.tsv");
        Files.write(f, tsv.toString().getBytes(StandardCharsets.UTF_8));
        catalog.GwasCatalogLocalIndex idx = new catalog.GwasCatalogLocalIndex(f.toString(), dir.toString());
        idx.buildIndex();
        idx.loadIndex();
        for (int i = 0; i < widths.length; i++) {
            List<catalog.GwasCatalogLocalIndex.Hit> h = idx.lookup("rs" + i);
            check("catalog row of " + widths[i] + "+ characters read whole",
                h.size() == 1 && h.get(0).trait.equals("trait é" + i) && h.get(0).initialSampleSize.length() == widths[i]
                    && h.get(0).studyAccession.equals("GCST1"));
        }
    }

    private static String catalogRow(String trait, String rsid, int width) {
        String[] c = new String[37];
        Arrays.fill(c, "");
        c[7] = trait; c[8] = String.join("", Collections.nCopies(width, "x"));
        c[11] = "1"; c[12] = "1000"; c[21] = rsid; c[27] = "1e-9"; c[36] = "GCST1";
        return String.join("\t", c);
    }

    static void panelChoice(Path dir) throws Exception {
        String whole = dir.resolve("panel").toString(), own = whole + "_chr7";
        for (String ext : new String[]{".bed", ".bim", ".fam"}) Files.write(Paths.get(whole + ext), new byte[]{1});
        check("no chromosome copy: whole panel", loci.LociIdentifier.panelFor(whole, "7").equals(whole));
        for (String ext : new String[]{".bed", ".bim"}) Files.write(Paths.get(own + ext), new byte[]{1});
        check("incomplete copy: whole panel", loci.LociIdentifier.panelFor(whole, "7").equals(whole));
        Files.write(Paths.get(own + ".fam"), new byte[]{1});
        check("complete copy is used", loci.LociIdentifier.panelFor(whole, "7").equals(own));
        new File(own + ".bed").setLastModified(new File(whole + ".bed").lastModified() - 60_000);
        check("copy older than the panel: whole panel", loci.LociIdentifier.panelFor(whole, "7").equals(whole));
    }

    static void rememberedHash(Path dir) throws Exception {
        File big = dir.resolve("big.bin").toFile();
        byte[] data = new byte[17 << 20];
        Files.write(big.toPath(), data);
        String first = ContentHasher.hashFile(big);
        check("same file, same hash", first.equals(ContentHasher.hashFile(big)));
        data[5] = 1;
        Files.write(big.toPath(), data);
        big.setLastModified(big.lastModified() + 5000);
        check("changed file, new hash", !first.equals(ContentHasher.hashFile(big)));
    }

    /** Rows split in one pass give the same locus files as reading the whole GWAS per locus. */
    static void splitGwas(Path dir) throws Exception {
        for (String sep : new String[]{"\t", " ", ","}) {
            Path gwas = dir.resolve("gwas_" + (int) sep.charAt(0) + ".txt");
            try (PrintWriter pw = new PrintWriter(gwas.toFile(), "UTF-8")) {
                pw.print(String.join(sep, "chr", "pos", "p", "a1", "a2", "or") + "\r\n");
                for (int i = 0; i < 3000; i++)
                    pw.print(String.join(sep, (i % 3 == 0 ? "chr" : "") + (1 + i % 2), i == 77 ? "bad" : String.valueOf(1000 + i * 10), i == 90 ? "0" : "1e-5", "a", "G", "1.2") + "\r\n");
            }
            Config cfg = new Config();
            cfg.gwasFile = gwas.toString();
            cfg.colChr = "chr"; cfg.colPos = "pos"; cfg.colPvalue = "p"; cfg.colEa = "a1"; cfg.colNea = "a2"; cfg.colOr = "or";
            cfg.outputDir = dir.resolve("out_" + (int) sep.charAt(0)).toString();
            List<Locus> loci = Arrays.asList(new Locus("a", 1, "1", 5000, 9000, 500), new Locus("b", 2, "1", 8000, 12000, 500),
                new Locus("c", 3, "2", 1000, 30000, 0), new Locus("d", 4, "9", 1, 2, 0));
            Map<String, File> rows = LocusGwasExtractor.splitByLocus(cfg, loci, dir.resolve("split_" + (int) sep.charAt(0)).toFile());
            boolean same = rows.size() == loci.size();
            int written = 0;
            for (Locus l : loci) {
                File one = dir.resolve("one" + l.id).toFile(), whole = dir.resolve("whole" + l.id).toFile();
                for (File d : new File[]{one, whole}) new File(d, "base.manifest.json").delete();
                LocusGwasExtractor.Result a = LocusGwasExtractor.run(cfg, l, one, rows.get(l.id)), b = LocusGwasExtractor.run(cfg, l, whole);
                same &= a.ok == b.ok && a.gwasSnpCount == b.gwasSnpCount
                    && Arrays.equals(Files.readAllBytes(new File(one, "locus_gwas.tsv").toPath()), Files.readAllBytes(new File(whole, "locus_gwas.tsv").toPath()));
                written += a.gwasSnpCount;
            }
            check("split GWAS equals whole GWAS (separator " + (int) sep.charAt(0) + ", " + written + " rows)", same && written > 1500);
        }
    }

    private static void check(String name, boolean ok) {
        System.out.println((ok ? "PASS: " : "FAIL: ") + name);
        if (!ok) failures++;
    }
}
