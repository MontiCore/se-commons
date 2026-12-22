/* (c) https://github.com/MontiCore/monticore */
package de.monticore.gradle.mccli;

import org.gradle.api.Task;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Internal;

import java.util.List;

/**
 * A task that is able to report the MC-CLI-tool invoked.
 * Use {@link MCCLIInvocationService#record(String, String, List, String)}
 */
public interface IMCCLITask extends Task {
    @Internal
    Property<MCCLIInvocationService> getInvocationService();
}
