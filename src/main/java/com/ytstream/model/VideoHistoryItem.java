package com.ytstream.model;

public class VideoHistoryItem {
    private String id;
    private String videoId;
    private String title;
    private String channel;
    private String thumbnail;
    private int height;
    private String resolution;
    private long fileSizeBytes;
    private String sizeLabel;
    private boolean fileExists;
    private long downloadedAt;

    public VideoHistoryItem() {}

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getVideoId() { return videoId; }
    public void setVideoId(String videoId) { this.videoId = videoId; }

    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }

    public String getChannel() { return channel; }
    public void setChannel(String channel) { this.channel = channel; }

    public String getThumbnail() { return thumbnail; }
    public void setThumbnail(String thumbnail) { this.thumbnail = thumbnail; }

    public int getHeight() { return height; }
    public void setHeight(int height) { this.height = height; }

    public String getResolution() { return resolution; }
    public void setResolution(String resolution) { this.resolution = resolution; }

    public long getFileSizeBytes() { return fileSizeBytes; }
    public void setFileSizeBytes(long fileSizeBytes) { this.fileSizeBytes = fileSizeBytes; }

    public String getSizeLabel() { return sizeLabel; }
    public void setSizeLabel(String sizeLabel) { this.sizeLabel = sizeLabel; }

    public boolean isFileExists() { return fileExists; }
    public void setFileExists(boolean fileExists) { this.fileExists = fileExists; }

    public long getDownloadedAt() { return downloadedAt; }
    public void setDownloadedAt(long downloadedAt) { this.downloadedAt = downloadedAt; }
}
