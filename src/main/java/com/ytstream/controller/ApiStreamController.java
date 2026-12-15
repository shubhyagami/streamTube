package com.ytstream.controller;

import com.ytstream.model.VideoFormatOption;
import com.ytstream.model.VideoItem;
import com.ytstream.service.StreamProxyService;
import com.ytstream.service.VideoDownloadService;
import com.ytstream.service.YouTubeSearchService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@RestController
@RequestMapping("/api")
public class ApiStreamController {

    private final StreamProxyService streamProxyService;
    private final VideoDownloadService videoDownloadService;
    private final YouTubeSearchService searchService;

    public ApiStreamController(StreamProxyService streamProxyService,
                               VideoDownloadService videoDownloadService,
                               YouTubeSearchService searchService) {
        this.streamProxyService = streamProxyService;
        this.videoDownloadService = videoDownloadService;
        this.searchService = searchService;
    }

    /**
     * Lightweight health check for Render / container probes.
     */
    @GetMapping("/health")
    public ResponseEntity<Map<String, String>> health() {
        return ResponseEntity.ok(Map.of("status", "UP"));
    }

    /**
     * Diagnostics endpoint showing yt-dlp, ffmpeg, node, and cookies availability (no secrets exposed).
     */
    @GetMapping("/diagnostics")
    public ResponseEntity<Map<String, Object>> diagnostics() {
        return ResponseEntity.ok(videoDownloadService.getDiagnostics());
    }

    /**
     * Lists available resolutions for a YouTube video.
     * Returns 202 SCANNING if yt-dlp is still working in the background so proxies never time out.
     */
    @RequestMapping(value = "/formats/{id}", method = {RequestMethod.GET, RequestMethod.POST})
    public ResponseEntity<?> getFormats(@PathVariable("id") String id) {
        try {
            Optional<List<VideoFormatOption>> maybeFormats = videoDownloadService.tryGetAvailableFormats(id, 4_000L);
            if (maybeFormats.isEmpty()) {
                return ResponseEntity.accepted()
                        .header("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0")
                        .body(Map.of("videoId", id, "status", "SCANNING"));
            }
            return ResponseEntity.ok()
                    .header("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0")
                    .body(Map.of("videoId", id, "status", "READY", "formats", maybeFormats.get()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (Exception e) {
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    /**
     * Starts (or attaches to) downloading the chosen resolution on the server.
     * Supports both POST and GET for strict corporate proxies/tunnels.
     */
    @RequestMapping(value = "/download/{id}", method = {RequestMethod.POST, RequestMethod.GET})
    public ResponseEntity<?> startDownload(@PathVariable("id") String id,
                                           @RequestParam(name = "res", defaultValue = "720") int resolution) {
        try {
            VideoDownloadService.DownloadJob job = videoDownloadService.startDownload(id, resolution);
            return ResponseEntity.ok(job.toDto());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (Exception e) {
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    /**
     * Real-time Server-Sent Events stream of download progress for the selected resolution.
     */
    @GetMapping(value = "/download/events/{id}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamDownloadProgress(@PathVariable("id") String id,
                                             @RequestParam(name = "res", defaultValue = "720") int resolution,
                                             HttpServletResponse response) {
        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader("Cache-Control", "no-cache, no-transform");
        return videoDownloadService.subscribeProgress(id, resolution);
    }

    /**
     * Polling endpoint for download progress & ready-to-play status.
     * Supports POST and GET with strict no-store headers so proxies never cache 0% responses.
     */
    @RequestMapping(value = "/download/status/{id}", method = {RequestMethod.POST, RequestMethod.GET})
    public ResponseEntity<?> getDownloadStatus(@PathVariable("id") String id,
                                               @RequestParam(name = "res", defaultValue = "720") int resolution) {
        try {
            VideoDownloadService.DownloadJob job = videoDownloadService.getJobStatus(id, resolution);
            Map<String, Object> body = (job == null)
                    ? Map.of(
                            "videoId", id,
                            "height", resolution,
                            "status", "IDLE",
                            "percent", 0,
                            "ready", false
                    )
                    : job.toDto();
            return ResponseEntity.ok()
                    .header("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0")
                    .header("Pragma", "no-cache")
                    .header("Expires", "0")
                    .body(body);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    /**
     * Cancels an active download job.
     */
    @RequestMapping(value = "/download/cancel/{id}", method = {RequestMethod.POST, RequestMethod.GET})
    public ResponseEntity<?> cancelDownload(@PathVariable("id") String id,
                                            @RequestParam(name = "res", defaultValue = "720") int resolution) {
        try {
            videoDownloadService.cancelDownload(id, resolution);
            return ResponseEntity.ok(Map.of("cancelled", true));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    /**
     * Returns the direct stream URL as JSON (legacy/fallback).
     */
    @GetMapping("/stream-url/{id}")
    public ResponseEntity<Map<String, String>> getStreamUrl(@PathVariable("id") String id) {
        try {
            String url = streamProxyService.extractStreamUrl(id).get();
            return ResponseEntity.ok(Map.of("url", url));
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    /**
     * Streams video in HTTP 206 Byte-Range chunks from the downloaded cache (or falls back to live proxy).
     */
    @RequestMapping(value = "/stream/{id}", method = {RequestMethod.GET, RequestMethod.HEAD})
    public void streamVideo(@PathVariable("id") String id,
                            @RequestParam(name = "res", required = false) Integer res,
                            HttpServletRequest request,
                            HttpServletResponse response) {
        try {
            Optional<Path> cachedFile = videoDownloadService.findCachedFile(id, res);
            if (cachedFile.isPresent()) {
                videoDownloadService.streamCachedFile(cachedFile.get(), request, response);
                return;
            }
            if (res != null) {
                response.setStatus(HttpServletResponse.SC_NOT_FOUND);
                return;
            }
            streamProxyService.proxyStream(id, request, response);
        } catch (Exception e) {
            if (!response.isCommitted()) {
                response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            }
        }
    }

    /**
     * Returns cache disk usage and download/watch history.
     */
    @RequestMapping(value = "/cache", method = {RequestMethod.GET, RequestMethod.POST})
    public ResponseEntity<Map<String, Object>> getCacheAndHistory() {
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0")
                .header("Pragma", "no-cache")
                .body(videoDownloadService.getCacheAndHistorySummary());
    }

    /**
     * Clears downloaded cache files to free disk space (optionally clearing history too).
     */
    @RequestMapping(value = "/cache/clear", method = {RequestMethod.POST, RequestMethod.DELETE, RequestMethod.GET})
    public ResponseEntity<Map<String, Object>> clearCache(
            @RequestParam(name = "clearHistory", defaultValue = "false") boolean clearHistory) {
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0")
                .body(videoDownloadService.clearCache(clearHistory));
    }

    /**
     * Removes a single video's downloaded file and/or history entry.
     */
    @RequestMapping(value = "/cache/delete/{id}", method = {RequestMethod.POST, RequestMethod.DELETE, RequestMethod.GET})
    public ResponseEntity<?> deleteVideoCache(
            @PathVariable("id") String id,
            @RequestParam(name = "res", required = false) Integer resolution,
            @RequestParam(name = "removeHistory", defaultValue = "true") boolean removeHistory) {
        try {
            return ResponseEntity.ok()
                    .header("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0")
                    .body(videoDownloadService.deleteVideoData(id, resolution, removeHistory));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    /**
     * Search suggestions API
     */
    @GetMapping("/suggestions")
    public ResponseEntity<Map<String, Object>> getSuggestions(@RequestParam(name = "q", defaultValue = "") String query) {
        List<String> suggestions = searchService.getSuggestions(query);
        return ResponseEntity.ok(Map.of("suggestions", suggestions));
    }

    /**
     * Search API for JSON clients
     */
    @GetMapping("/search")
    public ResponseEntity<Map<String, Object>> searchVideos(@RequestParam(name = "q", defaultValue = "") String query) {
        List<VideoItem> results = searchService.search(query);
        return ResponseEntity.ok(Map.of("results", results));
    }
}
