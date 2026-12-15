package com.ytstream.model;

public class VideoFormatOption {
    private int height;
    private int width;
    private String resolution;
    private String badge;
    private String codec;
    private int fps;
    private String formatSelector;
    private long estimatedBytes;
    private String sizeLabel;
    private boolean cached;
    private boolean progressive;
    private String audioLabel;

    public VideoFormatOption() {}

    public int getHeight() { return height; }
    public void setHeight(int height) { this.height = height; }

    public int getWidth() { return width; }
    public void setWidth(int width) { this.width = width; }

    public String getResolution() { return resolution; }
    public void setResolution(String resolution) { this.resolution = resolution; }

    public String getBadge() { return badge; }
    public void setBadge(String badge) { this.badge = badge; }

    public String getCodec() { return codec; }
    public void setCodec(String codec) { this.codec = codec; }

    public int getFps() { return fps; }
    public void setFps(int fps) { this.fps = fps; }

    public String getFormatSelector() { return formatSelector; }
    public void setFormatSelector(String formatSelector) { this.formatSelector = formatSelector; }

    public long getEstimatedBytes() { return estimatedBytes; }
    public void setEstimatedBytes(long estimatedBytes) { this.estimatedBytes = estimatedBytes; }

    public String getSizeLabel() { return sizeLabel; }
    public void setSizeLabel(String sizeLabel) { this.sizeLabel = sizeLabel; }

    public boolean isCached() { return cached; }
    public void setCached(boolean cached) { this.cached = cached; }

    public boolean isProgressive() { return progressive; }
    public void setProgressive(boolean progressive) { this.progressive = progressive; }

    public String getAudioLabel() { return audioLabel; }
    public void setAudioLabel(String audioLabel) { this.audioLabel = audioLabel; }
}
