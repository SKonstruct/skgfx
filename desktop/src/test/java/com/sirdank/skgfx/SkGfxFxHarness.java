package com.sirdank.skgfx;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL30.*;

import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.ByteBuffer;
import java.util.List;
import org.lwjgl.BufferUtils;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;

/**
 * Manual check of the post-processing chain on a real GL 2.1 context (not a unit test: needs a
 * display, and on macOS {@code -XstartOnFirstThread}). A synthetic 3D scene (a ground plane seen
 * from 45 degrees, a few boxes, a bright emissive tile) is drawn with a {@code glFrustum}
 * projection into an offscreen target with a depth texture, like the game's; the chain runs over it
 * and the picture before and after is written as PNG. Prints the cost per frame: {@code java
 * [-XstartOnFirstThread] -cp target/classes:target/test-classes:<lwjgl jars and natives>
 * com.sirdank.skgfx.SkGfxFxHarness [width height [outDir]]}, with the agent's own {@code -Dskgfx.fx.*} options.
 */
public final class SkGfxFxHarness {
    private static void box(float x, float z, float w, float h, float d, float r, float g, float b) {
        glBegin(GL_QUADS);
        // top
        glColor3f(r, g, b);
        glVertex3f(x, h, z);
        glVertex3f(x + w, h, z);
        glVertex3f(x + w, h, z + d);
        glVertex3f(x, h, z + d);
        // front (+z)
        glColor3f(r * 0.8f, g * 0.8f, b * 0.8f);
        glVertex3f(x, 0, z + d);
        glVertex3f(x + w, 0, z + d);
        glVertex3f(x + w, h, z + d);
        glVertex3f(x, h, z + d);
        // right (+x)
        glColor3f(r * 0.65f, g * 0.65f, b * 0.65f);
        glVertex3f(x + w, 0, z + d);
        glVertex3f(x + w, 0, z);
        glVertex3f(x + w, h, z);
        glVertex3f(x + w, h, z + d);
        // left (-x)
        glColor3f(r * 0.7f, g * 0.7f, b * 0.7f);
        glVertex3f(x, 0, z);
        glVertex3f(x, 0, z + d);
        glVertex3f(x, h, z + d);
        glVertex3f(x, h, z);
        glEnd();
    }

    private static void drawScene(int w, int h) {
        glViewport(0, 0, w, h);
        glClearColor(0.45f, 0.62f, 0.85f, 1f);
        glClearDepth(1.0);
        glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT | GL_STENCIL_BUFFER_BIT);
        glEnable(GL_DEPTH_TEST);
        glMatrixMode(GL_PROJECTION);
        glLoadIdentity();
        double near = 1.0, far = 300.0, aspect = (double) w / h, top = near * Math.tan(Math.toRadians(30));
        SkGfxHook.frustum(-top * aspect, top * aspect, -top, top, near, far);
        glMatrixMode(GL_MODELVIEW);
        glLoadIdentity();
        glTranslatef(0, 0, -28);
        glRotatef(45, 1, 0, 0);
        glTranslatef(-12, 0, -12);
        // ground: checker of two greens
        glBegin(GL_QUADS);
        for (int i = 0; i < 24; i++) {
            for (int j = 0; j < 24; j++) {
                if (((i + j) & 1) == 0) glColor3f(0.35f, 0.62f, 0.30f);
                else glColor3f(0.30f, 0.55f, 0.26f);
                glVertex3f(i, 0, j);
                glVertex3f(i + 1, 0, j);
                glVertex3f(i + 1, 0, j + 1);
                glVertex3f(i, 0, j + 1);
            }
        }
        glEnd();
        box(6, 8, 2, 2, 2, 0.8f, 0.45f, 0.30f);
        box(9, 8, 1, 3, 1, 0.55f, 0.55f, 0.75f);
        box(14, 12, 3, 1, 3, 0.85f, 0.75f, 0.35f);
        box(8, 14, 1, 1, 1, 0.75f, 0.30f, 0.60f);
        box(16, 6, 2, 4, 2, 0.60f, 0.60f, 0.62f);
        box(5, 12, 1.2f, 0.3f, 1.2f, 1.6f, 1.4f, 0.5f); // emissive: over 1, so it blooms
        glDisable(GL_DEPTH_TEST);
    }

    private static void save(String path, int w, int h) {
        ByteBuffer out = BufferUtils.createByteBuffer(w * h * 4);
        glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, out);
        BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int i = ((h - 1 - y) * w + x) * 4;
                image.setRGB(x, y, (out.get(i) & 0xff) << 16 | (out.get(i + 1) & 0xff) << 8 | (out.get(i + 2) & 0xff));
            }
        }
        try {
            javax.imageio.ImageIO.write(image, "png", new File(path));
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The bound framebuffer's colour as RGBA bytes. */
    private static byte[] pixels(int w, int h) {
        ByteBuffer out = BufferUtils.createByteBuffer(w * h * 4);
        glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, out);
        byte[] all = new byte[out.remaining()];
        out.get(all);
        return all;
    }

    /** The largest difference of any channel between two pictures. */
    private static int maxDifference(byte[] a, byte[] b) {
        int worst = 0;
        for (int i = 0; i < a.length; i++) worst = Math.max(worst, Math.abs((a[i] & 0xff) - (b[i] & 0xff)));
        return worst;
    }

    public static void main(String[] args) {
        int w = args.length > 1 ? Integer.parseInt(args[0]) : 1280;
        int h = args.length > 1 ? Integer.parseInt(args[1]) : 720;
        String outDir = args.length > 2 ? args[2] : ".";
        if (!GLFW.glfwInit()) throw new IllegalStateException("no GLFW");
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
        long window = GLFW.glfwCreateWindow(64, 64, "skgfx fx harness", 0, 0);
        if (window == 0) throw new IllegalStateException("no window");
        GLFW.glfwMakeContextCurrent(window);
        GL.createCapabilities();
        System.out.println("GL " + glGetString(GL_VERSION) + " / " + glGetString(GL_RENDERER));

        int color = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, color);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        int depth = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, depth);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glTexImage2D(
                GL_TEXTURE_2D, 0, GL_DEPTH24_STENCIL8, w, h, 0, GL_DEPTH_STENCIL, GL_UNSIGNED_INT_24_8, (ByteBuffer)
                        null);
        int fbo = glGenFramebuffers();
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, color, 0);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_STENCIL_ATTACHMENT, GL_TEXTURE_2D, depth, 0);
        if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) throw new IllegalStateException("fbo");

        SkGfxHook.matrixMode(0x1701);
        drawScene(w, h);
        double[] frustum = SkGfxHook.worldFrustum();
        // The hook only keeps a frustum a depth-tested draw used; the scene was drawn with GL calls
        // above, so take it directly.
        if (frustum == null) {
            double top = Math.tan(Math.toRadians(30)), aspect = (double) w / h;
            frustum = new double[] {-top * aspect, top * aspect, -top, top, 1.0, 300.0};
        }
        save(outDir + "/fx-before.png", w, h);
        byte[] raw = pixels(w, h);

        SkGfxFxSettings settings;
        try (java.io.InputStream in = SkGfxFxSettings.class.getResourceAsStream(SkGfxFxSettings.RESOURCE)) {
            settings = SkGfxFxSettings.load(
                    new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8),
                    id -> System.getProperty("skgfx.fx." + id));
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
        SkGfxFx fx = new SkGfxFx(settings);
        double c = Math.sqrt(0.5);
        fx.world(
                new double[] {0, c, c},
                List.of(
                        new SkGfxLights.Light(-0.3f, 0.9f, 0.3f, 0.8f, 0.75f, 0.65f, 0f),
                        new SkGfxLights.Light(-6f, 2f, -24f, 1.6f, 0.9f, 0.35f, 5f),
                        new SkGfxLights.Light(5f, 1f, -26f, 0.2f, 0.7f, 1.8f, 5f)));
        fx.apply(fbo, color, depth, w, h, frustum);
        int error = glGetError();
        if (error != GL_NO_ERROR) System.out.println("GL error 0x" + Integer.toHexString(error) + " after apply");
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        save(outDir + "/fx-after.png", w, h);
        byte[] graded = pixels(w, h);

        // The game does not redraw every pixel every frame, so the scene left behind is the next
        // frame's start: after the
        // present the raw scene must be back, and grading the same frame again must give the same
        // picture (no feedback).
        fx.restoreRaw(fbo, w, h, true);
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        int restoredDiff = maxDifference(raw, pixels(w, h));
        fx.apply(fbo, color, depth, w, h, frustum);
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        int regradedDiff = maxDifference(graded, pixels(w, h));
        fx.restoreRaw(fbo, w, h, true);
        boolean changed = maxDifference(raw, graded) > 8;
        System.out.printf(
                "feedback check: grade changes the picture: %s; raw restored (max diff %d): %s; same frame graded again (max diff %d): %s%n",
                changed ? "yes" : "NO",
                restoredDiff,
                restoredDiff == 0 ? "ok" : "FAIL",
                regradedDiff,
                regradedDiff == 0 ? "ok" : "FAIL");
        if (!changed || restoredDiff != 0 || regradedDiff != 0)
            throw new IllegalStateException("fx feedback check failed");

        for (int i = 0; i < 10; i++) {
            fx.apply(fbo, color, depth, w, h, frustum);
            fx.restoreRaw(fbo, w, h, true);
        }
        glFinish();
        long start = System.nanoTime();
        int runs = 200;
        for (int i = 0; i < runs; i++) {
            fx.apply(fbo, color, depth, w, h, frustum);
            fx.restoreRaw(fbo, w, h, true);
        }
        glFinish();
        System.out.printf("fx at %dx%d: %.2f ms per frame%n", w, h, (System.nanoTime() - start) / 1e6 / runs);
        error = glGetError();
        if (error != GL_NO_ERROR) System.out.println("GL error 0x" + Integer.toHexString(error));

        // Control: grading twice without putting the raw scene back is what used to happen to every
        // pixel the game does not
        // redraw. Each pass changes the picture again (contrast and vignette compound); the numbers
        // show how fast.
        fx.apply(fbo, color, depth, w, h, frustum);
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        byte[] once = pixels(w, h);
        for (int i = 0; i < 30; i++) fx.apply(fbo, color, depth, w, h, frustum);
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        System.out.printf(
                "control, no restore: after 30 more grades the picture differs from the first by up to %d of 255%n",
                maxDifference(once, pixels(w, h)));
        fx.release();
        GLFW.glfwDestroyWindow(window);
        GLFW.glfwTerminate();
    }
}
