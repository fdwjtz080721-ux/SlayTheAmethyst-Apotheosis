package io.stamethyst.compatmod.compatibility;

import com.evacipated.cardcrawl.modthespire.lib.SpirePatch2;
import com.megacrit.cardcrawl.screens.CardRewardScreen;

import java.lang.reflect.Field;

/**
 * CommunicationMod marks the chosen reward card as clicked, but its upstream
 * CARD_REWARD confirm handling is disabled. Once its card-hover patch has
 * processed that click and the vanilla proceed button becomes enabled, press
 * the button on the game thread.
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
            // CommunicationMod versions differ in when they clear the private doHover
            // flag. The selected reward card's own hitbox is the durable signal that
            // its synthetic click reached the game, so accept either signal.
            if (isCommunicationModCardChoicePending() || hasClickedRewardCard(__instance)) {
                pendingScreen = __instance;
            }
        }

        public static void Postfix(CardRewardScreen __instance) {
            if (__instance == null || pendingScreen != __instance) {
                return;
            }
            if (__instance.confirmButton == null
                || __instance.confirmButton.hb == null
                || __instance.confirmButton.isDisabled
                || __instance.confirmButton.hb.clicked) {
                return;
            }

            __instance.confirmButton.hb.clicked = true;
            pendingScreen = null;
            System.err.println(
                "[APOTHEOSIS-CARD-REWARD] pressed reward confirm button after AI card selection"
            );
        }
    }
}
