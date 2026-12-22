/* (c) https://github.com/MontiCore/monticore */
package de.monticore.gradle.mccli;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.services.BuildService;
import org.gradle.api.services.BuildServiceParameters;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MC-CLI-Invocation tracking build service
 */
public abstract class MCCLIInvocationService
        implements BuildService<MCCLIInvocationService.Parameters>, AutoCloseable {

    public interface Parameters extends BuildServiceParameters {
        /**
         * @return the jsonl file we report to
         */
        RegularFileProperty getOutputFile();
    }

    protected final Gson gson = new GsonBuilder().create();

    protected final Object lock = new Object();

    protected BufferedWriter writer;

    public void record(
            String taskPath,
            String executable,
            List<String> arguments,
            String workingDirectory
    ) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event", "cli.invocation.started");
        event.put("task", taskPath);
        event.put("executable", executable);
        event.put("arguments", arguments);
        event.put("workingDirectory", workingDirectory);
        event.put("timestamp", Instant.now().toString());

        synchronized (lock) {
            try {
                if (writer == null) {
                    // initialize writer
                    File file = getParameters()
                            .getOutputFile()
                            .get()
                            .getAsFile();

                    Files.createDirectories(file.toPath().getParent());

                    writer = Files.newBufferedWriter(file.toPath(),
                            StandardOpenOption.CREATE,
                            StandardOpenOption.APPEND);
                }

                // write the event
                writer.write(gson.toJson(event));
                writer.newLine();
                writer.flush();

            } catch (IOException e) {
                throw new RuntimeException(
                        "Could not write CLI invocation event", e
                );
            }
        }
    }

    @Override
    public void close() throws IOException {
        synchronized (lock) {
            if (writer != null) {
                writer.close();
                writer = null;
            }
        }
    }
}
