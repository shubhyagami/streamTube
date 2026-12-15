// ===== YT Stream Spring Boot UI Scripts =====

const APP_BASE = (() => {
    const meta = document.querySelector('meta[name="app-base"]');
    let base = meta ? (meta.getAttribute('content') || '') : '';
    if (!base || base === '/') {
        const path = window.location.pathname || '/';
        const m = path.match(/^(.*\/)(?:watch|search)?$/);
        base = m ? m[1] : '/';
    }
    if (!base.endsWith('/')) base += '/';
    return base;
})();

function apiUrl(path) {
    return APP_BASE + String(path || '').replace(/^\/+/, '');
}

async function fetchJsonSafe(url) {
    const sep = url.includes('?') ? '&' : '?';

    async function doFetch(targetUrl, method) {
        const res = await fetch(targetUrl, {
            method,
            cache: 'no-store',
            credentials: 'same-origin'
        });
        const rawText = await res.text();
        let data = null;
        try {
            data = rawText ? JSON.parse(rawText) : {};
        } catch (e) {
            data = null;
        }
        return { res, data, rawText };
    }

    let attempt;
    try {
        attempt = await doFetch(url, 'POST');
        if (attempt.data === null || attempt.res.status === 405 || attempt.res.status === 403) {
            attempt = await doFetch(`${url}${sep}_t=${Date.now()}`, 'GET');
        }
    } catch (postErr) {
        attempt = await doFetch(`${url}${sep}_t=${Date.now()}`, 'GET');
    }

    if (attempt.data === null) {
        const status = attempt.res.status;
        if (status === 502 || status === 503 || status === 504) {
            const err = new Error(`Server gateway timeout/waking (HTTP ${status}). Retrying...`);
            err.isTransient = true;
            throw err;
        }
        throw new Error(`Server returned non-JSON response (HTTP ${status}). Check /api/diagnostics.`);
    }

    return { res: attempt.res, data: attempt.data };
}

document.addEventListener('DOMContentLoaded', () => {
    initSearch();
    initCacheAndHistoryManager();
    initPlayer();
    initDescriptionToggle();
    initAudioStudio();
});

// ===== Search & Autocomplete =====
function initSearch() {
    const searchInput = document.getElementById('search-input');
    const searchClear = document.getElementById('search-clear');
    const suggestionsDropdown = document.getElementById('suggestions-dropdown');
    const searchForm = document.getElementById('search-form');

    if (!searchInput) return;

    let debounceTimer = null;
    let activeSuggestionIndex = -1;

    const updateClearBtn = () => {
        if (searchClear) {
            searchClear.classList.toggle('visible', searchInput.value.trim().length > 0);
        }
    };
    updateClearBtn();

    searchInput.addEventListener('input', (e) => {
        updateClearBtn();
        const query = e.target.value.trim();

        clearTimeout(debounceTimer);
        if (query.length > 1) {
            debounceTimer = setTimeout(() => fetchSuggestions(query), 200);
        } else {
            closeSuggestions();
        }
    });

    searchInput.addEventListener('keydown', (e) => {
        if (!suggestionsDropdown) return;
        const items = suggestionsDropdown.querySelectorAll('.suggestion-item');

        if (e.key === 'ArrowDown') {
            e.preventDefault();
            activeSuggestionIndex = Math.min(activeSuggestionIndex + 1, items.length - 1);
            updateActiveItem(items);
        } else if (e.key === 'ArrowUp') {
            e.preventDefault();
            activeSuggestionIndex = Math.max(activeSuggestionIndex - 1, -1);
            updateActiveItem(items);
        } else if (e.key === 'Enter') {
            if (activeSuggestionIndex >= 0 && items[activeSuggestionIndex]) {
                e.preventDefault();
                searchInput.value = items[activeSuggestionIndex].dataset.text;
                closeSuggestions();
                searchForm.submit();
            }
        } else if (e.key === 'Escape') {
            closeSuggestions();
        }
    });

    if (searchClear) {
        searchClear.addEventListener('click', () => {
            searchInput.value = '';
            updateClearBtn();
            closeSuggestions();
            searchInput.focus();
        });
    }

    document.addEventListener('click', (e) => {
        if (!e.target.closest('.search-container')) {
            closeSuggestions();
        }
    });

    function updateActiveItem(items) {
        items.forEach((item, idx) => {
            item.classList.toggle('active', idx === activeSuggestionIndex);
        });
    }

    async function fetchSuggestions(query) {
        try {
            const res = await fetch(apiUrl(`api/suggestions?q=${encodeURIComponent(query)}`), {
                credentials: 'same-origin'
            });
            const data = await res.json();
            const suggestions = data.suggestions || [];

            if (suggestions.length === 0) {
                closeSuggestions();
                return;
            }

            suggestionsDropdown.innerHTML = suggestions.slice(0, 8).map(text => `
                <div class="suggestion-item" data-text="${escapeHtml(text)}">
                    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><circle cx="11" cy="11" r="8"/><line x1="21" y1="21" x2="16.65" y2="16.65"/></svg>
                    <span>${escapeHtml(text)}</span>
                </div>
            `).join('');

            suggestionsDropdown.querySelectorAll('.suggestion-item').forEach(item => {
                item.addEventListener('click', () => {
                    searchInput.value = item.dataset.text;
                    closeSuggestions();
                    searchForm.submit();
                });
            });

            activeSuggestionIndex = -1;
            suggestionsDropdown.classList.add('active');
        } catch (err) {
            console.debug('Suggestions error:', err);
        }
    }

    function closeSuggestions() {
        if (suggestionsDropdown) {
            suggestionsDropdown.classList.remove('active');
            activeSuggestionIndex = -1;
        }
    }
}

// ===== Video Player Lifecycle, Resolution Picker & Chunked Streaming =====
function initPlayer() {
    const video = document.getElementById('video-player');
    const overlay = document.getElementById('stream-stage-overlay');
    if (!video || !overlay) return;

    const videoId = video.dataset.videoId;
    if (!videoId) return;

    const stageResolution = document.getElementById('stage-resolution');
    const stageProgress = document.getElementById('stage-progress');
    const stageReady = document.getElementById('stage-ready');
    const stageBuffering = document.getElementById('stage-buffering');

    const resLoading = document.getElementById('res-loading');
    const resError = document.getElementById('res-error');
    const resErrorMsg = document.getElementById('res-error-msg');
    const resRetryBtn = document.getElementById('res-retry-btn');
    const resolutionGrid = document.getElementById('resolution-grid');
    const autoplayCheckbox = document.getElementById('autoplay-when-ready');

    const dlResLabel = document.getElementById('dl-res-label');
    const dlStageText = document.getElementById('dl-stage-text');
    const dlStatusChip = document.getElementById('dl-status-chip');
    const dlPercent = document.getElementById('dl-percent');
    const dlProgressBar = document.getElementById('dl-progress-bar');
    const dlSize = document.getElementById('dl-size');
    const dlSpeed = document.getElementById('dl-speed');
    const dlEta = document.getElementById('dl-eta');
    const dlCancelBtn = document.getElementById('dl-cancel-btn');

    const readyMeta = document.getElementById('ready-meta');
    const readyPlayBtn = document.getElementById('ready-play-btn');
    const readyChangeResBtn = document.getElementById('ready-change-res-btn');

    const hudStatus = document.getElementById('hud-status');
    const hudChunkTelemetry = document.getElementById('hud-chunk-telemetry');
    const changeResBtn = document.getElementById('change-res-btn');
    const hudActiveRes = document.getElementById('hud-active-res');

    let currentStage = 'resolution';
    let activeHeight = null;
    let activeOption = null;
    let activeEventSource = null;
    let pollTimer = null;
    let streamLoaded = false;
    let chunkAbortController = null;
    let readyBlobUrl = null;
    let usingBlobUrl = false;
    let preloadState = { loadedBytes: 0, totalBytes: 0, pct: 0, completed: false };

    function resetChunkPreload() {
        if (chunkAbortController) {
            chunkAbortController.abort();
            chunkAbortController = null;
        }
        if (readyBlobUrl) {
            URL.revokeObjectURL(readyBlobUrl);
            readyBlobUrl = null;
        }
        usingBlobUrl = false;
        preloadState = { loadedBytes: 0, totalBytes: 0, pct: 0, completed: false };
    }

    function showStage(stage) {
        currentStage = stage;
        [stageResolution, stageProgress, stageReady, stageBuffering].forEach(el => {
            if (el) el.classList.remove('active');
        });

        if (stage === 'playing') {
            overlay.classList.add('hidden');
            if (hudStatus) hudStatus.textContent = '[STREAMING // HTTP 206]';
            return;
        }

        overlay.classList.remove('hidden');
        if (stage === 'resolution' && stageResolution) {
            stageResolution.classList.add('active');
            if (hudStatus) hudStatus.textContent = '[SELECT RESOLUTION]';
        } else if (stage === 'progress' && stageProgress) {
            stageProgress.classList.add('active');
            if (hudStatus) hudStatus.textContent = `[DOWNLOADING ${activeHeight || ''}p]`;
        } else if (stage === 'ready' && stageReady) {
            stageReady.classList.add('active');
            if (hudStatus) hudStatus.textContent = '[READY TO PLAY]';
        } else if (stage === 'buffering' && stageBuffering) {
            stageBuffering.classList.add('active');
            if (hudStatus) hudStatus.textContent = '[BUFFERING CHUNK]';
        }
    }

    function stopTracking() {
        if (activeEventSource) {
            activeEventSource.close();
            activeEventSource = null;
        }
        if (pollTimer) {
            clearInterval(pollTimer);
            pollTimer = null;
        }
    }

    function renderResolutionCards(formats) {
        if (!formats || formats.length === 0) {
            throw new Error('No playable video resolutions were found.');
        }

        resolutionGrid.innerHTML = formats.map((opt, idx) => `
            <button type="button" class="res-card ${opt.cached ? 'cached' : ''}" data-idx="${idx}">
                <div class="res-card-top">
                    <span class="res-name">${escapeHtml(opt.resolution)}</span>
                    <span class="res-tag ${opt.cached ? 'cached-tag' : ''}">
                        ${opt.cached ? 'CACHED' : escapeHtml(opt.badge)}
                    </span>
                </div>
                <div class="res-meta">${escapeHtml(opt.codec)} • ${opt.fps}fps • ${escapeHtml(opt.sizeLabel)}</div>
                <div class="res-meta">${escapeHtml(opt.audioLabel || 'Original Audio')}</div>
                <div class="res-action">${opt.cached ? '⚡ READY // STREAM NOW' : '⬇ DOWNLOAD & STREAM'}</div>
            </button>
        `).join('');

        resolutionGrid.querySelectorAll('.res-card').forEach(card => {
            card.addEventListener('click', () => {
                const opt = formats[parseInt(card.dataset.idx, 10)];
                if (opt) startResolutionDownload(opt);
            });
        });

        resLoading.style.display = 'none';
        resError.style.display = 'none';
        resolutionGrid.style.display = 'grid';
    }

    async function loadAvailableResolutions(forceRefresh = false) {
        stopTracking();
        showStage('resolution');
        resLoading.style.display = 'flex';
        resError.style.display = 'none';
        resolutionGrid.style.display = 'none';
        resolutionGrid.innerHTML = '';

        if (!forceRefresh && Array.isArray(window.__INITIAL_FORMATS__) && window.__INITIAL_FORMATS__.length > 0) {
            try {
                renderResolutionCards(window.__INITIAL_FORMATS__);
                return;
            } catch (e) {
                console.debug('Initial formats fallback to API:', e);
            }
        }

        const resLoadingText = resLoading ? resLoading.querySelector('.loading-text') : null;
        if (resLoadingText) resLoadingText.textContent = 'SCANNING AVAILABLE RESOLUTIONS...';

        try {
            const formatsUrl = apiUrl(`api/formats/${encodeURIComponent(videoId)}`);
            const MAX_SCAN_POLLS = 20;
            let finalFormats = null;
            let transientErrors = 0;

            for (let attempt = 0; attempt < MAX_SCAN_POLLS; attempt++) {
                let result;
                try {
                    result = await fetchJsonSafe(formatsUrl);
                    transientErrors = 0;
                } catch (err) {
                    if (err.isTransient && transientErrors < 4) {
                        transientErrors++;
                        if (resLoadingText) {
                            resLoadingText.textContent = `SERVER STARTING / WAKING UP... (${transientErrors})`;
                        }
                        await new Promise(r => setTimeout(r, 2500));
                        continue;
                    }
                    throw err;
                }

                const { res, data } = result;
                if (res.status === 202 || data.status === 'SCANNING') {
                    if (resLoadingText) {
                        resLoadingText.textContent = `SCANNING AVAILABLE RESOLUTIONS... (${attempt + 1})`;
                    }
                    await new Promise(r => setTimeout(r, 1500));
                    continue;
                }
                if (!res.ok || data.error) {
                    throw new Error(data.error || `Failed to scan resolutions (HTTP ${res.status})`);
                }
                finalFormats = data.formats || [];
                break;
            }

            if (finalFormats === null) {
                throw new Error('Resolution scan is taking too long on server. Click Retry Scan.');
            }

            renderResolutionCards(finalFormats);
        } catch (err) {
            resLoading.style.display = 'none';
            resError.style.display = 'flex';
            const msg = (err && err.message) ? err.message : 'Unable to fetch video resolutions.';
            resErrorMsg.textContent = msg.toLowerCase().includes('failed to fetch')
                ? `Could not reach server API (${window.location.origin}). Check port forwarding/tunnel connection and retry.`
                : msg;
        }
    }

    async function startResolutionDownload(opt) {
        stopTracking();
        streamLoaded = false;
        activeOption = opt;
        activeHeight = opt.height;

        if (dlResLabel) dlResLabel.textContent = `${opt.resolution} (${opt.badge})`;
        if (dlStageText) dlStageText.textContent = 'STARTING SERVER DOWNLOAD...';
        if (dlStatusChip) dlStatusChip.textContent = 'QUEUED';
        if (dlPercent) dlPercent.textContent = '0.0%';
        if (dlProgressBar) {
            dlProgressBar.style.width = '0%';
            dlProgressBar.classList.remove('complete');
        }
        if (dlSize) dlSize.textContent = `SIZE: ${opt.sizeLabel || '--'}`;
        if (dlSpeed) dlSpeed.textContent = 'SPEED: --';
        if (dlEta) dlEta.textContent = 'ETA: --';

        showStage('progress');

        try {
            const downloadApiUrl = apiUrl(`api/download/${encodeURIComponent(videoId)}?res=${opt.height}`);
            const { res: startRes, data: initialData } = await fetchJsonSafe(downloadApiUrl);
            if (!startRes.ok || initialData.error) {
                throw new Error(initialData.error || 'Failed to start download');
            }

            applyProgressUpdate(initialData, opt);
            if (initialData.status === 'READY' || initialData.status === 'ERROR') {
                return;
            }

            // Subscribe via SSE for real-time progress bar
            const sseUrl = apiUrl(`api/download/events/${encodeURIComponent(videoId)}?res=${opt.height}`);
            activeEventSource = new EventSource(sseUrl, { withCredentials: true });
            activeEventSource.addEventListener('progress', (event) => {
                try {
                    const data = JSON.parse(event.data);
                    applyProgressUpdate(data, opt);
                } catch (e) {
                    console.debug('SSE parse error:', e);
                }
            });
            activeEventSource.onerror = () => {
                if (activeEventSource) {
                    activeEventSource.close();
                    activeEventSource = null;
                }
            };

            const pollStatus = async () => {
                try {
                    const statusBaseUrl = apiUrl(`api/download/status/${encodeURIComponent(videoId)}?res=${opt.height}`);
                    let stRes;
                    try {
                        // Prefer POST so corporate proxies (e.g. Zscaler) never cache or redirect status polls
                        stRes = await fetch(statusBaseUrl, {
                            method: 'POST',
                            cache: 'no-store',
                            credentials: 'same-origin'
                        });
                    } catch (postErr) {
                        stRes = await fetch(`${statusBaseUrl}&_t=${Date.now()}`, {
                            method: 'GET',
                            cache: 'no-store',
                            credentials: 'same-origin'
                        });
                    }
                    if (!stRes.ok) {
                        if (dlStageText) dlStageText.textContent = `WAITING FOR STATUS (HTTP ${stRes.status})...`;
                        return;
                    }
                    const rawText = await stRes.text();
                    let data;
                    try {
                        data = JSON.parse(rawText);
                    } catch (parseErr) {
                        // Retry via GET cache-busted if proxy returned non-JSON on POST
                        const getRes = await fetch(`${statusBaseUrl}&_t=${Date.now()}`, {
                            method: 'GET',
                            cache: 'no-store',
                            credentials: 'same-origin'
                        });
                        data = await getRes.json();
                    }
                    applyProgressUpdate(data, opt);
                } catch (e) {
                    console.debug('Status poll error:', e);
                    if (dlStageText) dlStageText.textContent = `SYNCING PROGRESS (${e.message || 'retrying'})...`;
                }
            };

            // Fallback polling so progress never stalls even if SSE is buffered by a proxy
            setTimeout(pollStatus, 350);
            pollTimer = setInterval(pollStatus, 800);
        } catch (err) {
            stopTracking();
            showStage('resolution');
            resLoading.style.display = 'none';
            resolutionGrid.style.display = 'none';
            resError.style.display = 'flex';
            const msg = (err && err.message) ? err.message : 'Download failed.';
            resErrorMsg.textContent = msg.toLowerCase().includes('failed to fetch')
                ? 'Could not reach server to start download (Failed to fetch). Check your port forwarding/tunnel connection.'
                : msg;
        }
    }

    function applyProgressUpdate(data, opt) {
        if (!data || data.height !== activeHeight) return;

        const pct = Math.max(0, Math.min(100, Number(data.percent || 0)));
        if (dlPercent) dlPercent.textContent = `${pct.toFixed(1)}%`;
        if (dlProgressBar) dlProgressBar.style.width = `${pct}%`;
        if (dlStageText && data.stageText) dlStageText.textContent = data.stageText;
        if (dlStatusChip && data.status) dlStatusChip.textContent = data.status;
        if (dlSize) {
            if (data.downloadedSize && data.totalSize) {
                dlSize.textContent = `SIZE: ${data.downloadedSize} / ${data.totalSize}`;
            } else {
                dlSize.textContent = `SIZE: ${data.totalSize || opt.sizeLabel || '--'}`;
            }
        }
        if (dlSpeed) dlSpeed.textContent = `SPEED: ${data.speed || '--'}`;
        if (dlEta) dlEta.textContent = `ETA: ${data.eta || '--'}`;

        if (data.status === 'READY') {
            stopTracking();
            if (dlProgressBar) {
                dlProgressBar.style.width = '100%';
                dlProgressBar.classList.add('complete');
            }
            if (dlPercent) dlPercent.textContent = '100.0%';
            onDownloadReady(data, opt);
        } else if (data.status === 'ERROR') {
            stopTracking();
            showStage('resolution');
            resLoading.style.display = 'none';
            resolutionGrid.style.display = 'none';
            resError.style.display = 'flex';
            resErrorMsg.textContent = data.errorMessage || 'Download failed on server.';
        }
    }

    function onDownloadReady(data, opt) {
        if (streamLoaded) return;
        streamLoaded = true;
        resetChunkPreload();

        const sizeText = data.totalSize || opt.sizeLabel || 'MP4';
        if (readyMeta) {
            readyMeta.textContent = `${opt.resolution} (${opt.badge}) • ${sizeText} • CONTINUOUS CHUNK STREAM`;
        }
        if (hudActiveRes) hudActiveRes.textContent = opt.resolution;
        if (changeResBtn) changeResBtn.style.display = 'inline-flex';
        const vpResBadgeBtn = document.getElementById('vp-res-badge-btn');
        if (vpResBadgeBtn) {
            vpResBadgeBtn.textContent = opt.resolution;
            vpResBadgeBtn.style.display = 'inline-block';
        }
        if (hudChunkTelemetry) {
            hudChunkTelemetry.style.display = 'inline-block';
            hudChunkTelemetry.textContent = '[CONTINUOUS CHUNK STREAM: LOADING...]';
        }

        // Refresh navbar cache badge
        if (typeof window.refreshCacheSummaryBadge === 'function') {
            window.refreshCacheSummaryBadge();
        }

        const streamUrl = apiUrl(`api/stream/${encodeURIComponent(videoId)}?res=${opt.height}`);

        // Load continuous HTTP 206 stream URL immediately
        video.src = streamUrl;
        video.load();

        // Continuously prefetch all chunks in the background (whether played or paused)
        startContinuousChunkPreload(streamUrl, Number(data.fileSizeBytes || 0));

        showStage('ready');

        const shouldAutoPlay = autoplayCheckbox ? autoplayCheckbox.checked : true;
        if (shouldAutoPlay) {
            // Brief moment so user clearly sees "READY TO PLAY VIDEO" state before playback starts
            setTimeout(() => {
                if (currentStage === 'ready') {
                    attemptPlay();
                }
            }, 550);
        }
    }

    function upgradeVideoToFullBlob(forcePlay) {
        if (!readyBlobUrl || usingBlobUrl) return;
        usingBlobUrl = true;
        const savedTime = Number.isFinite(video.currentTime) ? video.currentTime : 0;
        const wasPlaying = forcePlay || !video.paused;
        video.src = readyBlobUrl;
        video.addEventListener('loadedmetadata', () => {
            if (savedTime > 0 && savedTime < (video.duration || Infinity)) {
                video.currentTime = savedTime;
            }
            if (wasPlaying) {
                video.play().catch(() => {});
            }
        }, { once: true });
        video.load();
    }

    async function startContinuousChunkPreload(streamUrl, knownTotalBytes) {
        const MAX_PRELOAD_BYTES = 350 * 1024 * 1024; // 350 MiB safety cap for in-browser RAM Blob
        if (knownTotalBytes > MAX_PRELOAD_BYTES) {
            preloadState.totalBytes = knownTotalBytes;
            updateBufferedTelemetry();
            return;
        }

        const CHUNK_BYTES = 2 * 1024 * 1024; // 2 MiB sequential HTTP 206 slices
        const controller = new AbortController();
        chunkAbortController = controller;
        const chunks = [];
        let offset = 0;
        let total = knownTotalBytes || 0;

        preloadState = { loadedBytes: 0, totalBytes: total, pct: 0, completed: false };

        try {
            while (!controller.signal.aborted) {
                const reqEnd = total > 0 ? Math.min(offset + CHUNK_BYTES - 1, total - 1) : (offset + CHUNK_BYTES - 1);
                const res = await fetch(streamUrl, {
                    headers: { 'Range': `bytes=${offset}-${reqEnd}` },
                    credentials: 'same-origin',
                    signal: controller.signal
                });

                if (!res.ok) break;

                if (res.status === 206) {
                    const cr = res.headers.get('Content-Range');
                    if (cr) {
                        const slash = cr.lastIndexOf('/');
                        if (slash > 0) {
                            const parsedTotal = parseInt(cr.slice(slash + 1), 10);
                            if (parsedTotal > 0) total = parsedTotal;
                        }
                    }
                    if (total > MAX_PRELOAD_BYTES) {
                        preloadState.totalBytes = total;
                        return;
                    }
                    const buf = await res.arrayBuffer();
                    if (controller.signal.aborted) return;
                    if (buf.byteLength === 0) break;

                    chunks.push(buf);
                    offset += buf.byteLength;
                    preloadState.loadedBytes = offset;
                    preloadState.totalBytes = total;
                    preloadState.pct = total > 0 ? Math.min(100, Math.round((offset / total) * 100)) : 0;
                    updateBufferedTelemetry();

                    if (total > 0 && offset >= total) {
                        break;
                    }
                } else {
                    // Proxy returned 200 full stream instead of 206 partial
                    const cl = parseInt(res.headers.get('Content-Length') || '0', 10);
                    if (cl > 0) total = cl;
                    if (total > MAX_PRELOAD_BYTES) return;
                    const reader = res.body ? res.body.getReader() : null;
                    if (!reader) {
                        const buf = await res.arrayBuffer();
                        chunks.push(buf);
                        offset = buf.byteLength;
                        break;
                    }
                    while (!controller.signal.aborted) {
                        const { done, value } = await reader.read();
                        if (done) break;
                        chunks.push(value);
                        offset += value.byteLength;
                        preloadState.loadedBytes = offset;
                        preloadState.totalBytes = total || offset;
                        preloadState.pct = total > 0 ? Math.min(100, Math.round((offset / total) * 100)) : 99;
                        updateBufferedTelemetry();
                    }
                    break;
                }
            }

            if (controller.signal.aborted || chunks.length === 0) return;

            const blob = new Blob(chunks, { type: 'video/mp4' });
            readyBlobUrl = URL.createObjectURL(blob);
            preloadState.completed = true;
            preloadState.pct = 100;
            updateBufferedTelemetry();

            // Upgrade immediately when paused or waiting on Ready screen; otherwise keep ready for seek/stall/pause
            if (video.paused || currentStage === 'ready') {
                upgradeVideoToFullBlob(false);
            }
        } catch (err) {
            if (!controller.signal.aborted) {
                console.debug('Background chunk preload stopped:', err.message);
            }
        }
    }

    function attemptPlay() {
        if (readyBlobUrl && !usingBlobUrl && video.paused) {
            upgradeVideoToFullBlob(true);
            showStage('playing');
            return;
        }
        const playPromise = video.play();
        if (playPromise && typeof playPromise.then === 'function') {
            playPromise.then(() => {
                showStage('playing');
            }).catch((err) => {
                console.log('Autoplay blocked by browser, awaiting user click on Ready button:', err);
                showStage('ready');
            });
        } else {
            showStage('playing');
        }
    }

    function updateBufferedTelemetry() {
        if (!hudChunkTelemetry) return;

        if (preloadState.completed) {
            const mb = (preloadState.totalBytes / (1024 * 1024)).toFixed(1);
            hudChunkTelemetry.textContent = `[ALL CHUNKS LOADED: 100% (${mb} MB) • SMOOTH BUFFER]`;
            return;
        }

        if (preloadState.totalBytes > 0 && preloadState.loadedBytes > 0) {
            const loadedMb = (preloadState.loadedBytes / (1024 * 1024)).toFixed(1);
            const totalMb = (preloadState.totalBytes / (1024 * 1024)).toFixed(1);
            hudChunkTelemetry.textContent = `[LOADING CHUNKS: ${preloadState.pct}% (${loadedMb} / ${totalMb} MB)]`;
            return;
        }

        if (!video.duration || !isFinite(video.duration)) return;
        const buffered = video.buffered;
        let maxBufferedEnd = 0;
        for (let i = 0; i < buffered.length; i++) {
            if (buffered.end(i) > maxBufferedEnd) {
                maxBufferedEnd = buffered.end(i);
            }
        }
        const pct = Math.min(100, Math.round((maxBufferedEnd / video.duration) * 100));
        hudChunkTelemetry.textContent = `[HTTP 206 STREAM • BUFFERED ${Math.round(maxBufferedEnd)}s / ${Math.round(video.duration)}s (${pct}%)]`;
    }

    if (resRetryBtn) {
        resRetryBtn.addEventListener('click', () => loadAvailableResolutions(true));
    }

    if (dlCancelBtn) {
        dlCancelBtn.addEventListener('click', async () => {
            stopTracking();
            resetChunkPreload();
            if (activeHeight) {
                try {
                    await fetch(apiUrl(`api/download/cancel/${encodeURIComponent(videoId)}?res=${activeHeight}`), {
                        method: 'POST',
                        credentials: 'same-origin'
                    });
                } catch (e) {}
            }
            loadAvailableResolutions(true);
        });
    }

    if (readyPlayBtn) {
        readyPlayBtn.addEventListener('click', attemptPlay);
    }

    function reopenResolutionPicker() {
        video.pause();
        streamLoaded = false;
        resetChunkPreload();
        loadAvailableResolutions(true);
    }

    if (readyChangeResBtn) {
        readyChangeResBtn.addEventListener('click', reopenResolutionPicker);
    }

    if (changeResBtn) {
        changeResBtn.addEventListener('click', reopenResolutionPicker);
    }

    video.addEventListener('waiting', () => {
        if (readyBlobUrl && !usingBlobUrl) {
            upgradeVideoToFullBlob(true);
            return;
        }
        if (currentStage === 'playing') {
            showStage('buffering');
        }
    });

    video.addEventListener('pause', () => {
        if (readyBlobUrl && !usingBlobUrl && !video.ended) {
            upgradeVideoToFullBlob(false);
        }
    });

    video.addEventListener('seeking', () => {
        if (readyBlobUrl && !usingBlobUrl) {
            upgradeVideoToFullBlob(!video.paused);
        }
    });

    video.addEventListener('playing', () => {
        showStage('playing');
        updateBufferedTelemetry();
    });

    video.addEventListener('canplay', () => {
        if (currentStage === 'buffering') {
            showStage('playing');
        }
        updateBufferedTelemetry();
    });

    video.addEventListener('progress', updateBufferedTelemetry);
    video.addEventListener('timeupdate', updateBufferedTelemetry);

    video.addEventListener('error', () => {
        if (streamLoaded) {
            console.error('Video playback error:', video.error);
            if (hudStatus) hudStatus.textContent = '[STREAM ERROR]';
        }
    });

    initCustomPlayerControls(video, reopenResolutionPicker);

    // Entry point: if navigated from History with a cached ?res=, launch it; otherwise ask resolution
    if (window.__PRESELECTED_RES__ && Array.isArray(window.__INITIAL_FORMATS__)) {
        const match = window.__INITIAL_FORMATS__.find(f => f.height === window.__PRESELECTED_RES__ && f.cached);
        if (match) {
            startResolutionDownload(match);
            return;
        }
    }
    loadAvailableResolutions();
}

function initCustomPlayerControls(video, onChangeRes) {
    const container = document.getElementById('video-player-container');
    const controls = document.getElementById('vp-controls');
    const playBtn = document.getElementById('vp-play-btn');
    const backBtn = document.getElementById('vp-back-btn');
    const fwdBtn = document.getElementById('vp-fwd-btn');
    const muteBtn = document.getElementById('vp-mute-btn');
    const volumeSlider = document.getElementById('vp-volume-slider');
    const currentTimeEl = document.getElementById('vp-current-time');
    const durationEl = document.getElementById('vp-duration');
    const progressWrap = document.getElementById('vp-progress-wrap');
    const progressBuffered = document.getElementById('vp-progress-buffered');
    const progressPlayed = document.getElementById('vp-progress-played');
    const hoverTimeEl = document.getElementById('vp-hover-time');
    const speedBtn = document.getElementById('vp-speed-btn');
    const resBadgeBtn = document.getElementById('vp-res-badge-btn');
    const pipBtn = document.getElementById('vp-pip-btn');
    const fullscreenBtn = document.getElementById('vp-fullscreen-btn');
    const flashEl = document.getElementById('vp-center-flash');

    if (!container || !controls || !playBtn) return;

    const SPEEDS = [0.5, 0.75, 1.0, 1.25, 1.5, 2.0];
    let speedIdx = 2;
    let hideTimer = null;
    let flashTimer = null;
    let isSeeking = false;

    try {
        const savedVol = localStorage.getItem('ytstream_vol');
        if (savedVol !== null) {
            const v = Math.max(0, Math.min(1, parseFloat(savedVol)));
            if (!Number.isNaN(v)) {
                video.volume = v;
                if (volumeSlider) volumeSlider.value = String(v);
            }
        }
    } catch (e) {}

    function fmtTime(sec) {
        if (!sec || !isFinite(sec) || sec < 0) return '0:00';
        const s = Math.floor(sec);
        const hr = Math.floor(s / 3600);
        const min = Math.floor((s % 3600) / 60);
        const rem = s % 60;
        if (hr > 0) {
            return `${hr}:${String(min).padStart(2, '0')}:${String(rem).padStart(2, '0')}`;
        }
        return `${min}:${String(rem).padStart(2, '0')}`;
    }

    function showFlash(text) {
        if (!flashEl) return;
        flashEl.textContent = text;
        flashEl.classList.add('visible');
        clearTimeout(flashTimer);
        flashTimer = setTimeout(() => flashEl.classList.remove('visible'), 550);
    }

    function showControlsTemporarily() {
        container.classList.remove('controls-hidden');
        clearTimeout(hideTimer);
        if (!video.paused && !isSeeking) {
            hideTimer = setTimeout(() => {
                if (!video.paused && !controls.matches(':hover')) {
                    container.classList.add('controls-hidden');
                }
            }, 2500);
        }
    }

    function updatePlayPauseUi() {
        playBtn.textContent = video.paused ? '▶' : '⏸';
        if (video.paused) {
            container.classList.remove('controls-hidden');
            clearTimeout(hideTimer);
        } else {
            showControlsTemporarily();
        }
    }

    function updateVolumeUi() {
        if (volumeSlider) volumeSlider.value = video.muted ? '0' : String(video.volume);
        if (!muteBtn) return;
        if (video.muted || video.volume === 0) {
            muteBtn.textContent = '🔇';
        } else if (video.volume < 0.5) {
            muteBtn.textContent = '🔉';
        } else {
            muteBtn.textContent = '🔊';
        }
    }

    function updateTimelineUi() {
        const dur = video.duration;
        const cur = video.currentTime || 0;
        if (currentTimeEl) currentTimeEl.textContent = fmtTime(cur);
        if (durationEl) durationEl.textContent = fmtTime(dur);

        if (dur && isFinite(dur) && dur > 0) {
            const pct = Math.max(0, Math.min(100, (cur / dur) * 100));
            if (progressPlayed) progressPlayed.style.width = `${pct}%`;

            if (progressBuffered && video.buffered && video.buffered.length > 0) {
                let maxBuf = 0;
                for (let i = 0; i < video.buffered.length; i++) {
                    if (video.buffered.end(i) > maxBuf) maxBuf = video.buffered.end(i);
                }
                const bufPct = Math.max(0, Math.min(100, (maxBuf / dur) * 100));
                progressBuffered.style.width = `${bufPct}%`;
            }
        }
    }

    function togglePlay() {
        if (video.paused) {
            video.play().then(() => showFlash('▶ PLAY')).catch(() => {});
        } else {
            video.pause();
            showFlash('⏸ PAUSE');
        }
    }

    function skipBy(deltaSec) {
        if (!video.duration || !isFinite(video.duration)) return;
        video.currentTime = Math.max(0, Math.min(video.duration, (video.currentTime || 0) + deltaSec));
        showFlash(deltaSec > 0 ? `+${deltaSec}s ⏩` : `⏪ ${deltaSec}s`);
        updateTimelineUi();
        showControlsTemporarily();
    }

    function toggleFullscreen() {
        if (document.fullscreenElement || document.webkitFullscreenElement) {
            if (document.exitFullscreen) document.exitFullscreen();
            else if (document.webkitExitFullscreen) document.webkitExitFullscreen();
        } else if (container.requestFullscreen) {
            container.requestFullscreen().catch(() => {});
        } else if (container.webkitRequestFullscreen) {
            container.webkitRequestFullscreen();
        } else if (video.webkitEnterFullscreen) {
            video.webkitEnterFullscreen();
        }
    }

    playBtn.addEventListener('click', togglePlay);
    if (backBtn) backBtn.addEventListener('click', () => skipBy(-10));
    if (fwdBtn) fwdBtn.addEventListener('click', () => skipBy(10));

    if (muteBtn) {
        muteBtn.addEventListener('click', () => {
            video.muted = !video.muted;
            updateVolumeUi();
            showFlash(video.muted ? '🔇 MUTED' : '🔊 UNMUTED');
        });
    }

    if (volumeSlider) {
        volumeSlider.addEventListener('input', (e) => {
            const val = parseFloat(e.target.value);
            video.muted = val === 0;
            video.volume = val;
            try { localStorage.setItem('ytstream_vol', String(val)); } catch (err) {}
            updateVolumeUi();
        });
    }

    if (speedBtn) {
        speedBtn.addEventListener('click', () => {
            speedIdx = (speedIdx + 1) % SPEEDS.length;
            const rate = SPEEDS[speedIdx];
            video.playbackRate = rate;
            speedBtn.textContent = `${rate.toFixed(rate % 1 === 0 ? 1 : 2).replace(/0$/, '')}x`;
            showFlash(`SPEED ${speedBtn.textContent}`);
        });
    }

    if (resBadgeBtn && typeof onChangeRes === 'function') {
        resBadgeBtn.addEventListener('click', onChangeRes);
    }

    if (pipBtn) {
        if (!document.pictureInPictureEnabled) {
            pipBtn.style.display = 'none';
        } else {
            pipBtn.addEventListener('click', async () => {
                try {
                    if (document.pictureInPictureElement) {
                        await document.exitPictureInPicture();
                    } else {
                        await video.requestPictureInPicture();
                    }
                } catch (err) {}
            });
        }
    }

    if (fullscreenBtn) {
        fullscreenBtn.addEventListener('click', toggleFullscreen);
    }

    // Click / Double-click on video surface
    let clickTimeout = null;
    video.addEventListener('click', (e) => {
        clearTimeout(clickTimeout);
        clickTimeout = setTimeout(() => togglePlay(), 180);
    });
    video.addEventListener('dblclick', (e) => {
        clearTimeout(clickTimeout);
        const rect = video.getBoundingClientRect();
        const xRatio = (e.clientX - rect.left) / rect.width;
        if (xRatio < 0.3) skipBy(-10);
        else if (xRatio > 0.7) skipBy(10);
        else toggleFullscreen();
    });

    // Seek bar mouse drag & hover preview
    if (progressWrap) {
        const seekFromClientX = (clientX) => {
            const rect = progressWrap.getBoundingClientRect();
            const ratio = Math.max(0, Math.min(1, (clientX - rect.left) / rect.width));
            if (video.duration && isFinite(video.duration)) {
                video.currentTime = ratio * video.duration;
                updateTimelineUi();
            }
        };

        progressWrap.addEventListener('mousemove', (e) => {
            const rect = progressWrap.getBoundingClientRect();
            const ratio = Math.max(0, Math.min(1, (e.clientX - rect.left) / rect.width));
            if (hoverTimeEl && video.duration && isFinite(video.duration)) {
                hoverTimeEl.style.left = `${ratio * 100}%`;
                hoverTimeEl.textContent = fmtTime(ratio * video.duration);
            }
            if (isSeeking) seekFromClientX(e.clientX);
        });

        progressWrap.addEventListener('mousedown', (e) => {
            isSeeking = true;
            seekFromClientX(e.clientX);
        });
        window.addEventListener('mouseup', () => {
            isSeeking = false;
        });
        progressWrap.addEventListener('touchstart', (e) => {
            if (e.touches && e.touches[0]) seekFromClientX(e.touches[0].clientX);
        }, { passive: true });
    }

    container.addEventListener('mousemove', showControlsTemporarily);
    container.addEventListener('mouseleave', () => {
        if (!video.paused) container.classList.add('controls-hidden');
    });

    video.addEventListener('play', updatePlayPauseUi);
    video.addEventListener('pause', updatePlayPauseUi);
    video.addEventListener('loadedmetadata', updateTimelineUi);
    video.addEventListener('timeupdate', updateTimelineUi);
    video.addEventListener('progress', updateTimelineUi);
    video.addEventListener('volumechange', updateVolumeUi);

    // Keyboard shortcuts
    document.addEventListener('keydown', (e) => {
        const tag = (e.target && e.target.tagName) ? e.target.tagName.toLowerCase() : '';
        if (tag === 'input' || tag === 'textarea' || tag === 'select') return;
        const overlay = document.getElementById('stream-stage-overlay');
        if (overlay && !overlay.classList.contains('hidden')) return;

        if (e.code === 'Space' || e.key === 'k' || e.key === 'K') {
            e.preventDefault();
            togglePlay();
        } else if (e.key === 'ArrowLeft') {
            e.preventDefault();
            skipBy(-5);
        } else if (e.key === 'ArrowRight') {
            e.preventDefault();
            skipBy(5);
        } else if (e.key === 'j' || e.key === 'J') {
            e.preventDefault();
            skipBy(-10);
        } else if (e.key === 'l' || e.key === 'L') {
            e.preventDefault();
            skipBy(10);
        } else if (e.key === 'm' || e.key === 'M') {
            e.preventDefault();
            video.muted = !video.muted;
            updateVolumeUi();
            showFlash(video.muted ? '🔇 MUTED' : '🔊 UNMUTED');
        } else if (e.key === 'f' || e.key === 'F') {
            e.preventDefault();
            toggleFullscreen();
        } else if (e.key === 'ArrowUp') {
            e.preventDefault();
            video.muted = false;
            video.volume = Math.min(1, video.volume + 0.1);
            updateVolumeUi();
            showFlash(`VOL ${Math.round(video.volume * 100)}%`);
        } else if (e.key === 'ArrowDown') {
            e.preventDefault();
            video.volume = Math.max(0, video.volume - 0.1);
            updateVolumeUi();
            showFlash(`VOL ${Math.round(video.volume * 100)}%`);
        }
    });

    updatePlayPauseUi();
    updateVolumeUi();
    updateTimelineUi();
}

// ===== Audio Studio: Equalizer & Visualizer =====
function initAudioStudio() {
    const video = document.getElementById('video-player');
    const canvas = document.getElementById('visualizer-canvas');
    if (!video || !canvas) return;

    // Web Audio state
    let audioCtx = null;
    let sourceNode = null;
    let analyserNode = null;
    let preampGain = null;
    let filters = [];
    let isBypassed = false;
    let visualizerActive = true;
    let visualizerMode = 'bars';   // 'bars', 'wave', 'radial'
    let visualizerTheme = 'neon';  // 'neon', 'sunset', 'matrix'
    let animationFrameId = null;

    // Filter frequencies
    const FREQUENCIES = [60, 150, 400, 1000, 2400, 6000, 12000, 16000];
    const currentGains = [0, 0, 0, 0, 0, 0, 0, 0];
    const peakCaps = []; // For spectrum bars falling caps

    // Equalizer Presets
    const PRESETS = {
        flat:       [0, 0, 0, 0, 0, 0, 0, 0],
        bass:       [8, 6, 2, 0, 0, 0, 0, 0],
        lofi:       [5, 4, 2, -1, -2, -3, -5, -7],
        vocal:      [-3, -1, 2, 5, 4, 2, 1, 0],
        electronic: [8, 6, -1, 2, 3, 5, 6, 5],
        rock:       [5, 3, -2, 1, 3, 5, 4, 3],
        acoustic:   [3, 2, 1, 2, 3, 4, 3, 2],
        treble:     [-2, 0, 0, 2, 4, 7, 8, 9]
    };

    // Lazy init audio context on first user interaction or video play
    function setupAudioContext() {
        if (audioCtx) {
            if (audioCtx.state === 'suspended') {
                audioCtx.resume();
            }
            return;
        }

        try {
            const AudioContextClass = window.AudioContext || window.webkitAudioContext;
            audioCtx = new AudioContextClass();

            sourceNode = audioCtx.createMediaElementSource(video);

            // Analyser Node
            analyserNode = audioCtx.createAnalyser();
            analyserNode.fftSize = 256;
            analyserNode.smoothingTimeConstant = 0.82;

            // Preamp Gain Node
            preampGain = audioCtx.createGain();
            preampGain.gain.value = 1.0;

            // 8-Band Biquad Filters
            filters = FREQUENCIES.map((freq, i) => {
                const filter = audioCtx.createBiquadFilter();
                if (i === 0) {
                    filter.type = 'lowshelf';
                } else if (i === FREQUENCIES.length - 1) {
                    filter.type = 'highshelf';
                } else {
                    filter.type = 'peaking';
                    filter.Q.value = 1.2;
                }
                filter.frequency.value = freq;
                filter.gain.value = currentGains[i];
                return filter;
            });

            // Connect Audio Graph:
            // source -> preamp -> filter[0] -> ... -> filter[7] -> analyser -> destination
            let lastNode = sourceNode;
            lastNode.connect(preampGain);
            lastNode = preampGain;

            for (const filter of filters) {
                lastNode.connect(filter);
                lastNode = filter;
            }

            lastNode.connect(analyserNode);
            analyserNode.connect(audioCtx.destination);

            startVisualizerLoop();
        } catch (e) {
            console.warn('Web Audio API setup notice:', e);
        }
    }

    video.addEventListener('play', setupAudioContext);
    video.addEventListener('click', setupAudioContext);
    document.addEventListener('click', () => {
        if (audioCtx && audioCtx.state === 'suspended') {
            audioCtx.resume();
        }
    }, { once: true });

    // ===== Visualizer Canvas Render Loop =====
    const ctx = canvas.getContext('2d');

    function resizeCanvas() {
        const dpr = window.devicePixelRatio || 1;
        const rect = canvas.getBoundingClientRect();
        if (rect.width === 0 || rect.height === 0) return;
        canvas.width = rect.width * dpr;
        canvas.height = rect.height * dpr;
        ctx.scale(dpr, dpr);
    }
    window.addEventListener('resize', resizeCanvas);
    resizeCanvas();

    function startVisualizerLoop() {
        if (animationFrameId) return;

        const bufferLength = analyserNode.frequencyBinCount;
        const freqData = new Uint8Array(bufferLength);
        const timeData = new Uint8Array(bufferLength);

        function draw() {
            animationFrameId = requestAnimationFrame(draw);

            if (!visualizerActive) return;

            const width = canvas.getBoundingClientRect().width;
            const height = canvas.getBoundingClientRect().height;

            if (width === 0 || height === 0) return;

            ctx.clearRect(0, 0, width, height);

            if (visualizerMode === 'wave') {
                analyserNode.getByteTimeDomainData(timeData);
                drawWaveform(timeData, width, height);
            } else if (visualizerMode === 'radial') {
                analyserNode.getByteFrequencyData(freqData);
                drawRadial(freqData, width, height);
            } else {
                analyserNode.getByteFrequencyData(freqData);
                drawBars(freqData, width, height);
            }
        }

        draw();
    }

    // Cyberpunk 2077 color palettes generator
    function getThemeGradients(ctx, height) {
        let grad = ctx.createLinearGradient(0, height, 0, 0);
        let glowColor = 'rgba(0, 240, 255, 0.7)';

        if (visualizerTheme === 'sunset') {
            grad.addColorStop(0, '#ff003c');
            grad.addColorStop(0.5, '#ff7700');
            grad.addColorStop(1, '#fcee0a');
            glowColor = 'rgba(252, 238, 10, 0.8)';
        } else if (visualizerTheme === 'matrix') {
            grad.addColorStop(0, '#00f0ff');
            grad.addColorStop(0.5, '#00ff66');
            grad.addColorStop(1, '#a6ff00');
            glowColor = 'rgba(0, 255, 102, 0.8)';
        } else {
            // Night City Neon default
            grad.addColorStop(0, '#fcee0a');
            grad.addColorStop(0.45, '#00f0ff');
            grad.addColorStop(1, '#ff0055');
            glowColor = 'rgba(0, 240, 255, 0.8)';
        }

        return { grad, glowColor };
    }

    // Mode 1: Spectrum Bars with Top Falling Caps
    function drawBars(data, width, height) {
        const barCount = 48;
        const totalSpacing = width * 0.15;
        const barWidth = (width - totalSpacing) / barCount;
        const spacing = totalSpacing / (barCount - 1);
        const { grad, glowColor } = getThemeGradients(ctx, height);

        for (let i = 0; i < barCount; i++) {
            // Pick logarithmic/weighted index from FFT bins
            const dataIndex = Math.floor(Math.pow(i / barCount, 1.4) * (data.length * 0.75));
            const value = data[dataIndex] || 0;
            const percent = value / 255;
            const barHeight = Math.max(4, percent * (height - 18));
            const x = i * (barWidth + spacing);
            const y = height - barHeight;

            // Bar fill
            ctx.fillStyle = grad;
            ctx.shadowBlur = 8;
            ctx.shadowColor = glowColor;

            // Rounded bar top
            const r = Math.min(barWidth / 2, 4);
            ctx.beginPath();
            ctx.moveTo(x, height);
            ctx.lineTo(x, y + r);
            ctx.quadraticCurveTo(x, y, x + r, y);
            ctx.lineTo(x + barWidth - r, y);
            ctx.quadraticCurveTo(x + barWidth, y, x + barWidth, y + r);
            ctx.lineTo(x + barWidth, height);
            ctx.closePath();
            ctx.fill();

            // Falling peak cap
            if (!peakCaps[i]) peakCaps[i] = 0;
            if (y < peakCaps[i] || peakCaps[i] === 0) {
                peakCaps[i] = y;
            } else {
                peakCaps[i] += 1.2; // Gravity drop
            }

            const capY = Math.min(height - 4, peakCaps[i]);
            ctx.fillStyle = '#ffffff';
            ctx.shadowBlur = 12;
            ctx.shadowColor = '#ffffff';
            ctx.fillRect(x, capY, barWidth, 2.5);
        }
        ctx.shadowBlur = 0;
    }

    // Mode 2: Oscilloscope Waveform
    function drawWaveform(data, width, height) {
        const { glowColor } = getThemeGradients(ctx, height);
        const sliceWidth = width / data.length;

        ctx.lineWidth = 2.5;
        ctx.strokeStyle = visualizerTheme === 'sunset' ? '#f43f5e' : (visualizerTheme === 'matrix' ? '#10b981' : '#00f5d4');
        ctx.shadowBlur = 14;
        ctx.shadowColor = glowColor;

        ctx.beginPath();
        let x = 0;
        for (let i = 0; i < data.length; i++) {
            const v = data[i] / 128.0;
            const y = (v * height) / 2;
            if (i === 0) {
                ctx.moveTo(x, y);
            } else {
                ctx.lineTo(x, y);
            }
            x += sliceWidth;
        }
        ctx.lineTo(width, height / 2);
        ctx.stroke();
        ctx.shadowBlur = 0;
    }

    // Mode 3: Radial Pulse
    function drawRadial(data, width, height) {
        const centerX = width / 2;
        const centerY = height / 2;
        const radius = Math.min(centerX, centerY) * 0.45;
        const barCount = 64;
        const { grad, glowColor } = getThemeGradients(ctx, height);

        ctx.shadowBlur = 10;
        ctx.shadowColor = glowColor;
        ctx.strokeStyle = grad;
        ctx.lineWidth = 3;

        for (let i = 0; i < barCount; i++) {
            const rad = (i * 2 * Math.PI) / barCount;
            const val = data[i % (data.length / 2)] || 0;
            const barLen = (val / 255) * (radius * 0.9);

            const x1 = centerX + Math.cos(rad) * radius;
            const y1 = centerY + Math.sin(rad) * radius;
            const x2 = centerX + Math.cos(rad) * (radius + barLen);
            const y2 = centerY + Math.sin(rad) * (radius + barLen);

            ctx.beginPath();
            ctx.moveTo(x1, y1);
            ctx.lineTo(x2, y2);
            ctx.stroke();
        }

        // Inner glowing core
        ctx.beginPath();
        ctx.arc(centerX, centerY, radius * 0.85, 0, 2 * Math.PI);
        ctx.strokeStyle = glowColor;
        ctx.lineWidth = 1.5;
        ctx.stroke();
        ctx.shadowBlur = 0;
    }

    // ===== Equalizer UI Listeners =====
    const eqPanel = document.getElementById('equalizer-panel');
    const toggleEqBtn = document.getElementById('toggle-equalizer-btn');
    const eqStatusBadge = document.getElementById('eq-status-badge');
    const bypassCheckbox = document.getElementById('eq-bypass-checkbox');
    const presetSelect = document.getElementById('eq-presets');
    const resetBtn = document.getElementById('eq-reset-btn');
    const preampSlider = document.getElementById('eq-preamp-slider');
    const preampVal = document.getElementById('preamp-val');

    // Toggle Equalizer Panel
    if (toggleEqBtn && eqPanel) {
        toggleEqBtn.addEventListener('click', () => {
            setupAudioContext();
            const isActive = eqPanel.classList.toggle('active');
            toggleEqBtn.classList.toggle('active', isActive);
        });
    }

    // Toggle Visualizer Display
    const toggleVisBtn = document.getElementById('toggle-visualizer-btn');
    const visContainer = document.getElementById('visualizer-container');
    if (toggleVisBtn && visContainer) {
        toggleVisBtn.addEventListener('click', () => {
            setupAudioContext();
            visualizerActive = !visualizerActive;
            visContainer.classList.toggle('hidden', !visualizerActive);
            toggleVisBtn.classList.toggle('active', visualizerActive);
            if (visualizerActive) resizeCanvas();
        });
    }

    // Visualizer Mode Buttons
    document.querySelectorAll('.mode-pill').forEach(pill => {
        pill.addEventListener('click', (e) => {
            setupAudioContext();
            document.querySelectorAll('.mode-pill').forEach(p => p.classList.remove('active'));
            e.currentTarget.classList.add('active');
            visualizerMode = e.currentTarget.dataset.mode;
        });
    });

    // Visualizer Theme Dots
    document.querySelectorAll('.theme-dot').forEach(dot => {
        dot.addEventListener('click', (e) => {
            document.querySelectorAll('.theme-dot').forEach(d => d.classList.remove('active'));
            e.currentTarget.classList.add('active');
            visualizerTheme = e.currentTarget.dataset.theme;
        });
    });

    // Update Band Gain
    function updateBandGain(index, gainValue) {
        currentGains[index] = parseFloat(gainValue);
        const gainLabel = document.getElementById(`gain-val-${index}`);
        if (gainLabel) {
            gainLabel.textContent = (currentGains[index] > 0 ? '+' : '') + currentGains[index] + ' dB';
        }

        if (!isBypassed && filters[index]) {
            filters[index].gain.setTargetAtTime(currentGains[index], audioCtx.currentTime, 0.02);
        }
    }

    // Sliders event listener
    for (let i = 0; i < FREQUENCIES.length; i++) {
        const slider = document.getElementById(`eq-slider-${i}`);
        if (slider) {
            slider.addEventListener('input', (e) => {
                setupAudioContext();
                updateBandGain(i, e.target.value);
                if (presetSelect) presetSelect.value = 'custom';
            });
        }
    }

    // Preamp Slider
    if (preampSlider && preampVal) {
        preampSlider.addEventListener('input', (e) => {
            setupAudioContext();
            const val = parseFloat(e.target.value);
            preampVal.textContent = val.toFixed(2) + 'x';
            if (preampGain && audioCtx) {
                preampGain.gain.setTargetAtTime(val, audioCtx.currentTime, 0.02);
            }
        });
    }

    // Preset Selection
    if (presetSelect) {
        presetSelect.addEventListener('change', (e) => {
            setupAudioContext();
            const preset = PRESETS[e.target.value];
            if (preset) {
                preset.forEach((gain, i) => {
                    const slider = document.getElementById(`eq-slider-${i}`);
                    if (slider) slider.value = gain;
                    updateBandGain(i, gain);
                });
            }
        });
    }

    // Reset EQ
    if (resetBtn) {
        resetBtn.addEventListener('click', () => {
            setupAudioContext();
            if (presetSelect) presetSelect.value = 'flat';
            PRESETS.flat.forEach((gain, i) => {
                const slider = document.getElementById(`eq-slider-${i}`);
                if (slider) slider.value = gain;
                updateBandGain(i, gain);
            });
            if (preampSlider && preampVal) {
                preampSlider.value = 1.0;
                preampVal.textContent = '1.0x';
                if (preampGain && audioCtx) {
                    preampGain.gain.setTargetAtTime(1.0, audioCtx.currentTime, 0.02);
                }
            }
        });
    }

    // Bypass / Enable Toggle
    if (bypassCheckbox) {
        bypassCheckbox.addEventListener('change', (e) => {
            setupAudioContext();
            isBypassed = !e.target.checked;
            if (eqStatusBadge) {
                eqStatusBadge.textContent = isBypassed ? 'BYPASS' : 'ACTIVE';
                eqStatusBadge.classList.toggle('disabled', isBypassed);
            }

            if (filters.length && audioCtx) {
                filters.forEach((filter, i) => {
                    const target = isBypassed ? 0 : currentGains[i];
                    filter.gain.setTargetAtTime(target, audioCtx.currentTime, 0.02);
                });
            }
        });
    }
}

// ===== Description Box Toggle =====
function initDescriptionToggle() {
    const descText = document.getElementById('player-description');
    const descToggle = document.getElementById('desc-toggle');

    if (descText && descToggle) {
        descToggle.addEventListener('click', () => {
            const isExpanded = descText.classList.toggle('expanded');
            descToggle.textContent = isExpanded ? 'Show less' : 'Show more';
        });
    }
}

// ===== Cache & Video History Manager =====
function initCacheAndHistoryManager() {
    const openBtn = document.getElementById('open-cache-modal-btn');
    const closeBtn = document.getElementById('close-cache-modal-btn');
    const modal = document.getElementById('cache-history-modal');
    const navBadge = document.getElementById('nav-cache-size');
    const totalSizeEl = document.getElementById('cache-total-size');
    const fileCountEl = document.getElementById('cache-file-count');
    const clearCacheOnlyBtn = document.getElementById('clear-cache-only-btn');
    const clearAllBtn = document.getElementById('clear-all-history-btn');
    const feedbackEl = document.getElementById('cache-feedback');
    const loadingEl = document.getElementById('history-loading');
    const emptyEl = document.getElementById('history-empty');
    const listEl = document.getElementById('history-list');

    async function callCacheApi(path) {
        const url = apiUrl(path);
        let res;
        try {
            res = await fetch(url, {
                method: 'POST',
                cache: 'no-store',
                credentials: 'same-origin'
            });
        } catch (err) {
            const sep = url.includes('?') ? '&' : '?';
            res = await fetch(`${url}${sep}_t=${Date.now()}`, {
                method: 'GET',
                cache: 'no-store',
                credentials: 'same-origin'
            });
        }
        const data = await res.json();
        if (!res.ok || data.error) {
            throw new Error(data.error || `HTTP ${res.status}`);
        }
        return data;
    }

    function showFeedback(msg, isError = false) {
        if (!feedbackEl) return;
        feedbackEl.textContent = msg;
        feedbackEl.classList.toggle('error', isError);
        feedbackEl.style.display = 'block';
        setTimeout(() => {
            if (feedbackEl.textContent === msg) {
                feedbackEl.style.display = 'none';
            }
        }, 4000);
    }

    function formatTimeAgo(ts) {
        if (!ts) return '';
        const diffSec = Math.max(0, Math.floor((Date.now() - ts) / 1000));
        if (diffSec < 60) return 'just now';
        const diffMin = Math.floor(diffSec / 60);
        if (diffMin < 60) return `${diffMin}m ago`;
        const diffHr = Math.floor(diffMin / 60);
        if (diffHr < 24) return `${diffHr}h ago`;
        return new Date(ts).toLocaleDateString();
    }

    function renderSummary(data) {
        if (navBadge) navBadge.textContent = data.totalSizeLabel || '0 B';
        if (totalSizeEl) totalSizeEl.textContent = data.totalSizeLabel || '0 B';
        if (fileCountEl) fileCountEl.textContent = String(data.fileCount ?? 0);

        if (!listEl || !emptyEl || !loadingEl) return;
        loadingEl.style.display = 'none';

        const history = data.history || [];
        if (history.length === 0) {
            listEl.style.display = 'none';
            listEl.innerHTML = '';
            emptyEl.style.display = 'flex';
            return;
        }

        emptyEl.style.display = 'none';
        listEl.style.display = 'flex';
        listEl.innerHTML = history.map(item => {
            const watchHref = apiUrl(`watch?v=${encodeURIComponent(item.videoId)}${item.fileExists ? `&res=${item.height}` : ''}`);
            const statusPill = item.fileExists
                ? `<span class="history-status-pill">DOWNLOADED (${escapeHtml(item.sizeLabel || '')})</span>`
                : `<span class="history-status-pill cleared">CACHE CLEARED</span>`;
            return `
                <div class="history-card">
                    <div class="history-left">
                        <div class="history-thumb">
                            <img src="${escapeHtml(item.thumbnail)}" alt="" loading="lazy" onerror="this.style.display='none'"/>
                            <span class="history-res-badge">${escapeHtml(item.resolution)}</span>
                        </div>
                        <div class="history-info">
                            <div class="history-title" title="${escapeHtml(item.title)}">${escapeHtml(item.title)}</div>
                            <div class="history-meta">
                                <span>${escapeHtml(item.channel || 'YouTube')}</span>
                                <span>•</span>
                                <span>${escapeHtml(formatTimeAgo(item.downloadedAt))}</span>
                                ${statusPill}
                            </div>
                        </div>
                    </div>
                    <div class="history-actions">
                        <a class="history-btn-play" href="${watchHref}">▶ PLAY</a>
                        <button type="button" class="history-btn-delete" data-vid="${escapeHtml(item.videoId)}" data-height="${item.height}" title="Remove from history and delete downloaded file">
                            🗑 REMOVE
                        </button>
                    </div>
                </div>
            `;
        }).join('');

        listEl.querySelectorAll('.history-btn-delete').forEach(btn => {
            btn.addEventListener('click', async () => {
                const vid = btn.dataset.vid;
                const height = btn.dataset.height;
                btn.disabled = true;
                btn.textContent = '...';
                try {
                    const updated = await callCacheApi(`api/cache/delete/${encodeURIComponent(vid)}?res=${encodeURIComponent(height)}&removeHistory=true`);
                    window.__INITIAL_FORMATS__ = null;
                    renderSummary(updated);
                    showFeedback(`Removed ${vid} (${height}p) history & downloaded data.`);
                } catch (err) {
                    btn.disabled = false;
                    btn.textContent = '🗑 REMOVE';
                    showFeedback(`Delete failed: ${err.message}`, true);
                }
            });
        });
    }

    async function refreshModal() {
        if (loadingEl) loadingEl.style.display = 'flex';
        if (listEl) listEl.style.display = 'none';
        if (emptyEl) emptyEl.style.display = 'none';
        try {
            const data = await callCacheApi('api/cache');
            renderSummary(data);
        } catch (err) {
            if (loadingEl) loadingEl.style.display = 'none';
            showFeedback(`Could not load cache info: ${err.message}`, true);
        }
    }

    window.refreshCacheSummaryBadge = async () => {
        if (!navBadge) return;
        try {
            const data = await callCacheApi('api/cache');
            navBadge.textContent = data.totalSizeLabel || '0 B';
        } catch (e) {}
    };

    if (openBtn && modal) {
        openBtn.addEventListener('click', () => {
            modal.classList.add('active');
            modal.setAttribute('aria-hidden', 'false');
            refreshModal();
        });
    }

    function closeModal() {
        if (modal) {
            modal.classList.remove('active');
            modal.setAttribute('aria-hidden', 'true');
        }
    }

    if (closeBtn) closeBtn.addEventListener('click', closeModal);
    if (modal) {
        modal.addEventListener('click', (e) => {
            if (e.target === modal) closeModal();
        });
    }
    document.addEventListener('keydown', (e) => {
        if (e.key === 'Escape' && modal && modal.classList.contains('active')) {
            closeModal();
        }
    });

    if (clearCacheOnlyBtn) {
        clearCacheOnlyBtn.addEventListener('click', async () => {
            clearCacheOnlyBtn.disabled = true;
            try {
                const updated = await callCacheApi('api/cache/clear?clearHistory=false');
                window.__INITIAL_FORMATS__ = null;
                renderSummary(updated);
                showFeedback('Cache cleared! Free space reclaimed (video history kept).');
            } catch (err) {
                showFeedback(`Failed to clear cache: ${err.message}`, true);
            } finally {
                clearCacheOnlyBtn.disabled = false;
            }
        });
    }

    if (clearAllBtn) {
        clearAllBtn.addEventListener('click', async () => {
            clearAllBtn.disabled = true;
            try {
                const updated = await callCacheApi('api/cache/clear?clearHistory=true');
                window.__INITIAL_FORMATS__ = null;
                renderSummary(updated);
                showFeedback('Cleared all video history and deleted all downloaded files.');
            } catch (err) {
                showFeedback(`Failed to clear all data: ${err.message}`, true);
            } finally {
                clearAllBtn.disabled = false;
            }
        });
    }

    window.refreshCacheSummaryBadge();
}

function escapeHtml(str) {
    if (!str) return '';
    return str.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
}
