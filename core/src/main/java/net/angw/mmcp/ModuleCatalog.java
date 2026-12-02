package net.angw.mmcp;

import java.util.List;
import net.angw.mmcp.module.ModuleManager.Descriptor;

/**
 * MMCP's internal modules, by class-name string so core never links against optional-plugin types: the agent body,
 * loaded once Citizens has loaded its NPCs. Integrations with other plugins are addons (MMCP's own live in the
 * mmcp-modules repository, one plugin each) and register themselves through the API.
 */
final class ModuleCatalog {
    private ModuleCatalog() {}

    static final String CITIZENS_READY = "net.citizensnpcs.api.event.CitizensEnableEvent";

    static List<Descriptor> descriptors() {
        return List.of(new Descriptor("agent", List.of("Citizens"), "net.angw.mmcp.agent.AgentModule", CITIZENS_READY));
    }
}
