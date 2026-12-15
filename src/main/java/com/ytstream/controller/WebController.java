package com.ytstream.controller;

import com.ytstream.model.VideoDetail;
import com.ytstream.model.VideoFormatOption;
import com.ytstream.model.VideoItem;
import com.ytstream.service.VideoDownloadService;
import com.ytstream.service.YouTubeSearchService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.List;

@Controller
public class WebController {

    private static final Logger log = LoggerFactory.getLogger(WebController.class);
    private final YouTubeSearchService searchService;
    private final VideoDownloadService videoDownloadService;
    private volatile List<VideoItem> cachedTrending = List.of();
    private volatile long trendingCachedAt = 0L;

    public WebController(YouTubeSearchService searchService, VideoDownloadService videoDownloadService) {
        this.searchService = searchService;
        this.videoDownloadService = videoDownloadService;
    }

    @GetMapping("/")
    public String index(Model model) {
        long now = System.currentTimeMillis();
        if (cachedTrending.isEmpty() || (now - trendingCachedAt) > 10 * 60 * 1000L) {
            List<VideoItem> trending = searchService.search("trending music 2026");
            if (trending.isEmpty()) {
                trending = searchService.search("lofi beats");
            }
            if (!trending.isEmpty()) {
                cachedTrending = trending;
                trendingCachedAt = now;
            }
        }
        model.addAttribute("trending", cachedTrending);
        return "index";
    }

    @GetMapping("/search")
    public String search(@RequestParam(name = "q", required = false) String query, Model model) {
        if (query != null && !query.isBlank()) {
            List<VideoItem> results = searchService.search(query);
            model.addAttribute("query", query);
            model.addAttribute("results", results);
        } else {
            model.addAttribute("query", "");
            model.addAttribute("results", List.of());
        }
        return "search";
    }

    @GetMapping("/watch")
    public String watch(@RequestParam(name = "v") String videoId,
                        @RequestParam(name = "res", required = false) Integer res,
                        Model model) {
        VideoDetail detail = searchService.getVideoDetails(videoId);
        videoDownloadService.rememberVideoMetadata(videoId, detail.getTitle(), detail.getChannel(), detail.getThumbnail());
        model.addAttribute("video", detail);
        model.addAttribute("preselectedRes", res);

        List<VideoFormatOption> formats = null;
        try {
            // Wait at most 1.5s so /watch renders fast even on slow Render CPUs while scan continues async
            formats = videoDownloadService.tryGetAvailableFormats(videoId, 1_500L).orElse(null);
        } catch (Exception e) {
            log.info("Deferring format scan for {} to client API: {}", videoId, e.getMessage());
        }
        model.addAttribute("initialFormats", formats);
        return "watch";
    }
}
