package main;

import action.ActionEngine;
import action.MonotonicClock;
import action.VstoneActionLifecycle;
import action.VstoneLifecycleEvidence;
import java.io.Console;
import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.file.Paths;

public class App {
    public static void main(String[] args) throws Exception {
        Reader terminal;
        Params.Settings settings;
        try {
            terminal = OperatorStop.terminal(args, () -> {
                Console console = System.console();
                return console == null ? null : console.reader();
            });
            settings = Params.Settings.load(Paths.get("System.properties"));
        } catch (RuntimeException ex) {
            try { System.err.println("START_FAILED"); }
            catch (RuntimeException output) { ex.addSuppressed(output); }
            throw ex;
        }
        VstoneLifecycleEvidence evidence = terminal == null ? null : new VstoneLifecycleEvidence();
        ApplicationRuntime runtime = new ApplicationRuntime(
            ApplicationRuntime.robotType(settings.robotType),
            settings.port,
            type -> {
                VstoneActionLifecycle lifecycle = VstoneActionLifecycle.start(type, MonotonicClock.system(), evidence);
                return new ApplicationRuntime.Lifecycle() {
                    @Override public ActionEngine engine() { return lifecycle.engine(); }
                    @Override public void close() { lifecycle.close(); }
                    @Override public void awaitShutdown() throws Exception { lifecycle.awaitShutdown(); }
                };
            },
            TCPServer::new);
        if (terminal == null) runtime.run();
        else new OperatorStop(terminal, App::printMarker, evidence::snapshot).run(runtime);
    }

    private static void printMarker(String message) {
        System.out.println(message);
        if (System.out.checkError()) throw new UncheckedIOException(new IOException("Operator output failed"));
    }
}
