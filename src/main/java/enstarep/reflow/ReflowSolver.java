package enstarep.reflow;

import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.VersionParsingException;
import net.fabricmc.loader.api.metadata.version.VersionInterval;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.discovery.ModCandidateImpl;
import net.fabricmc.loader.impl.discovery.ModResolutionException;
import net.fabricmc.loader.api.metadata.ModDependency;
import net.fabricmc.loader.impl.util.version.VersionIntervalImpl;

import java.util.*;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.BiFunction;
import java.util.function.Predicate;

public final class ReflowSolver {

    public static final class ReflowVersion implements Comparable<ReflowVersion> {
        public final String raw;
        final int[] parts;

        public ReflowVersion(String raw) {
            this.raw = raw;
            String core = raw;
            int plus = core.indexOf('+');
            if (plus >= 0) { core = core.substring(0, plus); }
            String[] seg = core.split("\\.");
            parts = new int[seg.length];
            for (int i = 0; i < seg.length; i++) {
                String s = seg[i].trim();
                int dash = s.indexOf('-');
                if (dash >= 0) { s = s.substring(0, dash); }
                int j = 0;
                while (j < s.length() && Character.isDigit(s.charAt(j))) { j++; }
                s = s.substring(0, j);
                try { parts[i] = s.isEmpty() ? 0 : Integer.parseInt(s); }
                catch (NumberFormatException e) { parts[i] = 0; }
            }
        }

        public int compareTo(ReflowVersion o) {
            int n = Math.max(parts.length, o.parts.length);
            for (int i = 0; i < n; i++) {
                int a = i < parts.length ? parts[i] : 0;
                int b = i < o.parts.length ? o.parts[i] : 0;
                if (a != b) { return a < b ? -1 : 1; }
            }
            return 0;
        }

        public boolean equals(Object o) { return o instanceof ReflowVersion && raw.equals(((ReflowVersion) o).raw); }
        public int hashCode() { return raw.hashCode(); }
        public String toString() { return raw; }
    }

    public static final class Range {
        public final Predicate<ReflowVersion> test;
        public final String desc;

        public Range(Predicate<ReflowVersion> test, String desc) {
            this.test = test;
            this.desc = desc;
        }
        public boolean contains(ReflowVersion v) { return test.test(v); }

        public static final Range ALL = new Range(v -> true, "*");
        public static Range at_least(ReflowVersion v) { return new Range(x -> x.compareTo(v) >= 0, ">=" + v); }
        public static Range greater_than(ReflowVersion v) { return new Range(x -> x.compareTo(v) > 0,  ">"  + v); }
        public static Range at_most(ReflowVersion v) { return new Range(x -> x.compareTo(v) <= 0, "<=" + v); }
        public static Range less_than(ReflowVersion v) { return new Range(x -> x.compareTo(v) < 0,  "<"  + v); }
        public static Range exactly(ReflowVersion v) { return new Range(x -> x.compareTo(v) == 0, "="  + v); }
        public static Range between(ReflowVersion lo, ReflowVersion hi) { return new Range(x -> x.compareTo(lo) >= 0 && x.compareTo(hi) <= 0, "[" + lo + "," + hi + "]"); }
    }

    public enum RelType { DEPENDS, BREAKS, CONFLICTS, RECOMMENDS }

    public static final class Relation {
        public final String from_mod, to_mod;
        public final Range from_range, to_range;
        public final RelType type;

        public Relation(String from_mod, Range from_range, String to_mod, Range to_range, RelType type) {
            this.from_mod = from_mod;
            this.from_range = from_range == null ? Range.ALL : from_range;
            this.to_mod = to_mod;
            this.to_range = to_range == null ? Range.ALL : to_range;
            this.type = type;
        }
    }

    private static final class CompiledRel {
        int idx;
        int from, to;
        long from_mask, to_mask;
        RelType type;
        String from_range_desc;
        String to_range_desc;
    }

    public static final class SolveConfig {
        public Set<String> root_mods = new LinkedHashSet<>();
        public long conflict_weight = 10;
        public long recommend_weight = 1;
        public long timeout_ms = 5000;
        public BiFunction<String, ReflowVersion, Long> version_cost = null;
    }

    public enum SolveStatus { OPTIMAL, FEASIBLE_TIMEOUT, INFEASIBLE }

    public static final class SolveResult {
        public SolveStatus status;
        public Map<String, ReflowVersion> selection;
        public long cost;
        public final List<String> errors = new ArrayList<>();
        public final List<String> warnings = new ArrayList<>();
    }

    public static final class CheckResult {
        public final List<String> errors = new ArrayList<>();
        public final List<String> warnings = new ArrayList<>();
        public boolean ok() { return errors.isEmpty(); }
    }

    private final Map<String, Integer> mod_id = new HashMap<>();
    private final List<String> mod_names = new ArrayList<>();
    private final List<List<ReflowVersion>> mod_versions = new ArrayList<>();
    private final List<Relation> raw_relations = new ArrayList<>();

    private int n_mods;
    private List<List<CompiledRel>> rel_by_from;
    private List<List<CompiledRel>> rel_by_to;
    private List<CompiledRel> all_rels;
    private int[] version_count;
    private long[] domain;

    private int[] queue;
    private int[] in_queue_stamp;
    private int current_stamp;
    private int q_head, q_tail;

    private int[] trail_mod;
    private long[] trail_old;
    private int trail_top;

    private long[] lb_trail_key;
    private long[] lb_trail_old;
    private int lb_trail_top;

    private int[] domain_size;
    private int search_counter;

    private SolveConfig config;
    private long best_cost;
    private long[] best_domain;
    private boolean timed_out;
    private long deadline;
    private List<String> errors;

    private long current_lb;

    private long[] mod_lb_contrib;

    private long[] rel_lb_contrib;

    private long[] version_costs;
    private int[] version_offset;

    private long[][] version_scores;

    private int[] mod_degree;

    public void register_mod(String name, ReflowVersion... versions) { register_mod(name, Arrays.asList(versions)); }

    public void register_mod(String name, List<ReflowVersion> versions) {
        Integer existing = mod_id.get(name);
        if (existing != null) {
            List<ReflowVersion> list = mod_versions.get(existing);
            for (ReflowVersion v : versions) {
                boolean found = false;
                for (ReflowVersion e : list) if (e.compareTo(v) == 0) { found = true; break; }
                if (!found) { list.add(v); }
            }
            return;
        }
        int id = mod_names.size();
        mod_id.put(name, id);
        mod_names.add(name);
        mod_versions.add(new ArrayList<>(versions));
    }

    public void add_relation(Relation r) { raw_relations.add(r); }
    public void depends (String f, Range fr, String t, Range tr) { add_relation(new Relation(f, fr, t, tr, RelType.DEPENDS)); }
    public void breaks (String f, Range fr, String t, Range tr) { add_relation(new Relation(f, fr, t, tr, RelType.BREAKS)); }
    public void conflicts(String f, Range fr, String t, Range tr) { add_relation(new Relation(f, fr, t, tr, RelType.CONFLICTS)); }
    public void recommends(String f, Range fr, String t, Range tr) { add_relation(new Relation(f, fr, t, tr, RelType.RECOMMENDS)); }

    private static String format_range(String desc) {
        if (desc == null || desc.equals("*")) { return "any version"; }
        if (desc.startsWith("=")) { return "version " + desc.substring(1); }
        return "version " + desc;
    }

    private String describe_rel(CompiledRel r) {
        String from = mod_names.get(r.from);
        String to = mod_names.get(r.to);
        String from_part = format_range(r.from_range_desc);
        String to_part = format_range(r.to_range_desc);
        if (r.type == RelType.DEPENDS) { return "'" + from + "' " + from_part + " requires '" + to + "' " + to_part; }
        else if (r.type == RelType.BREAKS) { return "'" + from + "' " + from_part + " breaks '" + to + "' " + to_part; }
        else if (r.type == RelType.CONFLICTS) { return "'" + from + "' " + from_part + " conflicts with '" + to + "' " + to_part; }
        else if (r.type == RelType.RECOMMENDS) { return "'" + from + "' " + from_part + " recommends '" + to + "' " + to_part; }
        else { return from + " -> " + to; }
    }

    private String build_empty_domain_message(int mod) {
        List<String> rels = new ArrayList<>();
        for (CompiledRel r : rel_by_from.get(mod)) {
            if ((domain[r.from] & r.from_mask) != 0 || from_must_satisfy(r)) { rels.add(describe_rel(r)); }
        }
        for (CompiledRel r : rel_by_to.get(mod)) {
            if ((domain[r.from] & r.from_mask) != 0 || from_must_satisfy(r)) { rels.add(describe_rel(r)); }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("Mod '").append(mod_names.get(mod)).append("' has no version that satisfies the following requirements:");
        if (rels.isEmpty()) { sb.append(" (no active requirement could be identified)"); }
        else { for (String s : rels) { sb.append("\n  - ").append(s); } }
        return sb.toString();
    }

    public CheckResult check(Map<String, ReflowVersion> selection) {
        CheckResult result = new CheckResult();
        for (Relation r : raw_relations) {
            ReflowVersion fv = selection.get(r.from_mod);
            if (fv == null || !r.from_range.contains(fv)) { continue; }
            ReflowVersion tv = selection.get(r.to_mod);
            if (r.type == RelType.DEPENDS) {
                if (tv == null || !r.to_range.contains(tv)) {
                    String got = tv == null ? "it is missing" : "found version " + tv;
                    result.errors.add("Mod '" + r.from_mod + "' version " + fv + " requires '" + r.to_mod + "' " + format_range(r.to_range.desc) + ", but " + got);
                }
            }
            else if (r.type == RelType.BREAKS) {
                if (tv != null && r.to_range.contains(tv)) {
                    result.errors.add("Mod '" + r.from_mod + "' version " + fv + " breaks '" + r.to_mod + "' version " + tv);
                }
            }
            else if (r.type == RelType.CONFLICTS) {
                if (tv != null && r.to_range.contains(tv)) {
                    result.warnings.add("Mod '" + r.from_mod + "' version " + fv + " conflicts with '" + r.to_mod + "' version " + tv);
                }
            }
            else if (r.type == RelType.RECOMMENDS) {
                if (tv == null || !r.to_range.contains(tv)) {
                    String got = tv == null ? "it is not installed" : "found version " + tv;
                    result.warnings.add("Mod '" + r.from_mod + "' version " + fv + " recommends '" + r.to_mod + "' " + format_range(r.to_range.desc) + ", but " + got);
                }
            }
        }
        return result;
    }

    public SolveResult solve(SolveConfig cfg) {
        this.config = cfg;
        n_mods = mod_names.size();

        for (int i = 0; i < n_mods; i++) {
            int count = mod_versions.get(i).size();
            if (count > 62) {
                return fail("Mod '" + mod_names.get(i) + "' has " + count + " versions, but at most 62 versions are supported per mod");
            }
        }
        if (cfg.root_mods.isEmpty()) { return fail("At least one root mod must be specified for solving"); }
        for (String rn : cfg.root_mods) {
            if (!mod_id.containsKey(rn)) { return fail("Root mod '" + rn + "' is not registered"); }
        }
        for (Relation r : raw_relations) {
            if (!mod_id.containsKey(r.from_mod) || !mod_id.containsKey(r.to_mod)) {
                return fail("Relation references unregistered mod(s): '" + r.from_mod + "' -> '" + r.to_mod + "'");
            }
        }

        List<List<Integer>> comps = find_components();
        if (comps.size() > 1) { return solve_decomposed(comps, cfg); }

        return solve_single(cfg);
    }

    private SolveResult solve_single(SolveConfig cfg) {
        compile_relations(cfg);

        version_count = new int[n_mods];
        domain = new long[n_mods];
        domain_size = new int[n_mods];
        for (int i = 0; i < n_mods; i++) {
            int n = mod_versions.get(i).size();
            version_count[i] = n;
            long mask = (n + 1 == 63) ? Long.MAX_VALUE : ((1L << (n + 1)) - 1);
            domain[i] = mask;
            domain_size[i] = n + 1;
        }

        for (String rn : cfg.root_mods) {
            int id = mod_id.get(rn);
            domain[id] &= ~(1L << version_count[id]);
            domain_size[id] = Long.bitCount(domain[id]);
        }

        boolean[] reachable = new boolean[n_mods];
        Deque<Integer> dq = new ArrayDeque<>();
        for (String rn : cfg.root_mods) {
            int id = mod_id.get(rn);
            if (!reachable[id]) { reachable[id] = true; dq.add(id); }
        }
        while (!dq.isEmpty()) {
            int cur = dq.poll();
            for (CompiledRel r : rel_by_from.get(cur)) {
                if (r.type == RelType.DEPENDS && !reachable[r.to]) {
                    reachable[r.to] = true;
                    dq.add(r.to);
                }
            }
        }
        for (int i = 0; i < n_mods; i++) {
            if (!reachable[i]) {
                domain[i] = 0;
                domain_size[i] = 0;
            }
        }

        queue = new int[n_mods + 2];
        in_queue_stamp = new int[n_mods];
        current_stamp = 0;

        int trail_cap = Math.max(64, n_mods * 8);
        trail_mod = new int[trail_cap];
        trail_old = new long[trail_cap];
        trail_top = 0;

        lb_trail_key = new long[trail_cap];
        lb_trail_old = new long[trail_cap];
        lb_trail_top = 0;

        mod_lb_contrib = new long[n_mods];
        rel_lb_contrib = new long[all_rels.size()];

        errors = new ArrayList<>();
        best_cost = Long.MAX_VALUE;
        best_domain = null;
        timed_out = false;
        deadline = System.currentTimeMillis() + cfg.timeout_ms;
        search_counter = 0;

        recompute_lb();

        if (!propagate_all_initial()) {
            SolveResult res = new SolveResult();
            res.status = SolveStatus.INFEASIBLE;
            res.errors.addAll(errors);
            if (res.errors.isEmpty()) {
                res.errors.add("Unable to find a combination of mod versions that satisfies all requirements");
            }
            return res;
        }

        search();

        SolveResult res = new SolveResult();
        if (best_domain != null) {
            res.status = timed_out ? SolveStatus.FEASIBLE_TIMEOUT : SolveStatus.OPTIMAL;
            res.selection = extract_selection(best_domain);
            res.cost = best_cost;
            evaluate_warnings(best_domain, res.warnings);
        }
        else {
            res.status = timed_out ? SolveStatus.FEASIBLE_TIMEOUT : SolveStatus.INFEASIBLE;
            res.errors.addAll(errors);
            if (res.errors.isEmpty()) {
                res.errors.add(timed_out
                                ? "Timed out after " + cfg.timeout_ms + "ms without finding a valid combination of mod versions"
                                : "Unable to find a combination of mod versions that satisfies all requirements");
            }
        }
        return res;
    }

    private List<List<Integer>> find_components() {
        List<List<Integer>> adj = new ArrayList<>(n_mods);
        for (int i = 0; i < n_mods; i++) { adj.add(new ArrayList<>()); }

        for (Relation r : raw_relations) {
            int f = mod_id.get(r.from_mod);
            int t = mod_id.get(r.to_mod);
            if (f == t) { continue; }
            adj.get(f).add(t);
            adj.get(t).add(f);
        }

        boolean[] visited = new boolean[n_mods];
        List<List<Integer>> comps = new ArrayList<>();
        for (int i = 0; i < n_mods; i++) {
            if (visited[i]) continue;
            List<Integer> comp = new ArrayList<>();
            Deque<Integer> q = new ArrayDeque<>();
            q.add(i);
            visited[i] = true;
            while (!q.isEmpty()) {
                int cur = q.poll();
                comp.add(cur);
                for (int nb : adj.get(cur)) {
                    if (!visited[nb]) {
                        visited[nb] = true;
                        q.add(nb);
                    }
                }
            }
            comps.add(comp);
        }
        return comps;
    }

    private SolveResult solve_decomposed(List<List<Integer>> comps, SolveConfig parent_cfg) {
        SolveResult merged = new SolveResult();
        merged.status = SolveStatus.OPTIMAL;
        merged.cost = 0;
        merged.selection = new LinkedHashMap<>();

        long global_deadline = System.currentTimeMillis() + parent_cfg.timeout_ms;

        for (List<Integer> comp : comps) {
            ReflowSolver sub = new ReflowSolver();
            Set<String> comp_names = new HashSet<>();
            for (int i : comp) {
                String name = mod_names.get(i);
                sub.register_mod(name, mod_versions.get(i));
                comp_names.add(name);
            }

            for (Relation r : raw_relations) {
                if (comp_names.contains(r.from_mod) && comp_names.contains(r.to_mod)) { sub.add_relation(r); }
            }

            SolveConfig sub_cfg = new SolveConfig();
            sub_cfg.conflict_weight = parent_cfg.conflict_weight;
            sub_cfg.recommend_weight = parent_cfg.recommend_weight;
            sub_cfg.version_cost = parent_cfg.version_cost;

            for (String rn : parent_cfg.root_mods) { if (comp_names.contains(rn)) sub_cfg.root_mods.add(rn); }

            if (sub_cfg.root_mods.isEmpty()) { continue; }

            long remaining = global_deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                merged.status = SolveStatus.FEASIBLE_TIMEOUT;
                break;
            }
            sub_cfg.timeout_ms = remaining;

            SolveResult sr = sub.solve(sub_cfg);
            if (sr.status == SolveStatus.INFEASIBLE) {
                merged.status = SolveStatus.INFEASIBLE;
                merged.errors.addAll(sr.errors);
                return merged;
            }
            if (sr.selection != null) { merged.selection.putAll(sr.selection); }
            merged.cost += sr.cost;
            merged.errors.addAll(sr.errors);
            merged.warnings.addAll(sr.warnings);
            if (sr.status == SolveStatus.FEASIBLE_TIMEOUT) { merged.status = SolveStatus.FEASIBLE_TIMEOUT; }
        }
        return merged;
    }

    private SolveResult fail(String msg) {
        SolveResult res = new SolveResult();
        res.status = SolveStatus.INFEASIBLE;
        res.errors.add(msg);
        return res;
    }

    private void compile_relations(SolveConfig cfg) {
        rel_by_from = new ArrayList<>(n_mods);
        rel_by_to = new ArrayList<>(n_mods);
        for (int i = 0; i < n_mods; i++) {
            rel_by_from.add(new ArrayList<>());
            rel_by_to.add(new ArrayList<>());
        }
        all_rels = new ArrayList<>();

        version_offset = new int[n_mods + 1];
        int total = 0;
        for (int i = 0; i < n_mods; i++) {
            version_offset[i] = total;
            total += mod_versions.get(i).size();
        }
        version_offset[n_mods] = total;
        version_costs = new long[total];

        for (int i = 0; i < n_mods; i++) {
            List<ReflowVersion> vs = mod_versions.get(i);
            for (int j = 0; j < vs.size(); j++) {
                long c = 0;
                if (cfg.version_cost != null) {
                    Long val = cfg.version_cost.apply(mod_names.get(i), vs.get(j));
                    if (val != null) { c = val; }
                }
                version_costs[version_offset[i] + j] = c;
            }
        }

        for (Relation r : raw_relations) {
            int fi = mod_id.get(r.from_mod);
            int ti = mod_id.get(r.to_mod);
            CompiledRel cr = new CompiledRel();
            cr.idx = all_rels.size();
            cr.from = fi;
            cr.to = ti;
            cr.type = r.type;
            cr.from_range_desc = r.from_range.desc;
            cr.to_range_desc = r.to_range.desc;

            List<ReflowVersion> fvs = mod_versions.get(fi);
            long fm = 0;
            for (int i = 0; i < fvs.size(); i++) { if (r.from_range.contains(fvs.get(i))) fm |= (1L << i); }
            cr.from_mask = fm;

            List<ReflowVersion> tvs = mod_versions.get(ti);
            long tm = 0;
            for (int i = 0; i < tvs.size(); i++) { if (r.to_range.contains(tvs.get(i))) tm |= (1L << i); }
            cr.to_mask = tm;

            all_rels.add(cr);
            rel_by_from.get(fi).add(cr);
            rel_by_to.get(ti).add(cr);
        }

        version_scores = new long[n_mods][];
        for (int i = 0; i < n_mods; i++) {
            version_scores[i] = new long[mod_versions.get(i).size()];
            for (int j = 0; j < version_scores[i].length; j++) { version_scores[i][j] = version_costs[version_offset[i] + j]; }
        }
        for (CompiledRel r : all_rels) {
            long delta;
            if (r.type == RelType.DEPENDS){ delta = -1; }
            else if (r.type == RelType.BREAKS){ delta = -2; }
            else if (r.type == RelType.CONFLICTS){ delta = cfg.conflict_weight; }
            else if (r.type == RelType.RECOMMENDS){ delta = -cfg.recommend_weight; }
            else { delta = 0; }
            if (delta == 0) continue;
            int vc = mod_versions.get(r.from).size();
            for (int i = 0; i < vc; i++) {
                if ((r.from_mask & (1L << i)) != 0) { version_scores[r.from][i] += delta; }
            }
        }

        mod_degree = new int[n_mods];
        for (int i = 0; i < n_mods; i++) {
            mod_degree[i] = rel_by_from.get(i).size() + rel_by_to.get(i).size();
        }
    }

    private boolean propagate_all_initial() {
        q_head = q_tail = 0;
        current_stamp++;
        for (int i = 0; i < n_mods; i++) enqueue(i);
        return drain_queue();
    }

    private boolean propagate_from(int mod) {
        q_head = q_tail = 0;
        current_stamp++;
        enqueue(mod);
        return drain_queue();
    }

    private void enqueue(int mod) {
        if (in_queue_stamp[mod] != current_stamp) {
            in_queue_stamp[mod] = current_stamp;
            queue[q_tail] = mod;
            q_tail = (q_tail + 1) % queue.length;
        }
    }

    private boolean drain_queue() {
        while (q_head != q_tail) {
            int mod = queue[q_head];
            q_head = (q_head + 1) % queue.length;
            if (!process_mod(mod)) { return false; }
        }
        return true;
    }

    private boolean process_mod(int mod) {
        if (domain[mod] == 0) { return true; }
        for (CompiledRel r : rel_by_from.get(mod)) { if (!apply_rel(r)) { return false; } }
        for (CompiledRel r : rel_by_to.get(mod)) { if (!apply_rel(r)) { return false; } }
        return true;
    }

    private boolean apply_rel(CompiledRel r) {
        if (domain[r.from] == 0 || domain[r.to] == 0) { return true; }

        if (r.type == RelType.DEPENDS) {
            if ((domain[r.from] & r.from_mask) != 0 && (domain[r.to] & r.to_mask) == 0) {
                if (!change(r.from, domain[r.from] & ~r.from_mask)) { return false; }
            }
            if (from_must_satisfy(r)) {
                if (!change(r.to, domain[r.to] & r.to_mask)) { return false; }
            }
        }
        else if (r.type == RelType.BREAKS) {
            if (from_must_satisfy(r)) {
                if (!change(r.to, domain[r.to] & ~r.to_mask)) { return false; }
            }
            if (to_must_satisfy(r)) {
                if (!change(r.from, domain[r.from] & ~r.from_mask)) { return false; }
            }
        }
        return true;
    }

    private boolean from_must_satisfy(CompiledRel r) {
        long d = domain[r.from];
        if ((d & (1L << version_count[r.from])) != 0) { return false; }
        return (d & ~r.from_mask) == 0;
    }

    private boolean to_must_satisfy(CompiledRel r) {
        long d = domain[r.to];
        if ((d & (1L << version_count[r.to])) != 0) { return false; }
        return (d & ~r.to_mask) == 0;
    }

    private boolean change(int mod, long new_dom) {
        if (new_dom == domain[mod]) { return true; }
        if (new_dom == 0) { errors.add(build_empty_domain_message(mod)); }
        set_domain(mod, new_dom);
        update_lb_after_change(mod);
        enqueue(mod);
        if (new_dom == 0) { return false; }
        return true;
    }

    private void set_domain(int mod, long new_dom) {
        if (trail_top >= trail_mod.length) {
            trail_mod = Arrays.copyOf(trail_mod, trail_mod.length * 2);
            trail_old = Arrays.copyOf(trail_old, trail_old.length * 2);
        }
        trail_mod[trail_top] = mod;
        trail_old[trail_top] = domain[mod];
        trail_top++;
        domain[mod] = new_dom;
        domain_size[mod] = Long.bitCount(new_dom);
    }

    private static long lb_key(boolean is_rel, int idx) { return (is_rel ? (1L << 32) : 0L) | (idx & 0xFFFFFFFFL); }

    private void record_lb_change(boolean is_rel, int idx, long old_value) {
        if (lb_trail_top >= lb_trail_key.length) {
            int newLen = lb_trail_key.length * 2;
            lb_trail_key = Arrays.copyOf(lb_trail_key, newLen);
            lb_trail_old = Arrays.copyOf(lb_trail_old, newLen);
        }
        lb_trail_key[lb_trail_top] = lb_key(is_rel, idx);
        lb_trail_old[lb_trail_top] = old_value;
        lb_trail_top++;
    }

    private void undo_to(int domain_mark, int lb_mark) {
        while (lb_trail_top > lb_mark) {
            lb_trail_top--;
            long key = lb_trail_key[lb_trail_top];
            long old = lb_trail_old[lb_trail_top];
            if ((key >>> 32) != 0) {
                int idx = (int) key;
                current_lb += old - rel_lb_contrib[idx];
                rel_lb_contrib[idx] = old;
            } else {
                int idx = (int) key;
                current_lb += old - mod_lb_contrib[idx];
                mod_lb_contrib[idx] = old;
            }
        }
        while (trail_top > domain_mark) {
            trail_top--;
            int mod = trail_mod[trail_top];
            long old = trail_old[trail_top];
            domain[mod] = old;
            domain_size[mod] = Long.bitCount(old);
        }
    }

    private void recompute_lb() {
        long lb = 0;
        for (int i = 0; i < n_mods; i++) {
            long contrib = compute_mod_cost_lb(i);
            mod_lb_contrib[i] = contrib;
            lb += contrib;
        }
        for (CompiledRel r : all_rels) {
            long contrib = compute_rel_lb(r);
            rel_lb_contrib[r.idx] = contrib;
            lb += contrib;
        }
        current_lb = lb;
    }

    private void update_lb_after_change(int mod) {
        long old_mod_lb = mod_lb_contrib[mod];
        long new_mod_lb = compute_mod_cost_lb(mod);
        if (new_mod_lb != old_mod_lb) {
            record_lb_change(false, mod, old_mod_lb);
            mod_lb_contrib[mod] = new_mod_lb;
            current_lb += (new_mod_lb - old_mod_lb);
        }

        for (CompiledRel r : rel_by_from.get(mod)) { update_rel_lb(r); }
        for (CompiledRel r : rel_by_to.get(mod)) { update_rel_lb(r); }
    }

    private void update_rel_lb(CompiledRel r) {
        long new_contrib = compute_rel_lb(r);
        long old = rel_lb_contrib[r.idx];
        if (new_contrib != old) {
            record_lb_change(true, r.idx, old);
            rel_lb_contrib[r.idx] = new_contrib;
            current_lb += (new_contrib - old);
        }
    }

    private long compute_mod_cost_lb(int mod) {
        long d = domain[mod];
        if (d == 0) { return 0; }
        int vc = version_count[mod];
        long min = Long.MAX_VALUE;
        for (int j = 0; j < vc; j++) {
            if ((d & (1L << j)) != 0) {
                long c = version_costs[version_offset[mod] + j];
                if (c < min) { min = c; }
            }
        }
        if ((d & (1L << vc)) != 0) { if (min > 0) min = 0; }
        return min == Long.MAX_VALUE ? 0 : min;
    }

    private long compute_rel_lb(CompiledRel r) {
        if (r.type == RelType.CONFLICTS) {
            if (from_must_satisfy(r) && to_must_satisfy(r)) { return config.conflict_weight; }
        }
        else if (r.type == RelType.RECOMMENDS) {
            if (from_must_satisfy(r) && (domain[r.to] & r.to_mask) == 0) { return config.recommend_weight; }
        }
        return 0;
    }

    private void search() {
        if (timed_out) { return; }
        if (best_cost == 0) { return; }
        if (current_lb >= best_cost) { return; }
        if ((search_counter++ & 0x3F) == 0 && System.currentTimeMillis() > deadline) {
            timed_out = true;
            return;
        }

        int var = -1;
        int min_score = Integer.MAX_VALUE;
        for (int i = 0; i < n_mods; i++) {
            int sz = domain_size[i];
            if (sz <= 1) { continue; }
            int score = sz * 100 - mod_degree[i];
            if (score < min_score) {
                min_score = score;
                var = i;
            }
        }

        if (var == -1) {
            long cost = evaluate_cost();
            if (cost < best_cost) {
                best_cost = cost;
                best_domain = domain.clone();
            }
            return;
        }

        long d = domain[var];
        int vc = version_count[var];
        int ci = 0;
        int[] candidates = new int[domain_size[var]];
        for (int i = 0; i < vc; i++) { if ((d & (1L << i)) != 0) { candidates[ci++] = i; } }
        boolean can_skip = (d & (1L << vc)) != 0;

        long[] scores = new long[ci];
        for (int i = 0; i < ci; i++) { scores[i] = version_scores[var][candidates[i]]; }
        for (int i = 1; i < ci; i++) {
            long s = scores[i];
            int c = candidates[i];
            int j = i - 1;
            while (j >= 0 && scores[j] > s) {
                scores[j + 1] = scores[j];
                candidates[j + 1] = candidates[j];
                j--;
            }
            scores[j + 1] = s;
            candidates[j + 1] = c;
        }

        int saved_domain_mark = trail_top;
        int saved_lb_mark = lb_trail_top;

        for (int i = 0; i < ci; i++) {
            if (current_lb >= best_cost) { break; }

            set_domain(var, 1L << candidates[i]);
            if (propagate_from(var)) {
                search();
                if (timed_out) { break; }
            }
            undo_to(saved_domain_mark, saved_lb_mark);
        }

        if (!timed_out && can_skip && current_lb < best_cost) {
            set_domain(var, 1L << vc);
            if (propagate_from(var)) { search(); }
            undo_to(saved_domain_mark, saved_lb_mark);
        }
    }

    private long evaluate_cost() {
        long cost = 0;
        for (int i = 0; i < n_mods; i++) {
            for (CompiledRel r : rel_by_from.get(i)) {
                if (r.type != RelType.CONFLICTS && r.type != RelType.RECOMMENDS) { continue; }
                boolean from_active = (domain[r.from] & r.from_mask) != 0;
                if (!from_active) { continue; }
                boolean to_active = (domain[r.to] & r.to_mask) != 0;
                if (r.type == RelType.CONFLICTS) { if (to_active) cost += config.conflict_weight; }
                else { if (!to_active) cost += config.recommend_weight; }
            }
        }
        if (config.version_cost != null) {
            for (int i = 0; i < n_mods; i++) {
                long d = domain[i];
                for (int j = 0; j < version_count[i]; j++) {
                    if ((d & (1L << j)) != 0) { cost += version_costs[version_offset[i] + j]; }
                }
            }
        }
        return cost;
    }

    private Map<String, ReflowVersion> extract_selection(long[] dom) {
        Map<String, ReflowVersion> sel = new LinkedHashMap<>();
        for (int i = 0; i < n_mods; i++) {
            for (int j = 0; j < version_count[i]; j++) {
                if ((dom[i] & (1L << j)) != 0) { sel.put(mod_names.get(i), mod_versions.get(i).get(j)); }
            }
        }
        return sel;
    }

    private ReflowVersion extract_active_version(long[] dom, int mod, long mask) {
        for (int j = 0; j < version_count[mod]; j++) {
            if ((dom[mod] & (1L << j)) != 0 && (mask & (1L << j)) != 0) { return mod_versions.get(mod).get(j); }
        }
        return null;
    }

    private void evaluate_warnings(long[] dom, List<String> warnings) {
        for (int i = 0; i < n_mods; i++) {
            for (CompiledRel r : rel_by_from.get(i)) {
                if (r.type != RelType.CONFLICTS && r.type != RelType.RECOMMENDS) { continue; }
                boolean from_active = (dom[r.from] & r.from_mask) != 0;
                if (!from_active) { continue; }
                boolean to_active = (dom[r.to] & r.to_mask) != 0;
                ReflowVersion fromVer = extract_active_version(dom, r.from, r.from_mask);
                if (r.type == RelType.CONFLICTS) {
                    if (to_active) {
                        ReflowVersion toVer = extract_active_version(dom, r.to, r.to_mask);
                        warnings.add("Conflict: '" + mod_names.get(r.from) + "' version " + fromVer + " conflicts with '" + mod_names.get(r.to) + "' version " + toVer);
                    }
                }
                else {
                    if (!to_active) {
                        warnings.add("Recommendation not satisfied: '" + mod_names.get(r.from) +
                                    "' version " + fromVer + " recommends '" +
                                    mod_names.get(r.to) + "' " + format_range(r.to_range_desc));
                    }
                }
            }
        }
    }

    private static Collection<ModDependency> get_deps_by_kind(ModCandidateImpl c, ModDependency.Kind kind) {
        if (c == null) { return Collections.emptyList(); }
        Collection<ModDependency> all = c.getMetadata().getDependencies();
        if (all == null || all.isEmpty()) { return Collections.emptyList(); }
        List<ModDependency> result = new ArrayList<>();
        for (ModDependency d : all) { if (d != null && d.getKind() == kind) { result.add(d); } }
        return result;
    }

    private static Set<String> get_provides(ModCandidateImpl c) {
        if (c == null) { return Collections.emptySet(); }
        try {
            Collection<String> provides = c.getMetadata().getProvides();
            if (provides == null || provides.isEmpty()) { return Collections.emptySet(); }
            return new HashSet<>(provides);
        }
        catch (Exception e) { return Collections.emptySet(); }
    }

    private static boolean stronger(ModCandidateImpl a, ModCandidateImpl b) {
        int la = a.getMinNestLevel(), lb = b.getMinNestLevel();
        if (la != lb) { return la < lb; }
        try {
            int cmp = a.getVersion().compareTo(b.getVersion());
            return cmp >= 0;
        }
        catch (Exception e) { return true; }
    }

    private static void collect_candidate(ModCandidateImpl c,
                                          Map<String, List<ModCandidateImpl>> out,
                                          Set<ModCandidateImpl> seen) {
        if (c == null || !seen.add(c)) { return; }
        String id = c.getId();
        if (id != null) { out.computeIfAbsent(id, k -> new ArrayList<>()).add(c); }
        try {
            List<ModCandidateImpl> nested = (List<ModCandidateImpl>) c.getNestedMods();
            if (nested != null) {
                for (ModCandidateImpl nc : nested) { collect_candidate(nc, out, seen); }
            }
        }
        catch (Exception ignored) { /* getNestedMods may not be available in some versions. ignore */ }
    }

    private static final class AttemptResult {
        ModCandidateImpl api_candidate;
        ReflowVersion api_version;
        Map<String, Map<String, ModCandidateImpl>> filtered;
        SolveResult sr;
        long cost;
    }

    private String check_builtin_constraints(ModCandidateImpl c, Map<String, ReflowVersion> builtin_versions) {
        Version ver = c.getVersion();
        String from_id = c.getId();
        ReflowVersion from_ver = new ReflowVersion(ver.getFriendlyString());

        Collection<ModDependency> deps = get_deps_by_kind(c, ModDependency.Kind.DEPENDS);
        for (ModDependency d : deps) {
            if (d == null || d.getModId() == null) { continue; }
            String target = d.getModId();
            if (!builtin_versions.containsKey(target)) { continue; }
            Version target_version = parseVersion(builtin_versions.get(target).raw);
            if (target_version == null) { continue; }
            if (!isVersionInIntervals(target_version, d.getVersionIntervals())) {
                return "Mod '" + from_id + "' version " + from_ver + " requires '" + target + "' compatible with " + target_version.getFriendlyString();
            }
        }

        Collection<ModDependency> bks = get_deps_by_kind(c, ModDependency.Kind.BREAKS);
        for (ModDependency d : bks) {
            if (d == null || d.getModId() == null) { continue; }
            String target = d.getModId();
            if (!builtin_versions.containsKey(target)) { continue; }
            Version target_version = parseVersion(builtin_versions.get(target).raw);
            if (target_version == null) { continue; }
            if (isVersionInIntervals(target_version, d.getVersionIntervals())) {
                return "Mod '" + from_id + "' version " + from_ver + " breaks '" + target + "' version " + target_version.getFriendlyString();
            }
        }
        return null;
    }

    private Version parseVersion(String raw) {
        try {
            return Version.parse(raw);
        } catch (VersionParsingException e) {
            return null;
        }
    }

    private boolean isVersionInIntervals(Version version, List<? extends VersionInterval> intervals) {
        if (intervals == null || intervals.isEmpty()) {
            return true;
        }
        for (VersionInterval interval : intervals) {
            if (interval == null) { continue; }
            Version min = interval.getMin();
            Version max = interval.getMax();
            boolean minOk = true;
            boolean maxOk = true;

            if (min != null) {
                int cmp = version.compareTo(min);
                minOk = interval.isMinInclusive() ? cmp >= 0 : cmp > 0;
            }
            if (max != null) {
                int cmp = version.compareTo(max);
                maxOk = interval.isMaxInclusive() ? cmp <= 0 : cmp < 0;
            }
            if (minOk && maxOk) {
                return true;
            }
        }
        return false;
    }

    private Map<String, Map<String, ModCandidateImpl>> filter_by_api(Map<String, Map<String, ModCandidateImpl>> candidate_index,
                                                                    ModCandidateImpl api_candidate,
                                                                    ReflowVersion api_version,
                                                                    Set<String> api_aliases,
                                                                    Map<String, ReflowVersion> builtin_versions) {

        Set<String> api_provides = get_provides(api_candidate);

        Map<String, List<Range>> api_depends = new HashMap<>();
        Map<String, List<Range>> api_breaks = new HashMap<>();
        if (api_candidate != null) {
            Collection<ModDependency> deps = get_deps_by_kind(api_candidate, ModDependency.Kind.DEPENDS);
            for (ModDependency d : deps) {
                if (d == null || d.getModId() == null) { continue; }
                String target = d.getModId();
                if (builtin_versions.containsKey(target)) { continue; }
                if (api_aliases.contains(target)) { continue; }
                if (api_provides.contains(target)) { continue; }
                api_depends.computeIfAbsent(target, k -> new ArrayList<>()).add(multi_range(d.getVersionIntervals()));
            }
            Collection<ModDependency> bks = get_deps_by_kind(api_candidate, ModDependency.Kind.BREAKS);
            for (ModDependency d : bks) {
                if (d == null || d.getModId() == null) { continue; }
                String target = d.getModId();
                if (builtin_versions.containsKey(target)) { continue; }
                if (api_aliases.contains(target)) { continue; }
                if (api_provides.contains(target)) { continue; }
                api_breaks.computeIfAbsent(target, k -> new ArrayList<>()).add(multi_range(d.getVersionIntervals()));
            }
            for (String target : api_depends.keySet()) {
                if (!candidate_index.containsKey(target)) { return null; }
            }
        }

        Map<String, Map<String, ModCandidateImpl>> result = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, ModCandidateImpl>> e : candidate_index.entrySet()) {
            String mod_key = e.getKey();
            Map<String, ModCandidateImpl> ver_map = e.getValue();
            Map<String, ModCandidateImpl> new_ver_map = new HashMap<>();
            for (Map.Entry<String, ModCandidateImpl> ve : ver_map.entrySet()) {
                String friendly = ve.getKey();
                ModCandidateImpl c = ve.getValue();
                ReflowVersion cver = new ReflowVersion(friendly);

                boolean ok = true;

                Collection<ModDependency> deps = get_deps_by_kind(c, ModDependency.Kind.DEPENDS);
                for (ModDependency d : deps) {
                    if (d == null || d.getModId() == null) { continue; }
                    if (!api_aliases.contains(d.getModId())) { continue; }
                    if (api_version == null) { ok = false; break; }
                    Version av = parseVersion(api_version.raw);
                    if (av == null || !isVersionInIntervals(av, d.getVersionIntervals())) { ok = false; break; }
                }
                if (!ok) { continue; }

                Collection<ModDependency> bks = get_deps_by_kind(c, ModDependency.Kind.BREAKS);
                if (api_version != null) {
                    Version av = parseVersion(api_version.raw);
                    if (av != null) {
                        for (ModDependency d : bks) {
                            if (d == null || d.getModId() == null) { continue; }
                            String target = d.getModId();
                            if (api_provides.contains(target)) { ok = false; break; }
                            if (!api_aliases.contains(target)) { continue; }
                            if (isVersionInIntervals(av, d.getVersionIntervals())) { ok = false; break; }
                        }
                    }
                }
                if (!ok) { continue; }

                List<Range> dep_ranges = api_depends.get(mod_key);
                if (dep_ranges != null) {
                    boolean satisfied = false;
                    for (Range r : dep_ranges) {
                        if (r.contains(cver)) { satisfied = true; break; }
                    }
                    if (!satisfied) { ok = false; }
                }
                if (!ok) { continue; }

                List<Range> break_ranges = api_breaks.get(mod_key);
                if (break_ranges != null) {
                    for (Range r : break_ranges) {
                        if (r.contains(cver)) { ok = false; break; }
                    }
                }
                if (!ok) { continue; }

                new_ver_map.put(friendly, c);
            }
            if (new_ver_map.isEmpty()) { return null; }
            result.put(mod_key, new_ver_map);
        }
        return result;
    }

    private AttemptResult attempt_solve(Map<String, Map<String, ModCandidateImpl>> filtered,
                                        Map<String, ReflowVersion> builtin_versions,
                                        Set<String> api_aliases,
                                        ModCandidateImpl api_candidate,
                                        ReflowVersion api_version,
                                        List<String> errors) {

        if (filtered.isEmpty()) {
            errors.add("No mods to solve after filtering");
            return null;
        }

        final Set<String> api_provides = get_provides(api_candidate);

        Map<String, Set<String>> provided_by_mod_keys = new HashMap<>();
        for (Map.Entry<String, Map<String, ModCandidateImpl>> e : filtered.entrySet()) {
            String mod_key = e.getKey();
            for (ModCandidateImpl c : e.getValue().values()) {
                for (String id : get_provides(c)) {
                    provided_by_mod_keys.computeIfAbsent(id, k -> new HashSet<>()).add(mod_key);
                }
            }
        }

        ReflowSolver inner = new ReflowSolver();
        for (Map.Entry<String, Map<String, ModCandidateImpl>> e : filtered.entrySet()) {
            List<ReflowVersion> vers = new ArrayList<>();
            for (String friendly : e.getValue().keySet()) { vers.add(new ReflowVersion(friendly)); }
            inner.register_mod(e.getKey(), vers);
        }

        Set<String> mod_ids = filtered.keySet();
        List<String> external_warnings = new ArrayList<>();

        for (Map.Entry<String, Map<String, ModCandidateImpl>> e : filtered.entrySet()) {
            String mod_key = e.getKey();
            for (ModCandidateImpl c : e.getValue().values()) {
                String from_id = c.getId();
                Version ver = c.getVersion();
                ReflowVersion from_ver = new ReflowVersion(ver.getFriendlyString());
                Range from_range = Range.exactly(from_ver);

                Collection<ModDependency> deps = get_deps_by_kind(c, ModDependency.Kind.DEPENDS);
                for (ModDependency d : deps) {
                    if (d == null || d.getModId() == null) { continue; }
                    String target = d.getModId();
                    if (builtin_versions.containsKey(target)) { continue; }
                    if (api_aliases.contains(target)) { continue; }
                    if (api_provides.contains(target)) { continue; }

                    if (mod_ids.contains(target)) {
                        inner.depends(from_id, from_range, target, multi_range(d.getVersionIntervals()));
                    } else if (provided_by_mod_keys.containsKey(target)) {
                        Set<String> providers = provided_by_mod_keys.get(target);
                        boolean found = false;
                        for (String provider : providers) {
                            if (mod_ids.contains(provider)) {
                                inner.depends(from_id, from_range, provider, Range.ALL);
                                found = true;
                            }
                        }
                        if (!found) {
                            errors.add("Mod '" + from_id + "' version " + from_ver
                                    + " requires '" + target
                                    + "', which is provided by mod(s) but none are available");
                            return null;
                        }
                    } else {
                        String fromDesc = "'" + from_id + "' version " + from_ver;
                        String targetDesc = "'" + target + "'";
                        errors.add(fromDesc + " requires " + targetDesc + " "
                                + format_range(multi_range(d.getVersionIntervals()).desc)
                                + ", but no candidate for " + targetDesc + " is available");
                        return null;
                    }
                }

                Collection<ModDependency> bks = get_deps_by_kind(c, ModDependency.Kind.BREAKS);
                for (ModDependency d : bks) {
                    if (d == null || d.getModId() == null) { continue; }
                    String target = d.getModId();
                    if (builtin_versions.containsKey(target)) { continue; }
                    if (api_aliases.contains(target)) { continue; }
                    if (api_provides.contains(target)) {
                        errors.add("Mod '" + from_id + "' version " + from_ver
                                + " breaks '" + target + "', which is provided by the API");
                        return null;
                    }
                    if (mod_ids.contains(target)) {
                        inner.breaks(from_id, from_range, target, multi_range(d.getVersionIntervals()));
                    } else if (provided_by_mod_keys.containsKey(target)) {
                        for (String provider : provided_by_mod_keys.get(target)) {
                            if (mod_ids.contains(provider)) {
                                inner.breaks(from_id, from_range, provider, Range.ALL);
                            }
                        }
                    }
                }

                Collection<ModDependency> cfs = get_deps_by_kind(c, ModDependency.Kind.CONFLICTS);
                for (ModDependency d : cfs) {
                    if (d == null || d.getModId() == null) { continue; }
                    String target = d.getModId();
                    if (builtin_versions.containsKey(target)) { continue; }
                    if (api_aliases.contains(target)) { continue; }
                    if (api_provides.contains(target)) { continue; }
                    if (mod_ids.contains(target)) {
                        inner.conflicts(from_id, from_range, target, multi_range(d.getVersionIntervals()));
                    } else if (provided_by_mod_keys.containsKey(target)) {
                        for (String provider : provided_by_mod_keys.get(target)) {
                            if (mod_ids.contains(provider)) {
                                inner.conflicts(from_id, from_range, provider, Range.ALL);
                            }
                        }
                    }
                }

                Collection<ModDependency> recs = get_deps_by_kind(c, ModDependency.Kind.RECOMMENDS);
                for (ModDependency d : recs) {
                    if (d == null || d.getModId() == null) { continue; }
                    String target = d.getModId();
                    if (builtin_versions.containsKey(target)) { continue; }
                    if (api_aliases.contains(target)) { continue; }
                    if (api_provides.contains(target)) { continue; }
                    if (mod_ids.contains(target)) {
                        inner.recommends(from_id, from_range, target, multi_range(d.getVersionIntervals()));
                    } else if (provided_by_mod_keys.containsKey(target)) {
                        for (String provider : provided_by_mod_keys.get(target)) {
                            if (mod_ids.contains(provider)) {
                                inner.recommends(from_id, from_range, provider, Range.ALL);
                            }
                        }
                    } else {
                        external_warnings.add("Mod '" + from_id + "' version " + from_ver
                                + " recommends '" + target + "' "
                                + format_range(multi_range(d.getVersionIntervals()).desc)
                                + ", but no candidate for it is available");
                    }
                }
            }
        }

        SolveConfig cfg = new SolveConfig();
        cfg.root_mods.addAll(mod_ids);
        cfg.timeout_ms = 30000;
        cfg.conflict_weight = 10;
        cfg.recommend_weight = 1;

        SolveResult sr = inner.solve(cfg);
        if (sr.status == SolveStatus.INFEASIBLE) {
            errors.addAll(sr.errors);
            return null;
        }
        if (sr.selection == null) {
            errors.add("ReflowSolver returned no selection (status=" + sr.status + ")");
            return null;
        }

        sr.warnings.addAll(external_warnings);

        AttemptResult ar = new AttemptResult();
        ar.api_candidate = api_candidate;
        ar.api_version = api_version;
        ar.filtered = filtered;
        ar.sr = sr;
        ar.cost = sr.cost;
        return ar;
    }

    public boolean solve(ConcurrentHashMap<String, ConcurrentLinkedQueue<ModCandidateImpl>> mods,
                        ConcurrentHashMap<String, ModCandidateImpl> result,
                        List<ModCandidateImpl> selected_list,
                        BlockingQueue<Throwable> error_queue) {
        if (result == null) {
            String error_msg = "Mod resolution failed: result or selected_list was null";
            ModResolutionException e = new ModResolutionException(error_msg);
            ReflowInit.proxy_log(ReflowInit.LogLevel.ERROR, error_msg);
            error_queue.offer(e);
            Setup.wakeup("main");
            return false;
        }
        result.clear();
        selected_list.clear();
        if (mods == null || mods.isEmpty()) {
            String error_msg = "Mod resolution failed: no mod candidates were provided";
            ModResolutionException e = new ModResolutionException(error_msg);
            ReflowInit.proxy_log(ReflowInit.LogLevel.ERROR, error_msg);
            error_queue.offer(e);
            Setup.wakeup("main");
            return false;
        }

        Map<String, ReflowVersion> builtin_versions = new HashMap<>();
        builtin_versions.put("reflow", new ReflowVersion(String.valueOf(ReflowInit.version)));
        builtin_versions.put("fabricloader", new ReflowVersion(FabricLoaderImpl.VERSION));
        builtin_versions.put("minecraft", new ReflowVersion(String.valueOf(ReflowInit.game_version)));
        builtin_versions.put("java", new ReflowVersion(String.valueOf(ReflowInit.java_version)));

        String api_id = null;
        if (mods.containsKey("fabric-api")) { api_id = "fabric-api"; }
        else if (mods.containsKey("fabric")) { api_id = "fabric"; }
        Set<String> api_aliases = new HashSet<>();
        api_aliases.add("fabric-api");
        api_aliases.add("fabric");

        Map<String, List<ModCandidateImpl>> all_candidates_by_id = new LinkedHashMap<>();
        Set<ModCandidateImpl> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (ConcurrentLinkedQueue<ModCandidateImpl> q : mods.values()) {
            if (q == null) continue;
            for (ModCandidateImpl c : q) {
                collect_candidate(c, all_candidates_by_id, seen);
            }
        }

        Map<String, ModCandidateImpl> api_ver_map = new HashMap<>();
        Map<String, Map<String, ModCandidateImpl>> candidate_index = new LinkedHashMap<>();

        for (Map.Entry<String, List<ModCandidateImpl>> e : all_candidates_by_id.entrySet()) {
            String id = e.getKey();
            if (id == null) continue;
            if (builtin_versions.containsKey(id)) continue;

            boolean is_api = api_aliases.contains(id);
            Map<String, ModCandidateImpl> ver_map = new HashMap<>();
            List<String> builtin_errors = new ArrayList<>();

            for (ModCandidateImpl c : e.getValue()) {
                Version ver = c.getVersion();
                if (ver == null) {
                    String error_msg = "Mod resolution failed: missing version metadata for a candidate of mod '" + id + "'";
                    ModResolutionException ex = new ModResolutionException(error_msg);
                    ReflowInit.proxy_log(ReflowInit.LogLevel.ERROR, error_msg);
                    error_queue.offer(ex);
                    Setup.wakeup("main");
                    return false;
                }
                String friendly = ver.getFriendlyString();
                if (friendly == null || friendly.isEmpty()) {
                    String error_msg = "Mod resolution failed: empty version string for a candidate of mod '" + id + "'";
                    ModResolutionException ex = new ModResolutionException(error_msg);
                    ReflowInit.proxy_log(ReflowInit.LogLevel.ERROR, error_msg);
                    error_queue.offer(ex);
                    Setup.wakeup("main");
                    return false;
                }
                if (ver_map.containsKey(friendly)) {
                    ModCandidateImpl existing = ver_map.get(friendly);
                    if (existing != null && existing.getMinNestLevel() <= c.getMinNestLevel()) { continue; }
                }

                String builtin_err = check_builtin_constraints(c, builtin_versions);
                if (builtin_err != null) {
                    builtin_errors.add(builtin_err);
                    continue;
                }
                ver_map.put(friendly, c);
            }

            if (ver_map.isEmpty()) {
                StringBuilder sb = new StringBuilder("Mod resolution failed: no versions available for mod '" + id + "'");
                if (!builtin_errors.isEmpty()) {
                    sb.append(" after builtin constraint check. Details:");
                    for (String err : builtin_errors) { sb.append("\n  - ").append(err); }
                }
                String error_msg = sb.toString();
                ModResolutionException ex = new ModResolutionException(error_msg);
                ReflowInit.proxy_log(ReflowInit.LogLevel.ERROR, error_msg);
                error_queue.offer(ex);
                Setup.wakeup("main");
                return false;
            }

            if (is_api) {
                api_ver_map.putAll(ver_map);
                if (api_id == null) api_id = id;
            } else {
                candidate_index.put(id, ver_map);
            }
        }

        AttemptResult best = null;
        List<String> last_errors = new ArrayList<>();

        if (!api_ver_map.isEmpty()) {
            for (Map.Entry<String, ModCandidateImpl> api_entry : api_ver_map.entrySet()) {
                String api_friendly = api_entry.getKey();
                ModCandidateImpl api_c = api_entry.getValue();
                ReflowVersion api_ver = new ReflowVersion(api_friendly);
                List<String> attempt_errors = new ArrayList<>();
                Map<String, Map<String, ModCandidateImpl>> filtered =
                        filter_by_api(candidate_index, api_c, api_ver, api_aliases, builtin_versions);
                if (filtered == null) {
                    attempt_errors.add("API version " + api_ver + " is incompatible with mod constraints");
                    last_errors = attempt_errors;
                    continue;
                }
                AttemptResult ar = attempt_solve(filtered, builtin_versions, api_aliases, api_c, api_ver, attempt_errors);
                if (ar == null) {
                    last_errors = attempt_errors;
                    continue;
                }
                if (best == null || ar.cost < best.cost) { best = ar; }
            }
        } else {
            List<String> attempt_errors = new ArrayList<>();
            Map<String, Map<String, ModCandidateImpl>> filtered =
                    filter_by_api(candidate_index, null, null, api_aliases, builtin_versions);
            if (filtered != null) {
                AttemptResult ar = attempt_solve(filtered, builtin_versions, api_aliases, null, null, attempt_errors);
                if (ar != null) { best = ar; }
                else { last_errors = attempt_errors; }
            } else {
                last_errors.add("No API available but mods require it");
            }
        }

        if (best == null) {
            StringBuilder sb = new StringBuilder("Mod resolution failed: no combination of mod versions satisfies all requirements.");
            if (!last_errors.isEmpty()) {
                sb.append(" Details:");
                for (String err : last_errors) { sb.append("\n  - ").append(err); }
            }
            String error_msg = sb.toString();
            ModResolutionException e = new ModResolutionException(error_msg);
            ReflowInit.proxy_log(ReflowInit.LogLevel.ERROR, error_msg);
            error_queue.offer(e);
            Setup.wakeup("main");
            return false;
        }

        List<ModCandidateImpl> chosen = new ArrayList<>();
        for (Map.Entry<String, ReflowVersion> e : best.sr.selection.entrySet()) {
            Map<String, ModCandidateImpl> ver_map = best.filtered.get(e.getKey());
            if (ver_map == null) continue;
            ModCandidateImpl c = ver_map.get(e.getValue().raw);
            if (c != null) { chosen.add(c); }
        }
        if (best.api_candidate != null) { chosen.add(best.api_candidate); }

        List<ModCandidateImpl> kept = new ArrayList<>();
        for (ModCandidateImpl x : chosen) {
            ModCandidateImpl provider = null;
            for (ModCandidateImpl y : chosen) {
                if (y == x || y.getId() == null) { continue; }
                if (get_provides(y).contains(x.getId()) && stronger(y, x)) { provider = y; break; }
            }
            if (provider == null) { kept.add(x); }
            else { ReflowInit.proxy_log(ReflowInit.LogLevel.INFO, "Skipping '" + x.getId() + " " + x.getVersion() + "' (provided by '" + provider.getId() + " " + provider.getVersion() + "')"); }
        }

        for (ModCandidateImpl c : kept) {
            result.put(c.getId(), c);
            selected_list.add(c);
        }
        if (result.isEmpty()) {
            String error_msg = "Mod resolution failed: solver produced a selection of " + best.sr.selection.size() + " mod(s) but none could be mapped back to candidates";
            ModResolutionException e = new ModResolutionException(error_msg);
            ReflowInit.proxy_log(ReflowInit.LogLevel.ERROR, error_msg);
            error_queue.offer(e);
            Setup.wakeup("main");
            return false;
        }
        return true;
    }

    private Range multi_range(List<? extends VersionInterval> intervals) {
        if (intervals == null || intervals.isEmpty()) { return Range.ALL; }

        List<InternalInterval> compiled = new ArrayList<>();
        for (VersionInterval vi : intervals) {
            if (vi == null) { continue; }
            InternalInterval ii = new InternalInterval();

            var min_ext = vi.getMin();
            if (min_ext != null) {
                String mf = min_ext.getFriendlyString();
                if (mf != null) { ii.min = new ReflowVersion(mf); }
            }
            var max_ext = vi.getMax();
            if (max_ext != null) {
                String mf = max_ext.getFriendlyString();
                if (mf != null) { ii.max = new ReflowVersion(mf); }
            }
            ii.min_inc = vi.isMinInclusive();
            ii.max_inc = vi.isMaxInclusive();
            compiled.add(ii);
        }
        if (compiled.isEmpty()) { return Range.ALL; }

        return new Range(v -> {
            for (InternalInterval ii : compiled) { if (ii.contains(v)) { return true; } }
            return false;
        }, "multi(" + compiled.size() + ")");
    }

    private static final class InternalInterval {
        ReflowVersion min, max;
        boolean min_inc, max_inc;
        boolean contains(ReflowVersion v) {
            if (min != null) {
                int c = v.compareTo(min);
                if (c < 0 || (c == 0 && !min_inc)) { return false; }
            }
            if (max != null) {
                int c = v.compareTo(max);
                if (c > 0 || (c == 0 && !max_inc)) { return false; }
            }
            return true;
        }
    }
}