package enstarep.reflow;

import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.implementation.MethodDelegation;
import net.bytebuddy.matcher.ElementMatchers;

import net.fabricmc.loader.impl.discovery.ModCandidateImpl;
import net.fabricmc.loader.impl.util.log.Log;
import net.fabricmc.loader.impl.util.log.LogCategory;

import net.fabricmc.loader.impl.FabricLoaderImpl;

import java.lang.instrument.Instrumentation;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public class EntryPoint{

    public static final List<Path> paths = new ArrayList<>();

    public static boolean debug = false;

    public static void premain(String agent_args, Instrumentation inst) {

        // -javaagent:/path/chaoticload.jar=path=/path/mods;/path/test_mods,launcher=buildwith,debug=true
        // new: -javaagent:/path/reflow.jar=path=/path/mods;/path/test_mods,comp=buildwith,debug=true
        if (agent_args != null) {
            for (String arg : agent_args.split(",")) {
                arg = arg.trim();
                if (arg.isEmpty()) { continue; }

                int eq = arg.indexOf('=');
                if (eq <= 0) {
                    ReflowInit.proxy_log(ReflowInit.LogLevel.WARN, MessageFormat.format("Unknown agent argument: {0}", arg));
                    continue;
                }

                String key = arg.substring(0, eq).trim();
                String value = arg.substring(eq + 1).trim();

                if (key.equals("path")) {
                    if (value.isEmpty()) {
                        ReflowInit.proxy_log(ReflowInit.LogLevel.WARN, "Empty path agent argument");
                        continue;
                    }
                    for (String part : value.split(";")) {
                        part = part.trim();
                        if (!part.isEmpty()) { paths.add(Paths.get(part)); }
                    }
                }
                else if (key.equals("comp")) {
                    if (value.equals("builtwith")) { ReflowInit.proxy_log(ReflowInit.LogLevel.INFO, "Current Reflow built with current version Fabric"); }
                    else if (value.equals("runwith")) { ReflowInit.proxy_log(ReflowInit.LogLevel.INFO, "Current Reflow can run with current version Fabric"); }
                    else if (value.equals("conflict")) { ReflowInit.proxy_log(ReflowInit.LogLevel.WARN, "Current Reflow conflict with current version Fabric"); }
                    else { ReflowInit.proxy_log(ReflowInit.LogLevel.WARN, "Unknown compatibility parameter: " + value); }
                }
                else if (key.equals("debug")){ if (value.equals("true")){ debug = true; } }
                else { ReflowInit.proxy_log(ReflowInit.LogLevel.WARN, MessageFormat.format("Unknown agent argument: {0}", arg)); }
            }
        }

        new AgentBuilder.Default()
            .with(AgentBuilder.Listener.StreamWriting.toSystemOut().withErrorsOnly())
            .type(ElementMatchers.named("net.fabricmc.loader.impl.FabricLoaderImpl"))
            .transform((builder, type, class_loader, module, protection_domain) -> {
                System.out.println("[Reflow] transform " + type.getName() + " loader=" + class_loader);
                return builder.method(ElementMatchers.named("setup")
                                                .and(ElementMatchers.isPrivate())
                                                .and(ElementMatchers.takesArguments(0))
                                                .and(ElementMatchers.returns(void.class)))
                                                .intercept(Advice.to(Setup.class));
            })
            .installOn(inst);

        new AgentBuilder.Default()
            .with(AgentBuilder.Listener.StreamWriting.toSystemOut().withErrorsOnly())
            .type(ElementMatchers.named("net.fabricmc.loader.impl.FabricLoaderImpl"))
            .transform((builder, type, class_loader, module, protection_domain) -> {
                System.out.println("[Reflow] transform " + type.getName() + " loader=" + class_loader);
                return builder.method(ElementMatchers.named("finishModLoading")
                                                .and(ElementMatchers.isPrivate())
                                                .and(ElementMatchers.takesArguments(0))
                                                .and(ElementMatchers.returns(void.class)))
                                                // 1.5.x+, use withDefaultConfiguration
                                                .intercept(MethodDelegation.withDefaultConfiguration().filter(ElementMatchers.named("empty_method")).to(FabricFacingWrapper.class));
            })
            .installOn(inst);

        new AgentBuilder.Default()
            .with(AgentBuilder.Listener.StreamWriting.toSystemOut().withErrorsOnly())
            .type(ElementMatchers.named("net.fabricmc.loader.impl.FabricLoaderImpl"))
            .transform((builder, type, class_loader, module, protection_domain) -> {
                System.out.println("[Reflow] transform " + type.getName() + " loader=" + class_loader);
                return builder.method(ElementMatchers.named("getModCandidate")
                                                .and(ElementMatchers.takesArguments(1))
                                                .and(ElementMatchers.returns(ModCandidateImpl.class)))
                                                .intercept(MethodDelegation.withDefaultConfiguration().filter(ElementMatchers.named("get_mod_candidate")).to(FabricFacingWrapper.class));
            })
            .installOn(inst);

        new AgentBuilder.Default()
            .with(AgentBuilder.Listener.StreamWriting.toSystemOut().withErrorsOnly())
            .type(ElementMatchers.named("net.fabricmc.loader.impl.FabricLoaderImpl"))
            .transform((builder, type, class_loader, module, protection_domain) -> {
                System.out.println("[Reflow] transform " + type.getName() + " loader=" + class_loader);
                return builder.method(ElementMatchers.named("getModContainer")
                                                .and(ElementMatchers.takesArguments(1))
                                                .and(ElementMatchers.returns(Optional.class))) // We declare Optional.class because of type erasure 
                                                .intercept(MethodDelegation.withDefaultConfiguration().filter(ElementMatchers.named("get_mod_container")).to(FabricFacingWrapper.class));
            })
            .installOn(inst);

        new AgentBuilder.Default()
            .with(AgentBuilder.Listener.StreamWriting.toSystemOut().withErrorsOnly())
            .type(ElementMatchers.named("net.fabricmc.loader.impl.FabricLoaderImpl"))
            .transform((builder, type, class_loader, module, protection_domain) -> {
                System.out.println("[Reflow] transform " + type.getName() + " loader=" + class_loader);
                return builder.method(ElementMatchers.named("getAllMods")
                                                .and(ElementMatchers.takesArguments(0))
                                                .and(ElementMatchers.returns(Collection.class)))
                                                .intercept(MethodDelegation.withDefaultConfiguration().filter(ElementMatchers.named("get_all_mods")).to(FabricFacingWrapper.class));
            })
            .installOn(inst);

        new AgentBuilder.Default()
            .with(AgentBuilder.Listener.StreamWriting.toSystemOut().withErrorsOnly())
            .type(ElementMatchers.named("net.fabricmc.loader.impl.FabricLoaderImpl"))
            .transform((builder, type, class_loader, module, protection_domain) -> {
                System.out.println("[Reflow] transform " + type.getName() + " loader=" + class_loader);
                return builder.method(ElementMatchers.named("getModsInternal")
                                                .and(ElementMatchers.takesArguments(0))
                                                .and(ElementMatchers.returns(List.class)))
                                                .intercept(MethodDelegation.withDefaultConfiguration().filter(ElementMatchers.named("get_mods_internal")).to(FabricFacingWrapper.class));
            })
            .installOn(inst);

        new AgentBuilder.Default()
            .with(AgentBuilder.Listener.StreamWriting.toSystemOut().withErrorsOnly())
            .type(ElementMatchers.named("net.fabricmc.loader.impl.FabricLoaderImpl"))
            .transform((builder, type, class_loader, module, protection_domain) -> {
                System.out.println("[Reflow] transform " + type.getName() + " loader=" + class_loader);
                return builder.method(ElementMatchers.named("isModLoaded")
                                                .and(ElementMatchers.takesArguments(1))
                                                .and(ElementMatchers.returns(boolean.class)))
                                                .intercept(MethodDelegation.withDefaultConfiguration().filter(ElementMatchers.named("is_mod_loaded")).to(FabricFacingWrapper.class));
            })
            .installOn(inst);

        new AgentBuilder.Default()
            .with(AgentBuilder.Listener.StreamWriting.toSystemOut().withErrorsOnly())
            .type(ElementMatchers.named("net.fabricmc.loader.impl.FabricLoaderImpl"))
            .transform((builder, type, class_loader, module, protection_domain) -> {
                System.out.println("[Reflow] transform " + type.getName() + " loader=" + class_loader);
                return builder.method(ElementMatchers.named("setGameProvider")
                                                .and(ElementMatchers.takesArguments(1))
                                                .and(ElementMatchers.returns(void.class)))
                                                .intercept(MethodDelegation.withDefaultConfiguration().filter(ElementMatchers.named("load_config")).to(ReflowInit.class));
            })
            .installOn(inst);

        new AgentBuilder.Default()
            .with(AgentBuilder.Listener.StreamWriting.toSystemOut().withErrorsOnly())
            .type(ElementMatchers.named("net.fabricmc.loader.impl.FabricLoaderImpl"))
            .transform((builder, type, class_loader, module, protection_domain) -> {
                System.out.println("[Reflow] transform " + type.getName() + " loader=" + class_loader);
                return builder.method(ElementMatchers.named("load")
                                                .and(ElementMatchers.takesArguments(0))
                                                .and(ElementMatchers.returns(void.class)))
                                                .intercept(MethodDelegation.withDefaultConfiguration().filter(ElementMatchers.named("init")).to(ReflowInit.class));
            })
            .installOn(inst);

    }
}