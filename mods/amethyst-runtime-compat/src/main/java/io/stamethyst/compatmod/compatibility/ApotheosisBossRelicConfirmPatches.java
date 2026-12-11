package io.stamethyst.compatmod.compatibility;

import com.evacipated.cardcrawl.modthespire.lib.SpirePatch2;
import com.megacrit.cardcrawl.relics.AbstractRelic;
import com.megacrit.cardcrawl.screens.select.BossRelicSelectScreen;

import java.lang.reflect.Field;

/**
 * Completes the second touchscreen confirmation step for boss relics selected
 * by CommunicationMod. Human touchscreen selections remain two-step.
 */
public final class ApotheosisBossRelicConfirmPatches {
    private static final String COMMUNICATIONMOD_PATCH =
        "communicationmod.patches.AbstractRelicUpdatePatch";
    private static volatile Field doHoverField;
    private static volatile Field hoverRelicField;
    private static volatile boolean lookupAttempted;
    private static volatile boolean pendingAiSelection;

    private ApotheosisBossRelicConfirmPatches() {
    }

    private static void findCommunicationModFields() {
        if (lookupAttempted) {
            return;
        }
        synchronized (ApotheosisBossRelicConfirmPatches.class) {
            if (lookupAttempted) {
                return;
            }
            lookupAttempted = true;
            try {
                ClassLoader loader = ApotheosisBossRelicConfirmPatches.class.getClassLoader();
                Class<?> patch = Class.forName(COMMUNICATIONMOD_PATCH, false, loader);
                doHoverField = patch.getDeclaredField("doHover");
                hoverRelicField = patch.getDeclaredField("hoverRelic");
                doHoverField.setAccessible(true);
                hoverRelicField.setAccessible(true);
            } catch (Throwable t) {
                System.err.println(
                    "[APOTHEOSIS-BOSS-RELIC] CommunicationMod selection fields unavailable: "
                        + t.getClass().getSimpleName()
                );
            }
        }
    }

    private static boolean isAiSelecting(AbstractRelic relic) {
        findCommunicationModFields();
        if (doHoverField == null || hoverRelicField == null) {
            return false;
        }
        try {
            return doHoverField.getBoolean(null) && hoverRelicField.get(null) == relic;
        } catch (Throwable t) {
            System.err.println(
                "[APOTHEOSIS-BOSS-RELIC] unable to inspect AI selection: "
                    + t.getClass().getSimpleName()
            );
            return false;
        }
    }

    @SpirePatch2(
        clz = AbstractRelic.class,
        method = "update"
    )
    public static class DetectAiBossRelicClickPatch {
        public static void Prefix(AbstractRelic __instance) {
            if (__instance != null && isAiSelecting(__instance)) {
                pendingAiSelection = true;
            }
        }
    }

    @SpirePatch2(
        clz = BossRelicSelectScreen.class,
        method = "update"
    )
    public static class AutoConfirmAiBossRelicPatch {
        public static void Postfix(BossRelicSelectScreen __instance) {
            if (__instance == null || !pendingAiSelection || __instance.touchRelic == null) {
                return;
            }

            AbstractRelic selected = __instance.touchRelic;
            pendingAiSelection = false;
            selected.bossObtainLogic();
            System.err.println(
                "[APOTHEOSIS-BOSS-RELIC] automatically confirmed AI-selected boss relic: "
                    + selected.relicId
            );
        }
    }
}
