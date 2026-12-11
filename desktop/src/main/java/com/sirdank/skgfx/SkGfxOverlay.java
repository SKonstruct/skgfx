package com.sirdank.skgfx;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL13.GL_TEXTURE0;
import static org.lwjgl.opengl.GL13.glActiveTexture;
import static org.lwjgl.opengl.GL20.glUseProgram;

/**
 * The frame-rate counter ("FPS 55/110": game fps, then shown fps with frame generation).
 * Immediate-mode quads from a 5x7 font over whatever framebuffer is bound: no textures, shaders or
 * fonts, so it works with or without the pipeline.
 */
final class SkGfxOverlay {
    private static final int GLYPH_WIDTH = 5, GLYPH_HEIGHT = 7;

    /** One string of seven 5-bit rows per character; only what the counter prints. */
    private static final String[][] FONT = {
        {"0", "01110", "10001", "10011", "10101", "11001", "10001", "01110"},
        {"1", "00100", "01100", "00100", "00100", "00100", "00100", "01110"},
        {"2", "01110", "10001", "00001", "00010", "00100", "01000", "11111"},
        {"3", "11110", "00001", "00001", "01110", "00001", "00001", "11110"},
        {"4", "00010", "00110", "01010", "10010", "11111", "00010", "00010"},
        {"5", "11111", "10000", "11110", "00001", "00001", "10001", "01110"},
        {"6", "00110", "01000", "10000", "11110", "10001", "10001", "01110"},
        {"7", "11111", "00001", "00010", "00100", "01000", "01000", "01000"},
        {"8", "01110", "10001", "10001", "01110", "10001", "10001", "01110"},
        {"9", "01110", "10001", "10001", "01111", "00001", "00010", "01100"},
        {"/", "00001", "00010", "00010", "00100", "01000", "01000", "10000"},
        {"F", "11111", "10000", "10000", "11110", "10000", "10000", "10000"},
        {"P", "11110", "10001", "10001", "11110", "10000", "10000", "10000"},
        {"S", "01111", "10000", "10000", "01110", "00001", "00001", "11110"},
        {" ", "00000", "00000", "00000", "00000", "00000", "00000", "00000"},
    };

    /** Built once: the counter draws on every present. */
    private static final java.util.Map<Character, String[]> GLYPHS = new java.util.HashMap<>();

    private static final String[] BLANK;

    static {
        for (String[] entry : FONT)
            GLYPHS.put(entry[0].charAt(0), java.util.Arrays.copyOfRange(entry, 1, 1 + GLYPH_HEIGHT));
        BLANK = GLYPHS.get(' ');
    }

    private SkGfxOverlay() {}

    /** Shared: do not modify. Blanks for a character the font lacks. */
    static String[] glyph(char c) {
        return GLYPHS.getOrDefault(c, BLANK);
    }

    static int textWidth(String text) {
        return text.isEmpty() ? 0 : text.length() * (GLYPH_WIDTH + 1) - 1;
    }

    /** Bigger windows get a bigger counter. */
    static int cellSize(int windowHeight) {
        return Math.max(2, Math.round(windowHeight / 540f));
    }

    /**
     * Leaves the game's GL state as it was (attributes, matrices, matrix mode and program are saved
     * and restored).
     */
    static void draw(String text, int width, int height, boolean generating) {
        if (text == null || text.isEmpty()) return;
        int cell = cellSize(height);
        int margin = cell * 2;
        int pad = cell * 2;
        int boxWidth = textWidth(text) * cell + pad * 2;
        int boxHeight = GLYPH_HEIGHT * cell + pad * 2;
        int top = height - margin;
        int left = (width - boxWidth) / 2;

        int savedProgram = glGetInteger(org.lwjgl.opengl.GL20.GL_CURRENT_PROGRAM);
        int savedMatrixMode = glGetInteger(GL_MATRIX_MODE);
        glPushAttrib(GL_ENABLE_BIT
                | GL_COLOR_BUFFER_BIT
                | GL_CURRENT_BIT
                | GL_VIEWPORT_BIT
                | GL_TRANSFORM_BIT
                | GL_TEXTURE_BIT
                | GL_SCISSOR_BIT
                | GL_LIGHTING_BIT
                | GL_DEPTH_BUFFER_BIT);
        glMatrixMode(GL_PROJECTION);
        glPushMatrix();
        glLoadIdentity();
        glOrtho(0, width, 0, height, -1, 1);
        glMatrixMode(GL_MODELVIEW);
        glPushMatrix();
        glLoadIdentity();
        try {
            glViewport(0, 0, width, height);
            glUseProgram(0);
            for (int unit = 2; unit >= 0; unit--) {
                glActiveTexture(GL_TEXTURE0 + unit);
                glDisable(GL_TEXTURE_2D);
                // Fixed-function: enabled higher-dimension targets win over 2D.
                glDisable(GL_TEXTURE_1D);
                glDisable(org.lwjgl.opengl.GL12.GL_TEXTURE_3D);
                glDisable(org.lwjgl.opengl.GL13.GL_TEXTURE_CUBE_MAP);
            }
            glDisable(GL_DEPTH_TEST);
            glDisable(GL_STENCIL_TEST);
            glDisable(GL_SCISSOR_TEST);
            glDisable(GL_CULL_FACE);
            glDisable(GL_LIGHTING);
            glDisable(GL_FOG);
            glDisable(GL_ALPHA_TEST);
            glEnable(GL_BLEND);
            glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
            org.lwjgl.opengl.GL14.glBlendEquation(org.lwjgl.opengl.GL14.GL_FUNC_ADD);
            glColorMask(true, true, true, true);

            glBegin(GL_QUADS);
            glColor4f(0f, 0f, 0f, 0.55f);
            quad(left, top - boxHeight, boxWidth, boxHeight);
            // Dark shadow keeps the glyphs crisp over any picture; green while frames are generated, else
            // white.
            for (int pass = 0; pass < 2; pass++) {
                int shift = pass == 0 ? 1 : 0;
                if (pass == 0) glColor4f(0f, 0f, 0f, 0.8f);
                else if (generating) glColor4f(0.45f, 1f, 0.55f, 1f);
                else glColor4f(1f, 1f, 1f, 1f);
                for (int i = 0; i < text.length(); i++) {
                    String[] rows = glyph(text.charAt(i));
                    int x = left + pad + i * (GLYPH_WIDTH + 1) * cell + shift;
                    for (int row = 0; row < GLYPH_HEIGHT; row++) {
                        for (int col = 0; col < GLYPH_WIDTH; col++) {
                            if (rows[row].charAt(col) == '1')
                                quad(x + col * cell, top - pad - (row + 1) * cell - shift, cell, cell);
                        }
                    }
                }
            }
            glEnd();
        } finally {
            glMatrixMode(GL_MODELVIEW);
            glPopMatrix();
            glMatrixMode(GL_PROJECTION);
            glPopMatrix();
            glMatrixMode(savedMatrixMode);
            glPopAttrib();
            glUseProgram(savedProgram);
        }
    }

    private static void quad(int x, int y, int w, int h) {
        glVertex2f(x, y);
        glVertex2f(x + w, y);
        glVertex2f(x + w, y + h);
        glVertex2f(x, y + h);
    }
}
