import com.sun.net.httpserver.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPInputStream;

/**
 * Endpoints that exist only on the server: anonymous workspaces, the caller's own projects,
 * uploads and downloads. The ported desktop endpoints stay in LocalServer. No email, password or
 * other identifying data is collected (see WorkspaceService).
 *
 *   GET  /api/auth/me                                 workspace state + CSRF token
 *   POST /api/auth/start                              create a workspace for this browser (if none)
 *   POST /api/auth/open      {link}                   open a workspace from its link in this browser
 *   POST /api/my/link                                 make a new workspace link (voids the old one)
 *   POST /api/my/forget-browser                       this browser stops opening the workspace
 *   POST /api/my/delete-workspace                     delete the workspace and all its projects
 *   POST /api/my/projects    {name,description}      create an empty project
 *   GET  /api/my/usage
 *   POST /api/upload/{projectId}/gwas                raw body = the GWAS file (.tsv/.csv/.txt, optionally .gz)
 *   GET  /api/project/{id}/gwas-header               (via LocalServer's router)
 *   GET  /api/project/{id}/download?file=exports/... (via LocalServer's router)
 */
public class ServerApi {

    private final ServerContext ctx;

    /** Bytes promised to uploads still streaming, so parallel uploads can't overshoot the quotas. */
    private final Object quotaLock = new Object();
    private long reservedTotal;
    private final Map<String, Long> reservedByOwner = new HashMap<>();

    private final WorkspacePacks packs;

    public ServerApi(ServerContext ctx) { this.ctx = ctx; this.packs = new WorkspacePacks(ctx); }

    /** Project-pack export and import for workspaces. */
    public WorkspacePacks packs() { return packs; }

    public void register(HttpServer http) {
        SecurityGate g = ctx.gate;
        g.allowPrefix("/api/auth/", SecurityGate.Policy.PUBLIC);
        g.allowPrefix("/api/my/", SecurityGate.Policy.WORKSPACE);
        g.allowPrefix("/api/upload/", SecurityGate.Policy.WORKSPACE);
        g.uploadPrefix("/api/upload/");
        http.createContext("/api/auth/", this::auth).getFilters().add(g);
        http.createContext("/api/my/", this::my).getFilters().add(g);
        http.createContext("/api/upload/", this::upload).getFilters().add(g);
    }

    // ── /api/auth/* ─────────────────────────────────────────────────────

    private void auth(HttpExchange ex) throws IOException {
        String action = ex.getRequestURI().getPath().substring("/api/auth/".length());
        String method = ex.getRequestMethod();
        if (action.equals("me") && method.equalsIgnoreCase("GET")) { me(ex); return; }
        if (!method.equalsIgnoreCase("POST")) { SecurityGate.deny(ex, 405, "POST required"); return; }
        String net = limitKey(SecurityGate.clientIpOf(ex));
        switch (action) {
            case "start": {
                if (SecurityGate.session(ex) != null) { json(ex, 200, "{\"ok\":true}"); return; }
                if (!ctx.newWorkspaceLimiter.allow(net)) {
                    SecurityGate.deny(ex, 429, "Too many new workspaces from this network. Try again later."); return;
                }
                setWorkspaceCookie(ex, ctx.workspaces.create());
                json(ex, 200, "{\"ok\":true}");
                return;
            }
            case "open": {
                // Only failed attempts count, so people sharing one network can still open valid links
                if (!ctx.linkLimiter.hasCapacity(net)) { SecurityGate.deny(ex, 429, "Too many wrong links. Wait a few minutes."); return; }
                Map<String, Object> b = body(ex);
                String token = b == null ? null : linkToken(str(b, "link"));
                String device = token == null ? null : ctx.workspaces.openLink(token);
                if (device == null) {
                    ctx.linkLimiter.allow(net);
                    SecurityGate.deny(ex, 400, "This workspace link is not valid. It may have been replaced by a newer link, or the workspace was deleted.");
                    return;
                }
                ctx.workspaces.forgetDevice(SecurityGate.cookie(ex, ctx.gate.cookieName()));   // this browser leaves its old workspace
                setWorkspaceCookie(ex, device);
                json(ex, 200, "{\"ok\":true}");
                return;
            }
            default:
                SecurityGate.deny(ex, 404, "Not found");
        }
    }

    private void me(HttpExchange ex) throws IOException {
        WorkspaceService.Session s = SecurityGate.session(ex);
        if (s != null)   // keep the cookie alive as long as the workspace is in use
            setWorkspaceCookie(ex, SecurityGate.cookie(ex, ctx.gate.cookieName()));
        StringBuilder j = new StringBuilder("{");
        j.append("\"signed_in\":").append(s != null);
        if (s != null) j.append(",\"csrf\":").append(q(s.csrfToken));
        j.append(",\"anonymous\":true");
        j.append(",\"retention_days\":").append(ctx.cfg.retentionDays);
        j.append(",\"workspace_idle_days\":").append(ctx.cfg.workspaceIdleDays);
        j.append(",\"max_projects\":").append(ctx.cfg.maxProjectsPerUser);
        j.append(",\"max_upload_mb\":").append(ctx.cfg.maxUploadMb);
        j.append("}");
        json(ex, 200, j.toString());
    }

    private void setWorkspaceCookie(HttpExchange ex, String deviceToken) {
        ex.getResponseHeaders().add("Set-Cookie", ctx.gate.sessionCookie(deviceToken, ctx.cfg.workspaceIdleDays * 86_400L));
    }

    private void clearWorkspaceCookie(HttpExchange ex) {
        ex.getResponseHeaders().add("Set-Cookie", ctx.gate.sessionCookie("", 0));
    }

    /** Rate-limit key for a client address: the IPv4 address, or the /64 network for IPv6 (one host owns a /64). */
    static String limitKey(String ip) {
        if (ip == null || ip.indexOf(':') < 0) return ip;
        try {
            byte[] a = java.net.InetAddress.getByName(ip).getAddress();   // a literal address: no DNS lookup
            if (a.length != 16) return ip;
            StringBuilder sb = new StringBuilder("v6:");
            for (int i = 0; i < 8; i++) sb.append(String.format("%02x", a[i]));
            return sb.toString();
        } catch (java.net.UnknownHostException e) {
            return ip;
        }
    }

    /** The token from a pasted workspace link (full URL with #workspace=..., or the bare token). */
    static String linkToken(String pasted) {
        if (pasted == null) return null;
        String t = pasted.trim();
        int at = t.indexOf("workspace=");
        if (at >= 0) t = t.substring(at + "workspace=".length());
        int end = 0;
        while (end < t.length() && (Character.isLetterOrDigit(t.charAt(end)) || t.charAt(end) == '-' || t.charAt(end) == '_')) end++;
        t = t.substring(0, end);
        return t.length() >= 32 && t.length() <= 100 ? t : null;
    }

    // ── /api/my/* ───────────────────────────────────────────────────────

    private void my(HttpExchange ex) throws IOException {
        String action = ex.getRequestURI().getPath().substring("/api/my/".length());
        String userId = SecurityGate.userId(ex);
        if (ex.getRequestMethod().equalsIgnoreCase("GET")) {
            if (action.equals("pack-export-progress")) { packs.exportProgress(ex); return; }
            if (action.equals("pack-import-progress")) { packs.importProgress(ex); return; }
            if (action.equals("pack-download")) { packs.download(ex); return; }
        }
        if (action.equals("meta-progress") && ex.getRequestMethod().equalsIgnoreCase("GET")) { metaProgress(ex, userId); return; }
        if (action.equals("overlap-progress") && ex.getRequestMethod().equalsIgnoreCase("GET")) { overlapProgress(ex, userId); return; }
        if (action.equals("sample-overlap") && ex.getRequestMethod().equalsIgnoreCase("GET")) { overlapList(ex, userId); return; }
        if (action.equals("usage") && ex.getRequestMethod().equalsIgnoreCase("GET")) {
            json(ex, 200, "{\"projects\":" + ctx.registry.ownedBy(userId).size()
                + ",\"max_projects\":" + ctx.cfg.maxProjectsPerUser
                + ",\"storage_mb\":" + (ctx.registry.storageUsedBy(userId) >> 20)
                + ",\"max_storage_mb\":" + ctx.cfg.maxStoragePerUserMb + "}");
            return;
        }
        if (!ex.getRequestMethod().equalsIgnoreCase("POST")) { SecurityGate.deny(ex, 405, "POST required"); return; }
        Map<String, Object> b = body(ex);
        if (b == null) { SecurityGate.deny(ex, 400, "Invalid request"); return; }

        if (action.equals("pack-export")) { packs.startExport(ex, b); return; }
        if (action.equals("meta-analysis")) { metaStart(ex, userId, b); return; }
        if (action.equals("sample-overlap")) { overlapStart(ex, userId, b); return; }
        if (action.equals("projects")) {
            String name = str(b, "name").trim(), desc = str(b, "description").trim();
            if (name.isEmpty() || name.length() > 80 || desc.length() > 500 || hasControl(name) || hasControl(desc)) {
                SecurityGate.deny(ex, 400, "Give the project a name (up to 80 characters) and an optional description (up to 500)."); return;
            }
            ProjectRegistry.Entry e;
            synchronized (ctx.registry) {   // count and create together, so parallel requests can't exceed the limit
                if (ctx.registry.ownedBy(userId).size() >= ctx.cfg.maxProjectsPerUser) {
                    SecurityGate.deny(ex, 403, "You already have " + ctx.cfg.maxProjectsPerUser
                        + " projects. Delete one (or wait for one to expire) to create another."); return;
                }
                e = ctx.registry.create(userId, name);
            }
            File dir = new File(ctx.cfg.projectsDir(), e.projectId);
            writeMeta(dir, name, desc);
            json(ex, 200, "{\"ok\":true,\"id\":" + q(e.projectId) + ",\"expires_at\":" + e.expiresAt + "}");
            return;
        }
        if (action.equals("link")) {
            String token = ctx.workspaces.newLink(userId);
            json(ex, 200, "{\"ok\":true,\"link\":" + q(ctx.cfg.publicOrigin + ctx.cfg.basePath + "/#workspace=" + token) + "}");
            return;
        }
        if (action.equals("forget-browser")) {
            ctx.workspaces.forgetDevice(SecurityGate.cookie(ex, ctx.gate.cookieName()));
            clearWorkspaceCookie(ex);
            json(ex, 200, "{\"ok\":true}");
            return;
        }
        if (action.equals("delete-workspace")) {
            ctx.workspaces.delete(userId);               // also deletes every project of the workspace
            clearWorkspaceCookie(ex);
            json(ex, 200, "{\"ok\":true}");
            return;
        }
        SecurityGate.deny(ex, 404, "Not found");
    }

    // ── /api/my/sample-overlap: null-Z correlation between the owner's datasets ──
    // Each project keeps its results in sample_overlap.json (other project id -> result), so a deleted project takes
    // its pairs with it and nobody sees another account's datasets.
    static final class OverlapJob {
        volatile String state = "running", error;
        volatile int done, total;
        final String owner;
        final List<String> log = Collections.synchronizedList(new ArrayList<>());
        OverlapJob(String owner) { this.owner = owner; }
    }
    private final Map<String, OverlapJob> overlapJobs = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, String> overlapRunning = new java.util.concurrent.ConcurrentHashMap<>();   // owner -> job

    /** The owner's projects with summary statistics: id -> config, in name order. */
    private Map<String, Config> overlapDatasets(String userId) {
        Map<String, Config> out = new LinkedHashMap<>();
        List<ProjectRegistry.Entry> own = new ArrayList<>(ctx.registry.ownedBy(userId));
        own.sort(Comparator.comparing(e -> e.name == null ? "" : e.name.toLowerCase(Locale.ROOT)));
        for (ProjectRegistry.Entry e : own) {
            File d = new File(ctx.cfg.projectsDir(), e.projectId);
            if (!new File(d, "input/gwas.tsv").isFile() || !new File(d, "config.properties").isFile()) continue;
            try { out.put(e.projectId, Config.loadFromProject(d.getAbsolutePath())); } catch (Exception ignored) {}
        }
        return out;
    }

    private static String overlapDisease(Config c) {
        String n = c.diseaseName == null ? "" : c.diseaseName.trim().toLowerCase(Locale.ROOT);
        return n.isEmpty() ? "disease not set" : n;
    }

    private Map<String, Object> overlapRead(String projectId) {
        File f = new File(new File(ctx.cfg.projectsDir(), projectId), "sample_overlap.json");
        if (!f.isFile()) return new LinkedHashMap<>();
        try { return MiniJson.asObject(MiniJson.parse(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8))); }
        catch (Exception e) { return new LinkedHashMap<>(); }
    }

    private synchronized void overlapWrite(String projectId, String other, Map<String, Object> row) throws IOException {
        File dir = new File(ctx.cfg.projectsDir(), projectId);
        if (!dir.isDirectory()) return;   // deleted meanwhile
        Map<String, Object> m = overlapRead(projectId);
        m.put(other, row);
        File f = new File(dir, "sample_overlap.json"), tmp = new File(dir, "sample_overlap.json.tmp");
        Files.write(tmp.toPath(), MiniJson.encode(m).getBytes(StandardCharsets.UTF_8));
        Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    // GET -> {flag, null_z, datasets:[{id, name, disease}], pairs:[{a, b, r, shared, null_snps, flagged, date, current}], running_job}
    private void overlapList(HttpExchange ex, String userId) throws IOException {
        Map<String, Config> ds = overlapDatasets(userId);
        Map<String, String> stamps = new HashMap<>();
        List<Object> dl = new ArrayList<>();
        for (Map.Entry<String, Config> e : ds.entrySet()) {
            ProjectRegistry.Entry en = ctx.registry.entry(e.getKey());
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("id", e.getKey()); d.put("name", en == null ? e.getKey() : en.name); d.put("disease", overlapDisease(e.getValue()));
            dl.add(d);
            stamps.put(e.getKey(), Integer.toHexString(SampleOverlap.stamp(e.getValue()).hashCode()));
        }
        List<Object> pl = new ArrayList<>();
        for (String a : ds.keySet())
            for (Map.Entry<String, Object> e : overlapRead(a).entrySet()) {
                String b = e.getKey();
                if (!ds.containsKey(b) || a.compareTo(b) > 0) continue;   // each pair once, from its first project
                Map<String, Object> r = new LinkedHashMap<>(MiniJson.asObject(e.getValue()));
                r.put("a", a); r.put("b", b);
                r.put("current", stamps.get(a).equals(r.get("stamp_a")) && stamps.get(b).equals(r.get("stamp_b")));
                r.remove("stamp_a"); r.remove("stamp_b");
                pl.add(r);
            }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("flag", SampleOverlap.FLAG); m.put("null_z", SampleOverlap.NULL_Z);
        m.put("datasets", dl); m.put("pairs", pl);
        String run = overlapRunning.get(userId);
        if (run != null && overlapJobs.containsKey(run) && "running".equals(overlapJobs.get(run).state)) m.put("running_job", run);
        json(ex, 200, MiniJson.encode(m));
    }

    // POST {"ids":[...], "scope":"within"|"all", "focus":"<id>"} -> {job, pairs}
    private void overlapStart(HttpExchange ex, String userId, Map<String, Object> b) throws IOException {
        Map<String, Config> ds = overlapDatasets(userId);
        List<String> ids = new ArrayList<>();
        for (Object o : MiniJson.asArray(b.get("ids"))) {
            String id = String.valueOf(o);
            if (!ds.containsKey(id)) { SecurityGate.deny(ex, 403, "Only your own datasets with summary statistics can be tested."); return; }
            if (!ids.contains(id)) ids.add(id);
        }
        String scope = str(b, "scope"), focus = str(b, "focus");
        if (!focus.isEmpty()) {
            if (!ds.containsKey(focus)) { SecurityGate.deny(ex, 403, "Only your own datasets with summary statistics can be tested."); return; }
            if (!ids.contains(focus)) ids.add(0, focus);
        }
        List<String[]> pairs = new ArrayList<>();
        for (int i = 0; i < ids.size(); i++)
            for (int j = i + 1; j < ids.size(); j++) {
                String x = ids.get(i), y = ids.get(j);
                if (!focus.isEmpty() && !x.equals(focus) && !y.equals(focus)) continue;
                if (!"all".equals(scope) && !overlapDisease(ds.get(x)).equals(overlapDisease(ds.get(y)))) continue;
                pairs.add(x.compareTo(y) < 0 ? new String[]{x, y} : new String[]{y, x});
            }
        if (pairs.isEmpty()) { SecurityGate.deny(ex, 400, "No pair to test: choose at least two datasets (of the same disease for a within-disease test)."); return; }
        String jobId = Crypto.randomId(16);
        OverlapJob job = new OverlapJob(userId);
        job.total = pairs.size();
        overlapJobs.put(jobId, job);
        String why = ctx.jobs.start(userId, "overlap-" + userId, () -> runOverlap(job, pairs, ds));
        if (why != null) { overlapJobs.remove(jobId); SecurityGate.deny(ex, 429, why); return; }
        overlapRunning.put(userId, jobId);
        json(ex, 200, "{\"ok\":true,\"job\":" + q(jobId) + ",\"pairs\":" + pairs.size() + "}");
    }

    private void runOverlap(OverlapJob job, List<String[]> pairs, Map<String, Config> ds) {
        Map<String, SampleOverlap.Profile> prof = new HashMap<>();
        Map<String, Integer> left = new HashMap<>();   // pairs still to do per dataset: a profile is dropped after its last one
        for (String[] p : pairs) for (String id : p) left.merge(id, 1, Integer::sum);
        try {
            for (String[] p : pairs) {
                for (String id : p)
                    if (!prof.containsKey(id)) {
                        ProjectRegistry.Entry en = ctx.registry.entry(id);
                        String label = en == null ? id : en.name;
                        prof.put(id, SampleOverlap.profile(new File(ctx.cfg.projectsDir(), id), ds.get(id),
                            s -> job.log.add(s.replace(id, label))));
                    }
                SampleOverlap.Pair r = SampleOverlap.pair(prof.get(p[0]), prof.get(p[1]));
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("r", Double.isNaN(r.r) ? null : Math.round(r.r * 10000) / 10000.0);
                row.put("shared", r.shared); row.put("null_snps", r.nullSnps); row.put("flagged", r.flagged());
                row.put("date", new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm").format(new Date()));
                row.put("stamp_a", Integer.toHexString(prof.get(p[0]).stamp.hashCode()));
                row.put("stamp_b", Integer.toHexString(prof.get(p[1]).stamp.hashCode()));
                overlapWrite(p[0], p[1], row);
                for (String id : p) if (left.merge(id, -1, Integer::sum) == 0) prof.remove(id);
                job.done++;
            }
            job.state = "done";
        } catch (Exception e) {
            job.error = e.getMessage();
            job.state = "error";
        }
    }

    // GET ?job= -> {state, error, done, total, log}
    private void overlapProgress(HttpExchange ex, String userId) throws IOException {
        String q = ex.getRequestURI().getRawQuery();
        OverlapJob j = overlapJobs.get(q != null && q.startsWith("job=") ? q.substring(4) : "");
        if (j == null || !userId.equals(j.owner)) { SecurityGate.deny(ex, 404, "No such job"); return; }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("state", j.state); m.put("error", j.error); m.put("done", j.done); m.put("total", j.total);
        synchronized (j.log) { m.put("log", new ArrayList<Object>(j.log.subList(Math.max(0, j.log.size() - 5), j.log.size()))); }
        json(ex, 200, MiniJson.encode(m));
    }

    // ── /api/my/meta-analysis: the owner's datasets combined into a new project of the workspace ──
    static final class MetaJob {
        volatile String state = "running", error, projectId;
        final String owner;
        final List<String> log = Collections.synchronizedList(new ArrayList<>());
        volatile Map<String, Object> report;
        MetaJob(String owner) { this.owner = owner; }
    }
    private final Map<String, MetaJob> metaJobs = new java.util.concurrent.ConcurrentHashMap<>();

    // POST {"ids":[...], "method":"ivw|samplesize|mrmega", "gc":false, "name":"...", "allow_overlap":false} -> {job, id}
    private void metaStart(HttpExchange ex, String userId, Map<String, Object> b) throws IOException {
        List<MetaAnalysis.Input> inputs = new ArrayList<>();
        for (Object o : MiniJson.asArray(b.get("ids"))) {
            String id = String.valueOf(o);
            ProjectRegistry.Entry e = ctx.registry.entry(id);
            File d = new File(ctx.cfg.projectsDir(), id);
            if (e == null || !userId.equals(e.ownerId)) { SecurityGate.deny(ex, 403, "Only your own datasets can be combined."); return; }
            if (!new File(d, "input/gwas.tsv").isFile()) { SecurityGate.deny(ex, 400, e.name + " has no summary statistics."); return; }
            inputs.add(new MetaAnalysis.Input(e.name, Config.loadFromProject(d.getAbsolutePath())));
        }
        if (inputs.size() < 2) { SecurityGate.deny(ex, 400, "Choose at least two datasets."); return; }
        MetaAnalysis.Options opt = new MetaAnalysis.Options();
        opt.method = str(b, "method");
        if (!Arrays.asList("ivw", "samplesize", "mrmega").contains(opt.method)) opt.method = "ivw";
        opt.gc = Boolean.TRUE.equals(b.get("gc"));
        boolean allowOverlap = Boolean.TRUE.equals(b.get("allow_overlap"));
        String name = str(b, "name").trim();
        if (name.isEmpty()) name = "Meta-analysis (" + opt.method + ")";
        if (name.length() > 80 || hasControl(name)) { SecurityGate.deny(ex, 400, "Name the project in up to 80 characters."); return; }
        String refused = ctx.jobs.refuse(userId);
        if (refused != null) { SecurityGate.deny(ex, 429, refused); return; }
        ProjectRegistry.Entry e;
        synchronized (ctx.registry) {
            if (ctx.registry.ownedBy(userId).size() >= ctx.cfg.maxProjectsPerUser) {
                SecurityGate.deny(ex, 403, "You already have " + ctx.cfg.maxProjectsPerUser + " projects. Delete one to create the meta-analysis."); return;
            }
            e = ctx.registry.create(userId, name);
        }
        File dir = new File(ctx.cfg.projectsDir(), e.projectId);
        String desc = (opt.method.equals("mrmega") ? "MR-MEGA" : opt.method.equals("samplesize") ? "Sample-size weighted (METAL scheme)"
            : "Inverse-variance (METAL scheme)") + " meta-analysis of " + inputs.stream().map(i -> i.id).collect(java.util.stream.Collectors.joining(", "));
        writeMeta(dir, name, desc.length() > 500 ? desc.substring(0, 497) + "..." : desc);
        String jobId = Crypto.randomId(16);
        MetaJob job = new MetaJob(userId);
        job.projectId = e.projectId;
        metaJobs.put(jobId, job);
        String why = ctx.jobs.start(userId, "meta-" + e.projectId, () -> runMeta(job, inputs, opt, dir, allowOverlap, userId));
        if (why != null) { metaJobs.remove(jobId); FileSafety.deleteTree(dir); SecurityGate.deny(ex, 429, why); return; }
        json(ex, 200, "{\"ok\":true,\"job\":" + q(jobId) + ",\"id\":" + q(e.projectId) + "}");
    }

    private void runMeta(MetaJob job, List<MetaAnalysis.Input> inputs, MetaAnalysis.Options opt, File dir, boolean allowOverlap, String userId) {
        try {
            File inputDir = new File(dir, "input");
            inputDir.mkdirs();
            File out = new File(inputDir, "gwas.tsv");
            MetaAnalysis.Result r = MetaAnalysis.run(inputs, opt, out, new File(dir, "tmp_meta"), job.log::add);
            Map<String, Object> rep = new LinkedHashMap<>();
            rep.put("method", r.method); rep.put("datasets", r.ids); rep.put("build", r.build); rep.put("lifted", r.lifted);
            rep.put("written", r.nWritten); rep.put("overlapping", r.overlapping);
            job.report = rep;
            if (!r.ok) throw new IOException(r.error);
            if (!r.overlapping.isEmpty() && !allowOverlap)
                throw new IOException("These datasets appear to share samples, which a fixed-effect meta-analysis would count twice: "
                    + String.join("; ", r.overlapping) + ". Leave one of each pair out, or confirm to run anyway.");
            if (ctx.registry.storageUsedBy(userId) > (ctx.cfg.maxStoragePerUserMb << 20))
                throw new IOException("The meta-analysis does not fit in your storage quota. Delete a project first.");
            Config c = inputs.get(0).cfg;
            c.gwasFile = out.getAbsolutePath();
            c.colChr = "chrom"; c.colPos = "pos"; c.colPvalue = "p"; c.colEa = "ea"; c.colNea = "nea"; c.colRsid = "rsid"; c.colVarid = "";
            c.colBeta = "beta"; c.colSe = "se"; c.colOr = ""; c.colN = "n"; c.colMaf = "eaf"; c.colInfo = "";
            c.effectType = "beta";
            c.genomeBuild = r.build;
            c.gff3File = ctx.cfg.gff3For(c.genomeBuild);
            c.refPanelPath = ctx.cfg.refPanelFor(c.genomeBuild);
            c.refPanelPopulation = ctx.cfg.refPanelPopulation;
            c.ldEnabled = !c.refPanelPath.isEmpty();
            long n = 0, cases = 0, controls = 0;
            for (MetaAnalysis.Input in : inputs) { n += in.cfg.sampleN; cases += in.cfg.nCases; controls += in.cfg.nControls; }
            c.sampleN = (int) Math.min(Integer.MAX_VALUE, n); c.nCases = (int) cases; c.nControls = (int) controls;
            c.nEffective = 0; c.sampleSizeConfirmed = ""; c.lociFile = "";
            c.diseaseName = MetaAnalysis.sharedDisease(inputs, false);   // the disease all inputs name: tracks, grouping
            c.writeProperties(new File(dir, "config.properties").getAbsolutePath());
            Files.write(new File(dir, "meta_report.json").toPath(), MiniJson.encode(rep).getBytes(StandardCharsets.UTF_8));
            job.state = "done";
        } catch (Exception e) {
            job.error = e.getMessage();
            job.state = "error";
            try { ctx.registry.delete(job.projectId); } catch (Exception ignored) {}
            try { FileSafety.deleteTree(dir); } catch (Exception ignored) {}
        }
    }

    // GET ?job= -> {state, log, id, error, report}
    private void metaProgress(HttpExchange ex, String userId) throws IOException {
        String q = ex.getRequestURI().getRawQuery();
        String jobId = q != null && q.startsWith("job=") ? q.substring(4) : "";
        MetaJob j = metaJobs.get(jobId);
        if (j == null || !userId.equals(j.owner)) { SecurityGate.deny(ex, 404, "No such job"); return; }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("state", j.state); m.put("error", j.error); m.put("id", j.projectId);
        synchronized (j.log) { m.put("log", new ArrayList<Object>(j.log.subList(Math.max(0, j.log.size() - 5), j.log.size()))); }
        m.put("report", j.report);
        json(ex, 200, MiniJson.encode(m));
    }

    /** project.json with the display name/description, so listings and exports show them. */
    static void writeMeta(File dir, String name, String desc) throws IOException {
        ProjectMetadata pm = ProjectMetadata.load(dir.getAbsolutePath());
        if (pm == null) pm = new ProjectMetadata();
        pm.id = dir.getName();
        pm.name = name;
        pm.description = desc;
        pm.save(dir.getAbsolutePath());
    }

    // ── /api/upload/{projectId}/gwas ────────────────────────────────────

    private void upload(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equalsIgnoreCase("POST")) { SecurityGate.deny(ex, 405, "POST required"); return; }
        String[] parts = ex.getRequestURI().getPath().substring("/api/upload/".length()).split("/");
        if (parts.length == 1 && parts[0].equals("pack")) { packs.upload(ex); return; }
        if (parts.length != 2 || !parts[1].equals("gwas")) { SecurityGate.deny(ex, 404, "Not found"); return; }
        String projectId = parts[0];
        if (!ctx.gate.requireProject(ex, projectId, true)) return;
        String userId = SecurityGate.userId(ex);

        File projectDir = new File(ctx.cfg.projectsDir(), projectId);
        if (!projectDir.isDirectory()) { SecurityGate.deny(ex, 404, "Project not found"); return; }

        // Reserve the space before streaming, so parallel uploads can't overshoot either quota
        long allowance;
        synchronized (quotaLock) {
            long room = (ctx.cfg.maxStoragePerUserMb << 20) - ctx.registry.storageUsedBy(userId) - reservedByOwner.getOrDefault(userId, 0L);
            if (room <= 0) { SecurityGate.deny(ex, 413, "Your storage quota is full (or another upload is still running). Delete a project first."); return; }
            if (ctx.cfg.maxStorageTotalMb > 0) {
                long serverRoom = (ctx.cfg.maxStorageTotalMb << 20) - ctx.registry.storageUsedByAll() - reservedTotal;
                if (serverRoom <= 0) { SecurityGate.deny(ex, 507, "The server is full right now. Please try again in a few days."); return; }
                room = Math.min(room, serverRoom);
            }
            allowance = Math.min(room, ctx.cfg.maxUploadMb * 8L << 20);
            reservedTotal += allowance;
            reservedByOwner.merge(userId, allowance, Long::sum);
        }

        File inputDir = new File(projectDir, "input");
        File tmp = new File(inputDir, "upload-" + Crypto.randomId(8) + ".part");
        File dest = new File(inputDir, "gwas.tsv");
        long written;
        try {
            if (!inputDir.isDirectory() && !inputDir.mkdir() && !inputDir.isDirectory()) {   // never re-creates a deleted project
                SecurityGate.deny(ex, 404, "Project not found"); return;
            }
            try (InputStream raw = new BufferedInputStream(ex.getRequestBody(), 1 << 16)) {
                written = normalizeToTsv(raw, tmp, allowance);
            } catch (IOException e) {
                SecurityGate.deny(ex, 400, "Upload rejected: " + e.getMessage()); return;
            }
            Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp.toPath());
            synchronized (quotaLock) {
                reservedTotal -= allowance;
                reservedByOwner.computeIfPresent(userId, (k, v) -> v - allowance <= 0 ? null : v - allowance);
            }
        }
        // The project may have been deleted while the file streamed in: leave nothing behind
        if (ctx.registry.entry(projectId) == null) {
            FileSafety.deleteTree(projectDir);
            SecurityGate.deny(ex, 404, "Project not found"); return;
        }

        // Point the project at its upload (the only way gwas.file is ever set on the server)
        File cfgFile = new File(projectDir, "config.properties");
        Config c = cfgFile.exists() ? Config.loadFromProject(projectDir.getAbsolutePath()) : new Config();
        c.gwasFile = dest.getAbsolutePath();
        c.gff3File = ctx.cfg.gff3For(c.genomeBuild);
        c.refPanelPath = ctx.cfg.refPanelFor(c.genomeBuild);
        c.refPanelPopulation = ctx.cfg.refPanelPopulation;
        c.ldEnabled = !c.refPanelPath.isEmpty();
        if (!cfgFile.exists()) c.lociFile = "";
        c.writeProperties(cfgFile.getAbsolutePath());
        // An imported results-only project now has its summary statistics: it can be re-run
        ProjectMetadata pm = ProjectMetadata.load(projectDir.getAbsolutePath());
        if (pm != null && pm.resultsOnly) { pm.resultsOnly = false; pm.save(projectDir.getAbsolutePath()); }

        json(ex, 200, "{\"ok\":true,\"bytes\":" + written + ",\"columns\":" + columnsJson(dest) + "}");
    }

    /**
     * Copies an uploaded GWAS table to {@code out} as tab-separated UTF-8 text: gunzips when the
     * body is gzip, reads the table out of a .zip (its one data file, which may itself be gzipped),
     * turns comma/space/semicolon-separated files into tabs, drops CRs, and refuses binary content.
     * Stops at {@code maxBytes} of output (guards against gzip and zip bombs and quotas).
     */
    static long normalizeToTsv(InputStream in, File out, long maxBytes) throws IOException {
        InputStream text = gwasio.GwasFiles.unpack(in);
        long total = 0, lines = 0;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(text, StandardCharsets.UTF_8), 1 << 20);
             Writer w = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(out), StandardCharsets.UTF_8), 1 << 20)) {
            String header = br.readLine();
            if (header == null) throw new IOException("the file is empty");
            if (header.startsWith("﻿")) header = header.substring(1);
            String delim = header.contains("\t") ? "\t" : header.contains(",") ? "," : header.contains(";") ? ";" : "\\s+";
            String line = header;
            while (line != null) {
                if (line.length() > 1_000_000) throw new IOException("a line is longer than 1 MB; is this really a GWAS table?");
                for (int i = 0; i < line.length(); i++) {
                    char ch = line.charAt(i);
                    if (ch == 0 || (ch < 0x20 && ch != '\t' && ch != '\r')) throw new IOException("the file contains binary data");
                }
                String row = line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
                if (!delim.equals("\t")) row = String.join("\t", row.trim().split(delim, -1));
                if (!row.isEmpty()) {
                    w.write(row); w.write('\n');
                    total += row.length() + 1;
                    lines++;
                }
                if (total > maxBytes) throw new IOException("the file is larger than your remaining allowance");
                line = br.readLine();
            }
        }
        if (lines < 2) throw new IOException("the file has a header but no data rows");
        return total;
    }

    // ── Project-scoped helpers called from LocalServer's router ─────────

    /** GET /api/project/{id}/gwas-header — columns of the uploaded GWAS file. */
    public void gwasHeader(HttpExchange ex, File projectDir) throws IOException {
        File f = new File(projectDir, "input/gwas.tsv");
        if (!f.isFile()) { SecurityGate.deny(ex, 404, "No GWAS file uploaded yet"); return; }
        json(ex, 200, "{\"columns\":" + columnsJson(f) + "}");
    }

    /**
     * GET /api/project/{id}/download?file=exports/<name> — files the server wrote into the
     * project's exports folder. Nothing else in the project folder is downloadable this way.
     */
    public void download(HttpExchange ex, File projectDir) throws IOException {
        String q = ex.getRequestURI().getRawQuery();
        String name = null;
        if (q != null) for (String kv : q.split("&"))
            if (kv.startsWith("file=")) name = java.net.URLDecoder.decode(kv.substring(5), "UTF-8");
        if (name == null || !name.startsWith("exports/") || name.indexOf('/', 8) >= 0 || !name.matches("exports/[A-Za-z0-9._-]{1,200}")) {
            SecurityGate.deny(ex, 400, "Bad file name"); return;
        }
        File exportsDir = new File(projectDir, "exports");
        File f;
        try { f = FileSafety.within(exportsDir, name.substring(8)); }
        catch (IOException e) { SecurityGate.deny(ex, 400, "Bad file name"); return; }
        if (!f.isFile()) { SecurityGate.deny(ex, 404, "Not found"); return; }
        Headers h = ex.getResponseHeaders();
        h.set("Content-Type", "application/octet-stream");
        h.set("Content-Disposition", "attachment; filename=\"" + f.getName() + "\"");
        ex.sendResponseHeaders(200, f.length());
        try (OutputStream os = ex.getResponseBody()) { Files.copy(f.toPath(), os); }
    }

    // ── Small utilities ─────────────────────────────────────────────────

    static String columnsJson(File tsv) throws IOException {
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(tsv), StandardCharsets.UTF_8))) {
            String h = br.readLine();
            StringBuilder j = new StringBuilder("[");
            if (h != null) {
                String[] cols = h.split("\t");
                for (int i = 0; i < cols.length && i < 200; i++) {
                    if (i > 0) j.append(',');
                    j.append(q(cols[i].trim()));
                }
            }
            return j.append(']').toString();
        }
    }

    static Map<String, Object> body(HttpExchange ex) {
        try {
            byte[] bytes = ex.getRequestBody().readAllBytes();
            if (bytes.length > 64 * 1024) return null;
            return MiniJson.asObject(MiniJson.parse(new String(bytes, StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return null;
        }
    }

    static String str(Map<String, Object> b, String key) {
        Object v = b.get(key);
        return v instanceof String ? (String) v : "";
    }

    static boolean hasControl(String s) {
        for (int i = 0; i < s.length(); i++) if (Character.isISOControl(s.charAt(i))) return true;
        return false;
    }

    static String q(String s) { return MiniJson.encode(s == null ? "" : s); }

    static void json(HttpExchange ex, int code, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(code, b.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(b); }
    }
}
