package enstarep.reflow;

import net.bytebuddy.implementation.bind.annotation.Argument;
import net.bytebuddy.implementation.bind.annotation.RuntimeType;

import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.impl.ModContainerImpl;
import net.fabricmc.loader.impl.discovery.ModCandidateImpl;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

public class FabricFacingWrapper{

    public static void empty_method() {}

    // Fabric allow getModCandidate method to return null
    public static ModCandidateImpl get_mod_candidate(@Argument(0) String mod_id) { return Setup.candidate_map.get(mod_id); }

    @RuntimeType public static Optional<ModContainer> get_mod_container(@Argument(0) String mod_id) { return Optional.ofNullable(Setup.container_map.get(mod_id)); }

    @RuntimeType public static Collection<ModContainer> get_all_mods() { return Collections.unmodifiableList(Setup.container_list); }

    @RuntimeType public static List<ModContainerImpl> get_mods_internal() { return Setup.container_list; }

    public static boolean is_mod_loaded(@Argument(0) String mod_id) { return Setup.container_map.containsKey(mod_id); }
}
