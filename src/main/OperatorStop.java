package main;

import java.io.IOException;
import java.io.Reader;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

final class OperatorStop {
    static final int MAX_LINE_CHARS = 64;
    private final Reader input;
    private final Consumer<String> output;
    private final Supplier<List<String>> evidence;
    private final Object markers = new Object();
    private final Object control = new Object();
    private volatile boolean requested;
    private volatile boolean finished;
    private boolean announced;
    private Throwable inputFailure;
    private Throwable announcementFailure;

    OperatorStop(Reader input, Consumer<String> output, Supplier<List<String>> evidence) {
        this.input = input;
        this.output = output;
        this.evidence = evidence;
    }

    static Reader terminal(String[] args, Supplier<Reader> console) {
        if (args.length == 0) return null;
        if (args.length != 1 || !"--operator-console".equals(args[0])) {
            throw new IllegalArgumentException("Usage: RobotController.jar [--operator-console]");
        }
        Reader reader = console.get();
        if (reader == null) throw new IllegalArgumentException("--operator-console requires an interactive terminal");
        return reader;
    }

    void run(ApplicationRuntime runtime) throws Exception {
        Thread reader = new Thread(() -> listen(runtime), "robotcontroller-operator-console");
        reader.setDaemon(true);
        reader.start();

        Throwable runtimeFailure = null;
        try {
            runtime.run(this::ready);
        } catch (Throwable ex) {
            runtimeFailure = ex;
        }
        synchronized (control) { finished = true; }
        synchronized (markers) {
            Throwable failure = combine(inputFailure, runtimeFailure);
            if (requested) announce();
            failure = combine(failure, announcementFailure);
            try {
                printEvidence("FINAL");
            } catch (RuntimeException | Error ex) {
                failure = combine(failure, ex);
            }
            try {
                output.accept(failure == null ? "APP_STOPPED" : "STOP_FAILED");
            } catch (RuntimeException | Error ex) {
                failure = combine(failure, ex);
            }
            if (failure instanceof Error) throw (Error) failure;
            if (failure != null) throw (Exception) failure;
        }
    }

    private void listen(ApplicationRuntime runtime) {
        try {
            while (!finished) {
                if (readStop()) {
                    request(runtime, null);
                    return;
                }
            }
        } catch (IOException | RuntimeException ex) {
            request(runtime, ex);
        }
    }

    private boolean readStop() throws IOException {
        StringBuilder line = new StringBuilder(MAX_LINE_CHARS + 1);
        boolean overflow = false;
        while (true) {
            int ch = input.read();
            if (ch == -1) throw new IOException("Operator console reached EOF before STOP");
            if (ch == '\n') break;
            if (line.length() < MAX_LINE_CHARS + 1) line.append((char) ch);
            else overflow = true;
        }
        int length = line.length();
        if (length > 0 && line.charAt(length - 1) == '\r') line.setLength(length - 1);
        return !overflow && "STOP".contentEquals(line);
    }

    private void request(ApplicationRuntime runtime, Throwable failure) {
        synchronized (control) {
            if (finished || requested) return;
            inputFailure = failure;
            requested = true;
        }
        runtime.requestStop();
        synchronized (markers) { announce(); }
    }

    private void ready() {
        synchronized (markers) {
            if (requested) return;
            printEvidence("STARTUP");
            if (!requested) output.accept("READY");
        }
    }

    private void announce() {
        if (announced) return;
        announced = true;
        try {
            output.accept("STOP_REQUESTED");
        } catch (RuntimeException | Error ex) {
            announcementFailure = ex;
        }
    }

    private void printEvidence(String stage) {
        for (String line : evidence.get()) output.accept(stage + " " + line);
    }

    private static Throwable combine(Throwable first, Throwable next) {
        if (first == null) return next;
        if (next != null && first != next) first.addSuppressed(next);
        return first;
    }
}
