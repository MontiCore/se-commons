/* (c) https://github.com/MontiCore/monticore */
package de.monticore.gradle.common;

import org.gradle.api.logging.Logger;
import org.gradle.api.logging.Logging;
import org.gradle.work.ChangeType;
import org.gradle.work.FileChange;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The data of an incremental generation report (IncGenGradleCheck.txt) of a previous run.
 * <p>
 * Lines of the report have the following form:
 * <ul>
 *   <li>{@code input:<path> <checksum>} - a (model) file read during generation</li>
 *   <li>{@code hwc:<path>} - a hand-written file which existed</li>
 *   <li>{@code gen:<path>} - a hand-written file which did not exist</li>
 *   <li>{@code out:<path>} - a generated file</li>
 * </ul>
 * Logs via the Gradle logging (the se-commons Log might terminate the Gradle daemon on errors).
 */
public class IncGenData {

  /**
   * Suffix appended by the IncGenGradleReporter to read files: a md5 checksum,
   * or a placeholder for missing files / failed generations
   */
  protected static final Pattern CHECKSUM_SUFFIX =
      Pattern.compile(" ([0-9a-fA-F]{32}|not found|error during generation)$");

  protected final Logger logger = Logging.getLogger(IncGenData.class);

  protected Set<File> generatedFiles = new TreeSet<>();
  protected Set<File> readFiles = new TreeSet<>();
  protected Set<File> existenceCheckedFiles = new TreeSet<>();
  protected File basePath;

  protected boolean reportExists;

  public IncGenData() {
    reportExists = false;
  }

  /**
   * Parse from file
   *
   * @param file                the IncGenGradleCheck.txt report
   * @param basePath            the base path against which the paths of the report are resolved
   */
  public IncGenData(File file, File basePath) {
    this.basePath = basePath;

    if (file.exists()) {
      assert (file.isFile());
      reportExists = true;

      try (Stream<String> lines = Files.lines(file.toPath(), StandardCharsets.UTF_8)) {

        lines.forEach(line -> {

          checkAndAddToSet("out:", generatedFiles, line);
          checkAndAddToSet("hwc:", existenceCheckedFiles, line);
          checkAndAddToSet("gen:", existenceCheckedFiles, line);

          checkAndAddToSet("input:", readFiles, line);

          // Legacy: remove in future versions
          checkAndAddToSet("mc4:", readFiles, line);
        });
      } catch (Exception e) {
        logger.warn("0xDF60E: Error parsing report {} from previous run. Incremental check not working: {}",
            file.getAbsolutePath(), e.getMessage());
        reportExists = false;
      }
    } else {
      logger.info("Report {} from previous run not found. No incremental build.", file.getAbsolutePath());
      reportExists = false;
    }
  }

  /**
   * Adds the file of a line of the form {@code <prefix><path>[ <checksum>]} to the given store,
   * if the line starts with the prefix
   */
  protected void checkAndAddToSet(String prefix, Set<File> store, String line)
      throws RuntimeException {
    if (!line.startsWith(prefix)) {
      return;
    }
    String lineWithoutPrefix = line.substring(prefix.length());
    Matcher matcher = CHECKSUM_SUFFIX.matcher(lineWithoutPrefix);
    String path = lineWithoutPrefix;
    if (matcher.find()) {
      if (!prefix.equals("input:") && !prefix.equals("mc4:")) {
        logger.debug("Unexpected checksum suffix for line: " + line, this.getClass().getName());
      }
      path = lineWithoutPrefix.substring(0, matcher.start());
    } else if (prefix.equals("input:") || prefix.equals("mc4:")) {
      logger.debug("Missing checksum suffix for line: " + line, this.getClass().getName());
    }
    try {
      store.add(Paths.get(this.basePath.getAbsolutePath(), path).toFile().getCanonicalFile());
    }
    catch (IOException e) {
      throw new RuntimeException(e);
    }
  }

  public void deleteGeneratedFiles() {
    generatedFiles.forEach(toDelete -> {
      logger.debug("\t Delete {}", toDelete.getPath());
      toDelete.delete();
    });
  }

  protected boolean isRelevantChange(FileChange ch) {
    try {
      File f = ch.getFile().getCanonicalFile();

      return ((ch.getChangeType() == ChangeType.ADDED || ch.getChangeType() == ChangeType.REMOVED)
          && existenceCheckedFiles.contains(f)
      )
          || readFiles.contains(f);
      // TODO: Add vs full
    } catch (IOException e) {
      return true;
    }
  }


  /**
   * @param inputChanges List of file-changes from gradle
   * @return if the tool should run again, or if the previous output can be reused
   */
  public boolean isUpToDate(Stream<FileChange> inputChanges) {
    if (!reportExists) {
      // If no report exists, we assume it is NOT up-to-date
      return false;
    } else {
      Optional<FileChange> change = inputChanges
          .filter(this::isRelevantChange)
          .findAny();
      if (change.isPresent()) {
        logger.info("Not UP-TO-DATE! Changed: {} on {}", change.get().getChangeType(),
            change.get().getFile().getAbsolutePath());
      }
      return change.isEmpty();
    }
  }
}
