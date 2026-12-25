package com.sirdank.skgfx;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL12.GL_CLAMP_TO_EDGE;
import static org.lwjgl.opengl.GL13.*;
import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.opengl.GL30.*;

import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;

/**
 * Scores generated frames against true in-between frames of a recorded sequence (not a unit test;
 * run like {@link SkGfxFlowHarness}). A sequence is a directory with {@code 000.raw}, {@code
 * 001.raw} ... (bottom-up RGBA8, then float depth) and {@code camera.txt} (per frame: the
 * column-major view matrix, then left right bottom top near far). Arguments: width height stride
 * output-directory sequence...; stride 2 generates the frame between each second frame, 4 three.
 */
public final class SkGfxFgHarness {
    private static int w, h;

    private static final class Frame {
        byte[] rgb;
        int color, depth;
        double[] view = new double[16], projection = new double[6];
    }

    private static int texture(int internal, int format, int type, ByteBuffer data, int filter) {
        int t = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, t);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, filter);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, filter);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        glTexImage2D(GL_TEXTURE_2D, 0, internal, w, h, 0, format, type, data);
        return t;
    }

    private static Frame load(Path dir, int index, String camera) throws Exception {
        Frame f = new Frame();
        byte[] raw = Files.readAllBytes(dir.resolve(String.format("%03d.raw", index)));
        f.rgb = raw;
        ByteBuffer data = ByteBuffer.allocateDirect(raw.length).order(ByteOrder.nativeOrder());
        data.put(raw).flip();
        data.limit(w * h * 4);
        f.color = texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, data, GL_LINEAR);
        data.limit(raw.length).position(w * h * 4);
        f.depth = texture(GL_DEPTH_COMPONENT, GL_DEPTH_COMPONENT, GL_FLOAT, data, GL_NEAREST);
        String[] v = camera.trim().split("\\s+");
        for (int i = 0; i < 16; i++) f.view[i] = Double.parseDouble(v[i]);
        for (int i = 0; i < 6; i++) f.projection[i] = Double.parseDouble(v[16 + i]);
        return f;
    }

    /** Squared error, count, and structural similarity over 8x8 blocks; the mask is what changes between the inputs. */
    private static final class Score {
        double all, moving, ssim, ssimMoving, worst;
        long allCount, movingCount, blocks, movingBlocks;
        int frames;

        void add(byte[] truth, byte[] made, byte[] a, byte[] b) {
            boolean[] mask = new boolean[w * h];
            int[] histogram = new int[256];
            for (int i = 0; i < w * h; i++) {
                int e = 0, change = 0, largest = 0;
                for (int c = 0; c < 3; c++) {
                    int d = (truth[i * 4 + c] & 255) - (made[i * 4 + c] & 255);
                    e += d * d;
                    largest = Math.max(largest, Math.abs(d));
                    change = Math.max(change, Math.abs((a[i * 4 + c] & 255) - (b[i * 4 + c] & 255)));
                }
                histogram[largest]++;
                all += e;
                allCount += 3;
                if (change > 12) {
                    mask[i] = true;
                    moving += e;
                    movingCount += 3;
                }
            }
            int left = w * h / 100, level = 255;
            while (level > 0 && left > histogram[level]) left -= histogram[level--];
            worst += level;
            frames++;
            for (int y = 0; y + 8 <= h; y += 4) {
                for (int x = 0; x + 8 <= w; x += 4) {
                    double ma = 0, mb = 0, aa = 0, bb = 0, ab = 0;
                    int moved = 0;
                    for (int j = 0; j < 8; j++) {
                        for (int i = 0; i < 8; i++) {
                            int o = (y + j) * w + x + i;
                            double p = luma(truth, o), q = luma(made, o);
                            ma += p;
                            mb += q;
                            aa += p * p;
                            bb += q * q;
                            ab += p * q;
                            if (mask[o]) moved++;
                        }
                    }
                    ma /= 64;
                    mb /= 64;
                    double s = (2 * ma * mb + 6.5025)
                            * (2 * (ab / 64 - ma * mb) + 58.5225)
                            / ((ma * ma + mb * mb + 6.5025) * (aa / 64 - ma * ma + bb / 64 - mb * mb + 58.5225));
                    ssim += s;
                    blocks++;
                    if (moved > 16) {
                        ssimMoving += s;
                        movingBlocks++;
                    }
                }
            }
        }

        private static double luma(byte[] p, int o) {
            return 0.299 * (p[o * 4] & 255) + 0.587 * (p[o * 4 + 1] & 255) + 0.114 * (p[o * 4 + 2] & 255);
        }

        private static double psnr(double sum, long n) {
            return n == 0 ? 99 : 10 * Math.log10(255.0 * 255.0 / Math.max(1e-9, sum / n));
        }

        @Override
        public String toString() {
            return String.format(
                    "PSNR %.2f moving %.2f | SSIM %.4f moving %.4f | 99%% error %.1f",
                    psnr(all, allCount),
                    psnr(moving, movingCount),
                    ssim / blocks,
                    movingBlocks == 0 ? 1 : ssimMoving / movingBlocks,
                    worst / frames);
        }
    }

    private static void save(File file, byte[] rgba) throws Exception {
        BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int o = ((h - 1 - y) * w + x) * 4;
                image.setRGB(x, y, (rgba[o] & 255) << 16 | (rgba[o + 1] & 255) << 8 | rgba[o + 2] & 255);
            }
        }
        javax.imageio.ImageIO.write(image, "png", file);
    }

    private static void solve(SkGfxFlow flow, Frame a, Frame b, int fbo, boolean camera) {
        double[] delta = SkGfxCamera.multiply(b.view, SkGfxCamera.affineInverse(a.view));
        flow.analyze(b.color, b.depth, b.projection, w, h);
        flow.solve(camera ? delta : null);
    }

    private static void generate(SkGfxFlow flow, float phase, Frame a, Frame b, int fbo) {
        flow.project(phase);
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        glViewport(0, 0, w, h);
        flow.useWarp(phase, b.color, a.color);
        SkGfxPipeline.drawFullScreenQuad();
    }

    public static void main(String[] args) throws Exception {
        w = Integer.parseInt(args[0]);
        h = Integer.parseInt(args[1]);
        int stride = Integer.parseInt(args[2]);
        File out = new File(args[3]);
        out.mkdirs();
        boolean camera = !Boolean.getBoolean("nocamera");
        if (!GLFW.glfwInit()) throw new IllegalStateException("no GLFW");
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
        long window = GLFW.glfwCreateWindow(64, 64, "skgfx frame generation harness", 0, 0);
        GLFW.glfwMakeContextCurrent(window);
        GL.createCapabilities();
        glPixelStorei(GL_PACK_ALIGNMENT, 1);
        int target = texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, null, GL_LINEAR);
        int fbo = glGenFramebuffers();
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, target, 0);
        int otherTarget = texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, null, GL_LINEAR), other = glGenFramebuffers();
        glBindFramebuffer(GL_FRAMEBUFFER, other);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, otherTarget, 0);
        double solveMs = 0, drawMs = 0;
        int timed = 0;
        for (String name : Arrays.copyOfRange(args, 4, args.length)) {
            Path dir = Path.of(name);
            List<String> cameras = Files.readAllLines(dir.resolve("camera.txt"));
            SkGfxFlow flow = new SkGfxFlow();
            Score made = new Score(), blend = new Score();
            Frame previous = null;
            for (int i = Integer.getInteger("from", 0); i < cameras.size(); i += stride) {
                Frame now = load(dir, i, cameras.get(i));
                solve(flow, previous == null ? now : previous, now, fbo, camera);
                if (previous != null) {
                    if (Boolean.getBoolean("cuts")) {
                        ByteBuffer c = ByteBuffer.allocateDirect(4);
                        glBindTexture(GL_TEXTURE_2D, flow.cutTexture());
                        glGetTexImage(GL_TEXTURE_2D, 0, GL_RGBA, GL_UNSIGNED_BYTE, c);
                        System.out.printf(
                                "%s %d: cut %d, best %.3f, still %.3f%n",
                                dir.getFileName(),
                                i,
                                c.get(0) & 1,
                                (c.get(1) & 255) / 1020.0,
                                (c.get(2) & 255) / 1020.0);
                    }
                    for (int k = 1; k < stride; k++) {
                        float phase = k / (float) stride;
                        generate(flow, phase, previous, now, fbo);
                        ByteBuffer pixels = ByteBuffer.allocateDirect(w * h * 4);
                        glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
                        byte[] result = new byte[w * h * 4];
                        pixels.get(result);
                        byte[] truth = Files.readAllBytes(dir.resolve(String.format("%03d.raw", i - stride + k)));
                        made.add(truth, result, previous.rgb, now.rgb);
                        byte[] mixed = new byte[w * h * 4];
                        for (int p = 0; p < mixed.length; p++)
                            mixed[p] = (byte)
                                    Math.round((previous.rgb[p] & 255) * (1 - phase) + (now.rgb[p] & 255) * phase);
                        blend.add(truth, mixed, previous.rgb, now.rgb);
                        if (i + 2 * stride >= cameras.size() && k == stride / 2) {
                            save(new File(out, dir.getFileName() + "-made.png"), result);
                            save(new File(out, dir.getFileName() + "-true.png"), truth);
                        }
                    }
                    int runs = 20;
                    glFinish();
                    long t0 = System.nanoTime();
                    for (int r = 0; r < runs; r++) solve(flow, previous, now, fbo, camera);
                    glFinish();
                    long t1 = System.nanoTime();
                    // Two targets in turn: a tile-based GPU skips drawing that the next one covers.
                    for (int r = 0; r < runs; r++) generate(flow, 0.5f, previous, now, r % 2 == 0 ? fbo : other);
                    glFinish();
                    solveMs += (t1 - t0) / 1e6 / runs;
                    drawMs += (System.nanoTime() - t1) / 1e6 / runs;
                    timed++;
                    glDeleteTextures(new int[] {previous.color, previous.depth});
                }
                flow.swap();
                previous = now;
            }
            System.out.printf("%-8s made  %s%n%-8s blend %s%n", dir.getFileName(), made, "", blend);
            glUseProgram(0);
            flow.release();
        }
        System.out.printf(
                "GPU at %dx%d: solve %.3f ms, each generated frame %.3f ms%n", w, h, solveMs / timed, drawMs / timed);
        int error = glGetError();
        if (error != GL_NO_ERROR) System.out.println("GL error 0x" + Integer.toHexString(error));
    }
}
