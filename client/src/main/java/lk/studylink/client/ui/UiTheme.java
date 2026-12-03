package lk.studylink.client.ui;

import com.formdev.flatlaf.FlatClientProperties;
import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Image;
import java.awt.Insets;
import java.awt.RenderingHints;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Line2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.util.List;
import java.util.Locale;
import javax.swing.BorderFactory;
import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextField;
import javax.swing.UIManager;
import javax.swing.border.Border;

/**
 * Shared solid-colour palette, FlatLaf defaults, card containers, button styles, and crisp
 * vector icons for the StudyLink desktop UI. Pure presentation helper — contains no networking,
 * protocol, or business logic.
 */
public final class UiTheme {

    // Core palette
    public static final Color PRIMARY_BLUE = new Color(0x2563EB);
    public static final Color PRIMARY_BLUE_HOVER = new Color(0x1D4ED8);
    public static final Color HEADER_LIGHT_BLUE = new Color(0xE0F2FE);
    public static final Color HEADER_BORDER = new Color(0xBAE6FD);
    public static final Color SUCCESS_GREEN = new Color(0x15803D);
    public static final Color SUCCESS_GREEN_SOFT = new Color(0xDCFCE7);
    public static final Color ERROR_RED = new Color(0xB91C1C);
    public static final Color ERROR_RED_SOFT = new Color(0xFEE2E2);
    public static final Color ERROR_RED_BORDER = new Color(0xFECACA);
    public static final Color WARNING_AMBER = new Color(0xB45309);
    public static final Color WARNING_AMBER_SOFT = new Color(0xFEF3C7);
    public static final Color WARNING_AMBER_BORDER = new Color(0xFDE68A);
    public static final Color WORKSPACE_BG = new Color(0xF1F5F9);
    public static final Color SURFACE_WHITE = new Color(0xFFFFFF);
    public static final Color SURFACE_SUBTLE = new Color(0xF8FAFC);
    public static final Color TEXT_PRIMARY = new Color(0x1E293B);
    public static final Color TEXT_SECONDARY = new Color(0x475569);
    public static final Color TEXT_MUTED = new Color(0x64748B);
    public static final Color BORDER_SUBTLE = new Color(0xCBD5E1);
    public static final Color BORDER_LIGHT = new Color(0xE2E8F0);
    public static final Color SELECTED_BLUE = new Color(0xDBEAFE);
    public static final Color SELECTED_BLUE_BORDER = new Color(0x93C5FD);

    private static final Color[] AVATAR_PALETTE = {
            new Color(0x2563EB),
            new Color(0x0D9488),
            new Color(0x7C3AED),
            new Color(0x0284C7),
            new Color(0x15803D),
            new Color(0xD97706),
            new Color(0xDB2777),
            new Color(0x4F46E5)
    };

    private UiTheme() {
    }

    /**
     * Installs consistent FlatLaf Light defaults for corners, focus rings, tabs, tables, and
     * scrollbars. Safe to call after {@code FlatLightLaf.setup()}.
     */
    public static void installFlatLafDefaults() {
        UIManager.put("Component.arc", 10);
        UIManager.put("Button.arc", 10);
        UIManager.put("TextComponent.arc", 8);
        UIManager.put("ProgressBar.arc", 8);
        UIManager.put("ScrollBar.thumbArc", 999);
        UIManager.put("ScrollBar.width", 10);
        UIManager.put("ScrollBar.showButtons", false);

        UIManager.put("Component.focusWidth", 2);
        UIManager.put("Component.innerFocusWidth", 0);
        UIManager.put("Component.focusColor", PRIMARY_BLUE);
        UIManager.put("Component.borderColor", BORDER_SUBTLE);
        UIManager.put("Component.focusedBorderColor", PRIMARY_BLUE);

        UIManager.put("Panel.background", WORKSPACE_BG);
        UIManager.put("Label.foreground", TEXT_PRIMARY);
        UIManager.put("TextField.background", SURFACE_WHITE);
        UIManager.put("TextArea.background", SURFACE_WHITE);
        UIManager.put("ComboBox.background", SURFACE_WHITE);

        UIManager.put("TabbedPane.tabHeight", 38);
        UIManager.put("TabbedPane.tabInsets", new Insets(6, 16, 6, 16));
        UIManager.put("TabbedPane.selectedBackground", SURFACE_WHITE);
        UIManager.put("TabbedPane.selectedForeground", PRIMARY_BLUE);
        UIManager.put("TabbedPane.underlineColor", PRIMARY_BLUE);
        UIManager.put("TabbedPane.hoverColor", BORDER_LIGHT);
        UIManager.put("TabbedPane.contentAreaColor", BORDER_LIGHT);
        UIManager.put("TabbedPane.showTabSeparators", false);

        UIManager.put("Table.background", SURFACE_WHITE);
        UIManager.put("Table.foreground", TEXT_PRIMARY);
        UIManager.put("Table.selectionBackground", SELECTED_BLUE);
        UIManager.put("Table.selectionForeground", TEXT_PRIMARY);
        UIManager.put("Table.gridColor", BORDER_LIGHT);
        UIManager.put("TableHeader.background", SURFACE_SUBTLE);
        UIManager.put("TableHeader.foreground", TEXT_SECONDARY);
        UIManager.put("TableHeader.bottomSeparatorColor", BORDER_LIGHT);

        UIManager.put("List.background", SURFACE_WHITE);
        UIManager.put("List.foreground", TEXT_PRIMARY);
        UIManager.put("List.selectionBackground", SELECTED_BLUE);
        UIManager.put("List.selectionForeground", TEXT_PRIMARY);

        UIManager.put("ProgressBar.foreground", PRIMARY_BLUE);
        UIManager.put("ProgressBar.background", BORDER_LIGHT);
        UIManager.put("ProgressBar.selectionForeground", SURFACE_WHITE);
        UIManager.put("ProgressBar.selectionBackground", TEXT_PRIMARY);
    }

    // ---------------------------------------------------------------------------------------------
    // Card & input styling
    // ---------------------------------------------------------------------------------------------

    static JPanel createCardPanel(BorderLayout layout, int padV, int padH) {
        JPanel card = new JPanel(layout);
        styleCard(card, padV, padH);
        return card;
    }

    static void styleCard(JPanel panel, int padV, int padH) {
        panel.setBackground(SURFACE_WHITE);
        panel.setOpaque(true);
        panel.setBorder(BorderFactory.createCompoundBorder(
                new RoundedLineBorder(BORDER_LIGHT, 10),
                BorderFactory.createEmptyBorder(padV, padH, padV, padH)
        ));
    }

    static JLabel sectionTitle(String text) {
        JLabel label = new JLabel(text);
        label.setFont(label.getFont().deriveFont(Font.BOLD, 14f));
        label.setForeground(TEXT_PRIMARY);
        label.setBorder(BorderFactory.createEmptyBorder(0, 0, 0, 4));
        return label;
    }

    static JLabel fieldCaption(String text, JComponent target) {
        JLabel label = new JLabel(text);
        label.setFont(label.getFont().deriveFont(Font.PLAIN, 12f));
        label.setForeground(TEXT_SECONDARY);
        if (target != null) {
            label.setLabelFor(target);
        }
        return label;
    }

    static void styleTextField(JTextField field, int height) {
        field.setBackground(SURFACE_WHITE);
        field.setForeground(TEXT_PRIMARY);
        field.putClientProperty(FlatClientProperties.STYLE, "arc: 8; margin: 4,8,4,8");
        Dimension pref = field.getPreferredSize();
        field.setPreferredSize(new Dimension(pref.width, Math.max(height, pref.height)));
    }

    static void styleScrollPane(JScrollPane scrollPane) {
        scrollPane.setBorder(new RoundedLineBorder(BORDER_LIGHT, 8));
        scrollPane.getViewport().setBackground(SURFACE_WHITE);
        scrollPane.getVerticalScrollBar().setUnitIncrement(20);
    }

    static JLabel createBadgeLabel(String text, Color bg, Color fg) {
        JLabel label = new JLabel(text);
        label.setOpaque(true);
        label.setBackground(bg);
        label.setForeground(fg);
        label.setFont(label.getFont().deriveFont(Font.BOLD, 11f));
        label.setBorder(BorderFactory.createEmptyBorder(2, 8, 2, 8));
        return label;
    }

    // ---------------------------------------------------------------------------------------------
    // Button styles
    // ---------------------------------------------------------------------------------------------

    static void stylePrimaryButton(JButton button) {
        button.putClientProperty(FlatClientProperties.STYLE,
                "arc: 10; background: #2563EB; foreground: #FFFFFF; "
                        + "hoverBackground: #1D4ED8; pressedBackground: #1E40AF; "
                        + "disabledBackground: #CBD5E1; disabledText: #64748B; "
                        + "borderColor: #2563EB; focusedBorderColor: #1E40AF; "
                        + "margin: 5,12,5,12; font: bold");
        button.setBackground(PRIMARY_BLUE);
        button.setForeground(SURFACE_WHITE);
    }

    static void styleSuccessButton(JButton button) {
        button.putClientProperty(FlatClientProperties.STYLE,
                "arc: 10; background: #15803D; foreground: #FFFFFF; "
                        + "hoverBackground: #166534; pressedBackground: #14532D; "
                        + "disabledBackground: #CBD5E1; disabledText: #64748B; "
                        + "borderColor: #15803D; focusedBorderColor: #14532D; "
                        + "margin: 5,12,5,12; font: bold");
        button.setBackground(SUCCESS_GREEN);
        button.setForeground(SURFACE_WHITE);
    }

    static void styleDangerButton(JButton button) {
        button.putClientProperty(FlatClientProperties.STYLE,
                "arc: 10; background: #B91C1C; foreground: #FFFFFF; "
                        + "hoverBackground: #991B1B; pressedBackground: #7F1D1D; "
                        + "disabledBackground: #CBD5E1; disabledText: #64748B; "
                        + "borderColor: #B91C1C; focusedBorderColor: #7F1D1D; "
                        + "margin: 5,12,5,12; font: bold");
        button.setBackground(ERROR_RED);
        button.setForeground(SURFACE_WHITE);
    }

    static void styleSoftDangerButton(JButton button) {
        button.putClientProperty(FlatClientProperties.STYLE,
                "arc: 10; background: #FEE2E2; foreground: #B91C1C; "
                        + "hoverBackground: #FECACA; pressedBackground: #FCA5A5; "
                        + "disabledBackground: #F1F5F9; disabledText: #94A3B8; "
                        + "borderColor: #FECACA; focusedBorderColor: #B91C1C; "
                        + "margin: 5,12,5,12; font: bold");
        button.setBackground(ERROR_RED_SOFT);
        button.setForeground(ERROR_RED);
    }

    static void styleWarningSoftButton(JButton button) {
        button.putClientProperty(FlatClientProperties.STYLE,
                "arc: 10; background: #FEF3C7; foreground: #B45309; "
                        + "hoverBackground: #FDE68A; pressedBackground: #FCD34D; "
                        + "disabledBackground: #F1F5F9; disabledText: #94A3B8; "
                        + "borderColor: #FDE68A; focusedBorderColor: #B45309; "
                        + "margin: 5,12,5,12; font: bold");
        button.setBackground(WARNING_AMBER_SOFT);
        button.setForeground(WARNING_AMBER);
    }

    static void styleNeutralButton(JButton button) {
        button.putClientProperty(FlatClientProperties.STYLE,
                "arc: 10; background: #F8FAFC; foreground: #1E293B; "
                        + "hoverBackground: #E2E8F0; pressedBackground: #CBD5E1; "
                        + "disabledBackground: #F8FAFC; disabledText: #94A3B8; "
                        + "borderColor: #CBD5E1; focusedBorderColor: #2563EB; "
                        + "margin: 5,12,5,12");
        button.setBackground(SURFACE_SUBTLE);
        button.setForeground(TEXT_PRIMARY);
    }

    static void styleSoftPrimaryButton(JButton button) {
        button.putClientProperty(FlatClientProperties.STYLE,
                "arc: 10; background: #DBEAFE; foreground: #1D4ED8; "
                        + "hoverBackground: #BFDBFE; pressedBackground: #93C5FD; "
                        + "disabledBackground: #F1F5F9; disabledText: #94A3B8; "
                        + "borderColor: #93C5FD; focusedBorderColor: #2563EB; "
                        + "margin: 5,12,5,12; font: bold");
        button.setBackground(SELECTED_BLUE);
        button.setForeground(PRIMARY_BLUE_HOVER);
    }

    // ---------------------------------------------------------------------------------------------
    // Crisp vector icons (Graphics2D, zero external assets)
    // ---------------------------------------------------------------------------------------------

    static List<Image> appWindowIcons() {
        return List.of(renderIconToImage(appIcon(16)), renderIconToImage(appIcon(32)));
    }

    private static Image renderIconToImage(Icon icon) {
        BufferedImage img = new BufferedImage(icon.getIconWidth(), icon.getIconHeight(), BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        icon.paintIcon(null, g, 0, 0);
        g.dispose();
        return img;
    }

    static Icon appIcon(int size) {
        return new VectorIcon(size, size, (g, w, h) -> {
            g.setColor(PRIMARY_BLUE);
            g.fill(new RoundRectangle2D.Float(0, 0, w, h, w * 0.28f, h * 0.28f));
            g.setColor(SURFACE_WHITE);
            float pad = w * 0.22f;
            float mid = w * 0.5f;
            g.setStroke(new BasicStroke(Math.max(1.5f, w * 0.08f), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            // Minimal open-book / collaboration glyph
            g.draw(new RoundRectangle2D.Float(pad, pad * 1.05f, mid - pad, h - pad * 2.1f, 3f, 3f));
            g.draw(new RoundRectangle2D.Float(mid, pad * 1.05f, w - pad - mid, h - pad * 2.1f, 3f, 3f));
        });
    }

    static Icon studyRoomTabIcon(Color color) {
        return new VectorIcon(16, 16, (g, w, h) -> {
            g.setColor(color);
            g.setStroke(new BasicStroke(1.6f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g.draw(new RoundRectangle2D.Float(2, 2.5f, 12, 8.5f, 3.5f, 3.5f));
            g.draw(new Line2D.Float(5f, 11f, 3.5f, 14f));
            g.draw(new Line2D.Float(3.5f, 14f, 7.5f, 11f));
        });
    }

    static Icon findServerTabIcon(Color color) {
        return new VectorIcon(16, 16, (g, w, h) -> {
            g.setColor(color);
            g.setStroke(new BasicStroke(1.6f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g.draw(new Ellipse2D.Float(2.5f, 2.5f, 8.5f, 8.5f));
            g.draw(new Line2D.Float(10f, 10f, 13.5f, 13.5f));
        });
    }

    static Icon sharedFilesTabIcon(Color color) {
        return new VectorIcon(16, 16, (g, w, h) -> {
            g.setColor(color);
            g.setStroke(new BasicStroke(1.5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g.draw(new RoundRectangle2D.Float(2, 4.5f, 12, 9, 2.5f, 2.5f));
            g.draw(new Line2D.Float(2f, 5.5f, 4f, 2.8f));
            g.draw(new Line2D.Float(4f, 2.8f, 7.5f, 2.8f));
            g.draw(new Line2D.Float(7.5f, 2.8f, 8.8f, 4.5f));
        });
    }

    static Icon overviewTabIcon(Color color) {
        return new VectorIcon(16, 16, (g, w, h) -> {
            g.setColor(color);
            g.setStroke(new BasicStroke(1.5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g.draw(new RoundRectangle2D.Float(2.2f, 2.2f, 5, 5, 1.8f, 1.8f));
            g.draw(new RoundRectangle2D.Float(8.8f, 2.2f, 5, 5, 1.8f, 1.8f));
            g.draw(new RoundRectangle2D.Float(2.2f, 8.8f, 5, 5, 1.8f, 1.8f));
            g.draw(new RoundRectangle2D.Float(8.8f, 8.8f, 5, 5, 1.8f, 1.8f));
        });
    }

    static Icon lockIcon(int size, Color color) {
        return new VectorIcon(size, size, (g, w, h) -> {
            g.setColor(color);
            g.setStroke(new BasicStroke(Math.max(1.4f, w * 0.1f), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            float bodyTop = h * 0.45f;
            float bodyH = h * 0.45f;
            float bodyW = w * 0.68f;
            float bodyX = (w - bodyW) / 2f;
            g.draw(new RoundRectangle2D.Float(bodyX, bodyTop, bodyW, bodyH, 3f, 3f));
            float shackleW = w * 0.42f;
            float shackleX = (w - shackleW) / 2f;
            g.drawArc(Math.round(shackleX), Math.round(h * 0.14f), Math.round(shackleW), Math.round(h * 0.56f), 0, 180);
        });
    }

    static Icon serverNodeIcon(int size, Color color) {
        return new VectorIcon(size, size, (g, w, h) -> {
            g.setColor(color);
            g.setStroke(new BasicStroke(1.4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g.draw(new RoundRectangle2D.Float(2, 2.5f, w - 4, h * 0.34f, 2.5f, 2.5f));
            g.draw(new RoundRectangle2D.Float(2, h * 0.54f, w - 4, h * 0.34f, 2.5f, 2.5f));
            g.fill(new Ellipse2D.Float(w - 6, 4.5f, 2.2f, 2.2f));
            g.fill(new Ellipse2D.Float(w - 6, h * 0.54f + 2f, 2.2f, 2.2f));
        });
    }

    static Icon statusDotIcon(int size, Color color) {
        return new VectorIcon(size, size, (g, w, h) -> {
            g.setColor(color);
            g.fill(new Ellipse2D.Float(1, 1, w - 2, h - 2));
        });
    }

    static Icon fileBadgeIcon(String filename) {
        boolean isPdf = filename != null && filename.toLowerCase(Locale.ROOT).endsWith(".pdf");
        Color bg = isPdf ? ERROR_RED_SOFT : SELECTED_BLUE;
        Color fg = isPdf ? ERROR_RED : PRIMARY_BLUE;
        String label = isPdf ? "PDF" : "TXT";
        return new VectorIcon(30, 20, (g, w, h) -> {
            g.setColor(bg);
            g.fill(new RoundRectangle2D.Float(0, 1, w, h - 2, 6, 6));
            g.setColor(fg);
            g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 9));
            FontMetrics fm = g.getFontMetrics();
            int tx = (w - fm.stringWidth(label)) / 2;
            int ty = (h - fm.getHeight()) / 2 + fm.getAscent();
            g.drawString(label, tx, ty);
        });
    }

    static Icon avatarIcon(String displayName, int size) {
        String initials = initialsOf(displayName);
        int idx = Math.abs(displayName == null ? 0 : displayName.toLowerCase(Locale.ROOT).hashCode())
                % AVATAR_PALETTE.length;
        Color bg = AVATAR_PALETTE[idx];
        return new VectorIcon(size, size, (g, w, h) -> {
            g.setColor(bg);
            g.fill(new Ellipse2D.Float(0, 0, w, h));
            g.setColor(SURFACE_WHITE);
            g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, Math.max(10, Math.round(size * 0.42f))));
            FontMetrics fm = g.getFontMetrics();
            int tx = (w - fm.stringWidth(initials)) / 2;
            int ty = (h - fm.getHeight()) / 2 + fm.getAscent();
            g.drawString(initials, tx, ty);
        });
    }

    static String initialsOf(String displayName) {
        if (displayName == null || displayName.isBlank()) {
            return "?";
        }
        String[] parts = displayName.trim().split("\\s+");
        if (parts.length == 1) {
            return parts[0].substring(0, 1).toUpperCase(Locale.ROOT);
        }
        return (parts[0].substring(0, 1) + parts[parts.length - 1].substring(0, 1)).toUpperCase(Locale.ROOT);
    }

    // ---------------------------------------------------------------------------------------------
    // Helper border & vector icon
    // ---------------------------------------------------------------------------------------------

    static final class RoundedLineBorder implements Border {
        private final Color color;
        private final int arc;

        RoundedLineBorder(Color color, int arc) {
            this.color = color;
            this.arc = arc;
        }

        @Override
        public void paintBorder(Component c, Graphics g, int x, int y, int width, int height) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setColor(color);
                g2.drawRoundRect(x, y, width - 1, height - 1, arc, arc);
            } finally {
                g2.dispose();
            }
        }

        @Override
        public Insets getBorderInsets(Component c) {
            return new Insets(1, 1, 1, 1);
        }

        @Override
        public boolean isBorderOpaque() {
            return false;
        }
    }

    @FunctionalInterface
    private interface IconPainter {
        void paint(Graphics2D g, int w, int h);
    }

    private static final class VectorIcon implements Icon {
        private final int width;
        private final int height;
        private final IconPainter painter;

        VectorIcon(int width, int height, IconPainter painter) {
            this.width = width;
            this.height = height;
            this.painter = painter;
        }

        @Override
        public void paintIcon(Component c, Graphics g, int x, int y) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.translate(x, y);
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
                painter.paint(g2, width, height);
            } finally {
                g2.dispose();
            }
        }

        @Override
        public int getIconWidth() {
            return width;
        }

        @Override
        public int getIconHeight() {
            return height;
        }
    }
}
