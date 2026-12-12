package io.stamethyst.compatmod.compatibility;

import com.evacipated.cardcrawl.modthespire.lib.SpirePatch2;
import com.megacrit.cardcrawl.screens.CardRewardScreen;

import java.lang.reflect.Field;

/**
 * CommunicationMod selects a reward card, but its CARD_REWARD confirmation
 * path is disabled for this external-agent input. Capture the selection while
 * cardSelectUpdate processes it, then set the proceed-button hitbox immediately
 * before the next CardRewardScreen.update. Setting it in cardSelectUpdate's
 * Postfix is too early: the button's hitbox update can clear the click before
 * the next frame processes it.
 */
public final class ApotheosisCardRewardConfirmPatches {
    private static final String COMMUNICATIONMOD_PATCH =
        "communicationmod.patches.CardRewardScreenPatch";
    private static volatile Field doHoverField;
    private static volatile boolean fieldLookupAttempted;
    private static CardRewardScreen pendingScreen;

    private ApotheosisCardRewardConfirmPatches() {
    }

    private static boolean isCommunicationModCardChoicePending() {
        Field field = getDoHoverField();
        if (field == null) {
            return false;
        }
        try {
            return field.getBoolean(null);
        } catch (Throwable t) {
            System.err.println(
                "[APOTHEOSIS-CARD-REWARD] unable to read CommunicationMod selection flag: "
                    + t.getClass().getSimpleName()
            );
            return false;
        }
    }

    private static Field getDoHoverField() {
        if (doHoverField != null || fieldLookupAttempted) {
            return doHoverField;
        }
        synchronized (ApotheosisCardRewardConfirmPatches.class) {
            if (doHoverField != null || fieldLookupAttempted) {
                return doHoverField;
            }
            fieldLookupAttempted = true;
            try {
                ClassLoader loader = ApotheosisCardRewardConfirmPatches.class.getClassLoader();
                Class<?> patchClass = Class.forName(COMMUNICATIONMOD_PATCH, false, loader);
                Field field = patchClass.getDeclaredField("doHover");
                field.setAccessible(true);
                doHoverField = field;
            } catch (Throwable t) {
                System.err.println(
                    "[APOTHEOSIS-CARD-REWARD] CommunicationMod patch not available: "
                        + t.getClass().getSimpleName()
                );
            }
        }
        return doHoverField;
    }

    private static boolean hasClickedRewardCard(CardRewardScreen screen) {
        if (screen == null || screen.rewardGroup == null) {
            return false;
        }
        for (com.megacrit.cardcrawl.cards.AbstractCard card : screen.rewardGroup) {
            if (card != null && card.hb != null && (card.hb.clicked || card.hb.clickStarted)) {
                return true;
            }
        }
        return false;
    }

    @SpirePatch2(
        clz = CardRewardScreen.class,
        method = "cardSelectUpdate"
    )
    public static class CommunicationModRewardSelectionPatch {
        public static void Prefix(CardRewardScreen __instance) {
            if (__instance == null) {
                return;
            }
            // CommunicationMod's pending flag is the primary signal. Also
            // accept the selected card hitbox for versions that clear doHover
            // before this patch runs.
            if (isCommunicationModCardChoicePending() || hasClickedRewardCard(__instance)) {
                pendingScreen = __instance;
            }
        }
    }

    @SpirePatch2(
        clz = CardRewardScreen.class,
        method = "update"
    )
    public static class ConfirmAiRewardSelectionPatch {
        public static void Prefix(CardRewardScreen __instance) {
            if (__instance == null || pendingScreen != __instance) {
                return;
            }
            if (__instance.confirmButton == null
                || __instance.confirmButton.hb == null
                || __instance.confirmButton.isDisabled) {
                // Keep the pending selection. The game may enable the button
                // on a later update; there is deliberately no timeout/cancel.
                return;
            }

            // This Prefix runs before CardRewardScreen's own update processes
            // the proceed button, so the click survives until the game handles it.
            __instance.confirmButton.hb.clicked = true;
            __instance.confirmButton.hb.clickStarted = false;
            pendingScreen = null;
            System.err.println(
                "[APOTHEOSIS-CARD-REWARD] queued proceed-button click on next game update"
            );
        }
    }
}
