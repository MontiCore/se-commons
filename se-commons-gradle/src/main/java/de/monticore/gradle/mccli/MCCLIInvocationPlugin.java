/* (c) https://github.com/MontiCore/monticore */
package de.monticore.gradle.mccli;

import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.provider.Provider;

import java.util.List;

/**
 * The base plugin for tracking CLI invocations.
 * This plugin registers a {@link MCCLIInvocationService} which tracks the CLI tools in an
 * <pre>agent/mccliinvocations.jsonl</pre> file.
 * Each task MUST call {@link MCCLIInvocationService#record(String, String, List, String)}.
 */
public class MCCLIInvocationPlugin implements Plugin<Project> {
    @Override
    public void apply(Project target) {

        Provider<MCCLIInvocationService> invocationService = target.getGradle().getSharedServices()
                .registerIfAbsent("MCCLIInvocationService",
                        MCCLIInvocationService.class,
                        spec -> spec.getParameters().getOutputFile()
                                .set(target.getRootProject().getLayout()
                                        .getBuildDirectory().file("agent/mccliinvocations.jsonl")));

        target.getTasks().withType(IMCCLITask.class).configureEach(t -> {
            t.getInvocationService().set(invocationService);
            t.usesService(invocationService);
        });

    }

}
