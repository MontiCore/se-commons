<!-- (c) https://github.com/MontiCore/monticore -->

This library allows for an easy definition of Model Context Protocol (MCP) tools of a MontiCore-CLI Tool.
It provides a minimal, dependency-light MCP server using the "Streamable HTTP" transport, built on the JDK's HttpServer.

To add MCP support to a CLI, Language developer first have to add this library as a dependency:

```gradle
// build.gradle
dependencies {
    implementation "de.se_rwth.commons:se-commons-mcp:$mc_version"
}
```

Then add a `--mcp` option to the CLI.

```java
// MyDSLTool.java
@Override
public void doRun(CommandLine cmd) {
    if (cmd.hasOption("mcp")) {
        // serve the tool's functionality via MCP (blocks until shutdown)
        // without a specific [host:]port argument, a free port is used
        new MyDSLToolMcpServer(this).serveCLI(cmd.getOptionValue("mcp", "0"));
        return;
    }
    // handle i/etc
}

@Override
public Options addAdditionalOptions(Options options) {
    // other options ...
    options.addOption(Option.builder().longOpt("mcp").optionalArg(true).argName("[[host:]port]").desc(
            "Starts an MCP server (Streamable HTTP) at http://[host:]port/mcp. "
                    + "Without a host, it binds to the loopback interface(localhost)."
                    + "Without a port, it binds to a free port assigned by the OS.").get());
    return options;
}
```

Finally, the DSL-specific MCP tool definition occurs in a subclass of the [
`de.se_rwth.commons.mcp.McpHttpServer`](src/main/java/de/se_rwth/commons/mcp/McpHttpServer.java).
The `addTool(...)` method is used to define tools.
See [AutomataMcpServer](https://github.com/MontiCore/automaton/blob/dev/src/main/java/automata/mcp/AutomataMcpServer.java)
within the automaton project for an exemplary DSL-specific implementation of such an MCP server. 

