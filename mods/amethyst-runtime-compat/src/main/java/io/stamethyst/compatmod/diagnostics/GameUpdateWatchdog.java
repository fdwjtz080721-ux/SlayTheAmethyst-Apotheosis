package io.stamethyst.compatmod.diagnostics;

import com.evacipated.cardcrawl.modthespire.lib.SpireInitializer;
import com.evacipated.cardcrawl.modthespire.lib.SpirePatch2;
import com.megacrit.cardcrawl.core.CardCrawlGame;

/**
 * Captures the game thread when a frame/update stops completing.
 *
 * The watchdog runs off the game thread, so it can still report a stack when a
 * CommunicationMod command or a screen update blocks the render thread.
 */
@SpireInitializer
public final class GameUpdateWatchdog {
    private static final long STALL_NANOS = 2_000_000_000L;
    private static volatile Thread gameThread;
    private static volatile long updateStartedNanos;
    private static volatile boolean stallReported;
    private static volatile boolean running;

    private GameUpdateWatchdog() {
    }

    public static void initialize() {
        if (running) {
            return;
        }
        running = true;
        Thread watchdog = new Thread(new Runnable() {
            @Override
            public void run() {
                while (running) {
                    try {
                        Thread.sleep(500L);
                    } catch (InterruptedException ignored) {
                        // Continue while the game is alive.
                    }
                    Thread target = gameThread;
                    long started = updateStartedNanos;
                    if (target == null || started == 0L) {
                        continue;
                    }
                    long elapsed = System.nanoTime() - started;
                    if (elapsed < STALL_NANOS || stallReported) {
                        continue;
                    }
                    stallReported = true;
                    StringBuilder report = new StringBuilder(2048);
                    report.append("[STS-GAME-WATCHDOG] update stalled for ")
                        .append(elapsed / 1_000_000L)
                        .append("ms; thread=")
                        .append(target.getName())
                        .append("; state=");
                    for (StackTraceElement frame : target.getStackTrace()) {
                        report.append("\n  at ").append(frame);
                    }
                    System.err.println(report.toString());
                }
            }
        }, "STS-Game-Update-Watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
        System.err.println("[STS-GAME-WATCHDOG] armed; stall threshold=2000ms");
    }

    private static void updateBegin() {
        gameThread = Thread.currentThread();
        updateStartedNanos = System.nanoTime();
        stallReported = false;
    }

    private static void updateEnd() {
        updateStartedNanos = 0L;
        stallReported = false;
    }

    @SpirePatch2(
        clz = CardCrawlGame.class,
        method = "update"
    )
    public static class CardCrawlGameUpdatePatch {
        public static void Prefix() {
            updateBegin();
        }

        public static void Postfix() {
            updateEnd();
        }
    }
}
