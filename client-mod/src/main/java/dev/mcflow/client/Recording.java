package dev.mcflow.client;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.NativeImage;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;

/** One local recording at a time. The encoder thread requests at most one GPU frame at a time. */
final class Recording {
    private final Supplier<CompletableFuture<NativeImage>> capture;
    private Session session;

    Recording(Supplier<CompletableFuture<NativeImage>> capture) {
        this.capture = capture;
    }

    synchronized JsonObject start(Path path, int fps, int maxSeconds) {
        if (session != null && !session.done) throw new CommandException("a recording is already running");
        if (!path.isAbsolute() || path.getFileName() == null
                || !path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".mp4")) {
            throw new CommandException("recording path must be an absolute path ending in .mp4");
        }
        if (fps < 1 || fps > 30 || maxSeconds < 1 || maxSeconds > 120) {
            throw new CommandException("recording requires 1-30 FPS and a 1-120 second limit");
        }
        if (Files.exists(path)) throw new CommandException("a video already exists at " + path);

        Session next;
        try {
            next = new Session(path, fps, maxSeconds);
        } catch (IOException e) {
            throw new CommandException(e.getMessage());
        }
        session = next;
        Thread encoder = new Thread(next::run, "mcflow-video-encoder");
        encoder.setDaemon(true);
        encoder.start();
        return status();
    }

    synchronized JsonObject stop() {
        if (session != null && !session.done) session.stop = true;
        return status();
    }

    synchronized JsonObject status() {
        JsonObject result = new JsonObject();
        if (session == null) {
            result.addProperty("state", "idle");
            return result;
        }
        boolean done = session.done;
        String state = session.stop ? "finishing" : "recording";
        if (done) state = session.error == null ? "saved" : "failed";
        result.addProperty("state", state);
        result.addProperty("path", session.path.toString());
        result.addProperty("fps", session.fps);
        result.addProperty("frames", session.frames);
        result.addProperty("capturedFrames", session.capturedFrames);
        if (done && session.error != null) result.addProperty("error", session.error);
        return result;
    }

    void close() {
        Session active;
        synchronized (this) {
            active = session;
            if (active == null || active.done) return;
            active.stop = true;
        }
        try {
            active.closed.get(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            active.process.destroyForcibly();
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            active.process.destroyForcibly();
        }
    }

    private final class Session {
        final Path path;
        final Path temporaryVideo;
        final Path temporaryFrame;
        final Process process;
        final int fps;
        final int maxSeconds;
        final CompletableFuture<Void> closed = new CompletableFuture<>();
        volatile boolean stop;
        volatile boolean done;
        volatile int frames;
        volatile int capturedFrames;
        String error;

        Session(Path path, int fps, int maxSeconds) throws IOException {
            this.path = path;
            this.fps = fps;
            this.maxSeconds = maxSeconds;
            Files.createDirectories(path.getParent());
            Path directory = Files.createTempDirectory(path.getParent(), ".mcflow-video-");
            temporaryVideo = directory.resolve("clip.mp4");
            temporaryFrame = directory.resolve("frame.png");
            try {
                process = new ProcessBuilder("ffmpeg", "-hide_banner", "-loglevel", "error", "-nostdin",
                        "-f", "image2pipe", "-framerate", Integer.toString(fps), "-c:v", "png", "-i", "pipe:0",
                        "-vf", "pad=ceil(iw/2)*2:ceil(ih/2)*2", "-an", "-c:v", "libx264", "-preset", "ultrafast",
                        "-pix_fmt", "yuv420p", "-movflags", "+faststart", temporaryVideo.toString())
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.INHERIT)
                        .start();
            } catch (IOException e) {
                cleanUp();
                throw new IOException("couldn't start FFmpeg; put it on PATH before launching Minecraft: "
                        + e.getMessage(), e);
            }
        }

        void run() {
            // Closing a blocked encoder pipe requires terminating the process from another thread.
            Process encoder = process;
            CompletableFuture.delayedExecutor(maxSeconds + 15L, TimeUnit.SECONDS).execute(() -> {
                if (encoder.isAlive()) encoder.destroyForcibly();
            });
            boolean saved = false;
            try {
                try (OutputStream input = new BufferedOutputStream(process.getOutputStream())) {
                    writeFrames(input);
                }
                stop = true;
                if (frames == 0) throw new IOException("no frames captured");
                if (!process.waitFor(10, TimeUnit.SECONDS)) throw new IOException("FFmpeg did not finish");
                if (process.exitValue() != 0 || !Files.isRegularFile(temporaryVideo)) {
                    throw new IOException("FFmpeg couldn't encode the video; see Minecraft's log");
                }
                Files.move(temporaryVideo, path);
                saved = true;
            } catch (IOException | RuntimeException e) {
                Throwable cause = e instanceof CompletionException ? e.getCause() : e;
                if (cause instanceof TimeoutException) {
                    error = "no rendered frame arrived; keep Minecraft unminimized";
                } else {
                    error = cause.getMessage() == null ? cause.toString() : cause.getMessage();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                error = "recording interrupted";
            } finally {
                if (!saved && error == null) error = "recording ended without saving a video; see Minecraft's log";
                if (process.isAlive()) process.destroyForcibly();
                cleanUp();
                done = true;
                closed.complete(null);
            }
        }

        private void writeFrames(OutputStream input) throws IOException {
            long started = System.nanoTime();
            long frameNanos = TimeUnit.SECONDS.toNanos(1) / fps;
            int limit = fps * maxSeconds;
            int width = 0;
            int height = 0;
            byte[] previous = null;
            while (!stop && frames < limit) {
                long wait = started + frames * frameNanos - System.nanoTime();
                if (wait > 0) {
                    LockSupport.parkNanos(wait);
                    continue;
                }
                byte[] png;
                try (NativeImage image = capture.get().orTimeout(3, TimeUnit.SECONDS).join()) {
                    if (previous != null && (width != image.getWidth() || height != image.getHeight())) {
                        throw new IOException("Minecraft resized during the recording");
                    }
                    width = image.getWidth();
                    height = image.getHeight();
                    image.writeToFile(temporaryFrame);
                    png = Files.readAllBytes(temporaryFrame);
                }
                if (previous == null) started = System.nanoTime();
                // Repeat the last frame over missed slots so a slow capture doesn't speed up the clip.
                int slot = (int) Math.min(limit - 1L, (System.nanoTime() - started) / frameNanos);
                while (frames < slot) {
                    input.write(previous == null ? png : previous);
                    frames++;
                }
                input.write(png);
                frames++;
                capturedFrames++;
                previous = png;
            }
        }

        private void cleanUp() {
            try {
                Files.deleteIfExists(temporaryFrame);
                Files.deleteIfExists(temporaryVideo);
                Files.deleteIfExists(temporaryVideo.getParent());
            } catch (IOException e) {
                McflowClient.LOG.warn("couldn't remove temporary recording files", e);
            }
        }
    }
}
