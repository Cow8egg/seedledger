package seedledger;

import java.io.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;

/**
 * Runs any executable once per seed. Arguments go straight to the operating system, never through a
 * shell. Time and output are bounded. This is isolation from accidents, not a sandbox: the program
 * has the full rights of the user who started the worker.
 */
final class Command implements Workload {
  private static final Pattern SLOT = Pattern.compile("\\{([a-z][a-z0-9_]*)}");
  private static final int STDERR_TAIL = 400;
  // Database credentials in the worker's environment are deliberately not passed on.
  private static final Set<String> INHERITED =
      Set.of("PATH", "HOME", "LANG", "LC_ALL", "TZ", "TMPDIR");
  private static final Set<Process> RUNNING = ConcurrentHashMap.newKeySet();

  static {
    Runtime.getRuntime().addShutdownHook(new Thread(() -> RUNNING.forEach(Command::kill)));
  }

  private final List<String> template;
  private final Map<String, String> params;
  private final Map<String, String> bound;
  private final int timeoutSeconds;
  private volatile Map<String, Object> stamps;

  Command(
      List<String> template,
      Map<String, String> params,
      Map<String, String> bound,
      int timeoutSeconds)
      throws IOException {
    checkSlots(template, params);
    if (timeoutSeconds < 1 || timeoutSeconds > 86_400)
      throw new IllegalArgumentException("Timeout must be 1 to 86400 seconds");
    this.template = template;
    this.params = params;
    this.bound = bound;
    this.timeoutSeconds = timeoutSeconds;
    Workload.requireSame(bound, hashes(bound.keySet()));
    stamps = stamps();
  }

  private static void checkSlots(List<String> template, Map<String, String> params) {
    var used = new TreeSet<String>();
    for (String part : template) SLOT.matcher(part).results().forEach(m -> used.add(m.group(1)));
    if (SLOT.matcher(template.get(0)).find())
      throw new IllegalArgumentException("The program name cannot be a placeholder");
    if (!used.remove("seed"))
      throw new IllegalArgumentException("The command must contain {seed}, or every run is equal");
    if (!used.equals(params.keySet()))
      throw new IllegalArgumentException(
          "Placeholders " + used + " and parameters " + params.keySet() + " must match");
  }

  /** Binds the program, every argument that names a file, and any extra files. */
  static SortedMap<String, String> code(
      List<String> template, Map<String, String> params, List<String> extra) throws IOException {
    checkSlots(template, params);
    var names = new TreeSet<>(extra);
    names.add(template.get(0));
    for (String part : template)
      if (!SLOT.matcher(part).find() && Files.isRegularFile(Path.of(part))) names.add(part);
    return hashes(names);
  }

  private static SortedMap<String, String> hashes(Set<String> names) throws IOException {
    var out = new TreeMap<String, String>();
    for (String name : names) out.put(name, Hash.of(Files.readAllBytes(locate(name))));
    return out;
  }

  /** A bare name is looked up like the operating system would, a path is used as is. */
  private static Path locate(String name) {
    var direct = Path.of(name);
    if (Files.isRegularFile(direct)) return direct;
    if (!name.contains("/"))
      for (String dir : System.getenv().getOrDefault("PATH", "").split(File.pathSeparator)) {
        var candidate = Path.of(dir.isEmpty() ? "." : dir, name);
        if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) return candidate;
      }
    throw new IllegalArgumentException("Cannot find " + name + " from the current directory");
  }

  private Map<String, Object> stamps() throws IOException {
    var out = new TreeMap<String, Object>();
    for (String name : bound.keySet())
      out.put(name, Files.readAttributes(locate(name), "size,lastModifiedTime,fileKey"));
    return out;
  }

  /** Re-hashes only when a file's size, time or inode moved during the run. */
  @Override
  public void checkUnchanged() throws IOException {
    var current = stamps();
    if (current.equals(stamps)) return;
    Workload.requireSame(bound, hashes(bound.keySet()));
    stamps = current;
  }

  List<String> arguments(long seed) {
    return template.stream()
        .map(
            part ->
                SLOT.matcher(part)
                    .replaceAll(
                        m ->
                            Matcher.quoteReplacement(
                                m.group(1).equals("seed") ? "" + seed : params.get(m.group(1)))))
        .toList();
  }

  @Override
  public Result run(long seed) throws Failure, InterruptedException {
    var builder = new ProcessBuilder(arguments(seed));
    builder.environment().keySet().retainAll(INHERITED);
    Process process;
    try {
      process = builder.start();
      RUNNING.add(process);
      process.getOutputStream().close();
    } catch (IOException e) {
      throw new Failure("could not start the program");
    }
    try {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
      var out = read(process, process.getInputStream(), true);
      var err = read(process, process.getErrorStream(), false);
      if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS))
        throw new Failure("timeout after " + timeoutSeconds + " s");
      byte[] stdout = await(out, deadline), stderr = await(err, deadline);
      if (stdout.length > Result.MAX_BYTES)
        throw new Failure("printed more than " + Result.MAX_BYTES + " bytes");
      if (process.exitValue() != 0) {
        String tail =
            new String(stderr, StandardCharsets.UTF_8).replaceAll("[\\p{Cntrl}\\s]+", " ");
        throw new Failure(("exit " + process.exitValue() + ": " + tail).strip());
      }
      try {
        return Result.parse(
            StandardCharsets.UTF_8
                .newDecoder()
                .decode(java.nio.ByteBuffer.wrap(stdout))
                .toString());
      } catch (IllegalArgumentException | CharacterCodingException e) {
        throw new Failure("unusable output: " + e.getMessage());
      }
    } finally {
      kill(process);
      RUNNING.remove(process);
    }
  }

  private static byte[] await(Future<byte[]> stream, long deadline)
      throws Failure, InterruptedException {
    try {
      return stream.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
    } catch (TimeoutException e) {
      throw new Failure("a background process kept the output open until the timeout");
    } catch (ExecutionException e) {
      throw new Failure("output could not be read");
    }
  }

  /** Keeps the head of stdout and stops a flood, or drains stderr keeping only its tail. */
  private static Future<byte[]> read(Process process, InputStream in, boolean head) {
    var task =
        new FutureTask<byte[]>(
            () -> {
              try (in) {
                if (head) {
                  byte[] kept = in.readNBytes(Result.MAX_BYTES + 1);
                  if (kept.length > Result.MAX_BYTES) kill(process);
                  return kept;
                }
                byte[] tail = new byte[0], chunk = new byte[8192];
                for (int n; (n = in.read(chunk)) >= 0; ) {
                  byte[] joined = Arrays.copyOf(tail, tail.length + n);
                  System.arraycopy(chunk, 0, joined, tail.length, n);
                  tail =
                      Arrays.copyOfRange(
                          joined, Math.max(0, joined.length - STDERR_TAIL), joined.length);
                }
                return tail;
              }
            });
    var thread = new Thread(task, "output");
    thread.setDaemon(true);
    thread.start();
    return task;
  }

  private static void kill(Process process) {
    process.descendants().forEach(ProcessHandle::destroyForcibly);
    process.destroyForcibly();
  }
}
