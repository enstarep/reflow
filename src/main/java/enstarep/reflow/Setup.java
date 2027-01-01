package enstarep.reflow;

import net.bytebuddy.asm.Advice;

import net.fabricmc.loader.api.LanguageAdapter;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.metadata.ModMetadata;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.ModContainerImpl;
import net.fabricmc.loader.impl.discovery.ModCandidateImpl;
import net.fabricmc.loader.impl.discovery.ModResolutionException;
import net.fabricmc.loader.impl.discovery.RuntimeModRemapper;
import net.fabricmc.loader.impl.entrypoint.EntrypointStorage;
import net.fabricmc.loader.impl.game.GameProvider;
import net.fabricmc.loader.impl.launch.FabricLauncherBase;
import net.fabricmc.loader.impl.launch.MappingConfiguration;
import net.fabricmc.loader.impl.launch.knot.Knot;
import net.fabricmc.loader.impl.metadata.BuiltinModMetadata;
import net.fabricmc.loader.impl.metadata.ContactInformationImpl;
import net.fabricmc.loader.impl.metadata.EntrypointMetadata;
import net.fabricmc.loader.impl.metadata.LoaderModMetadata;
import net.fabricmc.loader.impl.metadata.ModMetadataParser;
import net.fabricmc.loader.impl.metadata.NestedJarEntry;
import net.fabricmc.loader.impl.metadata.ParseMetadataException;
import net.fabricmc.loader.impl.util.DefaultLanguageAdapter;
import net.fabricmc.loader.impl.util.SystemProperties;
import net.fabricmc.loader.impl.util.log.Log;
import net.fabricmc.loader.impl.util.log.LogCategory;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.text.MessageFormat;
import java.util.*;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BiFunction;
import java.util.function.UnaryOperator;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import java.util.zip.*;

public class Setup{

    private static CountDownLatch finder_latch = new CountDownLatch(EntryPoint.paths.size() + 1);

    private static CountDownLatch parser_latch = new CountDownLatch(3);

    private static CountDownLatch runner_latch = new CountDownLatch(3);

    private static final AtomicBoolean frozen = new AtomicBoolean(false);

    private static final AtomicBoolean finish_parsing = new AtomicBoolean(false);

    private static final AtomicBoolean finish_solving = new AtomicBoolean(false);

    private static final AtomicBoolean finish_adding_classpath = new AtomicBoolean(false);

    private static final AtomicBoolean finish_setting_adapter = new AtomicBoolean(false);

    private static final AtomicBoolean finish_setting_entrypoint = new AtomicBoolean(false);

    private static final AtomicBoolean finish_filling_classpath = new AtomicBoolean(false);

    private static BlockingQueue<Throwable> errors = new LinkedBlockingQueue<>();

    private static final ConcurrentLinkedDeque<Path> unparsed_mods = new ConcurrentLinkedDeque<>();

    private static final ConcurrentHashMap<String, ConcurrentLinkedQueue<ModCandidateImpl>> unsolved_mods = new ConcurrentHashMap<>();

    private static final ConcurrentLinkedDeque<ModContainerImpl> classpath_deque = new ConcurrentLinkedDeque<>();

    private static final ConcurrentLinkedDeque<ModContainerImpl> adapter_deque = new ConcurrentLinkedDeque<>();

    private static final ConcurrentLinkedDeque<ModContainerImpl> entrypoint_deque = new ConcurrentLinkedDeque<>();

    private static final ConcurrentLinkedDeque<ModContainerImpl> final_deque = new ConcurrentLinkedDeque<>();

    private static final ConcurrentHashMap<String, Thread> threads = new ConcurrentHashMap<>();

    static final ConcurrentHashMap<String, ModCandidateImpl> candidate_map = new ConcurrentHashMap<>();

    static final List<ModCandidateImpl> candidate_list = new ArrayList<>();

    static final List<ModContainerImpl> container_list = new ArrayList<>();

    static final ConcurrentHashMap<String, ModContainerImpl> container_map = new ConcurrentHashMap<>();

    static final Map<String, LanguageAdapter> adapters = new HashMap<>();

    private static volatile Path nested_output_dir;

    private static EntrypointStorage entrypoint_storage;

    private static enum ThreadType{ FINDERS, PARSERS, RUNNERS }

    static final void wakeup(String name){
        Thread t = threads.get(name);
        if (t != null){ LockSupport.unpark(t); }
        // ignore if not exist 
    }

    private static final void wakeup(ThreadType type){
        if (type == ThreadType.FINDERS){ threads.forEach((k, v) -> { if (k != null && k.startsWith("finder-")) { LockSupport.unpark(v); } }); }
        else if (type == ThreadType.PARSERS){ threads.forEach((k, v) -> { if (k != null && k.startsWith("parser-")) { LockSupport.unpark(v); } }); }
        else if (type == ThreadType.RUNNERS){ threads.forEach((k, v) -> { if (k != null && k.startsWith("runner-")) { LockSupport.unpark(v); } }); }
        else {} // ignore it
    }

    private static class Finder{

        public class FinderRunnable implements Runnable{

            private final Path path;

            private static boolean has_zip_magic(Path p) throws IOException {
                byte[] m = new byte[4];
                try (InputStream in = Files.newInputStream(p)) { if (in.readNBytes(m, 0, 4) < 4) { return false; } }
                return m[0] == 'P' && m[1] == 'K' && ((m[2] == 3 && m[3] == 4) || (m[2] == 5 && m[3] == 6) || (m[2] == 7 && m[3] == 8));
            }

            public static boolean is_possible_target(Path p) {
                try {
                    if (p == null || !has_zip_magic(p)) {
                        ReflowInit.proxy_log(ReflowInit.LogLevel.DEBUG, "Reject (not zip): " + p);
                        return false;
                    }

                    try (ZipFile zip = new ZipFile(p.toFile())) {
                        ZipEntry manifest = zip.getEntry("META-INF/MANIFEST.MF");
                        ZipEntry fabric_metadata = zip.getEntry("fabric.mod.json");
                        ZipEntry loader_class = zip.getEntry("net/fabricmc/loader/api/FabricLoader.class");
                        ZipEntry reflow_version = zip.getEntry("reflow_version.json");
                        // actually, MANIFEST.MF is optional (Fabric's own discoverer only requires fabric.mod.json
                        boolean ok = (reflow_version == null || reflow_version.isDirectory())
                                && (loader_class == null || loader_class.isDirectory())
                                && (fabric_metadata != null && !fabric_metadata.isDirectory());
                        if (!ok) {
                            ReflowInit.proxy_log(ReflowInit.LogLevel.DEBUG,
                                "Reject: manifest=" + (manifest != null) +
                                " fabric.mod.json=" + (fabric_metadata != null) +
                                " loader_class=" + (loader_class != null) +
                                " reflow_version=" + (reflow_version != null) +
                                " path=" + p);
                        }
                        return ok;
                    }
                }
                catch (IOException | IllegalArgumentException e) {
                    String error_msg = MessageFormat.format("An error occurred in thread {0}: {1} during checking whether the following target is a valid mod: {2}", Thread.currentThread().getName(), e.getClass().getSimpleName(), p.toString());
                    ReflowInit.proxy_log(ReflowInit.LogLevel.ERROR, error_msg, e);
                    errors.offer(new ModResolutionException(error_msg));
                    wakeup("main");

                    return false;
                }
            }

            private FinderRunnable(Path path){ this.path = path; }

            @Override
            public void run(){
                try (Stream<Path> stream = Files.list(path)) { stream.filter(Files::isRegularFile)
                                                                .filter(FinderRunnable::is_possible_target)
                                                                .forEach(p -> { ReflowInit.proxy_log(ReflowInit.LogLevel.DEBUG, "Found possible target: " + p.toString());
                                                                                unparsed_mods.offerLast(p);
                                                                                wakeup(Setup.ThreadType.PARSERS); }); }
                catch (IOException e) {
                    String error_msg = MessageFormat.format("An error occurred in thread {0}: {1} during finding in the following directory: {2}", Thread.currentThread().getName(), e.getClass().getSimpleName(), path.toString());
                    ReflowInit.proxy_log(ReflowInit.LogLevel.ERROR, error_msg, e);
                    errors.offer(new ModResolutionException(error_msg));
                    wakeup("main");
                }
                finally {
                    wakeup(Setup.ThreadType.PARSERS);
                    finder_latch.countDown();
                    threads.remove(Thread.currentThread().getName());
                }
            }
        }

        private final FinderRunnable run;
        private final Thread thread;

        private Finder(Path path, String name){
            run = new FinderRunnable(path);
            thread = new Thread(run, name);
            thread.start();
            threads.put(name, thread);
        }
    }

    private static class ClasspathFinder{
        private class ClasspathFinderRunnable implements Runnable{
            @Override
            public void run(){
                String cp = System.getProperty("java.class.path", "");
                for (String s : cp.split(File.pathSeparator)) {
                    if (s.isBlank() || s.contains("*")) { continue; }
                    Path p;
                    try { p = Path.of(s).toAbsolutePath().normalize(); }
                    catch (InvalidPathException e) {
                        ReflowInit.proxy_log(ReflowInit.LogLevel.WARN, "Skipping invalid classpath entry: " + s);
                        continue;
                    }
                    // directories (dev environment) are not scanned. only jars are candidates here
                    if (Files.isDirectory(p)) {
                        ReflowInit.proxy_log(ReflowInit.LogLevel.DEBUG, "Skip classpath directory: " + p);
                        continue;
                    }
                    if (Finder.FinderRunnable.is_possible_target(p)) {
                        ReflowInit.proxy_log(ReflowInit.LogLevel.DEBUG, "Found possible target: " + p.toString());
                        unparsed_mods.offerLast(p);
                        wakeup(Setup.ThreadType.PARSERS);
                    }
                }
                wakeup(Setup.ThreadType.PARSERS);
                finder_latch.countDown();
                threads.remove(Thread.currentThread().getName());
            }
        }

        private final ClasspathFinderRunnable run;
        private final Thread thread;

        private ClasspathFinder(){
            String name = "finder-0-classpath";
            run = new ClasspathFinderRunnable();
            thread = new Thread(run, name);
            thread.start();
            threads.put(name, thread);
        }
    }

    private static class Parser{

        private static void link_parent(ModCandidateImpl child, ModCandidateImpl parent){
            if (child == null || parent == null) { return; }
            try { ReflowInit.mci_add_parent.invoke(child, parent); }
            catch (Exception e){
                String error_msg = "Failed to invoke ModCandidateImpl.addParent for '" + child.getId() + "'";
                ReflowInit.proxy_log(ReflowInit.LogLevel.ERROR, error_msg, e);
                errors.offer(new ModResolutionException(error_msg));
                wakeup("main");
            }
        }

        private class ParserRunnable implements Runnable{
            private static long hash_nested(ZipEntry entry){
                if (entry.getSize() < 0 || entry.getCrc() < 0) { throw new IllegalArgumentException("uninitialized entry: " + entry); }
                return entry.getCrc() << 32 | entry.getSize();
            }

            private static Path extract_nested(String local_path, long hash, ZipFile parent, ZipEntry entry) throws IOException {
                Path dir = nested_output_dir;
                if (dir == null) { throw new IOException("nested output directory is not set"); }
                String file_name = local_path.substring(local_path.lastIndexOf('/') + 1);
                Path target = dir.resolve("nested-" + Long.toHexString(hash) + "-" + file_name);

                if (Files.exists(target) && Files.size(target) == entry.getSize()) { return target; }

                Files.createDirectories(dir);
                Path tmp = Files.createTempFile(dir, "nested-", ".tmp");
                try {
                    try (InputStream is = parent.getInputStream(entry)) { Files.copy(is, tmp, StandardCopyOption.REPLACE_EXISTING); }
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
                finally { Files.deleteIfExists(tmp); }
                return target;
            }

            private LoaderModMetadata parse_metadata(Path path){
                LoaderModMetadata metadata;
                try (ZipFile zf = new ZipFile(path.toFile())){
                    ZipEntry entry = zf.getEntry("fabric.mod.json");
                    if (entry == null || entry.isDirectory()) {
                        String error_msg = "Failed to find fabric.mod.json in " + path.toString();
                        ReflowInit.proxy_log(ReflowInit.LogLevel.ERROR, error_msg);
                        errors.offer(new ParseMetadataException(error_msg));
                        wakeup("main");
                    }
                    try (InputStream is = zf.getInputStream(entry)){
                        metadata = ModMetadataParser.parseMetadata(
                        is,
                        path.toString(),
                        Collections.emptyList(),
                        ReflowInit.version_overrides,
                        ReflowInit.dependency_overrides,
                        FabricLauncherBase.getLauncher().isDevelopment());
                    }
                }
                catch (ParseMetadataException | IOException e){
                    String error_msg = MessageFormat.format("An error occurred in thread {0}: {1} during parsing mod metadata: {2}", Thread.currentThread().getName(), e.getClass().getSimpleName(), path.toString());
                    ReflowInit.proxy_log(ReflowInit.LogLevel.ERROR, error_msg, e);
                    errors.offer(new ModResolutionException(error_msg));
                    wakeup("main");
                    return null;
                }
                return metadata;
            }

            private List<ModCandidateImpl> parse_nested(Collection<NestedJarEntry> nested_mods, ZipFile parent) {

                List<ModCandidateImpl> result = new ArrayList<>();

                for (NestedJarEntry nested : nested_mods) {
                    String local_path = nested.getFile();
                    ZipEntry entry = parent.getEntry(local_path);
                    if (entry == null || entry.isDirectory() || !local_path.endsWith(".jar")) { continue; }

                    long hash = hash_nested(entry);

                    Path tmp = null; // parse_metadata will catch and rethrow the error
                    try {
                        tmp = extract_nested(local_path, hash, parent, entry);
                    }
                    catch (IOException e) {
                        String error_msg = "Failed to extract nested jar '" + local_path + "' in thread '" + Thread.currentThread().getName() + "'";
                        ReflowInit.proxy_log(ReflowInit.LogLevel.ERROR, error_msg, e);
                        errors.offer(new ModResolutionException(error_msg));
                        wakeup("main");
                    }

                    LoaderModMetadata metadata = parse_metadata(tmp);
                    if (metadata == null) {
                        try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
                        return List.of();
                    }

                    Collection<NestedJarEntry> grand = metadata.getJars();
                    List<ModCandidateImpl> children = null;
                    if (grand == null || grand.isEmpty()) { children = Collections.emptyList(); }
                    else {
                        try (ZipFile child = new ZipFile(tmp.toFile())) { children = parse_nested(grand, child); }
                        catch (IOException e) {
                            String error_msg = "Failed to cast tmp file to ZipFile in thread '" + Thread.currentThread().getName() + "'";
                            ReflowInit.proxy_log(ReflowInit.LogLevel.ERROR, error_msg, e);
                            errors.offer(new ModResolutionException(error_msg));
                            wakeup("main");
                        }
                    }
                    try{
                        ModCandidateImpl c = (ModCandidateImpl) ReflowInit.mci_create_nested.invoke(null, local_path, hash, metadata, FabricLauncherBase.getLauncher().isDevelopment(), children);
                        for (ModCandidateImpl child : children) { link_parent(child, c); }
                        if (tmp != null) { c.setPaths(Collections.singletonList(tmp)); }
                        result.add(c);
                        unsolved_mods.computeIfAbsent(metadata.getId(), k -> new ConcurrentLinkedQueue<>()).offer(c);
                    }
                    catch (Exception e){
                        String error_msg = "Failed to invoke ModCandidateImpl.createNested";
                        ReflowInit.proxy_log(ReflowInit.LogLevel.ERROR, error_msg, e);
                        errors.offer(new ModResolutionException(error_msg));
                        wakeup("main");
                    }
                }

                return result;
            }

            @Override
            public void run(){
                while (true) {
                    Path p = unparsed_mods.pollFirst();
                    if (p != null) {
                        ReflowInit.proxy_log(ReflowInit.LogLevel.DEBUG, "Parsing " + p.toString());
                        LoaderModMetadata metadata = parse_metadata(p);
                        if (metadata == null){ break; } // main will throw the error
                        if (metadata.getId().equals(ReflowInit.id)){ continue; }
                        Collection<NestedJarEntry> nested_mods = metadata.getJars();
                        ModCandidateImpl candidate;
                        if (nested_mods == null || nested_mods.isEmpty()){
                            try{ candidate = (ModCandidateImpl) ReflowInit.mci_create_plain.invoke(null, List.of(p), metadata, FabricLauncherBase.getLauncher().isDevelopment(), Collections.emptyList()); }
                            catch (Exception e){
                                candidate = null;
                                String error_msg = "Failed to invoke ModCandidateImpl.createPlain";
                                ReflowInit.proxy_log(ReflowInit.LogLevel.ERROR, error_msg, e);
                                errors.offer(new ModResolutionException(error_msg));
                                wakeup("main");
                            }
                        }
                        else{
                            try{
                                List<ModCandidateImpl> root_nested = parse_nested(nested_mods, new ZipFile(p.toFile()));
                                candidate = (ModCandidateImpl) ReflowInit.mci_create_plain.invoke(null, List.of(p), metadata, FabricLauncherBase.getLauncher().isDevelopment(), root_nested);
                            }
                            catch (Exception e){
                                candidate = null;
                                String error_msg = "Failed to invoke ModCandidateImpl.createPlain (or Failed to create ZipFile). Check the log for the specific error";
                                ReflowInit.proxy_log(ReflowInit.LogLevel.ERROR, error_msg, e);
                                errors.offer(new ModResolutionException(error_msg));
                                wakeup("main");
                            }
                        }
                        if (candidate != null){ for (ModCandidateImpl child : candidate.getNestedMods()) { link_parent(child, candidate); } }
                        unsolved_mods.computeIfAbsent(metadata.getId(), k -> new ConcurrentLinkedQueue<>()).offer(candidate);
                    }
                    else {
                        if (frozen.get()) {
                            if (unparsed_mods.peekFirst() == null) { break; }
                            continue;
                        }
                        LockSupport.park(this);
                    }
                }
                parser_latch.countDown();
                threads.remove(Thread.currentThread().getName());
                return;
            }
        }

        private final ParserRunnable run;
        private final Thread thread;

        private Parser(String name){
            run = new ParserRunnable();
            thread = new Thread(run, name);
            thread.start();
            threads.put(name, thread);
        }

    }

    private static class Solver{
        private class SolverRunnable implements Runnable{
            @Override
            public void run(){
                // if (use_fabric_solver)
                // there used to be this option here, or rather, it was considered
                // but we can't meet its parameter requirements, or it's just too hard to implement it

                while (!finish_parsing.get()) { LockSupport.park(this); }

                // we believe by now main thread has definitely noticed
                ReflowSolver solver = new ReflowSolver();
                if (!solver.solve(unsolved_mods, candidate_map, candidate_list, errors)){ ReflowInit.proxy_log(ReflowInit.LogLevel.ERROR, "Failed to solve mods"); }

                finish_solving.set(true);
                wakeup("main");
                threads.remove(Thread.currentThread().getName());
            }
        }

        private final SolverRunnable run;
        private final Thread thread;

        private Solver(String name){
            run = new SolverRunnable();
            thread = new Thread(run, name);
            thread.start();
            threads.put(name, thread);
        }
    }

    private static class Runner{

        private static final List<String> tasks = List.of("adapter", "classpath", "entrypoint");

        private class RunnerRunnable implements Runnable{

            private final String task;

            private RunnerRunnable(String task){ this.task = task; }

            private void add_classpath(ModContainerImpl mod){ if (!mod.getMetadata().getType().equals("builtin")) { for (Path path : mod.getCodeSourcePaths()) { FabricLauncherBase.getLauncher().addToClassPath(path); } } }

            private void set_adapter(ModContainerImpl mod){
                adapters.put("default", DefaultLanguageAdapter.INSTANCE);

                for (Map.Entry<String, String> la_entry : mod.getInfo().getLanguageAdapterDefinitions().entrySet()) {
                    if (adapters.containsKey(la_entry.getKey())) { throw new RuntimeException("Duplicate language adapter key: " + la_entry.getKey() + "! (" + la_entry.getValue() + ", " + adapters.get(la_entry.getKey()).getClass().getName() + ")"); }

                    try { adapters.put(la_entry.getKey(), (LanguageAdapter) Class.forName(la_entry.getValue(), true, FabricLauncherBase.getLauncher().getTargetClassLoader()).getDeclaredConstructor().newInstance()); }
                    catch (Exception e) { throw new RuntimeException("Failed to instantiate language adapter: " + la_entry.getKey(), e); }
                }
            }

            private void set_entrypoints(ModContainerImpl mod){
                try {
                    for (String in : mod.getInfo().getOldInitializers()) {
                        String adapter = mod.getInfo().getOldStyleLanguageAdapter();
                        entrypoint_storage.addDeprecated(mod, adapter, in);
                    }
                    for (String key : mod.getInfo().getEntrypointKeys()) { for (EntrypointMetadata in : mod.getInfo().getEntrypoints(key)) { entrypoint_storage.add(mod, key, in, adapters); } }
                }
                catch (Exception e) { throw new RuntimeException(String.format("Failed to setup mod %s (%s)", mod.getInfo().getName(), mod.getOrigin()), e); }
            }

            @Override
            public void run(){
                while (true){
                    if (task.equals("adapter")){
                        ModContainerImpl m = adapter_deque.pollFirst();
                        if (m != null){
                            set_adapter(m);
                            entrypoint_deque.offerLast(m);
                            wakeup("runner-entrypoint");
                        }
                        else {
                            if (finish_adding_classpath.get()) {
                                if (adapter_deque.peekFirst() == null) { break; }
                                continue;
                            }
                            LockSupport.park(this);
                        }
                    }
                    else if (task.equals("classpath")){
                        ModContainerImpl m = classpath_deque.pollFirst();
                        if (m != null){
                            add_classpath(m);
                            adapter_deque.offerLast(m);
                            wakeup("runner-adapter");
                        }
                        else {
                            // only really done once main says it has pushed every container
                            if (finish_filling_classpath.get()) {
                                if (classpath_deque.peekFirst() == null) { break; }
                                continue;
                            }
                            LockSupport.park(this);
                        }
                    }
                    else{
                        ModContainerImpl m = entrypoint_deque.pollFirst();
                        if (m != null){
                            set_entrypoints(m);
                            final_deque.offerLast(m);
                        }
                        else {
                            if (finish_setting_adapter.get()) {
                                if (entrypoint_deque.peekFirst() == null) { break; }
                                continue;
                            }
                            LockSupport.park(this);
                        }
                    }
                }
                if (task.equals("adapter")) {
                    finish_setting_adapter.set(true);
                    wakeup("runner-entrypoint");
                }
                else if (task.equals("classpath")) {
                    finish_adding_classpath.set(true);
                    wakeup("runner-adapter");
                }
                else{
                    finish_setting_entrypoint.set(true);
                    wakeup("main");
                }
                runner_latch.countDown();
                threads.remove(Thread.currentThread().getName());
            }
        }

        private final Map<String, RunnerRunnable> runners = new HashMap<>();

        private Runner(){
            for (String task : tasks){
                RunnerRunnable run = new RunnerRunnable(task);
                String name = "runner-" + task;
                Thread thread = new Thread(run, name);
                thread.start();
                threads.put(name, thread);
                runners.put(name, run);
            }
        }
    }

    private static void collect_builtin_candidate(){

        ModMetadata reflow_metadata = new BuiltinModMetadata.Builder(ReflowInit.id, ReflowInit.version)
                                                                    .setName(ReflowInit.name)
                                                                    .setDescription("A Fabric tool that optimizes mod loading")
                                                                    .addAuthor("enstarep", Map.of("email", "enstarep@rncyk.org"))
                                                                    .setContact(new ContactInformationImpl(Map.of("homepage", "https://rncyk.org/docs/reflow",
                                                                                                                "issues", "https://github.com/enstarep/reflow/issues",
                                                                                                                "sources",  "https://github.com/enstarep/reflow")))
                                                                    .addLicense("MIT")
                                                                    .build();

        ModMetadata fabric_metadata = new BuiltinModMetadata.Builder(FabricLoaderImpl.MOD_ID, FabricLoaderImpl.VERSION)
                                                                    .setName("Fabric Loader")
                                                                    .addAuthor("FabricMC", Map.of())
                                                                    .setContact(new ContactInformationImpl(Map.of("homepage", "https://fabricmc.net",
                                                                                                                "irc", "ircs://irc.esper.net:6697/fabric",
                                                                                                                "issues", "https://github.com/FabricMC/fabric-loader/issues",
                                                                                                                "sources",  "https://github.com/FabricMC/fabric-loader")))
                                                                    .addLicense("Apache-2.0")
                                                                    .build();

        ModMetadata mc_metadata = new BuiltinModMetadata.Builder("minecraft", ReflowInit.game_version)
                                                                    .setName("Minecraft")
                                                                    .build();

        ModMetadata java_metadata = new BuiltinModMetadata.Builder("java", ReflowInit.java_version)
                                                                    .setName("Java")
                                                                    .build();

        try{
            try {
                if (ReflowInit.provider != null){
                    Collection<GameProvider.BuiltinMod> builtins = ReflowInit.provider.getBuiltinMods();
                    ReflowInit.proxy_log(ReflowInit.LogLevel.DEBUG, "provider.getBuiltinMods(): " + (builtins == null ? "null" : builtins.size()));
                    if (builtins != null) {
                        for (GameProvider.BuiltinMod builtin : builtins){
                            ModCandidateImpl c = (ModCandidateImpl) ReflowInit.mci_create_builtin.invoke(null, builtin, ReflowInit.version_overrides, ReflowInit.dependency_overrides);
                            if (c == null || c.getId() == null || candidate_map.containsKey(c.getId())) { continue; }
                            candidate_map.put(c.getId(), c);
                            candidate_list.add(c);
                        }
                    }
                }
            }
            catch (Exception e){ ReflowInit.proxy_log(ReflowInit.LogLevel.WARN, "provider.getBuiltinMods() unavailable, falling back to hand-built builtin metadata", e); }

            if (!candidate_map.containsKey(FabricLoaderImpl.MOD_ID)){
                ModCandidateImpl fabric_candidate = (ModCandidateImpl) ReflowInit.mci_create_builtin.invoke(null, new GameProvider.BuiltinMod(Collections.emptyList(), fabric_metadata), ReflowInit.version_overrides, ReflowInit.dependency_overrides);
                candidate_map.put(fabric_candidate.getId(), fabric_candidate);
                candidate_list.add(fabric_candidate);
            }
            if (!candidate_map.containsKey("minecraft")){
                ModCandidateImpl mc_candidate = (ModCandidateImpl) ReflowInit.mci_create_builtin.invoke(null, new GameProvider.BuiltinMod(Collections.emptyList(), mc_metadata), ReflowInit.version_overrides, ReflowInit.dependency_overrides);
                candidate_map.put(mc_candidate.getId(), mc_candidate);
                candidate_list.add(mc_candidate);
            }
            if (!candidate_map.containsKey("java")){
                List<Path> java_paths = Collections.singletonList(Paths.get(System.getProperty("java.home")));
                ModCandidateImpl java_candidate = (ModCandidateImpl) ReflowInit.mci_create_builtin.invoke(null, new GameProvider.BuiltinMod(java_paths, java_metadata), ReflowInit.version_overrides, ReflowInit.dependency_overrides);
                candidate_map.put(java_candidate.getId(), java_candidate);
                candidate_list.add(java_candidate);
            }
            ModCandidateImpl reflow_candidate = (ModCandidateImpl) ReflowInit.mci_create_builtin.invoke(null, new GameProvider.BuiltinMod(Collections.emptyList(), reflow_metadata), ReflowInit.version_overrides, ReflowInit.dependency_overrides);
            candidate_map.put(ReflowInit.id, reflow_candidate);
            candidate_list.add(reflow_candidate);
        }
        catch (Exception e){
            String error_msg = "Failed to invoke ModCandidateImpl.createBuiltin";
            ReflowInit.proxy_log(ReflowInit.LogLevel.ERROR, error_msg, e);
            errors.offer(new ModResolutionException(error_msg, e));
            wakeup("main");
        }
    }

    private static void build_containers(String cache_dir_name, String processed_mods_dir_name, String tmp_dir_name) throws ModResolutionException {
        Path cache_dir = FabricLoaderImpl.INSTANCE.getGameDir().resolve(cache_dir_name);
        Path output_dir = cache_dir.resolve(processed_mods_dir_name);

        if (FabricLauncherBase.getLauncher().isDevelopment()) {
            if (System.getProperty(SystemProperties.REMAP_CLASSPATH_FILE) == null) {
                MappingConfiguration config = FabricLauncherBase.getLauncher().getMappingConfiguration();
                if (!config.getRuntimeNamespace().equals(config.getDefaultModDistributionNamespace())) {
                    Log.warn(LogCategory.MOD_REMAP, "Runtime mod remapping disabled due to no fabric.remapClasspathFile being specified. You may need to update loom.");
                }
            }
            else { RuntimeModRemapper.remap(candidate_list, cache_dir.resolve(tmp_dir_name), output_dir); }
        }

        List<ModCandidateImpl> ordered = new ArrayList<>(candidate_list.size());
        Set<String> seen_ids = new HashSet<>();
        for (ModCandidateImpl c : candidate_list) {
            if (c == null || c.getId() == null || !seen_ids.add(c.getId())) { continue; }
            ordered.add(c);
        }
        for (ModCandidateImpl c : candidate_map.values()) {
            if (c == null || c.getId() == null || !seen_ids.add(c.getId())) { continue; }
            ordered.add(c);
        }

        // nested jars normally already have their path (extracted while parsing). anything still without one
        // gets extracted here like FabricLoaderImpl.setup() does before addMod
        for (ModCandidateImpl c : ordered) {
            if (!c.hasPath() && !c.isBuiltin()) {
                try { c.setPaths(Collections.singletonList(c.copyToDir(output_dir, false))); }
                catch (Exception e) { throw new ModResolutionException("Error extracting mod " + c + " (" + e + ")", e); }
            }
        }

        candidate_list.clear();
        candidate_list.addAll(ordered);

        for (ModCandidateImpl c : ordered) {
            ModContainerImpl container = new ModContainerImpl(c);
            container_list.add(container);
            container_map.put(c.getId(), container);
            for (String provides : c.getProvides()) { container_map.putIfAbsent(provides, container); }
            classpath_deque.offerLast(container);
        }

        finish_filling_classpath.set(true);

        ReflowInit.proxy_log(ReflowInit.LogLevel.INFO, "Loading " + container_list.size() + " mod(s): " + container_list);
    }

    // to avoid errors, turn off inline
    @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class, inline = false)
    public static boolean enter(@Advice.FieldValue("entrypointStorage") EntrypointStorage ep_storage,
                                @Advice.FieldValue("CACHE_DIR_NAME") String cache_dir_name,
                                @Advice.FieldValue("PROCESSED_MODS_DIR_NAME") String processed_mods_dir_name,
                                @Advice.FieldValue("TMP_DIR_NAME") String tmp_dir_name) throws ModResolutionException {

        ReflowInit.proxy_log(ReflowInit.LogLevel.DEBUG, "Enter enter method");

        ReflowInit.proxy_log(ReflowInit.LogLevel.DEBUG, "Candidate path:");

        for (int i = 0; i < EntryPoint.paths.size(); i++) { ReflowInit.proxy_log(ReflowInit.LogLevel.DEBUG, EntryPoint.paths.get(i).toString()); }

        boolean finish_collecting = false;

        entrypoint_storage = ep_storage;
        nested_output_dir = FabricLoaderImpl.INSTANCE.getGameDir().resolve(cache_dir_name).resolve(processed_mods_dir_name);

        threads.put("main", Thread.currentThread());

        for (int i = 0; i < EntryPoint.paths.size(); i++) { new Finder(EntryPoint.paths.get(i), "finder-" + i); }

        new ClasspathFinder();

        for (int i = 0; i < 3; i++) { new Parser("parser-" + i); }

        new Solver("solver");

        Thread monitor = new Thread(() -> {
            try {
                boolean finders_all_done = finder_latch.await(ReflowInit.Config.finder_timeout, TimeUnit.SECONDS);
                if (finders_all_done) {
                    wakeup(ThreadType.PARSERS); 
                    frozen.set(true);
                }
                else {
                    String error_msg = MessageFormat.format(
                    "Finder threads exceeded the timeout of {0} seconds, {1} threads remain. (A total of {2}) The cause could be a very large file or an internal error."
                    + "If the file is legitimately large, consider increasing finder_timeout", ReflowInit.Config.finder_timeout, finder_latch.getCount(), EntryPoint.paths.size() + 1);
                    ReflowInit.proxy_log(ReflowInit.LogLevel.ERROR, error_msg);
                    errors.offer(new ModResolutionException(error_msg));
                    frozen.set(true);
                    wakeup(ThreadType.PARSERS);
                    wakeup("main");
                    Thread.currentThread().interrupt();
                }
                boolean parsers_all_done = parser_latch.await(ReflowInit.Config.parser_timeout, TimeUnit.SECONDS);
                if (parsers_all_done) {
                    finish_parsing.set(true);
                    wakeup("solver");
                }
                else {
                    String error_msg = MessageFormat.format("Parser threads exceeded the timeout of {0} seconds, {1} threads remain. (A total of 3)", ReflowInit.Config.parser_timeout, parser_latch.getCount());
                    ReflowInit.proxy_log(ReflowInit.LogLevel.ERROR, error_msg);
                    errors.offer(new ModResolutionException(error_msg));
                    wakeup("main");
                    Thread.currentThread().interrupt();
                }
            }
            catch (InterruptedException e) {
                String error_msg = MessageFormat.format("An error occurred in thread {0}: {1}", Thread.currentThread().getName(), e.getClass().getSimpleName(), e);
                ReflowInit.proxy_log(ReflowInit.LogLevel.ERROR, error_msg, e);
                errors.offer(new ModResolutionException(error_msg));
                wakeup("main");
                Thread.currentThread().interrupt();
            }
        }, "monitor");
        monitor.setDaemon(true);
        monitor.start();
        threads.put("monitor", monitor);

        while (true){
            Throwable e = errors.poll();
            if (e != null){
                List<Throwable> err = new ArrayList<>();
                errors.drainTo(err);
                err.add(e);
                ModResolutionException primary = new ModResolutionException("Some errors occurred during loading (" + err.size() + " errors). If this error is collapsed, please check the log");
                for (int i = 1; i < err.size(); i++) { primary.addSuppressed(err.get(i)); }
                primary.initCause(err.get(0));
                throw primary;
            }
            if (!finish_collecting && finish_solving.get()){
                collect_builtin_candidate();
                if (errors.peek() != null) { continue; }
                build_containers(cache_dir_name, processed_mods_dir_name, tmp_dir_name);
                finish_collecting = true;
                new Runner();
            }
            if (finish_setting_entrypoint.get()){ break; }
            LockSupport.park();
        }


        threads.remove("main");

        return true;
    }
}