package com.ytstream.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ytstream.model.VideoFormatOption;
import com.ytstream.model.VideoHistoryItem;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

@Service
public class VideoDownloadService {

    private static final Logger log = LoggerFactory.getLogger(VideoDownloadService.class);
    private static final Pattern VIDEO_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{6,20}$");
    private static final Pattern DOWNLOAD_PROGRESS_PATTERN = Pattern.compile(
            "\\[download\\]\\s+(\\d+(?:\\.\\d+)?)%\\s+of\\s+~?\\s*(\\S+)(?:\\s+at\\s+(.+?))?(?:\\s+ETA\\s+(\\S+))?$"
    );
    private static final long PREFETCH_CHUNK_BYTES = 2L * 1024L * 1024L; // 2 MiB default chunk reference
    private static final long MAX_CACHE_BYTES = 2L * 1024L * 1024L * 1024L; // 2 GiB cache cap
    private static final long FORMAT_CACHE_TTL_MS = 15 * 60 * 1000L;

    private final StreamProxyService streamProxyService;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final Path cacheDir;
    private final ExecutorService downloadExecutor = Executors.newCachedThreadPool();
    private static final String IOS_USER_AGENT = "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)";
    private static final String ANDROID_USER_AGENT = "com.google.android.youtube/20.10.38 (Linux; U; Android 14) gzip";

    private static class DirectStreamPair {
        final String videoUrl;
        final String audioUrl;
        final long videoBytes;
        final long audioBytes;
        final String videoExt;
        final String userAgent;
        final long timestamp;

        DirectStreamPair(String videoUrl, String audioUrl, long videoBytes, long audioBytes, String videoExt, String userAgent) {
            this.videoUrl = videoUrl;
            this.audioUrl = audioUrl;
            this.videoBytes = videoBytes;
            this.audioBytes = audioBytes;
            this.videoExt = videoExt;
            this.userAgent = (userAgent != null && !userAgent.isBlank()) ? userAgent : IOS_USER_AGENT;
            this.timestamp = System.currentTimeMillis();
        }

        boolean isExpired() {
            return System.currentTimeMillis() - timestamp > 2 * 60 * 60 * 1000L;
        }
    }

    private static class CachedFormats {
        final List<VideoFormatOption> formats;
        final long timestamp;

        CachedFormats(List<VideoFormatOption> formats) {
            this.formats = formats;
            this.timestamp = System.currentTimeMillis();
        }

        boolean isExpired() {
            return System.currentTimeMillis() - timestamp > FORMAT_CACHE_TTL_MS;
        }
    }

    public static class DownloadJob {
        public final String jobId;
        public final String videoId;
        public final int height;
        public final String resolution;
        public volatile String status = "QUEUED"; // QUEUED, DOWNLOADING, MUXING, READY, ERROR, CANCELLED
        public volatile double percent = 0.0;
        public volatile String stageText = "INITIALIZING STREAM PIPELINE...";
        public volatile String speed = "";
        public volatile String eta = "";
        public volatile String totalSize = "";
        public volatile String downloadedSize = "";
        public volatile long fileSizeBytes = 0L;
        public volatile String streamUrl;
        public volatile String errorMessage = "";
        public volatile Process process;
        public final List<SseEmitter> emitters = new CopyOnWriteArrayList<>();

        public DownloadJob(String videoId, int height) {
            this.jobId = videoId + "_" + height;
            this.videoId = videoId;
            this.height = height;
            this.resolution = height + "p";
            this.streamUrl = "/api/stream/" + videoId + "?res=" + height;
        }

        public Map<String, Object> toDto() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("jobId", jobId);
            map.put("videoId", videoId);
            map.put("height", height);
            map.put("resolution", resolution);
            map.put("status", status);
            map.put("percent", Math.round(percent * 10.0) / 10.0);
            map.put("stageText", stageText);
            map.put("speed", speed);
            map.put("eta", eta);
            map.put("totalSize", totalSize);
            map.put("downloadedSize", downloadedSize);
            map.put("fileSizeBytes", fileSizeBytes);
            map.put("streamUrl", streamUrl);
            map.put("errorMessage", errorMessage);
            map.put("ready", "READY".equals(status));
            return map;
        }
    }

    private final ConcurrentHashMap<String, CachedFormats> formatsCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<List<VideoFormatOption>>> inFlightFormats = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, DownloadJob> jobs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, VideoMeta> videoMetaMap = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> preferredClientArgs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, DirectStreamPair> directStreams = new ConcurrentHashMap<>();
    private volatile String lastFormatError = "";
    private final Object historyLock = new Object();
    private final Path historyFile;

    private static class VideoMeta {
        final String title;
        final String channel;
        final String thumbnail;

        VideoMeta(String title, String channel, String thumbnail) {
            this.title = title;
            this.channel = channel;
            this.thumbnail = thumbnail;
        }
    }

    public VideoDownloadService(StreamProxyService streamProxyService) {
        this.streamProxyService = streamProxyService;
        this.objectMapper = new ObjectMapper();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        this.cacheDir = Path.of("cache").toAbsolutePath().normalize();
        this.historyFile = cacheDir.resolve("history.json");
        try {
            Files.createDirectories(cacheDir);
        } catch (IOException e) {
            log.warn("Failed to create cache directory {}: {}", cacheDir, e.getMessage());
        }
    }

    public String sanitizeVideoId(String videoId) {
        if (videoId == null || !VIDEO_ID_PATTERN.matcher(videoId).matches()) {
            throw new IllegalArgumentException("Invalid YouTube video ID");
        }
        return videoId;
    }

    public Path getCachedVideoPath(String videoId, int height) {
        sanitizeVideoId(videoId);
        return cacheDir.resolve(videoId + "_" + height + "p.mp4");
    }

    public boolean isCached(String videoId, int height) {
        Path p = getCachedVideoPath(videoId, height);
        try {
            return Files.isRegularFile(p) && Files.size(p) > 0;
        } catch (IOException e) {
            return false;
        }
    }

    public Optional<Path> findCachedFile(String videoId, Integer requestedHeight) {
        sanitizeVideoId(videoId);
        if (requestedHeight != null && requestedHeight > 0) {
            Path p = getCachedVideoPath(videoId, requestedHeight);
            try {
                if (Files.isRegularFile(p) && Files.size(p) > 0) {
                    return Optional.of(p);
                }
            } catch (IOException ignored) {}
            return Optional.empty();
        }

        // Find highest cached resolution for this videoId
        try (Stream<Path> files = Files.list(cacheDir)) {
            return files
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        return name.startsWith(videoId + "_") && name.endsWith("p.mp4");
                    })
                    .max(Comparator.comparingInt(p -> extractHeightFromFilename(p.getFileName().toString())));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private int extractHeightFromFilename(String name) {
        try {
            int us = name.lastIndexOf('_');
            int pIdx = name.lastIndexOf("p.mp4");
            if (us >= 0 && pIdx > us) {
                return Integer.parseInt(name.substring(us + 1, pIdx));
            }
        } catch (Exception ignored) {}
        return 0;
    }

    /**
     * Lists available downloadable/streamable resolutions for a video via yt-dlp JSON metadata.
     */
    public List<VideoFormatOption> getAvailableFormats(String rawVideoId) {
        return tryGetAvailableFormats(rawVideoId, 60_000L)
                .orElseThrow(() -> new RuntimeException("Timed out waiting for format scan"));
    }

    /**
     * Starts or joins an async format scan and waits up to waitMillis.
     * Returns Optional.empty() when the scan is still running in the background so controllers
     * can return HTTP 202 SCANNING instead of blocking past Render's proxy timeout.
     */
    public Optional<List<VideoFormatOption>> tryGetAvailableFormats(String rawVideoId, long waitMillis) {
        String videoId = sanitizeVideoId(rawVideoId);
        CachedFormats cached = formatsCache.get(videoId);
        if (cached != null && !cached.isExpired()) {
            return Optional.of(refreshCachedFlags(videoId, cached.formats));
        }

        CompletableFuture<List<VideoFormatOption>> future = inFlightFormats.computeIfAbsent(videoId, id ->
                CompletableFuture.supplyAsync(() -> fetchFormatsFromYtDlp(id), downloadExecutor)
                        .whenComplete((res, err) -> inFlightFormats.remove(id))
        );

        try {
            List<VideoFormatOption> list = future.get(waitMillis, TimeUnit.MILLISECONDS);
            return Optional.of(refreshCachedFlags(videoId, list));
        } catch (TimeoutException te) {
            return Optional.empty();
        } catch (Exception e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new RuntimeException(cause.getMessage(), cause);
        }
    }

    public Map<String, Object> getDiagnostics() {
        Map<String, Object> info = new LinkedHashMap<>();
        String ytdlp = streamProxyService.getYtDlpCommand();
        String ffmpeg = streamProxyService.getFfmpegCommand();
        String node = streamProxyService.getNodeCommand();
        String cookies = streamProxyService.getCookiesFilePath();

        info.put("ytdlpCommand", ytdlp);
        info.put("ytdlpVersion", readCommandVersion(ytdlp, "--version"));
        info.put("ffmpegCommand", ffmpeg != null ? ffmpeg : "NOT FOUND");
        info.put("nodeCommand", node != null ? node : "NOT FOUND");
        info.put("cookiesConfigured", cookies != null);
        info.put("cacheDir", cacheDir.toString());
        info.put("lastFormatError", lastFormatError);
        return info;
    }

    private String readCommandVersion(String cmd, String flag) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd, flag);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String out;
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                out = r.readLine();
            }
            boolean done = p.waitFor(3, TimeUnit.SECONDS);
            return (done && p.exitValue() == 0 && out != null) ? out.trim() : "UNAVAILABLE";
        } catch (Exception e) {
            return "ERROR: " + e.getMessage();
        }
    }

    private List<VideoFormatOption> refreshCachedFlags(String videoId, List<VideoFormatOption> source) {
        List<VideoFormatOption> copy = new ArrayList<>(source.size());
        for (VideoFormatOption opt : source) {
            VideoFormatOption item = new VideoFormatOption();
            item.setHeight(opt.getHeight());
            item.setWidth(opt.getWidth());
            item.setResolution(opt.getResolution());
            item.setBadge(opt.getBadge());
            item.setCodec(opt.getCodec());
            item.setFps(opt.getFps());
            item.setFormatSelector(opt.getFormatSelector());
            item.setEstimatedBytes(opt.getEstimatedBytes());
            item.setSizeLabel(opt.getSizeLabel());
            item.setProgressive(opt.isProgressive());
            item.setAudioLabel(opt.getAudioLabel());
            item.setCached(isCached(videoId, opt.getHeight()));
            copy.add(item);
        }
        return copy;
    }

    private List<VideoFormatOption> fetchFormatsFromYtDlp(String videoId) {
        // 1. Fast, zero-Python/Node pure-Java Innertube scan (IOS then ANDROID) avoids OOM/timeouts on 512MB Render
        String innertubeErr = "";
        try {
            List<VideoFormatOption> directFormats = fetchFormatsViaInnertube(videoId);
            if (directFormats != null && !directFormats.isEmpty()) {
                formatsCache.put(videoId, new CachedFormats(directFormats));
                preferredClientArgs.remove(videoId);
                lastFormatError = "";
                log.info("Found {} resolution options for {} via Innertube", directFormats.size(), videoId);
                return directFormats;
            }
        } catch (Exception e) {
            innertubeErr = e.getMessage() != null ? e.getMessage() : "Innertube error";
            log.info("Innertube scan unavailable for {} ({}); falling back to yt-dlp", videoId, innertubeErr);
        }

        String videoUrl = "https://www.youtube.com/watch?v=" + videoId;
        String ytdlp = streamProxyService.getYtDlpCommand();
        log.info("Scanning available resolutions for {} using [{}]", videoId, ytdlp);

        String[] clientProfiles = new String[] {
                null,                       // default yt-dlp web/ejs client (supports cookies + all resolutions)
                "youtube:player_client=mweb,web",
                "youtube:player_client=tv,web"
        };

        String lastErr = "";
        for (String extractorArgs : clientProfiles) {
            try {
                JsonNode root = runYtDlpJson(videoUrl, ytdlp, extractorArgs);
                JsonNode formatsNode = root.path("formats");
                if (!formatsNode.isArray() || formatsNode.isEmpty()) {
                    lastErr = "No downloadable formats found";
                    continue;
                }

                List<VideoFormatOption> parsed = parseFormats(formatsNode);
                if (parsed.isEmpty()) {
                    VideoFormatOption fallback = new VideoFormatOption();
                    fallback.setHeight(360);
                    fallback.setWidth(640);
                    fallback.setResolution("360p");
                    fallback.setBadge("SD");
                    fallback.setCodec("H.264");
                    fallback.setFps(30);
                    fallback.setFormatSelector("best[ext=mp4]/best");
                    fallback.setEstimatedBytes(0);
                    fallback.setSizeLabel("Auto size");
                    fallback.setProgressive(true);
                    fallback.setAudioLabel("Original Audio");
                    parsed.add(fallback);
                }

                if (extractorArgs != null) {
                    preferredClientArgs.put(videoId, extractorArgs);
                } else {
                    preferredClientArgs.remove(videoId);
                }
                formatsCache.put(videoId, new CachedFormats(parsed));
                lastFormatError = "";
                log.info("Found {} resolution options for {} (profile={})",
                        parsed.size(), videoId, extractorArgs == null ? "default" : extractorArgs);
                return parsed;
            } catch (Exception e) {
                lastErr = e.getMessage() != null ? e.getMessage() : "Unknown yt-dlp error";
                log.warn("Format scan attempt ({}) failed for {}: {}",
                        extractorArgs == null ? "default" : extractorArgs, videoId, lastErr);
                if (isBotBlockError(lastErr) && streamProxyService.getCookiesFilePath() == null) {
                    // No need to hammer extra profiles if datacenter IP requires cookies
                    break;
                }
            }
        }

        if ((isBotBlockError(innertubeErr) || isBotBlockError(lastErr)) && streamProxyService.getCookiesFilePath() == null) {
            String detail = !innertubeErr.isBlank() ? innertubeErr : lastErr;
            lastErr = "YouTube blocked this server IP (" + detail + "). "
                    + "If hosted on Render, add YouTube Netscape cookies via YTDLP_COOKIES_B64, YTDLP_COOKIES, or /etc/secrets/cookies.txt and redeploy.";
        }
        lastFormatError = lastErr;
        log.error("Format scan error for {}: {}", videoId, lastErr);
        throw new RuntimeException(lastErr);
    }

    private List<VideoFormatOption> fetchFormatsViaInnertube(String videoId) throws Exception {
        String lastErr = "";
        try {
            return fetchFormatsViaInnertubeClient(videoId, "IOS", "20.10.4", IOS_USER_AGENT,
                    "\"deviceModel\": \"iPhone16,2\", \"osName\": \"iPhone\", \"osVersion\": \"18.3.2.22D82\",");
        } catch (Exception iosErr) {
            lastErr = iosErr.getMessage() != null ? iosErr.getMessage() : "IOS error";
        }
        try {
            return fetchFormatsViaInnertubeClient(videoId, "ANDROID", "20.10.38", ANDROID_USER_AGENT,
                    "\"osName\": \"Android\", \"osVersion\": \"14\", \"androidSdkVersion\": 34,");
        } catch (Exception androidErr) {
            String msg = androidErr.getMessage() != null ? androidErr.getMessage() : "ANDROID error";
            throw new RuntimeException(!lastErr.isBlank() ? (lastErr + " | " + msg) : msg);
        }
    }

    private List<VideoFormatOption> fetchFormatsViaInnertubeClient(
            String videoId, String clientName, String clientVersion, String userAgent, String extraClientFields) throws Exception {
        String payload = """
                {
                    "context": {
                        "client": {
                            "clientName": %s,
                            "clientVersion": %s,
                            %s
                            "hl": "en",
                            "gl": "US"
                        }
                    },
                    "videoId": %s,
                    "contentCheckOk": true,
                    "racyOk": true
                }
                """.formatted(
                objectMapper.writeValueAsString(clientName),
                objectMapper.writeValueAsString(clientVersion),
                extraClientFields,
                objectMapper.writeValueAsString(videoId)
        );

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("https://www.youtube.com/youtubei/v1/player"))
                .header("Content-Type", "application/json")
                .header("User-Agent", userAgent)
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .timeout(Duration.ofSeconds(12))
                .build();

        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            throw new RuntimeException("Innertube HTTP " + resp.statusCode());
        }

        JsonNode root = objectMapper.readTree(resp.body());
        String status = root.path("playabilityStatus").path("status").asText("");
        if (!"OK".equalsIgnoreCase(status)) {
            String reason = root.path("playabilityStatus").path("reason").asText(status);
            throw new RuntimeException("Innertube playability: " + reason);
        }

        JsonNode streamingData = root.path("streamingData");
        List<JsonNode> allFormats = new ArrayList<>();
        streamingData.path("adaptiveFormats").forEach(allFormats::add);
        streamingData.path("formats").forEach(allFormats::add);
        if (allFormats.isEmpty()) {
            throw new RuntimeException("Innertube returned no formats");
        }

        // Pick best original audio track (reject dubbed tracks where audioIsDefault == false)
        JsonNode chosenAudio = null;
        int bestAudioScore = Integer.MIN_VALUE;
        for (JsonNode f : allFormats) {
            String mime = f.path("mimeType").asText("").toLowerCase(Locale.ROOT);
            String url = f.path("url").asText("");
            if (!mime.startsWith("audio/") || url.isBlank()) continue;

            int score = 0;
            JsonNode audioTrack = f.path("audioTrack");
            if (!audioTrack.isMissingNode() && audioTrack.isObject()) {
                boolean isDef = audioTrack.path("audioIsDefault").asBoolean(false);
                String disp = audioTrack.path("displayName").asText("").toLowerCase(Locale.ROOT);
                score += isDef ? 100_000 : -100_000;
                if (disp.contains("original")) score += 50_000;
            } else {
                score += 20_000;
            }
            if (mime.contains("mp4a")) score += 5_000;
            if (f.path("itag").asInt(0) == 140) score += 1_000;
            score += (int) (f.path("averageBitrate").asLong(f.path("bitrate").asLong(0)) / 1000L);

            if (score > bestAudioScore) {
                bestAudioScore = score;
                chosenAudio = f;
            }
        }

        String audioUrl = chosenAudio != null ? chosenAudio.path("url").asText("") : "";
        String audioItag = chosenAudio != null ? String.valueOf(chosenAudio.path("itag").asInt(140)) : "140";
        long audioBytes = chosenAudio != null ? parseLongSafe(chosenAudio.path("contentLength").asText("0")) : 0L;
        String audioLabel = "Original Audio";
        if (chosenAudio != null) {
            String disp = chosenAudio.path("audioTrack").path("displayName").asText("");
            String trackId = chosenAudio.path("audioTrack").path("id").asText("");
            if (!disp.isBlank()) {
                audioLabel = disp.toLowerCase(Locale.ROOT).contains("original") ? disp : ("Original (" + disp + ")");
            } else if (!trackId.isBlank()) {
                audioLabel = "Original (" + trackId.split("\\.")[0] + ")";
            }
        }

        Map<Integer, List<JsonNode>> byHeight = new HashMap<>();
        for (JsonNode f : allFormats) {
            String mime = f.path("mimeType").asText("").toLowerCase(Locale.ROOT);
            int height = f.path("height").asInt(0);
            String url = f.path("url").asText("");
            if (!mime.startsWith("video/") || height < 144 || url.isBlank()) continue;
            byHeight.computeIfAbsent(height, k -> new ArrayList<>()).add(f);
        }

        List<VideoFormatOption> result = new ArrayList<>();
        List<Integer> heights = new ArrayList<>(byHeight.keySet());
        heights.sort(Comparator.reverseOrder());

        for (int height : heights) {
            JsonNode best = byHeight.get(height).stream()
                    .max(Comparator.comparingInt(this::scoreInnertubeVideo)
                            .thenComparingInt(n -> n.path("fps").asInt(0))
                            .thenComparingLong(n -> n.path("bitrate").asLong(0)))
                    .orElse(null);
            if (best == null) continue;

            String videoUrl = best.path("url").asText("");
            int videoItag = best.path("itag").asInt(0);
            int width = best.path("width").asInt(0);
            int fps = best.path("fps").asInt(30);
            String mime = best.path("mimeType").asText("");
            long videoBytes = parseLongSafe(best.path("contentLength").asText("0"));

            boolean progressive = !best.path("audioQuality").asText("").isBlank() && best.path("mimeType").asText("").contains(",");
            // Adaptive formats in streamingData.adaptiveFormats are video-only
            if (audioUrl.isBlank() && !progressive) continue;

            long totalBytes = progressive ? videoBytes : ((videoBytes > 0 && audioBytes > 0) ? videoBytes + audioBytes : videoBytes);
            String codecName = codecFromMime(mime);
            String videoExt = mime.toLowerCase(Locale.ROOT).contains("webm") ? "webm" : "mp4";

            VideoFormatOption option = new VideoFormatOption();
            option.setHeight(height);
            option.setWidth(width);
            option.setResolution(height + "p");
            option.setBadge(badgeForHeight(height));
            option.setCodec(codecName);
            option.setFps(fps > 0 ? fps : 30);
            option.setFormatSelector(progressive
                    ? String.valueOf(videoItag)
                    : (videoItag + "+" + audioItag + "/bestvideo[height<=" + height + "]+bestaudio[format_note*=original]/best[height<=" + height + "]"));
            option.setEstimatedBytes(totalBytes);
            option.setSizeLabel(totalBytes > 0 ? formatBytes(totalBytes) : "Est. stream");
            option.setProgressive(progressive);
            option.setAudioLabel(audioLabel);
            result.add(option);

            directStreams.put(videoId + "_" + height,
                    new DirectStreamPair(videoUrl, progressive ? "" : audioUrl, videoBytes, progressive ? 0L : audioBytes, videoExt, userAgent));
        }

        return result;
    }

    private int scoreInnertubeVideo(JsonNode f) {
        String mime = f.path("mimeType").asText("").toLowerCase(Locale.ROOT);
        int score = 0;
        if (mime.contains("video/mp4")) score += 200;
        if (mime.contains("avc1")) score += 300;
        else if (mime.contains("av01")) score += 150;
        else if (mime.contains("vp9") || mime.contains("vp09")) score += 100;
        return score;
    }

    private String codecFromMime(String mime) {
        String lower = mime == null ? "" : mime.toLowerCase(Locale.ROOT);
        if (lower.contains("avc1")) return "H.264";
        if (lower.contains("av01")) return "AV1";
        if (lower.contains("vp9") || lower.contains("vp09")) return "VP9";
        return "MP4";
    }

    private boolean isBotBlockError(String msg) {
        if (msg == null) return false;
        String lower = msg.toLowerCase(Locale.ROOT);
        return lower.contains("not a bot")
                || lower.contains("sign in to confirm")
                || lower.contains("login_required")
                || lower.contains("failed to extract any player response");
    }

    private JsonNode runYtDlpJson(String videoUrl, String ytdlp, String extractorArgs) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(ytdlp);
        streamProxyService.appendCommonYtDlpArgs(command);
        if (extractorArgs != null) {
            command.add("--extractor-args");
            command.add(extractorArgs);
        } else if (streamProxyService.getNodeCommand() == null) {
            command.add("--remote-components");
            command.add("ejs:github");
        }
        command.add("--dump-single-json");
        command.add(videoUrl);

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(false);
        Process process = pb.start();

        CompletableFuture<String> stderrFuture = CompletableFuture.supplyAsync(() -> {
            StringBuilder sb = new StringBuilder();
            try (BufferedReader errReader = new BufferedReader(new InputStreamReader(process.getErrorStream()))) {
                String line;
                while ((line = errReader.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            } catch (IOException ignored) {}
            return sb.toString();
        }, downloadExecutor);

        StringBuilder stdout = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                stdout.append(line).append('\n');
            }
        }

        boolean finished = process.waitFor(30, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            throw new RuntimeException("Timed out scanning video formats");
        }
        String stderr = "";
        try {
            stderr = stderrFuture.get(2, TimeUnit.SECONDS).trim();
        } catch (Exception ignored) {}
        if (process.exitValue() != 0 || stdout.isEmpty()) {
            throw new RuntimeException(stderr.isEmpty() ? ("yt-dlp exited with code " + process.exitValue()) : stderr);
        }
        return objectMapper.readTree(stdout.toString());
    }

    private List<VideoFormatOption> parseFormats(JsonNode formatsNode) {
        JsonNode chosenAudio = null;
        int bestAudioScore = Integer.MIN_VALUE;

        for (JsonNode f : formatsNode) {
            String vcodec = f.path("vcodec").asText("none");
            String acodec = f.path("acodec").asText("none");
            if ("none".equals(vcodec) && !"none".equals(acodec) && !acodec.isBlank()) {
                int score = scoreAudioCandidate(f);
                if (score > bestAudioScore) {
                    bestAudioScore = score;
                    chosenAudio = f;
                }
            }
        }

        String audioId = chosenAudio != null ? chosenAudio.path("format_id").asText("") : "";
        long audioSize = chosenAudio != null
                ? chosenAudio.path("filesize").asLong(chosenAudio.path("filesize_approx").asLong(0))
                : 0L;
        String audioLang = chosenAudio != null ? chosenAudio.path("language").asText("") : "";
        String audioLabel = (!audioLang.isBlank()) ? ("Original (" + audioLang + ")") : "Original Audio";

        // Group video formats by height
        Map<Integer, List<JsonNode>> byHeight = new HashMap<>();
        for (JsonNode f : formatsNode) {
            String vcodec = f.path("vcodec").asText("none");
            int height = f.path("height").asInt(0);
            String ext = f.path("ext").asText("");
            if ("none".equals(vcodec) || vcodec.isBlank() || height < 144 || "mhtml".equals(ext)) {
                continue;
            }
            byHeight.computeIfAbsent(height, k -> new ArrayList<>()).add(f);
        }

        List<VideoFormatOption> result = new ArrayList<>();
        List<Integer> heights = new ArrayList<>(byHeight.keySet());
        heights.sort(Comparator.reverseOrder());

        for (int height : heights) {
            List<JsonNode> candidates = byHeight.get(height);
            JsonNode best = candidates.stream()
                    .max(Comparator.comparingInt(this::scoreVideoCandidate)
                            .thenComparingDouble(n -> n.path("fps").asDouble(0))
                            .thenComparingDouble(n -> n.path("tbr").asDouble(0)))
                    .orElse(null);

            if (best == null) continue;

            String formatId = best.path("format_id").asText("");
            String vcodec = best.path("vcodec").asText("");
            String acodec = best.path("acodec").asText("none");
            int width = best.path("width").asInt(0);
            int fps = (int) Math.round(best.path("fps").asDouble(30));
            long videoSize = best.path("filesize").asLong(best.path("filesize_approx").asLong(0));

            boolean hasAudio = !"none".equals(acodec) && !acodec.isBlank();
            String selector;
            long totalBytes;
            if (hasAudio) {
                selector = formatId;
                totalBytes = videoSize;
            } else if (!audioId.isBlank()) {
                selector = formatId + "+" + audioId
                        + "/bestvideo[height<=" + height + "][ext=mp4]+bestaudio[format_note*=original][ext=m4a]"
                        + "/bestvideo[height<=" + height + "][ext=mp4]+bestaudio[language_preference>=0][ext=m4a]"
                        + "/bestvideo[height<=" + height + "]+bestaudio[format_note!*=-dubbed]/best[height<=" + height + "]";
                totalBytes = (videoSize > 0 && audioSize > 0) ? (videoSize + audioSize) : videoSize;
            } else {
                selector = formatId + "+bestaudio[format_note*=original]/" + formatId + "+bestaudio[language_preference>=0]/best[height<=" + height + "]";
                totalBytes = videoSize;
            }

            VideoFormatOption option = new VideoFormatOption();
            option.setHeight(height);
            option.setWidth(width);
            option.setResolution(height + "p");
            option.setBadge(badgeForHeight(height));
            option.setCodec(friendlyCodec(vcodec));
            option.setFps(fps > 0 ? fps : 30);
            option.setFormatSelector(selector);
            option.setEstimatedBytes(totalBytes);
            option.setSizeLabel(totalBytes > 0 ? formatBytes(totalBytes) : "Est. stream");
            option.setProgressive(hasAudio);
            option.setAudioLabel(audioLabel);
            result.add(option);
        }

        return result;
    }

    private int scoreAudioCandidate(JsonNode f) {
        int score = 0;
        String protocol = f.path("protocol").asText("");
        String ext = f.path("ext").asText("");
        String acodec = f.path("acodec").asText("");
        String formatId = f.path("format_id").asText("");
        String note = f.path("format_note").asText("").toLowerCase(Locale.ROOT);
        int langPref = f.path("language_preference").asInt(0);
        double abr = f.path("abr").asDouble(f.path("tbr").asDouble(0));

        // Strongly prioritize original creator audio and reject AI-dubbed tracks
        if (note.contains("original")) score += 100_000;
        if (note.contains("default") && !note.contains("dubbed")) score += 30_000;
        if (note.contains("dubbed") || note.contains("auto-dubbed")) score -= 100_000;
        score += langPref * 2_000;

        if (protocol.startsWith("http")) score += 5_000;
        if ("m4a".equalsIgnoreCase(ext) || acodec.startsWith("mp4a")) score += 2_000;
        if (!formatId.endsWith("-drc")) score += 500;
        score += (int) Math.round(abr);
        return score;
    }

    private int scoreVideoCandidate(JsonNode f) {
        int score = 0;
        String protocol = f.path("protocol").asText("");
        String ext = f.path("ext").asText("");
        String vcodec = f.path("vcodec").asText("");
        String acodec = f.path("acodec").asText("none");

        if (protocol.startsWith("http")) score += 1000;
        if ("mp4".equalsIgnoreCase(ext)) score += 200;
        if (vcodec.startsWith("avc1")) score += 300;       // H.264 universal browser support
        else if (vcodec.startsWith("av01")) score += 150;  // AV1 MP4
        else if (vcodec.startsWith("vp9") || vcodec.startsWith("vp09")) score += 100;
        if (!"none".equals(acodec) && !acodec.isBlank()) score += 20;
        return score;
    }

    private String friendlyCodec(String vcodec) {
        if (vcodec == null) return "MP4";
        if (vcodec.startsWith("avc1")) return "H.264";
        if (vcodec.startsWith("av01")) return "AV1";
        if (vcodec.startsWith("vp9") || vcodec.startsWith("vp09")) return "VP9";
        return vcodec.toUpperCase();
    }

    private String badgeForHeight(int height) {
        if (height >= 2160) return "4K UHD";
        if (height >= 1440) return "2K QHD";
        if (height >= 1080) return "FULL HD";
        if (height >= 720) return "HD";
        if (height >= 480) return "SD";
        return "DATA SAVER";
    }

    /**
     * Starts (or attaches to) a server-side download & MP4 faststart muxing job for the chosen resolution.
     */
    public DownloadJob startDownload(String rawVideoId, int height) {
        String videoId = sanitizeVideoId(rawVideoId);
        if (height <= 0) {
            height = 720;
        }
        String jobId = videoId + "_" + height;

        Path finalFile = getCachedVideoPath(videoId, height);
        try {
            if (Files.isRegularFile(finalFile) && Files.size(finalFile) > 0) {
                DownloadJob existing = jobs.get(jobId);
                if (existing == null || !"DOWNLOADING".equals(existing.status)) {
                    DownloadJob cachedJob = new DownloadJob(videoId, height);
                    cachedJob.status = "READY";
                    cachedJob.percent = 100.0;
                    cachedJob.stageText = "READY TO PLAY (CACHED)";
                    cachedJob.fileSizeBytes = Files.size(finalFile);
                    cachedJob.totalSize = formatBytes(cachedJob.fileSizeBytes);
                    cachedJob.downloadedSize = cachedJob.totalSize;
                    jobs.put(jobId, cachedJob);
                    recordHistory(videoId, height, cachedJob.fileSizeBytes);
                    return cachedJob;
                }
            }
        } catch (IOException ignored) {}

        DownloadJob existing = jobs.get(jobId);
        if (existing != null && ("QUEUED".equals(existing.status) || "DOWNLOADING".equals(existing.status) || "MUXING".equals(existing.status))) {
            return existing;
        }

        DownloadJob job = new DownloadJob(videoId, height);
        jobs.put(jobId, job);

        String selector = resolveFormatSelector(videoId, height);
        final int targetHeight = height;
        downloadExecutor.submit(() -> executeDownloadJob(job, selector, targetHeight));
        return job;
    }

    private String resolveFormatSelector(String videoId, int height) {
        CachedFormats cached = formatsCache.get(videoId);
        if (cached != null) {
            for (VideoFormatOption opt : cached.formats) {
                if (opt.getHeight() == height && opt.getFormatSelector() != null) {
                    return opt.getFormatSelector();
                }
            }
        }
        return "bestvideo[height=" + height + "][vcodec^=avc1][ext=mp4]+bestaudio[format_note*=original][ext=m4a]"
                + "/bestvideo[height=" + height + "][ext=mp4]+bestaudio[language_preference>=0][ext=m4a]"
                + "/bestvideo[height<=" + height + "]+bestaudio[format_note!*=-dubbed]/best[height<=" + height + "]";
    }

    private void executeDownloadJob(DownloadJob job, String selector, int height) {
        Path tempDir = null;
        try {
            evictOldCacheIfNeeded(job.videoId, height);

            job.status = "DOWNLOADING";
            job.stageText = "CONNECTING TO MEDIA CHUNKS...";
            broadcastJob(job);

            tempDir = Files.createTempDirectory(cacheDir, "dl_" + job.jobId + "_");

            // Try fast pure-Java direct chunked download + ffmpeg -c copy first when Innertube URLs exist
            DirectStreamPair directPair = directStreams.get(job.jobId);
            String ffmpeg = streamProxyService.getFfmpegCommand();
            if (directPair != null && !directPair.isExpired() && (directPair.audioUrl.isBlank() || ffmpeg != null)) {
                try {
                    Path producedDirect = downloadAndMuxDirect(job, directPair, tempDir, ffmpeg);
                    if ("CANCELLED".equals(job.status)) return;
                    if (producedDirect != null && Files.size(producedDirect) > 0) {
                        Path target = getCachedVideoPath(job.videoId, height);
                        Files.move(producedDirect, target, StandardCopyOption.REPLACE_EXISTING);
                        finishJobReady(job, target);
                        return;
                    }
                } catch (Exception directErr) {
                    if ("CANCELLED".equals(job.status)) return;
                    log.warn("Direct Innertube download fallback to yt-dlp for {}: {}", job.jobId, directErr.getMessage());
                    directStreams.remove(job.jobId);
                }
            }

            String outputTemplate = tempDir.resolve("media.%(ext)s").toString();

            String ytdlp = streamProxyService.getYtDlpCommand();

            List<String> command = new ArrayList<>();
            command.add(ytdlp);
            streamProxyService.appendCommonYtDlpArgs(command);
            String clientArgs = preferredClientArgs.get(job.videoId);
            if (clientArgs != null) {
                command.add("--extractor-args");
                command.add(clientArgs);
            }
            command.add("--newline");
            command.add("--progress");
            command.add("--progress-template");
            command.add("download:DL_PROG|%(progress.downloaded_bytes)s|%(progress.total_bytes)s|%(progress.total_bytes_estimate)s|%(progress._speed_str)s|%(progress._eta_str)s");
            command.add("-f");
            command.add(selector);
            command.add("--merge-output-format");
            command.add("mp4");
            if (ffmpeg != null) {
                command.add("--postprocessor-args");
                command.add("Merger+ffmpeg:-movflags +faststart");
            }
            command.add("-o");
            command.add(outputTemplate);
            command.add("--force-overwrites");
            command.add("https://www.youtube.com/watch?v=" + job.videoId);

            log.info("Starting download job {} ({}p) with selector [{}]", job.jobId, height, selector);
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            Process process = pb.start();
            job.process = process;

            boolean multiStream = selector.contains("+");
            int streamPart = 0;
            long lastBroadcastMs = 0;
            double lastBroadcastPct = -1;
            StringBuilder recentLogs = new StringBuilder();

            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if ("CANCELLED".equals(job.status)) {
                        break;
                    }
                    String trimmed = line.trim();
                    if (recentLogs.length() < 2000) {
                        recentLogs.append(trimmed).append('\n');
                    }

                    if (trimmed.startsWith("[youtube]") && trimmed.contains("Downloading")) {
                        job.stageText = "RESOLVING MEDIA CHUNKS...";
                        broadcastJob(job);
                        continue;
                    }

                    if (trimmed.startsWith("[download] Destination:")) {
                        streamPart++;
                        if (multiStream && streamPart >= 2) {
                            job.stageText = "DOWNLOADING AUDIO STREAM...";
                        } else {
                            job.stageText = "DOWNLOADING VIDEO STREAM (" + job.resolution + ")...";
                        }
                        broadcastJob(job);
                        continue;
                    }

                    if (trimmed.startsWith("[Merger]") || trimmed.startsWith("[Fixup") || trimmed.startsWith("[VideoConvertor]")) {
                        job.status = "MUXING";
                        job.percent = Math.max(job.percent, 94.0);
                        job.stageText = "MUXING MP4 CHUNKS & FASTSTART...";
                        job.speed = "";
                        job.eta = "";
                        broadcastJob(job);
                        continue;
                    }

                    if (trimmed.startsWith("DL_PROG|")) {
                        String[] parts = trimmed.split("\\|", -1);
                        if (parts.length >= 6) {
                            long dlBytes = parseLongSafe(parts[1]);
                            long totBytes = parseLongSafe(parts[2]);
                            if (totBytes <= 0) totBytes = parseLongSafe(parts[3]);
                            String speedStr = parts[4].trim();
                            String etaStr = parts[5].trim();

                            double rawPct = totBytes > 0 ? Math.min(100.0, (dlBytes * 100.0) / totBytes) : 0.0;
                            double overall = multiStream
                                    ? (streamPart <= 1 ? rawPct * 0.80 : 80.0 + (rawPct * 0.14))
                                    : rawPct * 0.96;

                            job.percent = Math.min(98.5, Math.max(job.percent, overall));
                            if (dlBytes > 0) job.downloadedSize = formatBytes(dlBytes);
                            if (totBytes > 0) job.totalSize = formatBytes(totBytes);
                            job.speed = speedStr.contains("Unknown") || speedStr.equals("NA") ? "" : speedStr;
                            job.eta = etaStr.contains("Unknown") || etaStr.equals("NA") ? "" : etaStr;
                            job.stageText = (multiStream && streamPart >= 2)
                                    ? String.format("DOWNLOADING AUDIO STREAM (%.0f%%)", rawPct)
                                    : String.format("DOWNLOADING %s STREAM (%.1f%%)", job.resolution, rawPct);

                            long now = System.currentTimeMillis();
                            if (now - lastBroadcastMs >= 150 || Math.abs(job.percent - lastBroadcastPct) >= 0.8) {
                                lastBroadcastMs = now;
                                lastBroadcastPct = job.percent;
                                broadcastJob(job);
                            }
                        }
                        continue;
                    }

                    Matcher m = DOWNLOAD_PROGRESS_PATTERN.matcher(trimmed);
                    if (m.find()) {
                        double rawPct = Double.parseDouble(m.group(1));
                        String sizeStr = m.group(2);
                        String speedStr = m.group(3) != null ? m.group(3).trim() : "";
                        String etaStr = m.group(4) != null ? m.group(4).trim() : "";

                        double overall;
                        if (multiStream) {
                            if (streamPart <= 1) {
                                overall = rawPct * 0.80;
                            } else {
                                overall = 80.0 + (rawPct * 0.14);
                            }
                        } else {
                            overall = rawPct * 0.96;
                        }

                        job.percent = Math.min(98.5, Math.max(job.percent, overall));
                        job.totalSize = sizeStr;
                        job.speed = speedStr.contains("Unknown") ? "" : speedStr;
                        job.eta = etaStr.contains("Unknown") ? "" : etaStr;
                        job.stageText = (multiStream && streamPart >= 2)
                                ? String.format("DOWNLOADING AUDIO STREAM (%.0f%%)", rawPct)
                                : String.format("DOWNLOADING %s STREAM (%.1f%%)", job.resolution, rawPct);

                        long now = System.currentTimeMillis();
                        if (now - lastBroadcastMs >= 180 || Math.abs(job.percent - lastBroadcastPct) >= 1.0) {
                            lastBroadcastMs = now;
                            lastBroadcastPct = job.percent;
                            broadcastJob(job);
                        }
                    }
                }
            }

            int exitCode = process.waitFor();
            if ("CANCELLED".equals(job.status)) {
                return;
            }
            if (exitCode != 0) {
                throw new RuntimeException("Download failed (exit " + exitCode + "): " + lastLine(recentLogs.toString()));
            }

            // Locate output file in tempDir
            Path produced = null;
            try (Stream<Path> created = Files.list(tempDir)) {
                produced = created
                        .filter(Files::isRegularFile)
                        .filter(p -> !p.getFileName().toString().endsWith(".part") && !p.getFileName().toString().endsWith(".ytdl"))
                        .max(Comparator.comparingLong(p -> {
                            try { return Files.size(p); } catch (IOException e) { return 0L; }
                        }))
                        .orElse(null);
            }

            if (produced == null || Files.size(produced) == 0) {
                throw new RuntimeException("Output media file was not generated");
            }

            Path target = getCachedVideoPath(job.videoId, height);
            Files.move(produced, target, StandardCopyOption.REPLACE_EXISTING);
            finishJobReady(job, target);
        } catch (Exception e) {
            if (!"CANCELLED".equals(job.status)) {
                log.error("Download job {} failed: {}", job.jobId, e.getMessage());
                job.status = "ERROR";
                job.errorMessage = e.getMessage();
                job.stageText = "DOWNLOAD FAILED";
                broadcastJob(job);
                completeEmitters(job);
            }
        } finally {
            job.process = null;
            deleteDirectoryQuietly(tempDir);
        }
    }

    private void finishJobReady(DownloadJob job, Path target) throws IOException {
        long finalSize = Files.size(target);
        job.fileSizeBytes = finalSize;
        job.totalSize = formatBytes(finalSize);
        job.downloadedSize = job.totalSize;
        job.percent = 100.0;
        job.speed = "";
        job.eta = "00:00";
        job.status = "READY";
        job.stageText = "READY TO PLAY";
        recordHistory(job.videoId, job.height, finalSize);
        broadcastJob(job);
        completeEmitters(job);
        log.info("Download job {} ready ({} bytes)", job.jobId, finalSize);
    }

    private Path downloadAndMuxDirect(DownloadJob job, DirectStreamPair pair, Path tempDir, String ffmpeg) throws Exception {
        boolean hasAudio = pair.audioUrl != null && !pair.audioUrl.isBlank();
        long combinedExpected = pair.videoBytes + pair.audioBytes;
        if (combinedExpected > 0) {
            job.totalSize = formatBytes(combinedExpected);
        }

        Path videoFile = tempDir.resolve("video." + pair.videoExt);
        job.stageText = "DOWNLOADING " + job.resolution + " STREAM...";
        broadcastJob(job);
        downloadGoogleVideoRangeChunks(job, pair.videoUrl, pair.userAgent, videoFile, pair.videoBytes, 0.0, hasAudio ? 80.0 : 96.0);
        if ("CANCELLED".equals(job.status)) return null;

        if (!hasAudio) {
            if (ffmpeg != null && "mp4".equalsIgnoreCase(pair.videoExt)) {
                Path fastOut = tempDir.resolve("fast.mp4");
                runFfmpegRemux(job, ffmpeg, List.of(ffmpeg, "-y", "-i", videoFile.toString(), "-c", "copy", "-movflags", "+faststart", fastOut.toString()));
                return fastOut;
            }
            return videoFile;
        }

        Path audioFile = tempDir.resolve("audio.m4a");
        job.stageText = "DOWNLOADING ORIGINAL AUDIO...";
        broadcastJob(job);
        downloadGoogleVideoRangeChunks(job, pair.audioUrl, pair.userAgent, audioFile, pair.audioBytes, 80.0, 94.0);
        if ("CANCELLED".equals(job.status)) return null;

        job.status = "MUXING";
        job.percent = 95.0;
        job.stageText = "MUXING MP4 CHUNKS & FASTSTART...";
        job.speed = "";
        job.eta = "";
        broadcastJob(job);

        Path mergedOut = tempDir.resolve("merged.mp4");
        runFfmpegRemux(job, ffmpeg, List.of(
                ffmpeg, "-y",
                "-i", videoFile.toString(),
                "-i", audioFile.toString(),
                "-c", "copy",
                "-movflags", "+faststart",
                mergedOut.toString()
        ));
        return mergedOut;
    }

    private void downloadGoogleVideoRangeChunks(DownloadJob job, String urlStr, String userAgent, Path destFile,
                                                long expectedTotal, double pctStart, double pctEnd) throws Exception {
        final long CHUNK_SIZE = 4L * 1024L * 1024L; // 4 MiB chunks avoid YouTube single-stream throttling
        long offset = 0;
        long total = expectedTotal;
        long startTimeMs = System.currentTimeMillis();
        long lastBroadcastMs = 0;

        try (OutputStream out = Files.newOutputStream(destFile)) {
            byte[] buf = new byte[65536];
            while (!"CANCELLED".equals(job.status)) {
                long end = (total > 0) ? Math.min(offset + CHUNK_SIZE - 1, total - 1) : (offset + CHUNK_SIZE - 1);
                HttpURLConnection conn = (HttpURLConnection) URI.create(urlStr).toURL().openConnection();
                conn.setConnectTimeout(10_000);
                conn.setReadTimeout(25_000);
                conn.setRequestProperty("User-Agent", userAgent);
                conn.setRequestProperty("Range", "bytes=" + offset + "-" + end);

                int code = conn.getResponseCode();
                if (code == 403 || code == 410) {
                    conn.disconnect();
                    throw new RuntimeException("Upstream HTTP " + code);
                }
                if (code != 200 && code != 206) {
                    conn.disconnect();
                    throw new RuntimeException("Unexpected HTTP " + code);
                }

                String contentRange = conn.getHeaderField("Content-Range");
                if (contentRange != null) {
                    int slash = contentRange.lastIndexOf('/');
                    if (slash > 0) {
                        long parsed = parseLongSafe(contentRange.substring(slash + 1));
                        if (parsed > 0) total = parsed;
                    }
                } else if (code == 200 && total <= 0) {
                    long cl = conn.getContentLengthLong();
                    if (cl > 0) total = cl;
                }

                long sliceBytes = 0;
                try (InputStream in = conn.getInputStream()) {
                    int read;
                    while ((read = in.read(buf)) != -1) {
                        if ("CANCELLED".equals(job.status)) {
                            conn.disconnect();
                            return;
                        }
                        out.write(buf, 0, read);
                        offset += read;
                        sliceBytes += read;

                        long now = System.currentTimeMillis();
                        if (now - lastBroadcastMs >= 160) {
                            lastBroadcastMs = now;
                            double elapsedSec = Math.max(0.2, (now - startTimeMs) / 1000.0);
                            double bytesPerSec = offset / elapsedSec;
                            double frac = total > 0 ? Math.min(1.0, (double) offset / total) : 0.5;
                            job.percent = Math.max(job.percent, pctStart + frac * (pctEnd - pctStart));
                            job.downloadedSize = formatBytes(offset);
                            if (total > 0) job.totalSize = formatBytes(total);
                            job.speed = formatBytes((long) bytesPerSec) + "/s";
                            if (total > offset && bytesPerSec > 0) {
                                long etaSec = (long) ((total - offset) / bytesPerSec);
                                job.eta = String.format("%02d:%02d", etaSec / 60, etaSec % 60);
                            }
                            broadcastJob(job);
                        }
                    }
                } finally {
                    conn.disconnect();
                }

                if (code == 200 || sliceBytes == 0 || (total > 0 && offset >= total)) {
                    break;
                }
            }
        }
    }

    private void runFfmpegRemux(DownloadJob job, String ffmpeg, List<String> cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        job.process = p;
        StringBuilder out = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (out.length() < 1500) out.append(line).append('\n');
            }
        }
        boolean done = p.waitFor(120, TimeUnit.SECONDS);
        if (!done) {
            p.destroyForcibly();
            throw new RuntimeException("ffmpeg mux timed out");
        }
        if (p.exitValue() != 0) {
            throw new RuntimeException("ffmpeg mux failed: " + lastLine(out.toString()));
        }
    }

    public DownloadJob getJobStatus(String rawVideoId, int height) {
        String videoId = sanitizeVideoId(rawVideoId);
        String jobId = videoId + "_" + height;
        DownloadJob job = jobs.get(jobId);
        if (job != null) {
            return job;
        }
        if (isCached(videoId, height)) {
            DownloadJob readyJob = new DownloadJob(videoId, height);
            readyJob.status = "READY";
            readyJob.percent = 100.0;
            readyJob.stageText = "READY TO PLAY (CACHED)";
            try {
                readyJob.fileSizeBytes = Files.size(getCachedVideoPath(videoId, height));
                readyJob.totalSize = formatBytes(readyJob.fileSizeBytes);
                readyJob.downloadedSize = readyJob.totalSize;
            } catch (IOException ignored) {}
            jobs.put(jobId, readyJob);
            return readyJob;
        }
        return null;
    }

    public SseEmitter subscribeProgress(String rawVideoId, int height) {
        DownloadJob job = startDownload(rawVideoId, height);
        SseEmitter emitter = new SseEmitter(15 * 60 * 1000L);

        Runnable cleanup = () -> job.emitters.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(() -> {
            cleanup.run();
            emitter.complete();
        });
        emitter.onError(ex -> cleanup.run());

        job.emitters.add(emitter);
        try {
            emitter.send(SseEmitter.event().name("progress").data(job.toDto()));
            if ("READY".equals(job.status) || "ERROR".equals(job.status) || "CANCELLED".equals(job.status)) {
                emitter.complete();
                job.emitters.remove(emitter);
            }
        } catch (IOException e) {
            job.emitters.remove(emitter);
        }
        return emitter;
    }

    public void cancelDownload(String rawVideoId, int height) {
        String videoId = sanitizeVideoId(rawVideoId);
        String jobId = videoId + "_" + height;
        DownloadJob job = jobs.get(jobId);
        if (job != null && ("QUEUED".equals(job.status) || "DOWNLOADING".equals(job.status) || "MUXING".equals(job.status))) {
            job.status = "CANCELLED";
            job.stageText = "CANCELLED";
            Process p = job.process;
            if (p != null && p.isAlive()) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
            }
            broadcastJob(job);
            completeEmitters(job);
            jobs.remove(jobId);
        }
    }

    /**
     * Streams a cached local MP4 file via HTTP 206 Byte-Range delivery.
     * Open-ended ranges (e.g. bytes=0-) stream continuously in 64 KB flushed chunks without truncating,
     * while explicit ranges (bytes=start-end) honor exact slice boundaries for chunk prefetching.
     */
    public void streamCachedFile(Path file, HttpServletRequest req, HttpServletResponse res) throws IOException {
        long fileLength = Files.size(file);
        String rangeHeader = req.getHeader("Range");

        res.setContentType("video/mp4");
        res.setHeader("Accept-Ranges", "bytes");
        res.setHeader("Access-Control-Allow-Origin", "*");
        res.setHeader("Access-Control-Allow-Headers", "Range");
        res.setHeader("Access-Control-Expose-Headers", "Content-Range, Content-Length, Accept-Ranges, X-Stream-Chunk-Size, X-Stream-Mode");
        res.setHeader("Cache-Control", "public, max-age=300, no-transform");
        res.setHeader("X-Stream-Mode", "HTTP-206-CONTINUOUS");

        long start = 0;
        long end = fileLength - 1;
        boolean isPartial = false;

        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            isPartial = true;
            String spec = rangeHeader.substring("bytes=".length()).trim();
            int commaIdx = spec.indexOf(',');
            if (commaIdx > 0) {
                spec = spec.substring(0, commaIdx).trim();
            }
            int dashIdx = spec.indexOf('-');
            if (dashIdx < 0) {
                res.setStatus(HttpServletResponse.SC_REQUESTED_RANGE_NOT_SATISFIABLE);
                res.setHeader("Content-Range", "bytes */" + fileLength);
                return;
            }
            String startPart = spec.substring(0, dashIdx).trim();
            String endPart = spec.substring(dashIdx + 1).trim();

            try {
                if (startPart.isEmpty()) {
                    // Suffix range: bytes=-N
                    long suffix = Long.parseLong(endPart);
                    start = Math.max(0, fileLength - suffix);
                    end = fileLength - 1;
                } else {
                    start = Long.parseLong(startPart);
                    if (!endPart.isEmpty()) {
                        end = Math.min(Long.parseLong(endPart), fileLength - 1);
                    } else {
                        // Open-ended range: stream continuously to EOF so playback never stutters between requests
                        end = fileLength - 1;
                    }
                }
            } catch (NumberFormatException e) {
                res.setStatus(HttpServletResponse.SC_REQUESTED_RANGE_NOT_SATISFIABLE);
                res.setHeader("Content-Range", "bytes */" + fileLength);
                return;
            }

            if (start < 0 || start >= fileLength || start > end) {
                res.setStatus(HttpServletResponse.SC_REQUESTED_RANGE_NOT_SATISFIABLE);
                res.setHeader("Content-Range", "bytes */" + fileLength);
                return;
            }
        }

        long contentLength = end - start + 1;
        res.setStatus(isPartial ? HttpServletResponse.SC_PARTIAL_CONTENT : HttpServletResponse.SC_OK);
        if (isPartial) {
            res.setHeader("Content-Range", "bytes " + start + "-" + end + "/" + fileLength);
        }
        res.setHeader("Content-Length", String.valueOf(contentLength));
        res.setHeader("X-Stream-Chunk-Size", String.valueOf(Math.min(contentLength, PREFETCH_CHUNK_BYTES)));

        if ("HEAD".equalsIgnoreCase(req.getMethod())) {
            return;
        }

        byte[] buffer = new byte[65536];
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r");
             OutputStream out = res.getOutputStream()) {
            raf.seek(start);
            long remaining = contentLength;
            int sinceFlush = 0;
            while (remaining > 0) {
                int toRead = (int) Math.min(buffer.length, remaining);
                int read = raf.read(buffer, 0, toRead);
                if (read == -1) break;
                out.write(buffer, 0, read);
                remaining -= read;
                sinceFlush += read;
                if (sinceFlush >= 262144) { // Flush every 256 KB for smooth continuous delivery
                    out.flush();
                    sinceFlush = 0;
                }
            }
            out.flush();
        } catch (IOException e) {
            log.debug("Chunked stream connection closed by client: {}", e.getMessage());
        }
    }

    private void broadcastJob(DownloadJob job) {
        Map<String, Object> dto = job.toDto();
        for (SseEmitter emitter : job.emitters) {
            try {
                emitter.send(SseEmitter.event().name("progress").data(dto));
            } catch (Exception e) {
                job.emitters.remove(emitter);
            }
        }
    }

    private void completeEmitters(DownloadJob job) {
        for (SseEmitter emitter : job.emitters) {
            try {
                emitter.complete();
            } catch (Exception ignored) {}
        }
        job.emitters.clear();
    }

    private void evictOldCacheIfNeeded(String keepVideoId, int keepHeight) {
        try (Stream<Path> stream = Files.list(cacheDir)) {
            List<Path> files = stream
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".mp4"))
                    .sorted(Comparator.comparingLong(p -> p.toFile().lastModified()))
                    .toList();

            long total = 0;
            for (Path p : files) {
                total += Files.size(p);
            }

            String keepName = keepVideoId + "_" + keepHeight + "p.mp4";
            for (Path p : files) {
                if (total <= MAX_CACHE_BYTES) break;
                if (p.getFileName().toString().equals(keepName)) continue;
                long sz = Files.size(p);
                if (Files.deleteIfExists(p)) {
                    total -= sz;
                }
            }
        } catch (IOException ignored) {}
    }

    public void rememberVideoMetadata(String rawVideoId, String title, String channel, String thumbnail) {
        try {
            String videoId = sanitizeVideoId(rawVideoId);
            String safeTitle = (title != null && !title.isBlank()) ? title : ("Video " + videoId);
            String safeChannel = (channel != null && !channel.isBlank()) ? channel : "Unknown";
            String safeThumb = (thumbnail != null && !thumbnail.isBlank())
                    ? thumbnail
                    : ("https://i.ytimg.com/vi/" + videoId + "/hqdefault.jpg");
            videoMetaMap.put(videoId, new VideoMeta(safeTitle, safeChannel, safeThumb));

            synchronized (historyLock) {
                List<VideoHistoryItem> list = loadHistoryLocked();
                boolean changed = false;
                for (VideoHistoryItem item : list) {
                    if (videoId.equals(item.getVideoId()) &&
                            (item.getTitle() == null || item.getTitle().isBlank() || item.getTitle().startsWith("Video "))) {
                        item.setTitle(safeTitle);
                        item.setChannel(safeChannel);
                        item.setThumbnail(safeThumb);
                        changed = true;
                    }
                }
                if (changed) {
                    saveHistoryLocked(list);
                }
            }
        } catch (Exception ignored) {}
    }

    public Map<String, Object> getCacheAndHistorySummary() {
        synchronized (historyLock) {
            List<VideoHistoryItem> list = loadHistoryLocked();
            Map<String, VideoHistoryItem> byId = new LinkedHashMap<>();
            for (VideoHistoryItem item : list) {
                if (item.getId() != null) {
                    byId.put(item.getId(), item);
                }
            }

            long totalDiskBytes = 0L;
            int fileCount = 0;

            try (Stream<Path> files = Files.list(cacheDir)) {
                for (Path p : files.toList()) {
                    String name = p.getFileName().toString();
                    if (Files.isRegularFile(p) && name.endsWith("p.mp4")) {
                        long sz = Files.size(p);
                        totalDiskBytes += sz;
                        fileCount++;

                        int us = name.lastIndexOf('_');
                        int pIdx = name.lastIndexOf("p.mp4");
                        if (us > 0 && pIdx > us) {
                            String vid = name.substring(0, us);
                            int h = extractHeightFromFilename(name);
                            String key = vid + "_" + h;
                            VideoHistoryItem item = byId.get(key);
                            if (item == null) {
                                item = createHistoryItem(vid, h, sz, p.toFile().lastModified());
                                byId.put(key, item);
                            } else {
                                item.setFileExists(true);
                                item.setFileSizeBytes(sz);
                                item.setSizeLabel(formatBytes(sz));
                            }
                        }
                    } else if (Files.isDirectory(p) && name.startsWith("dl_")) {
                        totalDiskBytes += directorySize(p);
                    }
                }
            } catch (IOException ignored) {}

            // Mark missing files
            for (VideoHistoryItem item : byId.values()) {
                boolean exists = item.getVideoId() != null && item.getHeight() > 0 && isCached(item.getVideoId(), item.getHeight());
                item.setFileExists(exists);
            }

            List<VideoHistoryItem> sorted = new ArrayList<>(byId.values());
            sorted.sort(Comparator.comparingLong(VideoHistoryItem::getDownloadedAt).reversed());
            saveHistoryLocked(sorted);

            Map<String, Object> res = new LinkedHashMap<>();
            res.put("totalBytes", totalDiskBytes);
            res.put("totalSizeLabel", formatBytes(totalDiskBytes));
            res.put("fileCount", fileCount);
            res.put("historyCount", sorted.size());
            res.put("history", sorted);
            return res;
        }
    }

    public Map<String, Object> deleteVideoData(String rawVideoId, Integer height, boolean removeHistory) {
        String videoId = sanitizeVideoId(rawVideoId);
        // Cancel matching active jobs
        for (String key : new ArrayList<>(jobs.keySet())) {
            if (key.startsWith(videoId + "_")) {
                if (height == null || key.equals(videoId + "_" + height)) {
                    DownloadJob job = jobs.get(key);
                    if (job != null) {
                        cancelDownload(videoId, job.height);
                    }
                    jobs.remove(key);
                }
            }
        }

        // Delete matching cached files
        try (Stream<Path> files = Files.list(cacheDir)) {
            for (Path p : files.toList()) {
                String name = p.getFileName().toString();
                if (!Files.isRegularFile(p)) continue;
                if (height != null) {
                    if (name.equals(videoId + "_" + height + "p.mp4")) {
                        Files.deleteIfExists(p);
                    }
                } else if (name.startsWith(videoId + "_") && name.endsWith("p.mp4")) {
                    Files.deleteIfExists(p);
                }
            }
        } catch (IOException ignored) {}

        synchronized (historyLock) {
            List<VideoHistoryItem> list = loadHistoryLocked();
            if (removeHistory) {
                list.removeIf(item -> videoId.equals(item.getVideoId()) &&
                        (height == null || item.getHeight() == height));
            } else {
                for (VideoHistoryItem item : list) {
                    if (videoId.equals(item.getVideoId()) &&
                            (height == null || item.getHeight() == height)) {
                        item.setFileExists(false);
                    }
                }
            }
            saveHistoryLocked(list);
        }

        return getCacheAndHistorySummary();
    }

    public Map<String, Object> clearCache(boolean clearHistory) {
        // Cancel all active downloads
        for (DownloadJob job : new ArrayList<>(jobs.values())) {
            if ("QUEUED".equals(job.status) || "DOWNLOADING".equals(job.status) || "MUXING".equals(job.status)) {
                cancelDownload(job.videoId, job.height);
            }
        }
        jobs.clear();

        // Remove all cached mp4 files and temp directories
        try (Stream<Path> files = Files.list(cacheDir)) {
            for (Path p : files.toList()) {
                String name = p.getFileName().toString();
                if (name.equals("history.json") || name.equals("cookies.txt") || name.equals("yt_cookies.txt")) continue;
                if (Files.isDirectory(p)) {
                    deleteDirectoryQuietly(p);
                } else if (Files.isRegularFile(p)) {
                    Files.deleteIfExists(p);
                }
            }
        } catch (IOException ignored) {}

        synchronized (historyLock) {
            if (clearHistory) {
                saveHistoryLocked(new ArrayList<>());
            } else {
                List<VideoHistoryItem> list = loadHistoryLocked();
                for (VideoHistoryItem item : list) {
                    item.setFileExists(false);
                }
                saveHistoryLocked(list);
            }
        }

        return getCacheAndHistorySummary();
    }

    private void recordHistory(String videoId, int height, long fileSizeBytes) {
        synchronized (historyLock) {
            List<VideoHistoryItem> list = loadHistoryLocked();
            String key = videoId + "_" + height;
            list.removeIf(item -> key.equals(item.getId()));
            VideoHistoryItem item = createHistoryItem(videoId, height, fileSizeBytes, System.currentTimeMillis());
            list.add(0, item);
            if (list.size() > 100) {
                list = new ArrayList<>(list.subList(0, 100));
            }
            saveHistoryLocked(list);
        }
    }

    private VideoHistoryItem createHistoryItem(String videoId, int height, long fileSizeBytes, long timestamp) {
        VideoMeta meta = videoMetaMap.get(videoId);
        VideoHistoryItem item = new VideoHistoryItem();
        item.setId(videoId + "_" + height);
        item.setVideoId(videoId);
        item.setTitle(meta != null ? meta.title : ("Video " + videoId));
        item.setChannel(meta != null ? meta.channel : "YouTube");
        item.setThumbnail(meta != null ? meta.thumbnail : ("https://i.ytimg.com/vi/" + videoId + "/hqdefault.jpg"));
        item.setHeight(height);
        item.setResolution(height + "p");
        item.setFileSizeBytes(fileSizeBytes);
        item.setSizeLabel(formatBytes(fileSizeBytes));
        item.setFileExists(isCached(videoId, height));
        item.setDownloadedAt(timestamp);
        return item;
    }

    private List<VideoHistoryItem> loadHistoryLocked() {
        try {
            if (Files.isRegularFile(historyFile) && Files.size(historyFile) > 0) {
                return objectMapper.readValue(historyFile.toFile(), new TypeReference<List<VideoHistoryItem>>() {});
            }
        } catch (Exception e) {
            log.warn("Could not read history file: {}", e.getMessage());
        }
        return new ArrayList<>();
    }

    private void saveHistoryLocked(List<VideoHistoryItem> list) {
        try {
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(historyFile.toFile(), list);
        } catch (IOException e) {
            log.warn("Could not save history file: {}", e.getMessage());
        }
    }

    private long directorySize(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            return walk.filter(Files::isRegularFile).mapToLong(p -> {
                try { return Files.size(p); } catch (IOException e) { return 0L; }
            }).sum();
        } catch (IOException e) {
            return 0L;
        }
    }

    private void deleteDirectoryQuietly(Path dir) {
        if (dir == null) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    private String lastLine(String text) {
        if (text == null || text.isBlank()) return "Unknown error";
        String[] lines = text.trim().split("\\R");
        return lines[lines.length - 1];
    }

    private long parseLongSafe(String s) {
        if (s == null) return 0L;
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb);
        double mb = kb / 1024.0;
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb);
        return String.format(Locale.US, "%.2f GB", mb / 1024.0);
    }
}
