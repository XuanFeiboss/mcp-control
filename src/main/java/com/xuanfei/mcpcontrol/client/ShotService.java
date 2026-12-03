package com.xuanfei.mcpcontrol.client;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Captures the game framebuffer and returns a PNG for the AI. Frames are grabbed from the render
 * thread (GUI frame for menus, level frame for the world), because the framebuffer is only complete
 * there. Downscaling and PNG encoding happen on the calling thread, so the render thread only pays
 * for the GL read-back.
 *
 * <p>1.21.1 exposes {@code Screenshot.takeScreenshot(RenderTarget)} which hands back a
 * {@link NativeImage} directly; the older consumer-callback form does not exist there.</p>
 */
public final class ShotService {

    private static final Logger LOGGER = LoggerFactory.getLogger("MCP-Control/Screenshot");

    private final Minecraft minecraft;
    private volatile Pending pending;
    private volatile String lastError = "";

    public ShotService(Minecraft minecraft) {
        this.minecraft = minecraft;
    }

    private record Pending(boolean includeGui, CompletableFuture<NativeImage> future) {
    }

    /** Blocks the calling (HTTP) thread until the next suitable frame is captured. */
    public byte[] capture(boolean includeGui, int maxWidth, long timeoutMs) throws Exception {
        if (pending != null) {
            throw new IllegalStateException("Another screenshot is still being captured. Retry in a moment.");
        }
        CompletableFuture<NativeImage> future = new CompletableFuture<>();
        pending = new Pending(includeGui, future);
        NativeImage image;
        try {
            image = future.get(Math.max(500L, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            future.cancel(false);
            pending = null;
            throw new IllegalStateException("No frame was captured within " + timeoutMs + "ms. "
                    + "The game window may be minimised, paused or still loading.");
        } catch (Exception other) {
            pending = null;
            throw other;
        }
        try {
            return encode(image, Math.max(160, maxWidth));
        } finally {
            image.close();
        }
    }

    /** Called at the end of the HUD render pass, when no menu is open. */
    public void onHudFrame() {
        Pending current = pending;
        if (current == null || !current.includeGui() || minecraft.screen != null) {
            return;
        }
        captureNow(current);
    }

    /** Called after a screen finished rendering, so the framebuffer really contains the menu. */
    public void onScreenFrame() {
        Pending current = pending;
        if (current == null || !current.includeGui() || minecraft.screen == null) {
            return;
        }
        captureNow(current);
    }

    /** Called after the world render pass, before the GUI is drawn. */
    public void onWorldFrame() {
        Pending current = pending;
        if (current == null || current.includeGui()) {
            return;
        }
        captureNow(current);
    }

    private void captureNow(Pending current) {
        pending = null;
        NativeImage image = null;
        try {
            image = Screenshot.takeScreenshot(minecraft.getMainRenderTarget());
            if (image == null) {
                throw new IllegalStateException("The game returned an empty frame.");
            }
            if (!current.future().complete(image)) {
                // The caller gave up (timeout) while the frame was being read back.
                image.close();
            }
        } catch (Throwable throwable) {
            lastError = String.valueOf(throwable);
            LOGGER.warn("Screenshot failed", throwable);
            if (image != null) {
                try {
                    image.close();
                } catch (Throwable ignored) {
                    // nothing else to do
                }
            }
            current.future().completeExceptionally(throwable instanceof Exception exception
                    ? exception
                    : new IllegalStateException(String.valueOf(throwable), throwable));
        }
    }

    /** Downscales with a box filter and encodes to PNG. Runs off the render thread. */
    private static byte[] encode(NativeImage image, int maxWidth) throws IOException {
        int width = image.getWidth();
        int height = image.getHeight();
        if (width <= maxWidth) {
            return image.asByteArray();
        }
        int targetWidth = maxWidth;
        int targetHeight = Math.max(1, (int) Math.round(height * (maxWidth / (double) width)));
        NativeImage scaled = downscale(image, targetWidth, targetHeight);
        try {
            return scaled.asByteArray();
        } finally {
            scaled.close();
        }
    }

    /**
     * Box-filter downscale. Reads and writes through the same packed accessors, so the channel order
     * of {@code getPixelsRGBA}/{@code setPixelRGBA} cancels out.
     */
    private static NativeImage downscale(NativeImage source, int targetWidth, int targetHeight) {
        int sourceWidth = source.getWidth();
        int sourceHeight = source.getHeight();
        int[] pixels = source.getPixelsRGBA();
        NativeImage target = new NativeImage(targetWidth, targetHeight, false);
        boolean ok = false;
        try {
            for (int y = 0; y < targetHeight; y++) {
                int fromY = (int) ((long) y * sourceHeight / targetHeight);
                int toY = Math.max(fromY + 1, (int) ((long) (y + 1) * sourceHeight / targetHeight));
                int rowSpan = toY - fromY;
                for (int x = 0; x < targetWidth; x++) {
                    int fromX = (int) ((long) x * sourceWidth / targetWidth);
                    int toX = Math.max(fromX + 1, (int) ((long) (x + 1) * sourceWidth / targetWidth));
                    int columnSpan = toX - fromX;
                    long red = 0L;
                    long green = 0L;
                    long blue = 0L;
                    long alpha = 0L;
                    for (int sourceY = fromY; sourceY < toY; sourceY++) {
                        int row = sourceY * sourceWidth;
                        for (int sourceX = fromX; sourceX < toX; sourceX++) {
                            int pixel = pixels[row + sourceX];
                            red += pixel & 0xFF;
                            green += (pixel >> 8) & 0xFF;
                            blue += (pixel >> 16) & 0xFF;
                            alpha += (pixel >>> 24) & 0xFF;
                        }
                    }
                    int count = rowSpan * columnSpan;
                    target.setPixelRGBA(x, y,
                            ((int) (alpha / count) << 24)
                                    | ((int) (blue / count) << 16)
                                    | ((int) (green / count) << 8)
                                    | (int) (red / count));
                }
            }
            ok = true;
            return target;
        } finally {
            if (!ok) {
                target.close();
            }
        }
    }

    public String toBase64(byte[] png) {
        return Base64.getEncoder().encodeToString(png);
    }

    public JsonObject status() {
        JsonObject object = new JsonObject();
        object.addProperty("pending", pending != null);
        object.addProperty("last_error", lastError);
        object.addProperty("render_target", minecraft.getMainRenderTarget() != null);
        return object;
    }
}
