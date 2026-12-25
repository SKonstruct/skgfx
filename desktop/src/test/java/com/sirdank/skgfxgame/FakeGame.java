package com.sirdank.skgfxgame;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL12.*;
import static org.lwjgl.opengl.GL13.*;
import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.opengl.GL30.*;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.Arrays;
import org.lwjgl.BufferUtils;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL15;

/**
 * A stand-in for the game, to run the whole agent without it (not a unit test; needs a display, and
 * on macOS {@code -XstartOnFirstThread}): {@code java -javaagent:target/skgfx-agent.jar
 * -Dskgfx.fg=true -cp target/test-classes:<lwjgl> com.sirdank.skgfxgame.FakeGame tickMs renderMs
 * capFps seconds}. A frame is a tick without GL calls, then draws spread over the render time, then
 * a HUD; capFps 0 is uncapped. With {@code -Dstale=true} it stops clearing the colour after the first
 * frames, as the game's loading screens do. It checks that the GL state it set is still there after every hooked
 * call that may have presented a frame. Outside the agent's package, which is never rewritten; the hooked calls name
 * their class because the agent matches it.
 */
public final class FakeGame {
    private static final int DRAWS = 300;
    private static final int DEPTH_MASK = 7, VIEWPORT = 16; // in state()
    private static int[] expected;
    private static int broken;

    private static void busy(double ms) {
        long end = System.nanoTime() + (long) (ms * 1e6);
        while (System.nanoTime() < end) Thread.onSpinWait();
    }

    private static int[] state() {
        int[] viewport = new int[4], scissor = new int[4], mask = new int[4];
        glGetIntegerv(GL_VIEWPORT, viewport);
        glGetIntegerv(GL_SCISSOR_BOX, scissor);
        glGetIntegerv(GL_COLOR_WRITEMASK, mask);
        return new int[] {
            glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING),
            glGetInteger(GL_READ_FRAMEBUFFER_BINDING),
            glGetInteger(GL_CURRENT_PROGRAM),
            glGetInteger(GL_ACTIVE_TEXTURE),
            glGetInteger(GL_TEXTURE_BINDING_2D),
            glGetInteger(GL_MATRIX_MODE),
            glGetInteger(GL_DEPTH_FUNC),
            glGetInteger(GL_DEPTH_WRITEMASK),
            glGetInteger(GL_ARRAY_BUFFER_BINDING),
            glGetInteger(GL_ELEMENT_ARRAY_BUFFER_BINDING),
            glIsEnabled(GL_DEPTH_TEST) ? 1 : 0,
            glIsEnabled(GL_BLEND) ? 1 : 0,
            glIsEnabled(GL_CULL_FACE) ? 1 : 0,
            glIsEnabled(GL_SCISSOR_TEST) ? 1 : 0,
            glIsEnabled(GL_TEXTURE_2D) ? 1 : 0,
            glIsEnabled(GL_ALPHA_TEST) ? 1 : 0,
            Arrays.hashCode(viewport),
            Arrays.hashCode(scissor),
            Arrays.hashCode(mask)
        };
    }

    private static void check(String where) {
        int[] now = state();
        if (expected != null && !Arrays.equals(now, expected) && broken++ < 5) {
            System.out.println(
                    "STATE CHANGED at " + where + ": " + Arrays.toString(expected) + " -> " + Arrays.toString(now));
        }
        expected = now;
    }

    /** As {@link #check}, over the HUD start, which moves the game to another framebuffer, viewport and scissor. */
    private static void checkHudStart() {
        int[] now = state();
        System.arraycopy(now, 0, expected, 0, 2);
        System.arraycopy(now, VIEWPORT, expected, VIEWPORT, 2);
        check("HUD start");
    }

    private static void light(int light, float r, float g, float b, float x, float y, float z, float w) {
        GL11.glEnable(light);
        GL11.glLightfv(
                light, GL_DIFFUSE, LIGHT.clear().put(r).put(g).put(b).put(1f).flip());
        GL11.glLightfv(
                light, GL_POSITION, LIGHT.clear().put(x).put(y).put(z).put(w).flip());
    }

    private static final FloatBuffer LIGHT = BufferUtils.createFloatBuffer(4);

    private static void cube(int i, double x, double y, double z) {
        GL11.glPushMatrix();
        GL11.glTranslatef((float) x, (float) y, (float) z);
        glColor3f(0.4f + 0.6f * ((i * 37) % 17) / 17f, 0.4f + 0.6f * ((i * 13) % 11) / 11f, 0.5f);
        GL12.glDrawRangeElements(GL_QUADS, 0, 23, 24, GL_UNSIGNED_SHORT, (i % DRAWS) * 48L);
        GL11.glPopMatrix();
    }

    public static void main(String[] args) {
        double tick = Double.parseDouble(args[0]), render = Double.parseDouble(args[1]);
        double cap = Double.parseDouble(args[2]), seconds = Double.parseDouble(args[3]);
        if (!GLFW.glfwInit()) throw new IllegalStateException("no GLFW");
        GLFW.glfwWindowHint(GLFW.GLFW_FOCUSED, GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_FOCUS_ON_SHOW, GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, Boolean.getBoolean("hidden") ? GLFW.GLFW_FALSE : GLFW.GLFW_TRUE);
        GLFW.glfwWindowHint(GLFW.GLFW_SAMPLES, Integer.getInteger("samples", 0));
        long window = GLFW.glfwCreateWindow(960, 540, "skgfx fake game", 0, 0);
        GLFW.glfwMakeContextCurrent(window);
        GL.createCapabilities();
        GLFW.glfwSwapInterval(0);
        int[] w = new int[1], h = new int[1];
        GLFW.glfwGetFramebufferSize(window, w, h);

        ByteBuffer vertices = BufferUtils.createByteBuffer(24 * 20), indices = BufferUtils.createByteBuffer(DRAWS * 48);
        for (int face = 0; face < 6; face++) {
            int axis = face / 2, side = face % 2;
            for (int c = 0; c < 4; c++) {
                float[] p = new float[3];
                float s = c == 1 || c == 2 ? 1 : 0, t = c >= 2 ? 1 : 0;
                p[axis] = side;
                p[(axis + 1) % 3] = s;
                p[(axis + 2) % 3] = t;
                vertices.putFloat(s).putFloat(t).putFloat(p[0]).putFloat(p[1]).putFloat(p[2]);
            }
        }
        for (int d = 0; d < DRAWS; d++) for (int i = 0; i < 24; i++) indices.putShort((short) i);
        int vbo = glGenBuffers(), ibo = glGenBuffers();
        GL15.glBindBuffer(GL_ARRAY_BUFFER, vbo);
        glBufferData(GL_ARRAY_BUFFER, vertices.flip(), GL_STATIC_DRAW);
        GL15.glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, ibo);
        glBufferData(GL_ELEMENT_ARRAY_BUFFER, indices.flip(), GL_STATIC_DRAW);
        glInterleavedArrays(GL_T2F_V3F, 20, 0L);
        ByteBuffer texels = BufferUtils.createByteBuffer(64 * 64 * 4);
        java.util.Random random = new java.util.Random(1);
        for (int i = 0; i < 64 * 64; i++) {
            byte v = (byte) (120 + random.nextInt(60) + ((i / 512 + i % 64 / 8) % 2) * 60);
            texels.put(v).put(v).put(v).put((byte) 255);
        }
        int texture = glGenTextures();
        GL11.glBindTexture(GL_TEXTURE_2D, texture);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, 64, 64, 0, GL_RGBA, GL_UNSIGNED_BYTE, texels.flip());
        GL11.glEnable(GL_TEXTURE_2D);

        long start = System.nanoTime(), next = start;
        int frames = 0;
        double span = 0.36;
        while (System.nanoTime() - start < seconds * 1e9 && !GLFW.glfwWindowShouldClose(window)) {
            GLFW.glfwPollEvents();
            double time = (System.nanoTime() - start) / 1e9;
            busy(tick);
            GL11.glViewport(0, 0, w[0], h[0]);
            GL11.glEnable(GL_DEPTH_TEST);
            GL11.glEnable(GL_CULL_FACE);
            GL11.glDisable(GL_BLEND);
            glClearColor(0.2f, 0.25f, 0.35f, 1f);
            boolean stale = Boolean.getBoolean("stale") && frames > 10;
            glClear(stale ? GL_DEPTH_BUFFER_BIT : GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
            GL11.glDisable(GL_CULL_FACE);
            GL11.glMatrixMode(GL_PROJECTION);
            GL11.glLoadIdentity();
            GL11.glFrustum(-span * w[0] / h[0], span * w[0] / h[0], -span, span, 1, 50);
            GL11.glMatrixMode(GL_MODELVIEW);
            GL11.glLoadIdentity();
            GL11.glTranslatef(0f, 0f, -15f);
            GL11.glRotatef(-48f, 1f, 0f, 0f);
            double camera = 6 * Math.sin(time * 0.7);
            GL11.glTranslatef((float) -camera, 0f, 0f);
            light(GL_LIGHT0, 1f, 0.95f, 0.8f, -0.5f, 0.8f, 0.6f, 0f);
            light(GL_LIGHT1, 1f, 0.5f, 0.2f, 2f, 1f, -13f, 1f);
            expected = null;
            check("world start");
            for (int i = 0; i < DRAWS; i++) {
                if (i == 0) cube(i, camera, 0, 1 + 0.4 * Math.sin(time * 9));
                else if (i < 5) cube(i, 5 * Math.sin(time * i), 3 * Math.cos(time * i), 1);
                else if (i < 25) cube(i, (i * 7) % 24 - 12, (i * 5) % 11 - 5, 0.8);
                else cube(i, (i - 25) % 25 - 12.5, (i - 25) / 25 - 5.5, -1);
                busy(render / DRAWS);
                if (i % 10 == 0) check("draw " + i);
            }
            expected = null;
            check("solid world");
            GL11.glDepthMask(false);
            expected[DEPTH_MASK] = 0;
            check("see-through world");
            GL11.glEnable(GL_BLEND);
            GL11.glBlendFunc(GL_SRC_ALPHA, GL_ONE);
            for (int i = 0; i < 6; i++) cube(i, i * 2 - 5, 1, 1.5);
            GL11.glDisable(GL_BLEND);
            GL11.glDepthMask(true);
            GL11.glDisable(GL_DEPTH_TEST);
            GL11.glMatrixMode(GL_PROJECTION);
            GL11.glLoadIdentity();
            expected = state();
            GL11.glOrtho(0, w[0], 0, h[0], -1, 1);
            checkHudStart();
            GL11.glMatrixMode(GL_MODELVIEW);
            GL11.glLoadIdentity();
            GL11.glEnable(GL_BLEND);
            GL11.glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
            GL11.glScalef(200f, 40f, 1f);
            glColor4f(1f, 1f, 1f, 0.6f);
            GL12.glDrawRangeElements(GL_QUADS, 0, 23, 24, GL_UNSIGNED_SHORT, 0);
            GL11.glBindTexture(GL_TEXTURE_2D, texture);
            GLFW.glfwSwapBuffers(window);
            int error = glGetError();
            if (error != 0 && broken++ < 5) System.out.println("GL error 0x" + Integer.toHexString(error));
            frames++;
            if (cap > 0) {
                next = Math.max(next + (long) (1e9 / cap), System.nanoTime() - 5_000_000L);
                long left;
                while ((left = next - System.nanoTime()) > 0) {
                    if (left > 3_000_000L) java.util.concurrent.locks.LockSupport.parkNanos(left - 2_500_000L);
                    else Thread.onSpinWait();
                }
            }
        }
        System.out.printf("fake game: %.1f fps, %d state or GL errors%n", frames / seconds, broken);
        GLFW.glfwTerminate();
    }
}
