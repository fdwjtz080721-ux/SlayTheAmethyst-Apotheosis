package io.stamethyst.compatmod.compatibility;

import com.evacipated.cardcrawl.modthespire.lib.SpirePatch2;
import com.megacrit.cardcrawl.cards.AbstractCard;
import com.megacrit.cardcrawl.screens.CardRewardScreen;
import com.megacrit.cardcrawl.screens.select.BossRelicSelectScreen;

import java.lang.reflect.Field;

/**
 * Completes the second tap required by the game's touchscreen reward screens
 * after CommunicationMod has selected a reward.
 */
public final class ApotheosisCardRewardConfirmPatches {
    private static final String CARD_PATCH = "communicationmod.patches.CardRewardScreenPatch";
    private static final String RELIC_PATCH = "communicationmod.patches.AbstractRelicUpdatePatch";
    private static volatile Field cardDoHover;
    private static volatile Field cardHoverCard;
    private static volatile Field relicDoHover;
    private static volatile Field relicHover;
    private static volatile Field touchCardField;
    private static AbstractCard pendingCard;
    private static CardRewardScreen pendingCardScreen;
    private static boolean pendingBossConfirm;

    private ApotheosisCardRewardConfirmPatches() {}

    private static Field field(String className, String name) {
        try {
            Class<?> type = Class.forName(className, false,
                ApotheosisCardRewardConfirmPatches.class.getClassLoader());
            Field f = type.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean setTouchCard(CardRewardScreen screen, AbstractCard card) {
        try {
            if (touchCardField == null) {
                touchCardField = CardRewardScreen.class.getDeclaredField("touchCard");
                touchCardField.setAccessible(true);
            }
            touchCardField.set(screen, card);
            return true;
        } catch (Throwable error) {
            System.err.println("[APOTHEOSIS-CARD-REWARD] cannot set native touchCard: " + error);
            return false;
        }
    }

    private static AbstractCard getTouchCard(CardRewardScreen screen) {
        try {
            if (touchCardField == null) {
                touchCardField = CardRewardScreen.class.getDeclaredField("touchCard");
                touchCardField.setAccessible(true);
            }
            Object value = touchCardField.get(screen);
            return value instanceof AbstractCard ? (AbstractCard) value : null;
        } catch (Throwable error) {
            System.err.println("[APOTHEOSIS-CARD-REWARD] cannot read native touchCard: " + error);
            return null;
        }
    }

    private static boolean cardChoicePending() {
        try {
            if (cardDoHover == null) cardDoHover = field(CARD_PATCH, "doHover");
            if (cardHoverCard == null) cardHoverCard = field(CARD_PATCH, "hoverCard");
            return cardDoHover != null && cardHoverCard != null
                && cardDoHover.getBoolean(null) && cardHoverCard.get(null) instanceof AbstractCard;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static AbstractCard chosenCard() {
        try {
            if (cardHoverCard == null) cardHoverCard = field(CARD_PATCH, "hoverCard");
            Object value = cardHoverCard == null ? null : cardHoverCard.get(null);
            return value instanceof AbstractCard ? (AbstractCard) value : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean bossChoicePending() {
        try {
            if (relicDoHover == null) relicDoHover = field(RELIC_PATCH, "doHover");
            if (relicHover == null) relicHover = field(RELIC_PATCH, "hoverRelic");
            return relicDoHover != null && relicHover != null
                && relicDoHover.getBoolean(null) && relicHover.get(null) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @SpirePatch2(clz = CardRewardScreen.class, method = "cardSelectUpdate")
    public static class CaptureAiCard {
        public static void Prefix(CardRewardScreen __instance) {
            if (__instance != null && cardChoicePending()) {
                pendingCard = chosenCard();
                pendingCardScreen = __instance;
            }
        }

        public static void Postfix(CardRewardScreen __instance) {
            if (__instance == null || pendingCardScreen != __instance || pendingCard == null) return;
            // Reproduce the state the native touchscreen flow expects before its
            // confirm-button handler runs on the next game update.
            if (!setTouchCard(__instance, pendingCard)) {
                pendingCard = null;
                pendingCardScreen = null;
                return;
            }
            __instance.confirmButton.show();
            __instance.confirmButton.isDisabled = false;
            pendingCard.hb.clicked = false;
            pendingCard.hb.clickStarted = false;
            System.err.println("[APOTHEOSIS-CARD-REWARD] AI card selected; native confirm queued");
        }
    }

    @SpirePatch2(clz = CardRewardScreen.class, method = "update")
    public static class ConfirmAiCard {
        public static void Prefix(CardRewardScreen __instance) {
            if (__instance == null || pendingCardScreen != __instance || pendingCard == null) return;
            if (getTouchCard(__instance) == pendingCard && __instance.confirmButton != null
                && !__instance.confirmButton.isDisabled) {
                __instance.confirmButton.hb.clicked = true;
                __instance.confirmButton.hb.clickStarted = false;
                pendingCard = null;
                pendingCardScreen = null;
                System.err.println("[APOTHEOSIS-CARD-REWARD] automatically confirmed AI card");
            }
        }
    }

    @SpirePatch2(clz = BossRelicSelectScreen.class, method = "update")
    public static class CaptureAiBossRelic {
        public static void Prefix(BossRelicSelectScreen __instance) {
            if (__instance != null && bossChoicePending()) pendingBossConfirm = true;
        }

        public static void Postfix(BossRelicSelectScreen __instance) {
            if (__instance == null || !pendingBossConfirm || __instance.touchRelic == null
                || __instance.confirmButton == null || __instance.confirmButton.isDisabled) return;
            // Let the game's own update handler execute bossObtainLogic().
            __instance.confirmButton.hb.clicked = true;
            pendingBossConfirm = false;
            System.err.println("[APOTHEOSIS-BOSS-RELIC] automatically confirmed AI-selected boss relic");
        }
    }
}
