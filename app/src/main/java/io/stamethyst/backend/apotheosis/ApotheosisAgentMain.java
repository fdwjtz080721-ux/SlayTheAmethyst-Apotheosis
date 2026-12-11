package io.stamethyst.backend.apotheosis;

/** Entry point invoked by CommunicationMod through Android's app_process. */
public final class ApotheosisAgentMain {
    private ApotheosisAgentMain() {}

    private static native int runPython(
            String pythonLib, String pythonHome, String workingDirectory,
            String tempDirectory, String[] arguments);

    public static void main(String[] args) {
        if (args == null || args.length < 5) {
            System.err.println("ApotheosisAgentMain: expected libpython, home, cwd, tmp and Python argv");
            System.exit(126);
            return;
        }
        try {
            System.load(args[0]);
            String[] pythonArgs = new String[args.length - 4];
            System.arraycopy(args, 4, pythonArgs, 0, pythonArgs.length);
            int status = runPython(args[1], args[2], args[3], args[3], pythonArgs);
            System.exit(status);
        } catch (Throwable error) {
            error.printStackTrace(System.err);
            System.exit(126);
        }
    }
}
