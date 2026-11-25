package main;

import action.ActionEngine;
import action.MonotonicClock;
import action.VstoneActionLifecycle;

public class App {
    public static void main(String[] args) throws Exception {
        ApplicationRuntime runtime = new ApplicationRuntime(
            ApplicationRuntime.robotType(Params.robotType),
            Params.port,
            type -> {
                VstoneActionLifecycle lifecycle = VstoneActionLifecycle.start(type, MonotonicClock.system());
                return new ApplicationRuntime.Lifecycle() {
                    @Override public ActionEngine engine() { return lifecycle.engine(); }
                    @Override public void close() { lifecycle.close(); }
                    @Override public void awaitShutdown() throws Exception { lifecycle.awaitShutdown(); }
                };
            },
            TCPServer::new);
        runtime.run();
    }
}
