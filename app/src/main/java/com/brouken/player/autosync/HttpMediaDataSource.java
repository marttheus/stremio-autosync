package com.brouken.player.autosync;

import android.media.MediaDataSource;

import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Random-access reads over HTTP in large blocks with a small LRU cache, for MediaExtractor.
 * MediaExtractor's own HTTP reader makes many small requests, which is very slow on a torrent
 * streaming server; this reads 2 MB per request.
 */
public final class HttpMediaDataSource extends MediaDataSource {

    private static final int BLOCK = 2 * 1024 * 1024;
    private static final int MAX_BLOCKS = 24;

    private final String url;
    private final OkHttpClient client = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build();
    private long size = -1;
    private final Map<Long, byte[]> blocks = new LinkedHashMap<Long, byte[]>(MAX_BLOCKS, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, byte[]> eldest) {
            return size() > MAX_BLOCKS;
        }
    };
    public volatile long bytesFetched;
    public volatile int requests;
    private volatile boolean closed;

    private final AudioPreSync.Cancel cancel;

    public HttpMediaDataSource(String url, AudioPreSync.Cancel cancel) {
        this.url = url;
        this.cancel = cancel;
    }

    @Override
    public synchronized long getSize() throws IOException {
        if (size < 0) {
            Request request = new Request.Builder().url(url).header("Range", "bytes=0-0").build();
            try (Response response = client.newCall(request).execute()) {
                String range = response.header("Content-Range"); // bytes 0-0/12345
                if (range != null && range.contains("/")) {
                    size = Long.parseLong(range.substring(range.lastIndexOf('/') + 1).trim());
                } else {
                    String length = response.header("Content-Length");
                    size = length == null ? -1 : Long.parseLong(length);
                }
            }
        }
        return size;
    }

    @Override
    public synchronized int readAt(long position, byte[] buffer, int offset, int length) throws IOException {
        if (closed || cancel.isCancelled()) throw new IOException("cancelled");
        long total = getSize();
        if (total >= 0 && position >= total) return -1;
        int done = 0;
        while (done < length) {
            long pos = position + done;
            if (total >= 0 && pos >= total) break;
            long index = pos / BLOCK;
            byte[] block = blocks.get(index);
            if (block == null) {
                block = fetch(index * BLOCK, total);
                blocks.put(index, block);
            }
            int inBlock = (int) (pos - index * BLOCK);
            if (inBlock >= block.length) break;
            int n = Math.min(length - done, block.length - inBlock);
            System.arraycopy(block, inBlock, buffer, offset + done, n);
            done += n;
        }
        return done == 0 ? -1 : done;
    }

    private byte[] fetch(long start, long total) throws IOException {
        long end = start + BLOCK - 1;
        if (total >= 0) end = Math.min(end, total - 1);
        Request request = new Request.Builder().url(url).header("Range", "bytes=" + start + "-" + end).build();
        requests++;
        long t0 = android.os.SystemClock.elapsedRealtime();
        try (Response response = client.newCall(request).execute()) {
            ResponseBody body = response.body();
            if (!response.isSuccessful() || body == null) throw new IOException("HTTP " + response.code());
            int expected = (int) (end - start + 1);
            byte[] data = new byte[expected];
            int read = 0;
            InputStream in = body.byteStream();
            while (read < expected) {
                int r = in.read(data, read, expected - read);
                if (r < 0) break;
                read += r;
            }
            bytesFetched += read;
            android.util.Log.d(AutoSyncController.TAG, "presync fetch @" + start / (1024 * 1024) + " MB: "
                    + read / 1024 + " KB in " + (android.os.SystemClock.elapsedRealtime() - t0) + " ms");
            if (read < expected) {
                byte[] shorter = new byte[read];
                System.arraycopy(data, 0, shorter, 0, read);
                return shorter;
            }
            return data;
        }
    }

    @Override
    public void close() {
        closed = true;
        synchronized (this) {
            blocks.clear();
        }
    }
}
