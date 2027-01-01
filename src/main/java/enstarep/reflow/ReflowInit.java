package enstarep.reflow;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParser;

import net.bytebuddy.implementation.bind.annotation.Argument;
import net.bytebuddy.implementation.bind.annotation.SuperCall;

import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.FormattedException;
import net.fabricmc.loader.impl.discovery.ModCandidateImpl;
import net.fabricmc.loader.impl.game.GameProvider;
import net.fabricmc.loader.impl.game.GameProvider.BuiltinMod;
import net.fabricmc.loader.impl.launch.knot.Knot;
// import net.fabricmc.loader.impl.launch.knot.KnotClassLoaderInterface; // package-private
import net.fabricmc.loader.impl.metadata.DependencyOverrides;
import net.fabricmc.loader.impl.metadata.LoaderModMetadata;
import net.fabricmc.loader.impl.metadata.VersionOverrides;
import net.fabricmc.loader.impl.util.log.Log;
import net.fabricmc.loader.impl.util.log.LogCategory;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

public class ReflowInit{

    public static final String version = "0.5.0";
    public static final String id = "reflow";
    public static final String name = "Reflow";

    public static final String java_version = System.getProperty("java.specification.version").replaceFirst("^1\\.", "");
    public static String game_version;
    
    private static final Class<ModCandidateImpl> mci_class = ModCandidateImpl.class;

    static Method mci_create_builtin;
    static Method mci_create_plain;
    static Method mci_create_nested;
    static Method mci_add_parent;

    private static boolean finish_init = false;

    private static final HashMap<Map<String, ReflowInit.LogLevel>, Throwable> logs_map = new HashMap<>();

    public static final VersionOverrides version_overrides = new VersionOverrides();
    public static DependencyOverrides dependency_overrides;

    private static boolean can_continue;
    static GameProvider provider; // read by Setup.collect_builtin_candidate

    private static Path config_file;

    public static enum LogLevel { INFO, WARN, ERROR, DEBUG }

    // TODO: actually, warn can have the error parameter
    public static void proxy_log(LogLevel level, String msg){
        if (!finish_init){ logs_map.put(Map.of(msg, level), null); }
        else {
            // we chose to add an identifier instead of using Log.debug
            // (you know, fabric's log system always stay mysterious. if use Log.debug, it'll be even harder to find than accesswidener on forge)
            if (level == LogLevel.DEBUG) { if (EntryPoint.debug){ Log.info(LogCategory.GENERAL, "[REFLOW DEBUG] " + msg); } }
            else if (level == LogLevel.INFO){ Log.info(LogCategory.GENERAL, msg); }
            else if (level == LogLevel.WARN) { Log.warn(LogCategory.GENERAL, msg); }
            else { Log.error(LogCategory.GENERAL, msg); }
        }
    }

    public static void proxy_log(LogLevel level, String msg, Throwable e){
        if (e != null){
            if (!finish_init){ logs_map.put(Map.of(msg, level), e); }
            else {
                // INFO and WARN will ignored e
                if (level == LogLevel.INFO){ Log.info(LogCategory.GENERAL, msg); }
                else if (level == LogLevel.WARN) { Log.warn(LogCategory.GENERAL, msg); }
                else { Log.error(LogCategory.GENERAL, msg, e); }
            }
        }
        else { proxy_log(level, msg); }
    }

    public static void setup_ref() {
        String error_msg = null;
        Throwable error = null;
        try {
            mci_create_builtin = mci_class.getDeclaredMethod("createBuiltin", BuiltinMod.class, VersionOverrides.class, DependencyOverrides.class);
            mci_create_plain = mci_class.getDeclaredMethod("createPlain", List.class, LoaderModMetadata.class, boolean.class, Collection.class);
            mci_create_nested = mci_class.getDeclaredMethod("createNested", String.class, long.class, LoaderModMetadata.class, boolean.class, Collection.class);
            mci_add_parent = mci_class.getDeclaredMethod("addParent", ModCandidateImpl.class);

            mci_create_builtin.setAccessible(true);
            mci_create_plain.setAccessible(true);
            mci_create_nested.setAccessible(true);
            mci_add_parent.setAccessible(true);
        }
        catch (NoSuchMethodException e) {
            error_msg = "ModCandidateImpl methods not found";
            error = e;
        }
        catch (SecurityException e) { 
            error_msg = "setAccessible was blocked";
            error = e;
        }
        catch (IllegalArgumentException e) {
            error_msg = "Invalid method arguments";
            error = e;
        }
        catch (NullPointerException e) {
            error_msg = "Null object or argument during reflection";
            error = e;
        }
        catch (Exception e) {
            error_msg = "Unexpected reflection error";
            error = e;
        }
        finally { if (error_msg != null){
            ReflowInit.proxy_log(ReflowInit.LogLevel.ERROR, error_msg, error);
            throw new RuntimeException(error_msg, error);
        } }
    }

    public static class Config {

        private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

        public static int finder_timeout = 600;
        public static int parser_timeout = 600;
        public static List<Path> expanded_modpath = new ArrayList<>();

        private static class Dto {
            int finder_timeout = 600;
            int parser_timeout = 600;
            List<String> expanded_modpath = new ArrayList<>();
        }

        public static void load() {
            if (config_file == null) {
                String error_msg = "The config file is null";
                Log.error(LogCategory.GENERAL, error_msg);
                return;
            }

            if (Files.notExists(config_file)) {
                defaults();
                create();
                return;
            }

            try {
                String json = Files.readString(config_file, StandardCharsets.UTF_8);
                Dto dto = GSON.fromJson(json, Dto.class);

                if (dto == null) {
                    defaults();
                    return;
                }
                apply(dto);

            } catch (IOException | RuntimeException e) {
                String error_msg = MessageFormat.format("An error occurred: {0} during reading file: {1}", e.getClass().getSimpleName(), config_file);
                Log.error(LogCategory.GENERAL, error_msg, e);
                defaults();
            }
        }

        private static void apply(Dto dto) {
            finder_timeout = dto.finder_timeout;
            parser_timeout = dto.parser_timeout;

            List<Path> paths = new ArrayList<>();
            if (dto.expanded_modpath != null) {
                for (String s : dto.expanded_modpath) {
                    if (s != null && !s.isBlank()) {
                        try { paths.add(Paths.get(s)); }
                        catch (InvalidPathException ignored) { }
                    }
                }
            }
            expanded_modpath = paths;
        }

        private static Dto to_dto() {
            Dto dto = new Dto();
            dto.finder_timeout = finder_timeout;
            dto.parser_timeout = parser_timeout;

            List<String> list = new ArrayList<>();
            if (expanded_modpath != null) { for (Path p : expanded_modpath) { if (p != null) list.add(p.toString()); } }
            dto.expanded_modpath = list;
            return dto;
        }

        private static void create() {
            try {
                Path parent = config_file.getParent();
                if (parent != null) { Files.createDirectories(parent); }
                Files.writeString(config_file, GSON.toJson(to_dto()), StandardCharsets.UTF_8);
            }
            catch (IOException e) {
                String error_msg = MessageFormat.format("An error occurred: {0} during writing file: {1}", e.getClass().getSimpleName(), config_file);
                Log.error(LogCategory.GENERAL, error_msg, e);
            }
        }

        private static void defaults() {
            finder_timeout = 600;
            parser_timeout = 600;
            expanded_modpath = new ArrayList<>();
        }
    }

    // tried and tried, I can only say that get Knot under control is impossible, unless you wanna write RedefinitionStrategy.RETRANSFORMATION
    // Knot is already be defined by AppClassLoader
    // So I copied old code from previous chaoticload
    public static void load_config(/* @This FabricLoaderImpl target, */ @Argument(0) GameProvider provider, @SuperCall Callable<?> callable) throws Exception {
        ReflowInit.proxy_log(ReflowInit.LogLevel.DEBUG, "Enter load_config method");
        callable.call();
        logs_map.forEach((key, value) -> {
            if (value != null){
                key.forEach((k, v) -> {
                    if (v == LogLevel.INFO){ Log.info(LogCategory.GENERAL, k); }
                    else if (v == LogLevel.WARN) { Log.warn(LogCategory.GENERAL, k); }
                    else { Log.error(LogCategory.GENERAL, k, value); }
                });
            }
            else{
                key.forEach((k, v) -> {
                    if (v == LogLevel.DEBUG) { if (EntryPoint.debug){ Log.info(LogCategory.GENERAL, "[REFLOW DEBUG] " + k); } }
                    else if (v == LogLevel.INFO){ Log.info(LogCategory.GENERAL, k); }
                    else if (v == LogLevel.WARN) { Log.warn(LogCategory.GENERAL, k); }
                    else { Log.error(LogCategory.GENERAL, k); }
                });
            }
        });
        finish_init = true;
        can_continue = provider != null;
        ReflowInit.proxy_log(ReflowInit.LogLevel.DEBUG, "Can we continue? : " + can_continue);
        if (can_continue){
            dependency_overrides = new DependencyOverrides(FabricLoaderImpl.INSTANCE.getConfigDir());
            ReflowInit.provider = provider;
            game_version = provider.getRawGameVersion();
            config_file = FabricLoaderImpl.INSTANCE.getConfigDir().resolve("reflow.json");
            Config.load();
        }
    }

    // For some reasons, it can't depend LogCategory.createCustom().
    public static void init(/* @This FabricLoaderImpl target, */ @SuperCall Callable<?> callable) throws Exception {
        ReflowInit.proxy_log(ReflowInit.LogLevel.DEBUG, "Enter init method");
        ReflowInit.proxy_log(ReflowInit.LogLevel.DEBUG, "Cached game version: " + game_version);
        if (can_continue){
            ReflowInit.proxy_log(ReflowInit.LogLevel.DEBUG, "Setting mods paths...");
            EntryPoint.paths.add(0, FabricLoaderImpl.INSTANCE.getGameDir().resolve("mods"));
            EntryPoint.paths.add(0, FabricLoaderImpl.INSTANCE.getGameDir().resolve("mods/reflow"));

            ReflowInit.proxy_log(ReflowInit.LogLevel.DEBUG, "Paths:");
            for (int i = 0; i < EntryPoint.paths.size(); i++) { ReflowInit.proxy_log(ReflowInit.LogLevel.DEBUG, EntryPoint.paths.get(i).toString()); }
        }
        else { }
        setup_ref();
        callable.call(); // Fab will check provider again, then throw an error
    }
}