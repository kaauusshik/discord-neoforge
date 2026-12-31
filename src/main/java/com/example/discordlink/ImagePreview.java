package com.example.discordlink;

import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import org.slf4j.Logger;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Iterator;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Renders an image as colored block characters so it can be "previewed" in vanilla chat.
 * Static only (GIFs show their first frame). Only Discord's own CDN/proxy hosts are ever fetched.
 */
public final class ImagePreview {
    private static final Logger LOG = DiscordLink.LOGGER;
    private static final long MAX_BYTES = 8L * 1024 * 1024;
    private static final long MAX_PIXELS = 25_000_000L;
    /** A chat glyph is taller than it is wide; this keeps proportions roughly right. */
    private static final double ASPECT = 0.6;
    private static final int BG = 0x20; // transparent pixels blend into a dark grey

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER) // never let a redirect leave the allowed hosts
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private static final ExecutorService POOL = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "discordlink-preview");
        t.setDaemon(true);
        return t;
    });
    private static volatile boolean warned;

    static {
        System.setProperty("java.awt.headless", "true");
        ImageIO.setUseCache(false);
    }

    private ImagePreview() {}

    /** Only Discord-hosted images are fetched, so message authors can't make the server request arbitrary URLs. */
    public static boolean isAllowed(String url) {
        try {
            URI u = URI.create(url);
            if (!"https".equalsIgnoreCase(u.getScheme())) return false;
            if (u.getPort() != -1 && u.getPort() != 443) return false;
            String h = u.getHost();
            if (h == null) return false;
            h = h.toLowerCase(Locale.ROOT);
            return h.equals("cdn.discordapp.com") || h.endsWith(".discordapp.net");
        } catch (Exception e) {
            return false;
        }
    }

    /** Completes with the rendered preview, or null if it could not be made. Never completes exceptionally. */
    public static CompletableFuture<Component> render(String url, int cols, int maxRows) {
        if (url == null || !isAllowed(url)) return CompletableFuture.completedFuture(null);
        return CompletableFuture.supplyAsync(() -> {
            try {
                byte[] data = download(url);
                return data == null ? null : toComponent(data, cols, maxRows);
            } catch (Exception | LinkageError e) {
                if (!warned) {
                    warned = true;
                    LOG.warn("Image preview failed ({}). Further failures are logged at debug level.", e.toString());
                } else {
                    LOG.debug("Image preview failed", e);
                }
                return null;
            }
        }, POOL);
    }

    private static byte[] download(String url) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(8))
                .header("User-Agent", "DiscordBot (discordlink, 1.2)")
                .GET().build();
        HttpResponse<InputStream> res = HTTP.send(req, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = res.body()) {
            if (res.statusCode() != 200) return null;
            byte[] data = in.readNBytes((int) (MAX_BYTES + 1));
            return data.length > MAX_BYTES ? null : data;
        }
    }

    private static Component toComponent(byte[] data, int cols, int maxRows) throws Exception {
        BufferedImage img;
        try (ImageInputStream iis = ImageIO.createImageInputStream(new ByteArrayInputStream(data))) {
            Iterator<ImageReader> it = ImageIO.getImageReaders(iis);
            if (!it.hasNext()) return null; // unsupported format (e.g. WebP)
            ImageReader reader = it.next();
            try {
                reader.setInput(iis, true, true);
                int w = reader.getWidth(0), h = reader.getHeight(0);
                if (w <= 0 || h <= 0 || (long) w * h > MAX_PIXELS) return null;
                img = reader.read(0); // first frame for GIFs
            } finally {
                reader.dispose();
            }
        }
        if (img == null) return null;

        int w = img.getWidth(), h = img.getHeight();
        int c = Math.min(cols, w);
        int rows = Math.max(1, (int) Math.round(c * (double) h / w * ASPECT));
        if (rows > maxRows) {
            rows = maxRows;
            c = Math.max(1, Math.min(cols, (int) Math.round(rows * (double) w / h / ASPECT)));
        }

        MutableComponent out = Component.literal("");
        for (int row = 0; row < rows; row++) {
            int y0 = row * h / rows;
            int y1 = Math.max(y0 + 1, (row + 1) * h / rows);
            int runColor = -1;
            StringBuilder run = new StringBuilder();
            for (int col = 0; col < c; col++) {
                int x0 = col * w / c;
                int x1 = Math.max(x0 + 1, (col + 1) * w / c);
                int color = average(img, x0, x1, y0, y1);
                if (color != runColor && run.length() > 0) {
                    out.append(Component.literal(run.toString()).withStyle(Style.EMPTY.withColor(runColor)));
                    run.setLength(0);
                }
                runColor = color;
                run.append('\u2588');
            }
            if (run.length() > 0) {
                out.append(Component.literal(run.toString()).withStyle(Style.EMPTY.withColor(runColor)));
            }
            if (row < rows - 1) out.append(Component.literal("\n"));
        }
        return out;
    }

    /** Average colour of a cell (sampled, alpha blended over a dark background, reduced to 5 bits per channel). */
    private static int average(BufferedImage img, int x0, int x1, int y0, int y1) {
        int stepX = Math.max(1, (x1 - x0) / 6);
        int stepY = Math.max(1, (y1 - y0) / 6);
        long r = 0, g = 0, b = 0;
        int n = 0;
        for (int y = y0; y < y1; y += stepY) {
            for (int x = x0; x < x1; x += stepX) {
                int argb = img.getRGB(x, y);
                int a = argb >>> 24;
                r += (((argb >> 16) & 0xFF) * a + BG * (255 - a)) / 255;
                g += (((argb >> 8) & 0xFF) * a + BG * (255 - a)) / 255;
                b += ((argb & 0xFF) * a + BG * (255 - a)) / 255;
                n++;
            }
        }
        int rr = (int) (r / n) >> 3 << 3;
        int gg = (int) (g / n) >> 3 << 3;
        int bb = (int) (b / n) >> 3 << 3;
        return (rr << 16) | (gg << 8) | bb;
    }
}
