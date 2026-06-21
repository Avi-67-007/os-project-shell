import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public class Main {

    private static final List<String> BUILTIN_NAMES =
            List.of("echo", "exit", "cd", "pwd", "type", "jobs");

    private static final List<Job> backgroundJobs = new ArrayList<>();

    private static int nextJobNumber() {
        int highest = 0;
        for (Job job : backgroundJobs) {
            highest = Math.max(highest, job.number());
        }
        return highest + 1;
    }

    private record Job(int number, long pid, String command, Process process) {}

    private static void reapJobs() {
        int totalJobs = backgroundJobs.size();
        List<Job> stillRunning = new ArrayList<>();

        for (int i = 0; i < totalJobs; i++) {
            Job job = backgroundJobs.get(i);
            String marker =
                    i == totalJobs - 1 ? "+"
                            : i == totalJobs - 2 ? "-"
                            : " ";

            if (job.process().isAlive()) {
                stillRunning.add(job);
            } else {
                System.out.println(
                        "[" + job.number() + "]" + marker + "  "
                                + String.format("%-24s", "Done")
                                + job.command()
                );
            }
        }

        backgroundJobs.clear();
        backgroundJobs.addAll(stillRunning);
    }

    public static void main(String[] args) throws Exception {
        Path currentDirectory = Path.of("").toAbsolutePath().normalize();

        enableRawMode();
        try {
            runShell(currentDirectory);
        } finally {
            disableRawMode();
        }
    }

    private static void runShell(Path currentDirectory) throws Exception {

        while (true) {
            reapJobs();

            System.out.print("$ ");
            System.out.flush();

            String command = readCommandLine();

            if (command == null) {
                break;
            }

            // Check for pipeline before parsing as a single command
            List<String> pipelineSegments = splitOnPipe(command);

            if (pipelineSegments.size() > 1) {
                executePipeline(pipelineSegments, currentDirectory);
                continue;
            }

            CommandLine commandLine = parseCommandLine(command);
            commandLine = commandLine.resolveOutputFile(currentDirectory);

            if (commandLine.errorFile() != null) {
                if (!commandLine.appendError() || !Files.exists(commandLine.errorFile())) {
                    Files.writeString(commandLine.errorFile(), "");
                }
            }

            List<String> commandParts = commandLine.arguments();

            if (commandParts.isEmpty()) {
                continue;
            }

            String commandName = commandParts.get(0);

            if (commandName.equals("exit")) {
                return;
            }

            if (commandName.equals("echo")) {
                writeLine(
                        String.join(" ", commandParts.subList(1, commandParts.size())),
                        commandLine.outputFile(),
                        commandLine.appendOutput()
                );
                continue;
            }

            if (commandName.equals("jobs")) {
                int totalJobs = backgroundJobs.size();
                List<Job> stillRunning = new ArrayList<>();

                for (int i = 0; i < totalJobs; i++) {
                    Job job = backgroundJobs.get(i);
                    String marker =
                            i == totalJobs - 1 ? "+"
                                    : i == totalJobs - 2 ? "-"
                                    : " ";

                    if (job.process().isAlive()) {
                        System.out.println(
                                "[" + job.number() + "]" + marker + "  "
                                        + String.format("%-24s", "Running")
                                        + job.command() + " &"
                        );
                        stillRunning.add(job);
                    } else {
                        System.out.println(
                                "[" + job.number() + "]" + marker + "  "
                                        + String.format("%-24s", "Done")
                                        + job.command()
                        );
                    }
                }

                backgroundJobs.clear();
                backgroundJobs.addAll(stillRunning);
                continue;
            }

            if (commandName.equals("pwd")) {
                writeLine(
                        currentDirectory.toString(),
                        commandLine.outputFile(),
                        commandLine.appendOutput()
                );
                continue;
            }

            if (commandName.equals("cd") && commandParts.size() > 1) {

                String directory = commandParts.get(1);

                String resolvedDirectory =
                        directory.equals("~") ? System.getenv("HOME") : directory;

                Path directoryPath = Path.of(resolvedDirectory);

                Path targetDirectory =
                        directoryPath.isAbsolute()
                                ? directoryPath.normalize()
                                : currentDirectory.resolve(directoryPath).normalize();

                if (Files.isDirectory(targetDirectory)) {
                    currentDirectory = targetDirectory;
                } else {
                    System.out.println(
                            "cd: " + directory + ": No such file or directory"
                    );
                }
                continue;
            }


            if (commandName.equals("type") && commandParts.size() > 1) {

                String targetCommand = commandParts.get(1);

                if (isBuiltin(targetCommand)) {

                    writeLine(
                            targetCommand + " is a shell builtin",
                            commandLine.outputFile(),
                            commandLine.appendOutput()
                    );

                } else {

                    String executablePath = findExecutable(targetCommand);

                    if (executablePath != null) {

                        writeLine(
                                targetCommand + " is " + executablePath,
                                commandLine.outputFile(),
                                commandLine.appendOutput()
                        );

                    } else {

                        writeLine(
                                targetCommand + ": not found",
                                commandLine.outputFile(),
                                commandLine.appendOutput()
                        );
                    }
                }

                continue;
            }


            String executablePath = findExecutable(commandName);

            if (executablePath != null) {

                Process process =
                        new ProcessBuilder(commandParts)

                                .directory(currentDirectory.toFile())

                                .redirectInput(ProcessBuilder.Redirect.INHERIT)

                                .redirectOutput(
                                        commandLine.outputFile() == null

                                                ? ProcessBuilder.Redirect.INHERIT

                                                : commandLine.appendOutput()

                                                ? ProcessBuilder.Redirect.appendTo(
                                                        commandLine.outputFile().toFile()
                                                )

                                                : ProcessBuilder.Redirect.to(
                                                        commandLine.outputFile().toFile()
                                                )
                                )

                                .redirectError(
                                        commandLine.errorFile() == null

                                                ? ProcessBuilder.Redirect.INHERIT

                                                : commandLine.appendError()

                                                ? ProcessBuilder.Redirect.appendTo(
                                                        commandLine.errorFile().toFile()
                                                )

                                                : ProcessBuilder.Redirect.to(
                                                        commandLine.errorFile().toFile()
                                                )
                                )

                                .start();

                if (commandLine.background()) {
                    int jobNumber = nextJobNumber();
                    String jobCommand = String.join(" ", commandLine.arguments());
                    backgroundJobs.add(new Job(jobNumber, process.pid(), jobCommand, process));
                    System.out.println("[" + jobNumber + "] " + process.pid());
                } else {
                    process.waitFor();
                }
                continue;
            }

            System.out.println(commandName + ": command not found");
        }
    }


    /**
     * Split a raw command string on unquoted '|' characters.
     * Returns a list of segment strings (one per pipeline stage).
     * If no pipe is found, returns a single-element list.
     */
    private static List<String> splitOnPipe(String command) {
        List<String> segments = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inSingleQuotes = false;
        boolean inDoubleQuotes = false;

        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);

            if (inSingleQuotes) {
                if (c == '\'') inSingleQuotes = false;
                else current.append(c);
                continue;
            }

            if (inDoubleQuotes) {
                if (c == '"') {
                    inDoubleQuotes = false;
                } else if (c == '\\' && i + 1 < command.length()
                        && "\"\\$`".indexOf(command.charAt(i + 1)) != -1) {
                    current.append(command.charAt(i + 1));
                    i++;
                } else {
                    current.append(c);
                }
                continue;
            }

            if (c == '\'') { inSingleQuotes = true; continue; }
            if (c == '"')  { inDoubleQuotes = true;  continue; }

            if (c == '\\' && i + 1 < command.length()) {
                current.append(command.charAt(i + 1));
                i++;
                continue;
            }

            if (c == '|') {
                segments.add(current.toString().trim());
                current.setLength(0);
                continue;
            }

            current.append(c);
        }

        segments.add(current.toString().trim());
        return segments;
    }


    /**
     * Execute a pipeline that may contain builtins and/or external commands.
     *
     * When ALL stages are external commands we use ProcessBuilder.startPipeline,
     * which wires up real OS-level anonymous pipes.  This is critical for commands
     * like "tail -f" that line-buffer to a pipe fd but would block-buffer when their
     * stdout is captured as a Java InputStream.
     *
     * When builtins are present we fall back to Java PipedStreams with pump threads,
     * because builtins run inside the JVM and cannot be handed an OS file descriptor.
     */
    private static void executePipeline(List<String> segments, Path currentDirectory)
            throws Exception {

        int n = segments.size();

        // Parse every segment up front so we can bail early on errors.
        List<List<String>> allArgs = new ArrayList<>();
        for (String seg : segments) {
            List<String> args = parseArguments(seg);
            if (args.isEmpty()) {
                System.err.println("sh: empty pipeline segment");
                return;
            }
            String cmd = args.get(0);
            if (!isBuiltin(cmd) && findExecutable(cmd) == null) {
                System.err.println(cmd + ": command not found");
                return;
            }
            allArgs.add(args);
        }

        // Fast path: no builtins → hand everything to the OS via startPipeline.
        boolean anyBuiltin = allArgs.stream()
                .anyMatch(a -> isBuiltin(a.get(0)));

        if (!anyBuiltin) {
            executePipelineExternal(allArgs, currentDirectory);
            return;
        }

        // Slow path: at least one builtin → Java pipes + threads.
        executePipelineMixed(allArgs, n, currentDirectory);
    }

    /** All-external pipeline: use ProcessBuilder.startPipeline for real OS pipes. */
    private static void executePipelineExternal(
            List<List<String>> allArgs, Path currentDirectory) throws Exception {

        int n = allArgs.size();
        List<ProcessBuilder> builders = new ArrayList<>();

        for (int i = 0; i < n; i++) {
            ProcessBuilder pb = new ProcessBuilder(allArgs.get(i))
                    .directory(currentDirectory.toFile())
                    .redirectError(ProcessBuilder.Redirect.INHERIT);

            if (i == 0)     pb.redirectInput(ProcessBuilder.Redirect.INHERIT);
            if (i == n - 1) pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);

            builders.add(pb);
        }

        List<Process> processes = ProcessBuilder.startPipeline(builders);

        // When a process exits, kill only upstream processes (those before it).
        // Never kill downstream processes — they may still be consuming buffered
        // data or haven't printed yet.
        // e.g. in "ls | tail | head | grep": when head exits it should kill
        // tail+ls upstream, but must NOT kill grep downstream.
        for (int idx = 0; idx < n; idx++) {
            final int     stageIdx = idx;
            final Process proc     = processes.get(idx);
            Thread watcher = new Thread(() -> {
                try {
                    proc.waitFor();
                    for (int k = 0; k < stageIdx; k++) {
                        Process p = processes.get(k);
                        if (p.isAlive()) p.destroyForcibly();
                    }
                } catch (InterruptedException ignored) {}
            });
            watcher.setDaemon(true);
            watcher.start();
        }

        // Wait for the last process (the one writing to the terminal).
        processes.get(n - 1).waitFor();
        // Clean up any stragglers.
        for (Process p : processes) {
            if (p.isAlive()) p.destroyForcibly();
        }
    }

    /** Mixed pipeline (has at least one builtin): Java PipedStreams + threads. */
    private static void executePipelineMixed(
            List<List<String>> allArgs, int n, Path currentDirectory) throws Exception {

        // Build inter-stage Java pipes.
        PipedOutputStream[] pipeOut = new PipedOutputStream[n - 1];
        PipedInputStream[]  pipeIn  = new PipedInputStream[n - 1];
        for (int i = 0; i < n - 1; i++) {
            pipeOut[i] = new PipedOutputStream();
            pipeIn[i]  = new PipedInputStream(pipeOut[i], 65536);
        }

        List<Process> allProcesses = new ArrayList<>();
        List<Thread>  threads      = new ArrayList<>();

        for (int i = 0; i < n; i++) {
            final int          stageIndex = i;
            final List<String> args       = allArgs.get(i);
            final String       cmdName    = args.get(0);

            final InputStream  stageIn  = (stageIndex == 0)     ? System.in    : pipeIn[stageIndex - 1];
            final OutputStream stageOut = (stageIndex == n - 1) ? System.out   : pipeOut[stageIndex];

            Thread t;

            if (isBuiltin(cmdName)) {
                t = new Thread(() -> {
                    PrintStream ps = (stageOut == System.out)
                            ? System.out
                            : new PrintStream(stageOut, true);
                    try {
                        runBuiltinInPipeline(cmdName, args, ps, currentDirectory);
                    } catch (Exception e) {
                        System.err.println("sh: builtin error: " + e.getMessage());
                    } finally {
                        if (stageOut != System.out) {
                            try { stageOut.close(); } catch (IOException ignored) {}
                        } else {
                            ps.flush();
                        }
                    }
                });

            } else {
                final InputStream  capturedIn  = stageIn;
                final OutputStream capturedOut = stageOut;

                t = new Thread(() -> {
                    try {
                        ProcessBuilder pb = new ProcessBuilder(args)
                                .directory(currentDirectory.toFile())
                                .redirectError(ProcessBuilder.Redirect.INHERIT);

                        if (capturedIn  == System.in)  pb.redirectInput(ProcessBuilder.Redirect.INHERIT);
                        if (capturedOut == System.out) pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);

                        Process proc = pb.start();
                        synchronized (allProcesses) { allProcesses.add(proc); }

                        Thread pumpInThread = null;
                        if (capturedIn != System.in) {
                            pumpInThread = pump(capturedIn, proc.getOutputStream(), true);
                        }

                        Thread pumpOutThread = null;
                        if (capturedOut != System.out) {
                            pumpOutThread = pump(proc.getInputStream(), capturedOut, true);
                        }

                        proc.waitFor();

                        synchronized (allProcesses) {
                            for (Process p : allProcesses) {
                                if (p != proc && p.isAlive()) p.destroyForcibly();
                            }
                        }

                        if (pumpInThread  != null) pumpInThread.join();
                        if (pumpOutThread != null) pumpOutThread.join();

                    } catch (Exception e) {
                        System.err.println("sh: process error: " + e.getMessage());
                    } finally {
                        if (capturedOut != System.out) {
                            try { capturedOut.close(); } catch (IOException ignored) {}
                        }
                    }
                });
            }

            threads.add(t);
        }

        for (Thread t : threads) t.start();
        for (Thread t : threads) t.join();
    }

    /** Copy all bytes from src to dst, then optionally close dst. */
    private static Thread pump(InputStream src, OutputStream dst, boolean closeDst) {
        Thread t = new Thread(() -> {
            try {
                byte[] buf = new byte[8192];
                int read;
                while ((read = src.read(buf)) != -1) {
                    dst.write(buf, 0, read);
                }
                dst.flush();
            } catch (IOException ignored) {
                // Broken pipe is normal when the reader exits early (e.g. head).
            } finally {
                if (closeDst) {
                    try { dst.close(); } catch (IOException ignored) {}
                }
            }
        });
        t.setDaemon(true);
        t.start();
        return t;
    }

    /**
     * Execute a builtin command, sending its output to the given PrintStream.
     * stdin is not consumed by any current builtin so we ignore it here.
     */
    private static void runBuiltinInPipeline(
            String cmdName,
            List<String> args,
            PrintStream out,
            Path currentDirectory
    ) throws Exception {

        switch (cmdName) {
            case "echo" -> out.println(
                    String.join(" ", args.subList(1, args.size()))
            );
            case "pwd" -> out.println(currentDirectory.toString());
            case "type" -> {
                if (args.size() > 1) {
                    String target = args.get(1);
                    if (isBuiltin(target)) {
                        out.println(target + " is a shell builtin");
                    } else {
                        String ep = findExecutable(target);
                        if (ep != null) {
                            out.println(target + " is " + ep);
                        } else {
                            out.println(target + ": not found");
                        }
                    }
                }
            }
            // cd/exit/jobs inside a pipeline don't make much sense but handle gracefully.
            case "cd"   -> { /* no output */ }
            case "exit" -> { /* ignore */ }
            case "jobs" -> { /* no output in pipeline context */ }
        }
    }


    private static String readCommandLine() throws IOException {
        StringBuilder buffer = new StringBuilder();

        while (true) {
            int input = System.in.read();

            if (input == -1) {
                return null;
            }

            char c = (char) input;

            if (c == '\n' || c == '\r') {
                System.out.print("\r\n");
                System.out.flush();
                return buffer.toString();
            }

            if (c == '\t') {
                handleTabCompletion(buffer);
                continue;
            }

            if (c == 127 || c == 8) {
                if (buffer.length() > 0) {
                    buffer.deleteCharAt(buffer.length() - 1);
                    System.out.print("\b \b");
                    System.out.flush();
                }
                continue;
            }

            buffer.append(c);
            System.out.print(c);
            System.out.flush();
        }
    }


    private static void handleTabCompletion(StringBuilder buffer) {

        String prefix = buffer.toString();

        if (prefix.isEmpty() || prefix.contains(" ")) {
            return;
        }

        List<String> matches = new ArrayList<>();
        for (String builtin : BUILTIN_NAMES) {
            if (builtin.startsWith(prefix)) {
                matches.add(builtin);
            }
        }

        if (matches.size() == 1) {
            String completion = matches.get(0).substring(prefix.length()) + " ";
            buffer.append(completion);
            System.out.print(completion);
            System.out.flush();
        } else {
            System.out.print((char) 7);
            System.out.flush();
        }
    }


    private static void enableRawMode() throws IOException, InterruptedException {
        new ProcessBuilder("stty", "-icanon", "-echo")
                .inheritIO()
                .start()
                .waitFor();
    }


    private static void disableRawMode() throws IOException, InterruptedException {
        new ProcessBuilder("stty", "icanon", "echo")
                .inheritIO()
                .start()
                .waitFor();
    }


    private static CommandLine parseCommandLine(String command) {

        List<String> arguments = parseArguments(command);

        boolean background = false;

        if (!arguments.isEmpty()
                && arguments.get(arguments.size() - 1).equals("&")) {

            background = true;

            arguments =
                    new ArrayList<>(arguments.subList(0, arguments.size() - 1));
        }

        Path outputFile = null;
        Path errorFile = null;
        boolean appendOutput = false;
        boolean appendError = false;


        for (int i = 0; i < arguments.size(); i++) {

            String argument = arguments.get(i);


            if ((argument.equals(">") || argument.equals("1>"))
                    && i + 1 < arguments.size()) {

                outputFile = Path.of(arguments.get(i + 1));

                arguments =
                        new ArrayList<>(arguments.subList(0, i));

                break;
            }


            if ((argument.equals(">>") || argument.equals("1>>"))
                    && i + 1 < arguments.size()) {

                outputFile = Path.of(arguments.get(i + 1));

                appendOutput = true;

                arguments =
                        new ArrayList<>(arguments.subList(0, i));

                break;
            }


            if (argument.equals("2>>")
                    && i + 1 < arguments.size()) {

                errorFile = Path.of(arguments.get(i + 1));

                appendError = true;

                arguments =
                        new ArrayList<>(arguments.subList(0, i));

                break;
            }


            if (argument.equals("2>")
                    && i + 1 < arguments.size()) {

                errorFile = Path.of(arguments.get(i + 1));

                arguments =
                        new ArrayList<>(arguments.subList(0, i));

                break;
            }
        }


        return new CommandLine(
                arguments,
                outputFile,
                errorFile,
                appendOutput,
                appendError,
                background
        );
    }


    private static List<String> parseArguments(String command) {
        List<String> arguments = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inSingleQuotes = false;
        boolean inDoubleQuotes = false;
        boolean hasToken = false;

        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);

            if (inSingleQuotes) {
                if (c == '\'') {
                    inSingleQuotes = false;
                } else {
                    current.append(c);
                }
                continue;
            }

            if (inDoubleQuotes) {
                if (c == '"') {
                    inDoubleQuotes = false;
                } else if (c == '\\' && i + 1 < command.length()
                        && "\"\\$`".indexOf(command.charAt(i + 1)) != -1) {
                    current.append(command.charAt(i + 1));
                    i++;
                } else {
                    current.append(c);
                }
                continue;
            }

            if (c == '\'') {
                inSingleQuotes = true;
                hasToken = true;
                continue;
            }

            if (c == '"') {
                inDoubleQuotes = true;
                hasToken = true;
                continue;
            }

            if (c == '\\' && i + 1 < command.length()) {
                current.append(command.charAt(i + 1));
                i++;
                hasToken = true;
                continue;
            }

            if (Character.isWhitespace(c)) {
                if (hasToken) {
                    arguments.add(current.toString());
                    current.setLength(0);
                    hasToken = false;
                }
                continue;
            }

            current.append(c);
            hasToken = true;
        }

        if (hasToken) {
            arguments.add(current.toString());
        }

        return arguments;
    }


    private static void writeLine(
            String line,
            Path outputFile,
            boolean append
    ) throws Exception {

        if (outputFile == null) {
            System.out.println(line);
            return;
        }

        try (PrintStream output =
                     new PrintStream(
                             new FileOutputStream(
                                     outputFile.toFile(),
                                     append
                             )
                     )) {

            output.println(line);
        }
    }


    private record CommandLine(
            List<String> arguments,
            Path outputFile,
            Path errorFile,
            boolean appendOutput,
            boolean appendError,
            boolean background
    ) {

        private CommandLine resolveOutputFile(Path currentDirectory) {

            Path resolvedOutput = outputFile;

            if (outputFile != null && !outputFile.isAbsolute()) {
                resolvedOutput =
                        currentDirectory.resolve(outputFile).normalize();
            }


            Path resolvedError = errorFile;

            if (errorFile != null && !errorFile.isAbsolute()) {
                resolvedError =
                        currentDirectory.resolve(errorFile).normalize();
            }


            return new CommandLine(
                    arguments,
                    resolvedOutput,
                    resolvedError,
                    appendOutput,
                    appendError,
                    background
            );
        }
    }


    private static boolean isBuiltin(String commandName) {

        return commandName.equals("echo")
                || commandName.equals("exit")
                || commandName.equals("cd")
                || commandName.equals("pwd")
                || commandName.equals("type")
                || commandName.equals("jobs");
    }


    private static String findExecutable(String commandName) {

        String pathEnv = System.getenv("PATH");

        if (pathEnv == null || pathEnv.isEmpty()) {
            return null;
        }


        for (String directory : pathEnv.split(File.pathSeparator)) {

            Path executablePath =
                    Path.of(directory, commandName);


            if (Files.isRegularFile(executablePath)
                    && Files.isExecutable(executablePath)) {

                return executablePath.toString();
            }
        }

        return null;
    }

}