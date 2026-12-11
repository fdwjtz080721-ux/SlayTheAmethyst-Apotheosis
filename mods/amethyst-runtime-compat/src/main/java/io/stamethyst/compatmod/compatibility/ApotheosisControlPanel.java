package io.stamethyst.compatmod.compatibility;

import basemod.BaseMod;
import basemod.interfaces.PostUpdateSubscriber;
import basemod.interfaces.RenderSubscriber;
import com.badlogic.gdx.graphics.Color;
import com.badlogic.gdx.graphics.g2d.SpriteBatch;
import com.megacrit.cardcrawl.core.CardCrawlGame;
import com.megacrit.cardcrawl.core.Settings;
import com.megacrit.cardcrawl.dungeons.AbstractDungeon;
import com.megacrit.cardcrawl.helpers.FontHelper;
import com.megacrit.cardcrawl.helpers.ImageMaster;
import com.megacrit.cardcrawl.helpers.input.InputHelper;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Touch control for Apotheosis Greedy. The agent connection remains resident so it can
 * follow the live run, but autoplay is OFF until the player explicitly enables it here.
 */
public final class ApotheosisControlPanel implements RenderSubscriber, PostUpdateSubscriber {
    private static final String ADVISOR_CLASS = "selfsts.bridge.Advisor";
    private static final float WIDTH = 286.0F;
    private static final float HEIGHT = 82.0F;
    private static final Color PANEL = new Color(0.02F, 0.02F, 0.02F, 0.78F);
    private static final Color OFF = new Color(0.78F, 0.78F, 0.78F, 1.0F);
    private static final Color ON = new Color(0.35F, 1.0F, 0.48F, 1.0F);
    private static volatile Field autoplay;
    private static volatile boolean lookupDone;
    private static volatile boolean warned;
    private static volatile Method liveMethod;

    private ApotheosisControlPanel() {}

    public static void initialize() {
        // Fail closed: the game always starts under the player's control.
        setEnabled(false);
        BaseMod.subscribe(new ApotheosisControlPanel());
    }

    private static Field autoplayField() {
        if (autoplay != null || lookupDone) return autoplay;
        synchronized (ApotheosisControlPanel.class) {
            if (autoplay != null || lookupDone) return autoplay;
            try {
                ClassLoader[] loaders = new ClassLoader[] {
                    ApotheosisControlPanel.class.getClassLoader(),
                    Thread.currentThread().getContextClassLoader(),
                    ClassLoader.getSystemClassLoader()
                };
                Class<?> advisor = null;
                for (ClassLoader loader : loaders) {
                    if (loader == null) continue;
                    try {
                        advisor = Class.forName(ADVISOR_CLASS, false, loader);
                        break;
                    } catch (ClassNotFoundException ignored) {
                        // ModTheSpire may expose the bridge through a sibling mod class loader.
                    }
                }
                if (advisor == null) {
                    advisor = Class.forName(ADVISOR_CLASS);
                }
                Field field = advisor.getField("autoplay");
                field.setAccessible(true);
                autoplay = field;
                lookupDone = true;
            } catch (Throwable error) {
                if (!warned) {
                    warned = true;
                    System.err.println("[APOTHEOSIS-CONTROL] Advisor not available: "
                        + error.getClass().getSimpleName());
                }
            }
        }
        return autoplay;
    }

    private static boolean connected() {
        try {
            Field field = autoplayField();
            if (field == null) return false;
            Method method = liveMethod;
            if (method == null) {
                Class<?> advisor = field.getDeclaringClass();
                method = advisor.getDeclaredMethod("live");
                method.setAccessible(true);
                liveMethod = method;
            }
            return Boolean.TRUE.equals(method.invoke(null));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean inGame() {
        return CardCrawlGame.mode == CardCrawlGame.GameMode.GAMEPLAY
            && AbstractDungeon.player != null && CardCrawlGame.dungeon != null;
    }

    private static boolean enabled() {
        Field field = autoplayField();
        if (field == null) return false;
        try {
            return field.getBoolean(null);
        } catch (Throwable error) {
            return false;
        }
    }

    private static void setEnabled(boolean value) {
        Field field = autoplayField();
        if (field == null) return;
        try {
            field.setBoolean(null, value);
            System.err.println("[APOTHEOSIS-CONTROL] player set Greedy autoplay " + (value ? "ON" : "OFF"));
        } catch (Throwable error) {
            System.err.println("[APOTHEOSIS-CONTROL] could not change autoplay: "
                + error.getClass().getSimpleName());
        }
    }

    private static float panelX() { return 18.0F * Settings.scale; }
    private static float panelY() { return Settings.HEIGHT - 112.0F * Settings.scale; }
    private static float panelW() { return WIDTH * Settings.scale; }
    private static float panelH() { return HEIGHT * Settings.scale; }

    @Override
    public void receivePostUpdate() {
        if (!inGame() || autoplayField() == null || !InputHelper.justClickedLeft) return;
        float x = InputHelper.mX;
        float y = Settings.HEIGHT - InputHelper.mY;
        float left = panelX() + 142.0F * Settings.scale;
        float bottom = panelY() + 10.0F * Settings.scale;
        float right = panelX() + panelW() - 10.0F * Settings.scale;
        float top = panelY() + panelH() - 10.0F * Settings.scale;
        if (x >= left && x <= right && y >= bottom && y <= top) {
            setEnabled(!enabled());
            // The overlay owns this tap; do not let the game click the control underneath it.
            InputHelper.justClickedLeft = false;
            InputHelper.justReleasedClickLeft = false;
        }
    }

    @Override
    public void receiveRender(SpriteBatch sb) {
        if (!inGame() || autoplayField() == null) return;
        float x = panelX();
        float y = panelY();
        float w = panelW();
        float h = panelH();
        boolean on = enabled();
        sb.setColor(PANEL);
        sb.draw(ImageMaster.WHITE_SQUARE_IMG, x, y, w, h);
        sb.setColor(on ? ON : OFF);
        sb.draw(ImageMaster.WHITE_SQUARE_IMG, x + 142.0F * Settings.scale,
            y + 10.0F * Settings.scale, w - 152.0F * Settings.scale,
            h - 20.0F * Settings.scale);
        sb.setColor(Color.WHITE);
        FontHelper.renderFontCentered(sb, FontHelper.tipHeaderFont,
            "Apotheosis Greedy", x + 12.0F * Settings.scale,
            y + h - 22.0F * Settings.scale, Color.GOLD);
        FontHelper.renderFontCentered(sb, FontHelper.tipBodyFont,
            on ? "AI：已开启" : "AI：已关闭",
            x + 74.0F * Settings.scale, y + 39.0F * Settings.scale,
            on ? ON : OFF);
        boolean online = connected();
        FontHelper.renderFontCentered(sb, FontHelper.tipBodyFont,
            online ? "后端连接正常" : "等待 AI 连接",
            x + 74.0F * Settings.scale, y + 17.0F * Settings.scale,
            online ? ON : OFF);
        FontHelper.renderFontCentered(sb, FontHelper.tipBodyFont,
            on ? "关闭 AI" : "开启 AI",
            x + 214.0F * Settings.scale, y + 29.0F * Settings.scale,
            Color.BLACK);
        sb.setColor(Color.WHITE);
    }
}
