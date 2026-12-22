package io.github.servebench.render;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.util.List;

/**
 * 终端截图渲染器：把命令行输出渲染成带窗口装饰的 PNG。
 *
 * <p>渲染的是<b>真实运行输出</b>，因此图上的数字永远和仓库里的评测一致。
 * 只依赖 JDK 自带的 {@code java.desktop}。
 */
public final class TerminalImage {

    private static final Color BG = new Color(0x0D1117);
    private static final Color TITLE_BG = new Color(0x161B22);
    private static final Color FG = new Color(0xE6EDF3);
    private static final Color PROMPT = new Color(0x7EE787);
    private static final Color ACCENT = new Color(0x79C0FF);
    private static final Color WARN = new Color(0xFFA657);
    private static final Color ERROR = new Color(0xFF7B72);
    private static final Color MUTED = new Color(0x8B949E);

    private final int fontSize;
    private final String title;

    public TerminalImage(String title) {
        this(title, 16);
    }

    public TerminalImage(String title, int fontSize) {
        this.title = title;
        this.fontSize = fontSize;
    }

    /** 渲染为 PNG。 */
    public void render(List<String> lines, File out) throws IOException {
        System.setProperty("java.awt.headless", "true");

        File parent = out.getAbsoluteFile().getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("无法创建输出目录: " + parent);
        }

        Font font = pickFont(fontSize);
        BufferedImage probe = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB);
        Graphics2D pg = probe.createGraphics();
        pg.setFont(font);
        int lineHeight = (int) Math.round(pg.getFontMetrics().getHeight() * 1.25);
        int textWidth = 0;
        for (String line : lines) {
            textWidth = Math.max(textWidth, pg.getFontMetrics().stringWidth(line));
        }
        pg.dispose();

        int padding = 24;
        int titleBarHeight = 38;
        int width = textWidth + padding * 2;
        int height = titleBarHeight + lines.size() * lineHeight + padding * 2;

        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

        g.setColor(BG);
        g.fillRect(0, 0, width, height);

        g.setColor(TITLE_BG);
        g.fillRect(0, 0, width, titleBarHeight);
        int dotY = titleBarHeight / 2;
        int dotX = 20;
        Color[] dots = {new Color(0xFF5F56), new Color(0xFFBD2E), new Color(0x27C93F)};
        for (Color dot : dots) {
            g.setColor(dot);
            g.fillOval(dotX, dotY - 6, 12, 12);
            dotX += 20;
        }
        g.setFont(font.deriveFont((float) fontSize - 2));
        g.setColor(MUTED);
        FontMetrics titleMetrics = g.getFontMetrics();
        int titleX = (width - titleMetrics.stringWidth(title)) / 2;
        g.drawString(title, titleX, titleBarHeight / 2 + titleMetrics.getAscent() / 2 - 2);

        g.setFont(font);
        FontMetrics fm = g.getFontMetrics();
        int y = titleBarHeight + padding + fm.getAscent();
        for (String line : lines) {
            drawLine(g, line, padding, y, fm);
            y += lineHeight;
        }

        g.dispose();
        ImageIO.write(image, "png", out);
    }

    /** 按行内容选择颜色，让截图有语义层次。 */
    private void drawLine(Graphics2D g, String line, int x, int y, FontMetrics fm) {
        String trimmed = line.stripLeading();
        int indent = line.length() - trimmed.length();

        if (trimmed.startsWith("$ ")) {
            g.setColor(PROMPT);
            g.drawString("$ ", x + indent, y);
            g.setColor(FG);
            g.drawString(trimmed.substring(2), x + indent + fm.charWidth('M') * 2, y);
            return;
        }
        if (trimmed.startsWith("───") || trimmed.startsWith("═")) {
            g.setColor(new Color(0x30363D));
            g.drawString(line, x, y);
            return;
        }
        if (trimmed.startsWith("[FAIL]")) {
            g.setColor(ERROR);
            g.drawString(line, x, y);
            return;
        }
        if (trimmed.startsWith("[PASS]")) {
            g.setColor(PROMPT);
            g.drawString(line, x, y);
            return;
        }
        if (trimmed.startsWith("结论") || trimmed.startsWith("推理服务调度策略")
                || trimmed.startsWith("仿真器与指标") || trimmed.startsWith("策略")
                || trimmed.startsWith("负载：")) {
            g.setColor(ACCENT);
            g.drawString(line, x, y);
            return;
        }
        if (trimmed.startsWith("•")) {
            g.setColor(WARN);
            g.drawString(line, x, y);
            return;
        }
        g.setColor(FG);
        g.drawString(line, x, y);
    }

    /**
     * 选择可用的等宽字体。
     *
     * <p>等宽 CJK 字体（NSimSun）的 ASCII 恰好是汉字的一半宽度，中英混排才能真正对齐。
     */
    private Font pickFont(int size) {
        String[] candidates = {"NSimSun", "Sarasa Mono SC", "SimSun", "Microsoft YaHei UI"};
        for (String name : candidates) {
            Font font = new Font(name, Font.PLAIN, size);
            if (font.canDisplayUpTo("测试中文") == -1) {
                return font;
            }
        }
        return new Font(Font.MONOSPACED, Font.PLAIN, size);
    }
}
