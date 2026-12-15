package com.ytstream.launcher;

import javax.swing.BorderFactory;
import javax.swing.UIDefaults;
import javax.swing.UIManager;
import javax.swing.border.Border;
import java.awt.Color;
import java.awt.Font;

public final class Theme {

    public static final Color BG = new Color(0x0b0f14);
    public static final Color PANEL = new Color(0x111820);
    public static final Color FIELD = new Color(0x0d141b);
    public static final Color LOG_BG = new Color(0x060a0e);
    public static final Color FG = new Color(0xd7e1ea);
    public static final Color DIM = new Color(0x7d8b99);
    public static final Color ACCENT = new Color(0xfcee0a);
    public static final Color CYAN = new Color(0x00f0ff);
    public static final Color RED = new Color(0xff3355);
    public static final Color GREEN = new Color(0x3dff95);
    public static final Color AMBER = new Color(0xffb020);
    public static final Color BORDER = new Color(0x1d2a36);
    public static final Color BUTTON = new Color(0x182430);
    public static final Color BUTTON_HOVER = new Color(0x22323f);

    private Theme() {
    }

    public static void apply() {
        Font ui = new Font("Segoe UI", Font.PLAIN, 13);
        Font mono = new Font(Font.MONOSPACED, Font.PLAIN, 13);

        UIDefaults d = new UIDefaults();
        d.put("Panel.background", BG);
        d.put("Panel.foreground", FG);
        d.put("OptionPane.background", BG);
        d.put("OptionPane.messageForeground", FG);
        d.put("ScrollPane.background", BG);
        d.put("Viewport.background", LOG_BG);
        d.put("Viewport.foreground", FG);
        d.put("Label.background", BG);
        d.put("Label.foreground", FG);
        d.put("Label.font", ui);
        d.put("Button.background", BUTTON);
        d.put("Button.foreground", FG);
        d.put("Button.disabledText", new Color(0x4a5763));
        d.put("Button.font", ui);
        d.put("TextField.background", FIELD);
        d.put("TextField.foreground", FG);
        d.put("TextField.caretForeground", ACCENT);
        d.put("TextField.selectionBackground", ACCENT);
        d.put("TextField.selectionForeground", Color.BLACK);
        d.put("TextField.font", ui);
        d.put("TextArea.background", LOG_BG);
        d.put("TextArea.foreground", new Color(0xc3d2df));
        d.put("TextArea.caretForeground", ACCENT);
        d.put("TextArea.selectionBackground", new Color(0x2a3b4a));
        d.put("TextArea.selectionForeground", Color.WHITE);
        d.put("TextArea.font", mono);
        d.put("CheckBox.background", BG);
        d.put("CheckBox.foreground", FG);
        d.put("CheckBox.font", ui);
        d.put("CheckBox.selectionBackground", ACCENT);
        d.put("CheckBox.selectionForeground", Color.BLACK);
        d.put("ToolTip.background", PANEL);
        d.put("ToolTip.foreground", FG);
        d.put("control", BG);
        d.put("controlText", FG);
        d.put("text", FIELD);
        d.put("textText", FG);
        d.put("nimbusBase", PANEL);
        d.put("nimbusBlueGrey", PANEL);
        d.put("info", PANEL);
        d.put("infoText", FG);
        d.put("white", FG);

        try {
            UIManager.setLookAndFeel(UIManager.getCrossPlatformLookAndFeelClassName());
        } catch (Exception ignored) {
        }
        for (Object key : d.keySet()) {
            UIManager.put(key, d.get(key));
        }
    }

    public static Border line() {
        return BorderFactory.createLineBorder(BORDER);
    }

    public static Border input() {
        return BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(BORDER),
                BorderFactory.createEmptyBorder(5, 8, 5, 8));
    }
}
