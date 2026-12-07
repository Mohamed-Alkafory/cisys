/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.net.URI;
import java.nio.file.Path;
import java.util.UUID;

/**
 * Starts the builder agent from environment variables. The server URL must be HTTPS unless {@code
 * CISYS_AGENT_INSECURE=true}; the credential file must be mode 600. See {@code docs/BUILDING.md}
 * for the complete list.
 */
public final class AgentMain {
  private AgentMain() {}

  /** Runs the agent loop until the process is stopped. */
  public static void main(String[] args) throws Exception {
    URI server = URI.create(required("CISYS_AGENT_SERVER"));
    Path credentialFile = Path.of(required("CISYS_AGENT_CREDENTIAL"));
    String credential = AgentCredentials.load(credentialFile);
    int slots = integer("CISYS_AGENT_SLOTS", 1);
    int chunkBytes = integer("CISYS_AGENT_CHUNK_BYTES", 256 * 1024);
    boolean insecure = Boolean.parseBoolean(environment("CISYS_AGENT_INSECURE", "false"));
    Path work =
        Path.of(
            environment("CISYS_AGENT_WORK", System.getProperty("java.io.tmpdir") + "/cisys-agent"));
    String version = environment("CISYS_AGENT_VERSION", null);
    HttpAgentTransport transport = new HttpAgentTransport(server, credential, insecure, version);
    BuildRuntime runtime = new BuildRuntime("podman", BuildRuntime::command);
    String session = UUID.randomUUID().toString();
    java.util.concurrent.atomic.AtomicLong builderId = new java.util.concurrent.atomic.AtomicLong();
    AgentSweeper sweeper = new AgentSweeper(runtime, builderId);
    AgentJobExecutor executor =
        new AgentJobExecutor(transport, session, runtime, work, chunkBytes, builderId::get);
    int grace = integer("CISYS_AGENT_CANCEL_GRACE_SECONDS", 10);
    BuilderAgent agent =
        new BuilderAgent(
            transport, session, slots, executor::execute, 15_000, 2_000, grace, sweeper);
    Thread main = Thread.currentThread();
    Runtime.getRuntime()
        .addShutdownHook(
            Thread.ofPlatform()
                .name("cisys-agent-shutdown")
                .unstarted(() -> {
                  main.interrupt();
                  try {
                    main.join(5000);
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                }));
    agent.run();
  }

  private static String required(String key) {
    String value = System.getenv(key);
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(key + " is required");
    }
    return value;
  }

  private static String environment(String key, String fallback) {
    String value = System.getenv(key);
    return value == null || value.isBlank() ? fallback : value;
  }

  private static int integer(String key, int fallback) {
    String value = System.getenv(key);
    return value == null || value.isBlank() ? fallback : Integer.parseInt(value);
  }
}
