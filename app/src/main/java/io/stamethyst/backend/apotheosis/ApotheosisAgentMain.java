package io.stamethyst.backend.apotheosis;

/** Entry point invoked by CommunicationMod through Android's app_process. */
public final class ApotheosisAgentMain {
    private ApotheosisAgentMain() {}

    private static native int runPython(
            String pythonLib, String pythonHome, String workingDirectory,
            String tempDirectory, String[] arguments);

    public static void main(String[] args) {
        if (args == null || args.length < 6) {
            System.err.println("ApotheosisAgentMain: expected libpython, home, cwd, tmp and Python argv");
            System.exit(126);
            return;
        }
        try {
            System.err.println("APOTHEOSIS_AGENT_STAGE:main-entered args=" + args.length);
            System.err.println("APOTHEOSIS_AGENT_STAGE:loading-native-shim " + args[0]);
            System.load(args[0]);
            System.err.println("APOTHEOSIS_AGENT_STAGE:native-shim-loaded");
            System.err.println("APOTHEOSIS_AGENT_STAGE:starting-python module=" +
                    (args.length > 6 ? args[6] : "<missing>"));
            String[] pythonArgs = new String[args.length - 5];
            System.arraycopy(args, 5, pythonArgs, 0, pythonArgs.length);
            int status = runPython(args[1], args[2], args[3], args[4], pythonArgs);
            System.err.println("APOTHEOSIS_AGENT_STAGE:python-exited status=" + status);
            System.exit(status);
        } catch (Throwable error) {
            error.printStackTrace(System.err);
            System.exit(126);
        }
    }
}
