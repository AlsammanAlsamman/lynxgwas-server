import java.io.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * Phase 2: sequentially extract one PLINK bfile subset per locus.
 * Builds a chr:pos → bimId map from each .bim file so LdCalculator
 * can match GWAS SNPs to reference-panel variants without relying on rsid.
 */
public class PlinkSubsetter {

    private static final int MAX_PARALLEL = 3;

    public static class SubsetResult {
        /** "chr:pos" → BIM variant ID (column 2 of .bim). */
        public final Map<String, String> chrPosToVarid = new LinkedHashMap<>();
        /** BIM ID of the top SNP; null if top SNP not found in reference panel. */
        public String topSnpBimId = null;
        /** True if PLINK extraction succeeded and .bim exists. */
        public boolean ok = false;
    }

    public static Map<Integer, SubsetResult> subsetAll(
            List<Locus>         loci,
            Map<Integer, Snp>   topSnps,
            String              plinkBin,
            Config              config,
            ProgressTracker     progress) throws Exception {

        Map<Integer, SubsetResult> results = new LinkedHashMap<>();
        new File(config.plinkSubsetsDir()).mkdirs();

        Map<Integer, SubsetResult> extracted = extractAll(loci, plinkBin, config, progress);
        for (Locus locus : loci) {
            SubsetResult result = extracted.get(locus.index);

            // Identify top SNP BIM ID
            Snp topSnp = topSnps.get(locus.index);
            if (topSnp != null && result.ok) {
                String key = topSnp.chr + ":" + topSnp.pos;
                result.topSnpBimId = result.chrPosToVarid.get(key);
                if (result.topSnpBimId != null) {
                    topSnp.bimId = result.topSnpBimId;
                } else {
                    // Top SNP absent from ref panel — fall back to the most
                    // significant GWAS SNP that IS in the panel.
                    Snp fallback = null;
                    for (Snp s : locus.snps) {
                        String sk = s.chr + ":" + s.pos;
                        if (result.chrPosToVarid.containsKey(sk)) {
                            if (fallback == null || s.pvalue < fallback.pvalue) {
                                fallback = s;
                            }
                        }
                    }
                    if (fallback != null) {
                        String fbKey = fallback.chr + ":" + fallback.pos;
                        result.topSnpBimId = result.chrPosToVarid.get(fbKey);
                        fallback.bimId = result.topSnpBimId;
                        topSnps.put(locus.index, fallback);
                        System.out.printf("[Subset] Locus %d: top SNP %s (%s) absent from ref panel, " +
                            "using fallback %s (%s, p=%.2e)%n",
                            locus.index, topSnp.id, key,
                            fallback.id, fbKey, fallback.pvalue);
                    } else {
                        System.err.printf("[WARN] Locus %d: top SNP %s (%s) absent from ref panel " +
                            "and no GWAS SNPs found in panel%n",
                            locus.index, topSnp.id, key);
                    }
                }
            }

            results.put(locus.index, result);
            if (result.ok)
                System.out.printf("[Subset] Locus %d: %d variants extracted%n",
                    locus.index, result.chrPosToVarid.size());
        }
        return results;
    }

    /** Extracts every locus, a few at a time (PlinkRunner keeps their memory within the machine's budget). */
    private static Map<Integer, SubsetResult> extractAll(List<Locus> loci, String plinkBin, Config config,
                                                         ProgressTracker progress) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, Math.min(MAX_PARALLEL, loci.size())));
        try {
            Map<Integer, Future<SubsetResult>> running = new LinkedHashMap<>();
            for (Locus locus : loci) running.put(locus.index, pool.submit(() -> subsetLocus(locus, plinkBin, config)));
            Map<Integer, SubsetResult> done = new HashMap<>();
            for (Map.Entry<Integer, Future<SubsetResult>> e : running.entrySet()) {
                try { done.put(e.getKey(), e.getValue().get()); }
                catch (ExecutionException x) {
                    if (x.getCause() instanceof Exception) throw (Exception) x.getCause();
                    throw x;
                }
                if (progress != null) progress.update("Extracting PLINK subsets", done.size(), loci.size());
            }
            return done;
        } finally {
            pool.shutdownNow();
        }
    }

    private static SubsetResult subsetLocus(Locus locus, String plinkBin, Config config)
            throws IOException {

        SubsetResult result = new SubsetResult();
        String prefix = config.plinkSubsetsDir() + "/locus_" + locus.index;

        String panel = loci.LociIdentifier.panelFor(config.refPanelPath, locus.chr);
        List<String> args = Arrays.asList(
            "--bfile",   panel,
            "--chr",     locus.chr,
            "--from-bp", String.valueOf(locus.paddedStart),
            "--to-bp",   String.valueOf(locus.paddedEnd),
            "--make-bed",
            "--allow-extra-chr",
            "--out",     prefix,
            "--silent"
        );

        int exit = PlinkRunner.run(plinkBin, args, PlinkRunner.fullPanelMb(panel)).exitCode;

        File bimFile = new File(prefix + ".bim");
        if (exit != 0 || !bimFile.exists()) {
            System.err.printf("[WARN] Locus %d: PLINK subset failed (exit=%d)%n", locus.index, exit);
            return result;
        }

        // Parse .bim: chr  snpId  morgans  pos  a1  a2  (tab-delimited)
        try (BufferedReader br = new BufferedReader(new FileReader(bimFile))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty()) continue;
                String[] f = line.split("\t", -1);
                if (f.length < 4) continue;
                String chr   = f[0].replaceFirst("^chr", "");
                String bimId = f[1];
                String pos   = f[3].trim();
                if (!pos.isEmpty() && !pos.equals("0"))
                    result.chrPosToVarid.put(chr + ":" + pos, bimId);
            }
        }

        // Delete .log and .nosex to save space; keep .bed/.bim/.fam for LD
        new File(prefix + ".log").delete();
        new File(prefix + ".nosex").delete();
        result.ok = true;
        return result;
    }

    /** Find PLINK 1.9 executable. */
    public static String findPlink(Config config) {
        String[] candidates = {"bin/plink.exe", "bin/plink", "plink.exe", "plink"};
        for (String c : candidates) {
            if (new File(c).exists()) return new File(c).getAbsolutePath();
        }
        return loci.LociIdentifier.plinkPath();   // the app's own bin/ or PATH, whatever the working folder
    }
}
